//! Cliente HTTP/1.1 + HTTPS (rustls + webpki-roots) leve e em streaming, integrado ao
//! `DnsResolver` customizado. Evita OpenSSL e tokio para manter o binário `.so` pequeno e
//! previsível em TV Boxes com 1 GB de RAM.

use std::io::{self, BufReader, Read, Write};
use std::net::{SocketAddr, TcpStream, ToSocketAddrs};
use std::sync::Arc;
use std::time::Duration;

use crate::dns::DnsResolver;
use crate::secure::{
    is_credential_header, is_safe_header_value, is_valid_header_name, read_line_limited,
    MAX_LINE_BYTES,
};
use crate::stream_utils::{resolve_relative_url, ParsedUrl};

const MAX_REDIRECTS: usize = 5;
const MAX_RESPONSE_HEADERS: usize = 100;
const CONNECT_TIMEOUT: Duration = Duration::from_secs(6);
const IO_TIMEOUT: Duration = Duration::from_secs(10);

pub struct HttpResponse {
    pub status: u16,
    pub final_url: String,
    pub headers: Vec<(String, String)>,
    body: BodyReader,
}

impl HttpResponse {
    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(name))
            .map(|(_, v)| v.as_str())
    }

    pub fn read_to_string_limited(mut self, max_bytes: usize) -> io::Result<String> {
        let mut out = Vec::new();
        let mut buf = [0u8; 4096];
        while out.len() < max_bytes {
            let n = self.read(&mut buf)?;
            if n == 0 {
                break;
            }
            let take = n.min(max_bytes - out.len());
            out.extend_from_slice(&buf[..take]);
        }
        Ok(String::from_utf8_lossy(&out).into_owned())
    }
}

impl Read for HttpResponse {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        self.body.read(buf)
    }
}

enum Transport {
    Plain(TcpStream),
    #[cfg(feature = "tls")]
    Tls(Box<rustls::StreamOwned<rustls::ClientConnection, TcpStream>>),
}

impl Read for Transport {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        match self {
            Transport::Plain(s) => s.read(buf),
            #[cfg(feature = "tls")]
            Transport::Tls(s) => s.read(buf),
        }
    }
}

impl Write for Transport {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        match self {
            Transport::Plain(s) => s.write(buf),
            #[cfg(feature = "tls")]
            Transport::Tls(s) => s.write(buf),
        }
    }

    fn flush(&mut self) -> io::Result<()> {
        match self {
            Transport::Plain(s) => s.flush(),
            #[cfg(feature = "tls")]
            Transport::Tls(s) => s.flush(),
        }
    }
}

enum BodyReader {
    Fixed {
        reader: BufReader<Transport>,
        remaining: u64,
    },
    Chunked {
        reader: BufReader<Transport>,
        chunk_rem: usize,
        eof: bool,
    },
    UntilEof {
        reader: BufReader<Transport>,
    },
}

impl Read for BodyReader {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        match self {
            BodyReader::Fixed { reader, remaining } => {
                if *remaining == 0 {
                    return Ok(0);
                }
                let max = buf.len().min(*remaining as usize);
                let n = reader.read(&mut buf[..max])?;
                *remaining = remaining.saturating_sub(n as u64);
                Ok(n)
            }
            BodyReader::UntilEof { reader } => reader.read(buf),
            BodyReader::Chunked {
                reader,
                chunk_rem,
                eof,
            } => {
                if *eof {
                    return Ok(0);
                }
                while *chunk_rem == 0 {
                    // Linha do tamanho com teto: servidor malicioso não faz a memória crescer.
                    let Some(line) = read_line_limited(reader, MAX_LINE_BYTES)? else {
                        *eof = true;
                        return Ok(0);
                    };
                    let size_hex = line.trim().split(';').next().unwrap_or("").trim();
                    if size_hex.is_empty() {
                        continue;
                    }
                    let size = usize::from_str_radix(size_hex, 16)
                        .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "chunk inválido"))?;
                    if size == 0 {
                        *eof = true;
                        return Ok(0);
                    }
                    *chunk_rem = size;
                }
                let max = buf.len().min(*chunk_rem);
                let n = reader.read(&mut buf[..max])?;
                if n == 0 {
                    *eof = true;
                    return Ok(0);
                }
                *chunk_rem -= n;
                if *chunk_rem == 0 {
                    // Consome CRLF ao final do chunk.
                    let mut crlf = [0u8; 2];
                    let _ = reader.read_exact(&mut crlf);
                }
                Ok(n)
            }
        }
    }
}

/// Faz uma requisição HTTP(S) GET em streaming seguindo redirecionamentos e usando `dns`.
pub fn get_streaming(
    url: &str,
    headers: &[(String, String)],
    dns: &DnsResolver,
) -> io::Result<HttpResponse> {
    let mut current_url = url.to_string();
    // Só cabeçalhos bem formados seguem (nome válido, valor sem CR/LF/NUL): uma lista não
    // consegue injetar cabeçalhos nem um 2º pedido na mesma conexão.
    let mut headers: Vec<(String, String)> = headers
        .iter()
        .filter(|(k, v)| is_valid_header_name(k) && is_safe_header_value(v))
        .cloned()
        .collect();
    let mut first_host: Option<String> = None;

    for _ in 0..=MAX_REDIRECTS {
        let parsed = ParsedUrl::parse(&current_url)
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "URL inválida"))?;
        if parsed.host.bytes().any(|b| b == b' ' || b == b'/' || b == b'\\') {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "Host inválido"));
        }

        // Redirecionamento para outro servidor: credenciais (Authorization, Cookie) não vão junto.
        let host_lower = parsed.host.to_ascii_lowercase();
        match &first_host {
            None => first_host = Some(host_lower),
            Some(first) if *first != host_lower => headers.retain(|(k, _)| !is_credential_header(k)),
            Some(_) => {}
        }

        let mut transport = connect(&parsed, dns)?;

        let mut req = String::with_capacity(256);
        req.push_str("GET ");
        req.push_str(&parsed.path_and_query());
        req.push_str(" HTTP/1.1\r\n");
        // Host só com servidor[:porta]: o "usuário:senha@" de uma URL nunca vai no cabeçalho.
        req.push_str("Host: ");
        req.push_str(&host_header(&parsed));
        req.push_str("\r\n");
        req.push_str("Connection: close\r\n");
        req.push_str("Accept-Encoding: identity\r\n");

        let mut has_ua = false;
        for (k, v) in &headers {
            if k.eq_ignore_ascii_case("host")
                || k.eq_ignore_ascii_case("connection")
                || k.eq_ignore_ascii_case("accept-encoding")
            {
                continue;
            }
            if k.eq_ignore_ascii_case("user-agent") {
                has_ua = true;
            }
            req.push_str(k);
            req.push_str(": ");
            req.push_str(v);
            req.push_str("\r\n");
        }
        if !has_ua {
            req.push_str("User-Agent: Mozilla/5.0 (Linux; Android TV) DashEngine/0.1\r\n");
        }
        req.push_str("\r\n");

        transport.write_all(req.as_bytes())?;
        transport.flush()?;

        let mut reader = BufReader::with_capacity(8192, transport);
        let Some(status_line) = read_line_limited(&mut reader, MAX_LINE_BYTES)? else {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "Conexão encerrada sem resposta HTTP",
            ));
        };

        let status = status_line
            .split_whitespace()
            .nth(1)
            .and_then(|s| s.parse::<u16>().ok())
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "Status HTTP inválido"))?;

        let mut resp_headers = Vec::new();
        loop {
            let Some(header_line) = read_line_limited(&mut reader, MAX_LINE_BYTES)? else {
                break;
            };
            if resp_headers.len() >= MAX_RESPONSE_HEADERS {
                return Err(io::Error::new(io::ErrorKind::InvalidData, "Cabeçalhos HTTP demais"));
            }
            let trimmed = header_line.trim_end_matches(['\r', '\n']);
            if trimmed.is_empty() {
                break;
            }
            if let Some((k, v)) = trimmed.split_once(':') {
                resp_headers.push((k.trim().to_string(), v.trim().to_string()));
            }
        }

        if matches!(status, 301 | 302 | 303 | 307 | 308) {
            if let Some(loc) = resp_headers
                .iter()
                .find(|(k, _)| k.eq_ignore_ascii_case("location"))
                .map(|(_, v)| v.as_str())
            {
                current_url = resolve_relative_url(&current_url, loc);
                continue;
            }
        }

        let is_chunked = resp_headers.iter().any(|(k, v)| {
            k.eq_ignore_ascii_case("transfer-encoding")
                && v.to_ascii_lowercase().contains("chunked")
        });
        let content_length = resp_headers
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case("content-length"))
            .and_then(|(_, v)| v.parse::<u64>().ok());

        let body = if is_chunked {
            BodyReader::Chunked {
                reader,
                chunk_rem: 0,
                eof: false,
            }
        } else if let Some(len) = content_length {
            BodyReader::Fixed {
                reader,
                remaining: len,
            }
        } else {
            BodyReader::UntilEof { reader }
        };

        return Ok(HttpResponse {
            status,
            final_url: current_url,
            headers: resp_headers,
            body,
        });
    }

    Err(io::Error::new(
        io::ErrorKind::Other,
        "Excesso de redirecionamentos HTTP",
    ))
}

/// Valor do cabeçalho `Host`: servidor (IPv6 entre colchetes) e a porta só se não for a padrão.
fn host_header(parsed: &ParsedUrl) -> String {
    let host = if parsed.host.contains(':') {
        format!("[{}]", parsed.host)
    } else {
        parsed.host.clone()
    };
    let default_port = if parsed.scheme == "https" { 443 } else { 80 };
    if parsed.port == default_port {
        host
    } else {
        format!("{host}:{}", parsed.port)
    }
}

fn connect(parsed: &ParsedUrl, dns: &DnsResolver) -> io::Result<Transport> {
    let addrs: Vec<SocketAddr> = if let Some(ips) = dns.resolve(&parsed.host) {
        ips.into_iter()
            .map(|ip| SocketAddr::from((ip, parsed.port)))
            .collect()
    } else {
        (parsed.host.as_str(), parsed.port)
            .to_socket_addrs()?
            .collect()
    };

    let mut last_err = io::Error::new(io::ErrorKind::AddrNotAvailable, "Sem endereço para conectar");
    let mut stream_opt = None;
    for addr in addrs {
        match TcpStream::connect_timeout(&addr, CONNECT_TIMEOUT) {
            Ok(s) => {
                stream_opt = Some(s);
                break;
            }
            Err(e) => last_err = e,
        }
    }
    let stream = stream_opt.ok_or(last_err)?;
    stream.set_read_timeout(Some(IO_TIMEOUT))?;
    stream.set_write_timeout(Some(IO_TIMEOUT))?;
    let _ = stream.set_nodelay(true);

    if parsed.scheme == "https" {
        #[cfg(feature = "tls")]
        {
            let config = tls_client_config();
            let server_name = rustls_pki_types::ServerName::try_from(parsed.host.clone())
                .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "SNI inválido"))?;
            let conn = rustls::ClientConnection::new(config, server_name)
                .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;
            return Ok(Transport::Tls(Box::new(rustls::StreamOwned::new(conn, stream))));
        }
        #[cfg(not(feature = "tls"))]
        {
            return Err(io::Error::new(
                io::ErrorKind::Unsupported,
                "Suporte HTTPS desabilitado nesta compilação",
            ));
        }
    }

    Ok(Transport::Plain(stream))
}

#[cfg(feature = "tls")]
fn tls_client_config() -> Arc<rustls::ClientConfig> {
    use std::sync::OnceLock;
    static CONFIG: OnceLock<Arc<rustls::ClientConfig>> = OnceLock::new();
    CONFIG
        .get_or_init(|| {
            let root_store = rustls::RootCertStore {
                roots: webpki_roots::TLS_SERVER_ROOTS.to_vec(),
            };
            let cfg = rustls::ClientConfig::builder_with_provider(Arc::new(
                rustls::crypto::ring::default_provider(),
            ))
            .with_safe_default_protocol_versions()
            .expect("TLS versions")
            .with_root_certificates(root_store)
            .with_no_client_auth();
            Arc::new(cfg)
        })
        .clone()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;
    use std::sync::mpsc;
    use std::thread;

    /// Servidor de 1 pedido: devolve `response` e entrega o pedido recebido pelo canal.
    fn one_shot(response: String) -> (u16, mpsc::Receiver<String>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let (tx, rx) = mpsc::channel();
        thread::spawn(move || {
            let (mut s, _) = listener.accept().unwrap();
            s.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
            let mut reader = BufReader::new(s.try_clone().unwrap());
            let mut req = String::new();
            while let Ok(Some(line)) = read_line_limited(&mut reader, MAX_LINE_BYTES) {
                if line == "\r\n" {
                    break;
                }
                req.push_str(&line);
            }
            let _ = tx.send(req);
            let _ = s.write_all(response.as_bytes());
        });
        (port, rx)
    }

    const OK: &str = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok";

    #[test]
    fn drops_headers_with_line_breaks_and_keeps_userinfo_out_of_host() {
        let (port, rx) = one_shot(OK.to_string());
        let dns = DnsResolver::default();
        let headers = vec![
            ("User-Agent".to_string(), "Teste".to_string()),
            ("Referer".to_string(), "x\r\nX-Injetado: sim".to_string()),
            ("X Ruim".to_string(), "1".to_string()),
        ];
        let url = format!("http://usuario:senha@127.0.0.1:{port}/a b.m3u8");
        let resp = get_streaming(&url, &headers, &dns).unwrap();
        assert_eq!(resp.read_to_string_limited(16).unwrap(), "ok");
        let req = rx.recv().unwrap();
        assert!(req.starts_with("GET /a%20b.m3u8 HTTP/1.1\r\n"), "{req}");
        assert!(req.contains(&format!("Host: 127.0.0.1:{port}\r\n")), "{req}");
        assert!(!req.contains("senha"), "{req}");
        assert!(req.contains("User-Agent: Teste\r\n"));
        assert!(!req.contains("X-Injetado"), "{req}");
        assert!(!req.contains("X Ruim"), "{req}");
    }

    #[test]
    fn rejects_url_with_control_characters() {
        let dns = DnsResolver::default();
        assert!(get_streaming("http://127.0.0.1:9/a\r\nHost: x", &[], &dns).is_err());
    }

    #[test]
    fn credentials_do_not_follow_redirect_to_other_host() {
        // 2º servidor (outro host: "localhost" em vez de "127.0.0.1").
        let (port2, rx2) = one_shot(OK.to_string());
        let redirect = format!(
            "HTTP/1.1 302 Found\r\nLocation: http://localhost:{port2}/destino\r\nContent-Length: 0\r\n\r\n"
        );
        let (port1, rx1) = one_shot(redirect);
        let dns = DnsResolver::default();
        let headers = vec![
            ("Cookie".to_string(), "sessao=123".to_string()),
            ("Authorization".to_string(), "Bearer abc".to_string()),
            ("User-Agent".to_string(), "Teste".to_string()),
        ];
        let resp = get_streaming(&format!("http://127.0.0.1:{port1}/origem"), &headers, &dns).unwrap();
        assert_eq!(resp.status, 200);
        let first = rx1.recv().unwrap();
        assert!(first.contains("Cookie: sessao=123"));
        let second = rx2.recv().unwrap();
        assert!(!second.contains("Cookie"), "{second}");
        assert!(!second.contains("Authorization"), "{second}");
        assert!(second.contains("User-Agent: Teste"));
    }

    #[test]
    fn endless_status_line_is_an_error() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        thread::spawn(move || {
            let (mut s, _) = listener.accept().unwrap();
            let mut buf = [0u8; 1024];
            let _ = s.read(&mut buf);
            let _ = s.write_all(&vec![b'H'; 64 * 1024]);
        });
        let dns = DnsResolver::default();
        assert!(get_streaming(&format!("http://127.0.0.1:{port}/"), &[], &dns).is_err());
    }
}
