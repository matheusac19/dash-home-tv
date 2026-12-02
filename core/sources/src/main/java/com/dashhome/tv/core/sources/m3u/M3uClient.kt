package com.dashhome.tv.core.sources.m3u

import com.dashhome.tv.core.sources.await
import com.dashhome.tv.core.sources.networkMessage
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.BufferedSource
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8

/**
 * Baixa uma lista M3U do usuário em streaming e entrega os canais ao vivo em lotes.
 * Filmes/séries e protocolos não suportados são só contados (o catálogo VOD vem depois).
 */
class M3uClient(private val http: OkHttpClient) {

    /** Validadores HTTP para não reprocessar uma lista que não mudou. */
    data class Validators(val etag: String?, val lastModified: String?)

    sealed interface Result {
        /** O servidor respondeu 304: a lista é a mesma da última vez. */
        data object NotModified : Result

        data class Done(
            val live: Int,
            val vod: Int,
            val unsupported: Int,
            val epgUrl: String?,
            val validators: Validators,
        ) : Result
    }

    /**
     * @param validators da última importação; null baixa sempre.
     * @throws M3uException com mensagem para o usuário.
     */
    suspend fun stream(
        url: String,
        validators: Validators? = null,
        batchSize: Int = 500,
        onBatch: suspend (List<M3uEntry>) -> Unit,
    ): Result {
        try {
            val request = Request.Builder().url(url).apply {
                validators?.etag?.let { header("If-None-Match", it) }
                validators?.lastModified?.let { header("If-Modified-Since", it) }
            }.build()
            val response = http.newCall(request).await()
            // A leitura do corpo é bloqueante: fica no dispatcher de IO.
            return withContext(Dispatchers.IO) {
                response.use {
                    if (it.code == 304) return@use Result.NotModified
                    if (!it.isSuccessful) {
                        throw M3uException("O servidor da lista respondeu com erro HTTP ${it.code}.")
                    }
                    val source = it.body!!.source()
                    checkLooksLikeM3u(source)
                    val newValidators = Validators(it.header("ETag"), it.header("Last-Modified"))
                    read(source, batchSize, onBatch).copy(validators = newValidators)
                }
            }
        } catch (e: IOException) {
            throw M3uException(networkMessage(e), e)
        } catch (e: IllegalArgumentException) {
            throw M3uException("Link inválido.", e)
        }
    }

    private suspend fun read(
        source: BufferedSource,
        batchSize: Int,
        onBatch: suspend (List<M3uEntry>) -> Unit,
    ): Result.Done {
        val parser = M3uParser(source)
        var live = 0
        var vod = 0
        var unsupported = 0
        val batch = ArrayList<M3uEntry>(batchSize)
        for (entry in parser.entries()) {
            when (entry.kind) {
                M3uEntry.Kind.LIVE -> {
                    batch += entry
                    live++
                    if (batch.size == batchSize) {
                        currentCoroutineContext().ensureActive()
                        onBatch(batch.toList())
                        batch.clear()
                    }
                }
                M3uEntry.Kind.VOD -> vod++
                M3uEntry.Kind.UNSUPPORTED -> unsupported++
            }
        }
        if (batch.isNotEmpty()) onBatch(batch.toList())
        return Result.Done(live, vod, unsupported, parser.header.epgUrl, Validators(null, null))
    }

    internal companion object {
        private const val SNIFF_BYTES = 1024L
        private val ZIP = "PK".encodeUtf8()
        private val GZIP = ByteString.of(0x1f, 0x8b.toByte())

        /** Olha o começo da resposta sem consumi-la e explica o que veio, se não for M3U. */
        fun checkLooksLikeM3u(source: BufferedSource) {
            val peek = source.peek()
            val size = if (peek.request(SNIFF_BYTES)) SNIFF_BYTES else peek.buffer.size
            val head = peek.readByteString(size)
            if (head.startsWith(ZIP)) {
                throw M3uException(
                    "O link é de um arquivo .zip (por exemplo, um addon do Kodi). " +
                        "O app aceita só listas M3U ou contas Xtream.",
                )
            }
            if (head.startsWith(GZIP)) throw M3uException("Listas compactadas (.gz) ainda não são suportadas.")
            val text = head.utf8().removePrefix("\uFEFF").trimStart()
            when {
                text.isEmpty() -> throw M3uException("A lista está vazia.")
                text.startsWith("#EXTM3U", ignoreCase = true) ||
                    text.startsWith("#EXTINF", ignoreCase = true) -> Unit
                text.startsWith("<") && ("<addons" in text || "<addon " in text) -> throw M3uException(
                    "Esse link é de um repositório do Kodi, não de uma lista. " +
                        "O app aceita só listas M3U ou contas Xtream.",
                )
                text.startsWith("<") -> throw M3uException(
                    "O link abriu uma página, não uma lista M3U. " +
                        "Se o arquivo está no GitHub, use o link do botão \"Raw\".",
                )
                text.startsWith("{") || text.startsWith("[") ->
                    throw M3uException("O link devolveu dados JSON, não uma lista M3U.")
                else -> throw M3uException("O conteúdo do link não é uma lista M3U.")
            }
        }
    }
}
