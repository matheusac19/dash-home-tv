//! Integração com a API pública oficial da Pluto TV (FAST gratuito):
//! - Criação e cache de sessão JWT (`boot.pluto.tv/v4/start`, TTL 25 min para zapping instantâneo).
//! - Descoberta dinâmica de categorias e canais oficiais da região do aparelho (`fetch_pluto_m3u`).
//! - Resolução de URL HLS `/v2/stitch/hls/channel/<id>/master.m3u8` com áudio/legendas PT-BR.

use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use crate::dns::DnsResolver;
use crate::epg::{parse_xmltv_timestamp, truncate_word_safe, EpgProgram, ProgramMap};
use crate::http_client::get_streaming;
use crate::stream_utils::{percent_decode, percent_encode, ParsedUrl};

const PLUTO_BOOT_URL: &str = "https://boot.pluto.tv/v4/start";
const PLUTO_APP_VERSION: &str = "9.21.0-bf9f5b4369933742859f3b2581c935110922f642";
const PLUTO_UA: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64)";
const DEFAULT_CHANNELS_BASE: &str = "https://service-channels.clusters.pluto.tv";
const DEFAULT_STITCHER_BASE: &str = "https://cfd-v4-service-channel-stitcher-use1-1.prd.pluto.tv";
const DEFAULT_DEVICE_ID: &str = "44319783-8c70-4536-a9be-cc7de27ba2f5";
const SESSION_TTL: Duration = Duration::from_secs(25 * 60);

#[derive(Clone)]
struct PlutoSession {
    token: String,
    channels_base: String,
    stitcher_base: String,
    stitcher_params: String,
    device_id: String,
    expires_at: Instant,
}

static SESSION_CACHE: OnceLock<Mutex<Option<PlutoSession>>> = OnceLock::new();

fn session_cache() -> &'static Mutex<Option<PlutoSession>> {
    SESSION_CACHE.get_or_init(|| Mutex::new(None))
}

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

/// Extrai `channelID` e `deviceId` da URL do Pluto TV. Se `deviceId` não estiver presente, usa um determinístico.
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
        _ => DEFAULT_DEVICE_ID.to_string(),
    };

    Ok((clean_url, channel_id, device_id))
}

/// Monta a URL da API `boot.pluto.tv/v4/start`. `channel_id` é opcional (vazio para guia geral).
pub fn build_boot_url(channel_id: &str, device_id: &str, now_secs: u64) -> String {
    let launch_iso = format_iso8601_utc(now_secs.saturating_sub(12));
    let client_iso = format_iso8601_utc(now_secs);
    let mut params: Vec<(&str, &str)> = vec![
        ("appName", "web"),
        ("appVersion", PLUTO_APP_VERSION),
        ("deviceVersion", "148.0.0"),
        ("deviceModel", "web"),
        ("deviceMake", "edge-chromium"),
        ("deviceType", "web"),
        ("clientID", device_id),
        ("clientModelNumber", "1.0.0"),
        ("serverSideAds", "false"),
        ("drmCapabilities", "widevine:L3"),
        ("blockingMode", ""),
        ("notificationVersion", "1"),
        ("appLaunchCount", "5"),
        ("lastAppLaunchDate", &launch_iso),
        ("clientTime", &client_iso),
    ];
    if !channel_id.is_empty() {
        params.push(("channelID", channel_id));
    }
    let query: String = params
        .iter()
        .map(|(k, v)| format!("{k}={}", percent_encode(v)))
        .collect::<Vec<_>>()
        .join("&");
    format!("{PLUTO_BOOT_URL}?{query}")
}

/// Extrai `"sessionToken":"..."` da resposta JSON.
pub fn extract_session_token(json: &str) -> Option<String> {
    parse_json(json)
        .ok()
        .and_then(|v| v.get("sessionToken").and_then(|s| s.as_str()).map(|s| s.to_string()))
        .filter(|s| !s.is_empty())
}

fn pluto_headers(bearer: Option<&str>) -> Vec<(String, String)> {
    let mut h = vec![
        ("User-Agent".to_string(), PLUTO_UA.to_string()),
        ("Referer".to_string(), "https://pluto.tv/".to_string()),
        ("Origin".to_string(), "https://pluto.tv".to_string()),
    ];
    if let Some(tok) = bearer {
        h.push(("Authorization".to_string(), format!("Bearer {tok}")));
    }
    h
}

fn obtain_session(
    channel_id: &str,
    device_id: &str,
    force_refresh: bool,
    dns: &DnsResolver,
) -> Result<PlutoSession, String> {
    if !force_refresh {
        if let Ok(guard) = session_cache().lock() {
            if let Some(ref sess) = *guard {
                if Instant::now() < sess.expires_at && sess.device_id == device_id {
                    return Ok(sess.clone());
                }
            }
        }
    }

    let now_secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(1_700_000_000);
    let boot_url = build_boot_url(channel_id, device_id, now_secs);
    let resp = get_streaming(&boot_url, &pluto_headers(None), dns)
        .map_err(|e| format!("Falha ao contatar API Pluto TV: {e}"))?;
    if resp.status != 200 {
        return Err(format!("API Pluto TV retornou HTTP {}", resp.status));
    }
    let body = resp
        .read_to_string_limited(1024 * 1024)
        .map_err(|e| format!("Erro ao ler resposta Pluto TV: {e}"))?;
    let json = parse_json(&body).map_err(|e| format!("JSON Pluto TV inválido: {e}"))?;

    let token = json
        .get("sessionToken")
        .and_then(|v| v.as_str())
        .filter(|s| !s.is_empty())
        .ok_or_else(|| "sessionToken não encontrado na resposta do Pluto TV".to_string())?
        .to_string();

    let channels_base = json
        .get("servers")
        .and_then(|s| s.get("channels"))
        .and_then(|v| v.as_str())
        .filter(|s| s.starts_with("http"))
        .unwrap_or(DEFAULT_CHANNELS_BASE)
        .trim_end_matches('/')
        .to_string();

    let stitcher_base = json
        .get("servers")
        .and_then(|s| s.get("stitcher"))
        .and_then(|v| v.as_str())
        .filter(|s| s.starts_with("http"))
        .unwrap_or(DEFAULT_STITCHER_BASE)
        .trim_end_matches('/')
        .to_string();

    let stitcher_params = json
        .get("stitcherParams")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();

    let session = PlutoSession {
        token,
        channels_base,
        stitcher_base,
        stitcher_params,
        device_id: device_id.to_string(),
        expires_at: Instant::now() + SESSION_TTL,
    };

    if let Ok(mut guard) = session_cache().lock() {
        *guard = Some(session.clone());
    }
    Ok(session)
}

/// Consulta a API pública da Pluto TV e devolve uma playlist `#EXTM3U` completa com todos os
/// canais gratuitos oficiais disponíveis para a região do aparelho (com categorias e logos).
pub fn fetch_pluto_m3u(dns: &DnsResolver) -> Result<String, String> {
    let session = obtain_session("", DEFAULT_DEVICE_ID, true, dns)?;
    let auth_headers = pluto_headers(Some(&session.token));

    // 1. Categorias oficiais
    let cat_url = format!("{}/v2/guide/categories?includeImages=svg", session.channels_base);
    let mut cat_names: HashMap<String, String> = HashMap::new();
    if let Ok(cat_resp) = get_streaming(&cat_url, &auth_headers, dns) {
        if cat_resp.status == 200 {
            if let Ok(cat_body) = cat_resp.read_to_string_limited(1024 * 1024) {
                if let Ok(cat_json) = parse_json(&cat_body) {
                    if let Some(arr) = cat_json.get("data").and_then(|v| v.as_array()) {
                        for c in arr {
                            if let (Some(id), Some(name)) = (
                                c.get("id").and_then(|v| v.as_str()),
                                c.get("name").and_then(|v| v.as_str()),
                            ) {
                                cat_names.insert(id.to_string(), sanitize_m3u_attr(name));
                            }
                        }
                    }
                }
            }
        }
    }

    // 2. Canais oficiais
    let ch_url = format!(
        "{}/v2/guide/channels?channelIds=&offset=0&limit=1000&sort=number%3Aasc",
        session.channels_base
    );
    let ch_resp = get_streaming(&ch_url, &auth_headers, dns)
        .map_err(|e| format!("Falha ao baixar canais Pluto TV: {e}"))?;
    if ch_resp.status != 200 {
        return Err(format!("Guia Pluto TV retornou HTTP {}", ch_resp.status));
    }
    let ch_body = ch_resp
        .read_to_string_limited(6 * 1024 * 1024)
        .map_err(|e| format!("Erro ao ler guia Pluto TV: {e}"))?;

    build_pluto_m3u_from_json(&ch_body, &cat_names, &session.stitcher_base, &session.device_id)
}

/// Canais por pedido de grade: ~15 KB de JSON por canal em 12 h, então ~600 KB por pedido.
const GUIDE_BATCH: usize = 40;
const GUIDE_MAX_BODY: usize = 4 * 1024 * 1024;
/// Prefixo do `tvg-id` que [`build_pluto_m3u_from_json`] grava em cada canal Pluto.
pub const PLUTO_EPG_PREFIX: &str = "pluto.";

/// Baixa a grade oficial da Pluto TV (`/v2/guide/timelines`) para os canais pedidos, a partir de
/// `start_epoch` por `hours` horas. Os programas saem com o canal `pluto.<id>`, o mesmo `tvg-id`
/// da lista, para a Home achar "Agora / A seguir" sem casamento por nome.
pub fn fetch_pluto_guide(
    dns: &DnsResolver,
    channel_ids: &[String],
    start_epoch: i64,
    hours: u32,
    max_programs: usize,
) -> Result<(ProgramMap, usize), String> {
    // Só IDs no formato da Pluto (hex): nada de texto livre na URL.
    let ids: Vec<&str> = channel_ids
        .iter()
        .map(|id| id.strip_prefix(PLUTO_EPG_PREFIX).unwrap_or(id))
        .filter(|id| !id.is_empty() && id.len() <= 64 && id.bytes().all(|b| b.is_ascii_alphanumeric()))
        .collect();
    if ids.is_empty() {
        return Ok((ProgramMap::new(), 0));
    }

    let session = obtain_session("", DEFAULT_DEVICE_ID, true, dns)?;
    let headers = pluto_headers(Some(&session.token));
    let start = format_iso8601_hour(start_epoch);
    let duration_min = hours.clamp(1, 24) * 60;

    let mut map = ProgramMap::new();
    let mut total = 0usize;
    let mut failures = 0usize;
    for batch in ids.chunks(GUIDE_BATCH) {
        let url = format!(
            "{}/v2/guide/timelines?start={}&channelIds={}&duration={}",
            session.channels_base,
            start,
            batch.join("%2C"),
            duration_min
        );
        let body = match get_streaming(&url, &headers, dns) {
            Ok(resp) if resp.status == 200 => resp.read_to_string_limited(GUIDE_MAX_BODY).ok(),
            _ => None,
        };
        let Some(body) = body else {
            failures += 1;
            continue;
        };
        let room = max_programs.saturating_sub(total);
        total += parse_pluto_timelines(&body, &mut map, room);
        if total >= max_programs {
            break;
        }
    }
    if total == 0 && failures > 0 {
        return Err("Guia Pluto TV indisponível".to_string());
    }
    Ok((map, total))
}

/// Lê o JSON de `/v2/guide/timelines` (`data[].channelId` + `timelines[]`) para o mapa do guia.
pub fn parse_pluto_timelines(json: &str, map: &mut ProgramMap, max_programs: usize) -> usize {
    let Ok(parsed) = parse_json(json) else {
        return 0;
    };
    let Some(channels) = parsed.get("data").and_then(|v| v.as_array()) else {
        return 0;
    };
    let mut added = 0usize;
    for ch in channels {
        let Some(id) = ch.get("channelId").and_then(|v| v.as_str()) else {
            continue;
        };
        let Some(timelines) = ch.get("timelines").and_then(|v| v.as_array()) else {
            continue;
        };
        let key = format!("{PLUTO_EPG_PREFIX}{id}");
        for t in timelines {
            if added >= max_programs {
                return added;
            }
            let start = t.get("start").and_then(|v| v.as_str()).and_then(parse_iso8601_utc);
            let stop = t.get("stop").and_then(|v| v.as_str()).and_then(parse_iso8601_utc);
            let (Some(start), Some(stop)) = (start, stop) else {
                continue;
            };
            let title = t.get("title").and_then(|v| v.as_str()).unwrap_or("").trim();
            if title.is_empty() || stop <= start {
                continue;
            }
            let description = t
                .get("episode")
                .and_then(|e| e.get("description"))
                .and_then(|v| v.as_str())
                .filter(|d| !d.eq_ignore_ascii_case("no info available"))
                .unwrap_or("");
            map.entry(key.clone()).or_default().push(EpgProgram {
                channel: key.clone(),
                title: truncate_word_safe(title, 120),
                description: truncate_word_safe(description.trim(), 200),
                start,
                stop,
            });
            added += 1;
        }
    }
    added
}

/// `2026-12-03T12:00:00.000Z` (ou sem milissegundos) → epoch UTC.
fn parse_iso8601_utc(raw: &str) -> Option<i64> {
    let b = raw.as_bytes();
    if b.len() < 19 || !raw.is_ascii() || b[4] != b'-' || b[7] != b'-' || b[10] != b'T' {
        return None;
    }
    // Reaproveita o parser do XMLTV: "YYYYMMDDHHMMSS" UTC.
    let compact = format!(
        "{}{}{}{}{}{}",
        &raw[0..4],
        &raw[5..7],
        &raw[8..10],
        &raw[11..13],
        &raw[14..16],
        &raw[17..19]
    );
    parse_xmltv_timestamp(&compact)
}

/// Epoch → `YYYY-MM-DDTHH:00:00.000Z` (arredonda para a hora cheia).
fn format_iso8601_hour(epoch: i64) -> String {
    let days = epoch.div_euclid(86_400);
    let hour = epoch.rem_euclid(86_400) / 3_600;
    // Inverso de `days_from_civil` (Howard Hinnant).
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let day = doy - (153 * mp + 2) / 5 + 1;
    let month = if mp < 10 { mp + 3 } else { mp - 9 };
    let year = yoe + era * 400 + if month <= 2 { 1 } else { 0 };
    format!("{year:04}-{month:02}-{day:02}T{hour:02}:00:00.000Z")
}

/// Constrói `#EXTM3U` a partir do JSON de `/v2/guide/channels` e mapa de categorias.
pub fn build_pluto_m3u_from_json(
    channels_json: &str,
    cat_names: &HashMap<String, String>,
    stitcher_base: &str,
    device_id: &str,
) -> Result<String, String> {
    let parsed = parse_json(channels_json).map_err(|e| format!("JSON canais inválido: {e}"))?;
    let data = parsed
        .get("data")
        .and_then(|v| v.as_array())
        .ok_or_else(|| "Lista 'data' ausente no guia Pluto TV".to_string())?;

    let mut out = String::with_capacity(data.len() * 190);
    out.push_str("#EXTM3U\n");

    let mut count = 0usize;
    for ch in data {
        let Some(id) = ch.get("id").and_then(|v| v.as_str()).filter(|s| !s.is_empty()) else {
            continue;
        };
        let Some(raw_name) = ch.get("name").and_then(|v| v.as_str()).filter(|s| !s.is_empty()) else {
            continue;
        };
        let name = sanitize_m3u_title(raw_name);
        let number = ch
            .get("number")
            .and_then(|v| v.as_u64())
            .filter(|&n| n > 0);

        let group = ch
            .get("categoryIDs")
            .and_then(|v| v.as_array())
            .and_then(|arr| arr.iter().find_map(|idv| idv.as_str().and_then(|cid| cat_names.get(cid))))
            .map(|s| s.as_str())
            .unwrap_or("Pluto TV");

        let logo = extract_best_logo(ch);
        let hls_path = extract_hls_path(ch)
            .unwrap_or_else(|| format!("/stitch/hls/channel/{id}/master.m3u8"));
        let v2_path = if hls_path.starts_with("/v2/") {
            hls_path
        } else {
            format!("/v2{hls_path}")
        };

        out.push_str("#EXTINF:-1 tvg-id=\"pluto.");
        out.push_str(id);
        out.push('"');
        if let Some(n) = number {
            out.push_str(" tvg-chno=\"");
            out.push_str(&n.to_string());
            out.push('"');
        }
        if let Some(logo_url) = logo {
            out.push_str(" tvg-logo=\"");
            out.push_str(&sanitize_m3u_attr(logo_url));
            out.push('"');
        }
        out.push_str(" group-title=\"Pluto TV · ");
        out.push_str(group);
        out.push_str("\",");
        out.push_str(&name);
        out.push('\n');

        // Salva URL limpa sem JWT expirável; o `resolve_pluto_session` anexa JWT fresco + stitcherParams na hora de tocar.
        out.push_str(stitcher_base);
        out.push_str(&v2_path);
        out.push_str("?deviceId=");
        out.push_str(device_id);
        out.push('\n');
        count += 1;
    }

    if count == 0 {
        return Err("Nenhum canal encontrado na API Pluto TV".to_string());
    }
    Ok(out)
}

fn extract_best_logo(ch: &JsonVal) -> Option<&str> {
    let images = ch.get("images")?.as_array()?;
    for preferred in ["colorLogoPNG", "logo", "solidLogoPNG"] {
        for img in images {
            if img.get("type").and_then(|v| v.as_str()) == Some(preferred) {
                if let Some(url) = img.get("url").and_then(|v| v.as_str()).filter(|s| s.starts_with("http")) {
                    return Some(url);
                }
            }
        }
    }
    images
        .iter()
        .find_map(|img| img.get("url").and_then(|v| v.as_str()).filter(|s| s.starts_with("http")))
}

fn extract_hls_path(ch: &JsonVal) -> Option<String> {
    let paths = ch.get("stitched")?.get("paths")?.as_array()?;
    for p in paths {
        if p.get("type").and_then(|v| v.as_str()) == Some("hls") {
            if let Some(path) = p.get("path").and_then(|v| v.as_str()).filter(|s| !s.is_empty()) {
                return Some(path.to_string());
            }
        }
    }
    None
}

fn sanitize_m3u_attr(s: &str) -> String {
    s.replace(['"', '\r', '\n'], " ").trim().to_string()
}

fn sanitize_m3u_title(s: &str) -> String {
    s.replace(['\r', '\n'], " ").trim().to_string()
}

/// Resolve a URL final tocável de um canal Pluto TV usando a sessão cacheada (ou criando uma nova).
pub fn resolve_pluto_session(raw_url: &str, dns: &DnsResolver) -> Result<String, String> {
    let (clean_url, channel_id, device_id) = extract_pluto_params(raw_url)?;
    let session = obtain_session(&channel_id, &device_id, false, dns)?;

    // Constrói URL `/v2/stitch/hls/channel/<id>/master.m3u8` com `stitcherParams` + `jwt` (áudio/legendas PT-BR).
    let base_stream = if clean_url.contains("/v2/stitch/hls/channel/") {
        clean_url.split('?').next().unwrap_or(&clean_url).to_string()
    } else {
        format!(
            "{}/v2/stitch/hls/channel/{}/master.m3u8",
            session.stitcher_base, channel_id
        )
    };

    let with_jwt = if session.stitcher_params.is_empty() {
        format!("{base_stream}?jwt={}&masterJWTPassthrough=true", session.token)
    } else {
        format!(
            "{base_stream}?{}&jwt={}&masterJWTPassthrough=true",
            session.stitcher_params, session.token
        )
    };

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

// ---------- Mini parser JSON zero-dependência ----------

#[derive(Debug, Clone)]
enum JsonVal {
    Null,
    #[allow(dead_code)]
    Bool(bool),
    Num(f64),
    Str(String),
    Arr(Vec<JsonVal>),
    Obj(Vec<(String, JsonVal)>),
}

impl JsonVal {
    fn get(&self, key: &str) -> Option<&JsonVal> {
        match self {
            JsonVal::Obj(entries) => entries.iter().find(|(k, _)| k == key).map(|(_, v)| v),
            _ => None,
        }
    }

    fn as_str(&self) -> Option<&str> {
        match self {
            JsonVal::Str(s) => Some(s.as_str()),
            _ => None,
        }
    }

    fn as_u64(&self) -> Option<u64> {
        match self {
            JsonVal::Num(n) if *n >= 0.0 => Some(*n as u64),
            _ => None,
        }
    }

    fn as_array(&self) -> Option<&[JsonVal]> {
        match self {
            JsonVal::Arr(a) => Some(a.as_slice()),
            _ => None,
        }
    }
}

struct JsonParser<'a> {
    bytes: &'a [u8],
    pos: usize,
}

fn parse_json(input: &str) -> Result<JsonVal, String> {
    let mut p = JsonParser {
        bytes: input.as_bytes(),
        pos: 0,
    };
    p.parse_value(0)
}

impl<'a> JsonParser<'a> {
    fn skip_ws(&mut self) {
        while self.pos < self.bytes.len() {
            match self.bytes[self.pos] {
                b' ' | b'\t' | b'\r' | b'\n' => self.pos += 1,
                _ => break,
            }
        }
    }

    fn peek(&self) -> Option<u8> {
        self.bytes.get(self.pos).copied()
    }

    fn parse_value(&mut self, depth: usize) -> Result<JsonVal, String> {
        if depth > 64 {
            return Err("profundidade JSON excedida".to_string());
        }
        self.skip_ws();
        match self.peek() {
            Some(b'{') => self.parse_object(depth + 1),
            Some(b'[') => self.parse_array(depth + 1),
            Some(b'"') => self.parse_string().map(JsonVal::Str),
            Some(b't') => self.expect_lit(b"true", JsonVal::Bool(true)),
            Some(b'f') => self.expect_lit(b"false", JsonVal::Bool(false)),
            Some(b'n') => self.expect_lit(b"null", JsonVal::Null),
            Some(b'-' | b'0'..=b'9') => self.parse_number().map(JsonVal::Num),
            _ => Err(format!("token JSON inesperado na posição {}", self.pos)),
        }
    }

    fn expect_lit(&mut self, lit: &[u8], val: JsonVal) -> Result<JsonVal, String> {
        if self.bytes[self.pos..].starts_with(lit) {
            self.pos += lit.len();
            Ok(val)
        } else {
            Err("literal JSON inválido".to_string())
        }
    }

    fn parse_object(&mut self, depth: usize) -> Result<JsonVal, String> {
        self.pos += 1; // '{'
        let mut entries = Vec::new();
        self.skip_ws();
        if self.peek() == Some(b'}') {
            self.pos += 1;
            return Ok(JsonVal::Obj(entries));
        }
        loop {
            self.skip_ws();
            if self.peek() != Some(b'"') {
                return Err("esperava chave string no objeto JSON".to_string());
            }
            let key = self.parse_string()?;
            self.skip_ws();
            if self.peek() != Some(b':') {
                return Err("esperava ':' no objeto JSON".to_string());
            }
            self.pos += 1;
            let val = self.parse_value(depth)?;
            entries.push((key, val));
            self.skip_ws();
            match self.peek() {
                Some(b',') => self.pos += 1,
                Some(b'}') => {
                    self.pos += 1;
                    return Ok(JsonVal::Obj(entries));
                }
                _ => return Err("esperava ',' ou '}' no objeto JSON".to_string()),
            }
        }
    }

    fn parse_array(&mut self, depth: usize) -> Result<JsonVal, String> {
        self.pos += 1; // '['
        let mut items = Vec::new();
        self.skip_ws();
        if self.peek() == Some(b']') {
            self.pos += 1;
            return Ok(JsonVal::Arr(items));
        }
        loop {
            let val = self.parse_value(depth)?;
            items.push(val);
            self.skip_ws();
            match self.peek() {
                Some(b',') => self.pos += 1,
                Some(b']') => {
                    self.pos += 1;
                    return Ok(JsonVal::Arr(items));
                }
                _ => return Err("esperava ',' ou ']' no array JSON".to_string()),
            }
        }
    }

    fn parse_string(&mut self) -> Result<String, String> {
        self.pos += 1; // '"'
        let mut out = String::new();
        while self.pos < self.bytes.len() {
            let b = self.bytes[self.pos];
            if b == b'"' {
                self.pos += 1;
                return Ok(out);
            }
            if b == b'\\' {
                self.pos += 1;
                let esc = *self.bytes.get(self.pos).ok_or("escape JSON truncado")?;
                self.pos += 1;
                match esc {
                    b'"' => out.push('"'),
                    b'\\' => out.push('\\'),
                    b'/' => out.push('/'),
                    b'b' => out.push('\u{0008}'),
                    b'f' => out.push('\u{000c}'),
                    b'n' => out.push('\n'),
                    b'r' => out.push('\r'),
                    b't' => out.push('\t'),
                    b'u' => {
                        let code = self.read_hex4()?;
                        if (0xD800..=0xDBFF).contains(&code)
                            && self.bytes[self.pos..].starts_with(b"\\u")
                        {
                            self.pos += 2;
                            let low = self.read_hex4()?;
                            if (0xDC00..=0xDFFF).contains(&low) {
                                let cp = 0x10000
                                    + (((code as u32 - 0xD800) << 10) | (low as u32 - 0xDC00));
                                if let Some(c) = char::from_u32(cp) {
                                    out.push(c);
                                }
                            }
                        } else if let Some(c) = char::from_u32(code as u32) {
                            out.push(c);
                        }
                    }
                    other => out.push(other as char),
                }
            } else {
                let start = self.pos;
                while self.pos < self.bytes.len()
                    && self.bytes[self.pos] != b'"'
                    && self.bytes[self.pos] != b'\\'
                {
                    self.pos += 1;
                }
                let slice = std::str::from_utf8(&self.bytes[start..self.pos])
                    .map_err(|_| "UTF-8 inválido em string JSON")?;
                out.push_str(slice);
            }
        }
        Err("string JSON não terminada".to_string())
    }

    fn read_hex4(&mut self) -> Result<u16, String> {
        if self.pos + 4 > self.bytes.len() {
            return Err("escape \\u truncado".to_string());
        }
        let s = std::str::from_utf8(&self.bytes[self.pos..self.pos + 4])
            .map_err(|_| "escape \\u inválido")?;
        self.pos += 4;
        u16::from_str_radix(s, 16).map_err(|_| "hex \\u inválido".to_string())
    }

    fn parse_number(&mut self) -> Result<f64, String> {
        let start = self.pos;
        while self.pos < self.bytes.len() {
            match self.bytes[self.pos] {
                b'-' | b'+' | b'.' | b'e' | b'E' | b'0'..=b'9' => self.pos += 1,
                _ => break,
            }
        }
        let s = std::str::from_utf8(&self.bytes[start..self.pos])
            .map_err(|_| "número JSON inválido")?;
        s.parse::<f64>().map_err(|_| "número JSON inválido".to_string())
    }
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

    #[test]
    fn builds_m3u_from_pluto_channels_json() {
        let json = r#"{
            "data": [
                {
                    "id": "5f120e94a5714d00074576a1",
                    "name": "Pluto TV Cine S\u00e9ries",
                    "number": 18,
                    "categoryIDs": ["cat1"],
                    "images": [
                        {"type": "colorLogoPNG", "url": "https://images.pluto.tv/logo.png"}
                    ],
                    "stitched": {
                        "paths": [{"type": "hls", "path": "/stitch/hls/channel/5f120e94a5714d00074576a1/master.m3u8"}]
                    }
                }
            ]
        }"#;
        let mut cats = HashMap::new();
        cats.insert("cat1".to_string(), "Filmes".to_string());
        let m3u = build_pluto_m3u_from_json(
            json,
            &cats,
            "https://cfd.prd.pluto.tv",
            "44319783-8c70-4536-a9be-cc7de27ba2f5",
        )
        .unwrap();
        assert!(m3u.starts_with("#EXTM3U\n"));
        assert!(m3u.contains("group-title=\"Pluto TV · Filmes\",Pluto TV Cine Séries"));
        assert!(m3u.contains("tvg-chno=\"18\""));
        assert!(m3u.contains("tvg-logo=\"https://images.pluto.tv/logo.png\""));
        assert!(m3u.contains(
            "https://cfd.prd.pluto.tv/v2/stitch/hls/channel/5f120e94a5714d00074576a1/master.m3u8?deviceId=44319783-8c70-4536-a9be-cc7de27ba2f5"
        ));
    }
    #[test]
    fn reads_pluto_timelines_with_the_list_channel_key() {
        let json = r#"{"data":[{"channelId":"5f12","channelSlug":"x","timelines":[
            {"start":"2026-12-03T12:00:00.000Z","stop":"2026-12-03T15:03:45.000Z","title":"Cine Sucessos",
             "episode":{"description":"no info available"}},
            {"start":"2026-12-03T15:03:45.000Z","stop":"2026-12-03T17:04:45.000Z","title":"Carga Explosiva 3",
             "episode":{"description":"Frank Martin é obrigado a conduzir Valentina."}},
            {"start":"quebrado","stop":"2026-12-03T17:04:45.000Z","title":"Sem hora"}
        ]}]}"#;
        let mut map = ProgramMap::new();
        assert_eq!(parse_pluto_timelines(json, &mut map, 100), 2);
        let list = &map["pluto.5f12"];
        assert_eq!(list[0].description, "");
        assert_eq!(list[1].title, "Carga Explosiva 3");
        assert!(list[1].description.starts_with("Frank Martin é"));
        assert_eq!(list[1].start, parse_xmltv_timestamp("20261203150345").unwrap());
        let mut capped = ProgramMap::new();
        assert_eq!(parse_pluto_timelines(json, &mut capped, 1), 1);
    }

    #[test]
    fn formats_the_guide_start_hour_in_utc() {
        let t = parse_xmltv_timestamp("20261203154512 +0000").unwrap();
        assert_eq!(format_iso8601_hour(t), "2026-12-03T15:00:00.000Z");
        let t = parse_xmltv_timestamp("20240229235959 +0000").unwrap();
        assert_eq!(format_iso8601_hour(t), "2024-02-29T23:00:00.000Z");
        assert_eq!(parse_iso8601_utc("2026-12-03T15:00:00Z"), parse_xmltv_timestamp("20261203150000"));
        assert_eq!(parse_iso8601_utc("2026-12-03 15:00"), None);
    }

    /// Rede real: `cargo test pluto_guide_live -- --ignored`.
    #[test]
    #[ignore]
    fn pluto_guide_live() {
        let dns = DnsResolver::new(vec![]);
        let m3u = fetch_pluto_m3u(&dns).unwrap();
        let ids: Vec<String> = m3u
            .lines()
            .filter_map(|l| l.split("tvg-id=\"").nth(1)?.split('"').next().map(String::from))
            .take(60)
            .collect();
        let now = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_secs() as i64;
        let (map, total) = fetch_pluto_guide(&dns, &ids, now - 3600, 12, 10_000).unwrap();
        println!("{} canais, {total} programas", map.len());
        assert!(total > 0);
        assert!(map.keys().all(|k| k.starts_with("pluto.")));
    }
}
