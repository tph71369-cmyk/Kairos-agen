package com.kairos.agent.device

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.kairos.agent.core.DebugLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ScreenshotStatus(
    val lastSavedUri: String? = null,
    val lastSavedPath: String? = null,
    val lastSavedAtMs: Long = 0L,
    val lastError: String? = null,
    val savedCount: Int = 0
)

sealed class ScreenshotSaveResult {
    data class Saved(val uri: Uri, val displayPath: String, val sizeBytes: Long) : ScreenshotSaveResult()
    data class Debounced(val reason: String) : ScreenshotSaveResult()
    data class Error(val reason: String) : ScreenshotSaveResult()
}

/**
 * Single source of truth for saving screenshots to `Pictures/Kairos` via MediaStore.
 * Guarantees IS_PENDING -> 0 publishing, orphan cleanup on failure, duplicate debouncing,
 * and truthful URI/error reporting.
 */
object ScreenshotSaver {

    const val RELATIVE_SUBDIR = "Kairos"
    const val DEFAULT_DEBOUNCE_MS = 1_500L

    private val _status = MutableStateFlow(ScreenshotStatus())
    val status: StateFlow<ScreenshotStatus> = _status.asStateFlow()

    @Volatile
    private var lastSaveAttemptMs: Long = 0L

    @Volatile
    var clockMs: () -> Long = { System.currentTimeMillis() }

    fun resetDebounceForTests() {
        lastSaveAttemptMs = 0L
        _status.value = ScreenshotStatus()
    }

    fun shouldDebounce(nowMs: Long = clockMs(), debounceMs: Long = DEFAULT_DEBOUNCE_MS): Boolean {
        val elapsed = nowMs - lastSaveAttemptMs
        return lastSaveAttemptMs > 0L && elapsed in 0 until debounceMs
    }

    fun saveBitmap(
        context: Context,
        bitmap: Bitmap,
        tag: String = "kairos",
        debounceMs: Long = DEFAULT_DEBOUNCE_MS
    ): ScreenshotSaveResult {
        val nowMs = clockMs()
        if (shouldDebounce(nowMs, debounceMs)) {
            val msg = "Skipped duplicate screenshot within ${debounceMs}ms"
            DebugLog.info("ScreenshotSaver", msg)
            return ScreenshotSaveResult.Debounced(msg)
        }
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            val reason = "Invalid or recycled bitmap"
            recordError(reason)
            return ScreenshotSaveResult.Error(reason)
        }
        lastSaveAttemptMs = nowMs

        val safeTag = tag.lowercase(Locale.US).replace(Regex("[^a-z0-9_-]"), "_").take(24).ifBlank { "kairos" }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(nowMs))
        val fileName = "${safeTag}_${stamp}.png"
        val relativePath = "${Environment.DIRECTORY_PICTURES}/$RELATIVE_SUBDIR"

        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            put(MediaStore.Images.Media.DATE_ADDED, nowMs / 1000L)
            put(MediaStore.Images.Media.DATE_TAKEN, nowMs)
        }

        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }

        var insertedUri: Uri? = null
        return try {
            val uri = resolver.insert(collection, values)
                ?: throw IOException("MediaStore returned null URI")
            insertedUri = uri

            var bytesWritten = 0L
            resolver.openOutputStream(uri)?.use { out ->
                val countingOut = CountingOutputStream(out)
                val ok = bitmap.compress(Bitmap.CompressFormat.PNG, 100, countingOut)
                if (!ok) throw IOException("Bitmap.compress(PNG) returned false")
                countingOut.flush()
                bytesWritten = countingOut.count
            } ?: throw IOException("Unable to open output stream for $uri")

            if (bytesWritten <= 0L) {
                throw IOException("Screenshot output stream wrote 0 bytes")
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val publish = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                resolver.update(uri, publish, null, null)
            }

            val displayPath = "$relativePath/$fileName"
            val current = _status.value
            _status.value = ScreenshotStatus(
                lastSavedUri = uri.toString(),
                lastSavedPath = displayPath,
                lastSavedAtMs = nowMs,
                lastError = null,
                savedCount = current.savedCount + 1
            )
            DebugLog.info("ScreenshotSaver", "Saved PNG ($bytesWritten bytes) to $displayPath ($uri)")
            ScreenshotSaveResult.Saved(uri = uri, displayPath = displayPath, sizeBytes = bytesWritten)
        } catch (t: Throwable) {
            insertedUri?.let { orphan ->
                runCatching { resolver.delete(orphan, null, null) }
            }
            val reason = t.message?.take(140) ?: t::class.simpleName ?: "save_failed"
            recordError(reason)
            DebugLog.warn("ScreenshotSaver", "Failed saving screenshot: $reason")
            ScreenshotSaveResult.Error(reason)
        }
    }

    fun recordError(reason: String) {
        val current = _status.value
        _status.value = current.copy(lastError = reason)
    }

    fun buildOpenImageIntent(uri: Uri): Intent =
        Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "image/png")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun buildOpenLastScreenshotIntent(context: Context): Intent? {
        val uriStr = _status.value.lastSavedUri ?: return null
        val uri = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return null
        return buildOpenImageIntent(uri).takeIf { intent ->
            intent.resolveActivity(context.packageManager) != null
        } ?: buildOpenImageIntent(uri)
    }

    private class CountingOutputStream(private val delegate: java.io.OutputStream) : java.io.OutputStream() {
        var count: Long = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            count += 1L
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            count += len.toLong()
        }

        override fun flush() = delegate.flush()
        override fun close() = delegate.close()
    }
}
