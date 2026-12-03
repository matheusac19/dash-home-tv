//! Utilitários de stream: conversão `.ts` → `/live/...m3u8`, parsing de cabeçalhos `url|K=V`,
//! resolução de URLs relativas (RFC 3986) e reescrita de playlists HLS (`.m3u8` e `#EXT-X-KEY`).

/// Percent-encode estilo RFC 3986 (seguro para query string `?url=...`).
pub fn percent_encode(input: &str) -> String {
    let mut out = String::with_capacity(input.len() + input.len() / 3);
    for &b in input.as_bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            out.push('%');
            out.push(hex_upper(b >> 4));
            out.push(hex_upper(b & 0x0f));
        }
    }
    out
}

/// Percent-decode (mantém `+` como literal ou espaço conforme `plus_as_space`).
pub fn percent_decode(input: &str, plus_as_space: bool) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        match bytes[i] {
            b'%' if i + 2 < bytes.len() => {
                if let (Some(h), Some(l)) = (from_hex(bytes[i + 1]), from_hex(bytes[i + 2])) {
                    out.push((h << 4) | l);
                    i += 3;
                    continue;
                }
                out.push(b'%');
                i += 1;
            }
            b'+' if plus_as_space => {
                out.push(b' ');
                i += 1;
            }
            b => {
                out.push(b);
                i += 1;
            }
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn hex_upper(nibble: u8) -> char {
    match nibble {
        0..=9 => (b'0' + nibble) as char,
        _ => (b'A' + (nibble - 10)) as char,
    }
}

fn from_hex(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

/// Separa `url|User-Agent=X&Referer=Y` em `(url_limpa, headers)`.
pub fn parse_pipe_headers(full_url: &str) -> (String, Vec<(String, String)>) {
    let (base, raw_hdrs) = if let Some((u, h)) = full_url.split_once('|') {
        (u, Some(h))
    } else if let Some(idx) = full_url.find("%7C").or_else(|| full_url.find("%7c")) {
        (&full_url[..idx], Some(&full_url[idx + 3..]))
    } else {
        (full_url, None)
    };

    let mut headers = Vec::new();
    if let Some(h) = raw_hdrs {
        for pair in h.split('&') {
            if let Some((k, v)) = pair.split_once('=') {
                let key = percent_decode(k, true).trim().to_string();
                let val = percent_decode(v, false).trim().to_string();
                if !key.is_empty() && is_safe_header_value(&val) {
                    headers.push((key, val));
                }
            }
        }
    }
    (base.to_string(), headers)
}

fn is_safe_header_value(v: &str) -> bool {
    !v.is_empty() && !v.bytes().any(|b| (b < 0x20 && b != b'\t') || b == 0x7f)
}

/// Partes mínimas de uma URL HTTP(S) para resolução e parsing sem dependência externa.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedUrl {
    pub scheme: String,
    pub host: String,
    pub port: u16,
    pub authority: String,
    pub path: String,
    pub query: Option<String>,
}

impl ParsedUrl {
    pub fn parse(raw: &str) -> Option<Self> {
        let trimmed = raw.trim();
        // Caractere de controle (CR, LF, NUL...) numa URL só serve para injetar cabeçalhos.
        if trimmed.bytes().any(|b| b < 0x20 || b == 0x7f) {
            return None;
        }
        let (scheme, rest) = trimmed.split_once("://")?;
        let scheme = scheme.to_ascii_lowercase();
        if scheme != "http" && scheme != "https" {
            return None;
        }

        // Remove fragmento `#...`
        let rest = rest.split('#').next().unwrap_or(rest);
        let (authority, path_and_query) = match rest.find('/') {
            Some(idx) => (&rest[..idx], &rest[idx..]),
            None => match rest.find('?') {
                Some(q) => (&rest[..q], &rest[q..]),
                None => (rest, "/"),
            },
        };
        if authority.is_empty() {
            return None;
        }
        // Ignora userinfo@ se houver para extrair host:port
        let host_port = authority.rsplit('@').next().unwrap_or(authority);
        let default_port = if scheme == "https" { 443 } else { 80 };
        let (host, port) = if host_port.starts_with('[') {
            // IPv6 literal
            let end = host_port.find(']')?;
            let h = &host_port[1..end];
            let p = host_port[end + 1..]
                .strip_prefix(':')
                .and_then(|s| s.parse::<u16>().ok())
                .unwrap_or(default_port);
            (h.to_string(), p)
        } else if let Some((h, p_str)) = host_port.rsplit_once(':') {
            let p = p_str.parse::<u16>().ok()?;
            (h.to_string(), p)
        } else {
            (host_port.to_string(), default_port)
        };
        if host.is_empty() {
            return None;
        }

        let (path, query) = match path_and_query.split_once('?') {
            Some((p, q)) => (
                if p.is_empty() { "/".to_string() } else { p.to_string() },
                Some(q.to_string()),
            ),
            None => (
                if path_and_query.is_empty() {
                    "/".to_string()
                } else {
                    path_and_query.to_string()
                },
                None,
            ),
        };

        Some(Self {
            scheme,
            host,
            port,
            authority: authority.to_string(),
            path,
            query,
        })
    }

    pub fn origin(&self) -> String {
        format!("{}://{}", self.scheme, self.authority)
    }

    /// Caminho + query como vão na linha do pedido HTTP (espaço vira `%20`: listas reais têm
    /// nomes de arquivo com espaço, e um espaço cru quebraria a linha do pedido).
    pub fn path_and_query(&self) -> String {
        let raw = match &self.query {
            Some(q) => format!("{}?{}", self.path, q),
            None => self.path.clone(),
        };
        if raw.contains(' ') {
            raw.replace(' ', "%20")
        } else {
            raw
        }
    }
}

/// Resolve uma URL relativa (ou absoluta) contra `base_url` (equivalente a `urllib.parse.urljoin`).
pub fn resolve_relative_url(base_url: &str, relative: &str) -> String {
    let rel = relative.trim();
    if rel.is_empty() {
        return base_url.to_string();
    }
    if rel.starts_with("http://") || rel.starts_with("https://") {
        return rel.to_string();
    }
    let Some(base) = ParsedUrl::parse(base_url) else {
        return rel.to_string();
    };
    if rel.starts_with("//") {
        return format!("{}:{}", base.scheme, rel);
    }
    if rel.starts_with('/') {
        return format!("{}{}", base.origin(), rel);
    }
    if rel.starts_with('?') {
        return format!("{}{}{}", base.origin(), base.path, rel);
    }
    let dir = match base.path.rfind('/') {
        Some(idx) => &base.path[..=idx],
        None => "/",
    };
    let combined = format!("{dir}{rel}");
    let (raw_path, raw_query) = match combined.split_once('?') {
        Some((p, q)) => (p, Some(q)),
        None => (combined.as_str(), None),
    };
    let normalized = normalize_dot_segments(raw_path);
    match raw_query {
        Some(q) => format!("{}{}?{}", base.origin(), normalized, q),
        None => format!("{}{}", base.origin(), normalized),
    }
}

fn normalize_dot_segments(path: &str) -> String {
    let mut stack: Vec<&str> = Vec::new();
    let trailing_slash = path.ends_with('/');
    for seg in path.split('/') {
        match seg {
            "" | "." => {}
            ".." => {
                stack.pop();
            }
            s => stack.push(s),
        }
    }
    let mut out = String::from("/");
    out.push_str(&stack.join("/"));
    if trailing_slash && out.len() > 1 {
        out.push('/');
    }
    out
}

/// Converte URL de stream MPEG-TS/Xtream sem extensão HLS em variante `.m3u8` (`/live/...m3u8`),
/// equivalente otimizado de `convert_to_m3u8` do BrazucaPlay. Preserva cabeçalhos `|...` se existirem.
pub fn convert_to_m3u8(url: &str) -> String {
    let (clean, pipe_suffix) = if let Some((u, h)) = url.split_once('|') {
        (u, Some(format!("|{h}")))
    } else if let Some(idx) = url.find("%7C").or_else(|| url.find("%7c")) {
        (&url[..idx], Some(url[idx..].to_string()))
    } else {
        (url, None)
    };

    let lower = clean.to_ascii_lowercase();
    let slash_count = clean.bytes().filter(|&b| b == b'/').count();
    if lower.contains(".m3u8")
        || lower.contains("/hl")
        || lower.contains(".mp4")
        || lower.contains(".avi")
        || lower.contains(".mkv")
        || slash_count <= 4
    {
        return url.to_string();
    }

    let Some(parsed) = ParsedUrl::parse(clean) else {
        return url.to_string();
    };

    let origin = parsed.origin();
    let mut path = parsed.path;
    if !path.starts_with("/live/") {
        path = format!("/live{path}");
    }
    if path.to_ascii_lowercase().ends_with(".ts") {
        let new_len = path.len() - 3;
        path.truncate(new_len);
        path.push_str(".m3u8");
    } else {
        path.push_str(".m3u8");
    }

    let mut result = format!("{origin}{path}");
    if let Some(q) = parsed.query {
        result.push('?');
        result.push_str(&q);
    }
    if let Some(suffix) = pipe_suffix {
        result.push_str(&suffix);
    }
    result
}

/// Reescreve playlists HLS (`.m3u8`) para rotear segmentos/sub-playlists pelo proxy local e
/// corrigir URIs relativas em `#EXT-X-KEY` e `#EXT-X-MAP` (evitando erro em streams AES-128).
///
/// `proxy_prefix` é o começo da URL do proxy até o `url=` (com o token da sessão), por exemplo
/// `http://127.0.0.1:5000/?t=<token>&url=`.
pub fn rewrite_m3u8_playlist(
    playlist_content: &str,
    base_url: &str,
    proxy_prefix: &str,
    extra_headers_pipe: &str,
) -> String {
    let clean_base = base_url.split('|').next().unwrap_or(base_url);
    let mut out = String::with_capacity(playlist_content.len() + playlist_content.len() / 2);

    for (idx, raw_line) in playlist_content.lines().enumerate() {
        if idx > 0 {
            out.push('\n');
        }
        let line = raw_line.trim_end_matches('\r');
        let trimmed = line.trim();

        if trimmed.is_empty() {
            continue;
        }

        if trimmed.starts_with("#EXT-X-KEY") || trimmed.starts_with("#EXT-X-MAP") {
            out.push_str(&rewrite_tag_uri(trimmed, clean_base, proxy_prefix, extra_headers_pipe));
            continue;
        }

        if trimmed.starts_with('#') {
            out.push_str(line);
            continue;
        }

        if trimmed == "/" {
            out.push_str(line);
            continue;
        }

        let absolute = resolve_relative_url(clean_base, trimmed);
        if should_proxy_uri(&absolute) {
            let full = if extra_headers_pipe.is_empty() {
                absolute
            } else {
                format!("{absolute}{extra_headers_pipe}")
            };
            out.push_str(proxy_prefix);
            out.push_str(&percent_encode(&full));
        } else {
            out.push_str(&absolute);
        }
    }

    out
}

fn rewrite_tag_uri(
    line: &str,
    clean_base: &str,
    proxy_prefix: &str,
    extra_headers_pipe: &str,
) -> String {
    let Some(uri_pos) = line.find("URI=\"") else {
        return line.to_string();
    };
    let after = &line[uri_pos + 5..];
    let Some(end_quote) = after.find('"') else {
        return line.to_string();
    };
    let uri = &after[..end_quote];
    let absolute = resolve_relative_url(clean_base, uri);
    let rewritten = if extra_headers_pipe.is_empty() {
        format!("{proxy_prefix}{}", percent_encode(&absolute))
    } else {
        let full = format!("{absolute}{extra_headers_pipe}");
        format!("{proxy_prefix}{}", percent_encode(&full))
    };
    format!(
        "{}URI=\"{}\"{}",
        &line[..uri_pos],
        rewritten,
        &after[end_quote + 1..]
    )
}

fn should_proxy_uri(absolute: &str) -> bool {
    let lower = absolute.to_ascii_lowercase();
    let path = ParsedUrl::parse(&lower)
        .map(|p| p.path)
        .unwrap_or_else(|| lower.clone());
    path.ends_with(".ts")
        || path.ends_with(".m3u8")
        || path.ends_with(".mp4")
        || path.ends_with(".m4s")
        || path.ends_with(".aac")
        || path.ends_with(".key")
        || lower.contains("/hl")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn converts_ts_and_xtream_to_m3u8() {
        assert_eq!(
            convert_to_m3u8("http://srv.example:8080/user/pass/12345.ts"),
            "http://srv.example:8080/live/user/pass/12345.m3u8"
        );
        assert_eq!(
            convert_to_m3u8("http://srv.example:8080/live/user/pass/12345.ts"),
            "http://srv.example:8080/live/user/pass/12345.m3u8"
        );
        assert_eq!(
            convert_to_m3u8("http://srv.example:8080/live/user/pass/12345.m3u8"),
            "http://srv.example:8080/live/user/pass/12345.m3u8"
        );
        assert_eq!(
            convert_to_m3u8("http://srv.example:8080/user/pass/12345.ts|User-Agent=Test"),
            "http://srv.example:8080/live/user/pass/12345.m3u8|User-Agent=Test"
        );
    }

    #[test]
    fn rewrites_m3u8_segments_and_relative_key() {
        let playlist = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-KEY:METHOD=AES-128,URI=\"/keys/k1.key\"\n#EXTINF:6.0,\nseg01.ts\n";
        let out = rewrite_m3u8_playlist(
            playlist,
            "https://cdn.example/live/ch1/index.m3u8",
            "http://127.0.0.1:5000/?t=abc&url=",
            "|User-Agent=Dash",
        );
        assert!(out.contains("http://127.0.0.1:5000/?t=abc&url=https%3A%2F%2Fcdn.example%2Fkeys%2Fk1.key%7CUser-Agent%3DDash"));
        assert!(out.contains("http://127.0.0.1:5000/?t=abc&url=https%3A%2F%2Fcdn.example%2Flive%2Fch1%2Fseg01.ts%7CUser-Agent%3DDash"));
    }

    #[test]
    fn parses_pipe_headers_with_encoded_values() {
        let (u, h) = parse_pipe_headers(
            "http://10.0.2.2:8765/hdr.m3u8|User-Agent=DashTeste&Referer=http%3A%2F%2Fteste.local%2F",
        );
        assert_eq!(u, "http://10.0.2.2:8765/hdr.m3u8");
        assert_eq!(
            h,
            vec![
                ("User-Agent".to_string(), "DashTeste".to_string()),
                ("Referer".to_string(), "http://teste.local/".to_string()),
            ]
        );
    }
}
