//! Motor de EPG (Guia de Programação) e heurística de casamento de canais brasileiros
//! (conversão otimizada de `EPGManager` e `getID_EPG` do BrazucaPlay, mais parser XMLTV em streaming).

use std::collections::{HashMap, HashSet};
use std::io::BufRead;
use std::sync::RwLock;

use crate::text::{decode_html_entities, remove_accents};

/// Programa na grade de EPG (timestamps Unix em segundos UTC).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EpgProgram {
    pub channel: String,
    pub title: String,
    pub description: String,
    pub start: i64,
    pub stop: i64,
}

/// Resumo "agora e próximo" para exibição rápida na Home da TV.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct NowNext {
    pub now: Option<EpgProgram>,
    pub next: Option<EpgProgram>,
}

/// Armazenamento leve de EPG em memória, ordenado por horário de início por canal.
#[derive(Default)]
pub struct EpgStore {
    by_channel: RwLock<HashMap<String, Vec<EpgProgram>>>,
}

impl EpgStore {
    pub fn new() -> Self {
        Self::default()
    }

    /// Insere programas e mantém cada canal ordenado por `start` ascendente (sem duplicatas).
    pub fn upsert_programs(&self, programs: Vec<EpgProgram>) {
        let Ok(mut map) = self.by_channel.write() else {
            return;
        };
        for p in programs {
            let entry = map.entry(p.channel.clone()).or_default();
            entry.push(p);
        }
        for list in map.values_mut() {
            list.sort_by_key(|p| (p.start, p.stop));
            list.dedup_by(|a, b| a.start == b.start && a.stop == b.stop && a.title == b.title);
        }
    }

    /// Lista até `limit` programas ainda não encerrados (`stop > now_epoch`) para um canal.
    pub fn list_for_channel(&self, channel: &str, now_epoch: i64, limit: usize) -> Vec<EpgProgram> {
        let Ok(map) = self.by_channel.read() else {
            return Vec::new();
        };
        let Some(list) = map.get(channel) else {
            return Vec::new();
        };
        list.iter()
            .filter(|p| p.stop > now_epoch)
            .take(limit)
            .cloned()
            .collect()
    }

    /// Retorna o programa atual e o próximo para um canal no instante `now_epoch`.
    pub fn now_and_next(&self, channel: &str, now_epoch: i64) -> NowNext {
        let items = self.list_for_channel(channel, now_epoch, 2);
        let mut iter = items.into_iter();
        let first = iter.next();
        let second = iter.next();
        match first {
            Some(p) if p.start <= now_epoch => NowNext {
                now: Some(p),
                next: second,
            },
            Some(p) => NowNext {
                now: None,
                next: Some(p),
            },
            None => NowNext {
                now: None,
                next: None,
            },
        }
    }

    /// Lista programas de um canal dentro do intervalo `[start_epoch, stop_epoch]`.
    pub fn list_interval(&self, channel: &str, start_epoch: i64, stop_epoch: i64) -> Vec<EpgProgram> {
        let Ok(map) = self.by_channel.read() else {
            return Vec::new();
        };
        let Some(list) = map.get(channel) else {
            return Vec::new();
        };
        list.iter()
            .filter(|p| p.start >= start_epoch && p.stop <= stop_epoch)
            .cloned()
            .collect()
    }

    /// Expurga programas encerrados antes de `cutoff_epoch` para manter RAM mínima.
    pub fn purge_before(&self, cutoff_epoch: i64) -> usize {
        let Ok(mut map) = self.by_channel.write() else {
            return 0;
        };
        let mut removed = 0;
        map.retain(|_, list| {
            let before = list.len();
            list.retain(|p| p.stop >= cutoff_epoch);
            removed += before - list.len();
            !list.is_empty()
        });
        removed
    }

    pub fn clear(&self) {
        if let Ok(mut map) = self.by_channel.write() {
            map.clear();
        }
    }

    /// Importa um stream XMLTV filtrando já na leitura pela janela `[window_start, window_end]`
    /// e (opcionalmente) por um conjunto de canais permitidos. Nunca carrega o DOM inteiro.
    pub fn import_xmltv<R: BufRead>(
        &self,
        mut reader: R,
        window_start: i64,
        window_end: i64,
        allowed_channels: Option<&HashSet<String>>,
    ) -> usize {
        let mut line = String::new();
        let mut in_programme = false;
        let mut buf = String::new();
        let mut batch: Vec<EpgProgram> = Vec::with_capacity(256);
        let mut total = 0usize;

        while let Ok(n) = reader.read_line(&mut line) {
            if n == 0 {
                break;
            }
            if !in_programme {
                if let Some(pos) = line.find("<programme") {
                    in_programme = true;
                    buf.clear();
                    buf.push_str(&line[pos..]);
                    if buf.contains("</programme>") {
                        if let Some(prog) = parse_programme_block(&buf, window_start, window_end, allowed_channels) {
                            batch.push(prog);
                            total += 1;
                        }
                        in_programme = false;
                        buf.clear();
                    }
                }
            } else {
                buf.push_str(&line);
                if buf.contains("</programme>") {
                    if let Some(prog) = parse_programme_block(&buf, window_start, window_end, allowed_channels) {
                        batch.push(prog);
                        total += 1;
                    }
                    in_programme = false;
                    buf.clear();
                } else if buf.len() > 16 * 1024 {
                    // Proteção contra entrada malformada sem fechamento.
                    in_programme = false;
                    buf.clear();
                }
            }
            if batch.len() >= 256 {
                self.upsert_programs(std::mem::take(&mut batch));
            }
            line.clear();
        }

        if !batch.is_empty() {
            self.upsert_programs(batch);
        }
        total
    }
}

fn parse_programme_block(
    block: &str,
    window_start: i64,
    window_end: i64,
    allowed_channels: Option<&HashSet<String>>,
) -> Option<EpgProgram> {
    let header_end = block.find('>')?;
    let header = &block[..header_end];

    let channel = extract_attr(header, "channel")?;
    if let Some(allowed) = allowed_channels {
        if !allowed.contains(&channel) {
            return None;
        }
    }

    let start_raw = extract_attr(header, "start")?;
    let stop_raw = extract_attr(header, "stop")?;
    let start = parse_xmltv_timestamp(&start_raw)?;
    let stop = parse_xmltv_timestamp(&stop_raw)?;

    if stop < window_start || start > window_end {
        return None;
    }

    let title = extract_tag_text(block, "title").unwrap_or_default();
    if title.is_empty() {
        return None;
    }
    let description = extract_tag_text(block, "desc").unwrap_or_default();

    Some(EpgProgram {
        channel,
        title: decode_html_entities(title.trim()),
        description: decode_html_entities(description.trim()),
        start,
        stop,
    })
}

fn extract_attr(header: &str, name: &str) -> Option<String> {
    let needle = format!("{name}=\"");
    let pos = header.find(&needle)?;
    let rest = &header[pos + needle.len()..];
    let end = rest.find('"')?;
    Some(rest[..end].to_string())
}

fn extract_tag_text<'a>(block: &'a str, tag: &str) -> Option<&'a str> {
    let open = format!("<{tag}");
    let start_tag = block.find(&open)?;
    let after_open = &block[start_tag + open.len()..];
    let content_start = after_open.find('>')? + 1;
    let close = format!("</{tag}>");
    let rest = &after_open[content_start..];
    let end = rest.find(&close)?;
    Some(&rest[..end])
}

/// Faz o parse de timestamps XMLTV (`YYYYMMDDHHMMSS +HHMM` ou `YYYYMMDDHHMMSS`) para epoch UTC.
pub fn parse_xmltv_timestamp(raw: &str) -> Option<i64> {
    let s = raw.trim();
    if s.len() < 14 {
        return None;
    }
    let year: i64 = s[0..4].parse().ok()?;
    let month: i64 = s[4..6].parse().ok()?;
    let day: i64 = s[6..8].parse().ok()?;
    let hour: i64 = s[8..10].parse().ok()?;
    let min: i64 = s[10..12].parse().ok()?;
    let sec: i64 = s[12..14].parse().ok()?;

    let days = days_from_civil(year, month, day)?;
    let mut epoch = days * 86_400 + hour * 3_600 + min * 60 + sec;

    let tz = s[14..].trim();
    if tz.len() >= 5 && (tz.starts_with('+') || tz.starts_with('-')) {
        let sign: i64 = if tz.starts_with('+') { 1 } else { -1 };
        let tz_h: i64 = tz[1..3].parse().ok()?;
        let tz_m: i64 = tz[3..5].parse().ok()?;
        let offset = sign * (tz_h * 3_600 + tz_m * 60);
        epoch -= offset;
    }
    Some(epoch)
}

/// Algoritmo de Howard Hinnant para converter data civil gregoriana em dias desde 1970-01-01.
fn days_from_civil(y: i64, m: i64, d: i64) -> Option<i64> {
    if !(1..=12).contains(&m) || !(1..=31).contains(&d) {
        return None;
    }
    let y = y - if m <= 2 { 1 } else { 0 };
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400;
    let doy = (153 * (m + if m > 2 { -3 } else { 9 }) + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    Some(era * 146_097 + doe - 719_468)
}

/// Trunca texto até `max_chars` caracteres sem cortar palavras no meio (`_truncar_texto`).
pub fn truncate_word_safe(text: &str, max_chars: usize) -> String {
    let char_count = text.chars().count();
    if char_count <= max_chars {
        return text.to_string();
    }
    let prefix: String = text.chars().take(max_chars).collect();
    if let Some(last_space) = prefix.rfind(' ') {
        if last_space > 0 {
            return format!("{}...", &prefix[..last_space]);
        }
    }
    format!("{prefix}...")
}

/// Verifica se `word` aparece como palavra isolada em `haystack`, não seguida por nenhum token de `blocked_next`.
fn has_word_not_followed_by(haystack: &str, word: &str, blocked_next: &[&str]) -> bool {
    let bytes = haystack.as_bytes();
    let wlen = word.len();
    let mut offset = 0;
    while let Some(rel) = haystack[offset..].find(word) {
        let start = offset + rel;
        let end = start + wlen;
        let left_ok = start == 0 || !bytes[start - 1].is_ascii_alphanumeric();
        let right_ok = end == bytes.len() || !bytes[end].is_ascii_alphanumeric();
        if left_ok && right_ok {
            let tail = haystack[end..].trim_start();
            let blocked = blocked_next.iter().any(|b| {
                if let Some(rest) = tail.strip_prefix(b) {
                    rest.is_empty() || !rest.as_bytes()[0].is_ascii_alphanumeric()
                } else {
                    false
                }
            });
            if !blocked {
                return true;
            }
        }
        offset = end;
    }
    false
}

fn has_word(haystack: &str, word: &str) -> bool {
    has_word_not_followed_by(haystack, word, &[])
}

/// Infere o ID de EPG brasileiro (`.br`) a partir do nome do canal (conversão fiel e otimizada
/// das 85+ regras de `getID_EPG` do BrazucaPlay, sem regex).
pub fn match_br_epg_id(raw_name: &str) -> Option<&'static str> {
    let ascii = remove_accents(raw_name).to_ascii_lowercase();
    let s = ascii.as_str();

    if s.contains("a&e") || has_word(s, "ae") {
        return Some("Ae.br");
    }
    if has_word(s, "amc") {
        return Some("Amc.br");
    }
    if s.contains("animal planet") {
        return Some("Animalplanet.br");
    }
    if s.contains("arte 1") || s.contains("arte1") {
        return Some("Arte1.br");
    }
    if has_word(s, "axn") {
        return Some("Axn.br");
    }
    if s.contains("babytv") || s.contains("baby tv") {
        return Some("BabyTV.br");
    }
    if s.contains("band news") || s.contains("bandnews") {
        return Some("Bandnews.br");
    }
    if s.contains("band sports") || s.contains("bandsports") {
        return Some("Bandsportshd.br");
    }
    if has_word(s, "band") {
        return Some("BandRede.br");
    }
    if has_word(s, "bis") {
        return Some("Bishd.br");
    }
    if s.contains("boomerang") {
        return Some("Boomerang.br");
    }
    if s.contains("canal brasil") {
        return Some("Canalbrasil.br");
    }
    if s.contains("cancao nova") {
        return Some("CancaoNova.br");
    }
    if s.contains("cartoon network") {
        return Some("Cartoonnetwork.br");
    }
    if s.contains("cinemax") {
        return Some("Cinemax.br");
    }
    if s.contains("cnn brasil") {
        return Some("Cnnbrasil.br");
    }
    if s.contains("combate") {
        return Some("Combatehd.br");
    }
    if s.contains("comedy central") {
        return Some("Comedycentral.br");
    }
    if s.contains("cultura") {
        return Some("Tvcultura.br");
    }
    if s.contains("curta") {
        return Some("Curta.br");
    }
    if s.contains("discovery civilization") {
        return Some("DiscoveryCivilization.br");
    }
    if s.contains("discovery home") || s.contains("h&h") {
        return Some("Homehealth.br");
    }
    if s.contains("discovery kids") {
        return Some("Discoverykids.br");
    }
    if s.contains("discovery science") {
        return Some("DiscoveryScience.br");
    }
    if s.contains("discovery turbo") {
        return Some("Discturbohd.br");
    }
    if s.contains("discovery world") {
        return Some("Discoveryworldhd.br");
    }
    if s.contains("discovery channel") {
        return Some("Discovery.br");
    }
    if s.contains("disney junior") || s.contains("disney jr") {
        return Some("Disneyjrhd.br");
    }
    if s.contains("disney xd") {
        return Some("Disneyxd.br");
    }
    if s.contains("disney channel") && !s.contains("plus") && !s.contains('+') {
        return Some("Disneychannel.br");
    }
    if s.contains("e!") {
        return Some("E.br");
    }
    if s.contains("espn brasil") {
        return Some("Espnbrasil.br");
    }
    if s.contains("espn extra") {
        return Some("Espnextra.br");
    }
    if s.contains("espn 2") || s.contains("espn2") {
        return Some("ESPN+.br");
    }
    if has_word_not_followed_by(s, "espn", &["2", "3", "4", "5", "6", "brasil", "extra"]) {
        return Some("ESPNInternational.br");
    }
    if s.contains("fish tv") {
        return Some("Fishtv.br");
    }
    if s.contains("food network") {
        return Some("Foodnetworkhd.br");
    }
    if s.contains("fox life") || s.contains("star life") {
        return Some("Foxlife.br");
    }
    if s.contains("fox premium 1") || s.contains("star hits 1") {
        return Some("Foxpremium1.br");
    }
    if s.contains("fox premium 2") || s.contains("star hits 2") {
        return Some("Foxpremium2.br");
    }
    if s.contains("fox sports 2") {
        return Some("Foxsports2.br");
    }
    if s.contains("fox sports") {
        return Some("Foxsports.br");
    }
    if has_word(s, "fox")
        && !s.contains("life")
        && !s.contains("premium")
        && !s.contains("sports")
        && !s.contains("news")
        && !s.contains("25")
    {
        return Some("Fox.br");
    }
    if has_word(s, "fx") && !has_word(s, "us") {
        return Some("Fx.br");
    }
    if s.contains("film & arts") || s.contains("film and arts") {
        return Some("FilmArts.br");
    }
    if s.contains("globo news") || s.contains("globonews") {
        return Some("Globonews.br");
    }
    if s.contains("globo sp")
        || (has_word(s, "globo") && !s.contains("mais globosat") && !s.contains("nordeste"))
    {
        return Some("Globosp.br");
    }
    if s.contains("gloobinho") {
        return Some("Gloobinho.br");
    }
    if s.contains("gloob") {
        return Some("Gloob.br");
    }
    if has_word(s, "gnt") {
        return Some("Gnt.br");
    }
    if s.contains("hbo 2") || s.contains("hbo2") {
        return Some("Hbo2.br");
    }
    if s.contains("hbo family") {
        return Some("Hbofamily.br");
    }
    if s.contains("hbo plus") {
        return Some("Hboplus.br");
    }
    if s.contains("hbo signature") {
        return Some("Hbosignature.br");
    }
    if has_word(s, "hbo") {
        return Some("Hbo.br");
    }
    if has_word(s, "h2") || s.contains("history 2") {
        return Some("H2.br");
    }
    if s.contains("history") {
        return Some("Historychannel.br");
    }
    if s.contains("hgtv") {
        return Some("Hgtv.br");
    }
    if (has_word(s, "id") || s.contains("investigacao discovery")) && !s.contains("kids") {
        return Some("Investigacaodiscoveryid.br");
    }
    if s.contains("lifetime") {
        return Some("Lifetime.br");
    }
    if s.contains("megapix") {
        return Some("Megapix.br");
    }
    if has_word(s, "mtv") && !has_word(s, "us") {
        return Some("Mtv.br");
    }
    if s.contains("multishow") {
        return Some("Multishow.br");
    }
    if s.contains("nat geo kids") {
        return Some("Natgeokids.br");
    }
    if s.contains("nat geo wild") {
        return Some("Natgeowildhd.br");
    }
    if s.contains("nat geo") || s.contains("national geographic") {
        return Some("Nationalgeographic.br");
    }
    if s.contains("nick jr") || s.contains("nick junior") {
        return Some("NickJr.br");
    }
    if has_word(s, "nick") || s.contains("nickelodeon") {
        return Some("Nickelodeon.br");
    }
    if has_word(s, "off") && !s.contains("cnn") {
        return Some("Off.br");
    }
    if s.contains("paramount") {
        return Some("Paramounthd.br");
    }
    if has_word_not_followed_by(s, "premiere", &["2", "3", "4", "5", "6", "7", "8", "9"]) {
        return Some("Premierefchd.br");
    }
    if s.contains("prime box") {
        return Some("Primeboxbrazil.br");
    }
    if s.contains("record news") {
        return Some("Recordnews.br");
    }
    if has_word(s, "record") {
        return Some("Rederecord.br");
    }
    if s.contains("rede brasil") {
        return Some("Redebrasil.br");
    }
    if s.contains("rede tv") || s.contains("redetv") {
        return Some("Redetv.br");
    }
    if s.contains("rede vida") {
        return Some("Redevida.br");
    }
    if has_word(s, "sbt") {
        return Some("Sbt.br");
    }
    if s.contains("sony") {
        return Some("Sony.br");
    }
    if s.contains("space") {
        return Some("Space.br");
    }
    if s.contains("sportv 3") || s.contains("sportv3") {
        return Some("Sportv3.br");
    }
    if s.contains("sportv 2") || s.contains("sportv2") {
        return Some("Sportv2.br");
    }
    if has_word_not_followed_by(s, "sportv", &["2", "3", "4", "5", "6", "7"]) {
        return Some("Sportv.br");
    }
    if s.contains("studio universal") {
        return Some("Studiouniversal.br");
    }
    if s.contains("universal") {
        return Some("Universalchannel.br");
    }
    if s.contains("syfy") || s.contains("usa network") {
        return Some("Syfy.br");
    }
    if has_word(s, "tbs") {
        return Some("Tbs.br");
    }
    if has_word(s, "tcm") {
        return Some("Tcm.br");
    }
    if s.contains("telecine action") || s.contains("tc action") {
        return Some("Tcaction.br");
    }
    if s.contains("telecine cult") || s.contains("tc cult") {
        return Some("Tccult.br");
    }
    if s.contains("telecine fun") || s.contains("tc fun") {
        return Some("Tcfun.br");
    }
    if s.contains("telecine pipoca") || s.contains("tc pipoca") {
        return Some("Tcpipoca.br");
    }
    if s.contains("telecine premium") || s.contains("tc premium") {
        return Some("Tcpremium.br");
    }
    if s.contains("telecine touch") || s.contains("tc touch") {
        return Some("Tctouch.br");
    }
    if has_word(s, "tlc") {
        return Some("Tlc.br");
    }
    if s.contains("tnt serie") {
        return Some("TNTSerie.br");
    }
    if has_word(s, "tnt") && !s.contains("serie") && !s.contains("novela") {
        return Some("Tnt.br");
    }
    if s.contains("tooncast") {
        return Some("Tooncast.br");
    }
    if s.contains("trutv") {
        return Some("Trutv.br");
    }
    if s.contains("tv gazeta") {
        return Some("TVGazeta.br");
    }
    if s.contains("vh1 megahits") {
        return Some("VH1MegaHits.br");
    }
    if has_word(s, "vh1") {
        return Some("VH1HD.br");
    }
    if has_word(s, "viva") || s.contains("globoplay novelas") {
        return Some("Viva.br");
    }
    if s.contains("warner") {
        return Some("Warnerchannel.br");
    }
    if s.contains("woohoo") {
        return Some("Woohoo.br");
    }
    if s.contains("zoomoo") {
        return Some("Zoomoo.br");
    }

    None
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    #[test]
    fn matches_brazilian_channels_accurately() {
        assert_eq!(match_br_epg_id("Globo SP FHD"), Some("Globosp.br"));
        assert_eq!(match_br_epg_id("Globo News HD"), Some("Globonews.br"));
        assert_eq!(match_br_epg_id("SporTV 2 FHD"), Some("Sportv2.br"));
        assert_eq!(match_br_epg_id("SporTV FHD"), Some("Sportv.br"));
        assert_eq!(match_br_epg_id("ESPN Brasil HD"), Some("Espnbrasil.br"));
        assert_eq!(match_br_epg_id("ESPN 2 HD"), Some("ESPN+.br"));
        assert_eq!(match_br_epg_id("ESPN FHD"), Some("ESPNInternational.br"));
        assert_eq!(match_br_epg_id("TNT Séries HD"), Some("TNTSerie.br"));
        assert_eq!(match_br_epg_id("TNT FHD"), Some("Tnt.br"));
        assert_eq!(match_br_epg_id("Telecine Action"), Some("Tcaction.br"));
        assert_eq!(match_br_epg_id("Canção Nova"), Some("CancaoNova.br"));
        assert_eq!(match_br_epg_id("Canal Desconhecido XYZ"), None);
    }

    #[test]
    fn imports_xmltv_streaming_and_queries_now_next() {
        let xml = r#"<tv>
<programme start="20261203120000 +0000" stop="20261203130000 +0000" channel="Globosp.br">
  <title>Jornal Hoje</title>
  <desc>Not&iacute;cias do Brasil &amp; mundo.</desc>
</programme>
<programme start="20261203130000 +0000" stop="20261203150000 +0000" channel="Globosp.br">
  <title>Sessão da Tarde</title>
  <desc>Filme clássico.</desc>
</programme>
</tv>"#;
        let t0 = parse_xmltv_timestamp("20261203120000 +0000").unwrap();
        let store = EpgStore::new();
        let count = store.import_xmltv(Cursor::new(xml), t0 - 3600, t0 + 86_400, None);
        assert_eq!(count, 2);

        let nn = store.now_and_next("Globosp.br", t0 + 600);
        assert_eq!(nn.now.as_ref().unwrap().title, "Jornal Hoje");
        assert_eq!(
            nn.now.as_ref().unwrap().description,
            "Notícias do Brasil & mundo."
        );
        assert_eq!(nn.next.as_ref().unwrap().title, "Sessão da Tarde");
    }

    #[test]
    fn truncates_without_cutting_words() {
        assert_eq!(
            truncate_word_safe("Uma descrição bem longa de teste", 16),
            "Uma descrição..."
        );
        assert_eq!(truncate_word_safe("Curta", 16), "Curta");
    }
}
