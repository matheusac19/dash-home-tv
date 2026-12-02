package com.dashhome.tv.core.data.live

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "category")
data class CategoryEntity(
    @PrimaryKey val id: String,
    val name: String,
    /** Ordem em que o servidor devolveu. */
    val position: Int,
)

/**
 * Canal ao vivo.
 * - Xtream: a URL NÃO é guardada; ela contém usuário e senha e é montada na hora de tocar.
 * - Lista M3U: as URLs ficam em [ChannelSourceEntity] (não há como remontá-las).
 */
@Entity(
    tableName = "channel",
    indices = [Index(value = ["categoryId", "position"])],
)
data class ChannelEntity(
    @PrimaryKey val streamId: Long,
    val name: String,
    val categoryId: String?,
    val iconUrl: String?,
    val epgChannelId: String?,
    val number: Int?,
    val position: Int,
    val hasArchive: Boolean,
)

/**
 * Tabela temporária da sincronização: a lista nova é gravada aqui em lotes e só
 * substitui `channel` numa transação curta no fim. A UI nunca vê a lista pela metade.
 */
@Entity(tableName = "channel_staging")
data class ChannelStagingEntity(
    @PrimaryKey val streamId: Long,
    val name: String,
    val categoryId: String?,
    val iconUrl: String?,
    val epgChannelId: String?,
    val number: Int?,
    val position: Int,
    val hasArchive: Boolean,
)

/**
 * Fonte de um canal vindo de lista M3U. Um canal pode ter várias (FHD, HD, SD...):
 * o player tenta na ordem de [quality] e depois de [seq] (ordem na lista).
 *
 * A URL fica no banco privado do app (sem backup, ver data_extraction_rules) e nunca vai para log.
 */
@Entity(tableName = "channel_source", primaryKeys = ["channelId", "url"])
data class ChannelSourceEntity(
    val channelId: Long,
    val url: String,
    val quality: Int,
    val seq: Int,
    /** Cabeçalhos HTTP do canal (User-Agent, Referer...) em `StreamHeaders.encode`. Podem ter token. */
    val headers: String? = null,
)

@Entity(tableName = "channel_source_staging", primaryKeys = ["channelId", "url"])
data class ChannelSourceStagingEntity(
    val channelId: Long,
    val url: String,
    val quality: Int,
    val seq: Int,
    val headers: String? = null,
)
