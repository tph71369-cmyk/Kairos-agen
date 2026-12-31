package com.kairos.agent.memory

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Fts4
import androidx.room.PrimaryKey

object MemoryCategories {
    const val PROFILE = "profile"
    const val PEOPLE = "people"
    const val PREFERENCES = "preferences"
    const val PLACES = "places"
    const val DEVICES = "devices"
    const val ROUTINES = "routines"
    const val WORK = "work"
    const val NOTES = "notes"

    val ALL = listOf(PROFILE, PEOPLE, PREFERENCES, PLACES, DEVICES, ROUTINES, WORK, NOTES)
}

@Entity(tableName = "facts")
data class FactEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val key: String,
    val value: String,
    val category: String = MemoryCategories.NOTES,
    val confidence: Float = 0.85f,
    val source: String = "user",
    val createdAt: Long = System.currentTimeMillis(),
    val lastUsedAt: Long = System.currentTimeMillis(),
    val useCount: Int = 0,
    val pinned: Boolean = false,
    val expiresAt: Long? = null,
    val embeddingJson: String? = null
)

@Fts4(contentEntity = FactEntity::class)
@Entity(tableName = "facts_fts")
data class FactFtsEntity(
    val key: String,
    val value: String,
    val category: String
)

@Entity(tableName = "episodes")
data class EpisodeEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val time: Long = System.currentTimeMillis(),
    val userRequest: String,
    val plan: String = "",
    val toolsUsed: String = "",
    val outcome: String = "ok",
    val durationMs: Long = 0L,
    val appPackage: String? = null,
    val summary: String = ""
)

@Fts4(contentEntity = EpisodeEntity::class)
@Entity(tableName = "episodes_fts")
data class EpisodeFtsEntity(
    val userRequest: String,
    val toolsUsed: String,
    val summary: String
)

@Entity(tableName = "skills")
data class SkillEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val appPackage: String,
    val intentKey: String,
    val stepsJson: String,
    val verificationSteps: String = "",
    val successCount: Int = 0,
    val failureCount: Int = 0,
    val lastUsedAt: Long = System.currentTimeMillis(),
    val enabled: Boolean = true
) {
    val successRate: Float
        get() {
            val total = successCount + failureCount
            return if (total == 0) 0f else successCount.toFloat() / total.toFloat()
        }
}

@Entity(tableName = "suggestions")
data class SuggestionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val key: String,
    val value: String,
    val category: String = MemoryCategories.NOTES,
    val confidence: Float = 0.6f,
    val reason: String = "Auto-extracted",
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "profile_card")
data class ProfileCardEntity(
    @PrimaryKey val id: Int = 1,
    @ColumnInfo(name = "summary_text") val summaryText: String,
    @ColumnInfo(name = "updated_at") val updatedAt: Long = System.currentTimeMillis()
)
