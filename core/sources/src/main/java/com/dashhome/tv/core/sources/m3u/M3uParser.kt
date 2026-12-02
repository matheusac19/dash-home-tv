package com.dashhome.tv.core.sources.m3u

import okio.BufferedSource

/**
 * Leitor de M3U/M3U8 linha a linha: a lista nunca fica inteira em memória.
 *
 * Tolerante ao que aparece em listas reais:
 * - BOM, CRLF, linhas em branco, `#EXTM3U` ausente;
 * - vírgula dentro de atributo (`group-title="Filmes, Séries"`) antes do nome;
 * - `#EXTGRP` como grupo quando não há `group-title`;
 * - `#EXTVLCOPT:http-user-agent=` / `http-referrer=` e `#KODIPROP:inputstream.adaptive.stream_headers=`
 *   viram cabeçalhos do canal; outras diretivas são ignoradas (DRM fica de fora);
 * - `#EXTINF` sem URL antes do próximo `#EXTINF`: descartado;
 * - cabeçalhos estilo Kodi na URL (`url|User-Agent=...&Referer=...`): saem da URL e vão para
 *   [M3uEntry.headers] (só nomes permitidos, ver [StreamHeaders]).
 */
class M3uParser(private val source: BufferedSource) {

    /** Preenchido ao ler o `#EXTM3U`; consultar depois de percorrer [entries]. */
    var header: M3uHeader = M3uHeader(epgUrl = null)
        private set

    fun entries(): Sequence<M3uEntry> = sequence {
        var info: ExtInf? = null
        var extGroup: String? = null
        // Cabeçalhos de diretivas valem para a próxima URL, venham antes ou depois do #EXTINF.
        var pendingHeaders: Map<String, String> = emptyMap()
        var firstLine = true
        while (true) {
            var line = source.readUtf8Line() ?: break
            if (firstLine) {
                line = line.removePrefix(BOM)
                firstLine = false
            }
            line = line.trim()
            when {
                line.isEmpty() -> Unit
                line.startsWith("#EXTM3U", ignoreCase = true) -> header = parseHeader(line)
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    info = parseExtInf(line)
                    extGroup = null
                }
                line.startsWith("#EXTGRP:", ignoreCase = true) ->
                    extGroup = line.substring("#EXTGRP:".length).trim().ifEmpty { null }
                line.startsWith("#") -> pendingHeaders = pendingHeaders + directiveHeaders(line)
                else -> {
                    entry(line, info, extGroup, pendingHeaders)?.let { yield(it) }
                    info = null
                    extGroup = null
                    pendingHeaders = emptyMap()
                }
            }
        }
    }

    private class ExtInf(val name: String, val attrs: Map<String, String>)

    private fun entry(
        rawUrl: String,
        info: ExtInf?,
        extGroup: String?,
        directiveHeaders: Map<String, String>,
    ): M3uEntry? {
        val url = rawUrl.substringBefore('|').trim()
        if (url.isEmpty()) return null
        // Os da própria URL valem mais que os das diretivas.
        val headers = if ('|' in rawUrl) {
            directiveHeaders + StreamHeaders.parse(rawUrl.substringAfter('|'))
        } else {
            directiveHeaders
        }
        val attrs = info?.attrs.orEmpty()
        val name = info?.name?.ifBlank { null }
            ?: attrs["tvg-name"]?.ifBlank { null }
            ?: url.substringBefore('?').trimEnd('/').substringAfterLast('/').ifEmpty { url }
        return M3uEntry(
            name = name,
            url = url,
            kind = kindOf(url),
            group = attrs["group-title"]?.trim()?.ifEmpty { null } ?: extGroup,
            logo = attrs["tvg-logo"]?.trim()?.takeIf { it.startsWith("http", ignoreCase = true) },
            tvgId = attrs["tvg-id"]?.trim()?.ifEmpty { null },
            number = attrs["tvg-chno"]?.trim()?.toIntOrNull()?.takeIf { it > 0 },
            headers = headers,
        )
    }

    internal companion object {
        private const val BOM = "\uFEFF"
        private val ATTR = Regex("""([A-Za-z0-9_-]+)\s*=\s*"([^"]*)"""")
        private val VOD_EXTENSIONS =
            setOf("mp4", "mkv", "avi", "mov", "wmv", "flv", "m4v", "webm", "mpg", "mpeg")

        private const val EXTVLCOPT = "#EXTVLCOPT:"
        private const val KODIPROP = "#KODIPROP:"

        /** Cabeçalhos de `#EXTVLCOPT` e `#KODIPROP`; qualquer outra diretiva dá mapa vazio. */
        fun directiveHeaders(line: String): Map<String, String> {
            when {
                line.startsWith(EXTVLCOPT, ignoreCase = true) -> {
                    val body = line.substring(EXTVLCOPT.length)
                    val name = body.substringBefore('=', "").trim().lowercase().removePrefix("http-")
                    return StreamHeaders.single(name, body.substringAfter('=', ""))
                }
                line.startsWith(KODIPROP, ignoreCase = true) -> {
                    val body = line.substring(KODIPROP.length)
                    val key = body.substringBefore('=', "").trim().lowercase()
                    // stream_headers e manifest_headers; license_* (DRM) não entra.
                    if (key.startsWith("inputstream.adaptive.") && key.endsWith("_headers")) {
                        return StreamHeaders.parse(body.substringAfter('=', ""))
                    }
                }
            }
            return emptyMap()
        }

        fun parseHeader(line: String): M3uHeader {
            val attrs = attributes(line)
            val epg = (attrs["url-tvg"] ?: attrs["x-tvg-url"])
                ?.split(',')?.firstOrNull()?.trim()
                ?.takeIf { it.startsWith("http", ignoreCase = true) }
            return M3uHeader(epgUrl = epg)
        }

        /** `#EXTINF:-1 attr="v" ...,Nome`: o nome começa na primeira vírgula fora de aspas. */
        private fun parseExtInf(line: String): ExtInf {
            val body = line.substringAfter(':', "")
            var inQuotes = false
            var comma = -1
            for (i in body.indices) {
                val c = body[i]
                if (c == '"') {
                    inQuotes = !inQuotes
                } else if (c == ',' && !inQuotes) {
                    comma = i
                    break
                }
            }
            val meta = if (comma >= 0) body.substring(0, comma) else body
            val name = if (comma >= 0) body.substring(comma + 1).trim() else ""
            return ExtInf(name, attributes(meta))
        }

        private fun attributes(text: String): Map<String, String> =
            ATTR.findAll(text).associate { it.groupValues[1].lowercase() to it.groupValues[2] }

        fun kindOf(url: String): M3uEntry.Kind {
            val scheme = url.substringBefore("://", "").lowercase()
            if (scheme != "http" && scheme != "https") return M3uEntry.Kind.UNSUPPORTED
            val path = url.substringAfter("://").substringBefore('?').substringBefore('#').lowercase()
            if ("/movie/" in path || "/series/" in path) return M3uEntry.Kind.VOD
            val ext = path.substringAfterLast('/').substringAfterLast('.', "")
            return if (ext in VOD_EXTENSIONS) M3uEntry.Kind.VOD else M3uEntry.Kind.LIVE
        }
    }
}
