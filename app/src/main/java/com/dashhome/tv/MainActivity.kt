package com.dashhome.tv

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import android.util.Log
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.leanback.widget.BaseGridView
import androidx.leanback.widget.HorizontalGridView
import androidx.leanback.widget.OnChildViewHolderSelectedListener
import androidx.recyclerview.widget.RecyclerView
import com.dashhome.tv.core.data.account.AccountRepository
import com.dashhome.tv.core.data.live.CategoryEntity
import com.dashhome.tv.core.data.live.ChannelCard
import com.dashhome.tv.core.data.live.ChannelEntity
import com.dashhome.tv.core.engine.NativeEngine
import com.dashhome.tv.core.engine.StreamEnhancer
import com.dashhome.tv.core.player.LiveSource
import com.dashhome.tv.core.player.PlayerManager
import com.dashhome.tv.core.security.UrlRedactor
import com.dashhome.tv.core.ui.CardAdapter
import com.dashhome.tv.core.ui.CardDetail
import com.dashhome.tv.core.ui.CardItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Home: live (Xtream ou lista M3U) em tela cheia + três fileiras por cima:
 * ações (Atualizar/Trocar de lista), categorias (★ Favoritos, Recentes e os grupos) e canais.
 *
 * Controle remoto:
 * - Overlay escondido: ↑/↓ e CH+/CH- trocam de canal; OK/←/→ mostram o overlay.
 * - Overlay visível: navegação normal; segurar OK num canal marca/desmarca favorito;
 *   Voltar esconde. Com o overlay escondido, Voltar sai.
 *
 * Activity simples (sem AppCompat/Fragment) para não pagar o peso dessas libs.
 */
class MainActivity : Activity(), PlayerManager.Listener {

    private val container get() = (application as DashApplication).container
    private val player get() = container.player
    private val live get() = container.live
    private val scope = MainScope()
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var surfaceView: SurfaceView
    private lateinit var overlay: View
    private lateinit var actionRow: HorizontalGridView
    private lateinit var categoryRow: HorizontalGridView
    private lateinit var channelRow: HorizontalGridView
    private lateinit var channelRowTitle: TextView
    private lateinit var banner: View
    private lateinit var topBar: View
    private lateinit var nowPlaying: TextView
    private lateinit var bannerViews: BannerViews
    private var categoryAdapter: CardAdapter? = null
    private var bannerJob: Job? = null
    private lateinit var statusMessage: TextView
    private var memoryProbe: MemoryProbe? = null
    private var crashReport: TextView? = null

    /** Itens da fileira de categorias. */
    private var categoryItems: List<RowKey> = emptyList()
    private var currentChannel: ChannelEntity? = null

    /** O canal atual foi aberto pela fileira de favoritos: ↑/↓ trocam entre favoritos. */
    private var zapFavorites = false
    private var zapJob: Job? = null
    private var playJob: Job? = null
    private var syncJob: Job? = null
    private var epgJob: Job? = null

    // ---------- Fileira de canais (paginada) ----------
    private var pendingRow: RowKey? = null
    private var shownRow: RowKey? = null
    private var rowJob: Job? = null
    private var channelAdapter: CardAdapter? = null

    /** Cartões da fileira atual por id (para atualizar a ★ sem ir ao banco). */
    private val cardsById = HashMap<Long, ChannelCard>()
    private var lastLoadedPosition = -1
    private var pageEnd = true
    private var loadingPage = false

    /** Só nas builds de diagnóstico: toca uma URL passada por intent (smoke test do CI). */
    private var diagnosticUrl: String? = null

    /** Só nas builds de diagnóstico: importando uma lista passada por intent (smoke test do CI). */
    private var importing = false

    private val loadPendingRow = Runnable { pendingRow?.let(::showRow) }
    private val hideBanner = Runnable {
        banner.visibility = View.GONE
        updateChrome()
    }
    private val hideStatus = Runnable { statusMessage.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        diagnosticUrl = intent.diagnosticUrl()
        val importUrl = intent.diagnosticImportUrl()

        setContentView(R.layout.activity_main)
        surfaceView = findViewById(R.id.video_surface)
        overlay = findViewById(R.id.overlay)
        actionRow = findViewById(R.id.action_row)
        categoryRow = findViewById(R.id.category_row)
        channelRow = findViewById(R.id.channel_row)
        channelRowTitle = findViewById(R.id.channel_row_title)
        banner = findViewById(R.id.channel_banner)
        topBar = findViewById(R.id.top_bar)
        nowPlaying = findViewById(R.id.now_playing)
        bannerViews = BannerViews(banner)
        statusMessage = findViewById(R.id.status_message)

        val spacing = resources.getDimensionPixelSize(com.dashhome.tv.core.ui.R.dimen.dash_card_spacing)
        for (row in listOf(actionRow, categoryRow, channelRow)) {
            row.setItemSpacing(spacing)
            row.alignSelectedToStart()
        }
        keepRowFocusWhenLeavingTouchMode()
        categoryRow.onSelected { position -> categoryItems.getOrNull(position)?.let(::onCategorySelected) }
        channelRow.onSelected(::maybeLoadMore)
        setUpActions()

        player.listener = this
        setUpDiagnostics()
        when {
            importUrl != null -> importForDiagnostics(importUrl)
            diagnosticUrl != null -> scope.launch { loadCategories() }
            container.accounts.source() == null -> loadPublicFreeOnStartup()
            else -> scope.launch { loadCategories() }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!::surfaceView.isInitialized) return
        player.attachSurface(surfaceView)
        memoryProbe?.start()

        val url = diagnosticUrl
        val proxyLabel = getString(
            if (container.forceHlsProxy) R.string.action_proxy_on else R.string.action_proxy_auto,
        )
        actionAdapter?.update(proxyCard(proxyLabel))
        updateChrome()
        handler.removeCallbacks(epgTick)
        handler.post(epgTick)
        when {
            url != null -> player.playLive(url)
            currentChannel != null -> player.resume()
            importing -> Unit // começa a tocar quando a importação terminar
            else -> scope.launch { startInitialChannel() }
        }
    }

    override fun onStop() {
        handler.removeCallbacks(epgTick)
        if (::surfaceView.isInitialized) {
            memoryProbe?.stop()
            // Em segundo plano, libera decoders e buffers: o sistema precisa dessa memória.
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
        val channel = container.accounts.lastChannelId?.let { live.channel(it) } ?: live.firstChannel()
        if (channel == null) {
            showStatus(getString(R.string.status_no_channels), autoHide = false)
        } else {
            zapFavorites = false
            play(channel)
        }
    }

    private fun play(channel: ChannelEntity) {
        currentChannel = channel
        container.accounts.lastChannelId = channel.streamId
        showBanner(channel)
        playJob?.cancel()
        playJob = scope.launch {
            live.markWatched(channel.streamId)
            val sources = when (val source = container.accounts.source()) {
                // Xtream: URLs montadas agora, com a conta cifrada; nunca ficam no banco.
                is AccountRepository.Source.Xtream -> container.accounts.liveExtensions()
                    .map { LiveSource(source.account.liveStreamUrl(channel.streamId, it)) }
                // Lista M3U (link, arquivo ou canais públicos Pluto TV): versões do canal na ordem
                // de preferência, cada uma com os cabeçalhos que a lista pediu.
                is AccountRepository.Source.M3u,
                is AccountRepository.Source.M3uFile,
                AccountRepository.Source.PublicFree,
                -> {
                    val raw = live.sources(channel.streamId).map { LiveSource(it.url, it.headers) }
                    if (raw.any { NativeEngine.isPlutoUrl(it.url) }) {
                        withContext(Dispatchers.IO) {
                            raw.map { src ->
                                StreamEnhancer.resolvePlutoIfNeeded(src.url, src.headers)
                                    ?.let { LiveSource(it.url, it.headers) }
                                    ?: src
                            }
                        }
                    } else {
                        raw
                    }
                }
                null -> {
                    loadPublicFreeOnStartup()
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
            val target = when {
                zapFavorites && forward -> live.nextFavorite(current)
                zapFavorites -> live.previousFavorite(current)
                forward -> live.next(current)
                else -> live.previous(current)
            }
            if (target != null && target.streamId != current.streamId) play(target)
        }
    }

    override fun onAllSourcesFailed(errorCode: String) {
        showStatus(getString(R.string.status_channel_failed, errorCode), autoHide = true)
    }

    // ---------- Fileira de ações ----------

    private var actionAdapter: CardAdapter? = null

    private fun setUpActions() {
        val proxyLabel = getString(
            if (container.forceHlsProxy) R.string.action_proxy_on else R.string.action_proxy_auto,
        )
        val cards = listOf(
            CardItem(ID_REFRESH, getString(R.string.action_refresh), "", iconRes = R.drawable.ic_refresh),
            proxyCard(proxyLabel),
            CardItem(ID_SETTINGS, getString(R.string.action_settings), "", iconRes = R.drawable.ic_settings),
        )
        val adapter = CardAdapter(cards, compact = true) { card ->
            when (card.id) {
                ID_REFRESH -> refreshList()
                ID_PROXY -> toggleHlsProxy()
                ID_SETTINGS -> openSettings()
            }
        }
        actionAdapter = adapter
        actionRow.adapter = adapter
    }

    private fun proxyCard(label: String) = CardItem(ID_PROXY, label, "", iconRes = R.drawable.ic_proxy)

    private fun toggleHlsProxy() {
        val enabled = !container.forceHlsProxy
        container.forceHlsProxy = enabled
        val label = getString(if (enabled) R.string.action_proxy_on else R.string.action_proxy_auto)
        actionAdapter?.update(proxyCard(label))
        showStatus(
            getString(if (enabled) R.string.status_proxy_on else R.string.status_proxy_auto),
            autoHide = true,
        )
        currentChannel?.let(::play)
    }

    // ---------- Fileira de categorias ----------

    /**
     * Monta a fileira de categorias: ★ Favoritos (se houver), Recentes e os grupos da lista.
     * @param keep categoria que deve continuar selecionada (ex.: depois de marcar o 1º favorito).
     */
    private suspend fun loadCategories(keep: RowKey? = null) {
        val categories = live.categories()
        val hasFavorites = live.hasFavorites()
        categoryItems = buildList {
            if (hasFavorites) add(RowKey.Favorites)
            add(RowKey.Recents)
            categories.forEach { add(RowKey.Category(it)) }
        }
        val cards = categoryItems.mapIndexed { index, key ->
            when (key) {
                RowKey.Favorites -> CardItem(ID_FAVORITES, getString(R.string.category_favorites), "")
                RowKey.Recents -> CardItem(ID_RECENTS, getString(R.string.category_recents), "")
                is RowKey.Category -> CardItem(index.toLong(), displayCategory(key.entity.name), "")
            }
        }
        categoryAdapter = CardAdapter(cards, compact = true) { channelRow.requestFocus() }
        categoryRow.adapter = categoryAdapter

        if (categories.isEmpty()) {
            shownRow = null
            channelAdapter = null
            channelRow.adapter = null
            showStatus(getString(R.string.status_no_channels), autoHide = false)
            return
        }

        if (keep != null) {
            val index = categoryItems.indexOfFirst { it.sameAs(keep) }
            if (index >= 0) {
                categoryRow.selectedPosition = index
                // Adapter novo (e índices deslocados se "★ Favoritos" acabou de entrar): refaz o destaque.
                markShownCategory(shownRow ?: keep)
                return
            }
        }

        // Começa onde está o canal atual: nos favoritos se veio de lá, senão na categoria dele.
        val currentCategory = currentChannel?.categoryId
            ?: container.accounts.lastChannelId?.let { live.channel(it)?.categoryId }
        val start = when {
            zapFavorites && hasFavorites -> 0
            else -> categoryItems.indexOfFirst { it is RowKey.Category && it.entity.id == currentCategory }
                .takeIf { it >= 0 }
                ?: categoryItems.indexOfFirst { it is RowKey.Category }
        }
        categoryRow.selectedPosition = start
        shownRow = null
        showRow(categoryItems[start])
        categoryRow.requestFocus()
    }

    private fun onCategorySelected(key: RowKey) {
        // Espera o foco parar (D-pad rápido) antes de consultar o banco.
        pendingRow = key
        handler.removeCallbacks(loadPendingRow)
        handler.postDelayed(loadPendingRow, CATEGORY_DEBOUNCE_MS)
    }

    // ---------- Fileira de canais ----------

    private fun showRow(key: RowKey) {
        if (shownRow?.sameAs(key) == true) return
        shownRow = key
        markShownCategory(key)
        channelRowTitle.text = when (key) {
            RowKey.Favorites -> getString(R.string.category_favorites)
            RowKey.Recents -> getString(R.string.category_recents)
            is RowKey.Category -> displayCategory(key.entity.name)
        }
        rowJob?.cancel()
        loadingPage = false
        rowJob = scope.launch {
            val current = currentChannel
            val cards: List<ChannelCard>
            var end = true
            when (key) {
                RowKey.Favorites -> cards = live.favoriteCards()
                RowKey.Recents -> cards = live.recentCards()
                is RowKey.Category -> {
                    val id = key.entity.id
                    // A 1ª página já chega até o canal que está tocando (se ele é desta categoria).
                    val limit = if (current != null && current.categoryId == id) {
                        maxOf(PAGE_SIZE, live.countUpTo(id, current.position) + PREFETCH)
                    } else {
                        PAGE_SIZE
                    }
                    cards = live.cardPage(id, afterPosition = -1, limit = limit)
                    end = cards.size < limit
                }
            }
            if (shownRow !== key) return@launch // usuário já mudou de categoria
            cardsById.clear()
            cards.forEach { cardsById[it.streamId] = it }
            lastLoadedPosition = cards.lastOrNull()?.position ?: -1
            pageEnd = end
            val adapter = CardAdapter(
                cards.map(::toCardItem),
                logos = container.logos,
                onLongClick = ::onChannelLongClick,
                detail = ::epgNow,
                onClick = ::onChannelClicked,
            )
            channelAdapter = adapter
            channelRow.adapter = adapter
            val playingIndex = current?.let { adapter.indexOf(it.streamId) } ?: -1
            if (playingIndex >= 0) channelRow.selectedPosition = playingIndex
            if (cards.isEmpty() && key == RowKey.Recents) {
                showStatus(getString(R.string.row_empty_recents), autoHide = true)
            }
        }
    }

    /** Paginação: perto do fim da fileira, busca a próxima página da categoria. */
    private fun maybeLoadMore(position: Int) {
        val key = shownRow as? RowKey.Category ?: return
        val adapter = channelAdapter ?: return
        if (pageEnd || loadingPage || position < adapter.size - PREFETCH) return
        loadingPage = true
        val after = lastLoadedPosition
        scope.launch {
            val page = live.cardPage(key.entity.id, afterPosition = after, limit = PAGE_SIZE)
            if (shownRow !== key || channelAdapter !== adapter) return@launch
            page.forEach { cardsById[it.streamId] = it }
            lastLoadedPosition = page.lastOrNull()?.position ?: lastLoadedPosition
            pageEnd = page.size < PAGE_SIZE
            adapter.append(page.map(::toCardItem))
            loadingPage = false
        }
    }

    private fun toCardItem(card: ChannelCard): CardItem {
        val badge = listOfNotNull(
            card.number?.toString(),
            if (card.favorite) getString(R.string.favorite_mark) else null,
        ).joinToString(" ")
        return CardItem(card.streamId, card.name, "", card.iconUrl, card.epgChannelId, badge = badge)
    }

    private fun onChannelClicked(card: CardItem) {
        val fromFavorites = shownRow == RowKey.Favorites
        scope.launch {
            val channel = live.channel(card.id) ?: return@launch
            zapFavorites = fromFavorites
            play(channel)
        }
    }

    /** Segurar OK num canal: marca ou desmarca favorito. */
    private fun onChannelLongClick(card: CardItem): Boolean {
        scope.launch {
            val nowFavorite = live.toggleFavorite(card.id)
            // Smoke test: confirma o toque longo (só o id do canal, nunca URL).
            if (BuildConfig.DIAGNOSTICS) Log.i(TAG, "favorito canal=${card.id} agora=$nowFavorite")
            showStatus(
                getString(if (nowFavorite) R.string.favorite_added else R.string.favorite_removed, card.title),
                autoHide = true,
            )
            val viewingFavorites = shownRow == RowKey.Favorites
            if (!viewingFavorites) {
                cardsById[card.id]?.copy(favorite = nowFavorite)?.let { updated ->
                    cardsById[card.id] = updated
                    channelAdapter?.update(toCardItem(updated))
                }
            }
            // A categoria "★ Favoritos" aparece com o 1º favorito e some com o último.
            val hasFavorites = live.hasFavorites()
            if (hasFavorites != categoryItems.any { it == RowKey.Favorites }) {
                val keep = if (viewingFavorites && !hasFavorites) {
                    categoryItems.firstOrNull { it is RowKey.Category }
                } else {
                    shownRow
                }
                loadCategories(keep)
            }
            if (viewingFavorites) {
                // Na fileira de favoritos, o canal desmarcado sai: recarrega a fileira.
                shownRow = null
                (if (hasFavorites) RowKey.Favorites else categoryItems.getOrNull(categoryRow.selectedPosition))
                    ?.let(::showRow)
            }
        }
        return true
    }

    private fun refreshList() {
        if (syncJob?.isActive == true) return
        showStatus(getString(R.string.status_syncing), autoHide = false)
        syncJob = scope.launch {
            val outcome = container.importer.refresh { message ->
                runOnUiThread { showStatus(message, autoHide = false) }
            }
            when (outcome) {
                is SourceImporter.Outcome.Imported -> {
                    shownRow = null
                    loadCategories()
                    showImported(outcome)
                    refreshEpg(force = true)
                }
                SourceImporter.Outcome.NotModified ->
                    showStatus(getString(R.string.status_not_modified), autoHide = true)
                is SourceImporter.Outcome.Error -> showStatus(outcome.message, autoHide = true)
            }
        }
    }

    /** Primeira abertura sem lista cadastrada: carrega canais públicos (Pluto TV) direto na Home. */
    private fun loadPublicFreeOnStartup() {
        if (importing) return
        importing = true
        showStatus(getString(R.string.status_loading_public), autoHide = false)
        syncJob = scope.launch {
            val outcome = container.importer.importPublicFree { message ->
                runOnUiThread { showStatus(message, autoHide = false) }
            }
            importing = false
            when (outcome) {
                is SourceImporter.Outcome.Imported -> showImported(outcome)
                is SourceImporter.Outcome.Error -> showStatus(outcome.message, autoHide = true)
                SourceImporter.Outcome.NotModified -> Unit
            }
            shownRow = null
            loadCategories()
            startInitialChannel()
            refreshEpg(force = true)
        }
    }

    private fun openSettings() {
        startActivity(Intent(this, LoginActivity::class.java))
    }

    private fun showImported(outcome: SourceImporter.Outcome.Imported) {
        val text = if (outcome.vodSkipped > 0) {
            getString(R.string.status_synced_vod, outcome.channels, outcome.vodSkipped)
        } else {
            getString(R.string.status_synced, outcome.channels)
        }
        showStatus(text, autoHide = true)
    }

    // ---------- Controle remoto ----------

    /** O OK segurado já virou favorito: o soltar não toca o canal. */
    private var confirmLongPressHandled = false

    /**
     * OK na fileira de canais: soltar = tocar; segurar = favorito. Tratado aqui (e não pelo
     * long click da View) porque o controle remoto e o adb mandam o "segurar" como repetição
     * da tecla com FLAG_LONG_PRESS, que nem sempre vira long click.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val confirm = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            event.keyCode == KeyEvent.KEYCODE_ENTER ||
            event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
        if (BuildConfig.DIAGNOSTICS && (confirm || event.keyCode == KeyEvent.KEYCODE_DPAD_UP ||
                event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN)
        ) {
            logKey(event)
        }
        if (moveBetweenRows(event)) return true
        if (!confirm || !::overlay.isInitialized || overlay.visibility != View.VISIBLE || !channelRow.hasFocus()) {
            return super.dispatchKeyEvent(event)
        }
        val card = channelAdapter?.itemAt(channelRow.selectedPosition) ?: return super.dispatchKeyEvent(event)
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    confirmLongPressHandled = false
                } else if (!confirmLongPressHandled && (event.isLongPress || event.repeatCount >= LONG_PRESS_REPEATS)) {
                    confirmLongPressHandled = true
                    onChannelLongClick(card)
                }
            }
            KeyEvent.ACTION_UP -> {
                if (!confirmLongPressHandled && !event.isCanceled) onChannelClicked(card)
                confirmLongPressHandled = false
            }
        }
        return true
    }

    /**
     * ↑/↓ com o painel aberto: ações ⇄ categorias ⇄ canais, sempre nessa ordem. Não depende da
     * busca de foco por posição na tela, que em tela baixa (celular deitado, fileira de canais
     * cortada embaixo) mandava o ↓ das categorias para as ações.
     * @return true se a tecla foi usada aqui.
     */
    private fun moveBetweenRows(event: KeyEvent): Boolean {
        val down = event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN
        if (!down && event.keyCode != KeyEvent.KEYCODE_DPAD_UP) return false
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (!::overlay.isInitialized || overlay.visibility != View.VISIBLE) return false
        val rows = listOf(actionRow, categoryRow, channelRow)
        val from = rows.indexOfFirst { it.hasFocus() }
        if (from < 0) return false
        val to = rows.getOrNull(if (down) from + 1 else from - 1) ?: return true // já na ponta
        val items = to.adapter?.itemCount ?: 0
        val moved = items > 0 && to.requestFocus() // fileira vazia: fica onde está
        if (BuildConfig.DIAGNOSTICS) {
            Log.i(
                TAG,
                "fileira tecla=${if (down) "down" else "up"} de=${rowName(rows[from])} para=${rowName(to)} " +
                    "itens=$items pedido=$moved foco_agora=${rowName(currentFocus)}",
            )
        }
        return true
    }

    /**
     * Em modo toque (celular, emulador), quem guarda o foco é a fileira inteira, não um cartão. A
     * 1ª tecla do controle tira o app desse modo, e o Android consome a tecla e põe o foco na
     * 1ª View da tela (a fileira de ações). Aqui o foco volta para a fileira que já o tinha.
     */
    private fun keepRowFocusWhenLeavingTouchMode() {
        // O aviso chega antes de o Android mover o foco: a fileira com foco ainda é a certa.
        overlay.viewTreeObserver.addOnTouchModeChangeListener { inTouchMode ->
            if (inTouchMode) return@addOnTouchModeChangeListener
            val row = listOf(actionRow, categoryRow, channelRow).firstOrNull { it.hasFocus() }
                ?: return@addOnTouchModeChangeListener
            overlay.post { if (overlay.visibility == View.VISIBLE) row.requestFocus() }
        }
    }

    /** Nome da fileira que contém [view] (para log de diagnóstico). */
    private fun rowName(view: View?): String {
        var v: View? = view
        while (v != null) {
            when (v) {
                channelRow -> return "canais"
                categoryRow -> return "categorias"
                actionRow -> return "acoes"
            }
            v = v.parent as? View
        }
        return view?.javaClass?.simpleName ?: "nenhum"
    }

    /** Smoke test: como OK, ↑ e ↓ chegaram (repetição, "segurar", painel e fileira com foco). */
    private fun logKey(event: KeyEvent) {
        val name = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> "cima"
            KeyEvent.KEYCODE_DPAD_DOWN -> "baixo"
            else -> "ok"
        }
        val ready = ::overlay.isInitialized
        val focus = if (ready) rowName(currentFocus) else "?"
        val action = when (event.action) {
            KeyEvent.ACTION_DOWN -> "down"
            KeyEvent.ACTION_UP -> "up"
            else -> event.action.toString()
        }
        Log.i(
            TAG,
            "tecla_$name acao=$action repeticao=${event.repeatCount} longa=${event.isLongPress} " +
                "painel=${ready && overlay.visibility == View.VISIBLE} foco=$focus",
        )
    }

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
                    updateChrome()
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
                    handler.removeCallbacks(hideBanner)
                    banner.visibility = View.GONE
                    updateChrome()
                    channelAdapter?.refreshDetails()
                    if (channelRow.adapter != null) channelRow.requestFocus() else categoryRow.requestFocus()
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---------- Guia (EPG) ----------

    /** Programa no ar para o cartão (consulta rápida ao guia em memória do motor). */
    private fun epgNow(card: CardItem): CardDetail? {
        val guide = card.epgId?.let { NativeEngine.getNowNext(it) } ?: return null
        val title = guide.nowTitle ?: return null
        return CardDetail(title, progressOf(guide.nowStartEpoch, guide.nowStopEpoch))
    }

    /** Quanto do programa já passou (0..1); null se o guia não tem início e fim. */
    private fun progressOf(start: Long?, stop: Long?): Float? {
        if (start == null || stop == null || stop <= start) return null
        val now = System.currentTimeMillis() / 1000L
        return ((now - start).toFloat() / (stop - start)).coerceIn(0f, 1f)
    }

    /** Atualiza o guia se a fonte mudou ou se passou o prazo; [force] = lista nova. */
    private fun refreshEpg(force: Boolean = false) {
        if (!force && epgJob?.isActive == true) return
        epgJob = scope.launch {
            if (container.epg.refreshIfStale(force)) {
                channelAdapter?.refreshDetails()
                val channel = currentChannel
                if (channel != null && banner.visibility == View.VISIBLE) showBanner(channel, restartTimer = false)
            }
        }
    }

    /** A cada minuto: o programa no ar muda; o guia em si só baixa de novo quando vence. */
    private val epgTick = object : Runnable {
        override fun run() {
            refreshEpg()
            if (overlay.visibility == View.VISIBLE) channelAdapter?.refreshDetails()
            handler.postDelayed(this, EPG_TICK_MS)
        }
    }

    private fun clock(epochSeconds: Long): String =
        DateFormat.getTimeFormat(this).format(java.util.Date(epochSeconds * 1000L))

    // ---------- Mensagens ----------

    /**
     * Banner da troca de canal (só com o painel fechado; aberto, o painel já mostra o canal):
     * logo, número, nome, ★, categoria, Agora / A seguir com horários e os vizinhos ↑/↓.
     */
    private fun showBanner(channel: ChannelEntity, restartTimer: Boolean = true) {
        updateChrome()
        if (overlay.visibility == View.VISIBLE) return
        val v = bannerViews
        v.number.text = channel.number?.toString().orEmpty()
        v.number.visibility = if (channel.number == null) View.GONE else View.VISIBLE
        v.name.text = channel.name
        val category = categoryItems.firstNotNullOfOrNull { key ->
            (key as? RowKey.Category)?.entity?.takeIf { it.id == channel.categoryId }?.name
        }
        v.category.text = category?.let(::displayCategory).orEmpty()
        v.category.visibility = if (category.isNullOrEmpty()) View.GONE else View.VISIBLE
        v.initials.text = CardAdapter.initialsOf(channel.name)
        v.showLogo(false)
        val logos = container.logos
        if (channel.iconUrl != null) {
            logos.load(channel.iconUrl, v.logo) { shown -> v.showLogo(shown) }
        } else {
            logos.cancel(v.logo)
            v.logo.setImageDrawable(null)
        }
        bindBannerGuide(channel)
        v.up.text = ""
        v.down.text = ""
        bannerJob?.cancel()
        bannerJob = scope.launch {
            val favorite = live.isFavorite(channel.streamId)
            if (favorite) v.name.text = getString(R.string.banner_name_favorite, channel.name)
            val up = if (zapFavorites) live.nextFavorite(channel) else live.next(channel)
            val down = if (zapFavorites) live.previousFavorite(channel) else live.previous(channel)
            v.up.text = up?.takeIf { it.streamId != channel.streamId }?.let(::neighborLabel).orEmpty()
            v.down.text = down?.takeIf { it.streamId != channel.streamId }?.let(::neighborLabel).orEmpty()
        }
        banner.visibility = View.VISIBLE
        updateChrome()
        if (restartTimer) {
            handler.removeCallbacks(hideBanner)
            handler.postDelayed(hideBanner, BANNER_MS)
        }
    }

    private fun neighborLabel(channel: ChannelEntity): String =
        channel.number?.let { "$it · ${channel.name}" } ?: channel.name

    private fun bindBannerGuide(channel: ChannelEntity) {
        val v = bannerViews
        val guide = channel.epgChannelId?.let { NativeEngine.getNowNext(it) }
        val nowTitle = guide?.nowTitle
        v.nowRow.visibility = View.VISIBLE
        v.nowTitle.text = nowTitle ?: getString(R.string.epg_no_guide)
        val start = guide?.nowStartEpoch
        val stop = guide?.nowStopEpoch
        v.nowTime.text = if (nowTitle != null && start != null && stop != null) {
            getString(R.string.epg_time_range, clock(start), clock(stop))
        } else {
            ""
        }
        val progress = if (nowTitle != null) progressOf(start, stop) else null
        v.progressRow.visibility = if (progress == null) View.GONE else View.VISIBLE
        if (progress != null && stop != null) {
            v.progress.progress = (progress * v.progress.max).toInt()
            val minutes = ((stop - System.currentTimeMillis() / 1000L) / 60L).coerceAtLeast(0L)
            v.remaining.text = getString(R.string.epg_remaining, minutes.toInt())
        }
        val nextTitle = guide?.nextTitle
        v.nextRow.visibility = if (nextTitle == null) View.GONE else View.VISIBLE
        v.nextTitle.text = nextTitle.orEmpty()
        v.nextTime.text = guide?.nextStartEpoch?.let(::clock).orEmpty()
    }

    /** Topo: canal no ar só com o painel aberto; relógio com o painel ou o banner. */
    private fun updateChrome() {
        val panel = overlay.visibility == View.VISIBLE
        val bannerShown = banner.visibility == View.VISIBLE
        nowPlaying.visibility = if (panel && currentChannel != null) View.VISIBLE else View.GONE
        currentChannel?.let { nowPlaying.text = getString(R.string.live_now, neighborLabel(it)) }
        topBar.visibility = if (panel || bannerShown) View.VISIBLE else View.GONE
    }

    /** "Pluto TV · Filmes" → "Filmes": na tela, o prefixo repetido só ocupa espaço. */
    private fun displayCategory(name: String): String = name.removePrefix(PLUTO_GROUP_PREFIX).ifBlank { name }

    /** Destaca no chip de categorias a fileira que está aberta. */
    private fun markShownCategory(key: RowKey) {
        val index = categoryItems.indexOfFirst { it.sameAs(key) }
        categoryAdapter?.activatedId = when {
            index < 0 -> null
            key == RowKey.Favorites -> ID_FAVORITES
            key == RowKey.Recents -> ID_RECENTS
            else -> index.toLong()
        }
    }

    /** Views do banner (achadas uma vez). */
    private class BannerViews(root: View) {
        val logo: ImageView = root.findViewById(R.id.banner_logo)
        val initials: TextView = root.findViewById(R.id.banner_initials)
        val number: TextView = root.findViewById(R.id.banner_number)
        val name: TextView = root.findViewById(R.id.banner_name)
        val category: TextView = root.findViewById(R.id.banner_category)
        val nowRow: View = root.findViewById(R.id.banner_now_row)
        val nowTitle: TextView = root.findViewById(R.id.banner_now_title)
        val nowTime: TextView = root.findViewById(R.id.banner_now_time)
        val progressRow: View = root.findViewById(R.id.banner_progress_row)
        val progress: ProgressBar = root.findViewById(R.id.banner_progress)
        val remaining: TextView = root.findViewById(R.id.banner_remaining)
        val nextRow: View = root.findViewById(R.id.banner_next_row)
        val nextTitle: TextView = root.findViewById(R.id.banner_next_title)
        val nextTime: TextView = root.findViewById(R.id.banner_next_time)
        val up: TextView = root.findViewById(R.id.banner_up)
        val down: TextView = root.findViewById(R.id.banner_down)

        fun showLogo(shown: Boolean) {
            logo.visibility = if (shown) View.VISIBLE else View.GONE
            initials.visibility = if (shown) View.GONE else View.VISIBLE
        }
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
        // Smoke test: de qual fileira para qual o foco foi (só quando muda de fileira).
        overlay.viewTreeObserver.addOnGlobalFocusChangeListener { oldFocus, newFocus ->
            val from = rowName(oldFocus)
            val to = rowName(newFocus)
            if (from != to) Log.i(TAG, "foco de=$from para=$to")
        }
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
            shownRow = null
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

    /**
     * Cartão selecionado alinhado ao começo da fileira (com o respiro do padding), em vez de
     * centralizado: não sobra pedaço de cartão cortado na ponta esquerda.
     */
    private fun HorizontalGridView.alignSelectedToStart() {
        windowAlignment = BaseGridView.WINDOW_ALIGN_BOTH_EDGE
        windowAlignmentOffsetPercent = 0f
        windowAlignmentOffset = paddingStart
        itemAlignmentOffsetPercent = 0f
        itemAlignmentOffset = 0
    }

    private fun HorizontalGridView.onSelected(action: (Int) -> Unit) {
        setOnChildViewHolderSelectedListener(
            object : OnChildViewHolderSelectedListener() {
                override fun onChildViewHolderSelected(
                    parent: RecyclerView,
                    child: RecyclerView.ViewHolder?,
                    position: Int,
                    subposition: Int,
                ) {
                    action(position)
                }
            },
        )
    }

    /** O que a fileira de canais mostra. */
    private sealed interface RowKey {
        data object Favorites : RowKey
        data object Recents : RowKey
        class Category(val entity: CategoryEntity) : RowKey

        fun sameAs(other: RowKey): Boolean = when (this) {
            is Category -> other is Category && other.entity.id == entity.id
            else -> this == other
        }
    }

    private companion object {
        const val TAG = "DashMain"
        const val EXTRA_STREAM_URL = "stream_url"
        const val EXTRA_IMPORT_URL = "m3u_url"
        const val EXTRA_PARSE_URL = "m3u_parse_url"
        const val ID_REFRESH = -1L
        const val ID_SETTINGS = -2L
        const val ID_FAVORITES = -3L
        const val ID_RECENTS = -4L
        const val ID_PROXY = -5L
        const val CATEGORY_DEBOUNCE_MS = 200L
        const val BANNER_MS = 4_000L
        const val PLUTO_GROUP_PREFIX = "Pluto TV · "
        const val EPG_TICK_MS = 60_000L
        const val STATUS_MS = 4_000L

        /** Cartões por página da fileira de canais e quão perto do fim busca a próxima. */
        const val PAGE_SIZE = 200
        const val PREFETCH = 30

        /** Repetições de tecla que contam como "segurar" se o sistema não marcar FLAG_LONG_PRESS. */
        const val LONG_PRESS_REPEATS = 10
    }
}
