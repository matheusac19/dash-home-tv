package com.dashhome.tv.core.player

import android.app.ActivityManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.dashhome.tv.core.engine.NativeEngine
import com.dashhome.tv.core.engine.StreamEnhancer
import com.dashhome.tv.core.security.UrlRedactor
import okhttp3.Call

/**
 * Dono da ÚNICA instância de ExoPlayer do app.
 *
 * TV boxes baratas têm poucos decodificadores de hardware simultâneos, então live e VOD
 * compartilham este player. Nunca criar um segundo ExoPlayer em outro lugar.
 *
 * Deve ser usado só na thread principal.
 */
@OptIn(UnstableApi::class)
class PlayerManager(context: Context, private val callFactory: Call.Factory) {

    /** Eventos para a UI (thread principal). */
    interface Listener {
        /** Primeiro quadro exibido; [elapsedMs] desde o pedido de reprodução. */
        fun onFirstFrame(elapsedMs: Long) {}

        /** Todas as fontes do item falharam. */
        fun onAllSourcesFailed(errorCode: String) {}
    }

    private val appContext = context.applicationContext

    /**
     * Aparelho com memória apertada. Não basta `isLowRamDevice`: essa flag vem de
     * `ro.config.low_ram` (Android Go) e muitos boxes de 1 GB não a definem.
     */
    val isMemoryConstrained: Boolean = detectMemoryConstrained(appContext)

    var listener: Listener? = null

    /** Tempo até o 1º frame da última troca de canal (ms), ou null se ainda não houve. */
    @Volatile
    var lastFirstFrameMs: Long? = null
        private set

    /**
     * Se true, envolve as fontes HTTP/HTTPS no Proxy HLS local em Rust já na 1ª tentativa.
     * Por padrão (false), toca direto como antes e usa o proxy/conversão `.m3u8` apenas como
     * fallback automático caso todas as fontes diretas falhem.
     */
    @Volatile
    var forceHlsProxy: Boolean = false

    private var player: ExoPlayer? = null

    // Fontes alternativas do item atual (ex.: .ts e depois .m3u8, ou FHD e depois HD). Só em memória.
    private var sources: List<LiveSource> = emptyList()
    private var originalSources: List<LiveSource> = emptyList()
    private var fallbackExpanded = false
    private var sourceIndex = 0
    private var requestedAt = 0L
    private var waitingFirstFrame = false

    // Recuperação de erros no meio da reprodução (engasgos de rede são comuns em IPTV).
    private val retryHandler = Handler(Looper.getMainLooper())
    private val retryCurrentSource = Runnable { if (sources.isNotEmpty()) prepareSource(fresh = false) }
    private var currentSourceRendered = false
    private var retriesOnSource = 0

    // Cabeçalhos da fonte em reprodução, lidos pela thread de carregamento do ExoPlayer.
    @Volatile
    private var currentHeaders: Map<String, String> = emptyMap()

    private val headerResolver = ResolvingDataSource.Resolver { dataSpec ->
        val extra = currentHeaders
        val scheme = dataSpec.uri.scheme
        if (extra.isEmpty() || (scheme != "http" && scheme != "https")) {
            dataSpec
        } else {
            dataSpec.withRequestHeaders(dataSpec.httpRequestHeaders + extra)
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            currentSourceRendered = true
            retriesOnSource = 0
            if (!waitingFirstFrame) return
            waitingFirstFrame = false
            val elapsed = SystemClock.elapsedRealtime() - requestedAt
            lastFirstFrameMs = elapsed
            Log.i(TAG, "first_frame_ms=$elapsed fonte=${sourceIndex + 1}/${sources.size}")
            listener?.onFirstFrame(elapsed)
        }

        override fun onPlayerError(error: PlaybackException) {
            logError(error)
            val exo = player ?: return
            when {
                // HLS ao vivo: o player ficou atrás da janela. Volta ao ponto ao vivo, mesma fonte.
                error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> {
                    Log.i(TAG, "Atrás da janela ao vivo; voltando ao ponto ao vivo")
                    exo.seekToDefaultPosition()
                    exo.prepare()
                }
                // A fonte já mostrou vídeo: provável engasgo de rede. Tenta a mesma fonte de novo.
                currentSourceRendered && retriesOnSource < RETRY_DELAYS_MS.size -> {
                    val delay = RETRY_DELAYS_MS[retriesOnSource++]
                    Log.i(TAG, "Nova tentativa $retriesOnSource/${RETRY_DELAYS_MS.size} em ${delay}ms")
                    retryHandler.removeCallbacks(retryCurrentSource)
                    retryHandler.postDelayed(retryCurrentSource, delay)
                }
                // Falhou antes de mostrar vídeo (ou esgotou as tentativas): próxima fonte.
                sourceIndex + 1 < sources.size -> {
                    sourceIndex++
                    Log.i(TAG, "Tentando fonte alternativa ${sourceIndex + 1}/${sources.size}")
                    prepareSource(fresh = true)
                }
                // Todas as fontes diretas falharam: tenta recuperação via motor nativo (variante
                // .m3u8 e/ou Proxy HLS local com retry, #EXT-X-KEY rewrite e ring-buffer).
                !fallbackExpanded && expandNativeFallbacks() -> {
                    sourceIndex++
                    Log.i(TAG, "Tentando recuperação via motor nativo ${sourceIndex + 1}/${sources.size}")
                    prepareSource(fresh = true)
                }
                else -> listener?.onAllSourcesFailed(error.errorCodeName)
            }
        }
    }

    private fun obtain(): ExoPlayer = player ?: build().also { player = it }

    private fun build(): ExoPlayer {
        val renderers = DefaultRenderersFactory(appContext)
            // Box Android 7 com HEVC instável: se o decoder primário falhar, tenta o próximo.
            .setEnableDecoderFallback(true)

        // Mesmo cliente HTTP da API Xtream: um pool de conexões só, redirects http<->https.
        val http = OkHttpDataSource.Factory(callFactory)
        // Cabeçalhos por canal (User-Agent, Referer...) entram em todas as requisições do item.
        val dataSource = ResolvingDataSource.Factory(DefaultDataSource.Factory(appContext, http), headerResolver)

        val exo = ExoPlayer.Builder(appContext, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSource))
            .setLoadControl(LoadControlProfiles.live(isMemoryConstrained))
            .build()

        // Não decodificar acima da resolução física da tela (ex.: 4K numa TV 1080p).
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setViewportSizeToPhysicalDisplaySize(appContext, /* viewportOrientationMayChange = */ false)
            .build()

        exo.addListener(playerListener)
        return exo
    }

    fun attachSurface(surfaceView: SurfaceView) {
        obtain().setVideoSurfaceView(surfaceView)
    }

    fun detachSurface(surfaceView: SurfaceView) {
        player?.clearVideoSurfaceView(surfaceView)
    }

    /**
     * Toca um item ao vivo reaproveitando a instância (zapping sem recriar o player).
     * @param urls fontes em ordem de preferência; se uma falhar, tenta a próxima.
     */
    fun playLive(urls: List<String>) = playSources(urls.map { LiveSource(it) })

    /** Como [playLive], com cabeçalhos HTTP por fonte (listas M3U). */
    fun playSources(sources: List<LiveSource>) {
        require(sources.isNotEmpty()) { "Nenhuma fonte para tocar" }
        this.originalSources = sources
        this.fallbackExpanded = false
        this.sources = if (forceHlsProxy && NativeEngine.isNativeLoaded) {
            val proxied = sources.mapNotNull { src ->
                StreamEnhancer.wrapWithProxy(src.url, src.headers)?.let { LiveSource(it.url, it.headers) }
            }
            if (proxied.isNotEmpty()) proxied + sources else sources
        } else {
            sources
        }
        startFromFirstSource()
    }

    /**
     * Anexa alternativas do motor nativo (conversão `.ts` → `.m3u8` e Proxy HLS local resiliente)
     * apenas quando todas as fontes diretas já falharam.
     */
    private fun expandNativeFallbacks(): Boolean {
        fallbackExpanded = true
        val tried = sources.mapTo(HashSet(sources.size)) { it.url }
        val extras = ArrayList<LiveSource>()
        for (src in originalSources) {
            for (candidate in StreamEnhancer.fallbackCandidates(src.url, src.headers)) {
                if (tried.add(candidate.url)) {
                    extras += LiveSource(candidate.url, candidate.headers)
                }
            }
        }
        if (extras.isEmpty()) return false
        sources = sources + extras
        return true
    }

    fun playLive(url: String) = playLive(listOf(url))

    private fun startFromFirstSource() {
        retryHandler.removeCallbacks(retryCurrentSource)
        sourceIndex = 0
        // O tempo até o 1º frame conta desde o pedido, incluindo trocas de fonte.
        requestedAt = SystemClock.elapsedRealtime()
        waitingFirstFrame = true
        prepareSource(fresh = true)
    }

    /** @param fresh true = fonte nova (zera as tentativas); false = nova tentativa da mesma fonte. */
    private fun prepareSource(fresh: Boolean) {
        if (fresh) {
            currentSourceRendered = false
            retriesOnSource = 0
        }
        val source = sources[sourceIndex]
        currentHeaders = source.headers
        // Só a quantidade de cabeçalhos: o conteúdo pode ter token.
        Log.i(
            TAG,
            "Tocando ${UrlRedactor.redact(source.url)} cabecalhos=${source.headers.size} " +
                "(memoriaApertada=$isMemoryConstrained)",
        )
        obtain().apply {
            setMediaItem(MediaItem.fromUri(source.url))
            prepare()
            playWhenReady = true
        }
    }

    /** Recomeça o item atual do início das fontes (ex.: ao voltar do segundo plano). */
    fun resume() {
        if (sources.isNotEmpty()) startFromFirstSource()
    }

    val hasItem: Boolean get() = sources.isNotEmpty()

    /** Para e libera decoders e buffers, mantendo a instância para retomar depois. */
    fun stop() {
        retryHandler.removeCallbacks(retryCurrentSource)
        waitingFirstFrame = false
        player?.stop()
    }

    /** Libera tudo. Usar quando o app está sendo encerrado. */
    fun release() {
        retryHandler.removeCallbacks(retryCurrentSource)
        player?.release()
        player = null
        sources = emptyList()
        originalSources = emptyList()
        fallbackExpanded = false
        currentHeaders = emptyMap()
        NativeEngine.stopProxy()
    }

    private fun logError(error: PlaybackException) {
        Log.w(
            TAG,
            "Erro de reprodução ${error.errorCodeName} na fonte ${sourceIndex + 1}/${sources.size}: " +
                UrlRedactor.redact(sources.getOrNull(sourceIndex)?.url),
        )
        // Não passar a exceção ao Log: as mensagens da cadeia podem conter a URL completa.
        var cause: Throwable? = error.cause
        while (cause != null) {
            Log.w(TAG, "  causa: ${cause.javaClass.simpleName}: ${UrlRedactor.redactIn(cause.message)}")
            cause = cause.cause
        }
    }

    companion object {
        private const val TAG = "DashPlayer"

        /** Esperas entre novas tentativas da mesma fonte após um erro no meio da reprodução. */
        private val RETRY_DELAYS_MS = longArrayOf(1_000, 3_000)

        /** Até ~1,5 GB de RAM total tratamos como aparelho de 1 GB (hipótese a validar na medição). */
        private const val CONSTRAINED_TOTAL_MEM_BYTES = 1536L * 1024 * 1024

        fun detectMemoryConstrained(context: Context): Boolean {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            return am.isLowRamDevice || info.totalMem <= CONSTRAINED_TOTAL_MEM_BYTES
        }
    }
}
