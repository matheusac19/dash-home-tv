package com.dashhome.tv

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.widget.TextView
import androidx.leanback.widget.HorizontalGridView
import com.dashhome.tv.core.player.PlayerManager
import com.dashhome.tv.core.security.UrlRedactor
import com.dashhome.tv.core.ui.CardAdapter
import com.dashhome.tv.core.ui.CardItem

/**
 * Fase 0 (spike): vídeo ao vivo em tela cheia + uma fileira de cards por cima.
 * Serve para medir o consumo de memória base antes de construir a Home de verdade.
 *
 * Activity simples (sem AppCompat/Fragment) para não pagar o peso dessas libs no spike.
 */
class MainActivity : Activity() {

    private lateinit var player: PlayerManager
    private lateinit var surfaceView: SurfaceView
    private lateinit var overlay: View
    private lateinit var channelRow: HorizontalGridView
    private var memoryProbe: MemoryProbe? = null
    private var crashReport: TextView? = null

    private val streamUrl: String
        get() = intent.getStringExtra(EXTRA_STREAM_URL)?.takeIf { it.isNotBlank() }
            ?: BuildConfig.SPIKE_STREAM_URL

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        player = (application as DashApplication).container.player
        surfaceView = findViewById(R.id.video_surface)
        overlay = findViewById(R.id.overlay)
        channelRow = findViewById(R.id.channel_row)

        channelRow.setItemSpacing(resources.getDimensionPixelSize(com.dashhome.tv.core.ui.R.dimen.dash_card_spacing))
        channelRow.adapter = CardAdapter(fakeChannels()) { item ->
            Log.i(TAG, "Selecionado: ${item.title}")
        }

        if (BuildConfig.MEMORY_PROBE) {
            val stats = findViewById<TextView>(R.id.memory_stats)
            stats.visibility = View.VISIBLE
            memoryProbe = MemoryProbe(this) { stats.text = it }

            CrashLog.consume(this)?.let { report ->
                crashReport = findViewById<TextView>(R.id.crash_report).apply {
                    text = report
                    visibility = View.VISIBLE
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        player.attachSurface(surfaceView)
        player.playLive(streamUrl)
        memoryProbe?.start()
        channelRow.requestFocus()
    }

    override fun onStop() {
        memoryProbe?.stop()
        // Em segundo plano, libera decoders e buffers: em 1 GB o sistema precisa dessa memória.
        player.stop()
        player.detachSurface(surfaceView)
        super.onStop()
    }

    override fun onDestroy() {
        if (isFinishing) player.release()
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val overlayVisible = overlay.visibility == View.VISIBLE
        when {
            keyCode == KeyEvent.KEYCODE_BACK && crashReport?.visibility == View.VISIBLE -> {
                crashReport?.visibility = View.GONE
                return true
            }
            keyCode == KeyEvent.KEYCODE_BACK && overlayVisible -> {
                // 1º Voltar esconde o overlay (vídeo limpo); o 2º sai do app.
                overlay.visibility = View.GONE
                return true
            }
            !overlayVisible && keyCode in NAVIGATION_KEYS -> {
                overlay.visibility = View.VISIBLE
                channelRow.requestFocus()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // singleTask: um novo "am start --es stream_url" troca o canal sem recriar a Activity.
        if (intent.hasExtra(EXTRA_STREAM_URL)) {
            Log.i(TAG, "Novo stream via intent: ${UrlRedactor.redact(streamUrl)}")
            player.playLive(streamUrl)
        }
    }

    private fun fakeChannels(): List<CardItem> =
        (1..CHANNEL_COUNT).map { CardItem(id = it.toLong(), title = "Canal $it", subtitle = "Ao vivo") }

    private companion object {
        const val TAG = "DashMain"
        const val EXTRA_STREAM_URL = "stream_url"
        const val CHANNEL_COUNT = 30
        val NAVIGATION_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
        )
    }
}
