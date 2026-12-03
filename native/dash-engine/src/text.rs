//! Utilitários de texto: remoção de acentos, limpeza de títulos, decodificação de entidades HTML
//! e ordenação natural (equivalente otimizado de `remover_acentos`, `search_clean`, `limpar_titulo`,
//! `editar_txt` e `natural_sort` do BrazucaPlay).

use std::cmp::Ordering;

/// Remove acentos comuns de latim/português e devolve ASCII minúsculo/original preservando caso.
pub fn remove_accents(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for ch in input.chars() {
        match ch {
            'Á' | 'À' | 'Â' | 'Ã' | 'Ä' | 'Å' => out.push('A'),
            'á' | 'à' | 'â' | 'ã' | 'ä' | 'å' => out.push('a'),
            'É' | 'È' | 'Ê' | 'Ë' => out.push('E'),
            'é' | 'è' | 'ê' | 'ë' => out.push('e'),
            'Í' | 'Ì' | 'Î' | 'Ï' => out.push('I'),
            'í' | 'ì' | 'î' | 'ï' => out.push('i'),
            'Ó' | 'Ò' | 'Ô' | 'Õ' | 'Ö' | 'Ø' => out.push('O'),
            'ó' | 'ò' | 'ô' | 'õ' | 'ö' | 'ø' => out.push('o'),
            'Ú' | 'Ù' | 'Û' | 'Ü' => out.push('U'),
            'ú' | 'ù' | 'û' | 'ü' => out.push('u'),
            'Ç' => out.push('C'),
            'ç' => out.push('c'),
            'Ñ' => out.push('N'),
            'ñ' => out.push('n'),
            'Ý' | 'Ÿ' => out.push('Y'),
            'ý' | 'ÿ' => out.push('y'),
            'ß' => out.push_str("ss"),
            'Æ' => out.push_str("AE"),
            'æ' => out.push_str("ae"),
            'Œ' => out.push_str("OE"),
            'œ' => out.push_str("oe"),
            'Ð' => out.push('D'),
            'ð' => out.push('d'),
            'Þ' => out.push_str("TH"),
            'þ' => out.push_str("th"),
            c if c.is_ascii() => out.push(c),
            _ => {}
        }
    }
    out
}

/// Remove marcações visuais no formato Kodi (`[B]`, `[/B]`, `[COLOR ...]`, `[/COLOR]`, `[CR]`).
pub fn strip_kodi_tags(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let bytes = input.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'[' {
            if let Some(close) = input[i..].find(']') {
                let tag = &input[i + 1..i + close];
                let upper = tag.to_ascii_uppercase();
                let is_kodi = upper == "B"
                    || upper == "/B"
                    || upper == "I"
                    || upper == "/I"
                    || upper == "CR"
                    || upper == "/COLOR"
                    || upper.starts_with("COLOR ")
                    || upper == "UPPERCASE"
                    || upper == "/UPPERCASE"
                    || upper == "LOWERCASE"
                    || upper == "/LOWERCASE";
                if is_kodi {
                    i += close + 1;
                    continue;
                }
            }
        }
        let ch = input[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

/// Normaliza título para chave de busca: remove acentos e mantém apenas caracteres alfanuméricos ASCII.
pub fn search_clean(title: &str) -> String {
    let no_accents = remove_accents(title);
    let mut out = String::with_capacity(no_accents.len());
    for b in no_accents.bytes() {
        if b.is_ascii_alphanumeric() {
            out.push(b as char);
        }
    }
    out
}

/// Limpa título para comparação e busca (`limpar_titulo` do BrazucaPlay):
/// remove tags Kodi, substitui `&` por `e`, remove acentos/pontuação e retorna em minúsculas.
pub fn clean_title(title: &str) -> String {
    let stripped = strip_kodi_tags(title);
    let mut out = String::with_capacity(stripped.len());
    for ch in stripped.chars() {
        if ch == '&' {
            out.push('e');
            continue;
        }
        match ch {
            'Á' | 'À' | 'Â' | 'Ã' | 'Ä' | 'Å' | 'á' | 'à' | 'â' | 'ã' | 'ä' | 'å' => out.push('a'),
            'É' | 'È' | 'Ê' | 'Ë' | 'é' | 'è' | 'ê' | 'ë' => out.push('e'),
            'Í' | 'Ì' | 'Î' | 'Ï' | 'í' | 'ì' | 'î' | 'ï' => out.push('i'),
            'Ó' | 'Ò' | 'Ô' | 'Õ' | 'Ö' | 'Ø' | 'ó' | 'ò' | 'ô' | 'õ' | 'ö' | 'ø' => out.push('o'),
            'Ú' | 'Ù' | 'Û' | 'Ü' | 'ú' | 'ù' | 'û' | 'ü' => out.push('u'),
            'Ç' | 'ç' => out.push('c'),
            'Ñ' | 'ñ' => out.push('n'),
            'Ý' | 'Ÿ' | 'ý' | 'ÿ' => out.push('y'),
            'ß' => out.push_str("ss"),
            c if c.is_ascii_alphanumeric() => out.push(c.to_ascii_lowercase()),
            _ => {}
        }
    }
    out
}

/// Decodifica entidades HTML nomeadas e numéricas (`&#NNN;`, `&#xHHH;`) em uma única passada.
pub fn decode_html_entities(input: &str) -> String {
    if !input.contains('&') {
        return input.to_string();
    }
    let mut out = String::with_capacity(input.len());
    let mut rest = input;
    while let Some(amp) = rest.find('&') {
        out.push_str(&rest[..amp]);
        let after = &rest[amp + 1..];
        let semi = after.find(';').filter(|&idx| idx > 0 && idx <= 12);
        if let Some(end) = semi {
            let entity = &after[..end];
            if let Some(decoded) = decode_entity(entity) {
                out.push_str(&decoded);
                rest = &after[end + 1..];
                continue;
            }
        }
        out.push('&');
        rest = after;
    }
    out.push_str(rest);
    out
}

fn decode_entity(entity: &str) -> Option<String> {
    if let Some(hex) = entity.strip_prefix("#x").or_else(|| entity.strip_prefix("#X")) {
        let code = u32::from_str_radix(hex, 16).ok()?;
        return char::from_u32(code).map(|c| c.to_string());
    }
    if let Some(dec) = entity.strip_prefix('#') {
        let code = dec.parse::<u32>().ok()?;
        return char::from_u32(code).map(|c| c.to_string());
    }
    let s = match entity {
        "amp" => "&",
        "lt" => "<",
        "gt" => ">",
        "quot" => "\"",
        "apos" => "'",
        "nbsp" => " ",
        "Aacute" => "Á",
        "aacute" => "á",
        "Acirc" => "Â",
        "acirc" => "â",
        "Agrave" => "À",
        "agrave" => "à",
        "Aring" => "Å",
        "aring" => "å",
        "Atilde" => "Ã",
        "atilde" => "ã",
        "Auml" => "Ä",
        "auml" => "ä",
        "AElig" => "Æ",
        "aelig" => "æ",
        "Eacute" => "É",
        "eacute" => "é",
        "Ecirc" => "Ê",
        "ecirc" => "ê",
        "Egrave" => "È",
        "egrave" => "è",
        "Euml" => "Ë",
        "euml" => "ë",
        "ETH" => "Ð",
        "eth" => "ð",
        "Iacute" => "Í",
        "iacute" => "í",
        "Icirc" => "Î",
        "icirc" => "î",
        "Igrave" => "Ì",
        "igrave" => "ì",
        "Iuml" => "Ï",
        "iuml" => "ï",
        "Oacute" => "Ó",
        "oacute" => "ó",
        "Ocirc" => "Ô",
        "ocirc" => "ô",
        "Ograve" => "Ò",
        "ograve" => "ò",
        "Oslash" => "Ø",
        "oslash" => "ø",
        "Otilde" => "Õ",
        "otilde" => "õ",
        "Ouml" => "Ö",
        "ouml" => "ö",
        "Uacute" => "Ú",
        "uacute" => "ú",
        "Ucirc" => "Û",
        "ucirc" => "û",
        "Ugrave" => "Ù",
        "ugrave" => "ù",
        "Uuml" => "Ü",
        "uuml" => "ü",
        "Ccedil" => "Ç",
        "ccedil" => "ç",
        "Ntilde" => "Ñ",
        "ntilde" => "ñ",
        "Yacute" => "Ý",
        "yacute" => "ý",
        "THORN" => "Þ",
        "thorn" => "þ",
        "szlig" => "ß",
        "reg" => "®",
        "copy" => "©",
        "ndash" => "-",
        "mdash" => "—",
        "ldquo" => "\"",
        "rdquo" => "\"",
        "lsquo" => "'",
        "rsquo" => "'",
        "ordf" => "ª",
        "ordm" => "º",
        "sup2" => "²",
        "sup3" => "³",
        "hellip" => "...",
        "deg" => "°",
        "acute" => "´",
        _ => return None,
    };
    Some(s.to_string())
}

/// Comparação natural insensível a maiúsculas/minúsculas: `"Canal 2" < "Canal 10"`.
pub fn natural_cmp(a: &str, b: &str) -> Ordering {
    let mut ai = a.chars().peekable();
    let mut bi = b.chars().peekable();

    loop {
        match (ai.peek().copied(), bi.peek().copied()) {
            (None, None) => return Ordering::Equal,
            (None, Some(_)) => return Ordering::Less,
            (Some(_), None) => return Ordering::Greater,
            (Some(ac), Some(bc)) if ac.is_ascii_digit() && bc.is_ascii_digit() => {
                let mut a_num = String::new();
                while let Some(&c) = ai.peek() {
                    if c.is_ascii_digit() {
                        a_num.push(c);
                        ai.next();
                    } else {
                        break;
                    }
                }
                let mut b_num = String::new();
                while let Some(&c) = bi.peek() {
                    if c.is_ascii_digit() {
                        b_num.push(c);
                        bi.next();
                    } else {
                        break;
                    }
                }
                let a_trim = a_num.trim_start_matches('0');
                let b_trim = b_num.trim_start_matches('0');
                let ord = a_trim
                    .len()
                    .cmp(&b_trim.len())
                    .then_with(|| a_trim.cmp(b_trim))
                    .then_with(|| a_num.len().cmp(&b_num.len()));
                if ord != Ordering::Equal {
                    return ord;
                }
            }
            (Some(ac), Some(bc)) => {
                ai.next();
                bi.next();
                let ord = ac.to_ascii_lowercase().cmp(&bc.to_ascii_lowercase());
                if ord != Ordering::Equal {
                    return ord;
                }
            }
        }
    }
}

/// Ordena uma lista de strings em ordem natural.
pub fn natural_sort<T: AsRef<str>>(items: &mut [T]) {
    items.sort_by(|a, b| natural_cmp(a.as_ref(), b.as_ref()));
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn removes_accents_and_cleans_titles() {
        assert_eq!(remove_accents("Canção Nova Épico"), "Cancao Nova Epico");
        assert_eq!(
            clean_title("[B][COLOR white]A&E Brasil (HD)[/COLOR][/B]"),
            "aeebrasilhd"
        );
        assert_eq!(search_clean("SporTV 2 - São Paulo!"), "SporTV2SaoPaulo");
    }

    #[test]
    fn decodes_html_entities_named_and_numeric() {
        assert_eq!(
            decode_html_entities("A&amp;E &quot;S&eacute;ries&quot; &#039;2026&#x21;"),
            "A&E \"Séries\" '2026!"
        );
        assert_eq!(decode_html_entities("sem entidade"), "sem entidade");
        assert_eq!(decode_html_entities("a & b &unknown; c"), "a & b &unknown; c");
    }

    #[test]
    fn sorts_naturally() {
        let mut list = vec![
            "Canal 10".to_string(),
            "Canal 2".to_string(),
            "Canal 1".to_string(),
            "canal 20".to_string(),
            "Canal 3".to_string(),
        ];
        natural_sort(&mut list);
        assert_eq!(
            list,
            vec!["Canal 1", "Canal 2", "Canal 3", "Canal 10", "canal 20"]
        );
    }
}
