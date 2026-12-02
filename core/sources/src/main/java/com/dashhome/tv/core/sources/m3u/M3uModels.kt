package com.dashhome.tv.core.sources.m3u

import com.dashhome.tv.core.sources.SourceException

/** Uma entrada da lista (`#EXTINF` + URL). */
data class M3uEntry(
    val name: String,
    /** URL sem os cabeçalhos estilo Kodi (`url|User-Agent=...`). */
    val url: String,
    val kind: Kind,
    val group: String?,
    val logo: String?,
    val tvgId: String?,
    val number: Int?,
    /** Cabeçalhos HTTP do canal (User-Agent, Referer...). Podem ter token: nunca em log. */
    val headers: Map<String, String> = emptyMap(),
) {
    enum class Kind {
        /** Canal ao vivo (http/https). */
        LIVE,

        /** Filme ou episódio (arquivo de vídeo, ou caminho /movie/ e /series/ do Xtream). */
        VOD,

        /** Protocolo que o player não toca (rtmp, rtsp, udp...). */
        UNSUPPORTED,
    }
}

/** Dados do cabeçalho `#EXTM3U`. */
data class M3uHeader(
    /** Guia de programação indicado pela lista (`url-tvg` / `x-tvg-url`), se houver. */
    val epgUrl: String?,
)

/** Erro ao baixar ou ler a lista, com mensagem para o usuário (sem a URL). */
class M3uException(message: String, cause: Throwable? = null) : SourceException(message, cause)
