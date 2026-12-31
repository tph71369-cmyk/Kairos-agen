package com.kairos.agent.skills

import android.content.Context
import com.kairos.agent.tasks.FlashcardRepository
import com.kairos.agent.tasks.StudyFlashcard
import com.kairos.agent.tasks.TaskPriority
import com.kairos.agent.tasks.TaskRepository
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class WorkspaceSnapshot(
    val taskTitle: String = "",
    val noteSnippet: String = "",
    val appPackage: String = "",
    val savedAtMs: Long = 0L
)

enum class ClipboardKind(val label: String, val suggestedAction: String) {
    URL("Web Link", "Summarize or save to notes"),
    FORMULA("Formula / Equation", "Turn into a flashcard"),
    DEFINITION("Concept / Definition", "Save to Wiki & Flashcards"),
    TASK_IDEA("Action Item", "Add as a study task"),
    GENERAL("Text", "Save note or ask AI")
}

data class VoiceDumpResult(
    val createdTasks: List<String>,
    val noteSummary: String
)

/**
 * Complete Memory, Learning & Screen Intelligence suite:
 * - Morning & Night Spoken Briefings
 * - "Where Was I?" workspace snapshot & resume
 * - Mistake-to-Flashcard auto-logger (writes to local wiki + flashcard DB)
 * - Weak-Topic drill finder
 * - Voice Dump -> structured tasks & notes
 * - Smart Clipboard classifier
 */
object StudyIntelligenceEngine {
    private const val PREFS = "kairos_study_intelligence"
    private const val KEY_LAST_TASK = "last_task"
    private const val KEY_LAST_NOTE = "last_note"
    private const val KEY_LAST_APP = "last_app"
    private const val KEY_LAST_TS = "last_ts"

    fun saveWorkspaceSnapshot(context: Context, taskTitle: String, noteSnippet: String = "", appPackage: String = "") {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_LAST_TASK, taskTitle.trim())
            .putString(KEY_LAST_NOTE, noteSnippet.trim().take(240))
            .putString(KEY_LAST_APP, appPackage.trim())
            .putLong(KEY_LAST_TS, System.currentTimeMillis())
            .apply()
    }

    fun loadWorkspaceSnapshot(context: Context): WorkspaceSnapshot {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return WorkspaceSnapshot(
            taskTitle = p.getString(KEY_LAST_TASK, "").orEmpty(),
            noteSnippet = p.getString(KEY_LAST_NOTE, "").orEmpty(),
            appPackage = p.getString(KEY_LAST_APP, "").orEmpty(),
            savedAtMs = p.getLong(KEY_LAST_TS, 0L)
        )
    }

    /** Generates a crisp Morning or Night Briefing from real local state. */
    fun buildBriefing(context: Context, isMorning: Boolean, nowMs: Long = System.currentTimeMillis()): String {
        val repo = TaskRepository.getInstance(context)
        val daily = repo.getDailySummary(nowMs)
        val cards = FlashcardRepository.getInstance(context)
        val dueCount = cards.dueCards(nowMs).size
        val w = StudyWellnessEngine.load(context)
        val calLine = CalendarStudySync.summarizeToday(context, nowMs)
        val last = loadWorkspaceSnapshot(context)

        return if (isMorning) {
            val resumeHint = if (last.taskTitle.isNotBlank()) " Last active task: ${last.taskTitle}." else ""
            "Good morning. ${daily.totalTasks - daily.completedTasks} pending task(s), $dueCount flashcard(s) due for review. " +
                "Streak: ${w.currentStreakDays} day(s), Level ${w.level}. $calLine$resumeHint"
        } else {
            val score = StudyWellnessEngine.buildEndOfDaySummary(context, nowMs)
            "$score $dueCount flashcard(s) queued for tomorrow."
        }
    }

    /** Logs a mistake/stuck rule into local wiki markdown AND adds a targeted review flashcard. */
    fun logMistakeToFlashcard(
        context: Context,
        topic: String,
        mistake: String,
        correctRule: String,
        nowMs: Long = System.currentTimeMillis()
    ): StudyFlashcard? {
        val cleanTopic = topic.trim().ifBlank { "General" }.take(40)
        val cleanMistake = mistake.trim().take(320)
        val cleanRule = correctRule.trim().take(500)
        if (cleanMistake.isEmpty() || cleanRule.isEmpty()) return null

        // Append concisely to app-private wiki error log
        runCatching {
            val dir = File(context.filesDir, "kairos_wiki/wiki")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "error_log.md")
            val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))
            file.appendText("\n## [$day] $cleanTopic\n- Mistake: $cleanMistake\n- Rule: $cleanRule\n")
        }

        // Queue targeted review flashcard
        return FlashcardRepository.getInstance(context).addCard(
            front = "[$cleanTopic] Avoid mistake: $cleanMistake",
            back = cleanRule,
            deck = cleanTopic,
            nowMs = nowMs
        )
    }

    /** Surfaces the weakest flashcards (lowest ease factor / fewest reps) for targeted drills. */
    fun getWeakestCards(context: Context, limit: Int = 5): List<StudyFlashcard> =
        FlashcardRepository.getInstance(context).cards.value
            .sortedWith(compareBy<StudyFlashcard> { it.easeFactor }.thenBy { it.reps })
            .take(limit.coerceIn(1, 20))

    /** Offline Voice Dump parser: splits dictated text into tasks + concise wiki note. */
    fun parseVoiceDump(context: Context, rawText: String): VoiceDumpResult {
        val segments = rawText.split(Regex("[,.;\\n]+|\\band\\s+then\\b|\\balso\\b", RegexOption.IGNORE_CASE))
            .map { it.trim() }
            .filter { it.length >= 4 }

        val taskTriggers = listOf("study", "finish", "complete", "review", "revise", "read", "solve", "practice", "submit", "buy", "email", "call")
        val created = mutableListOf<String>()
        val notes = mutableListOf<String>()
        val repo = TaskRepository.getInstance(context)

        for (seg in segments) {
            val lower = seg.lowercase(Locale.US)
            val isTask = taskTriggers.any { lower.startsWith(it) || lower.contains(" $it ") }
            if (isTask) {
                val prio = when {
                    lower.contains("urgent") || lower.contains("exam") || lower.contains("today") -> TaskPriority.HIGH
                    lower.contains("later") -> TaskPriority.LOW
                    else -> TaskPriority.MEDIUM
                }
                repo.addTask(title = seg.take(80), priority = prio)
                created.add(seg.take(80))
            } else {
                notes.add(seg)
            }
        }
        return VoiceDumpResult(created, notes.joinToString(" • "))
    }

    /** Classifies clipboard text locally so the UI can propose the smartest one-tap action. */
    fun classifyClipboard(text: String): ClipboardKind {
        val t = text.trim()
        val lower = t.lowercase(Locale.US)
        return when {
            t.startsWith("http://") || t.startsWith("https://") -> ClipboardKind.URL
            t.contains("=") && t.any { it in listOf('+', '-', '*', '/', '^', '√', '∫', '∑') } -> ClipboardKind.FORMULA
            lower.startsWith("todo") || lower.startsWith("finish ") || lower.startsWith("revise ") || lower.startsWith("study ") -> ClipboardKind.TASK_IDEA
            lower.contains(" is defined as ") || lower.contains(" means ") || lower.contains(" law:") || lower.contains(" theorem") -> ClipboardKind.DEFINITION
            else -> ClipboardKind.GENERAL
        }
    }
}
