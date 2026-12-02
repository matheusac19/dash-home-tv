package com.dashhome.tv.core.sources

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Interpreta o link colado pelo usuário. */
object SourceLinks {

    /**
     * Normaliza o link: aceita sem esquema (`servidor:8080/lista.m3u` vira `http://...`).
     * @throws IllegalArgumentException com mensagem para o usuário.
     */
    fun parse(raw: String): HttpUrl {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "Cole o link da lista ou o endereço do servidor." }
        val withScheme = if ("://" in trimmed) trimmed else "http://$trimmed"
        return withScheme.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Link inválido. Use um endereço http:// ou https://.")
    }

    /**
     * Link de painel Xtream (`.../get.php?username=U&password=S...`): dá para usar a API do painel,
     * que traz categorias e números de canal mais completos que a lista M3U.
     */
    fun isXtreamLink(url: HttpUrl): Boolean =
        !url.queryParameter("username").isNullOrEmpty() && !url.queryParameter("password").isNullOrEmpty()
}
