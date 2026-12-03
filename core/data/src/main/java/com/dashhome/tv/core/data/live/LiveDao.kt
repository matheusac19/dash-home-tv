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

    // ---------- Cartões (fileira de canais) ----------

    /** Página de cartões de uma categoria, por posição (paginação por chave: rápida em qualquer ponto). */
    @Query(
        "SELECT c.streamId, c.name, c.number, c.iconUrl, c.epgChannelId, c.position, " +
            "EXISTS(SELECT 1 FROM favorite f WHERE f.channelId = c.streamId) AS favorite " +
            "FROM channel c WHERE c.categoryId = :categoryId AND c.position > :afterPosition " +
            "ORDER BY c.position LIMIT :limit",
    )
    abstract suspend fun cardPage(categoryId: String, afterPosition: Int, limit: Int): List<ChannelCard>

    /** IDs de guia (EPG) dos canais da lista: o motor só guarda programas desses canais. */
    @Query("SELECT DISTINCT epgChannelId FROM channel WHERE epgChannelId IS NOT NULL AND epgChannelId != ''")
    abstract suspend fun epgChannelIds(): List<String>

    /** Quantos canais da categoria vêm até [position] (inclusive): para a 1ª página já mostrar o canal atual. */
    @Query("SELECT COUNT(*) FROM channel WHERE categoryId = :categoryId AND position <= :position")
    abstract suspend fun countUpTo(categoryId: String, position: Int): Int

    @Query(
        "SELECT c.streamId, c.name, c.number, c.iconUrl, c.epgChannelId, c.position, 1 AS favorite " +
            "FROM channel c JOIN favorite f ON f.channelId = c.streamId ORDER BY f.addedAt LIMIT :limit",
    )
    abstract suspend fun favoriteCards(limit: Int): List<ChannelCard>

    @Query(
        "SELECT c.streamId, c.name, c.number, c.iconUrl, c.epgChannelId, c.position, " +
            "EXISTS(SELECT 1 FROM favorite f WHERE f.channelId = c.streamId) AS favorite " +
            "FROM channel c JOIN recent r ON r.channelId = c.streamId ORDER BY r.watchedAt DESC LIMIT :limit",
    )
    abstract suspend fun recentCards(limit: Int): List<ChannelCard>

    // ---------- Favoritos e recentes ----------

    /** Favoritos cujo canal está na lista atual. */
    @Query("SELECT COUNT(*) FROM favorite f JOIN channel c ON c.streamId = f.channelId")
    abstract suspend fun visibleFavoriteCount(): Int

    @Query("SELECT EXISTS(SELECT 1 FROM favorite WHERE channelId = :channelId)")
    abstract suspend fun isFavorite(channelId: Long): Boolean

    @Query("SELECT COALESCE(MAX(addedAt), 0) FROM favorite")
    abstract suspend fun lastFavoriteAddedAt(): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun insertFavorite(favorite: FavoriteEntity)

    @Query("DELETE FROM favorite WHERE channelId = :channelId")
    abstract suspend fun deleteFavorite(channelId: Long)

    @Query(
        "SELECT c.* FROM channel c JOIN favorite f ON f.channelId = c.streamId " +
            "WHERE f.addedAt > (SELECT addedAt FROM favorite WHERE channelId = :channelId) " +
            "ORDER BY f.addedAt LIMIT 1",
    )
    abstract suspend fun nextFavorite(channelId: Long): ChannelEntity?

    @Query(
        "SELECT c.* FROM channel c JOIN favorite f ON f.channelId = c.streamId " +
            "WHERE f.addedAt < (SELECT addedAt FROM favorite WHERE channelId = :channelId) " +
            "ORDER BY f.addedAt DESC LIMIT 1",
    )
    abstract suspend fun previousFavorite(channelId: Long): ChannelEntity?

    @Query("SELECT c.* FROM channel c JOIN favorite f ON f.channelId = c.streamId ORDER BY f.addedAt LIMIT 1")
    abstract suspend fun firstFavorite(): ChannelEntity?

    @Query("SELECT c.* FROM channel c JOIN favorite f ON f.channelId = c.streamId ORDER BY f.addedAt DESC LIMIT 1")
    abstract suspend fun lastFavorite(): ChannelEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract suspend fun upsertRecent(recent: RecentEntity)

    @Query(
        "DELETE FROM recent WHERE channelId NOT IN " +
            "(SELECT channelId FROM recent ORDER BY watchedAt DESC LIMIT :keep)",
    )
    protected abstract suspend fun trimRecents(keep: Int)

    /** Marca o canal como visto agora e guarda só os [keep] mais recentes. */
    @Transaction
    open suspend fun touchRecent(channelId: Long, now: Long, keep: Int) {
        upsertRecent(RecentEntity(channelId, now))
        trimRecents(keep)
    }

    @Query("DELETE FROM favorite")
    protected abstract suspend fun deleteFavorites()

    @Query("DELETE FROM recent")
    protected abstract suspend fun deleteRecents()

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

    /** "Trocar de lista": apaga a lista e também favoritos e recentes (os ids da próxima lista são outros). */
    @Transaction
    open suspend fun clearAll() {
        clearStaging()
        deleteChannels()
        deleteSources()
        deleteCategories()
        deleteFavorites()
        deleteRecents()
    }
}
