package com.dashhome.tv.core.data.live

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

@Dao
abstract class LiveDao {

    // ---------- Leitura ----------

    /** Só categorias que têm pelo menos um canal. */
    @Query(
        "SELECT * FROM category WHERE id IN (SELECT DISTINCT categoryId FROM channel) ORDER BY position",
    )
    abstract suspend fun categoriesWithChannels(): List<CategoryEntity>

    @Query("SELECT * FROM channel WHERE categoryId = :categoryId ORDER BY position LIMIT :limit")
    abstract suspend fun channelsInCategory(categoryId: String, limit: Int): List<ChannelEntity>

    @Query("SELECT * FROM channel WHERE streamId = :streamId")
    abstract suspend fun channel(streamId: Long): ChannelEntity?

    @Query("SELECT * FROM channel ORDER BY position LIMIT 1")
    abstract suspend fun firstChannel(): ChannelEntity?

    @Query(
        "SELECT * FROM channel WHERE categoryId IS :categoryId AND position > :position " +
            "ORDER BY position LIMIT 1",
    )
    abstract suspend fun nextInCategory(categoryId: String?, position: Int): ChannelEntity?

    @Query(
        "SELECT * FROM channel WHERE categoryId IS :categoryId AND position < :position " +
            "ORDER BY position DESC LIMIT 1",
    )
    abstract suspend fun previousInCategory(categoryId: String?, position: Int): ChannelEntity?

    @Query("SELECT * FROM channel WHERE categoryId IS :categoryId ORDER BY position LIMIT 1")
    abstract suspend fun firstInCategory(categoryId: String?): ChannelEntity?

    @Query("SELECT * FROM channel WHERE categoryId IS :categoryId ORDER BY position DESC LIMIT 1")
    abstract suspend fun lastInCategory(categoryId: String?): ChannelEntity?

    @Query("SELECT COUNT(*) FROM channel")
    abstract suspend fun channelCount(): Int

    /** Fontes de um canal de lista M3U, na ordem de preferência. Vazio para canais Xtream. */
    @Query("SELECT * FROM channel_source WHERE channelId = :channelId ORDER BY quality, seq")
    abstract suspend fun sources(channelId: Long): List<ChannelSourceEntity>

    // ---------- Sincronização ----------

    @Query("DELETE FROM channel_staging")
    protected abstract suspend fun clearChannelStaging()

    @Query("DELETE FROM channel_source_staging")
    protected abstract suspend fun clearSourceStaging()

    @Transaction
    open suspend fun clearStaging() {
        clearChannelStaging()
        clearSourceStaging()
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun insertStaging(items: List<ChannelStagingEntity>)

    /**
     * Lista M3U: a mesma chave de canal aparece várias vezes (FHD, HD, SD). O primeiro registro
     * fica (IGNORE) e cada URL vira uma fonte a mais. A junção acontece no SQLite, sem mapa em memória.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insertStagingIgnoring(items: List<ChannelStagingEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insertSourceStaging(items: List<ChannelSourceStagingEntity>)

    @Transaction
    open suspend fun insertM3uBatch(channels: List<ChannelStagingEntity>, sources: List<ChannelSourceStagingEntity>) {
        insertStagingIgnoring(channels)
        insertSourceStaging(sources)
    }

    @Query("DELETE FROM channel")
    protected abstract suspend fun deleteChannels()

    @Query(
        "INSERT INTO channel (streamId, name, categoryId, iconUrl, epgChannelId, number, position, hasArchive) " +
            "SELECT streamId, name, categoryId, iconUrl, epgChannelId, number, position, hasArchive " +
            "FROM channel_staging",
    )
    protected abstract suspend fun copyStagingToChannels()

    @Query("DELETE FROM channel_source")
    protected abstract suspend fun deleteSources()

    @Query(
        "INSERT INTO channel_source (channelId, url, quality, seq, headers) " +
            "SELECT channelId, url, quality, seq, headers FROM channel_source_staging",
    )
    protected abstract suspend fun copyStagingToSources()

    @Query("DELETE FROM category")
    protected abstract suspend fun deleteCategories()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract suspend fun insertCategories(items: List<CategoryEntity>)

    /** Troca categorias, canais e fontes de uma vez, numa transação curta. */
    @Transaction
    open suspend fun publishStaging(categories: List<CategoryEntity>) {
        deleteChannels()
        copyStagingToChannels()
        deleteSources()
        copyStagingToSources()
        clearStaging()
        deleteCategories()
        insertCategories(categories)
    }

    @Transaction
    open suspend fun clearAll() {
        clearStaging()
        deleteChannels()
        deleteSources()
        deleteCategories()
    }
}
