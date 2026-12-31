package com.kairos.agent.memory

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        FactEntity::class,
        FactFtsEntity::class,
        EpisodeEntity::class,
        EpisodeFtsEntity::class,
        SkillEntity::class,
        SuggestionEntity::class,
        ProfileCardEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class KairosDatabase : RoomDatabase() {
    abstract fun memoryDao(): MemoryDao

    companion object {
        @Volatile
        private var instance: KairosDatabase? = null

        fun getInstance(context: Context): KairosDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    KairosDatabase::class.java,
                    "kairos_memory.db"
                )
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
