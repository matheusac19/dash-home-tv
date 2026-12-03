//! Resolver DNS UDP direto com cache TTL e fallback (conversão otimizada do `DNSOverride`
//! de `codec.py`).
//!
//! - Consulta servidores públicos configuráveis (padrão: `1.1.1.1`, `8.8.8.8`, `9.9.9.9`) via UDP.
//! - Suporta compressão de nomes RFC 1035 (`0xC0`), múltiplos registros A e pula CNAME/outros.
//! - Cache em memória limitado a `MAX_CACHE_ENTRIES` para manter baixo uso de RAM em TV Boxes.
//! - Endereços IP e hosts locais (`localhost`, `.local`, sem ponto) passam direto sem rede.

use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, UdpSocket};
use std::sync::atomic::{AtomicU16, Ordering};
use std::sync::RwLock;
use std::time::{Duration, Instant};

const MIN_TTL_SECS: u64 = 60;
const MAX_TTL_SECS: u64 = 7200;
const MAX_CACHE_ENTRIES: usize = 512;
const DEFAULT_TIMEOUT_MS: u64 = 2000;

static NEXT_TX_ID: AtomicU16 = AtomicU16::new(0x4201);

#[derive(Debug, Clone)]
struct CacheEntry {
    ips: Vec<Ipv4Addr>,
    expires_at: Instant,
}

pub struct DnsResolver {
    servers: RwLock<Vec<String>>,
    cache: RwLock<HashMap<String, CacheEntry>>,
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

impl DnsResolver {
    pub fn new(servers: Vec<String>) -> Self {
        let normalized = servers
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
            .collect();
        Self {
            servers: RwLock::new(normalized),
            cache: RwLock::new(HashMap::new()),
            timeout: Duration::from_millis(DEFAULT_TIMEOUT_MS),
        }
    }

    pub fn set_servers(&self, servers: Vec<String>) {
        let normalized: Vec<String> = servers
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
            .collect();
        if !normalized.is_empty() {
            if let Ok(mut guard) = self.servers.write() {
                *guard = normalized;
            }
            self.clear_cache();
        }
    }

    pub fn clear_cache(&self) {
        if let Ok(mut guard) = self.cache.write() {
            guard.clear();
        }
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

        // 1. Consulta cache em memória.
        if let Ok(guard) = self.cache.read() {
            if let Some(entry) = guard.get(&lower) {
                if Instant::now() < entry.expires_at {
                    return Some(entry.ips.clone());
                }
            }
        }

        // 2. Consulta servidores DNS configurados em ordem de fallback.
        let servers = self
            .servers
            .read()
            .map(|g| g.clone())
            .unwrap_or_default();

        for server in &servers {
            if let Some((ips, ttl)) = query_udp_a(&lower, server, self.timeout) {
                let clamped_ttl = ttl.clamp(MIN_TTL_SECS, MAX_TTL_SECS);
                self.insert_cache(lower, ips.clone(), Duration::from_secs(clamped_ttl));
                return Some(ips);
            }
        }

        None
    }

    fn insert_cache(&self, domain: String, ips: Vec<Ipv4Addr>, ttl: Duration) {
        let Ok(mut guard) = self.cache.write() else {
            return;
        };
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
}

fn query_udp_a(domain: &str, server: &str, timeout: Duration) -> Option<(Vec<Ipv4Addr>, u64)> {
    let tid = NEXT_TX_ID.fetch_add(1, Ordering::Relaxed);
    let packet = build_a_query(domain, tid)?;

    let socket = UdpSocket::bind("0.0.0.0:0").ok()?;
    socket.set_read_timeout(Some(timeout)).ok()?;
    socket.set_write_timeout(Some(timeout)).ok()?;
    socket.send_to(&packet, server).ok()?;

    let mut buf = [0u8; 512];
    let len = socket.recv(&mut buf).ok()?;
    parse_a_response(&buf[..len], tid)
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
pub fn parse_a_response(data: &[u8], expected_tid: u16) -> Option<(Vec<Ipv4Addr>, u64)> {
    if data.len() < 12 {
        return None;
    }
    let tid = u16::from_be_bytes([data[0], data[1]]);
    if tid != expected_tid {
        return None;
    }
    let flags = u16::from_be_bytes([data[2], data[3]]);
    let rcode = flags & 0x000F;
    if rcode != 0 {
        return None;
    }
    let qdcount = u16::from_be_bytes([data[4], data[5]]) as usize;
    let ancount = u16::from_be_bytes([data[6], data[7]]) as usize;
    if ancount == 0 {
        return None;
    }

    let mut pos = 12;
    for _ in 0..qdcount {
        pos = skip_dns_name(data, pos)?;
        pos = pos.checked_add(4)?; // QTYPE + QCLASS
        if pos > data.len() {
            return None;
        }
    }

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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn builds_and_parses_dns_a_packet_with_cname_and_pointer() {
        let tid = 0x1234;
        let query = build_a_query("example.com", tid).expect("query");
        assert_eq!(&query[0..2], &[0x12, 0x34]);

        // Monta resposta sintética: header + question + CNAME + A(93.184.216.34, TTL=300)
        let mut resp = query.clone();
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

        let (ips, ttl) = parse_a_response(&resp, tid).expect("parsed");
        assert_eq!(ips, vec![Ipv4Addr::new(93, 184, 216, 34)]);
        assert_eq!(ttl, 300);
    }

    #[test]
    fn bypasses_ip_and_local_hosts() {
        let r = DnsResolver::default();
        assert_eq!(r.resolve("10.0.2.2"), Some(vec![Ipv4Addr::new(10, 0, 2, 2)]));
        assert_eq!(r.resolve("localhost"), None);
        assert_eq!(r.resolve("teste.local"), None);
    }
}
