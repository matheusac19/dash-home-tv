package com.dashhome.tv.core.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.dashhome.tv.core.data.live.CategoryEntity
import com.dashhome.tv.core.data.live.ChannelEntity
import com.dashhome.tv.core.data.live.ChannelSourceEntity
import com.dashhome.tv.core.data.live.ChannelSourceStagingEntity
import com.dashhome.tv.core.data.live.ChannelStagingEntity
import com.dashhome.tv.core.data.live.FavoriteEntity
import com.dashhome.tv.core.data.live.LiveDao
import com.dashhome.tv.core.data.live.RecentEntity

@Database(
    entities = [
        CategoryEntity::class,
        ChannelEntity::class,
        ChannelStagingEntity::class,
        ChannelSourceEntity::class,
        ChannelSourceStagingEntity::class,
        FavoriteEntity::class,
        RecentEntity::class,
    ],
    version = 4,
    exportSchema = false,
)
abstract class DashDatabase : RoomDatabase() {

    abstract fun liveDao(): LiveDao

    companion object {
        const val NAME = "dash.db"

        /**
         * v4: favoritos e recentes. A partir daqui o banco guarda dados do usuário, então mudança
         * de esquema precisa de migração de verdade (não pode mais recriar tudo).
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `favorite` " +
                        "(`channelId` INTEGER NOT NULL, `addedAt` INTEGER NOT NULL, PRIMARY KEY(`channelId`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `recent` " +
                        "(`channelId` INTEGER NOT NULL, `watchedAt` INTEGER NOT NULL, PRIMARY KEY(`channelId`))",
                )
            }
        }

        fun create(context: Context): DashDatabase =
            Room.databaseBuilder(context.applicationContext, DashDatabase::class.java, NAME)
                .addMigrations(MIGRATION_3_4)
                // v1 e v2 eram só cache da lista (sem dados do usuário): podem ser recriadas.
                .fallbackToDestructiveMigrationFrom(true, 1, 2)
                .fallbackToDestructiveMigrationOnDowngrade(true)
                .build()
    }
}
