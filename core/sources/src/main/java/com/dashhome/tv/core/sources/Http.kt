package com.dashhome.tv.core.sources

import java.io.IOException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Executa a chamada sem bloquear a coroutine; cancelar a coroutine cancela a chamada HTTP. */
internal suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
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

/** Mensagem de rede para o usuário. Não usa `e.message`: o OkHttp pode colocar a URL nela. */
internal fun networkMessage(e: IOException): String = when (e) {
    is java.net.UnknownHostException -> "Servidor não encontrado. Confira o endereço."
    is java.net.SocketTimeoutException -> "O servidor demorou demais para responder."
    is java.net.ConnectException -> "Não foi possível conectar ao servidor."
    is javax.net.ssl.SSLException -> "Falha na conexão segura (HTTPS) com o servidor."
    else -> "Falha de rede ao falar com o servidor."
}
