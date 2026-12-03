//! Resolução de sessão para canais públicos do Pluto TV presentes em listas M3U
//! (conversão otimizada de `formatar_device_id` e `criar_sessao_pluto` do BrazucaPlay).

use std::time::{SystemTime, UNIX_EPOCH};

use crate::dns::DnsResolver;
use crate::http_client::get_streaming;
use crate::stream_utils::{percent_decode, percent_encode, ParsedUrl};

const PLUTO_BOOT_URL: &str = "https://boot.pluto.tv/v4/start";
const PLUTO_APP_VERSION: &str = "9.21.0-bf9f5b4369933742859f3b2581c935110922f642";
const PLUTO_UA: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64)";

/// Detecta se a URL é um stream de canal do Pluto TV que se beneficia de sessão JWT.
pub fn is_pluto_url(url: &str) -> bool {
    let clean = url.split('|').next().unwrap_or(url);
    let lower = clean.to_ascii_lowercase();
    (lower.contains("pluto.tv/") && lower.contains("/channel/"))
        || lower.starts_with("plutotv=")
}

/// Garante o formato UUID padrão `8-4-4-4-12` (aceita 32 hex chars sem hífen ou UUID já formatado).
pub fn format_device_id(raw: &str) -> Result<String, String> {
    let trimmed = raw.trim();
    if trimmed.contains('-') {
        let parts: Vec<&str> = trimmed.split('-').collect();
        if parts.len() == 5
            && parts[0].len() == 8
            && parts[1].len() == 4
            && parts[2].len() == 4
            && parts[3].len() == 4
            && parts[4].len() == 12
            && parts
                .iter()
                .all(|p| p.bytes().all(|b| b.is_ascii_hexdigit()))
        {
            return Ok(trimmed.to_ascii_lowercase());
        }
        return Err("deviceId em formato UUID inválido".to_string());
    }
    if trimmed.len() == 32 && trimmed.bytes().all(|b| b.is_ascii_hexdigit()) {
        let s = trimmed.to_ascii_lowercase();
        return Ok(format!(
            "{}-{}-{}-{}-{}",
            &s[0..8],
            &s[8..12],
            &s[12..16],
            &s[16..20],
            &s[20..32]
        ));
    }
    Err("deviceId inválido: deve ter 32 caracteres hexadecimais ou estar no formato UUID".to_string())
}

/// Extrai `channelID` e `deviceId` da URL do Pluto TV. Se `deviceId` não estiver presente, gera um determinístico.
pub fn extract_pluto_params(raw_url: &str) -> Result<(String, String, String), String> {
    let stripped = raw_url.strip_prefix("plutotv=").unwrap_or(raw_url);
    let clean_url = stripped.split('|').next().unwrap_or(stripped).to_string();
    let parsed = ParsedUrl::parse(&clean_url)
        .ok_or_else(|| "URL Pluto TV inválida".to_string())?;

    let parts: Vec<&str> = parsed.path.split('/').collect();
    let ch_idx = parts
        .iter()
        .position(|p| p.eq_ignore_ascii_case("channel"))
        .ok_or_else(|| "URL Pluto TV não contém segmento /channel/".to_string())?;
    let channel_id = parts
        .get(ch_idx + 1)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| "channelID ausente na URL Pluto TV".to_string())?
        .to_string();

    let mut device_id_raw: Option<String> = None;
    if let Some(q) = &parsed.query {
        for pair in q.split('&') {
            if let Some((k, v)) = pair.split_once('=') {
                if k.eq_ignore_ascii_case("deviceId") || k.eq_ignore_ascii_case("clientID") {
                    device_id_raw = Some(percent_decode(v, true));
                    break;
                }
            }
        }
    }

    let device_id = match device_id_raw {
        Some(raw) if !raw.trim().is_empty() => format_device_id(&raw)?,
        _ => generate_fallback_uuid(&channel_id),
    };

    Ok((clean_url, channel_id, device_id))
}

fn generate_fallback_uuid(seed: &str) -> String {
    let mut h1: u64 = 0xcbf29ce484222325;
    let mut h2: u64 = 0x9e3779b97f4a7c15;
    for &b in seed.as_bytes() {
        h1 ^= b as u64;
        h1 = h1.wrapping_mul(0x100000001b3);
        h2 = h2.wrapping_add(b as u64).wrapping_mul(0xbf58476d1ce4e5b9);
    }
    let hex = format!("{h1:016x}{h2:016x}");
    format!(
        "{}-{}-4{}-a{}-{}",
        &hex[0..8],
        &hex[8..12],
        &hex[13..16],
        &hex[17..20],
        &hex[20..32]
    )
}

/// Monta a URL da API `boot.pluto.tv/v4/start` para o canal e dispositivo.
pub fn build_boot_url(channel_id: &str, device_id: &str, now_secs: u64) -> String {
    let launch_iso = format_iso8601_utc(now_secs.saturating_sub(12));
    let client_iso = format_iso8601_utc(now_secs);
    let params = [
        ("appName", "web"),
        ("appVersion", PLUTO_APP_VERSION),
        ("deviceVersion", "148.0.0"),
        ("deviceModel", "web"),
        ("deviceMake", "edge-chromium"),
        ("deviceType", "web"),
        ("clientID", device_id),
        ("clientModelNumber", "1.0.0"),
        ("channelID", channel_id),
        ("serverSideAds", "false"),
        ("drmCapabilities", "widevine:L3"),
        ("blockingMode", ""),
        ("notificationVersion", "1"),
        ("appLaunchCount", "5"),
        ("lastAppLaunchDate", &launch_iso),
        ("clientTime", &client_iso),
    ];
    let query: String = params
        .iter()
        .map(|(k, v)| format!("{k}={}", percent_encode(v)))
        .collect::<Vec<_>>()
        .join("&");
    format!("{PLUTO_BOOT_URL}?{query}")
}

/// Extrai `"sessionToken":"..."` da resposta JSON sem precisar de parser JSON pesado.
pub fn extract_session_token(json: &str) -> Option<String> {
    let key = "\"sessionToken\"";
    let pos = json.find(key)?;
    let after_key = &json[pos + key.len()..];
    let colon = after_key.find(':')?;
    let after_colon = after_key[colon + 1..].trim_start();
    let quote_start = after_colon.strip_prefix('"')?;
    let end = quote_start.find('"')?;
    let token = &quote_start[..end];
    if token.is_empty() {
        None
    } else {
        Some(token.to_string())
    }
}

/// Consulta a API pública do Pluto TV e devolve a URL final com `jwt` e cabeçalhos `|...`.
pub fn resolve_pluto_session(raw_url: &str, dns: &DnsResolver) -> Result<String, String> {
    let (clean_url, channel_id, device_id) = extract_pluto_params(raw_url)?;
    let now_secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(1_700_000_000);
    let boot_url = build_boot_url(&channel_id, &device_id, now_secs);

    let req_headers = vec![
        ("User-Agent".to_string(), PLUTO_UA.to_string()),
        ("Referer".to_string(), "https://pluto.tv/".to_string()),
        ("Origin".to_string(), "https://pluto.tv".to_string()),
    ];

    let resp = get_streaming(&boot_url, &req_headers, dns)
        .map_err(|e| format!("Falha ao contatar API Pluto TV: {e}"))?;
    if resp.status != 200 {
        return Err(format!("API Pluto TV retornou HTTP {}", resp.status));
    }
    let body = resp
        .read_to_string_limited(512 * 1024)
        .map_err(|e| format!("Erro ao ler resposta Pluto TV: {e}"))?;
    let token = extract_session_token(&body)
        .ok_or_else(|| "sessionToken não encontrado na resposta do Pluto TV".to_string())?;

    let sep = if clean_url.contains('?') { '&' } else { '?' };
    let with_jwt = format!("{clean_url}{sep}jwt={token}&masterJWTPassthrough=true");
    let hdr_suffix = format!(
        "|User-Agent={}&Referer={}&Origin={}",
        percent_encode(PLUTO_UA),
        percent_encode("https://pluto.tv/"),
        percent_encode("https://pluto.tv"),
    );
    Ok(format!("{with_jwt}{hdr_suffix}"))
}

fn format_iso8601_utc(epoch_secs: u64) -> String {
    let days = (epoch_secs / 86_400) as i64;
    let rem = epoch_secs % 86_400;
    let h = rem / 3600;
    let m = (rem % 3600) / 60;
    let s = rem % 60;
    let (y, mo, d) = civil_from_days(days);
    format!("{y:04}-{mo:02}-{d:02}T{h:02}:{m:02}:{s:02}.000Z")
}

/// Inverso do algoritmo de Hinnant: dias desde 1970-01-01 -> (ano, mês, dia).
fn civil_from_days(z: i64) -> (i64, u32, u32) {
    let z = z + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe as i64 + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = y + if m <= 2 { 1 } else { 0 };
    (y, m as u32, d as u32)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn formats_device_id_uuid() {
        assert_eq!(
            format_device_id("443197838c704536a9becc7de27ba2f5").unwrap(),
            "44319783-8c70-4536-a9be-cc7de27ba2f5"
        );
        assert_eq!(
            format_device_id("44319783-8c70-4536-a9be-cc7de27ba2f5").unwrap(),
            "44319783-8c70-4536-a9be-cc7de27ba2f5"
        );
        assert!(format_device_id("curto").is_err());
    }

    #[test]
    fn detects_and_builds_pluto_boot_url() {
        let u = "https://service-stitcher.clusters.pluto.tv/v1/stitch/embed/hls/channel/5f12136385bccc00070142ed/master.m3u8?deviceId=443197838c704536a9becc7de27ba2f5";
        assert!(is_pluto_url(u));
        let (_, ch, dev) = extract_pluto_params(u).unwrap();
        assert_eq!(ch, "5f12136385bccc00070142ed");
        assert_eq!(dev, "44319783-8c70-4536-a9be-cc7de27ba2f5");
        let boot = build_boot_url(&ch, &dev, 1_700_000_000);
        assert!(boot.starts_with("https://boot.pluto.tv/v4/start?"));
        assert!(boot.contains("channelID=5f12136385bccc00070142ed"));
        assert!(boot.contains("clientID=44319783-8c70-4536-a9be-cc7de27ba2f5"));
    }

    #[test]
    fn extracts_session_token_from_json() {
        let json = r#"{"servers":{},"sessionToken":"eyJhbGciOiJIUzI1NiJ9.abc.def","stitcherParams":""}"#;
        assert_eq!(
            extract_session_token(json).as_deref(),
            Some("eyJhbGciOiJIUzI1NiJ9.abc.def")
        );
    }
}
