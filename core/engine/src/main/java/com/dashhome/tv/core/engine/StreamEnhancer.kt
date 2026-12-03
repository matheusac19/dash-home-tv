package com.dashhome.tv.core.engine

import java.net.URLEncoder

/**
 * Utilitários de melhoria de reprodução (Proxy HLS local resiliente, conversão `.ts` → `.m3u8`
 * e resolução de sessão pública Pluto TV) sem alterar os fluxos diretos quando eles funcionam.
 *
 * Nenhum método registra URL ou cabeçalhos em log.
 */
object StreamEnhancer {

    data class StreamCandidate(
        val url: String,
        val headers: Map<String, String> = emptyMap(),
    ) {
        override fun toString(): String = "StreamCandidate(***)"
    }

    /**
     * Empacota URL + cabeçalhos no formato pipe (`url|K=V&...`) e envolve com o proxy HLS local
     * em Rust (`http://127.0.0.1:<porta>/?url=...`). Retorna null se o proxy nativo não estiver
     * disponível ou se a URL já apontar para loopback.
     */
    fun wrapWithProxy(url: String, headers: Map<String, String>): StreamCandidate? {
        if (!NativeEngine.isNativeLoaded) return null
        if (url.startsWith("http://127.0.0.1:") || url.startsWith("http://localhost:")) return null
        val full = appendPipeHeaders(url, headers)
        val wrapped = NativeEngine.wrapProxyUrl(full) ?: return null
        // Cabeçalhos já vão codificados no parâmetro `url` para o proxy aplicar na origem e nos segmentos.
        return StreamCandidate(url = wrapped, headers = emptyMap())
    }

    /**
     * Gera alternativas extras para uma fonte que falhou no playback direto:
     * 1. Variante `.m3u8` (se a URL original era `.ts`/Xtream sem `.m3u8`).
     * 2. Mesma fonte via Proxy HLS local em Rust (com retry, rotação de UA, rewrite de `#EXT-X-KEY`
     *    e cache em anel de fragmentos).
     * 3. Variante `.m3u8` via Proxy HLS local (se diferente da original).
     */
    fun fallbackCandidates(url: String, headers: Map<String, String>): List<StreamCandidate> {
        val out = ArrayList<StreamCandidate>(3)
        val m3u8Url = NativeEngine.convertToM3u8(url)
        val hasM3u8Variant = m3u8Url != url

        if (hasM3u8Variant) {
            out += StreamCandidate(m3u8Url, headers)
        }
        wrapWithProxy(url, headers)?.let { out += it }
        if (hasM3u8Variant) {
            wrapWithProxy(m3u8Url, headers)?.let { out += it }
        }
        return out
    }

    /**
     * Se a URL for de canal Pluto TV (e o motor nativo estiver disponível), resolve a sessão JWT
     * na API pública do Pluto TV. Deve ser chamado fora da thread principal (faz rede).
     */
    fun resolvePlutoIfNeeded(url: String, headers: Map<String, String>): StreamCandidate? {
        if (!NativeEngine.isNativeLoaded || !NativeEngine.isPlutoUrl(url)) return null
        val resolved = NativeEngine.resolvePlutoSession(url) ?: return null
        val pipeIdx = resolved.indexOf('|')
        if (pipeIdx < 0) {
            return StreamCandidate(resolved, headers)
        }
        val cleanUrl = resolved.substring(0, pipeIdx)
        val extra = LinkedHashMap(headers)
        for (pair in resolved.substring(pipeIdx + 1).split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val k = decode(pair.substring(0, eq))
            val v = decode(pair.substring(eq + 1))
            if (k.isNotEmpty() && v.isNotEmpty()) extra[k] = v
        }
        return StreamCandidate(cleanUrl, extra)
    }

    internal fun appendPipeHeaders(url: String, headers: Map<String, String>): String {
        if (headers.isEmpty() || url.contains('|')) return url
        val encoded = headers.entries.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }
        return "$url|$encoded"
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun decode(s: String): String =
        runCatching { java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)
}
