//! Resolver DNS próprio com cache TTL e fallback (conversão otimizada do `DNSOverride`
//! de `codec.py`).
//!
//! - Consulta servidores públicos configuráveis (padrão: `1.1.1.1`, `8.8.8.8`, `9.9.9.9`).
//! - Dois transportes: UDP (padrão) ou DNS criptografado por HTTPS (DoH, RFC 8484), opcional.
//! - Suporta compressão de nomes RFC 1035 (`0xC0`), múltiplos registros A e pula CNAME/outros.
//! - Cache em memória limitado a `MAX_CACHE_ENTRIES` para manter baixo uso de RAM em TV Boxes.
//! - Endereços IP e hosts locais (`localhost`, `.local`, sem ponto) passam direto sem rede.
//!
//! Segurança:
//! - ID da consulta aleatório; socket UDP "conectado" ao servidor (o sistema descarta pacotes
//!   de outra origem); a resposta precisa ser uma resposta (QR=1) à pergunta feita (mesmo nome,
//!   tipo A, classe IN). Os registros podem vir por CNAME (comum em CDNs), então o dono de
//!   cada registro não precisa ser o nome perguntado.
//! - Falha recente fica num cache curto: sem rede para a porta 53, o app não espera os
//!   servidores de novo a cada pedido antes de cair no DNS do sistema.
//! - Nenhuma trava fica presa durante consulta de rede.

use std::collections::HashMap;
use std::io::Read;
use std::net::{IpAddr, Ipv4Addr, UdpSocket};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{PoisonError, RwLock};
use std::time::{Duration, Instant};

use crate::secure::random_u16;

const MIN_TTL_SECS: u64 = 60;
const MAX_TTL_SECS: u64 = 7200;
const MAX_CACHE_ENTRIES: usize = 512;
const DEFAULT_TIMEOUT_MS: u64 = 2000;
/// Quanto tempo uma falha de resolução evita nova consulta ao mesmo nome.
const NEGATIVE_TTL: Duration = Duration::from_secs(30);
const MAX_NEGATIVE_ENTRIES: usize = 256;
/// Resposta DoH maior que isso não é uma resposta A normal.
const MAX_DOH_RESPONSE: u64 = 4096;
/// Servidores com DoH em HTTP/1.1 no próprio IP (certificado com o IP). O Quad9 (9.9.9.9) só
/// aceita HTTP/2 no DoH (responde 505), então fica de fora.
const DOH_SERVERS: [&str; 4] = ["1.1.1.1", "1.0.0.1", "8.8.8.8", "8.8.4.4"];

#[derive(Debug, Clone)]
struct CacheEntry {
    ips: Vec<Ipv4Addr>,
    expires_at: Instant,
}

pub struct DnsResolver {
    servers: RwLock<Vec<String>>,
    cache: RwLock<HashMap<String, CacheEntry>>,
    failures: RwLock<HashMap<String, Instant>>,
    use_doh: AtomicBool,
    timeout: Duration,
}

impl Default for DnsResolver {
    fn default() -> Self {
        Self::new(vec![
            "1.1.1.1:53".to_string(),
            "8.8.8.8:53".to_string(),
            "9.9.9.9:53".to_string(),
        ])
    }
}

fn normalize_servers(servers: Vec<String>) -> Vec<String> {
    servers
        .into_iter()
        .filter(|s| !s.trim().is_empty())
        .map(|s| {
            let s = s.trim();
            if s.contains(':') {
                s.to_string()
            } else {
                format!("{s}:53")
            }
        })
        .collect()
}

impl DnsResolver {
    pub fn new(servers: Vec<String>) -> Self {
        Self {
            servers: RwLock::new(normalize_servers(servers)),
            cache: RwLock::new(HashMap::new()),
            failures: RwLock::new(HashMap::new()),
            use_doh: AtomicBool::new(false),
            timeout: Duration::from_millis(DEFAULT_TIMEOUT_MS),
        }
    }

    pub fn set_servers(&self, servers: Vec<String>) {
        let normalized = normalize_servers(servers);
        if !normalized.is_empty() {
            *self.servers.write().unwrap_or_else(PoisonError::into_inner) = normalized;
            self.clear_cache();
        }
    }

    /// Liga/desliga o DNS criptografado (DoH) nos mesmos servidores (pelo IP, sem consulta
    /// prévia de nome). Desligado = UDP.
    pub fn set_doh(&self, enabled: bool) {
        if self.use_doh.swap(enabled, Ordering::SeqCst) != enabled {
            self.clear_cache();
        }
    }

    pub fn doh_enabled(&self) -> bool {
        self.use_doh.load(Ordering::SeqCst)
    }

    pub fn clear_cache(&self) {
        self.cache.write().unwrap_or_else(PoisonError::into_inner).clear();
        self.failures.write().unwrap_or_else(PoisonError::into_inner).clear();
    }

    /// Resolve `host` para uma lista de IPv4. Retorna `None` para que o chamador use o DNS do sistema.
    pub fn resolve(&self, host: &str) -> Option<Vec<Ipv4Addr>> {
        let clean = host.trim().trim_end_matches('.');
        if clean.is_empty() {
            return None;
        }
        // Endereços IP literais retornam direto sem consulta DNS.
        if let Ok(ip) = clean.parse::<IpAddr>() {
            return match ip {
                IpAddr::V4(v4) => Some(vec![v4]),
                IpAddr::V6(_) => None,
            };
        }
        // Hosts internos/locais devem ir direto para o resolver do sistema.
        let lower = clean.to_ascii_lowercase();
        if lower == "localhost" || !lower.contains('.') || lower.ends_with(".local") || lower.ends_with(".lan") {
            return None;
        }

        // 1. Cache em memória (positivo e de falhas recentes).
        let now = Instant::now();
        if let Some(entry) = self.cache.read().unwrap_or_else(PoisonError::into_inner).get(&lower) {
            if now < entry.expires_at {
                return Some(entry.ips.clone());
            }
        }
        if let Some(until) = self.failures.read().unwrap_or_else(PoisonError::into_inner).get(&lower) {
            if now < *until {
                return None;
            }
        }

        // 2. Servidores em ordem de fallback (cópia da lista: nenhuma trava durante a rede).
        let mut servers = self.servers.read().unwrap_or_else(PoisonError::into_inner).clone();
        let doh = self.doh_enabled();
        if doh {
            servers.retain(|s| DOH_SERVERS.contains(&s.rsplit_once(':').map_or(s.as_str(), |(h, _)| h)));
            if servers.is_empty() {
                servers = DOH_SERVERS.iter().map(|s| format!("{s}:53")).collect();
            }
        }
        for server in &servers {
            let answer = if doh {
                self.query_doh_a(&lower, server)
            } else {
                query_udp_a(&lower, server, self.timeout)
            };
            if let Some((ips, ttl)) = answer {
                let clamped_ttl = ttl.clamp(MIN_TTL_SECS, MAX_TTL_SECS);
                self.insert_cache(lower, ips.clone(), Duration::from_secs(clamped_ttl));
                return Some(ips);
            }
        }

        self.remember_failure(lower);
        None
    }

    fn insert_cache(&self, domain: String, ips: Vec<Ipv4Addr>, ttl: Duration) {
        let mut guard = self.cache.write().unwrap_or_else(PoisonError::into_inner);
        let now = Instant::now();
        if guard.len() >= MAX_CACHE_ENTRIES {
            guard.retain(|_, v| now < v.expires_at);
            if guard.len() >= MAX_CACHE_ENTRIES {
                // Remove um lote pequeno para abrir espaço sem alocar nada extra.
                let to_remove: Vec<String> = guard.keys().take(64).cloned().collect();
                for k in to_remove {
                    guard.remove(&k);
                }
            }
        }
        guard.insert(
            domain,
            CacheEntry {
                ips,
                expires_at: now + ttl,
            },
        );
    }

    fn remember_failure(&self, domain: String) {
        let mut guard = self.failures.write().unwrap_or_else(PoisonError::into_inner);
        let now = Instant::now();
        if guard.len() >= MAX_NEGATIVE_ENTRIES {
            guard.retain(|_, until| now < *until);
            if guard.len() >= MAX_NEGATIVE_ENTRIES {
                guard.clear();
            }
        }
        guard.insert(domain, now + NEGATIVE_TTL);
    }

    /// DoH (RFC 8484, GET com `?dns=`) no IP do servidor: `https://<ip>/dns-query`. O certificado
    /// é conferido pelo IP (Cloudflare, Google e Quad9 têm o IP no certificado).
    fn query_doh_a(&self, domain: &str, server: &str) -> Option<(Vec<Ipv4Addr>, u64)> {
        let ip = server.rsplit_once(':').map(|(h, _)| h).unwrap_or(server);
        ip.parse::<Ipv4Addr>().ok()?; // só IP: evita consultar DNS para achar o servidor de DNS
        // RFC 8484: ID 0 (a resposta é ligada ao pedido pela própria conexão HTTPS).
        let packet = build_a_query(domain, 0)?;
        let url = format!("https://{ip}/dns-query?dns={}", base64url(&packet));
        let headers = vec![("Accept".to_string(), "application/dns-message".to_string())];
        let resp = crate::http_client::get_streaming(&url, &headers, self).ok()?;
        if resp.status != 200 {
            return None;
        }
        let mut body = Vec::new();
        resp.take(MAX_DOH_RESPONSE).read_to_end(&mut body).ok()?;
        parse_a_response(&body, 0, domain)
    }
}

fn query_udp_a(domain: &str, server: &str, timeout: Duration) -> Option<(Vec<Ipv4Addr>, u64)> {
    let tid = random_u16();
    let packet = build_a_query(domain, tid)?;

    let socket = UdpSocket::bind("0.0.0.0:0").ok()?;
    socket.set_read_timeout(Some(timeout)).ok()?;
    socket.set_write_timeout(Some(timeout)).ok()?;
    // "Conectado": o sistema só entrega pacotes vindos deste servidor e porta.
    socket.connect(server).ok()?;
    socket.send(&packet).ok()?;

    let deadline = Instant::now() + timeout;
    let mut buf = [0u8; 512];
    // Ignora pacotes que não são a resposta desta pergunta (atrasados ou forjados) até o prazo.
    while Instant::now() < deadline {
        let len = socket.recv(&mut buf).ok()?;
        if let Some(answer) = parse_a_response(&buf[..len], tid, domain) {
            return Some(answer);
        }
    }
    None
}

/// Constrói pacote DNS RFC 1035 para query tipo A (1), classe IN (1), RD=1.
pub fn build_a_query(domain: &str, tid: u16) -> Option<Vec<u8>> {
    let mut pkt = Vec::with_capacity(12 + domain.len() + 6);
    pkt.extend_from_slice(&tid.to_be_bytes());
    pkt.extend_from_slice(&0x0100u16.to_be_bytes()); // Standard query, recursion desired
    pkt.extend_from_slice(&1u16.to_be_bytes()); // QDCOUNT = 1
    pkt.extend_from_slice(&0u16.to_be_bytes()); // ANCOUNT = 0
    pkt.extend_from_slice(&0u16.to_be_bytes()); // NSCOUNT = 0
    pkt.extend_from_slice(&0u16.to_be_bytes()); // ARCOUNT = 0

    if domain.len() > 253 {
        return None;
    }
    for label in domain.split('.') {
        if label.is_empty() || label.len() > 63 {
            return None;
        }
        pkt.push(label.len() as u8);
        pkt.extend_from_slice(label.as_bytes());
    }
    pkt.push(0); // fim do QNAME
    pkt.extend_from_slice(&1u16.to_be_bytes()); // QTYPE = A
    pkt.extend_from_slice(&1u16.to_be_bytes()); // QCLASS = IN
    Some(pkt)
}

/// Faz o parse da resposta DNS RFC 1035 extraindo todos os registros A (IPv4) e o menor TTL.
///
/// Só aceita a resposta (QR=1, sem erro) com o mesmo ID e a mesma pergunta: `expected_name`,
/// tipo A, classe IN.
pub fn parse_a_response(data: &[u8], expected_tid: u16, expected_name: &str) -> Option<(Vec<Ipv4Addr>, u64)> {
    if data.len() < 12 {
        return None;
    }
    let tid = u16::from_be_bytes([data[0], data[1]]);
    if tid != expected_tid {
        return None;
    }
    let flags = u16::from_be_bytes([data[2], data[3]]);
    if flags & 0x8000 == 0 {
        return None; // QR=0: é uma pergunta, não uma resposta
    }
    let rcode = flags & 0x000F;
    if rcode != 0 {
        return None;
    }
    let qdcount = u16::from_be_bytes([data[4], data[5]]) as usize;
    let ancount = u16::from_be_bytes([data[6], data[7]]) as usize;
    if qdcount != 1 || ancount == 0 {
        return None;
    }

    // A pergunta ecoada precisa ser exatamente a feita.
    let (qname, mut pos) = read_plain_name(data, 12)?;
    if !qname.eq_ignore_ascii_case(expected_name.trim_end_matches('.')) {
        return None;
    }
    if pos + 4 > data.len() {
        return None;
    }
    let qtype = u16::from_be_bytes([data[pos], data[pos + 1]]);
    let qclass = u16::from_be_bytes([data[pos + 2], data[pos + 3]]);
    if qtype != 1 || qclass != 1 {
        return None;
    }
    pos += 4;

    let mut ips = Vec::new();
    let mut min_ttl: Option<u64> = None;

    for _ in 0..ancount {
        pos = skip_dns_name(data, pos)?;
        if pos + 10 > data.len() {
            break;
        }
        let rtype = u16::from_be_bytes([data[pos], data[pos + 1]]);
        let rclass = u16::from_be_bytes([data[pos + 2], data[pos + 3]]);
        let ttl = u32::from_be_bytes([data[pos + 4], data[pos + 5], data[pos + 6], data[pos + 7]]) as u64;
        let rdlen = u16::from_be_bytes([data[pos + 8], data[pos + 9]]) as usize;
        pos += 10;

        if pos + rdlen > data.len() {
            break;
        }
        if rtype == 1 && rclass == 1 && rdlen == 4 {
            let ip = Ipv4Addr::new(data[pos], data[pos + 1], data[pos + 2], data[pos + 3]);
            ips.push(ip);
            min_ttl = Some(match min_ttl {
                Some(cur) => cur.min(ttl),
                None => ttl,
            });
        }
        pos += rdlen;
    }

    if ips.is_empty() {
        None
    } else {
        Some((ips, min_ttl.unwrap_or(MIN_TTL_SECS)))
    }
}

/// Lê um nome sem ponteiros de compressão (a pergunta vem logo após o cabeçalho).
fn read_plain_name(data: &[u8], mut pos: usize) -> Option<(String, usize)> {
    let mut name = String::new();
    for _ in 0..128 {
        let len = *data.get(pos)? as usize;
        if len == 0 {
            return Some((name, pos + 1));
        }
        if len & 0xC0 != 0 {
            return None;
        }
        let label = data.get(pos + 1..pos + 1 + len)?;
        if !name.is_empty() {
            name.push('.');
        }
        name.push_str(std::str::from_utf8(label).ok()?);
        pos += 1 + len;
    }
    None
}

fn skip_dns_name(data: &[u8], mut pos: usize) -> Option<usize> {
    let mut steps = 0;
    while pos < data.len() {
        steps += 1;
        if steps > 128 {
            return None;
        }
        let len = data[pos];
        if len == 0 {
            return Some(pos + 1);
        }
        if (len & 0xC0) == 0xC0 {
            // Ponteiro de compressão DNS (2 bytes)
            return if pos + 2 <= data.len() {
                Some(pos + 2)
            } else {
                None
            };
        }
        let step = (len as usize) + 1;
        pos = pos.checked_add(step)?;
    }
    None
}

/// Base64 "url-safe" sem `=` (RFC 4648 §5), como o DoH pede no `?dns=`.
fn base64url(data: &[u8]) -> String {
    const ALPHABET: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut out = String::with_capacity(data.len().div_ceil(3) * 4);
    for chunk in data.chunks(3) {
        let b = [chunk[0], *chunk.get(1).unwrap_or(&0), *chunk.get(2).unwrap_or(&0)];
        let n = (u32::from(b[0]) << 16) | (u32::from(b[1]) << 8) | u32::from(b[2]);
        let chars = chunk.len() + 1;
        for i in 0..chars {
            out.push(ALPHABET[((n >> (18 - 6 * i)) & 0x3F) as usize] as char);
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Resposta sintética: header + question + CNAME + A(93.184.216.34, TTL=300).
    fn sample_response(name: &str, tid: u16) -> Vec<u8> {
        let mut resp = build_a_query(name, tid).expect("query");
        resp[2] = 0x81;
        resp[3] = 0x80; // QR=1, RD=1, RA=1, RCODE=0
        resp[7] = 2; // ANCOUNT=2

        // Resposta 1: CNAME usando ponteiro 0xC00C
        resp.extend_from_slice(&[0xC0, 0x0C]);
        resp.extend_from_slice(&5u16.to_be_bytes()); // CNAME
        resp.extend_from_slice(&1u16.to_be_bytes()); // IN
        resp.extend_from_slice(&600u32.to_be_bytes()); // TTL
        resp.extend_from_slice(&4u16.to_be_bytes()); // RDLEN
        resp.extend_from_slice(&[2, b'a', b'b', 0]);

        // Resposta 2: A usando ponteiro
        resp.extend_from_slice(&[0xC0, 0x0C]);
        resp.extend_from_slice(&1u16.to_be_bytes()); // A
        resp.extend_from_slice(&1u16.to_be_bytes()); // IN
        resp.extend_from_slice(&300u32.to_be_bytes()); // TTL
        resp.extend_from_slice(&4u16.to_be_bytes()); // RDLEN
        resp.extend_from_slice(&[93, 184, 216, 34]);
        resp
    }

    #[test]
    fn builds_and_parses_dns_a_packet_with_cname_and_pointer() {
        let tid = 0x1234;
        let query = build_a_query("example.com", tid).expect("query");
        assert_eq!(&query[0..2], &[0x12, 0x34]);

        let resp = sample_response("example.com", tid);
        let (ips, ttl) = parse_a_response(&resp, tid, "example.com").expect("parsed");
        assert_eq!(ips, vec![Ipv4Addr::new(93, 184, 216, 34)]);
        assert_eq!(ttl, 300);
        // Maiúsculas no nome não importam (DNS não diferencia).
        assert!(parse_a_response(&resp, tid, "EXAMPLE.com").is_some());
    }

    #[test]
    fn rejects_wrong_id_question_or_non_response() {
        let resp = sample_response("example.com", 0x1234);
        // ID diferente
        assert!(parse_a_response(&resp, 0x4321, "example.com").is_none());
        // Resposta para outra pergunta (tentativa de envenenar o cache)
        assert!(parse_a_response(&resp, 0x1234, "banco.com.br").is_none());
        // Pacote sem QR=1 (é uma pergunta)
        let mut query_like = resp.clone();
        query_like[2] &= 0x7F;
        assert!(parse_a_response(&query_like, 0x1234, "example.com").is_none());
        // Tipo da pergunta diferente de A
        let mut wrong_type = resp.clone();
        let qtype_at = 12 + "example.com".len() + 2;
        wrong_type[qtype_at + 1] = 28; // AAAA
        assert!(parse_a_response(&wrong_type, 0x1234, "example.com").is_none());
        // Pacote truncado
        assert!(parse_a_response(&resp[..20], 0x1234, "example.com").is_none());
    }

    #[test]
    fn transaction_ids_are_not_sequential() {
        let ids: Vec<u16> = (0..8).map(|_| random_u16()).collect();
        let sequential = ids.windows(2).all(|w| w[1] == w[0].wrapping_add(1));
        assert!(!sequential);
    }

    #[test]
    fn bypasses_ip_and_local_hosts() {
        let r = DnsResolver::default();
        assert_eq!(r.resolve("10.0.2.2"), Some(vec![Ipv4Addr::new(10, 0, 2, 2)]));
        assert_eq!(r.resolve("localhost"), None);
        assert_eq!(r.resolve("teste.local"), None);
    }

    #[test]
    fn doh_skips_servers_without_http1() {
        // Só Quad9 configurado: o DoH usa a lista própria em vez de falhar sempre.
        let r = DnsResolver::new(vec!["9.9.9.9".to_string()]);
        r.set_doh(true);
        assert!(r.doh_enabled());
        assert!(!DOH_SERVERS.contains(&"9.9.9.9"));
    }

    #[test]
    fn failure_is_remembered_briefly() {
        // Servidor que não responde: a 1ª consulta falha e a 2ª nem tenta a rede.
        let r = DnsResolver::new(vec!["127.0.0.1:9".to_string()]);
        let t0 = Instant::now();
        assert_eq!(r.resolve("nao-existe.example"), None);
        let first = t0.elapsed();
        let t1 = Instant::now();
        assert_eq!(r.resolve("nao-existe.example"), None);
        assert!(t1.elapsed() < Duration::from_millis(50), "1ª {first:?}");
    }

    #[test]
    fn base64url_matches_rfc4648() {
        assert_eq!(base64url(b""), "");
        assert_eq!(base64url(b"f"), "Zg");
        assert_eq!(base64url(b"fo"), "Zm8");
        assert_eq!(base64url(b"foo"), "Zm9v");
        assert_eq!(base64url(&[0xfb, 0xff]), "-_8");
    }

    /// Rede de verdade (não roda no CI): `cargo test -- --ignored doh`.
    #[test]
    #[ignore]
    fn doh_resolves_with_ip_certificates() {
        for server in ["1.1.1.1:53", "8.8.8.8:53"] {
            let r = DnsResolver::new(vec![server.to_string()]);
            r.set_doh(true);
            let ips = r.resolve("example.com");
            assert!(ips.is_some_and(|v| !v.is_empty()), "DoH falhou em {server}");
        }
    }
}
