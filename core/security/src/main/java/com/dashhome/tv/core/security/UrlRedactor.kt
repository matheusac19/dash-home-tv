package com.dashhome.tv.core.security

/**
 * Remove credenciais de URLs antes de qualquer log ou relatório de erro.
 *
 * No Xtream Codes, usuário e senha vão no caminho da URL de stream
 * (`/live/usuario/senha/123.ts` ou `/usuario/senha/123`) e na query da API
 * (`player_api.php?username=...&password=...`). Nenhuma URL completa deve sair do app.
 */
object UrlRedactor {

    private const val MASK = "***"

    // grupos: 1 = esquema, 2 = host[:porta], 3 = caminho, 4 = query (com "?")
    private val urlParts = Regex(
        """^([a-zA-Z][a-zA-Z0-9+.\-]*://)(?:[^@/?#]*@)?([^/?#]*)([^?#]*)(\?[^#]*)?(?:#.*)?$""",
    )

    // /live|movie|series|timeshift/<usuario>/<senha>/<resto>
    private val xtreamPath = Regex("""^/(live|movie|series|timeshift)/[^/]+/[^/]+/(.*)$""")

    private val urlInText = Regex("""[a-zA-Z][a-zA-Z0-9+.\-]*://[^\s"'<>]+""")

    /** Redige uma única URL. Mantém esquema, host, porta e o último segmento do caminho. */
    fun redact(url: String?): String {
        if (url.isNullOrBlank()) return "<vazio>"
        val match = urlParts.matchEntire(url.trim()) ?: return "<url inválida>"
        val (scheme, host, path, query) = match.destructured
        return scheme + host + redactPath(path) + redactQuery(query)
    }

    /** Redige todas as URLs encontradas num texto livre (ex.: mensagem de exceção). */
    fun redactIn(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        return urlInText.replace(text) { redact(it.value) }
    }

    private fun redactPath(path: String): String {
        if (path.isEmpty() || path == "/") return path
        xtreamPath.matchEntire(path)?.let { m ->
            return "/${m.groupValues[1]}/$MASK/$MASK/${m.groupValues[2]}"
        }
        val trimmed = path.trim('/')
        val last = trimmed.substringAfterLast('/')
        return if ('/' in trimmed) "/…/$last" else "/$last"
    }

    private fun redactQuery(query: String): String {
        if (query.length <= 1) return ""
        return query.substring(1)
            .split('&')
            .filter { it.isNotEmpty() }
            .joinToString(separator = "&", prefix = "?") { "${it.substringBefore('=')}=$MASK" }
    }
}
