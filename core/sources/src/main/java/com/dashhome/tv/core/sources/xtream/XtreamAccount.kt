package com.dashhome.tv.core.sources.xtream

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Conta Xtream Codes fornecida pelo usuário.
 * [serverUrl] fica normalizado como `esquema://host[:porta]`, sem caminho.
 */
class XtreamAccount private constructor(
    val serverUrl: String,
    val username: String,
    val password: String,
) {
    /** Nunca expõe a senha (nem o usuário) em logs. */
    override fun toString(): String = "XtreamAccount(server=$serverUrl, user=***)"

    override fun equals(other: Any?): Boolean =
        other is XtreamAccount && other.serverUrl == serverUrl &&
            other.username == username && other.password == password

    override fun hashCode(): Int = (serverUrl.hashCode() * 31 + username.hashCode()) * 31 + password.hashCode()

    /** Guia XMLTV do servidor: `servidor/xmltv.php?username=..&password=..`. */
    fun xmltvUrl(): HttpUrl =
        serverUrl.toHttpUrl().newBuilder()
            .addPathSegment("xmltv.php")
            .addQueryParameter("username", username)
            .addQueryParameter("password", password)
            .build()

    /** URL da API: `servidor/player_api.php?username=..&password=..[&action=..]`. */
    fun apiUrl(action: String? = null): HttpUrl =
        serverUrl.toHttpUrl().newBuilder()
            .addPathSegment("player_api.php")
            .addQueryParameter("username", username)
            .addQueryParameter("password", password)
            .apply { if (action != null) addQueryParameter("action", action) }
            .build()

    /** URL de um canal ao vivo: `servidor/live/usuario/senha/<id>.<ext>`. Montar só na hora de tocar. */
    fun liveStreamUrl(streamId: Long, extension: String): String =
        serverUrl.toHttpUrl().newBuilder()
            .addPathSegment("live")
            .addPathSegment(username)
            .addPathSegment(password)
            .addPathSegment("$streamId.$extension")
            .build()
            .toString()

    companion object {

        /**
         * Cria a conta a partir do que o usuário digitou.
         * Aceita também um link de lista M3U do Xtream colado no campo de servidor
         * (`.../get.php?username=U&password=S&type=m3u_plus`): usuário e senha são extraídos dele.
         *
         * @throws IllegalArgumentException com mensagem para o usuário se algo estiver faltando.
         */
        fun fromInput(server: String, username: String, password: String): XtreamAccount {
            val raw = server.trim()
            require(raw.isNotEmpty()) { "Informe o endereço do servidor." }
            val withScheme = if ("://" in raw) raw else "http://$raw"
            val url = withScheme.toHttpUrlOrNull()
                ?: throw IllegalArgumentException("Endereço do servidor inválido.")

            val user = username.trim().ifEmpty { url.queryParameter("username").orEmpty() }
            val pass = password.ifEmpty { url.queryParameter("password").orEmpty() }
            require(user.isNotEmpty()) { "Informe o usuário." }
            require(pass.isNotEmpty()) { "Informe a senha." }

            return XtreamAccount(normalizeServer(url), user, pass)
        }

        /** Recria uma conta já validada (ex.: lida do armazenamento cifrado). */
        fun restore(serverUrl: String, username: String, password: String): XtreamAccount? {
            val url = serverUrl.toHttpUrlOrNull() ?: return null
            if (username.isEmpty() || password.isEmpty()) return null
            return XtreamAccount(normalizeServer(url), username, password)
        }

        private fun normalizeServer(url: HttpUrl): String {
            val defaultPort = HttpUrl.defaultPort(url.scheme)
            val port = if (url.port == defaultPort) "" else ":${url.port}"
            return "${url.scheme}://${url.host}$port"
        }
    }
}
