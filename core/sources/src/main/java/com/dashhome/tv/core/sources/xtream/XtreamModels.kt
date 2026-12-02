package com.dashhome.tv.core.sources.xtream

data class XtreamCategory(
    val id: String,
    val name: String,
)

data class XtreamLiveStream(
    val streamId: Long,
    val name: String,
    val categoryId: String?,
    val iconUrl: String?,
    val epgChannelId: String?,
    val number: Int?,
    val hasArchive: Boolean,
)

data class XtreamAccountInfo(
    val status: String,
    /** Expiração em segundos Unix; null = sem expiração informada. */
    val expiresAtEpochSeconds: Long?,
    val maxConnections: Int?,
    /** Ex.: ["m3u8", "ts"]. Vazio = o servidor não informou. */
    val allowedOutputFormats: List<String>,
)

sealed interface XtreamAuthResult {
    data class Success(val info: XtreamAccountInfo) : XtreamAuthResult
    data object InvalidCredentials : XtreamAuthResult
    data class Inactive(val status: String) : XtreamAuthResult
    data class Failure(val message: String) : XtreamAuthResult
}

/** Erro de comunicação com o servidor Xtream, com mensagem para o usuário. */
class XtreamException(message: String, cause: Throwable? = null) :
    com.dashhome.tv.core.sources.SourceException(message, cause)
