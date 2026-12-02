package com.dashhome.tv.core.player

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.dashhome.tv.core.security.UrlRedactor

/**
 * Dono da ÚNICA instância de ExoPlayer do app.
 *
 * TV boxes baratas têm poucos decodificadores de hardware simultâneos, então live e VOD
 * compartilham este player. Nunca criar um segundo ExoPlayer em outro lugar.
 *
 * Deve ser usado só na thread principal.
 */
@OptIn(UnstableApi::class)
class PlayerManager(context: Context) {

    private val appContext = context.applicationContext

    /**
     * Aparelho com memória apertada. Não basta `isLowRamDevice`: essa flag vem de
     * `ro.config.low_ram` (Android Go) e muitos boxes de 1 GB não a definem.
     */
    val isMemoryConstrained: Boolean = detectMemoryConstrained(appContext)

    private var player: ExoPlayer? = null

    /** URL em reprodução. Só em memória; nunca logar sem [UrlRedactor]. */
    var currentUrl: String? = null
        private set

    private val errorLogger = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            Log.w(TAG, "Erro de reprodução ${error.errorCodeName} em ${UrlRedactor.redact(currentUrl)}")
            // Não passar a exceção ao Log: as mensagens da cadeia podem conter a URL completa.
            var cause: Throwable? = error
            while (cause != null) {
                Log.w(TAG, "  causa: ${cause.javaClass.simpleName}: ${UrlRedactor.redactIn(cause.message)}")
                cause = cause.cause
            }
        }
    }

    private fun obtain(): ExoPlayer = player ?: build().also { player = it }

    private fun build(): ExoPlayer {
        val renderers = DefaultRenderersFactory(appContext)
            // Box Android 7 com HEVC instável: se o decoder primário falhar, tenta o próximo.
            .setEnableDecoderFallback(true)

        val http = DefaultHttpDataSource.Factory()
            // Servidores IPTV costumam redirecionar entre http e https.
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(TIMEOUT_MS)
            .setReadTimeoutMs(TIMEOUT_MS)

        val exo = ExoPlayer.Builder(appContext, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(appContext, http)))
            .setLoadControl(LoadControlProfiles.live(isMemoryConstrained))
            .build()

        // Não decodificar acima da resolução física da tela (ex.: 4K numa TV 1080p).
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setViewportSizeToPhysicalDisplaySize(appContext, /* viewportOrientationMayChange = */ false)
            .build()

        exo.addListener(errorLogger)
        return exo
    }

    fun attachSurface(surfaceView: SurfaceView) {
        obtain().setVideoSurfaceView(surfaceView)
    }

    fun detachSurface(surfaceView: SurfaceView) {
        player?.clearVideoSurfaceView(surfaceView)
    }

    /** Toca um stream ao vivo reaproveitando a instância (zapping sem recriar o player). */
    fun playLive(url: String) {
        currentUrl = url
        Log.i(TAG, "Tocando ${UrlRedactor.redact(url)} (memoriaApertada=$isMemoryConstrained)")
        obtain().apply {
            setMediaItem(MediaItem.fromUri(url))
            prepare()
            playWhenReady = true
        }
    }

    /** Para e libera decoders e buffers, mantendo a instância para retomar depois. */
    fun stop() {
        player?.stop()
    }

    /** Libera tudo. Usar quando o app está sendo encerrado. */
    fun release() {
        player?.release()
        player = null
        currentUrl = null
    }

    companion object {
        private const val TAG = "DashPlayer"
        private const val TIMEOUT_MS = 8_000

        /** Até ~1,5 GB de RAM total tratamos como aparelho de 1 GB (hipótese a validar na medição). */
        private const val CONSTRAINED_TOTAL_MEM_BYTES = 1536L * 1024 * 1024

        fun detectMemoryConstrained(context: Context): Boolean {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            return am.isLowRamDevice || info.totalMem <= CONSTRAINED_TOTAL_MEM_BYTES
        }
    }
}
