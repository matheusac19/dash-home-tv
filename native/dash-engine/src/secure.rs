//! Utilidades de segurança compartilhadas pelo motor: aleatoriedade do sistema, comparação em
//! tempo constante, leitura de linha com teto e validação de cabeçalhos HTTP.

use std::io::{self, BufRead};

/// Teto padrão de uma linha HTTP (linha de pedido/status, cabeçalho, tamanho de chunk).
pub const MAX_LINE_BYTES: usize = 8 * 1024;

/// Bytes aleatórios do sistema operacional (`getrandom`).
pub fn random_bytes<const N: usize>() -> [u8; N] {
    let mut buf = [0u8; N];
    if getrandom::getrandom(&mut buf).is_err() {
        // Sem fonte do sistema (não acontece no Android): mistura relógio e endereço da pilha.
        let seed = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0)
            ^ (&buf as *const _ as usize as u128);
        for (i, b) in buf.iter_mut().enumerate() {
            *b = (seed >> ((i % 16) * 8)) as u8 ^ (i as u8).wrapping_mul(151);
        }
    }
    buf
}

pub fn random_u16() -> u16 {
    u16::from_be_bytes(random_bytes::<2>())
}

/// Token hexadecimal de 128 bits.
pub fn random_token() -> String {
    random_bytes::<16>().iter().map(|b| format!("{b:02x}")).collect()
}

/// Compara sem sair cedo no 1º byte diferente (não vaza o token pelo tempo de resposta).
pub fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

/// Lê uma linha (até `\n`, inclusive) com no máximo `max` bytes.
/// `Ok(None)` = fim do fluxo; erro `InvalidData` se a linha passar do teto.
pub fn read_line_limited<R: BufRead + ?Sized>(reader: &mut R, max: usize) -> io::Result<Option<String>> {
    let mut out: Vec<u8> = Vec::new();
    loop {
        let available = reader.fill_buf()?;
        if available.is_empty() {
            return if out.is_empty() {
                Ok(None)
            } else {
                Ok(Some(String::from_utf8_lossy(&out).into_owned()))
            };
        }
        let (chunk, done) = match available.iter().position(|&b| b == b'\n') {
            Some(i) => (&available[..=i], true),
            None => (available, false),
        };
        if out.len() + chunk.len() > max {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "linha HTTP longa demais"));
        }
        out.extend_from_slice(chunk);
        let used = chunk.len();
        reader.consume(used);
        if done {
            return Ok(Some(String::from_utf8_lossy(&out).into_owned()));
        }
    }
}

/// Nome de cabeçalho válido (token da RFC 9110): sem espaço, `:` nem caractere de controle.
pub fn is_valid_header_name(name: &str) -> bool {
    !name.is_empty()
        && name.bytes().all(|b| {
            b.is_ascii_alphanumeric() || b"!#$%&'*+-.^_`|~".contains(&b)
        })
}

/// Valor de cabeçalho sem quebra de linha nem NUL (impede injetar cabeçalhos ou um 2º pedido).
pub fn is_safe_header_value(value: &str) -> bool {
    !value.bytes().any(|b| b == b'\r' || b == b'\n' || b == 0)
}

/// Cabeçalhos que levam credencial: não seguem num redirecionamento para outro servidor.
pub fn is_credential_header(name: &str) -> bool {
    name.eq_ignore_ascii_case("authorization")
        || name.eq_ignore_ascii_case("cookie")
        || name.eq_ignore_ascii_case("proxy-authorization")
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{BufReader, Cursor};

    #[test]
    fn tokens_are_random_and_hex() {
        let a = random_token();
        let b = random_token();
        assert_eq!(a.len(), 32);
        assert!(a.bytes().all(|c| c.is_ascii_hexdigit()));
        assert_ne!(a, b);
    }

    #[test]
    fn constant_time_eq_works() {
        assert!(constant_time_eq(b"abc", b"abc"));
        assert!(!constant_time_eq(b"abc", b"abd"));
        assert!(!constant_time_eq(b"abc", b"ab"));
    }

    #[test]
    fn line_reader_respects_limit() {
        let mut r = BufReader::new(Cursor::new(b"GET / HTTP/1.1\r\nHost: x\r\n".to_vec()));
        assert_eq!(read_line_limited(&mut r, 64).unwrap().as_deref(), Some("GET / HTTP/1.1\r\n"));
        assert_eq!(read_line_limited(&mut r, 64).unwrap().as_deref(), Some("Host: x\r\n"));
        assert_eq!(read_line_limited(&mut r, 64).unwrap(), None);

        // Linha sem fim (servidor malicioso): erro em vez de crescer a memória.
        let endless = vec![b'a'; 100_000];
        let mut r = BufReader::with_capacity(1024, Cursor::new(endless));
        assert!(read_line_limited(&mut r, MAX_LINE_BYTES).is_err());
    }

    #[test]
    fn header_validation() {
        assert!(is_valid_header_name("User-Agent"));
        assert!(!is_valid_header_name("User Agent"));
        assert!(!is_valid_header_name("X\r\nEvil"));
        assert!(!is_valid_header_name(""));
        assert!(is_safe_header_value("Mozilla/5.0 (X11)"));
        assert!(!is_safe_header_value("a\r\nHost: evil"));
        assert!(is_credential_header("Cookie"));
        assert!(!is_credential_header("Referer"));
    }
}
