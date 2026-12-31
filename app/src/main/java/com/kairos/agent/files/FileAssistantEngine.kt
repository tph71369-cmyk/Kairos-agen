package com.kairos.agent.files

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.provider.OpenableColumns
import com.kairos.agent.memory.KairosWikiStore
import com.kairos.agent.tasks.TaskPriority
import com.kairos.agent.tasks.TaskRepository
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale

enum class FileCategory(val label: String) {
    TEXT("Text"),
    CODE("Code"),
    CSV_JSON("Data"),
    PDF("PDF"),
    IMAGE("Image"),
    OTHER("File")
}

data class RecentFileEntry(
    val uriString: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val category: FileCategory,
    val lastOpenedMs: Long
)

data class InspectedFile(
    val uriString: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val category: FileCategory,
    val textPreview: String = "",
    val lineCount: Int = 0,
    val wordCount: Int = 0,
    val pdfPageCount: Int = 0,
    val lastOpenedMs: Long = System.currentTimeMillis()
)

data class DocumentSummary(
    val headline: String,
    val keyPoints: List<String>,
    val actionItems: List<String>,
    val wordCount: Int,
    val charCount: Int
)

data class FileMatchHit(
    val lineNumber: Int,
    val snippet: String
)

/**
 * Storage Access Framework (SAF) Universal File Assistant.
 *
 * Uses zero broad storage permissions (`READ_EXTERNAL_STORAGE`, `READ_MEDIA_*` are never
 * requested). Every file is accessed strictly through a user-granted SAF `Uri`.
 */
object FileAssistantEngine {
    const val PREFS_NAME = "kairos_recent_files"
    private const val KEY_RECENT = "recent_v1"
    private const val MAX_RECENT = 20
    private const val MAX_READ_BYTES = 256_000

    private val CODE_EXTENSIONS = setOf(
        "kt", "kts", "java", "py", "js", "ts", "tsx", "jsx", "c", "cpp", "h",
        "rs", "go", "sh", "xml", "yaml", "yml", "toml", "gradle", "sql", "html", "css"
    )
    private val TEXT_EXTENSIONS = setOf("txt", "md", "markdown", "log", "rst", "tex", "ini", "cfg")
    private val DATA_EXTENSIONS = setOf("csv", "tsv", "json", "jsonl")

    private val ACTION_HINTS = listOf(
        "todo", "fixme", "deadline", "submit", "complete", "review",
        "due ", "must ", "remember to", "need to", "assignment", "exam"
    )

    fun classifyFile(displayName: String, mimeType: String): FileCategory {
        val ext = displayName.substringAfterLast('.', "").lowercase(Locale.US)
        val mime = mimeType.lowercase(Locale.US)
        return when {
            mime == "application/pdf" || ext == "pdf" -> FileCategory.PDF
            mime.startsWith("image/") || ext in setOf("png", "jpg", "jpeg", "webp", "gif", "bmp") -> FileCategory.IMAGE
            ext in DATA_EXTENSIONS || mime == "application/json" || mime == "text/csv" -> FileCategory.CSV_JSON
            ext in CODE_EXTENSIONS -> FileCategory.CODE
            ext in TEXT_EXTENSIONS || mime.startsWith("text/") -> FileCategory.TEXT
            else -> FileCategory.OTHER
        }
    }

    fun extractTextFromStream(
        input: InputStream,
        category: FileCategory,
        maxBytes: Int = MAX_READ_BYTES
    ): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var remaining = maxBytes
        while (remaining > 0) {
            val read = input.read(buf, 0, minOf(buf.size, remaining))
            if (read <= 0) break
            out.write(buf, 0, read)
            remaining -= read
        }
        val raw = out.toString(Charsets.UTF_8.name())
        return if (category == FileCategory.CODE || category == FileCategory.CSV_JSON || category == FileCategory.TEXT) {
            raw.replace("\r\n", "\n")
        } else {
            raw.replace("\r\n", "\n")
        }
    }

    fun inspectDocument(
        context: Context,
        uri: Uri,
        maxPreviewChars: Int = 12_000
    ): InspectedFile {
        val appCtx = context.applicationContext
        val resolver = appCtx.contentResolver
        runCatching {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        var displayName = uri.lastPathSegment?.substringAfterLast('/').orEmpty().ifBlank { "Document" }
        var sizeBytes = 0L
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) c.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) sizeBytes = c.getLong(sizeIdx).coerceAtLeast(0L)
                }
            }
        }
        val mimeType = runCatching { resolver.getType(uri).orEmpty() }.getOrDefault("")
        val category = classifyFile(displayName, mimeType)

        var textPreview = ""
        var lineCount = 0
        var wordCount = 0
        var pdfPages = 0

        when (category) {
            FileCategory.TEXT, FileCategory.CODE, FileCategory.CSV_JSON -> {
                runCatching {
                    resolver.openInputStream(uri)?.use { stream ->
                        val full = extractTextFromStream(stream, category)
                        lineCount = if (full.isEmpty()) 0 else full.count { it == '\n' } + 1
                        wordCount = full.split(Regex("\\s+")).count { it.isNotBlank() }
                        textPreview = full.take(maxPreviewChars)
                    }
                }
            }
            FileCategory.PDF -> {
                runCatching {
                    resolver.openFileDescriptor(uri, "r")?.use { pfd ->
                        PdfRenderer(pfd).use { renderer ->
                            pdfPages = renderer.pageCount
                        }
                    }
                }
            }
            else -> Unit
        }

        val inspected = InspectedFile(
            uriString = uri.toString(),
            displayName = displayName,
            mimeType = mimeType,
            sizeBytes = sizeBytes,
            category = category,
            textPreview = textPreview,
            lineCount = lineCount,
            wordCount = wordCount,
            pdfPageCount = pdfPages
        )
        recordRecent(
            appCtx,
            RecentFileEntry(
                uriString = inspected.uriString,
                displayName = inspected.displayName,
                mimeType = inspected.mimeType,
                sizeBytes = inspected.sizeBytes,
                category = inspected.category,
                lastOpenedMs = inspected.lastOpenedMs
            )
        )
        return inspected
    }

    fun renderPdfPagePreview(
        context: Context,
        uri: Uri,
        pageIndex: Int = 0,
        maxWidth: Int = 960
    ): Bitmap? = runCatching {
        context.applicationContext.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                if (renderer.pageCount <= 0) return@use null
                val safeIdx = pageIndex.coerceIn(0, renderer.pageCount - 1)
                renderer.openPage(safeIdx).use { page ->
                    val scale = (maxWidth.toFloat() / page.width.coerceAtLeast(1)).coerceIn(0.5f, 2.0f)
                    val w = (page.width * scale).toInt().coerceAtLeast(1)
                    val h = (page.height * scale).toInt().coerceAtLeast(1)
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    bmp.eraseColor(android.graphics.Color.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bmp
                }
            }
        }
    }.getOrNull()

    /**
     * Deterministic offline document summarizer — extracts headline, high-signal lines,
     * and action items without making fabricated cloud AI claims.
     */
    fun summarizeTextLocally(fileName: String, text: String): DocumentSummary {
        val lines = text.lineSequence()
            .map { it.trim() }
            .filter { it.length >= 4 }
            .toList()
        val words = text.split(Regex("\\s+")).count { it.isNotBlank() }
        if (lines.isEmpty()) {
            return DocumentSummary(
                headline = fileName.ifBlank { "Document" },
                keyPoints = emptyList(),
                actionItems = emptyList(),
                wordCount = 0,
                charCount = text.length
            )
        }

        val headline = lines.firstOrNull { it.startsWith("#") }
            ?.removePrefix("#")?.trim()
            ?.ifBlank { null }
            ?: lines.first().take(120)

        val actionItems = lines
            .filter { line ->
                val low = line.lowercase(Locale.US)
                ACTION_HINTS.any { low.contains(it) }
            }
            .map { it.removePrefix("-").removePrefix("*").trim().take(160) }
            .distinct()
            .take(5)

        val keyPoints = lines
            .filterNot { it.equals(headline, ignoreCase = true) || it.removePrefix("#").trim().equals(headline, ignoreCase = true) }
            .sortedByDescending { line ->
                var score = 0
                if (line.startsWith("-") || line.startsWith("*") || line.startsWith("#")) score += 4
                if (line.any { it.isDigit() }) score += 3
                if (line.contains(":") || line.contains("=")) score += 3
                if (line.length in 24..180) score += 4
                score
            }
            .map { it.removePrefix("-").removePrefix("*").removePrefix("#").trim().take(180) }
            .distinct()
            .take(5)

        return DocumentSummary(
            headline = headline.take(140),
            keyPoints = keyPoints,
            actionItems = actionItems,
            wordCount = words,
            charCount = text.length
        )
    }

    fun searchWithinText(text: String, query: String, maxHits: Int = 15): List<FileMatchHit> {
        val q = query.trim().lowercase(Locale.US)
        if (q.isEmpty() || text.isEmpty()) return emptyList()
        val hits = mutableListOf<FileMatchHit>()
        text.lineSequence().forEachIndexed { idx, line ->
            if (hits.size >= maxHits) return@forEachIndexed
            if (line.lowercase(Locale.US).contains(q)) {
                hits += FileMatchHit(
                    lineNumber = idx + 1,
                    snippet = line.trim().take(180)
                )
            }
        }
        return hits
    }

    /** Saves a local file summary into KairosWikiStore so it is searchable in Memory Palace. */
    fun saveSummaryToWiki(context: Context, fileName: String, summary: DocumentSummary): String {
        val slug = KairosWikiStore.sanitizeSlug("file_${fileName.substringBeforeLast('.')}")
        val markdown = buildString {
            appendLine("# ${summary.headline}")
            appendLine()
            appendLine("Source file: $fileName (${summary.wordCount} words)")
            if (summary.keyPoints.isNotEmpty()) {
                appendLine()
                appendLine("## Key Points")
                summary.keyPoints.forEach { appendLine("- $it") }
            }
            if (summary.actionItems.isNotEmpty()) {
                appendLine()
                appendLine("## Action Items")
                summary.actionItems.forEach { appendLine("- [ ] $it") }
            }
        }.trim()
        KairosWikiStore.getInstance(context).saveWikiPage(
            slug = slug,
            title = summary.headline,
            keywords = "$fileName ${summary.headline}",
            markdown = markdown
        )
        return "$slug.md"
    }

    /** Creates real tasks in TaskRepository from detected action items. */
    fun createTasksFromActionItems(
        context: Context,
        fileName: String,
        summary: DocumentSummary
    ): Int {
        val repo = TaskRepository.getInstance(context)
        var created = 0
        summary.actionItems.take(5).forEach { action ->
            repo.addTask(
                title = action.take(140),
                notes = "Extracted from file: $fileName",
                priority = TaskPriority.MEDIUM
            )
            created++
        }
        return created
    }

    fun loadRecentFiles(context: Context): List<RecentFileEntry> {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_RECENT, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val uriStr = o.optString("uriString").trim()
                    if (uriStr.isEmpty()) continue
                    val cat = runCatching {
                        FileCategory.valueOf(o.optString("category", FileCategory.OTHER.name))
                    }.getOrDefault(FileCategory.OTHER)
                    add(
                        RecentFileEntry(
                            uriString = uriStr,
                            displayName = o.optString("displayName", "Document"),
                            mimeType = o.optString("mimeType"),
                            sizeBytes = o.optLong("sizeBytes", 0L),
                            category = cat,
                            lastOpenedMs = o.optLong("lastOpenedMs", 0L)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun clearRecentFiles(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_RECENT)
            .apply()
    }

    private fun recordRecent(context: Context, entry: RecentFileEntry) {
        val next = (listOf(entry) + loadRecentFiles(context).filterNot { it.uriString == entry.uriString })
            .take(MAX_RECENT)
        val arr = JSONArray().apply {
            next.forEach { item ->
                put(
                    JSONObject().apply {
                        put("uriString", item.uriString)
                        put("displayName", item.displayName)
                        put("mimeType", item.mimeType)
                        put("sizeBytes", item.sizeBytes)
                        put("category", item.category.name)
                        put("lastOpenedMs", item.lastOpenedMs)
                    }
                )
            }
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RECENT, arr.toString())
            .apply()
    }
}
