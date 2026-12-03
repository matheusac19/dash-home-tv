//! Cliente HTTP/1.1 + HTTPS (rustls + webpki-roots) leve e em streaming, integrado ao
//! `DnsResolver` customizado. Evita OpenSSL e tokio para manter o binário `.so` pequeno e
//! previsível em TV Boxes com 1 GB de RAM.

use std::io::{self, BufRead, BufReader, Read, Write};
use std::net::{SocketAddr, TcpStream, ToSocketAddrs};
use std::sync::Arc;
use std::time::Duration;

use crate::dns::DnsResolver;
use crate::stream_utils::{resolve_relative_url, ParsedUrl};

const MAX_REDIRECTS: usize = 5;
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
                    let mut line = String::new();
                    let n = reader.read_line(&mut line)?;
                    if n == 0 {
                        *eof = true;
                        return Ok(0);
                    }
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

    for _ in 0..=MAX_REDIRECTS {
        let parsed = ParsedUrl::parse(&current_url)
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "URL inválida"))?;

        let mut transport = connect(&parsed, dns)?;

        let mut req = String::with_capacity(256);
        req.push_str("GET ");
        req.push_str(&parsed.path_and_query());
        req.push_str(" HTTP/1.1\r\n");
        req.push_str("Host: ");
        req.push_str(&parsed.authority);
        req.push_str("\r\n");
        req.push_str("Connection: close\r\n");
        req.push_str("Accept-Encoding: identity\r\n");

        let mut has_ua = false;
        for (k, v) in headers {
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
        let mut status_line = String::new();
        let n = reader.read_line(&mut status_line)?;
        if n == 0 {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "Conexão encerrada sem resposta HTTP",
            ));
        }

        let status = status_line
            .split_whitespace()
            .nth(1)
            .and_then(|s| s.parse::<u16>().ok())
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "Status HTTP inválido"))?;

        let mut resp_headers = Vec::new();
        let mut header_line = String::new();
        loop {
            header_line.clear();
            let read = reader.read_line(&mut header_line)?;
            if read == 0 {
                break;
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
