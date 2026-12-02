package com.dashhome.tv.core.sources

/**
 * Erro ao falar com uma fonte (servidor Xtream ou lista M3U), com mensagem pronta para o usuário.
 * A mensagem nunca contém a URL: ela pode levar usuário e senha.
 */
open class SourceException(message: String, cause: Throwable? = null) : Exception(message, cause)
