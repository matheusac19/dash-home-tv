package com.dashhome.tv.core.data.live

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Dados do usuário (não vêm da lista). Sobrevivem a "Atualizar lista": o id do canal é estável
 * (Xtream: id do servidor; M3U: hash de grupo + nome). Um favorito cujo canal sumiu da lista
 * fica guardado e volta a aparecer se o canal voltar. "Trocar de lista" apaga tudo.
 */
@Entity(tableName = "favorite")
data class FavoriteEntity(
    @PrimaryKey val channelId: Long,
    val addedAt: Long,
)

@Entity(tableName = "recent")
data class RecentEntity(
    @PrimaryKey val channelId: Long,
    val watchedAt: Long,
)

/** O que um cartão de canal precisa (sem carregar o registro inteiro). */
data class ChannelCard(
    val streamId: Long,
    val name: String,
    val number: Int?,
    val iconUrl: String?,
    /** ID do canal no guia (tvg-id / epg_channel_id), para "Agora / A seguir". */
    val epgChannelId: String?,
    val position: Int,
    @ColumnInfo(name = "favorite") val favorite: Boolean,
)
