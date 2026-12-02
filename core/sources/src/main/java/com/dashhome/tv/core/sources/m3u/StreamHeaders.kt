package com.dashhome.tv.core.sources.m3u

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Cabeçalhos HTTP por canal, no estilo das listas do Kodi: `url|User-Agent=X&Referer=Y`.
 *
 * Os valores podem carregar token ou cookie: tratar como a URL (nunca em log).
 */
object StreamHeaders {

    // Só estes nomes são aceitos (chave minúscula -> nome canônico).
    private val ALLOWED = mapOf(
        "user-agent" to "User-Agent",
        "referer" to "Referer",
        "referrer" to "Referer",
        "origin" to "Origin",
        "cookie" to "Cookie",
        "authorization" to "Authorization",
        "accept" to "Accept",
        "accept-language" to "Accept-Language",
    )

    /** Nome canônico do cabeçalho, ou null se não for aceito. */
    fun canonicalName(raw: String): String? = ALLOWED[raw.trim().lowercase()]

    /** Valor aceitável num cabeçalho HTTP: sem quebra de linha nem caractere de controle. */
    private fun validValue(value: String): Boolean =
        value.isNotEmpty() && value.none { it.code < 0x20 && it != '\t' || it.code == 0x7f }

    /**
     * Lê `User-Agent=X&Referer=Y` (o que vem depois do `|`). Cada par divide no primeiro `=`
     * (cookies têm `=` no valor) e é decodificado de percent-encoding.
     * Nomes fora da lista e valores inválidos são descartados.
     */
    fun parse(text: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (pair in text.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val name = canonicalName(decode(pair.substring(0, eq))) ?: continue
            val value = decode(pair.substring(eq + 1)).trim()
            if (validValue(value)) result[name] = value
        }
        return result
    }

    /** Um único cabeçalho vindo de diretiva (`#EXTVLCOPT:http-user-agent=X`). */
    fun single(name: String, value: String): Map<String, String> {
        val canonical = canonicalName(name) ?: return emptyMap()
        val v = value.trim()
        return if (validValue(v)) mapOf(canonical to v) else emptyMap()
    }

    /** Forma guardada no banco: `Nome=valor&Nome=valor`, com percent-encoding. Vazio vira null. */
    fun encode(headers: Map<String, String>): String? =
        if (headers.isEmpty()) {
            null
        } else {
            headers.entries.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }
        }

    fun decodeStored(stored: String?): Map<String, String> =
        if (stored.isNullOrEmpty()) emptyMap() else parse(stored)

    private fun decode(s: String): String =
        try {
            // URLDecoder transforma '+' em espaço; em cabeçalhos o '+' é literal (ex.: base64).
            URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
        } catch (e: IllegalArgumentException) {
            s
        }

    // URLEncoder troca espaço por '+'; aqui o '+' é literal (decode acima), então usa %20.
    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}
