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

    // ---------- Sincronização ----------

    @Query("DELETE FROM channel_staging")
    abstract suspend fun clearStaging()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun insertStaging(items: List<ChannelStagingEntity>)

    @Query("DELETE FROM channel")
    protected abstract suspend fun deleteChannels()

    @Query(
        "INSERT INTO channel (streamId, name, categoryId, iconUrl, epgChannelId, number, position, hasArchive) " +
            "SELECT streamId, name, categoryId, iconUrl, epgChannelId, number, position, hasArchive " +
            "FROM channel_staging",
    )
    protected abstract suspend fun copyStagingToChannels()

    @Query("DELETE FROM category")
    protected abstract suspend fun deleteCategories()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract suspend fun insertCategories(items: List<CategoryEntity>)

    /** Troca categorias e canais de uma vez, numa transação curta. */
    @Transaction
    open suspend fun publishStaging(categories: List<CategoryEntity>) {
        deleteChannels()
        copyStagingToChannels()
        clearStaging()
        deleteCategories()
        insertCategories(categories)
    }

    @Transaction
    open suspend fun clearAll() {
        clearStaging()
        deleteChannels()
        deleteCategories()
    }
}
