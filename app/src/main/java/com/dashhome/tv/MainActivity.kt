package com.dashhome.tv

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.widget.TextView
import androidx.leanback.widget.HorizontalGridView
import androidx.leanback.widget.OnChildViewHolderSelectedListener
import androidx.recyclerview.widget.RecyclerView
import com.dashhome.tv.core.data.account.AccountRepository
import com.dashhome.tv.core.data.live.CategoryEntity
import com.dashhome.tv.core.data.live.ChannelEntity
import com.dashhome.tv.core.player.LiveSource
import com.dashhome.tv.core.player.PlayerManager
import com.dashhome.tv.core.security.UrlRedactor
import com.dashhome.tv.core.ui.CardAdapter
import com.dashhome.tv.core.ui.CardItem
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Fase 1/1.5: live (Xtream ou lista M3U) em tela cheia + duas fileiras (categorias → canais) por cima.
 *
 * Controle remoto:
 * - Overlay escondido: ↑/↓ e CH+/CH- trocam de canal; OK/←/→ mostram o overlay.
 * - Overlay visível: navegação normal; Voltar esconde. Com o overlay escondido, Voltar sai.
 *
 * Activity simples (sem AppCompat/Fragment) para não pagar o peso dessas libs.
 */
class MainActivity : Activity(), PlayerManager.Listener {

    private val container get() = (application as DashApplication).container
    private val player get() = container.player
    private val scope = MainScope()
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var surfaceView: SurfaceView
    private lateinit var overlay: View
    private lateinit var categoryRow: HorizontalGridView
    private lateinit var channelRow: HorizontalGridView
    private lateinit var channelRowTitle: TextView
    private lateinit var banner: TextView
    private lateinit var statusMessage: TextView
    private var memoryProbe: MemoryProbe? = null
    private var crashReport: TextView? = null

    /** Itens da fileira de categorias: categorias + ações no fim. */
    private var categoryItems: List<CategoryRowItem> = emptyList()
    private var channelsInRow: List<ChannelEntity> = emptyList()
    private var currentChannel: ChannelEntity? = null
    private var pendingCategoryId: String? = null
    private var shownCategoryId: String? = null
    private var zapJob: Job? = null
    private var playJob: Job? = null
    private var syncJob: Job? = null

    /** Só nas builds de diagnóstico: toca uma URL passada por intent (smoke test do CI). */
    private var diagnosticUrl: String? = null

    /** Só nas builds de diagnóstico: importando uma lista passada por intent (smoke test do CI). */
    private var importing = false

    private val loadPendingCategory = Runnable { pendingCategoryId?.let(::showChannelsOf) }
    private val hideBanner = Runnable { banner.visibility = View.GONE }
    private val hideStatus = Runnable { statusMessage.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        diagnosticUrl = intent.diagnosticUrl()
        val importUrl = intent.diagnosticImportUrl()
        if (container.accounts.source() == null && diagnosticUrl == null && importUrl == null) {
            openLogin()
            return
        }

        setContentView(R.layout.activity_main)
        surfaceView = findViewById(R.id.video_surface)
        overlay = findViewById(R.id.overlay)
        categoryRow = findViewById(R.id.category_row)
        channelRow = findViewById(R.id.channel_row)
        channelRowTitle = findViewById(R.id.channel_row_title)
        banner = findViewById(R.id.channel_banner)
        statusMessage = findViewById(R.id.status_message)

        val spacing = resources.getDimensionPixelSize(com.dashhome.tv.core.ui.R.dimen.dash_card_spacing)
        categoryRow.setItemSpacing(spacing)
        channelRow.setItemSpacing(spacing)
        categoryRow.setOnChildViewHolderSelectedListener(
            object : OnChildViewHolderSelectedListener() {
                override fun onChildViewHolderSelected(
                    parent: RecyclerView,
                    child: RecyclerView.ViewHolder?,
                    position: Int,
                    subposition: Int,
                ) {
                    onCategorySelected(position)
                }
            },
        )

        player.listener = this
        setUpDiagnostics()
        if (importUrl != null) importForDiagnostics(importUrl) else scope.launch { loadCategories() }
    }

    override fun onStart() {
        super.onStart()
        if (!::surfaceView.isInitialized) return
        player.attachSurface(surfaceView)
        memoryProbe?.start()

        val url = diagnosticUrl
        when {
            url != null -> player.playLive(url)
            currentChannel != null -> player.resume()
            importing -> Unit // começa a tocar quando a importação terminar
            else -> scope.launch { startInitialChannel() }
        }
    }

    override fun onStop() {
        if (::surfaceView.isInitialized) {
            memoryProbe?.stop()
            // Em segundo plano, libera decoders e buffers: em 1 GB o sistema precisa dessa memória.
            player.stop()
            player.detachSurface(surfaceView)
        }
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        handler.removeCallbacksAndMessages(null)
        if (::surfaceView.isInitialized) {
            if (player.listener === this) player.listener = null
            if (isFinishing) player.release()
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // singleTask: um novo "am start --es stream_url" troca o stream sem recriar a Activity.
        intent.diagnosticUrl()?.let { url ->
            diagnosticUrl = url
            Log.i(TAG, "Stream de diagnóstico: ${UrlRedactor.redact(url)}")
            player.playLive(url)
        }
        // Smoke test: importar de novo com o app já aberto (compara com a importação a frio).
        intent.diagnosticImportUrl()?.let { url -> if (!importing) importForDiagnostics(url) }
        intent.diagnosticParseUrl()?.let { url -> scope.launch { container.importer.parseOnlyForDiagnostics(url) } }
    }

    // ---------- Canais ----------

    private suspend fun startInitialChannel() {
        val live = container.live
        val channel = container.accounts.lastChannelId?.let { live.channel(it) } ?: live.firstChannel()
        if (channel == null) {
            showStatus(getString(R.string.status_no_channels), autoHide = false)
        } else {
            play(channel)
        }
    }

    private fun play(channel: ChannelEntity) {
        currentChannel = channel
        container.accounts.lastChannelId = channel.streamId
        showBanner(channel)
        playJob?.cancel()
        playJob = scope.launch {
            val sources = when (val source = container.accounts.source()) {
                // Xtream: URLs montadas agora, com a conta cifrada; nunca ficam no banco.
                is AccountRepository.Source.Xtream -> container.accounts.liveExtensions()
                    .map { LiveSource(source.account.liveStreamUrl(channel.streamId, it)) }
                // Lista M3U (link ou arquivo): versões do canal (FHD, HD, SD...) na ordem de
                // preferência, cada uma com os cabeçalhos que a lista pediu.
                is AccountRepository.Source.M3u, is AccountRepository.Source.M3uFile ->
                    container.live.sources(channel.streamId).map { LiveSource(it.url, it.headers) }
                null -> {
                    openLogin()
                    return@launch
                }
            }
            if (currentChannel?.streamId != channel.streamId) return@launch // já trocou de novo
            if (sources.isEmpty()) {
                showStatus(getString(R.string.status_channel_failed, "sem fonte"), autoHide = true)
            } else {
                player.playSources(sources)
            }
        }
    }

    private fun zap(forward: Boolean) {
        val current = currentChannel ?: return
        zapJob?.cancel()
        zapJob = scope.launch {
            val target = if (forward) container.live.next(current) else container.live.previous(current)
            if (target != null && target.streamId != current.streamId) play(target)
        }
    }

    override fun onAllSourcesFailed(errorCode: String) {
        showStatus(getString(R.string.status_channel_failed, errorCode), autoHide = true)
    }

    // ---------- Fileiras ----------

    private suspend fun loadCategories() {
        val categories = container.live.categories()
        categoryItems = categories.map { CategoryRowItem.Category(it) } +
            listOf(CategoryRowItem.Refresh, CategoryRowItem.Logout)

        val cards = categoryItems.mapIndexed { index, item ->
            when (item) {
                is CategoryRowItem.Category -> CardItem(index.toLong(), item.entity.name, "")
                CategoryRowItem.Refresh -> CardItem(ID_REFRESH, getString(R.string.action_refresh), "")
                CategoryRowItem.Logout -> CardItem(ID_LOGOUT, getString(R.string.action_logout), "")
            }
        }
        categoryRow.adapter = CardAdapter(cards, compact = true) { card -> onCategoryClicked(card) }

        if (categories.isEmpty()) {
            channelsInRow = emptyList()
            channelRow.adapter = null
            showStatus(getString(R.string.status_no_channels), autoHide = false)
            return
        }

        // Começa na categoria do canal atual (ou na primeira).
        val currentCategory = currentChannel?.categoryId
            ?: container.accounts.lastChannelId?.let { container.live.channel(it)?.categoryId }
        val start = categories.indexOfFirst { it.id == currentCategory }.coerceAtLeast(0)
        categoryRow.selectedPosition = start
        showChannelsOf(categories[start].id)
        categoryRow.requestFocus()
    }

    private fun onCategorySelected(position: Int) {
        val item = categoryItems.getOrNull(position) as? CategoryRowItem.Category ?: return
        // Espera o foco parar (D-pad rápido) antes de consultar o banco.
        pendingCategoryId = item.entity.id
        handler.removeCallbacks(loadPendingCategory)
        handler.postDelayed(loadPendingCategory, CATEGORY_DEBOUNCE_MS)
    }

    private fun showChannelsOf(categoryId: String) {
        if (categoryId == shownCategoryId) return
        shownCategoryId = categoryId
        val title = categoryItems
            .firstNotNullOfOrNull { (it as? CategoryRowItem.Category)?.entity?.takeIf { e -> e.id == categoryId } }
            ?.name
        scope.launch {
            val channels = container.live.channels(categoryId)
            if (shownCategoryId != categoryId) return@launch // usuário já mudou de categoria
            channelsInRow = channels
            channelRowTitle.text = title ?: getString(R.string.row_channels)
            channelRow.adapter = CardAdapter(
                channels.map { ch ->
                    CardItem(ch.streamId, ch.name, ch.number?.let { getString(R.string.channel_number, it) }.orEmpty())
                },
            ) { card -> channelsInRow.firstOrNull { it.streamId == card.id }?.let(::play) }
            val playingIndex = channels.indexOfFirst { it.streamId == currentChannel?.streamId }
            if (playingIndex >= 0) channelRow.selectedPosition = playingIndex
        }
    }

    private fun onCategoryClicked(card: CardItem) {
        when (card.id) {
            ID_REFRESH -> refreshList()
            ID_LOGOUT -> logout()
            else -> channelRow.requestFocus()
        }
    }

    private fun refreshList() {
        if (container.accounts.source() == null) return openLogin()
        if (syncJob?.isActive == true) return
        showStatus(getString(R.string.status_syncing), autoHide = false)
        syncJob = scope.launch {
            val outcome = container.importer.refresh { message ->
                runOnUiThread { showStatus(message, autoHide = false) }
            }
            when (outcome) {
                is SourceImporter.Outcome.Imported -> {
                    shownCategoryId = null
                    loadCategories()
                    showImported(outcome)
                }
                SourceImporter.Outcome.NotModified ->
                    showStatus(getString(R.string.status_not_modified), autoHide = true)
                is SourceImporter.Outcome.Error -> showStatus(outcome.message, autoHide = true)
            }
        }
    }

    private fun showImported(outcome: SourceImporter.Outcome.Imported) {
        val text = if (outcome.vodSkipped > 0) {
            getString(R.string.status_synced_vod, outcome.channels, outcome.vodSkipped)
        } else {
            getString(R.string.status_synced, outcome.channels)
        }
        showStatus(text, autoHide = true)
    }

    private fun logout() {
        player.stop()
        container.accounts.logout()
        scope.launch {
            container.live.clear()
            openLogin()
        }
    }

    private fun openLogin() {
        startActivity(
            Intent(this, LoginActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        )
        finish()
    }

    // ---------- Controle remoto ----------

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!::overlay.isInitialized) return super.onKeyDown(keyCode, event)
        val overlayVisible = overlay.visibility == View.VISIBLE
        when (keyCode) {
            KeyEvent.KEYCODE_CHANNEL_UP -> return true.also { zap(forward = true) }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> return true.also { zap(forward = false) }
            KeyEvent.KEYCODE_BACK -> when {
                crashReport?.visibility == View.VISIBLE -> {
                    crashReport?.visibility = View.GONE
                    return true
                }
                overlayVisible -> {
                    overlay.visibility = View.GONE
                    return true
                }
            }
        }
        if (!overlayVisible) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> return true.also { zap(forward = true) }
                KeyEvent.KEYCODE_DPAD_DOWN -> return true.also { zap(forward = false) }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                -> {
                    overlay.visibility = View.VISIBLE
                    if (channelRow.adapter != null) channelRow.requestFocus() else categoryRow.requestFocus()
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---------- Mensagens ----------

    private fun showBanner(channel: ChannelEntity) {
        banner.text = channel.number?.let { "$it · ${channel.name}" } ?: channel.name
        banner.visibility = View.VISIBLE
        handler.removeCallbacks(hideBanner)
        handler.postDelayed(hideBanner, BANNER_MS)
    }

    private fun showStatus(text: String, autoHide: Boolean) {
        statusMessage.text = text
        statusMessage.visibility = View.VISIBLE
        handler.removeCallbacks(hideStatus)
        if (autoHide) handler.postDelayed(hideStatus, STATUS_MS)
    }

    // ---------- Diagnóstico ----------

    private fun setUpDiagnostics() {
        if (!BuildConfig.DIAGNOSTICS) return
        val stats = findViewById<TextView>(R.id.memory_stats)
        stats.visibility = View.VISIBLE
        memoryProbe = MemoryProbe(
            context = this,
            extraLine = {
                listOfNotNull(
                    container.importer.lastImport?.let {
                        getString(R.string.import_stats, it.channels, it.durationMs / 1000.0) + "\n" +
                            getString(
                                R.string.import_peak,
                                it.peakPssKb / 1024,
                                it.peakJavaKb / 1024,
                                it.peakNativeKb / 1024,
                            )
                    },
                    player.lastFirstFrameMs?.let { getString(R.string.first_frame, it) },
                ).joinToString("\n").ifEmpty { null }
            },
            onSample = { stats.text = it },
        )
        CrashLog.consume(this)?.let { report ->
            crashReport = findViewById<TextView>(R.id.crash_report).apply {
                text = report
                visibility = View.VISIBLE
            }
        }
    }

    /**
     * Smoke test do CI: importa a lista de teste sem passar pela tela de login
     * (o adb não consegue digitar nela de forma confiável).
     */
    private fun importForDiagnostics(url: String) {
        importing = true
        showStatus(getString(R.string.status_importing), autoHide = false)
        syncJob = scope.launch {
            val outcome = container.importer.importLink(url, "", "") { message ->
                runOnUiThread { showStatus(message, autoHide = false) }
            }
            importing = false
            when (outcome) {
                is SourceImporter.Outcome.Imported -> showImported(outcome)
                is SourceImporter.Outcome.Error -> {
                    Log.w(TAG, "Importação de diagnóstico falhou: ${outcome.message}")
                    showStatus(outcome.message, autoHide = false)
                }
                SourceImporter.Outcome.NotModified -> Unit
            }
            shownCategoryId = null
            loadCategories()
            startInitialChannel()
        }
    }

    private fun Intent.diagnosticImportUrl(): String? =
        if (BuildConfig.DIAGNOSTICS) getStringExtra(EXTRA_IMPORT_URL)?.takeIf { it.isNotBlank() } else null

    private fun Intent.diagnosticParseUrl(): String? =
        if (BuildConfig.DIAGNOSTICS) getStringExtra(EXTRA_PARSE_URL)?.takeIf { it.isNotBlank() } else null

    private fun Intent.diagnosticUrl(): String? =
        if (BuildConfig.DIAGNOSTICS) getStringExtra(EXTRA_STREAM_URL)?.takeIf { it.isNotBlank() } else null

    private sealed interface CategoryRowItem {
        data class Category(val entity: CategoryEntity) : CategoryRowItem
        data object Refresh : CategoryRowItem
        data object Logout : CategoryRowItem
    }

    private companion object {
        const val TAG = "DashMain"
        const val EXTRA_STREAM_URL = "stream_url"
        const val EXTRA_IMPORT_URL = "m3u_url"
        const val EXTRA_PARSE_URL = "m3u_parse_url"
        const val ID_REFRESH = -1L
        const val ID_LOGOUT = -2L
        const val CATEGORY_DEBOUNCE_MS = 200L
        const val BANNER_MS = 3_000L
        const val STATUS_MS = 4_000L
    }
}
