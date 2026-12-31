package com.kairos.agent.tasks

import android.content.ContentValues
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import java.util.UUID

data class StudyFlashcard(
    val id: String = UUID.randomUUID().toString(),
    val deck: String = "General",
    val front: String,
    val back: String,
    val intervalDays: Int = 0,
    val easeFactor: Float = 2.5f,
    val reps: Int = 0,
    val nextReviewAtMs: Long = 0L,
    val createdAtMs: Long = System.currentTimeMillis()
)

/**
 * Lightweight SM-2-lite spaced-repetition flashcard store backed by `flashcards` table
 * inside existing `kairos_tasks.db` (non-destructive upgrade).
 */
class FlashcardRepository(context: Context) {
    private val appCtx = context.applicationContext
    private val dbHelper get() = TaskRepository.getInstance(appCtx).databaseHelper()

    private val _cards = MutableStateFlow<List<StudyFlashcard>>(emptyList())
    val cards: StateFlow<List<StudyFlashcard>> = _cards.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        val out = mutableListOf<StudyFlashcard>()
        runCatching {
            dbHelper.readableDatabase.rawQuery(
                """
                SELECT id, deck, front, back, interval_days, ease_factor, reps, next_review_ms, created_at_ms
                FROM flashcards
                ORDER BY next_review_ms ASC, created_at_ms DESC
                """.trimIndent(),
                null
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        StudyFlashcard(
                            id = c.getString(0),
                            deck = c.getString(1),
                            front = c.getString(2),
                            back = c.getString(3),
                            intervalDays = c.getInt(4),
                            easeFactor = c.getFloat(5),
                            reps = c.getInt(6),
                            nextReviewAtMs = c.getLong(7),
                            createdAtMs = c.getLong(8)
                        )
                    )
                }
            }
        }
        _cards.value = out
    }

    fun dueCards(nowMs: Long = System.currentTimeMillis()): List<StudyFlashcard> =
        _cards.value.filter { it.nextReviewAtMs <= nowMs }

    fun addCard(front: String, back: String, deck: String = "General", nowMs: Long = System.currentTimeMillis()): StudyFlashcard? {
        val f = front.trim().take(400)
        val b = back.trim().take(800)
        if (f.isEmpty() || b.isEmpty()) return null
        val card = StudyFlashcard(deck = deck.trim().ifBlank { "General" }.take(60), front = f, back = b, createdAtMs = nowMs)
        val cv = ContentValues().apply {
            put("id", card.id)
            put("deck", card.deck)
            put("front", card.front)
            put("back", card.back)
            put("interval_days", 0)
            put("ease_factor", 2.5f)
            put("reps", 0)
            put("next_review_ms", 0L)
            put("created_at_ms", card.createdAtMs)
        }
        dbHelper.writableDatabase.insert("flashcards", null, cv)
        refresh()
        return card
    }

    fun deleteCard(cardId: String) {
        dbHelper.writableDatabase.delete("flashcards", "id = ?", arrayOf(cardId))
        refresh()
    }

    /**
     * SM-2-lite scheduler:
     * - quality 0 = Again (review in 10 minutes, reset reps)
     * - quality 1 = Good (1d -> 3d -> interval * ease)
     * - quality 2 = Easy (4d -> interval * ease * 1.3)
     */
    fun reviewCard(cardId: String, quality: Int, nowMs: Long = System.currentTimeMillis()): StudyFlashcard? {
        val cur = _cards.value.firstOrNull { it.id == cardId } ?: return null
        val iDays: Int
        val iEase: Float
        val iReps: Int
        val iNextMs: Long
        when {
            quality <= 0 -> {
                iDays = 0
                iEase = (cur.easeFactor - 0.2f).coerceAtLeast(1.3f)
                iReps = 0
                iNextMs = nowMs + 10 * 60_000L
            }
            quality == 1 -> {
                iDays = when (cur.reps) {
                    0 -> 1
                    1 -> 3
                    else -> (cur.intervalDays * cur.easeFactor).toInt().coerceAtLeast(4)
                }
                iEase = cur.easeFactor
                iReps = cur.reps + 1
                iNextMs = nowMs + iDays * 86_400_000L
            }
            else -> {
                iEase = (cur.easeFactor + 0.15f).coerceAtMost(3.2f)
                iDays = when (cur.reps) {
                    0 -> 4
                    else -> (cur.intervalDays * iEase * 1.3f).toInt().coerceAtLeast(6)
                }
                iReps = cur.reps + 1
                iNextMs = nowMs + iDays * 86_400_000L
            }
        }
        val cv = ContentValues().apply {
            put("interval_days", iDays)
            put("ease_factor", iEase)
            put("reps", iReps)
            put("next_review_ms", iNextMs)
        }
        dbHelper.writableDatabase.update("flashcards", cv, "id = ?", arrayOf(cardId))
        refresh()
        return _cards.value.firstOrNull { it.id == cardId }
    }

    /** Parses AI-generated JSON flashcards `[{"front":"...","back":"..."}]` safely. */
    fun importFromAiJson(raw: String, deck: String): Int {
        val start = raw.indexOf('[')
        val end = raw.lastIndexOf(']')
        if (start < 0 || end <= start) return 0
        val arr = runCatching { JSONArray(raw.substring(start, end + 1)) }.getOrNull() ?: return 0
        var added = 0
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val f = obj.optString("front").ifBlank { obj.optString("q") }
            val b = obj.optString("back").ifBlank { obj.optString("a") }
            if (addCard(f, b, deck) != null) added++
        }
        return added
    }

    companion object {
        @Volatile private var instance: FlashcardRepository? = null

        fun getInstance(context: Context): FlashcardRepository =
            instance ?: synchronized(this) {
                instance ?: FlashcardRepository(context.applicationContext).also { instance = it }
            }
    }
}
