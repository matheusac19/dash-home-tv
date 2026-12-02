package com.dashhome.tv.core.sources.xtream

import com.squareup.moshi.JsonDataException
import com.squareup.moshi.JsonEncodingException
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Cliente da API Xtream Codes (`player_api.php`).
 *
 * Listas grandes (canais, filmes, séries) são lidas em streaming e entregues em lotes:
 * nunca há um array inteiro em memória.
 */
class XtreamClient(private val http: OkHttpClient) {

    suspend fun authenticate(account: XtreamAccount): XtreamAuthResult =
        try {
            request(account.apiUrl()) { response ->
                when (response.code) {
                    401, 403 -> XtreamAuthResult.InvalidCredentials
                    in 200..299 -> XtreamParser.parseAuth(response.body!!.source())
                    else -> XtreamAuthResult.Failure("O servidor respondeu com erro HTTP ${response.code}.")
                }
            }
        } catch (e: JsonEncodingException) {
            XtreamAuthResult.Failure("Resposta inválida do servidor.")
        } catch (e: JsonDataException) {
            XtreamAuthResult.Failure("Resposta inválida do servidor.")
        } catch (e: IOException) {
            XtreamAuthResult.Failure(networkMessage(e))
        }

    suspend fun liveCategories(account: XtreamAccount): List<XtreamCategory> =
        requestOrThrow(account.apiUrl("get_live_categories")) { response ->
            XtreamParser.parseCategories(response.body!!.source())
        }

    /**
     * Baixa os canais ao vivo em streaming e entrega lotes de até [batchSize] itens a [onBatch].
     * @return total de canais lidos.
     */
    suspend fun streamLiveStreams(
        account: XtreamAccount,
        batchSize: Int = 500,
        onBatch: suspend (List<XtreamLiveStream>) -> Unit,
    ): Int = requestOrThrow(account.apiUrl("get_live_streams")) { response ->
        var total = 0
        for (batch in XtreamParser.liveStreams(response.body!!.source()).chunked(batchSize)) {
            currentCoroutineContext().ensureActive()
            onBatch(batch)
            total += batch.size
        }
        total
    }

    // ---------- HTTP ----------

    private suspend fun <T> requestOrThrow(url: HttpUrl, block: suspend (Response) -> T): T =
        try {
            request(url) { response ->
                if (!response.isSuccessful) {
                    throw XtreamException("O servidor respondeu com erro HTTP ${response.code}.")
                }
                block(response)
            }
        } catch (e: JsonEncodingException) {
            throw XtreamException("Resposta inválida do servidor.", e)
        } catch (e: JsonDataException) {
            throw XtreamException("Resposta inválida do servidor.", e)
        } catch (e: IOException) {
            throw XtreamException(networkMessage(e), e)
        }

    private suspend fun <T> request(url: HttpUrl, block: suspend (Response) -> T): T {
        val call = http.newCall(Request.Builder().url(url).build())
        val response = call.await()
        // A leitura do corpo é bloqueante: fica no dispatcher de IO.
        return withContext(Dispatchers.IO) { response.use { block(it) } }
    }

    private fun networkMessage(e: IOException): String = when (e) {
        is java.net.UnknownHostException -> "Servidor não encontrado. Confira o endereço."
        is java.net.SocketTimeoutException -> "O servidor demorou demais para responder."
        is java.net.ConnectException -> "Não foi possível conectar ao servidor."
        is javax.net.ssl.SSLException -> "Falha na conexão segura (HTTPS) com o servidor."
        else -> "Falha de rede ao falar com o servidor."
    }
}

/** Executa a chamada sem bloquear a coroutine; cancelar a coroutine cancela a chamada HTTP. */
private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    enqueue(
        object : Callback {
            override fun onResponse(call: Call, response: Response) {
                // Se a coroutine já foi cancelada, fecha a resposta para não vazar a conexão.
                cont.resume(response) { response.close() }
            }

            override fun onFailure(call: Call, e: IOException) {
                if (!cont.isCancelled) cont.resumeWithException(e)
            }
        },
    )
    cont.invokeOnCancellation { runCatching { cancel() } }
}
