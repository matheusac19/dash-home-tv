//! Motor de EPG (Guia de Programação) e heurística de casamento de canais brasileiros
//! (conversão otimizada de `EPGManager` e `getID_EPG` do BrazucaPlay, mais parser XMLTV em streaming).

use std::collections::{HashMap, HashSet};
use std::io::{self, BufRead, BufReader, Read};
use std::sync::{PoisonError, RwLock, RwLockReadGuard, RwLockWriteGuard};

use flate2::read::MultiGzDecoder;

use crate::dns::DnsResolver;
use crate::http_client::get_streaming;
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

/// Teto de programas na memória (todas as fontes somadas). ~300 bytes cada: ~24 MB no pior caso.
pub const MAX_PROGRAMS: usize = 80_000;
/// Um `<programme>` maior que isto é descartado (entrada malformada ou sem fechamento).
const MAX_BLOCK_BYTES: usize = 16 * 1024;
const MAX_TITLE_CHARS: usize = 120;
const MAX_DESC_CHARS: usize = 200;
const PROGRAMME_OPEN: &[u8] = b"<programme";
const PROGRAMME_CLOSE: &[u8] = b"</programme>";

/// Programas agrupados por canal, cada lista ordenada por `start`.
pub type ProgramMap = HashMap<String, Vec<EpgProgram>>;

/// Armazenamento leve de EPG em memória, ordenado por horário de início por canal.
#[derive(Default)]
pub struct EpgStore {
    by_channel: RwLock<ProgramMap>,
}

impl EpgStore {
    pub fn new() -> Self {
        Self::default()
    }

    // Um pânico com o lock na mão não pode desligar o guia pelo resto da sessão.
    fn read_map(&self) -> RwLockReadGuard<'_, ProgramMap> {
        self.by_channel.read().unwrap_or_else(PoisonError::into_inner)
    }

    fn write_map(&self) -> RwLockWriteGuard<'_, ProgramMap> {
        self.by_channel.write().unwrap_or_else(PoisonError::into_inner)
    }

    /// Insere programas e mantém ordenados (sem duplicatas) só os canais que receberam algo.
    pub fn upsert_programs(&self, programs: Vec<EpgProgram>) {
        let mut grouped = ProgramMap::new();
        for p in programs {
            grouped.entry(p.channel.clone()).or_default().push(p);
        }
        self.merge(grouped);
    }

    /// Junta um mapa já agrupado ao guia atual.
    pub fn merge(&self, incoming: ProgramMap) {
        let mut map = self.write_map();
        for (channel, programs) in incoming {
            let list = map.entry(channel).or_default();
            list.extend(programs);
            sort_and_dedup(list);
        }
    }

    /// Troca o guia inteiro de uma vez: quem consulta nunca vê o guia pela metade.
    pub fn replace_all(&self, mut incoming: ProgramMap) {
        for list in incoming.values_mut() {
            sort_and_dedup(list);
        }
        let old = std::mem::replace(&mut *self.write_map(), incoming);
        drop(old); // libera o guia antigo fora do lock
    }

    pub fn program_count(&self) -> usize {
        self.read_map().values().map(Vec::len).sum()
    }

    pub fn channel_count(&self) -> usize {
        self.read_map().len()
    }

    /// Lista até `limit` programas ainda não encerrados (`stop > now_epoch`) para um canal.
    pub fn list_for_channel(&self, channel: &str, now_epoch: i64, limit: usize) -> Vec<EpgProgram> {
        let map = self.read_map();
        let Some(list) = map.get(channel) else {
            return Vec::new();
        };
        // Lista ordenada por início: pula direto para perto de "agora".
        let from = list.partition_point(|p| p.stop <= now_epoch);
        list[from..]
            .iter()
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
        let map = self.read_map();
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
        let mut map = self.write_map();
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
        let old = std::mem::take(&mut *self.write_map());
        drop(old);
    }

    /// Importa um stream XMLTV e junta ao guia atual. Veja [`parse_xmltv`].
    pub fn import_xmltv<R: Read>(
        &self,
        reader: R,
        window_start: i64,
        window_end: i64,
        allowed_channels: Option<&HashSet<String>>,
    ) -> usize {
        let room = MAX_PROGRAMS.saturating_sub(self.program_count());
        let (map, total) = parse_xmltv(reader, window_start, window_end, allowed_channels, room);
        self.merge(map);
        total
    }
}

/// Teto do XMLTV já descompactado: protege contra "bomba" de compressão e download sem fim.
const MAX_XMLTV_BYTES: u64 = 512 * 1024 * 1024;

/// Baixa um XMLTV (texto ou `.gz`, detectado pelos bytes `1f 8b`, não pelo nome) e lê em
/// streaming: o arquivo nunca fica inteiro na memória nem atravessa a JNI como `String`.
pub fn fetch_xmltv(
    url: &str,
    dns: &DnsResolver,
    window_start: i64,
    window_end: i64,
    allowed_channels: Option<&HashSet<String>>,
    max_programs: usize,
) -> Result<(ProgramMap, usize), String> {
    let resp = get_streaming(url, &[], dns).map_err(|e| format!("Falha ao baixar o guia: {e}"))?;
    if resp.status != 200 {
        return Err(format!("Guia retornou HTTP {}", resp.status));
    }
    Ok(parse_xmltv_maybe_gzip(resp, window_start, window_end, allowed_channels, max_programs))
}

/// Lê um XMLTV que pode vir compactado em gzip (um ou mais membros).
pub fn parse_xmltv_maybe_gzip<R: Read>(
    reader: R,
    window_start: i64,
    window_end: i64,
    allowed_channels: Option<&HashSet<String>>,
    max_programs: usize,
) -> (ProgramMap, usize) {
    let mut reader = BufReader::with_capacity(32 * 1024, reader);
    let gzip = reader.fill_buf().map(|b| b.starts_with(&[0x1f, 0x8b])).unwrap_or(false);
    if gzip {
        let plain = MultiGzDecoder::new(reader).take(MAX_XMLTV_BYTES);
        parse_xmltv(plain, window_start, window_end, allowed_channels, max_programs)
    } else {
        let plain = reader.take(MAX_XMLTV_BYTES);
        parse_xmltv(plain, window_start, window_end, allowed_channels, max_programs)
    }
}

fn sort_and_dedup(list: &mut Vec<EpgProgram>) {
    list.sort_by_key(|p| (p.start, p.stop));
    list.dedup_by(|a, b| a.start == b.start && a.stop == b.stop && a.title == b.title);
}

/// Lê um XMLTV em streaming e devolve os programas da janela `[window_start, window_end]`
/// (e, se houver, só dos canais permitidos), no máximo `max_programs`.
///
/// Varre bytes num buffer rolante em vez de linhas: guias gerados numa linha só (comum) não
/// viram uma `String` gigante, e acento em Latin-1 não interrompe a leitura (cada bloco é
/// convertido com `from_utf8_lossy`). A memória fica em ~`MAX_BLOCK_BYTES` + 32 KB.
pub fn parse_xmltv<R: Read>(
    mut reader: R,
    window_start: i64,
    window_end: i64,
    allowed_channels: Option<&HashSet<String>>,
    max_programs: usize,
) -> (ProgramMap, usize) {
    let mut map = ProgramMap::new();
    let mut total = 0usize;
    let mut buf: Vec<u8> = Vec::with_capacity(64 * 1024);
    let mut chunk = vec![0u8; 32 * 1024];

    'read: loop {
        // Consome todos os blocos completos que já estão no buffer. `pos` avança sem mover
        // bytes; o buffer só é compactado uma vez por leitura (não uma vez por programa).
        let mut pos = 0usize;
        loop {
            let Some(rel_start) = find_bytes(&buf[pos..], PROGRAMME_OPEN) else {
                // Guarda só o finalzinho: a abertura pode ter vindo partida entre dois pedaços.
                pos = pos.max(buf.len().saturating_sub(PROGRAMME_OPEN.len() - 1));
                break;
            };
            let start = pos + rel_start;
            let close = find_bytes(&buf[start..], PROGRAMME_CLOSE);
            // Outra abertura antes do fechamento: a primeira ficou órfã e é descartada.
            let inner_from = start + PROGRAMME_OPEN.len();
            let inner_to = close.map_or(buf.len(), |rel| start + rel);
            if inner_from < inner_to {
                if let Some(inner) = find_bytes(&buf[inner_from..inner_to], PROGRAMME_OPEN) {
                    pos = inner_from + inner;
                    continue;
                }
            }
            match close {
                Some(rel) => {
                    let end = start + rel + PROGRAMME_CLOSE.len();
                    let block = String::from_utf8_lossy(&buf[start..end]);
                    if let Some(prog) =
                        parse_programme_block(&block, window_start, window_end, allowed_channels)
                    {
                        map.entry(prog.channel.clone()).or_default().push(prog);
                        total += 1;
                        if total >= max_programs {
                            break 'read;
                        }
                    }
                    pos = end;
                }
                None if buf.len() - start > MAX_BLOCK_BYTES => {
                    // Bloco sem fechamento: pula esta abertura e segue procurando.
                    pos = inner_from;
                }
                None => {
                    pos = start;
                    break;
                }
            }
        }
        buf.drain(..pos);

        let n = match reader.read(&mut chunk) {
            Ok(0) => break,
            Ok(n) => n,
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => break, // rede caiu no meio: fica com o que já leu
        };
        buf.extend_from_slice(&chunk[..n]);
    }
    (map, total)
}

fn find_bytes(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    let first = *needle.first()?;
    let mut offset = 0;
    while offset + needle.len() <= haystack.len() {
        let rel = haystack[offset..=haystack.len() - needle.len()]
            .iter()
            .position(|&b| b == first)?;
        let at = offset + rel;
        if &haystack[at..at + needle.len()] == needle {
            return Some(at);
        }
        offset = at + 1;
    }
    None
}

fn parse_programme_block(
    block: &str,
    window_start: i64,
    window_end: i64,
    allowed_channels: Option<&HashSet<String>>,
) -> Option<EpgProgram> {
    let header_end = block.find('>')?;
    let header = &block[..header_end];

    let channel = decode_html_entities(&extract_attr(header, "channel")?);
    if channel.is_empty() {
        return None;
    }
    if let Some(allowed) = allowed_channels {
        if !allowed.contains(&channel) {
            return None;
        }
    }

    let start_raw = extract_attr(header, "start")?;
    let stop_raw = extract_attr(header, "stop")?;
    let start = parse_xmltv_timestamp(&start_raw)?;
    let stop = parse_xmltv_timestamp(&stop_raw)?;

    if stop <= start || stop < window_start || start > window_end {
        return None;
    }

    let title = extract_tag_text(block, "title").unwrap_or_default();
    let title = clean_text(title, MAX_TITLE_CHARS);
    if title.is_empty() {
        return None;
    }
    let description = clean_text(extract_tag_text(block, "desc").unwrap_or_default(), MAX_DESC_CHARS);

    Some(EpgProgram {
        channel,
        title,
        description,
        start,
        stop,
    })
}

/// Tira CDATA, decodifica entidades, junta espaços e corta no tamanho máximo.
fn clean_text(raw: &str, max_chars: usize) -> String {
    let raw = raw.trim();
    let raw = raw
        .strip_prefix("<![CDATA[")
        .and_then(|s| s.strip_suffix("]]>"))
        .unwrap_or(raw);
    let decoded = decode_html_entities(raw);
    let collapsed = decoded.split_whitespace().collect::<Vec<_>>().join(" ");
    truncate_word_safe(&collapsed, max_chars)
}

fn extract_attr(header: &str, name: &str) -> Option<String> {
    // Exige separador antes do nome: `channel=` não pode casar dentro de `xchannel=`.
    for quote in ['"', '\''] {
        let needle = format!("{name}={quote}");
        let mut from = 0;
        while let Some(rel) = header[from..].find(&needle) {
            let pos = from + rel;
            let before_ok = pos == 0 || header.as_bytes()[pos - 1].is_ascii_whitespace();
            let rest = &header[pos + needle.len()..];
            if before_ok {
                let end = rest.find(quote)?;
                return Some(rest[..end].to_string());
            }
            from = pos + needle.len();
        }
    }
    None
}

fn extract_tag_text<'a>(block: &'a str, tag: &str) -> Option<&'a str> {
    let open = format!("<{tag}");
    let mut from = 0;
    loop {
        let start_tag = from + block[from..].find(&open)?;
        let after_open = &block[start_tag + open.len()..];
        // `<title` não pode casar `<titles`: o próximo caractere fecha ou abre atributos.
        match after_open.as_bytes().first() {
            Some(b'>') | Some(b' ') | Some(b'\t') | Some(b'\n') | Some(b'\r') => {}
            _ => {
                from = start_tag + open.len();
                continue;
            }
        }
        let content_start = after_open.find('>')? + 1;
        let close = format!("</{tag}>");
        let rest = &after_open[content_start..];
        let end = rest.find(&close)?;
        return Some(&rest[..end]);
    }
}

/// Faz o parse de timestamps XMLTV (`YYYYMMDDHHMMSS +HHMM` ou `YYYYMMDDHHMMSS`) para epoch UTC.
pub fn parse_xmltv_timestamp(raw: &str) -> Option<i64> {
    let s = raw.trim();
    // Só dígitos ASCII nos 14 primeiros bytes e fuso ASCII: fatiar por byte nunca cai no meio
    // de um caractere (o que daria pânico) vindo de um guia malformado.
    if s.len() < 14 || !s.as_bytes()[..14].iter().all(u8::is_ascii_digit) || !s.is_ascii() {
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

    /// Entrega poucos bytes por leitura, como uma rede lenta: as tags chegam partidas.
    struct Trickle<'a> {
        data: &'a [u8],
        step: usize,
    }

    impl Read for Trickle<'_> {
        fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
            let n = self.step.min(buf.len()).min(self.data.len());
            buf[..n].copy_from_slice(&self.data[..n]);
            self.data = &self.data[n..];
            Ok(n)
        }
    }

    fn programme(channel: &str, start: &str, stop: &str, title: &str) -> String {
        format!(
            r#"<programme start="{start} +0000" stop="{stop} +0000" channel="{channel}"><title lang="pt">{title}</title></programme>"#
        )
    }

    #[test]
    fn reads_a_guide_written_on_a_single_line() {
        let xml = format!(
            "<tv>{}{}{}</tv>",
            programme("a.br", "20261203120000", "20261203130000", "Um"),
            programme("a.br", "20261203130000", "20261203140000", "Dois"),
            programme("b.br", "20261203120000", "20261203140000", "Tres"),
        );
        let (map, total) = parse_xmltv(Cursor::new(xml), 0, i64::MAX, None, MAX_PROGRAMS);
        assert_eq!(total, 3);
        assert_eq!(map["a.br"].len(), 2);
        assert_eq!(map["b.br"][0].title, "Tres");
    }

    #[test]
    fn tags_split_between_reads_are_still_found() {
        let xml = format!(
            "<tv>\n{}\n{}\n</tv>",
            programme("a.br", "20261203120000", "20261203130000", "Um"),
            programme("a.br", "20261203130000", "20261203140000", "Dois"),
        );
        for step in [1, 3, 7, 11] {
            let reader = Trickle { data: xml.as_bytes(), step };
            let (_, total) = parse_xmltv(reader, 0, i64::MAX, None, MAX_PROGRAMS);
            assert_eq!(total, 2, "leitura de {step} em {step} bytes");
        }
    }

    #[test]
    fn latin1_text_does_not_stop_the_import() {
        let mut xml = b"<tv>".to_vec();
        // "Sess\xe3o" em Latin-1: byte inválido em UTF-8.
        xml.extend_from_slice(
            b"<programme start=\"20261203120000 +0000\" stop=\"20261203130000 +0000\" channel=\"a.br\"><title>Sess\xe3o</title></programme>",
        );
        xml.extend_from_slice(programme("a.br", "20261203130000", "20261203140000", "Depois").as_bytes());
        xml.extend_from_slice(b"</tv>");
        let (map, total) = parse_xmltv(Cursor::new(xml), 0, i64::MAX, None, MAX_PROGRAMS);
        assert_eq!(total, 2);
        assert!(map["a.br"][0].title.starts_with("Sess"));
        assert_eq!(map["a.br"][1].title, "Depois");
    }

    #[test]
    fn unclosed_block_is_skipped_and_the_rest_is_read() {
        let junk = "x".repeat(MAX_BLOCK_BYTES + 10);
        let xml = format!(
            "<tv><programme channel=\"a.br\" start=\"20261203120000\" stop=\"20261203130000\"><title>{junk}{}</tv>",
            programme("b.br", "20261203130000", "20261203140000", "Fica"),
        );
        let (map, total) = parse_xmltv(Cursor::new(xml), 0, i64::MAX, None, MAX_PROGRAMS);
        assert_eq!(total, 1);
        assert_eq!(map["b.br"][0].title, "Fica");
    }

    #[test]
    fn import_respects_the_program_cap_and_the_channel_filter() {
        let mut xml = String::from("<tv>");
        for i in 0..50 {
            let start = format!("2026120312{:02}00", i);
            let stop = format!("2026120312{:02}30", i);
            xml.push_str(&programme("a.br", &start, &stop, &format!("P{i}")));
            xml.push_str(&programme("fora.br", &start, &stop, "Ignorado"));
        }
        xml.push_str("</tv>");
        let allowed: HashSet<String> = ["a.br".to_string()].into_iter().collect();
        let (map, total) = parse_xmltv(Cursor::new(xml), 0, i64::MAX, Some(&allowed), 10);
        assert_eq!(total, 10);
        assert!(!map.contains_key("fora.br"));
    }

    #[test]
    fn replace_all_swaps_the_guide_and_keeps_it_sorted() {
        let store = EpgStore::new();
        store.upsert_programs(vec![EpgProgram {
            channel: "velho.br".into(),
            title: "Antigo".into(),
            description: String::new(),
            start: 0,
            stop: 10,
        }]);
        let xml = format!(
            "<tv>{}{}</tv>",
            programme("a.br", "20261203130000", "20261203140000", "Segundo"),
            programme("a.br", "20261203120000", "20261203130000", "Primeiro"),
        );
        let (map, _) = parse_xmltv(Cursor::new(xml), 0, i64::MAX, None, MAX_PROGRAMS);
        store.replace_all(map);
        assert_eq!(store.channel_count(), 1);
        let t = parse_xmltv_timestamp("20261203120500 +0000").unwrap();
        let nn = store.now_and_next("a.br", t);
        assert_eq!(nn.now.unwrap().title, "Primeiro");
        assert_eq!(nn.next.unwrap().title, "Segundo");
    }

    #[test]
    fn bad_timestamps_never_panic() {
        assert_eq!(parse_xmltv_timestamp("2026120312000ç +0000"), None);
        assert_eq!(parse_xmltv_timestamp("20261203120000 +çç00"), None);
        assert_eq!(parse_xmltv_timestamp("abc"), None);
        assert!(parse_xmltv_timestamp("20261203120000 -0300").is_some());
    }

    #[test]
    fn attribute_lookup_needs_a_word_boundary() {
        assert_eq!(extract_attr(r#"<programme xchannel="x" channel="y""#, "channel").as_deref(), Some("y"));
        assert_eq!(extract_attr("<programme channel='z'", "channel").as_deref(), Some("z"));
    }

    #[test]
    fn gzip_guides_are_detected_by_their_bytes() {
        use flate2::write::GzEncoder;
        use std::io::Write;
        let xml = format!(
            "<tv>{}</tv>",
            programme("a.br", "20261203120000", "20261203130000", "Compactado"),
        );
        let mut enc = GzEncoder::new(Vec::new(), flate2::Compression::default());
        enc.write_all(xml.as_bytes()).unwrap();
        let gz = enc.finish().unwrap();
        let (map, total) = parse_xmltv_maybe_gzip(Cursor::new(gz), 0, i64::MAX, None, MAX_PROGRAMS);
        assert_eq!(total, 1);
        assert_eq!(map["a.br"][0].title, "Compactado");
        let (_, plain) = parse_xmltv_maybe_gzip(Cursor::new(xml), 0, i64::MAX, None, MAX_PROGRAMS);
        assert_eq!(plain, 1);
        // Lixo com cabeçalho gzip: não trava nem entra em pânico.
        let (_, broken) = parse_xmltv_maybe_gzip(Cursor::new(vec![0x1f, 0x8b, 0, 1, 2, 3]), 0, i64::MAX, None, 10);
        assert_eq!(broken, 0);
    }

    /// Desempenho: `cargo test --release big_guide_speed -- --ignored --nocapture`.
    #[test]
    #[ignore]
    fn big_guide_speed() {
        let one = format!(
            "{}\n",
            programme("fora.br", "20261203120000", "20261203130000", &"Programa longo ".repeat(10))
        );
        let xml = one.repeat(100 * 1024 * 1024 / one.len());
        let allowed: HashSet<String> = ["a.br".to_string()].into_iter().collect();
        let started = std::time::Instant::now();
        let (_, total) = parse_xmltv(Cursor::new(xml.as_bytes()), 0, i64::MAX, Some(&allowed), MAX_PROGRAMS);
        println!("{} MB em {:?} ({total} programas)", xml.len() / 1024 / 1024, started.elapsed());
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
