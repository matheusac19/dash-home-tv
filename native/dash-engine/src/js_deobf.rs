//! Desofuscadores de JavaScript convertidos do BrazucaPlay (`jsunpack.py`, `jsunhunt.py` e
//! `StringCharCode`) sem dependência de regex ou interpretador JS.

const ALPHABET_62: &str = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
const ALPHABET_64: &str = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ+/";
const ALPHABET_95: &str = " !\"#$%&'()*+,-./0123456789:;<=>?@ABCDEFGHIJKLMNOPQRSTUVWXYZ[\\]^_`abcdefghijklmnopqrstuvwxyz{|}~";

/// Detecta código ofuscado pelo Dean Edwards P.A.C.K.E.R. (`eval(function(p,a,c,k,e,...`).
pub fn detect_packer(source: &str) -> bool {
    find_packer_start(source).is_some()
}

fn find_packer_start(source: &str) -> Option<usize> {
    let bytes = source.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        if source[i..].starts_with("eval") {
            let mut j = i + 4;
            j = skip_spaces(bytes, j);
            if bytes.get(j) == Some(&b'(') {
                j = skip_spaces(bytes, j + 1);
                if source[j..].starts_with("function") {
                    j = skip_spaces(bytes, j + 8);
                    if bytes.get(j) == Some(&b'(') {
                        let rest = &source[j + 1..];
                        let compact: String = rest
                            .chars()
                            .take(32)
                            .filter(|c| !c.is_ascii_whitespace())
                            .collect();
                        if compact.starts_with("p,a,c,k,e,") {
                            return Some(i);
                        }
                    }
                }
            }
        }
        i += 1;
    }
    None
}

fn skip_spaces(bytes: &[u8], mut idx: usize) -> usize {
    while idx < bytes.len() && bytes[idx] == b' ' {
        idx += 1;
    }
    idx
}

/// Descompacta JavaScript ofuscado com P.A.C.K.E.R.
pub fn unpack_packer(source: &str) -> Result<String, String> {
    let start = find_packer_start(source).ok_or_else(|| "P.A.C.K.E.R. não detectado".to_string())?;
    let begin_str = &source[..start];
    let tail = &source[start..];

    let end_str = if let Some(idx) = tail.find("')))") {
        &tail[idx + 4..]
    } else if let Some(idx) = tail.find("}))") {
        &tail[idx + 3..]
    } else {
        ""
    };

    let (payload_raw, symtab, radix, count) = extract_packer_args(tail)?;
    if count != symtab.len() {
        return Err(format!(
            "Tabela de símbolos P.A.C.K.E.R. inconsistente (esperado {count}, encontrado {})",
            symtab.len()
        ));
    }

    let payload = payload_raw.replace("\\\\", "\\").replace("\\'", "'");
    let mut replaced = String::with_capacity(payload.len() * 2);
    let bytes = payload.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        if is_word_byte(bytes[i]) {
            let word_start = i;
            while i < bytes.len() && is_word_byte(bytes[i]) {
                i += 1;
            }
            let word = &payload[word_start..i];
            if let Some(idx) = unbase(word, radix) {
                if let Some(sym) = symtab.get(idx) {
                    if !sym.is_empty() {
                        replaced.push_str(sym);
                        continue;
                    }
                }
            }
            replaced.push_str(word);
        } else {
            let ch = payload[i..].chars().next().unwrap();
            replaced.push(ch);
            i += ch.len_utf8();
        }
    }

    Ok(replace_string_table(&replaced, begin_str, end_str))
}

fn is_word_byte(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b == b'_'
}

fn extract_packer_args(source: &str) -> Result<(String, Vec<String>, usize, usize), String> {
    let marker = "}('";
    let start = source
        .find(marker)
        .ok_or_else(|| "Estrutura P.A.C.K.E.R. inválida (marcador inicial ausente)".to_string())?
        + marker.len();

    let split_marker = "'.split('|')";
    let split_pos = source[start..]
        .rfind(split_marker)
        .ok_or_else(|| "Estrutura P.A.C.K.E.R. inválida (.split('|') ausente)".to_string())?
        + start;

    let inner = &source[start..split_pos];
    // Formato de `inner`: `<payload>', <radix>, <count>, '<symtab>`
    // Acha o início da symtab (`'` precedido por vírgula e espaços) de trás para frente.
    let sym_quote = find_symtab_quote(inner)
        .ok_or_else(|| "Estrutura P.A.C.K.E.R. inválida (symtab ausente)".to_string())?;
    let symtab_str = &inner[sym_quote + 1..];
    let before_sym = inner[..sym_quote].trim_end();
    let before_sym = before_sym
        .strip_suffix(',')
        .ok_or_else(|| "Vírgula ausente antes da symtab".to_string())?
        .trim_end();

    let comma2 = before_sym
        .rfind(',')
        .ok_or_else(|| "Vírgula ausente antes do count".to_string())?;
    let count_str = before_sym[comma2 + 1..].trim();
    let count: usize = count_str
        .parse()
        .map_err(|_| format!("Count inválido: {count_str}"))?;

    let before_count = before_sym[..comma2].trim_end();
    let comma1 = before_count
        .rfind(',')
        .ok_or_else(|| "Vírgula ausente antes do radix".to_string())?;
    let radix_str = before_count[comma1 + 1..].trim();
    let radix: usize = if radix_str == "[]" {
        62
    } else {
        radix_str
            .parse()
            .map_err(|_| format!("Radix inválido: {radix_str}"))?
    };

    let payload_part = before_count[..comma1].trim_end();
    let payload = payload_part
        .strip_suffix('\'')
        .ok_or_else(|| "Aspa de fechamento do payload ausente".to_string())?;

    let symtab = symtab_str.split('|').map(|s| s.to_string()).collect();
    Ok((payload.to_string(), symtab, radix, count))
}

fn find_symtab_quote(inner: &str) -> Option<usize> {
    let bytes = inner.as_bytes();
    let mut i = bytes.len();
    while i > 0 {
        i -= 1;
        if bytes[i] == b'\'' {
            // Verifica se não está escapada e se antes (ignorando espaços) há vírgula
            let mut slashes = 0;
            let mut k = i;
            while k > 0 && bytes[k - 1] == b'\\' {
                slashes += 1;
                k -= 1;
            }
            if slashes % 2 == 1 {
                continue;
            }
            let prefix = inner[..i].trim_end();
            if prefix.ends_with(',') {
                return Some(i);
            }
        }
    }
    None
}

fn unbase(word: &str, base: usize) -> Option<usize> {
    if (2..=36).contains(&base) {
        return usize::from_str_radix(word, base as u32).ok();
    }
    let alphabet = if base <= 62 {
        &ALPHABET_62[..base]
    } else if base == 95 {
        ALPHABET_95
    } else {
        return None;
    };
    let mut acc: usize = 0;
    for ch in word.chars() {
        let digit = alphabet.find(ch)?;
        acc = acc.checked_mul(base)?.checked_add(digit)?;
    }
    Some(acc)
}

fn replace_string_table(source: &str, begin_str: &str, end_str: &str) -> String {
    // Procura `var _xxx=["a","b"];`
    if let Some(var_pos) = source.find("var ") {
        let rest = &source[var_pos + 4..];
        let trimmed = rest.trim_start();
        if trimmed.starts_with('_') {
            if let Some(eq_pos) = trimmed.find("=[\"") {
                let var_name = trimmed[..eq_pos].trim();
                let after_eq = &trimmed[eq_pos + 3..];
                if let Some(end_arr) = after_eq.find("\"];") {
                    let entries_raw = &after_eq[..end_arr];
                    let entries: Vec<&str> = entries_raw.split("\",\"").collect();
                    let prefix_len = (var_pos + 4)
                        + (rest.len() - trimmed.len())
                        + eq_pos
                        + 3
                        + end_arr
                        + 3;
                    let mut out = source[prefix_len..].to_string();
                    for (idx, val) in entries.iter().enumerate() {
                        let needle = format!("{var_name}[{idx}]");
                        let replacement = format!("\"{val}\"");
                        out = out.replace(&needle, &replacement);
                    }
                    return out;
                }
            }
        }
    }
    format!("{begin_str}{source}{end_str}")
}

/// Detecta código ofuscado com H.U.N.T.E.R. (`eval(function(h,u,n,t,e,r`).
pub fn detect_hunter(source: &str) -> bool {
    let compact: String = source.chars().filter(|c| *c != ' ').collect();
    compact.contains("eval(function(h,u,n,t,e,r")
}

/// Desofusca código JavaScript H.U.N.T.E.R.
pub fn unhunt_hunter(source: &str) -> Result<String, String> {
    let (payload, n, t, e) = extract_hunter_args(source)?;
    let n_chars: Vec<char> = n.chars().collect();
    let delimiter = *n_chars
        .get(e)
        .ok_or_else(|| "Índice delimitador H.U.N.T.E.R. inválido".to_string())?;

    let mut out = String::new();
    let payload_chars: Vec<char> = payload.chars().collect();
    let mut i = 0;
    while i < payload_chars.len() {
        let mut token = String::new();
        while i < payload_chars.len() && payload_chars[i] != delimiter {
            token.push(payload_chars[i]);
            i += 1;
        }
        i += 1; // pula delimitador

        if token.is_empty() {
            continue;
        }
        let mut digits = String::with_capacity(token.len());
        for ch in token.chars() {
            if let Some(pos) = n_chars.iter().position(|&c| c == ch) {
                digits.push_str(&pos.to_string());
            } else {
                digits.push(ch);
            }
        }
        let val = dehunt(&digits, e, 10)?;
        let code_point = val
            .checked_sub(t)
            .ok_or_else(|| "Overflow no offset H.U.N.T.E.R.".to_string())?;
        let decoded = char::from_u32(code_point as u32)
            .ok_or_else(|| format!("Code point inválido: {code_point}"))?;
        out.push(decoded);
    }
    Ok(out)
}

fn dehunt(d: &str, base_from: usize, base_to: usize) -> Result<usize, String> {
    let from_alpha = &ALPHABET_64[..base_from.min(ALPHABET_64.len())];
    let to_alpha = &ALPHABET_64[..base_to.min(ALPHABET_64.len())];

    let mut total: usize = 0;
    let mut power: usize = 1;
    for ch in d.chars().rev() {
        let digit = from_alpha
            .find(ch)
            .ok_or_else(|| format!("Dígito inválido no dehunt: '{ch}'"))?;
        total = total
            .checked_add(digit.checked_mul(power).ok_or("Overflow dehunt")?)
            .ok_or("Overflow dehunt")?;
        power = power.saturating_mul(base_from);
    }

    if base_to == 10 {
        return Ok(total);
    }

    let mut k = String::new();
    let mut j = total;
    while j > 0 {
        k.insert(0, to_alpha.as_bytes()[j % base_to] as char);
        j /= base_to;
    }
    k.parse::<usize>()
        .map_err(|_| "Falha ao converter resultado dehunt".to_string())
}

fn extract_hunter_args(source: &str) -> Result<(String, String, usize, usize), String> {
    let func_pos = source
        .find("(h")
        .ok_or_else(|| "Assinatura H.U.N.T.E.R. ausente".to_string())?;
    let call_marker = "}(\"";
    let call_pos = source[func_pos..]
        .find(call_marker)
        .ok_or_else(|| "Argumentos H.U.N.T.E.R. ausentes".to_string())?
        + func_pos
        + call_marker.len();

    let rest = &source[call_pos..];
    let end_payload = rest
        .find('"')
        .ok_or_else(|| "Payload H.U.N.T.E.R. malformado".to_string())?;
    let payload = rest[..end_payload].to_string();

    let after_payload = &rest[end_payload + 1..];
    // Pula `, <u_num>, "`
    let first_quote = after_payload
        .find('"')
        .ok_or_else(|| "Tabela n H.U.N.T.E.R. ausente".to_string())?;
    let after_n_open = &after_payload[first_quote + 1..];
    let end_n = after_n_open
        .find('"')
        .ok_or_else(|| "Tabela n H.U.N.T.E.R. malformada".to_string())?;
    let n = after_n_open[..end_n].to_string();

    let after_n = &after_n_open[end_n + 1..];
    let nums: Vec<usize> = after_n
        .split(|c: char| !c.is_ascii_digit())
        .filter(|s| !s.is_empty())
        .filter_map(|s| s.parse::<usize>().ok())
        .collect();
    if nums.len() < 2 {
        return Err("Parâmetros numéricos (t, e) H.U.N.T.E.R. ausentes".to_string());
    }
    Ok((payload, n, nums[0], nums[1]))
}

/// Decodifica sequências `String.fromCharCode(104, 116, 116, 112)` (equivalente a `StringCharCode`).
pub fn decode_char_codes(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut rest = input;
    while let Some(pos) = rest.find("fromCharCode(") {
        out.push_str(&rest[..pos]);
        let after = &rest[pos + "fromCharCode(".len()..];
        if let Some(close) = after.find(')') {
            let nums = &after[..close];
            let decoded: String = nums
                .split(',')
                .filter_map(|s| s.trim().parse::<u32>().ok())
                .filter_map(char::from_u32)
                .collect();
            if !decoded.is_empty() {
                out.push_str(&decoded);
                rest = &after[close + 1..];
                continue;
            }
        }
        out.push_str("fromCharCode(");
        rest = after;
    }
    out.push_str(rest);
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn unpacks_packer_code() {
        let packed = "eval(function(p,a,c,k,e,d){return p}('0 1=\"2\";',3,3,'var|url|https://ex.com'.split('|'),0,{}))";
        assert!(detect_packer(packed));
        let unpacked = unpack_packer(packed).expect("unpack");
        assert_eq!(unpacked, "var url=\"https://ex.com\";");
    }

    #[test]
    fn unhunts_hunter_code() {
        // Codifica "hi" com n="abcdefghij", t=10, e=5 (base 5, delimitador 'f')
        // 'h'=104 -> 104+10=114 -> base 5 = "424" -> "ece"
        // 'i'=105 -> 105+10=115 -> base 5 = "430" -> "eda"
        let sample = "eval(function(h,u,n,t,e,r){return h}(\"ecefeda\",5,\"abcdefghij\",10,5,1))";
        assert!(detect_hunter(sample));
        assert_eq!(unhunt_hunter(sample).expect("unhunt"), "hi");
    }

    #[test]
    fn decodes_from_char_code() {
        assert_eq!(
            decode_char_codes("var u = String.fromCharCode(104, 108, 115);"),
            "var u = String.hls;"
        );
    }
}
