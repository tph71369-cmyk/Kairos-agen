package com.kairos.agent.core

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class LogLevel(val label: String) {
    INFO("INF"),
    WARN("WRN"),
    ERROR("ERR"),
    TURN("TRN")
}

data class LogEntry(
    val id: Long,
    val timestampMs: Long,
    val level: LogLevel,
    val tag: String,
    val message: String
) {
    fun formatLine(): String {
        val sdf = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        return "${sdf.format(Date(timestampMs))} [${level.label}] $tag: $message"
    }
}

/**
 * In-memory ring buffer (last 200 events) backed by rotating per-session log files
 * (last 3 sessions, 512 KB max each) that survive process restarts.
 * Supports "This session" / "Previous session" copy and FileProvider sharing.
 */
object DebugLog {

    private const val LOGCAT_TAG = "KairosAgent"
    private const val MAX_SESSIONS = 3
    private const val CURRENT_SESSION_FILE = "kairos_session_0.log"
    private const val PREV_SESSION_FILE = "kairos_session_1.log"
    private const val OLDER_SESSION_FILE = "kairos_session_2.log"

    private val nextId = AtomicLong(1L)
    private val lock = Any()

    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries.asStateFlow()

    @Volatile
    private var logDir: File? = null

    @Volatile
    private var currentLogFile: File? = null

    @Volatile
    private var previousLogFile: File? = null

    fun init(context: Context) {
        val dir = File(context.filesDir, "logs")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        synchronized(lock) {
            logDir = dir
            rotateSessions(dir)
            currentLogFile = File(dir, CURRENT_SESSION_FILE)
            previousLogFile = File(dir, PREV_SESSION_FILE)
            _entries.value = emptyList()
        }
        info("Boot", "DebugLog initialized (sessions=$MAX_SESSIONS, maxBytes=${AgentConfig.DEBUG_LOG_MAX_FILE_BYTES})")
    }

    private fun rotateSessions(dir: File) {
        runCatching {
            val s0 = File(dir, CURRENT_SESSION_FILE)
            val s1 = File(dir, PREV_SESSION_FILE)
            val s2 = File(dir, OLDER_SESSION_FILE)
            if (s2.exists()) s2.delete()
            if (s1.exists()) s1.renameTo(s2)
            if (s0.exists() && s0.length() > 0L) {
                s0.renameTo(s1)
            }
            // Migrate legacy single kairos.log into previous session if s1 is absent
            val legacy = File(dir, AgentConfig.DEBUG_LOG_FILE_NAME)
            if (!s1.exists() && legacy.exists() && legacy.length() > 0L) {
                legacy.renameTo(s1)
            }
            File(dir, CURRENT_SESSION_FILE).writeText("")
        }
    }

    fun info(tag: String, message: String) = record(LogLevel.INFO, tag, message)
    fun warn(tag: String, message: String) = record(LogLevel.WARN, tag, message)
    fun error(tag: String, message: String) = record(LogLevel.ERROR, tag, message)

    /**
     * Emits one structured ROUTE decision line per command turn.
     */
    fun logRoute(
        input: String,
        route: String,
        slots: String,
        durationMs: Long,
        outcome: String,
        provider: String = "local",
        status: String = "ok"
    ) {
        val cleanIn = input.replace("\n", " ").take(80)
        val cleanSlots = slots.ifBlank { "-" }.replace("\n", " ").take(120)
        val msg = "input=\"$cleanIn\" route=$route slots=[$cleanSlots] ms=$durationMs outcome=$outcome provider=$provider status=$status"
        record(LogLevel.TURN, "ROUTE", msg)
    }

    /** Persists a structured SKILL MATCH line for every fuzzy skill lookup attempt. */
    fun logSkillMatch(
        input: String,
        bestSkill: String,
        score: Float,
        slots: Map<String, String> = emptyMap()
    ) {
        val cleanIn = input.replace("\n", " ").take(80)
        val cleanBest = bestSkill.ifBlank { "none" }.replace("\n", " ").take(48)
        val formattedScore = "%.2f".format(Locale.US, score)
        val slotText = if (slots.isEmpty()) {
            ""
        } else {
            slots.entries.joinToString(", ") { (k, v) -> "$k=${v.replace("\n", " ").take(40)}" }
        }
        record(
            LogLevel.INFO,
            "SKILL MATCH",
            "input=\"$cleanIn\" best=\"$cleanBest\" score=$formattedScore slots={$slotText}"
        )
    }

    /** Persists a structured CALL DISPATCH line for every outgoing call attempt. */
    fun logCallDispatch(
        target: String,
        app: String,
        type: String,
        method: String,
        status: String
    ) {
        val cleanTarget = target.replace("\n", " ").take(48)
        val cleanApp = app.ifBlank { "unknown" }.replace("\n", " ").take(48)
        val cleanStatus = status.replace("\n", " ").take(96)
        record(
            LogLevel.INFO,
            "CALL DISPATCH",
            "target=$cleanTarget app=$cleanApp type=$type method=$method status=$cleanStatus"
        )
    }

    /** Persists a structured VOICEMSG line with format, bytes, duration, strategy, and verification status. */
    fun logVoiceMsg(
        format: String,
        bytes: Long,
        durationMs: Long,
        strategy: String,
        verified: Boolean,
        reason: String = ""
    ) {
        val cleanReason = reason.replace("\n", " ").take(120)
        val suffix = if (cleanReason.isNotBlank()) " reason=\"$cleanReason\"" else ""
        record(
            LogLevel.INFO,
            "VOICEMSG",
            "format=$format bytes=$bytes durationMs=$durationMs strategy=$strategy verified=$verified$suffix"
        )
    }

    /** Phase 6d: logs hedged LLM request races. */
    fun logHedge(
        primary: String,
        backup: String,
        winner: String,
        elapsedMs: Long,
        stage: String = "planner"
    ) {
        record(
            LogLevel.INFO,
            "HEDGE",
            "primary=$primary backup=$backup winner=$winner stage=$stage ms=$elapsedMs"
        )
    }

    /** Phase 6d: logs ordered compound-task subgoal transitions. */
    fun logSubgoal(
        id: String,
        app: String,
        status: String,
        detail: String = ""
    ) {
        val cleanApp = app.ifBlank { "-" }.replace("\n", " ").take(48)
        val cleanDetail = detail.replace("\n", " ").take(100)
        val suffix = if (cleanDetail.isNotBlank()) " detail=\"$cleanDetail\"" else ""
        record(
            LogLevel.INFO,
            "SUBGOAL",
            "id=$id app=$cleanApp status=$status$suffix"
        )
    }

    /** Phase 6d: logs verified clipboard/artifact hand-offs between apps. */
    fun logHandoff(
        artifact: String,
        verified: Boolean,
        detail: String = ""
    ) {
        val cleanArtifact = artifact.ifBlank { "clipboard" }.replace("\n", " ").take(48)
        val cleanDetail = detail.replace("\n", " ").take(120)
        val suffix = if (cleanDetail.isNotBlank()) " detail=\"$cleanDetail\"" else ""
        record(
            LogLevel.INFO,
            "HANDOFF",
            "artifact=$cleanArtifact verified=$verified$suffix"
        )
    }

    /** Phase 6d: logs zero-LLM skill run summary reports. */
    fun logSkillRun(
        skillName: String,
        fromStep: Int,
        completed: Int,
        total: Int,
        status: String,
        reason: String = ""
    ) {
        val cleanName = skillName.replace("\n", " ").take(48)
        val cleanReason = reason.replace("\n", " ").take(120)
        val suffix = if (cleanReason.isNotBlank()) " reason=\"$cleanReason\"" else ""
        record(
            LogLevel.INFO,
            "SKILL RUN",
            "skill=\"$cleanName\" fromStep=$fromStep progress=$completed/$total status=$status$suffix"
        )
    }

    /** Dual-Mode Call Speaking structured log line. */
    fun logCallSpeak(
        mode: String,
        provider: String,
        target: String,
        messageLen: Int,
        status: String
    ) {
        val cleanTarget = target.replace("\n", " ").take(48)
        val cleanProvider = provider.ifBlank { "none" }.replace("\n", " ").take(32)
        record(
            LogLevel.INFO,
            "CALL SPEAK",
            "mode=$mode provider=$cleanProvider target=$cleanTarget message_len=$messageLen status=$status"
        )
    }

    fun logTurn(
        sttRaw: String,
        sttEngine: String,
        language: String,
        routedTool: String,
        reply: String,
        ttsEngine: String,
        rateLimitState: String
    ) {
        val summary = buildString {
            append("stt=\"").append(sttRaw.take(80)).append("\" ")
            append("sttEng=").append(sttEngine).append(" ")
            append("lang=").append(language).append(" ")
            append("tool=").append(routedTool).append(" ")
            append("reply=\"").append(reply.take(80)).append("\" ")
            append("ttsEng=").append(ttsEngine).append(" ")
            append("rl=").append(rateLimitState)
        }
        record(LogLevel.TURN, "Turn", summary)
    }

    private fun record(level: LogLevel, tag: String, message: String) {
        val safeMessage = PrivacyScreenGuard.redactForLog(message)
        val entry = LogEntry(
            id = nextId.getAndIncrement(),
            timestampMs = System.currentTimeMillis(),
            level = level,
            tag = tag,
            message = safeMessage
        )
        val line = entry.formatLine()
        runCatching {
            when (level) {
                LogLevel.ERROR -> Log.e("$LOGCAT_TAG/$tag", safeMessage)
                LogLevel.WARN -> Log.w("$LOGCAT_TAG/$tag", safeMessage)
                else -> Log.i("$LOGCAT_TAG/$tag", safeMessage)
            }
        }
        synchronized(lock) {
            val updated = (_entries.value + entry).takeLast(AgentConfig.DEBUG_LOG_MAX_EVENTS)
            _entries.value = updated
            appendToCurrentFile(line)
        }
    }

    private fun appendToCurrentFile(line: String) {
        val file = currentLogFile ?: return
        runCatching {
            val maxBytes = AgentConfig.DEBUG_LOG_MAX_FILE_BYTES
            if (file.exists() && file.length() >= maxBytes) {
                val content = file.readText()
                val keepFrom = (content.length / 2).coerceAtLeast(0)
                val trimmed = content.substring(keepFrom).substringAfter('\n', "")
                file.writeText("[LOG TRUNCATED AT 512KB]\n$trimmed")
            }
            file.appendText("$line\n")
        }
    }

    fun hasPreviousSession(): Boolean =
        previousLogFile?.let { it.exists() && it.length() > 0L } == true

    fun readSessionEntries(previousSession: Boolean): List<String> {
        val target = if (previousSession) previousLogFile else currentLogFile
        if (target == null || !target.exists()) return emptyList()
        return runCatching { target.readLines().filter { it.isNotBlank() } }.getOrDefault(emptyList())
    }

    fun clear() {
        synchronized(lock) {
            _entries.value = emptyList()
            runCatching { currentLogFile?.writeText("") }
        }
        info("DebugLog", "Current session log buffer cleared by user")
    }

    fun formatForExport(previousSession: Boolean = false): String {
        if (previousSession) {
            val prevText = previousLogFile?.takeIf { it.exists() && it.length() > 0L }
                ?.let { runCatching { it.readText().trim() }.getOrNull() }
                .orEmpty()
            return if (prevText.isEmpty()) {
                "Kairos Agent — no previous session log saved."
            } else {
                "=== Kairos Agent Previous Session Log ===\n$prevText\n"
            }
        }
        val fileText = currentLogFile?.takeIf { it.exists() && it.length() > 0L }
            ?.let { runCatching { it.readText().trim() }.getOrNull() }
            .orEmpty()
        if (fileText.isNotEmpty()) {
            return "=== Kairos Agent Current Session Log ===\n$fileText\n"
        }
        val snapshot = _entries.value
        if (snapshot.isEmpty()) return "Kairos Agent — no log events recorded."
        return buildString {
            appendLine("=== Kairos Agent Debug Log (${snapshot.size} events) ===")
            snapshot.forEach { appendLine(it.formatLine()) }
        }
    }

    fun copyToClipboard(context: Context, previousSession: Boolean = false) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val label = if (previousSession) "Kairos Previous Logs" else "Kairos Logs"
        clipboard.setPrimaryClip(ClipData.newPlainText(label, formatForExport(previousSession)))
    }

    /**
     * Exports the current or previous session log (privacy-redacted) to Downloads/Kairos/
     * via MediaStore on API 29+, falling back to app-private filesDir/exports/.
     * Returns a user-facing saved location string, or null on failure.
     */
    fun exportLogToFile(context: Context, previousSession: Boolean = false): String? {
        val payload = PrivacyScreenGuard.redactForLog(formatForExport(previousSession))
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val prefix = if (previousSession) "kairos_prev_log_" else "kairos_log_"
        val fileName = "$prefix$stamp.txt"
        val bytes = payload.toByteArray(Charsets.UTF_8)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val savedViaMediaStore = runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Kairos")
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return@runCatching null
                resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return@runCatching null
                "Downloads/Kairos/$fileName"
            }.getOrNull()
            if (savedViaMediaStore != null) {
                info("DebugLog", "Exported log to $savedViaMediaStore (${bytes.size}B)")
                return savedViaMediaStore
            }
        }

        return runCatching {
            val dir = File(context.filesDir, "exports").apply { mkdirs() }
            val out = File(dir, fileName)
            out.writeBytes(bytes)
            info("DebugLog", "Exported log to ${out.absolutePath} (${bytes.size}B)")
            out.absolutePath
        }.getOrNull()
    }

    fun createShareIntent(context: Context, previousSession: Boolean = false): Intent {
        val file = if (previousSession) previousLogFile else currentLogFile
        return if (file != null && file.exists() && file.length() > 0L) {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, if (previousSession) "Kairos Previous Session Logs" else "Kairos Agent Logs")
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, if (previousSession) "Kairos Previous Session Logs" else "Kairos Agent Logs")
                putExtra(Intent.EXTRA_TEXT, formatForExport(previousSession))
            }
        }
    }
}
