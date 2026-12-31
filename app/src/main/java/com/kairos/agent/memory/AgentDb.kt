package com.kairos.agent.memory

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.kairos.agent.core.DebugLog
import java.util.Locale
import java.util.concurrent.Executors

data class AgentRunRecord(
    val id: Long,
    val tsMs: Long,
    val userQuery: String,
    val selectedTool: String,
    val technique: String,
    val status: String,
    val latencyMs: Long,
    val detail: String
)

data class AgentFeedbackRecord(
    val id: Long,
    val runId: Long,
    val rating: String,
    val note: String,
    val tsMs: Long
)

data class WikiIndexEntry(
    val slug: String,
    val title: String,
    val keywords: String,
    val updatedMs: Long,
    val score: Int = 0
)

/**
 * Lightweight local SQLite WAL store mirroring kairos-agent's `runs` and `feedback` tables,
 * plus a lexical `wiki_index` table for flat-RAM markdown retrieval.
 */
class AgentDb(
    context: Context,
    dbName: String = DB_NAME
) : SQLiteOpenHelper(context.applicationContext, dbName, null, DB_VERSION) {

    private val writerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "kairos-agent-db").apply { isDaemon = true }
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        db.enableWriteAheadLogging()
        runCatching {
            db.rawQuery("PRAGMA busy_timeout = $BUSY_TIMEOUT_MS", null).use { it.moveToFirst() }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS runs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ts_ms INTEGER NOT NULL,
                user_query TEXT NOT NULL,
                selected_tool TEXT NOT NULL,
                technique TEXT NOT NULL,
                status TEXT NOT NULL,
                latency_ms INTEGER NOT NULL,
                detail TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_runs_ts ON runs(ts_ms DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_runs_query_status ON runs(user_query, status, ts_ms DESC)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS feedback (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                run_id INTEGER NOT NULL,
                rating TEXT NOT NULL,
                note TEXT NOT NULL,
                ts_ms INTEGER NOT NULL,
                FOREIGN KEY(run_id) REFERENCES runs(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_feedback_run ON feedback(run_id)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS wiki_index (
                slug TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                keywords TEXT NOT NULL,
                updated_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    fun isWalEnabled(): Boolean = runCatching {
        readableDatabase.isWriteAheadLoggingEnabled ||
            readableDatabase.rawQuery("PRAGMA journal_mode", null).use { c ->
                c.moveToFirst() && c.getString(0).equals("wal", ignoreCase = true)
            }
    }.getOrDefault(false)

    fun recordRunAsync(
        userQuery: String,
        selectedTool: String,
        technique: String,
        status: String,
        latencyMs: Long,
        detail: String,
        tsMs: Long = System.currentTimeMillis()
    ) {
        writerExecutor.execute {
            runCatching {
                recordRun(userQuery, selectedTool, technique, status, latencyMs, detail, tsMs)
            }.onFailure { err ->
                DebugLog.warn("AgentDb", "recordRunAsync failed: ${err.message}")
            }
        }
    }

    fun recordRun(
        userQuery: String,
        selectedTool: String,
        technique: String,
        status: String,
        latencyMs: Long,
        detail: String,
        tsMs: Long = System.currentTimeMillis()
    ): Long {
        val safeStatus = when (status.lowercase(Locale.US)) {
            "ok", "err", "dry" -> status.lowercase(Locale.US)
            else -> "ok"
        }
        val safeTech = when (technique) {
            "RAG", "ReAct", "Reflexion" -> technique
            else -> "ReAct"
        }
        val values = ContentValues().apply {
            put("ts_ms", tsMs)
            put("user_query", userQuery.trim().take(512))
            put("selected_tool", selectedTool.trim().take(128))
            put("technique", safeTech)
            put("status", safeStatus)
            put("latency_ms", latencyMs.coerceAtLeast(0L))
            put("detail", detail.trim().take(600))
        }
        return writableDatabase.insert("runs", null, values)
    }

    fun recordFeedbackAsync(
        runId: Long,
        rating: String,
        note: String = "",
        tsMs: Long = System.currentTimeMillis()
    ) {
        writerExecutor.execute {
            runCatching {
                recordFeedback(runId, rating, note, tsMs)
            }.onFailure { err ->
                DebugLog.warn("AgentDb", "recordFeedbackAsync failed: ${err.message}")
            }
        }
    }

    fun recordFeedback(
        runId: Long,
        rating: String,
        note: String = "",
        tsMs: Long = System.currentTimeMillis()
    ): Long {
        val safeRating = if (rating.lowercase(Locale.US) == "down") "down" else "up"
        val values = ContentValues().apply {
            put("run_id", runId)
            put("rating", safeRating)
            put("note", note.trim().take(400))
            put("ts_ms", tsMs)
        }
        return writableDatabase.insert("feedback", null, values)
    }

    fun getRecentRuns(limit: Int = 20): List<AgentRunRecord> {
        val out = mutableListOf<AgentRunRecord>()
        readableDatabase.rawQuery(
            "SELECT id, ts_ms, user_query, selected_tool, technique, status, latency_ms, detail " +
                "FROM runs ORDER BY ts_ms DESC, id DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, 200).toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    AgentRunRecord(
                        id = c.getLong(0),
                        tsMs = c.getLong(1),
                        userQuery = c.getString(2),
                        selectedTool = c.getString(3),
                        technique = c.getString(4),
                        status = c.getString(5),
                        latencyMs = c.getLong(6),
                        detail = c.getString(7)
                    )
                )
            }
        }
        return out
    }

    /**
     * Returns the most recent `err` run matching the query (case-insensitive trimmed exact match)
     * only if no newer `ok` run succeeded after it. Used to gate single-shot Reflexion retries.
     */
    fun getLastErrorForQuery(userQuery: String): AgentRunRecord? {
        val target = userQuery.trim().lowercase(Locale.US)
        if (target.isBlank()) return null
        readableDatabase.rawQuery(
            "SELECT id, ts_ms, user_query, selected_tool, technique, status, latency_ms, detail " +
                "FROM runs WHERE LOWER(TRIM(user_query)) = ? AND status IN ('ok', 'err') " +
                "ORDER BY ts_ms DESC, id DESC LIMIT 1",
            arrayOf(target)
        ).use { c ->
            if (!c.moveToFirst()) return null
            val status = c.getString(5)
            if (status != "err") return null
            return AgentRunRecord(
                id = c.getLong(0),
                tsMs = c.getLong(1),
                userQuery = c.getString(2),
                selectedTool = c.getString(3),
                technique = c.getString(4),
                status = status,
                latencyMs = c.getLong(6),
                detail = c.getString(7)
            )
        }
    }

    fun getFeedbackForRun(runId: Long): List<AgentFeedbackRecord> {
        val out = mutableListOf<AgentFeedbackRecord>()
        readableDatabase.rawQuery(
            "SELECT id, run_id, rating, note, ts_ms FROM feedback WHERE run_id = ? ORDER BY ts_ms DESC, id DESC",
            arrayOf(runId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    AgentFeedbackRecord(
                        id = c.getLong(0),
                        runId = c.getLong(1),
                        rating = c.getString(2),
                        note = c.getString(3),
                        tsMs = c.getLong(4)
                    )
                )
            }
        }
        return out
    }

    fun getRunCount(): Int = runCatching {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM runs", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
    }.getOrDefault(0)

    fun upsertWikiIndex(slug: String, title: String, keywords: String, updatedMs: Long = System.currentTimeMillis()) {
        val values = ContentValues().apply {
            put("slug", slug.trim())
            put("title", title.trim().take(160))
            put("keywords", keywords.trim().lowercase(Locale.US).take(500))
            put("updated_ms", updatedMs)
        }
        writableDatabase.insertWithOnConflict("wiki_index", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getWikiIndexCount(): Int = runCatching {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM wiki_index", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
    }.getOrDefault(0)

    /** Strictly lexical SQLite keyword scoring against `slug`, `title`, and `keywords` (no embeddings). */
    fun searchWikiIndex(query: String, limit: Int = 2): List<WikiIndexEntry> {
        val tokens = tokenize(query)
        if (tokens.isEmpty()) return emptyList()

        val whereClause = tokens.joinToString(" OR ") {
            "(LOWER(slug) LIKE ? OR LOWER(title) LIKE ? OR LOWER(keywords) LIKE ?)"
        }
        val args = ArrayList<String>(tokens.size * 3)
        tokens.forEach { t ->
            val like = "%$t%"
            args.add(like)
            args.add(like)
            args.add(like)
        }

        val candidates = mutableListOf<WikiIndexEntry>()
        readableDatabase.rawQuery(
            "SELECT slug, title, keywords, updated_ms FROM wiki_index WHERE $whereClause LIMIT 32",
            args.toTypedArray()
        ).use { c ->
            while (c.moveToNext()) {
                val slug = c.getString(0)
                val title = c.getString(1)
                val keywords = c.getString(2)
                val updated = c.getLong(3)
                val slugLow = slug.lowercase(Locale.US)
                val titleLow = title.lowercase(Locale.US)
                val kwLow = keywords.lowercase(Locale.US)
                var score = 0
                for (tok in tokens) {
                    if (tok in titleLow) score += 3
                    if (tok in kwLow) score += 2
                    if (tok in slugLow) score += 2
                }
                if (score > 0) {
                    candidates.add(WikiIndexEntry(slug, title, keywords, updated, score))
                }
            }
        }
        return candidates
            .sortedWith(compareByDescending<WikiIndexEntry> { it.score }.thenByDescending { it.updatedMs })
            .take(limit.coerceIn(1, 5))
    }

    internal fun flushWriterForTest() {
        writerExecutor.submit {}.get()
    }

    companion object {
        const val DB_NAME = "kairos_agent.db"
        const val DB_VERSION = 1
        const val BUSY_TIMEOUT_MS = 5000

        private val STOP_WORDS = setOf(
            "the", "and", "for", "with", "that", "this", "from", "into", "what", "when",
            "where", "which", "who", "how", "why", "are", "was", "were", "have", "has",
            "had", "can", "could", "will", "would", "should", "tell", "give", "show",
            "find", "search", "about", "please", "your", "mine", "near"
        )

        @Volatile
        private var instance: AgentDb? = null

        fun getInstance(context: Context): AgentDb =
            instance ?: synchronized(this) {
                instance ?: AgentDb(context.applicationContext).also { instance = it }
            }

        internal fun tokenize(query: String): List<String> =
            query.lowercase(Locale.US)
                .split(Regex("[^a-z0-9_]+"))
                .filter { it.length >= 2 && it !in STOP_WORDS }
                .distinct()
                .take(8)
    }
}
