package com.dashhome.tv.core.sources.m3u

import okio.BufferedSource

/**
 * Leitor de M3U/M3U8 linha a linha: a lista nunca fica inteira em memória.
 *
 * Tolerante ao que aparece em listas reais:
 * - BOM, CRLF, linhas em branco, `#EXTM3U` ausente;
 * - vírgula dentro de atributo (`group-title="Filmes, Séries"`) antes do nome;
 * - `#EXTGRP` como grupo quando não há `group-title`;
 * - diretivas no meio (`#EXTVLCOPT`, `#KODIPROP`): ignoradas;
 * - `#EXTINF` sem URL antes do próximo `#EXTINF`: descartado;
 * - cabeçalhos estilo Kodi na URL (`url|User-Agent=...`): removidos.
 */
class M3uParser(private val source: BufferedSource) {

    /** Preenchido ao ler o `#EXTM3U`; consultar depois de percorrer [entries]. */
    var header: M3uHeader = M3uHeader(epgUrl = null)
        private set

    fun entries(): Sequence<M3uEntry> = sequence {
        var info: ExtInf? = null
        var extGroup: String? = null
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
                line.startsWith("#") -> Unit
                else -> {
                    entry(line, info, extGroup)?.let { yield(it) }
                    info = null
                    extGroup = null
                }
            }
        }
    }

    private class ExtInf(val name: String, val attrs: Map<String, String>)

    private fun entry(rawUrl: String, info: ExtInf?, extGroup: String?): M3uEntry? {
        val url = rawUrl.substringBefore('|').trim()
        if (url.isEmpty()) return null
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
        )
    }

    internal companion object {
        private const val BOM = "\uFEFF"
        private val ATTR = Regex("""([A-Za-z0-9_-]+)\s*=\s*"([^"]*)"""")
        private val VOD_EXTENSIONS =
            setOf("mp4", "mkv", "avi", "mov", "wmv", "flv", "m4v", "webm", "mpg", "mpeg")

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
