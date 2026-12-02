package com.dashhome.tv.core.data.live

import com.dashhome.tv.core.sources.xtream.XtreamAccount
import com.dashhome.tv.core.sources.xtream.XtreamClient

/**
 * Canais ao vivo: sincroniza do Xtream para o banco local e responde à UI.
 * A UI só lê do banco; a rede entra apenas em [sync].
 */
class LiveRepository(
    private val dao: LiveDao,
    private val client: XtreamClient,
) {

    data class SyncResult(val categories: Int, val channels: Int)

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

    suspend fun categories(): List<CategoryEntity> = dao.categoriesWithChannels()

    /** Canais de uma categoria. Limitado: a Fase 2 troca por paginação. */
    suspend fun channels(categoryId: String): List<ChannelEntity> =
        dao.channelsInCategory(categoryId, MAX_CHANNELS_PER_ROW)

    suspend fun channel(streamId: Long): ChannelEntity? = dao.channel(streamId)

    suspend fun firstChannel(): ChannelEntity? = dao.firstChannel()

    suspend fun hasChannels(): Boolean = dao.channelCount() > 0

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
        const val MAX_CHANNELS_PER_ROW = 2000
    }
}
