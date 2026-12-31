package com.kairos.agent.memory

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface MemoryDao {

    // --- Facts ---
    @Query("SELECT * FROM facts ORDER BY pinned DESC, lastUsedAt DESC")
    fun observeAllFacts(): Flow<List<FactEntity>>

    @Query("SELECT * FROM facts WHERE category = :category ORDER BY pinned DESC, lastUsedAt DESC")
    fun observeFactsByCategory(category: String): Flow<List<FactEntity>>

    @Query("SELECT * FROM facts ORDER BY pinned DESC, lastUsedAt DESC")
    suspend fun getAllFacts(): List<FactEntity>

    @Query("""
        SELECT facts.* FROM facts
        JOIN facts_fts ON facts.id = facts_fts.rowid
        WHERE facts_fts MATCH :ftsQuery
        ORDER BY facts.pinned DESC, facts.useCount DESC, facts.lastUsedAt DESC
        LIMIT :limit
    """)
    suspend fun searchFactsFts(ftsQuery: String, limit: Int = 20): List<FactEntity>

    @Query("""
        SELECT * FROM facts
        WHERE LOWER(key) LIKE '%' || LOWER(:query) || '%'
           OR LOWER(value) LIKE '%' || LOWER(:query) || '%'
           OR LOWER(category) LIKE '%' || LOWER(:query) || '%'
        ORDER BY pinned DESC, useCount DESC, lastUsedAt DESC
        LIMIT :limit
    """)
    suspend fun searchFactsLike(query: String, limit: Int = 20): List<FactEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertFact(fact: FactEntity): Long

    @Update
    suspend fun updateFact(fact: FactEntity)

    @Delete
    suspend fun deleteFact(fact: FactEntity)

    @Query("DELETE FROM facts WHERE id = :id")
    suspend fun deleteFactById(id: Long)

    @Query("DELETE FROM facts")
    suspend fun deleteAllFacts()

    // --- Episodes ---
    @Query("SELECT * FROM episodes ORDER BY time DESC LIMIT 100")
    fun observeRecentEpisodes(): Flow<List<EpisodeEntity>>

    @Query("SELECT * FROM episodes ORDER BY time DESC")
    suspend fun getAllEpisodes(): List<EpisodeEntity>

    @Query("""
        SELECT episodes.* FROM episodes
        JOIN episodes_fts ON episodes.id = episodes_fts.rowid
        WHERE episodes_fts MATCH :ftsQuery
        ORDER BY episodes.time DESC
        LIMIT :limit
    """)
    suspend fun searchEpisodesFts(ftsQuery: String, limit: Int = 10): List<EpisodeEntity>

    @Query("""
        SELECT * FROM episodes
        WHERE LOWER(userRequest) LIKE '%' || LOWER(:query) || '%'
           OR LOWER(summary) LIKE '%' || LOWER(:query) || '%'
           OR LOWER(toolsUsed) LIKE '%' || LOWER(:query) || '%'
        ORDER BY time DESC
        LIMIT :limit
    """)
    suspend fun searchEpisodesLike(query: String, limit: Int = 10): List<EpisodeEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEpisode(episode: EpisodeEntity): Long

    @Query("DELETE FROM episodes WHERE id = :id")
    suspend fun deleteEpisodeById(id: Long)

    @Query("DELETE FROM episodes")
    suspend fun deleteAllEpisodes()

    // --- Skills ---
    @Query("SELECT * FROM skills ORDER BY enabled DESC, successCount DESC, lastUsedAt DESC")
    fun observeSkills(): Flow<List<SkillEntity>>

    @Query("SELECT * FROM skills ORDER BY lastUsedAt DESC")
    suspend fun getAllSkills(): List<SkillEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSkill(skill: SkillEntity): Long

    @Update
    suspend fun updateSkill(skill: SkillEntity)

    @Query("DELETE FROM skills WHERE id = :id")
    suspend fun deleteSkillById(id: Long)

    @Query("DELETE FROM skills")
    suspend fun deleteAllSkills()

    // --- Suggestions ---
    @Query("SELECT * FROM suggestions ORDER BY createdAt DESC")
    fun observeSuggestions(): Flow<List<SuggestionEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSuggestion(suggestion: SuggestionEntity): Long

    @Query("DELETE FROM suggestions WHERE id = :id")
    suspend fun deleteSuggestionById(id: Long)

    @Query("DELETE FROM suggestions")
    suspend fun deleteAllSuggestions()

    // --- Profile Card ---
    @Query("SELECT * FROM profile_card WHERE id = 1")
    fun observeProfileCard(): Flow<ProfileCardEntity?>

    @Query("SELECT * FROM profile_card WHERE id = 1")
    suspend fun getProfileCard(): ProfileCardEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveProfileCard(card: ProfileCardEntity)
}
