package com.kairos.agent.skills

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.kairos.agent.core.DebugLog
import com.kairos.agent.device.DeviceIntents

data class EmailActionResult(
    val ok: Boolean,
    val mode: String,
    val detail: String
)

/**
 * Optional provider hook for IMAP or Gmail REST reading/editing when credentials are configured
 * in `SharedPreferences` (`kairos_email_prefs`). Falls back gracefully to opening Zoho Mail / Gmail.
 */
interface EmailProvider {
    fun isConfigured(context: Context): Boolean
    suspend fun readUnreadSubjects(context: Context, maxItems: Int = 5): Result<List<String>>
    suspend fun saveDraft(context: Context, to: String, subject: String, body: String): Result<String>
}

object SharedPrefsEmailConfig {
    private const val PREFS_NAME = "kairos_email_prefs"
    private const val KEY_IMAP_HOST = "imap_host"
    private const val KEY_USER_EMAIL = "user_email"
    private const val KEY_TOKEN = "auth_token"

    fun isConfigured(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val host = prefs.getString(KEY_IMAP_HOST, null).orEmpty().trim()
        val user = prefs.getString(KEY_USER_EMAIL, null).orEmpty().trim()
        val token = prefs.getString(KEY_TOKEN, null).orEmpty().trim()
        return host.isNotBlank() && user.isNotBlank() && token.isNotBlank()
    }
}

/**
 * Zero-OAuth Email Compose / Write / Edit / Read skill.
 * - `frame.email_compose` / `frame.email_write` / `frame.email_edit`: opens Zoho Mail / Gmail pre-filled
 *   via `Intent.ACTION_SENDTO` (`mailto:`) with `Intent.ACTION_SEND` fallback.
 * - `frame.email_read`: queries optional [EmailProvider] if configured; otherwise opens the mail app.
 */
object EmailSkill {
    @Volatile
    var provider: EmailProvider? = null

    fun composeOrEdit(
        context: Context,
        to: String = "",
        subject: String = "",
        body: String = "",
        isEdit: Boolean = false
    ): EmailActionResult {
        val cleanTo = to.trim()
        val cleanSubject = subject.trim()
        val cleanBody = body.trim()

        val sendToOk = runCatching {
            val mailUri = Uri.parse(
                if (cleanTo.isNotEmpty()) "mailto:${Uri.encode(cleanTo)}" else "mailto:"
            )
            val intent = Intent(Intent.ACTION_SENDTO, mailUri).apply {
                if (cleanSubject.isNotEmpty()) putExtra(Intent.EXTRA_SUBJECT, cleanSubject)
                if (cleanBody.isNotEmpty()) putExtra(Intent.EXTRA_TEXT, cleanBody)
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)

        if (sendToOk) {
            val label = if (isEdit) "draft to edit" else "draft"
            val msg = "Opened email $label${if (cleanTo.isNotEmpty()) " for $cleanTo" else ""} — review and tap Send."
            DebugLog.info("EmailSkill", "ACTION_SENDTO ok to=$cleanTo edit=$isEdit")
            return EmailActionResult(true, if (isEdit) "edit" else "write", msg)
        }

        // Fallback: ACTION_SEND text/plain
        val sendOk = runCatching {
            val fallback = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                if (cleanTo.isNotEmpty()) putExtra(Intent.EXTRA_EMAIL, arrayOf(cleanTo))
                if (cleanSubject.isNotEmpty()) putExtra(Intent.EXTRA_SUBJECT, cleanSubject)
                if (cleanBody.isNotEmpty()) putExtra(Intent.EXTRA_TEXT, cleanBody)
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(fallback, "Open email app").apply {
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            true
        }.getOrDefault(false)

        return if (sendOk) {
            EmailActionResult(true, if (isEdit) "edit" else "write", "Opened email composer for review.")
        } else {
            EmailActionResult(false, "error", "No email app (Zoho Mail / Gmail) available.")
        }
    }

    suspend fun readUnreadOrOpenApp(context: Context): EmailActionResult {
        val activeProvider = provider
        if (activeProvider != null && activeProvider.isConfigured(context)) {
            val res = activeProvider.readUnreadSubjects(context, maxItems = 5)
            res.onSuccess { subjects ->
                val summary = if (subjects.isEmpty()) {
                    "No unread emails."
                } else {
                    "Unread emails: ${subjects.joinToString("; ")}."
                }
                return EmailActionResult(true, "read_provider", summary)
            }.onFailure { err ->
                DebugLog.warn("EmailSkill", "EmailProvider read failed: ${err.message}")
            }
        }

        // Graceful fallback: open Zoho Mail or Gmail directly without requiring OAuth setup
        val mailPkgs = listOf("com.zoho.mail", "com.google.android.gm")
        val opened = mailPkgs.firstOrNull { DeviceIntents.openApp(context, it) } != null
        return if (opened) {
            EmailActionResult(
                true,
                "open_mail_app",
                "Opened your mail app (configure IMAP/REST credentials to read unread subjects automatically)."
            )
        } else {
            composeOrEdit(context, isEdit = false)
        }
    }
}
