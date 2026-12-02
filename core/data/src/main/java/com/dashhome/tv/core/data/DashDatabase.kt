package com.dashhome.tv.core.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import com.dashhome.tv.core.data.live.CategoryEntity
import com.dashhome.tv.core.data.live.ChannelEntity
import com.dashhome.tv.core.data.live.ChannelSourceEntity
import com.dashhome.tv.core.data.live.ChannelSourceStagingEntity
import com.dashhome.tv.core.data.live.ChannelStagingEntity
import com.dashhome.tv.core.data.live.LiveDao

@Database(
    entities = [
        CategoryEntity::class,
        ChannelEntity::class,
        ChannelStagingEntity::class,
        ChannelSourceEntity::class,
        ChannelSourceStagingEntity::class,
    ],
    version = 3,
    exportSchema = false,
)
abstract class DashDatabase : RoomDatabase() {

    abstract fun liveDao(): LiveDao

    companion object {
        fun create(context: Context): DashDatabase =
            Room.databaseBuilder(context.applicationContext, DashDatabase::class.java, "dash.db")
                // Antes da v1.0 o banco é só cache do servidor: em mudança de esquema, recria.
                .fallbackToDestructiveMigration(dropAllTables = true)
                .build()
    }
}
