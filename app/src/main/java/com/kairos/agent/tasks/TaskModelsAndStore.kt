package com.kairos.agent.tasks

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import androidx.core.app.NotificationCompat
import com.kairos.agent.core.DebugLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class TaskPriority(val level: Int, val label: String) {
    LOW(1, "Low"),
    MEDIUM(2, "Medium"),
    HIGH(3, "High"),
    URGENT(4, "Urgent");

    companion object {
        fun fromLevel(level: Int): TaskPriority =
            entries.firstOrNull { it.level == level } ?: MEDIUM

        fun fromText(raw: String): TaskPriority = when (raw.trim().lowercase(Locale.US)) {
            "urgent", "critical", "p0" -> URGENT
            "high", "important", "p1" -> HIGH
            "low", "later", "p3" -> LOW
            else -> MEDIUM
        }
    }
}

data class TaskSubtask(
    val id: String = UUID.randomUUID().toString(),
    val taskId: String,
    val title: String,
    val isDone: Boolean = false,
    val sortOrder: Int = 0
)

data class DailyTask(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val notes: String = "",
    val priority: TaskPriority = TaskPriority.MEDIUM,
    val dueAtMs: Long = 0L,
    val reminderAtMs: Long = 0L,
    val estimatedMinutes: Int = 25,
    val isCompleted: Boolean = false,
    val completedAtMs: Long = 0L,
    val createdAtMs: Long = System.currentTimeMillis(),
    val dayKey: String = TaskDbHelper.dayKeyFor(System.currentTimeMillis()),
    val subtasks: List<TaskSubtask> = emptyList()
)

data class StudySessionRecord(
    val id: String = UUID.randomUUID().toString(),
    val mode: String, // "FOCUS" | "BREAK"
    val taskId: String? = null,
    val taskTitle: String = "",
    val startedAtMs: Long,
    val endedAtMs: Long,
    val durationMinutes: Int,
    val completed: Boolean,
    val appSwitchCount: Int = 0,
    val distractionCount: Int = 0
)

data class TaskSummaryStats(
    val periodLabel: String,
    val totalTasks: Int,
    val completedTasks: Int,
    val pendingTasks: Int,
    val overdueTasks: Int,
    val focusMinutes: Int,
    val completedSessions: Int,
    val appSwitches: Int
) {
    fun toSpokenLine(): String =
        "$periodLabel: $completedTasks of $totalTasks tasks done, $pendingTasks pending" +
            (if (overdueTasks > 0) " ($overdueTasks overdue)" else "") +
            ", $focusMinutes min focused across $completedSessions sessions."
}

/**
 * Non-destructive SQLite WAL database (`kairos_tasks.db`) storing daily tasks, subtasks,
 * study sessions, and app-switch telemetry without touching the Room memory database.
 */
class TaskDbHelper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.setForeignKeyConstraintsEnabled(true)
        db.rawQuery("PRAGMA busy_timeout=5000;", null).use { }
    }

    override fun onCreate(db: SQLiteDatabase) {
        createTables(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Non-destructive upgrade: only ensure tables/indexes exist.
        createTables(db)
    }

    private fun createTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS daily_tasks (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                notes TEXT NOT NULL DEFAULT '',
                priority INTEGER NOT NULL DEFAULT 2,
                due_at_ms INTEGER NOT NULL DEFAULT 0,
                reminder_at_ms INTEGER NOT NULL DEFAULT 0,
                estimated_minutes INTEGER NOT NULL DEFAULT 25,
                is_completed INTEGER NOT NULL DEFAULT 0,
                completed_at_ms INTEGER NOT NULL DEFAULT 0,
                created_at_ms INTEGER NOT NULL,
                day_key TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS task_subtasks (
                id TEXT PRIMARY KEY,
                task_id TEXT NOT NULL,
                title TEXT NOT NULL,
                is_done INTEGER NOT NULL DEFAULT 0,
                sort_order INTEGER NOT NULL DEFAULT 0,
                FOREIGN KEY(task_id) REFERENCES daily_tasks(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS study_sessions (
                id TEXT PRIMARY KEY,
                mode TEXT NOT NULL,
                task_id TEXT,
                task_title TEXT NOT NULL DEFAULT '',
                started_at_ms INTEGER NOT NULL,
                ended_at_ms INTEGER NOT NULL,
                duration_minutes INTEGER NOT NULL,
                completed INTEGER NOT NULL DEFAULT 0,
                app_switch_count INTEGER NOT NULL DEFAULT 0,
                distraction_count INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS app_switch_log (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ts_ms INTEGER NOT NULL,
                from_pkg TEXT NOT NULL,
                to_pkg TEXT NOT NULL,
                in_study INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS distraction_daily_usage (
                day_key TEXT NOT NULL,
                pkg TEXT NOT NULL,
                app_label TEXT NOT NULL DEFAULT '',
                total_ms INTEGER NOT NULL DEFAULT 0,
                open_count INTEGER NOT NULL DEFAULT 0,
                left_study_count INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(day_key, pkg)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS flashcards (
                id TEXT PRIMARY KEY,
                deck TEXT NOT NULL DEFAULT 'General',
                front TEXT NOT NULL,
                back TEXT NOT NULL,
                interval_days INTEGER NOT NULL DEFAULT 0,
                ease_factor REAL NOT NULL DEFAULT 2.5,
                reps INTEGER NOT NULL DEFAULT 0,
                next_review_ms INTEGER NOT NULL DEFAULT 0,
                created_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_tasks_day ON daily_tasks(day_key, is_completed)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_subtasks_task ON task_subtasks(task_id, sort_order)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sessions_start ON study_sessions(started_at_ms)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_switches_ts ON app_switch_log(ts_ms)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_distraction_day ON distraction_daily_usage(day_key)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_flashcards_due ON flashcards(next_review_ms)")
    }

    companion object {
        const val DB_NAME = "kairos_tasks.db"
        const val DB_VERSION = 3

        fun dayKeyFor(ms: Long): String =
            SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ms))
    }
}

/**
 * Single source of truth for daily tasks, subtasks, study session history, and selected task.
 * Shared across Compose UI, Voice commands, Hand Gestures, Eye Gestures, and StudyCoach.
 */
class TaskRepository(context: Context) {

    private val appContext = context.applicationContext
    private val dbHelper = TaskDbHelper(appContext)

    internal fun databaseHelper(): TaskDbHelper = dbHelper

    private val _tasks = MutableStateFlow<List<DailyTask>>(emptyList())
    val tasks: StateFlow<List<DailyTask>> = _tasks.asStateFlow()

    private val _selectedTaskId = MutableStateFlow<String?>(null)
    val selectedTaskId: StateFlow<String?> = _selectedTaskId.asStateFlow()

    private val _recentSessions = MutableStateFlow<List<StudySessionRecord>>(emptyList())
    val recentSessions: StateFlow<List<StudySessionRecord>> = _recentSessions.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        val loaded = loadAllTasks()
        _tasks.value = loaded
        val currentSel = _selectedTaskId.value
        if (currentSel == null || loaded.none { it.id == currentSel }) {
            _selectedTaskId.value = loaded.firstOrNull { !it.isCompleted }?.id ?: loaded.firstOrNull()?.id
        }
        _recentSessions.value = loadRecentSessions(limit = 30)
    }

    fun currentTask(): DailyTask? {
        val list = _tasks.value
        val sel = _selectedTaskId.value
        return list.firstOrNull { it.id == sel } ?: list.firstOrNull { !it.isCompleted } ?: list.firstOrNull()
    }

    fun selectTask(taskId: String): DailyTask? {
        val match = _tasks.value.firstOrNull { it.id == taskId }
        if (match != null) _selectedTaskId.value = match.id
        return match
    }

    fun selectNextTask(): DailyTask? {
        val ordered = _tasks.value.filterNot { it.isCompleted }.ifEmpty { _tasks.value }
        if (ordered.isEmpty()) return null
        val curIdx = ordered.indexOfFirst { it.id == _selectedTaskId.value }
        val next = ordered[(curIdx + 1).mod(ordered.size)]
        _selectedTaskId.value = next.id
        return next
    }

    fun selectPreviousTask(): DailyTask? {
        val ordered = _tasks.value.filterNot { it.isCompleted }.ifEmpty { _tasks.value }
        if (ordered.isEmpty()) return null
        val curIdx = ordered.indexOfFirst { it.id == _selectedTaskId.value }
        val prev = ordered[(if (curIdx <= 0) ordered.lastIndex else curIdx - 1)]
        _selectedTaskId.value = prev.id
        return prev
    }

    fun addTask(
        title: String,
        notes: String = "",
        priority: TaskPriority = TaskPriority.MEDIUM,
        dueAtMs: Long = 0L,
        reminderAtMs: Long = 0L,
        estimatedMinutes: Int = 25,
        subtasks: List<String> = emptyList(),
        nowMs: Long = System.currentTimeMillis()
    ): DailyTask {
        val cleanTitle = title.trim().take(160).ifBlank { "Untitled task" }
        val taskId = UUID.randomUUID().toString()
        val dayKey = TaskDbHelper.dayKeyFor(if (dueAtMs > 0L) dueAtMs else nowMs)
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put("id", taskId)
                put("title", cleanTitle)
                put("notes", notes.trim().take(1000))
                put("priority", priority.level)
                put("due_at_ms", dueAtMs)
                put("reminder_at_ms", reminderAtMs)
                put("estimated_minutes", estimatedMinutes.coerceIn(5, 480))
                put("is_completed", 0)
                put("completed_at_ms", 0L)
                put("created_at_ms", nowMs)
                put("day_key", dayKey)
            }
            db.insertOrThrow("daily_tasks", null, cv)
            subtasks.map { it.trim() }.filter { it.isNotEmpty() }.forEachIndexed { idx, sub ->
                val scv = ContentValues().apply {
                    put("id", UUID.randomUUID().toString())
                    put("task_id", taskId)
                    put("title", sub.take(140))
                    put("is_done", 0)
                    put("sort_order", idx)
                }
                db.insertOrThrow("task_subtasks", null, scv)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        refresh()
        val created = _tasks.value.first { it.id == taskId }
        _selectedTaskId.value = created.id
        if (created.reminderAtMs > nowMs) {
            TaskReminderScheduler.schedule(appContext, created)
        }
        DebugLog.info("TaskRepo", "Added task \"${created.title}\" (priority=${created.priority.label})")
        return created
    }

    fun updateTask(task: DailyTask) {
        val db = dbHelper.writableDatabase
        val cv = ContentValues().apply {
            put("title", task.title.trim().take(160).ifBlank { "Untitled task" })
            put("notes", task.notes.trim().take(1000))
            put("priority", task.priority.level)
            put("due_at_ms", task.dueAtMs)
            put("reminder_at_ms", task.reminderAtMs)
            put("estimated_minutes", task.estimatedMinutes.coerceIn(5, 480))
            put("is_completed", if (task.isCompleted) 1 else 0)
            put("completed_at_ms", task.completedAtMs)
            put("day_key", task.dayKey)
        }
        db.update("daily_tasks", cv, "id = ?", arrayOf(task.id))
        if (!task.isCompleted && task.reminderAtMs > System.currentTimeMillis()) {
            TaskReminderScheduler.schedule(appContext, task)
        } else {
            TaskReminderScheduler.cancel(appContext, task.id)
        }
        refresh()
    }

    fun setTaskCompleted(taskId: String, completed: Boolean, nowMs: Long = System.currentTimeMillis()): DailyTask? {
        val db = dbHelper.writableDatabase
        val cv = ContentValues().apply {
            put("is_completed", if (completed) 1 else 0)
            put("completed_at_ms", if (completed) nowMs else 0L)
        }
        val rows = db.update("daily_tasks", cv, "id = ?", arrayOf(taskId))
        if (rows <= 0) return null
        if (completed) {
            TaskReminderScheduler.cancel(appContext, taskId)
        }
        refresh()
        return _tasks.value.firstOrNull { it.id == taskId }
    }

    fun completeCurrentTask(nowMs: Long = System.currentTimeMillis()): DailyTask? {
        val cur = currentTask()?.takeIf { !it.isCompleted } ?: return null
        return setTaskCompleted(cur.id, true, nowMs)
    }

    fun deleteTask(taskId: String) {
        TaskReminderScheduler.cancel(appContext, taskId)
        dbHelper.writableDatabase.delete("daily_tasks", "id = ?", arrayOf(taskId))
        refresh()
    }

    fun addSubtask(taskId: String, title: String): TaskSubtask? {
        val clean = title.trim().take(140)
        if (clean.isEmpty()) return null
        val order = (_tasks.value.firstOrNull { it.id == taskId }?.subtasks?.maxOfOrNull { it.sortOrder } ?: -1) + 1
        val sub = TaskSubtask(taskId = taskId, title = clean, isDone = false, sortOrder = order)
        val cv = ContentValues().apply {
            put("id", sub.id)
            put("task_id", sub.taskId)
            put("title", sub.title)
            put("is_done", 0)
            put("sort_order", sub.sortOrder)
        }
        dbHelper.writableDatabase.insertOrThrow("task_subtasks", null, cv)
        refresh()
        return sub
    }

    fun toggleSubtask(subtaskId: String, done: Boolean) {
        val cv = ContentValues().apply { put("is_done", if (done) 1 else 0) }
        dbHelper.writableDatabase.update("task_subtasks", cv, "id = ?", arrayOf(subtaskId))
        refresh()
    }

    fun deleteSubtask(subtaskId: String) {
        dbHelper.writableDatabase.delete("task_subtasks", "id = ?", arrayOf(subtaskId))
        refresh()
    }

    /** Moves all incomplete tasks from previous days to today (preserving reminders offset if overdue). */
    fun rescheduleUnfinishedToToday(nowMs: Long = System.currentTimeMillis()): Int {
        val today = TaskDbHelper.dayKeyFor(nowMs)
        val cal = Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, 18)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= nowMs) add(Calendar.HOUR_OF_DAY, 2)
        }
        val db = dbHelper.writableDatabase
        val unfinished = _tasks.value.filter { !it.isCompleted && it.dayKey < today }
        if (unfinished.isEmpty()) return 0
        db.beginTransaction()
        try {
            unfinished.forEach { task ->
                val cv = ContentValues().apply {
                    put("day_key", today)
                    if (task.dueAtMs in 1L until nowMs) put("due_at_ms", cal.timeInMillis)
                }
                db.update("daily_tasks", cv, "id = ?", arrayOf(task.id))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        refresh()
        DebugLog.info("TaskRepo", "Rescheduled ${unfinished.size} unfinished tasks to $today")
        return unfinished.size
    }

    fun recordStudySession(record: StudySessionRecord) {
        val cv = ContentValues().apply {
            put("id", record.id)
            put("mode", record.mode)
            put("task_id", record.taskId)
            put("task_title", record.taskTitle.take(160))
            put("started_at_ms", record.startedAtMs)
            put("ended_at_ms", record.endedAtMs)
            put("duration_minutes", record.durationMinutes.coerceAtLeast(0))
            put("completed", if (record.completed) 1 else 0)
            put("app_switch_count", record.appSwitchCount.coerceAtLeast(0))
            put("distraction_count", record.distractionCount.coerceAtLeast(0))
        }
        dbHelper.writableDatabase.insertWithOnConflict(
            "study_sessions",
            null,
            cv,
            SQLiteDatabase.CONFLICT_REPLACE
        )
        _recentSessions.value = loadRecentSessions(limit = 30)
    }

    fun recordAppSwitch(fromPkg: String, toPkg: String, inStudy: Boolean, nowMs: Long = System.currentTimeMillis()) {
        val cv = ContentValues().apply {
            put("ts_ms", nowMs)
            put("from_pkg", fromPkg.take(120))
            put("to_pkg", toPkg.take(120))
            put("in_study", if (inStudy) 1 else 0)
        }
        val db = dbHelper.writableDatabase
        db.insert("app_switch_log", null, cv)
        // Prune old switch records (> 14 days) to keep Redmi Pad storage tiny.
        val cutoff = nowMs - 14L * 86_400_000L
        db.delete("app_switch_log", "ts_ms < ?", arrayOf(cutoff.toString()))
    }

    fun countRecentAppSwitches(windowMs: Long, nowMs: Long = System.currentTimeMillis()): Int {
        val since = nowMs - windowMs
        dbHelper.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM app_switch_log WHERE ts_ms >= ?",
            arrayOf(since.toString())
        ).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun getDailySummary(nowMs: Long = System.currentTimeMillis()): TaskSummaryStats {
        val today = TaskDbHelper.dayKeyFor(nowMs)
        val startOfDay = Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val todayTasks = _tasks.value.filter { it.dayKey == today || (it.isCompleted && it.completedAtMs >= startOfDay) }
        return buildSummary("Today", todayTasks, startOfDay, nowMs)
    }

    fun getWeeklySummary(nowMs: Long = System.currentTimeMillis()): TaskSummaryStats {
        val weekAgo = nowMs - 7L * 86_400_000L
        val weekTasks = _tasks.value.filter { it.createdAtMs >= weekAgo || it.completedAtMs >= weekAgo || !it.isCompleted }
        return buildSummary("This week", weekTasks, weekAgo, nowMs)
    }

    private fun buildSummary(
        label: String,
        subset: List<DailyTask>,
        sinceMs: Long,
        nowMs: Long
    ): TaskSummaryStats {
        val completed = subset.count { it.isCompleted }
        val pending = subset.count { !it.isCompleted }
        val overdue = subset.count { !it.isCompleted && it.dueAtMs in 1L until nowMs }
        var focusMin = 0
        var completedSessions = 0
        dbHelper.readableDatabase.rawQuery(
            "SELECT COALESCE(SUM(duration_minutes), 0), COALESCE(SUM(CASE WHEN completed=1 THEN 1 ELSE 0 END), 0) " +
                "FROM study_sessions WHERE mode='FOCUS' AND started_at_ms >= ?",
            arrayOf(sinceMs.toString())
        ).use { c ->
            if (c.moveToFirst()) {
                focusMin = c.getInt(0)
                completedSessions = c.getInt(1)
            }
        }
        val switches = countRecentAppSwitches(windowMs = (nowMs - sinceMs).coerceAtLeast(1L), nowMs = nowMs)
        return TaskSummaryStats(
            periodLabel = label,
            totalTasks = subset.size,
            completedTasks = completed,
            pendingTasks = pending,
            overdueTasks = overdue,
            focusMinutes = focusMin,
            completedSessions = completedSessions,
            appSwitches = switches
        )
    }

    fun rescheduleAllPendingReminders(nowMs: Long = System.currentTimeMillis()): Int {
        var count = 0
        _tasks.value.filter { !it.isCompleted && it.reminderAtMs > nowMs }.forEach { task ->
            TaskReminderScheduler.schedule(appContext, task)
            count++
        }
        return count
    }

    fun getPendingTaskCount(): Int = _tasks.value.count { !it.isCompleted }

    fun exportJson(): JSONObject {
        val tasksArr = JSONArray()
        _tasks.value.forEach { t ->
            val subs = JSONArray()
            t.subtasks.forEach { s ->
                subs.put(
                    JSONObject()
                        .put("id", s.id)
                        .put("title", s.title)
                        .put("isDone", s.isDone)
                        .put("sortOrder", s.sortOrder)
                )
            }
            tasksArr.put(
                JSONObject()
                    .put("id", t.id)
                    .put("title", t.title)
                    .put("notes", t.notes)
                    .put("priority", t.priority.level)
                    .put("dueAtMs", t.dueAtMs)
                    .put("reminderAtMs", t.reminderAtMs)
                    .put("estimatedMinutes", t.estimatedMinutes)
                    .put("isCompleted", t.isCompleted)
                    .put("completedAtMs", t.completedAtMs)
                    .put("createdAtMs", t.createdAtMs)
                    .put("dayKey", t.dayKey)
                    .put("subtasks", subs)
            )
        }
        return JSONObject().put("tasks", tasksArr)
    }

    fun importJson(obj: JSONObject): Int {
        val arr = obj.optJSONArray("tasks") ?: return 0
        var imported = 0
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val id = item.optString("id").ifBlank { UUID.randomUUID().toString() }
                val cv = ContentValues().apply {
                    put("id", id)
                    put("title", item.optString("title", "Untitled").take(160))
                    put("notes", item.optString("notes", "").take(1000))
                    put("priority", item.optInt("priority", 2).coerceIn(1, 4))
                    put("due_at_ms", item.optLong("dueAtMs", 0L))
                    put("reminder_at_ms", item.optLong("reminderAtMs", 0L))
                    put("estimated_minutes", item.optInt("estimatedMinutes", 25).coerceIn(5, 480))
                    put("is_completed", if (item.optBoolean("isCompleted", false)) 1 else 0)
                    put("completed_at_ms", item.optLong("completedAtMs", 0L))
                    put("created_at_ms", item.optLong("createdAtMs", System.currentTimeMillis()))
                    put("day_key", item.optString("dayKey", TaskDbHelper.dayKeyFor(System.currentTimeMillis())))
                }
                db.insertWithOnConflict("daily_tasks", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                val subs = item.optJSONArray("subtasks")
                if (subs != null) {
                    for (j in 0 until subs.length()) {
                        val s = subs.optJSONObject(j) ?: continue
                        val scv = ContentValues().apply {
                            put("id", s.optString("id").ifBlank { UUID.randomUUID().toString() })
                            put("task_id", id)
                            put("title", s.optString("title", "").take(140))
                            put("is_done", if (s.optBoolean("isDone", false)) 1 else 0)
                            put("sort_order", s.optInt("sortOrder", j))
                        }
                        db.insertWithOnConflict("task_subtasks", null, scv, SQLiteDatabase.CONFLICT_REPLACE)
                    }
                }
                imported++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        refresh()
        rescheduleAllPendingReminders()
        return imported
    }

    private fun loadAllTasks(): List<DailyTask> {
        val db = dbHelper.readableDatabase
        val subtasksByTask = mutableMapOf<String, MutableList<TaskSubtask>>()
        db.rawQuery(
            "SELECT id, task_id, title, is_done, sort_order FROM task_subtasks ORDER BY sort_order ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val sub = TaskSubtask(
                    id = c.getString(0),
                    taskId = c.getString(1),
                    title = c.getString(2),
                    isDone = c.getInt(3) == 1,
                    sortOrder = c.getInt(4)
                )
                subtasksByTask.getOrPut(sub.taskId) { mutableListOf() }.add(sub)
            }
        }
        val list = mutableListOf<DailyTask>()
        db.rawQuery(
            """
            SELECT id, title, notes, priority, due_at_ms, reminder_at_ms, estimated_minutes,
                   is_completed, completed_at_ms, created_at_ms, day_key
            FROM daily_tasks
            ORDER BY is_completed ASC, priority DESC,
                     CASE WHEN due_at_ms > 0 THEN due_at_ms ELSE 9223372036854775807 END ASC,
                     created_at_ms DESC
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                list.add(
                    DailyTask(
                        id = id,
                        title = c.getString(1),
                        notes = c.getString(2),
                        priority = TaskPriority.fromLevel(c.getInt(3)),
                        dueAtMs = c.getLong(4),
                        reminderAtMs = c.getLong(5),
                        estimatedMinutes = c.getInt(6),
                        isCompleted = c.getInt(7) == 1,
                        completedAtMs = c.getLong(8),
                        createdAtMs = c.getLong(9),
                        dayKey = c.getString(10),
                        subtasks = subtasksByTask[id].orEmpty()
                    )
                )
            }
        }
        return list
    }

    private fun loadRecentSessions(limit: Int): List<StudySessionRecord> {
        val out = mutableListOf<StudySessionRecord>()
        dbHelper.readableDatabase.rawQuery(
            """
            SELECT id, mode, task_id, task_title, started_at_ms, ended_at_ms,
                   duration_minutes, completed, app_switch_count, distraction_count
            FROM study_sessions
            ORDER BY started_at_ms DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    StudySessionRecord(
                        id = c.getString(0),
                        mode = c.getString(1),
                        taskId = c.getString(2),
                        taskTitle = c.getString(3),
                        startedAtMs = c.getLong(4),
                        endedAtMs = c.getLong(5),
                        durationMinutes = c.getInt(6),
                        completed = c.getInt(7) == 1,
                        appSwitchCount = c.getInt(8),
                        distractionCount = c.getInt(9)
                    )
                )
            }
        }
        return out
    }

    companion object {
        @Volatile
        private var instance: TaskRepository? = null

        fun getInstance(context: Context): TaskRepository {
            return instance ?: synchronized(this) {
                instance ?: TaskRepository(context.applicationContext).also { instance = it }
            }
        }
    }
}

object TaskReminderScheduler {
    private const val EXTRA_TASK_ID = "task_id"
    private const val EXTRA_TASK_TITLE = "task_title"

    fun schedule(context: Context, task: DailyTask) {
        if (task.reminderAtMs <= System.currentTimeMillis() || task.isCompleted) return
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, TaskReminderReceiver::class.java).apply {
            putExtra(EXTRA_TASK_ID, task.id)
            putExtra(EXTRA_TASK_TITLE, task.title)
        }
        val pi = PendingIntent.getBroadcast(
            context,
            task.id.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        runCatching {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, task.reminderAtMs, pi)
        }.onFailure {
            am.set(AlarmManager.RTC_WAKEUP, task.reminderAtMs, pi)
        }
        DebugLog.info("TaskReminder", "Scheduled reminder for \"${task.title}\" at ${task.reminderAtMs}")
    }

    fun cancel(context: Context, taskId: String) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, TaskReminderReceiver::class.java)
        val pi = PendingIntent.getBroadcast(
            context,
            taskId.hashCode(),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        ) ?: return
        am.cancel(pi)
        pi.cancel()
    }
}

class TaskReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val title = intent.getStringExtra("task_title").orEmpty().ifBlank { "Task Reminder" }
        val taskId = intent.getStringExtra("task_id").orEmpty()
        val channelId = "kairos_task_reminders"
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        channelId,
                        "Kairos Task Reminders",
                        NotificationManager.IMPORTANCE_HIGH
                    )
                )
            }
            val openApp = context.packageManager.getLaunchIntentForPackage(context.packageName)
            val contentPi = openApp?.let {
                PendingIntent.getActivity(
                    context,
                    taskId.hashCode(),
                    it,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            val notification = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle("Task due: $title")
                .setContentText("Tap to open Kairos and start a focus block.")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .apply { if (contentPi != null) setContentIntent(contentPi) }
                .build()
            nm.notify(taskId.hashCode(), notification)
        }
    }
}
