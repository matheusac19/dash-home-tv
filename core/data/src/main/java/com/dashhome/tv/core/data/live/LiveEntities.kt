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
 * Canal ao vivo. A URL do stream NÃO é guardada: ela contém usuário e senha
 * e é montada na hora de tocar, a partir da conta cifrada.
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
