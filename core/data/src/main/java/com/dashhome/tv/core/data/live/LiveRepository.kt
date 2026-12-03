package com.dashhome.tv.core.data.live

import com.dashhome.tv.core.engine.NativeEngine
import com.dashhome.tv.core.sources.m3u.ChannelNames
import com.dashhome.tv.core.sources.m3u.M3uClient
import com.dashhome.tv.core.sources.m3u.M3uEntry
import com.dashhome.tv.core.sources.m3u.M3uException
import com.dashhome.tv.core.sources.m3u.StreamHeaders
import okio.BufferedSource
import com.dashhome.tv.core.sources.xtream.XtreamAccount
import com.dashhome.tv.core.sources.xtream.XtreamClient

/**
 * Canais ao vivo: sincroniza do Xtream ou de uma lista M3U para o banco local e responde à UI.
 * A UI só lê do banco; a rede entra apenas em [sync] e [syncM3u].
 */
class LiveRepository(
    private val dao: LiveDao,
    private val client: XtreamClient,
    private val m3u: M3uClient,
) {

    data class SyncResult(val categories: Int, val channels: Int)

    sealed interface M3uSyncResult {
        /** A lista não mudou desde a última importação; nada foi alterado. */
        data object NotModified : M3uSyncResult

        data class Done(
            /** Canais depois de juntar as versões (FHD/HD/SD) do mesmo canal. */
            val channels: Int,
            /** Entradas de filme/série ignoradas por enquanto. */
            val vodSkipped: Int,
            val epgUrl: String?,
            val validators: M3uClient.Validators,
        ) : M3uSyncResult
    }

    /**
     * Baixa categorias e canais. Os canais chegam em streaming e vão em lotes para a tabela
     * temporária; a lista visível só é trocada no fim, de uma vez.
     *
     * @param onProgress chamado a cada lote com o total de canais lidos até agora
     *   (na thread de IO: quem atualiza a UI deve trocar de thread).
     * @throws com.dashhome.tv.core.sources.xtream.XtreamException em falha de rede/servidor.
     */
    suspend fun sync(account: XtreamAccount, onProgress: (Int) -> Unit = {}): SyncResult {
        val categories = client.liveCategories(account)
        val knownIds = categories.mapTo(HashSet()) { it.id }

        dao.clearStaging()
        var position = 0
        var uncategorized = false
        val total = client.streamLiveStreams(account) { batch ->
            val rows = batch.map { stream ->
                val categoryId = stream.categoryId?.takeIf { it in knownIds }
                    ?: UNCATEGORIZED_ID.also { uncategorized = true }
                ChannelStagingEntity(
                    streamId = stream.streamId,
                    name = stream.name,
                    categoryId = categoryId,
                    iconUrl = stream.iconUrl,
                    epgChannelId = stream.epgChannelId,
                    number = stream.number,
                    position = position++,
                    hasArchive = stream.hasArchive,
                )
            }
            dao.insertStaging(rows)
            onProgress(position)
        }

        val categoryRows = categories.mapIndexed { index, c -> CategoryEntity(c.id, c.name, index) }
            .let { if (uncategorized) it + CategoryEntity(UNCATEGORIZED_ID, "Outros", Int.MAX_VALUE) else it }
        dao.publishStaging(categoryRows)
        return SyncResult(categories = categoryRows.size, channels = total)
    }

    /**
     * Importa uma lista M3U. As versões do mesmo canal no mesmo grupo ("ESPN FHD", "ESPN HD")
     * viram um canal com várias fontes; a junção é feita pelo SQLite (id estável + INSERT OR IGNORE).
     *
     * @param validators da última importação, para o servidor responder 304 se nada mudou.
     * @throws M3uException com mensagem para o usuário.
     */
    suspend fun syncM3u(
        url: String,
        validators: M3uClient.Validators?,
        onProgress: (Int) -> Unit = {},
        onPhase: (String) -> Unit = {},
    ): M3uSyncResult = importM3u(onProgress, onPhase) { onBatch ->
        m3u.stream(url, validators, onBatch = onBatch)
    }

    /**
     * Importa uma lista M3U que já está no aparelho (arquivo escolhido pelo usuário).
     * Quem chama fecha [source].
     * @throws M3uException com mensagem para o usuário.
     */
    suspend fun syncM3uFile(
        source: BufferedSource,
        onProgress: (Int) -> Unit = {},
        onPhase: (String) -> Unit = {},
    ): M3uSyncResult =
        importM3u(onProgress, onPhase) { onBatch -> m3u.streamFrom(source, onBatch = onBatch) }

    /**
     * @param onPhase só para diagnóstico: avisa a etapa atual ("ler" = baixar, ler e gravar na
     *   tabela temporária; "trocar" = publicar a lista nova; "fim").
     */
    private suspend fun importM3u(
        onProgress: (Int) -> Unit,
        onPhase: (String) -> Unit,
        fetch: suspend (onBatch: suspend (List<M3uEntry>) -> Unit) -> M3uClient.Result,
    ): M3uSyncResult {
        onPhase(PHASE_READ)
        dao.clearStaging()
        // Só os nomes dos grupos ficam em memória (poucas centenas), na ordem em que aparecem.
        val groups = LinkedHashSet<String>()
        var uncategorized = false
        var read = 0
        var lastGcAt = 0

        val result = try {
            fetch { batch ->
                val channels = ArrayList<ChannelStagingEntity>(batch.size)
                val sources = ArrayList<ChannelSourceStagingEntity>(batch.size)
                for (entry in batch) {
                    val group = entry.group
                    if (group != null) groups += group else uncategorized = true
                    val categoryId = group ?: UNCATEGORIZED_ID
                    val decodedName = NativeEngine.decodeHtmlEntities(entry.name)
                    val name = ChannelNames.parse(decodedName)
                    val id = ChannelNames.stableId(categoryId, name.key)
                    val epgId = entry.tvgId ?: NativeEngine.matchBrEpgId(name.displayName)
                    channels += ChannelStagingEntity(
                        streamId = id,
                        name = name.displayName,
                        categoryId = categoryId,
                        iconUrl = entry.logo,
                        epgChannelId = epgId,
                        number = entry.number,
                        position = read,
                        hasArchive = false,
                    )
                    sources += ChannelSourceStagingEntity(
                        channelId = id,
                        url = entry.url,
                        quality = name.quality,
                        seq = read,
                        headers = StreamHeaders.encode(entry.headers),
                    )
                    read++
                }
                dao.insertM3uBatch(channels, sources)
                onProgress(read)
                // Com o app recém-aberto, a coleta de lixo não acompanha a importação: Java e
                // nativo cresceram até ~430 MB numa lista de 30 mil entradas, contra ~110 MB com o
                // app já aberto. Pedir a coleta a cada GC_EVERY_ENTRIES mantém o pico perto disso.
                if (read - lastGcAt >= GC_EVERY_ENTRIES) {
                    lastGcAt = read
                    Runtime.getRuntime().gc()
                }
            }
        } catch (e: Exception) {
            dao.clearStaging()
            throw e
        }

        when (result) {
            M3uClient.Result.NotModified -> {
                dao.clearStaging()
                return M3uSyncResult.NotModified
            }
            is M3uClient.Result.Done -> {
                if (result.live == 0) {
                    dao.clearStaging()
                    throw M3uException(
                        if (result.vod > 0) {
                            "A lista só tem filmes e séries (${result.vod} itens). " +
                                "O catálogo de filmes chega numa próxima fase."
                        } else {
                            "A lista não tem nenhum canal compatível."
                        },
                    )
                }
                val categoryRows = groups.mapIndexed { index, name -> CategoryEntity(name, name, index) }
                    .let { if (uncategorized) it + CategoryEntity(UNCATEGORIZED_ID, "Outros", Int.MAX_VALUE) else it }
                onPhase(PHASE_PUBLISH)
                dao.publishStaging(categoryRows)
                onPhase(PHASE_DONE)
                return M3uSyncResult.Done(
                    channels = dao.channelCount(),
                    vodSkipped = result.vod,
                    epgUrl = result.epgUrl,
                    validators = result.validators,
                )
            }
        }
    }

    /** Fonte de um canal de lista M3U: URL e cabeçalhos HTTP (podem ter token: nunca em log). */
    class ChannelSource(val url: String, val headers: Map<String, String>) {
        override fun toString(): String = "ChannelSource(***)"
    }

    /** Fontes de um canal de lista M3U, na ordem de preferência (FHD, HD, SD, H.265, 4K). */
    suspend fun sources(channelId: Long): List<ChannelSource> =
        dao.sources(channelId).map { ChannelSource(it.url, StreamHeaders.decodeStored(it.headers)) }

    suspend fun categories(): List<CategoryEntity> = dao.categoriesWithChannels()

    /** Página de cartões de uma categoria: os canais depois de [afterPosition], em ordem. */
    suspend fun cardPage(categoryId: String, afterPosition: Int, limit: Int): List<ChannelCard> =
        dao.cardPage(categoryId, afterPosition, limit)

    /** Quantos canais da categoria vêm até [position], inclusive. */
    suspend fun countUpTo(categoryId: String, position: Int): Int = dao.countUpTo(categoryId, position)

    suspend fun favoriteCards(): List<ChannelCard> = dao.favoriteCards(MAX_FAVORITES)

    suspend fun epgChannelIds(): List<String> = dao.epgChannelIds()

    suspend fun recentCards(): List<ChannelCard> = dao.recentCards(MAX_RECENTS)

    /** Há favorito com canal na lista atual? (A categoria "Favoritos" só aparece nesse caso.) */
    suspend fun hasFavorites(): Boolean = dao.visibleFavoriteCount() > 0

    suspend fun isFavorite(channelId: Long): Boolean = dao.isFavorite(channelId)

    /** Marca ou desmarca o favorito. @return true se o canal ficou favorito. */
    suspend fun toggleFavorite(channelId: Long, now: Long = System.currentTimeMillis()): Boolean =
        if (dao.isFavorite(channelId)) {
            dao.deleteFavorite(channelId)
            false
        } else {
            // addedAt único e crescente: é a ordem da categoria e da troca de canal entre favoritos.
            dao.insertFavorite(FavoriteEntity(channelId, maxOf(now, dao.lastFavoriteAddedAt() + 1)))
            true
        }

    /** Canal tocado agora: vai para o topo dos recentes (guarda só os [MAX_RECENTS] últimos). */
    suspend fun markWatched(channelId: Long, now: Long = System.currentTimeMillis()) =
        dao.touchRecent(channelId, now, MAX_RECENTS)

    /** Próximo favorito; no fim (ou se o atual deixou de ser favorito), volta ao primeiro. */
    suspend fun nextFavorite(current: ChannelEntity): ChannelEntity? =
        dao.nextFavorite(current.streamId) ?: dao.firstFavorite()

    /** Favorito anterior; no começo (ou se o atual deixou de ser favorito), vai ao último. */
    suspend fun previousFavorite(current: ChannelEntity): ChannelEntity? =
        dao.previousFavorite(current.streamId) ?: dao.lastFavorite()

    suspend fun channel(streamId: Long): ChannelEntity? = dao.channel(streamId)

    suspend fun firstChannel(): ChannelEntity? = dao.firstChannel()

    suspend fun hasChannels(): Boolean = dao.channelCount() > 0

    suspend fun channelCount(): Int = dao.channelCount()

    /** Próximo canal da mesma categoria; no fim, volta ao primeiro. */
    suspend fun next(current: ChannelEntity): ChannelEntity? =
        dao.nextInCategory(current.categoryId, current.position)
            ?: dao.firstInCategory(current.categoryId)

    /** Canal anterior da mesma categoria; no começo, vai para o último. */
    suspend fun previous(current: ChannelEntity): ChannelEntity? =
        dao.previousInCategory(current.categoryId, current.position)
            ?: dao.lastInCategory(current.categoryId)

    suspend fun clear() = dao.clearAll()

    companion object {
        const val UNCATEGORIZED_ID = "__outros__"
        const val MAX_RECENTS = 20
        const val MAX_FAVORITES = 1000
        const val PHASE_READ = "ler"
        const val PHASE_PUBLISH = "trocar"
        const val PHASE_DONE = "fim"

        /** Entradas gravadas entre uma coleta de lixo pedida e outra (ver importM3u). */
        const val GC_EVERY_ENTRIES = 4_000
    }
}
