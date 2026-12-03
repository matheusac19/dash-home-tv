//! Proxy HLS local resiliente (conversão otimizada do `ProxyHandler` / `Server` de `codec.py`).
//!
//! Melhorias em relação ao Python original:
//! - Escuta em `127.0.0.1:0` (porta livre escolhida pelo SO, sem varredura 5000..9999).
//! - Token aleatório por sessão (`?t=`): outros apps do aparelho não usam o proxy para baixar
//!   endereços arbitrários (recusado com 403 antes de qualquer acesso à rede).
//! - Linhas do pedido com teto de tamanho e cabeçalhos do player filtrados.
//! - Sem vazamento de URL/headers em logs.
//! - Memória estritamente limitada para TV Box de 1 GB: no máximo `MAX_CACHED_STREAMS` chaves
//!   × `MAX_CHUNKS_PER_STREAM` chunks de 8 KB (~1 MB teto) e limite de `MAX_CONCURRENT_CONNS`.
//! - Reescreve playlists `.m3u8` (segmentos relativos + `#EXT-X-KEY` e `#EXT-X-MAP`).
//! - Retry automático com rotação de `User-Agent` e fallback para os últimos fragmentos em cache.

use std::collections::{HashMap, VecDeque};
use std::io::{BufReader, Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, PoisonError, RwLock};
use std::thread::{self, JoinHandle};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use crate::dns::DnsResolver;
use crate::http_client::get_streaming;
use crate::secure::{
    constant_time_eq, is_safe_header_value, is_valid_header_name, random_token, read_line_limited,
    MAX_LINE_BYTES,
};
use crate::stream_utils::{
    parse_pipe_headers, percent_decode, percent_encode, rewrite_m3u8_playlist, ParsedUrl,
};

const DEFAULT_UA: &str = "Mozilla/5.0 (Linux; Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/148.0.0.0 Safari/537.36";
const MAX_RETRIES: usize = 4;
const MAX_CONCURRENT_CONNS: usize = 16;
const MAX_CACHED_STREAMS: usize = 8;
const MAX_CHUNKS_PER_STREAM: usize = 16;
const CHUNK_SIZE: usize = 8192;
const MAX_PLAYLIST_BYTES: usize = 2 * 1024 * 1024;
const MAX_REQUEST_HEADERS: usize = 64;

#[derive(Default)]
struct ProxyState {
    /// Ring-buffer dos últimos chunks por stream (teto ~1 MB total).
    segment_cache: RwLock<HashMap<String, VecDeque<Vec<u8>>>>,
    /// User-Agent rotacionado após erro/bloqueio (equivalente a `AGENT_OF_CHAOS`).
    rotated_ua: RwLock<HashMap<String, String>>,
    /// Contador de conexões concorrentes para evitar explosão de threads em 1 GB de RAM.
    active_conns: AtomicUsize,
}

impl ProxyState {
    fn push_chunk(&self, key: &str, chunk: Vec<u8>) {
        let mut map = self.segment_cache.write().unwrap_or_else(PoisonError::into_inner);
        if !map.contains_key(key) && map.len() >= MAX_CACHED_STREAMS {
            if let Some(evict) = map.keys().next().cloned() {
                map.remove(&evict);
            }
        }
        let deque = map.entry(key.to_string()).or_default();
        if deque.len() >= MAX_CHUNKS_PER_STREAM {
            deque.pop_front();
        }
        deque.push_back(chunk);
    }

    fn tail_chunks(&self, key: &str, count: usize) -> Option<Vec<Vec<u8>>> {
        let map = self.segment_cache.read().unwrap_or_else(PoisonError::into_inner);
        let deque = map.get(key)?;
        if deque.is_empty() {
            return None;
        }
        let skip = deque.len().saturating_sub(count);
        Some(deque.iter().skip(skip).cloned().collect())
    }

    fn clear_cache(&self) {
        self.segment_cache.write().unwrap_or_else(PoisonError::into_inner).clear();
        self.rotated_ua.write().unwrap_or_else(PoisonError::into_inner).clear();
    }
}

pub struct HlsProxyServer {
    addr: SocketAddr,
    /// Token da sessão: só quem recebeu a URL do app (o player) consegue usar o proxy.
    token: String,
    running: Arc<AtomicBool>,
    state: Arc<ProxyState>,
    thread: Mutex<Option<JoinHandle<()>>>,
}

impl HlsProxyServer {
    /// Inicia o servidor proxy local em `127.0.0.1:0` (porta livre escolhida pelo SO).
    pub fn start(dns: Arc<DnsResolver>) -> std::io::Result<Self> {
        let listener = TcpListener::bind("127.0.0.1:0")?;
        let addr = listener.local_addr()?;
        listener.set_nonblocking(false)?;

        let running = Arc::new(AtomicBool::new(true));
        let state = Arc::new(ProxyState::default());
        let token = random_token();

        let r_flag = Arc::clone(&running);
        let s_ref = Arc::clone(&state);
        let prefix = proxy_prefix(addr.port(), &token);
        let token_c = token.clone();

        let handle = thread::Builder::new()
            .name("dash-hls-proxy".to_string())
            .stack_size(256 * 1024)
            .spawn(move || {
                for incoming in listener.incoming() {
                    if !r_flag.load(Ordering::Relaxed) {
                        break;
                    }
                    let Ok(stream) = incoming else {
                        continue;
                    };
                    let prev = s_ref.active_conns.fetch_add(1, Ordering::AcqRel);
                    if prev >= MAX_CONCURRENT_CONNS {
                        s_ref.active_conns.fetch_sub(1, Ordering::AcqRel);
                        let _ = write_error(stream, 503, "Service Unavailable");
                        continue;
                    }
                    let st = Arc::clone(&s_ref);
                    let dns_c = Arc::clone(&dns);
                    let prefix_c = prefix.clone();
                    let token_cc = token_c.clone();
                    let spawned = thread::Builder::new()
                        .name("dash-hls-conn".to_string())
                        .stack_size(256 * 1024)
                        .spawn(move || {
                            // Libera a vaga mesmo se a conexão terminar em panic.
                            let _slot = ConnSlot(&st.active_conns);
                            handle_client(stream, &token_cc, &prefix_c, &st, &dns_c);
                        });
                    if spawned.is_err() {
                        s_ref.active_conns.fetch_sub(1, Ordering::AcqRel);
                    }
                }
            })?;

        Ok(Self {
            addr,
            token,
            running,
            state,
            thread: Mutex::new(Some(handle)),
        })
    }

    pub fn port(&self) -> u16 {
        self.addr.port()
    }

    /// Começo das URLs do proxy, até o `url=` (com o token da sessão).
    pub fn base_url(&self) -> String {
        proxy_prefix(self.addr.port(), &self.token)
    }

    /// Monta a URL local do proxy para `target_url` (com cabeçalhos `|...` se existirem).
    pub fn wrap_url(&self, target_url: &str) -> String {
        format!("{}{}", self.base_url(), percent_encode(target_url))
    }

    /// Libera o ring-buffer de segmentos (chamado em `onTrimMemory`).
    pub fn clear_cache(&self) {
        self.state.clear_cache();
    }

    pub fn stop(&self) {
        if self.running.swap(false, Ordering::SeqCst) {
            // Acorda `listener.incoming()` com uma conexão loopback rápida.
            let _ = TcpStream::connect_timeout(&self.addr, Duration::from_millis(200));
        }
        let handle = self.thread.lock().unwrap_or_else(PoisonError::into_inner).take();
        if let Some(h) = handle {
            let _ = h.join();
        }
        self.state.clear_cache();
    }
}

impl Drop for HlsProxyServer {
    fn drop(&mut self) {
        self.stop();
    }
}

/// Devolve a vaga de conexão ao sair (inclusive em panic).
struct ConnSlot<'a>(&'a AtomicUsize);

impl Drop for ConnSlot<'_> {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}

fn proxy_prefix(port: u16, token: &str) -> String {
    format!("http://127.0.0.1:{port}/?t={token}&url=")
}

fn handle_client(
    mut conn: TcpStream,
    token: &str,
    proxy_prefix: &str,
    state: &ProxyState,
    dns: &DnsResolver,
) {
    let _ = conn.set_read_timeout(Some(Duration::from_secs(5)));
    let _ = conn.set_write_timeout(Some(Duration::from_secs(10)));

    let mut req_headers = Vec::new();
    let request_path = {
        let mut reader = BufReader::new(&mut conn);
        let Ok(Some(first_line)) = read_line_limited(&mut reader, MAX_LINE_BYTES) else {
            return;
        };
        let mut parts = first_line.split_whitespace();
        let _method = parts.next();
        let Some(path) = parts.next() else {
            return;
        };
        let path_owned = path.to_string();

        // Token conferido antes de ler o resto e antes de qualquer acesso à rede.
        let token_ok = extract_query_param(&path_owned, "t")
            .is_some_and(|t| constant_time_eq(t.as_bytes(), token.as_bytes()));
        if !token_ok {
            drop(reader);
            let _ = write_error(conn, 403, "Forbidden");
            return;
        }

        for _ in 0..MAX_REQUEST_HEADERS {
            let Ok(Some(line)) = read_line_limited(&mut reader, MAX_LINE_BYTES) else {
                break;
            };
            let trimmed = line.trim_end_matches(['\r', '\n']);
            if trimmed.is_empty() {
                break;
            }
            if let Some((k, v)) = trimmed.split_once(':') {
                let key = k.trim();
                let value = v.trim();
                if !key.eq_ignore_ascii_case("host")
                    && !key.eq_ignore_ascii_case("connection")
                    && is_valid_header_name(key)
                    && is_safe_header_value(value)
                {
                    req_headers.push((key.to_string(), value.to_string()));
                }
            }
        }
        path_owned
    };

    let Some(full_url) = extract_query_param(&request_path, "url") else {
        let _ = write_error(conn, 400, "Bad Request");
        return;
    };

    let (clean_url, extra_headers) = parse_pipe_headers(&full_url);
    if ParsedUrl::parse(&clean_url).is_none() {
        let _ = write_error(conn, 400, "Bad Request");
        return;
    }

    let extra_pipe = full_url
        .split_once('|')
        .map(|(_, h)| format!("|{h}"))
        .unwrap_or_default();

    // Mescla cabeçalhos recebidos do player + cabeçalhos explícitos no pipe `|...`.
    let mut merged: Vec<(String, String)> = req_headers;
    for (ek, ev) in extra_headers {
        merged.retain(|(k, _)| !k.eq_ignore_ascii_case(&ek));
        merged.push((ek, ev));
    }
    if !merged.iter().any(|(k, _)| k.eq_ignore_ascii_case("user-agent")) {
        merged.push(("User-Agent".to_string(), DEFAULT_UA.to_string()));
    }

    let original_ua = merged
        .iter()
        .find(|(k, _)| k.eq_ignore_ascii_case("user-agent"))
        .map(|(_, v)| v.clone())
        .unwrap_or_else(|| DEFAULT_UA.to_string());

    for attempt in 0..MAX_RETRIES {
        let ua_to_use = state
            .rotated_ua
            .read()
            .ok()
            .and_then(|m| m.get(&clean_url).cloned())
            .unwrap_or_else(|| original_ua.clone());

        merged.retain(|(k, _)| !k.eq_ignore_ascii_case("user-agent"));
        merged.push(("User-Agent".to_string(), ua_to_use));

        match get_streaming(&clean_url, &merged, dns) {
            Ok(mut resp) if resp.status == 200 || resp.status == 206 => {
                if let Ok(mut m) = state.rotated_ua.write() {
                    m.remove(&clean_url);
                }
                let ctype = resp
                    .header("content-type")
                    .unwrap_or("")
                    .to_ascii_lowercase();
                let url_path = ParsedUrl::parse(&resp.final_url)
                    .map(|p| p.path.to_ascii_lowercase())
                    .unwrap_or_default();

                let is_m3u8 = ctype.contains("mpegurl")
                    || url_path.ends_with(".m3u8")
                    || url_path.ends_with(".m3u");

                if is_m3u8 {
                    let final_url = resp.final_url.clone();
                    let Ok(playlist) = resp.read_to_string_limited(MAX_PLAYLIST_BYTES) else {
                        continue;
                    };
                    let rewritten = rewrite_m3u8_playlist(
                        &playlist,
                        &final_url,
                        proxy_prefix,
                        &extra_pipe,
                    );
                    let body = rewritten.as_bytes();
                    let header = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/x-mpegURL\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        body.len()
                    );
                    let _ = conn.write_all(header.as_bytes());
                    let _ = conn.write_all(body);
                    let _ = conn.flush();
                    return;
                }

                // Segmento de vídeo (.ts, .mp4, .m4s, .aac, .key, /hl ou qualquer stream binário).
                let out_ctype = if url_path.ends_with(".mp4") || ctype.contains("video/mp4") {
                    "video/mp4"
                } else if url_path.ends_with(".key") || ctype.contains("octet-stream") {
                    "application/octet-stream"
                } else {
                    "video/mp2t"
                };

                let status_text = if resp.status == 206 {
                    "Partial Content"
                } else {
                    "OK"
                };
                let mut hdr_out = format!(
                    "HTTP/1.1 {} {}\r\nContent-Type: {}\r\nConnection: close\r\n",
                    resp.status, status_text, out_ctype
                );
                for passthrough in ["Content-Length", "Accept-Ranges", "Content-Range"] {
                    if let Some(val) = resp.header(passthrough) {
                        hdr_out.push_str(passthrough);
                        hdr_out.push_str(": ");
                        hdr_out.push_str(val);
                        hdr_out.push_str("\r\n");
                    }
                }
                hdr_out.push_str("\r\n");

                if conn.write_all(hdr_out.as_bytes()).is_err() {
                    return;
                }

                let mut buf = [0u8; CHUNK_SIZE];
                loop {
                    match resp.read(&mut buf) {
                        Ok(0) => break,
                        Ok(n) => {
                            let slice = &buf[..n];
                            state.push_chunk(&clean_url, slice.to_vec());
                            if conn.write_all(slice).is_err() {
                                return;
                            }
                        }
                        Err(_) => {
                            // Queda no meio do stream: tenta entregar últimos fragmentos do cache.
                            if let Some(cached) = state.tail_chunks(&clean_url, 5) {
                                for chunk in cached {
                                    if conn.write_all(&chunk).is_err() {
                                        break;
                                    }
                                }
                            }
                            break;
                        }
                    }
                }
                let _ = conn.flush();
                return;
            }
            _ => {
                // Rotaciona User-Agent para próxima tentativa (`AGENT_OF_CHAOS`).
                let next_ua = generate_rotated_ua(attempt);
                if let Ok(mut m) = state.rotated_ua.write() {
                    if m.len() >= 64 {
                        m.clear();
                    }
                    m.insert(clean_url.clone(), next_ua);
                }

                // Se já temos fragmentos em cache para essa URL, devolve imediatamente.
                if let Some(cached) = state.tail_chunks(&clean_url, 5) {
                    let out_ctype = if clean_url.to_ascii_lowercase().ends_with(".mp4") {
                        "video/mp4"
                    } else {
                        "video/mp2t"
                    };
                    let hdr = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: {out_ctype}\r\nConnection: close\r\n\r\n"
                    );
                    if conn.write_all(hdr.as_bytes()).is_ok() {
                        for chunk in cached {
                            if conn.write_all(&chunk).is_err() {
                                break;
                            }
                        }
                    }
                    return;
                }

                if attempt + 1 < MAX_RETRIES {
                    thread::sleep(Duration::from_millis(250 * (attempt as u64 + 1)));
                }
            }
        }
    }

    let _ = write_error(conn, 502, "Bad Gateway");
}

fn extract_query_param(path: &str, name: &str) -> Option<String> {
    let (_, query) = path.split_once('?')?;
    for pair in query.split('&') {
        if let Some((k, v)) = pair.split_once('=') {
            if k == name {
                return Some(percent_decode(v, true));
            }
        }
    }
    None
}

fn generate_rotated_ua(attempt: usize) -> String {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.subsec_nanos())
        .unwrap_or(0);
    format!("Mozilla/5.0 (Linux; Android 13) Dash/{nanos:08x}-{attempt}")
}

fn write_error(mut conn: TcpStream, code: u16, msg: &str) -> std::io::Result<()> {
    let body = format!("{{\"error\":\"{msg}\"}}");
    let resp = format!(
        "HTTP/1.1 {code} {msg}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    conn.write_all(resp.as_bytes())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::BufRead;

    #[test]
    fn proxy_state_ring_buffer_is_bounded() {
        let state = ProxyState::default();
        for i in 0..(MAX_CHUNKS_PER_STREAM + 5) {
            state.push_chunk("http://ex.com/a.ts", vec![i as u8; 16]);
        }
        let tail = state.tail_chunks("http://ex.com/a.ts", 5).unwrap();
        assert_eq!(tail.len(), 5);
        assert_eq!(tail[4][0], (MAX_CHUNKS_PER_STREAM + 4) as u8);
        state.clear_cache();
        assert!(state.tail_chunks("http://ex.com/a.ts", 5).is_none());
    }

    /// Pedido cru ao proxy; devolve a linha de status.
    fn raw_status(port: u16, path: &str) -> String {
        let mut s = TcpStream::connect(("127.0.0.1", port)).unwrap();
        s.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
        write!(s, "GET {path} HTTP/1.1\r\nHost: x\r\n\r\n").unwrap();
        let mut out = String::new();
        let _ = s.read_to_string(&mut out);
        out.lines().next().unwrap_or("").to_string()
    }

    #[test]
    fn rejects_requests_without_the_session_token() {
        let dns = Arc::new(DnsResolver::default());
        let proxy = HlsProxyServer::start(dns).unwrap();
        let port = proxy.port();
        let target = percent_encode("http://127.0.0.1:9/qualquer.m3u8");
        // Outro app do aparelho, sem o token: recusado antes de qualquer acesso à rede.
        assert!(raw_status(port, &format!("/?url={target}")).contains("403"));
        assert!(raw_status(port, &format!("/?t=errado&url={target}")).contains("403"));
        let wrong_len = "0".repeat(proxy.token.len());
        assert!(raw_status(port, &format!("/?t={wrong_len}&url={target}")).contains("403"));
        // A URL montada pelo app traz o token certo.
        assert!(proxy.wrap_url("http://x/a.m3u8").contains(&format!("?t={}&url=", proxy.token)));
        proxy.stop();
    }

    #[test]
    fn endless_request_line_is_cut() {
        let dns = Arc::new(DnsResolver::default());
        let proxy = HlsProxyServer::start(dns).unwrap();
        let mut s = TcpStream::connect(("127.0.0.1", proxy.port())).unwrap();
        s.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
        // 64 KB sem quebra de linha: o proxy fecha a conexão em vez de acumular.
        let _ = s.write_all(&vec![b'A'; 64 * 1024]);
        let mut out = Vec::new();
        let _ = s.read_to_end(&mut out);
        assert!(out.is_empty());
        proxy.stop();
    }

    #[test]
    fn extracts_url_query_param() {
        assert_eq!(
            extract_query_param("/?url=http%3A%2F%2Fex.com%2Fa.m3u8%7CUser-Agent%3DX", "url").as_deref(),
            Some("http://ex.com/a.m3u8|User-Agent=X")
        );
    }

    #[test]
    fn proxies_and_rewrites_m3u8_and_streams_ts_segment() {
        // Sobe servidor upstream falso em 127.0.0.1:0
        let upstream = TcpListener::bind("127.0.0.1:0").unwrap();
        let up_port = upstream.local_addr().unwrap().port();

        let up_thread = thread::spawn(move || {
            for _ in 0..2 {
                let (mut s, _) = upstream.accept().unwrap();
                let _ = s.set_read_timeout(Some(Duration::from_secs(5)));
                let _ = s.set_write_timeout(Some(Duration::from_secs(5)));
                let mut saw_custom_ua = false;
                let req_line = {
                    let mut reader = BufReader::new(&mut s);
                    let mut first = String::new();
                    reader.read_line(&mut first).unwrap();
                    let mut line = String::new();
                    loop {
                        line.clear();
                        if reader.read_line(&mut line).unwrap() == 0 || line == "\r\n" {
                            break;
                        }
                        if line.to_ascii_lowercase().contains("user-agent: customplayer") {
                            saw_custom_ua = true;
                        }
                    }
                    first
                };
                if req_line.contains("/live.m3u8") {
                    assert!(saw_custom_ua, "proxy deve repassar User-Agent do pipe");
                    let body = "#EXTM3U\n#EXTINF:4.0,\nseg1.ts\n";
                    let resp = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                        body.len()
                    );
                    s.write_all(resp.as_bytes()).unwrap();
                } else if req_line.contains("/seg1.ts") {
                    assert!(saw_custom_ua, "segmento reescrito deve manter User-Agent do pipe");
                    let payload = b"FAKE_TS_DATA_123456";
                    let resp = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        payload.len()
                    );
                    s.write_all(resp.as_bytes()).unwrap();
                    s.write_all(payload).unwrap();
                }
            }
        });

        let dns = Arc::new(DnsResolver::default());
        let proxy = HlsProxyServer::start(Arc::clone(&dns)).unwrap();
        let target = format!("http://127.0.0.1:{up_port}/live.m3u8|User-Agent=CustomPlayer");
        let proxied_url = proxy.wrap_url(&target);

        let resp = get_streaming(&proxied_url, &[], &dns).unwrap();
        assert_eq!(resp.status, 200);
        let rewritten = resp.read_to_string_limited(65536).unwrap();
        let seg_line = rewritten
            .lines()
            .find(|l| l.starts_with("http://127.0.0.1:"))
            .expect("segmento reescrito")
            .to_string();

        let seg_resp = get_streaming(&seg_line, &[], &dns).unwrap();
        assert_eq!(seg_resp.status, 200);
        let seg_body = seg_resp.read_to_string_limited(65536).unwrap();
        assert_eq!(seg_body, "FAKE_TS_DATA_123456");

        proxy.stop();
        let _ = up_thread.join();
    }
}
