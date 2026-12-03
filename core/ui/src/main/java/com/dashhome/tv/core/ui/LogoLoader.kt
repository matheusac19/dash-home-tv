package com.dashhome.tv.core.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Cache
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Carregador de logos dos canais, pequeno e com memória limitada (sem Coil/Glide).
 *
 * - Baixa com o OkHttp do app, com cache em disco próprio ([DISK_CACHE_BYTES]).
 * - Recusa arquivos acima de [MAX_DOWNLOAD_BYTES].
 * - Lê só as dimensões e decodifica já reduzida para o tamanho do cartão (nunca a imagem cheia).
 * - Cache em memória com teto em bytes ([memoryBytes]).
 * - URL que falhou não é tentada de novo na mesma sessão.
 * - Nenhuma URL vai para log (pode ter token).
 */
class LogoLoader(
    http: OkHttpClient,
    cacheDir: File,
    /** Tamanho máximo do logo decodificado, em pixels (o tamanho do espaço no cartão). */
    private val maxWidthPx: Int,
    private val maxHeightPx: Int,
    memoryBytes: Int = DEFAULT_MEMORY_BYTES,
) {

    private val client: OkHttpClient = http.newBuilder()
        .cache(Cache(File(cacheDir, "logos"), DISK_CACHE_BYTES))
        // Muitos servidores de logo não mandam cabeçalho de cache: guarda por uma semana mesmo assim.
        .addNetworkInterceptor { chain ->
            chain.proceed(chain.request()).newBuilder()
                .header("Cache-Control", "public, max-age=$CACHE_MAX_AGE_S")
                .removeHeader("Pragma")
                .build()
        }
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    private val memory = object : LruCache<String, Bitmap>(memoryBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    private val failed = BoundedSet(MAX_FAILED_URLS)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(PARALLEL_DOWNLOADS))
    private val main = Handler(Looper.getMainLooper())

    /**
     * Mostra o logo de [url] em [view]. Chamar na thread principal (no bind do cartão).
     * [onResult] recebe true se o logo apareceu (síncrono quando já está em memória).
     */
    fun load(url: String?, view: ImageView, onResult: (Boolean) -> Unit) {
        cancel(view)
        val key = url?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        if (key == null || failed.contains(key)) {
            view.setImageDrawable(null)
            onResult(false)
            return
        }
        memory.get(key)?.let {
            view.setImageBitmap(it)
            onResult(true)
            return
        }
        view.setImageDrawable(null)
        view.setTag(R.id.dash_logo_url, key)
        val job = scope.launch {
            val bitmap = try {
                fetch(key)
            } catch (e: IOException) {
                null
            }
            if (bitmap == null) failed.add(key) else memory.put(key, bitmap)
            main.post {
                // O cartão pode ter sido reaproveitado para outro canal enquanto baixava.
                if (view.getTag(R.id.dash_logo_url) != key) return@post
                view.setTag(R.id.dash_logo_job, null)
                if (bitmap != null) view.setImageBitmap(bitmap)
                onResult(bitmap != null)
            }
        }
        view.setTag(R.id.dash_logo_job, job)
    }

    /** Cancela o carregamento pendente do cartão (ao reaproveitá-lo ou sair da tela). */
    fun cancel(view: ImageView) {
        (view.getTag(R.id.dash_logo_job) as? Job)?.cancel()
        view.setTag(R.id.dash_logo_job, null)
        view.setTag(R.id.dash_logo_url, null)
    }

    /** Libera a memória (ex.: onTrimMemory). O cache em disco continua. */
    fun clearMemory() = memory.evictAll()

    fun shutdown() {
        scope.cancel()
        memory.evictAll()
    }

    private suspend fun fetch(url: String): Bitmap? {
        val request = try {
            Request.Builder().url(url).build()
        } catch (e: IllegalArgumentException) {
            return null
        }
        client.newCall(request).await().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body ?: return null
            if (body.contentLength() > MAX_DOWNLOAD_BYTES) return null
            val source = body.source()
            // Lê no máximo o teto + 1 byte: se passar, recusa sem baixar o resto.
            if (source.request(MAX_DOWNLOAD_BYTES + 1)) return null
            val bytes = source.buffer.readByteArray()
            return decode(bytes)
        }
    }

    private fun decode(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null // SVG, HTML de erro...
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, maxWidthPx, maxHeightPx)
        }
        val sampled = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        val (w, h) = fitInside(sampled.width, sampled.height, maxWidthPx, maxHeightPx)
        if (w == sampled.width && h == sampled.height) return sampled
        return Bitmap.createScaledBitmap(sampled, w, h, true).also { if (it !== sampled) sampled.recycle() }
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
                override fun onResponse(call: Call, response: Response) = cont.resume(response)
            },
        )
    }

    /** Conjunto com teto: ao passar do limite, esquece o mais antigo. */
    internal class BoundedSet(private val max: Int) {
        private val items = LinkedHashSet<String>()

        @Synchronized
        fun contains(item: String): Boolean = item in items

        @Synchronized
        fun add(item: String) {
            items.remove(item)
            items.add(item)
            if (items.size > max) items.remove(items.first())
        }

        @Synchronized
        fun size(): Int = items.size
    }

    companion object {
        const val DEFAULT_MEMORY_BYTES = 4 * 1024 * 1024
        const val DISK_CACHE_BYTES = 20L * 1024 * 1024
        const val MAX_DOWNLOAD_BYTES = 1024L * 1024
        private const val CACHE_MAX_AGE_S = 7 * 24 * 3600
        private const val PARALLEL_DOWNLOADS = 4
        private const val MAX_FAILED_URLS = 2_000

        /** Maior potência de 2 que ainda deixa a imagem do tamanho do destino ou maior. */
        fun sampleSizeFor(width: Int, height: Int, maxWidth: Int, maxHeight: Int): Int {
            var sample = 1
            while (width / (sample * 2) >= maxWidth && height / (sample * 2) >= maxHeight) sample *= 2
            return sample
        }

        /** Tamanho final que cabe em [maxWidth]x[maxHeight] mantendo a proporção (nunca amplia). */
        fun fitInside(width: Int, height: Int, maxWidth: Int, maxHeight: Int): Pair<Int, Int> {
            if (width <= maxWidth && height <= maxHeight) return width to height
            val scale = minOf(maxWidth.toDouble() / width, maxHeight.toDouble() / height)
            return maxOf(1, (width * scale).toInt()) to maxOf(1, (height * scale).toInt())
        }
    }
}
