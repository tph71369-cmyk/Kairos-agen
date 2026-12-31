package com.kairos.agent.skills

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.kairos.agent.core.DebugLog
import java.util.Locale

data class AskAiResult(
    val ok: Boolean,
    val target: String,
    val packageName: String,
    val launchMode: String,
    val clipboardCopied: Boolean,
    val detail: String
)

/**
 * Hands off heavy reasoning, coding, or long explanations directly to the installed
 * Gemini or Claude Android apps instead of burning API credits.
 *
 * Strategy:
 * 1. Copy non-blank prompt to the system clipboard so it is always ready to paste.
 * 2. Force explicit package targeting (`com.google.android.apps.bard` / `com.anthropic.claude`)
 *    with `Intent.ACTION_SEND` (`text/plain`).
 * 3. Fall back only to `getLaunchIntentForPackage` for the same explicit package.
 * 4. NEVER fall back to `googlequicksearchbox` or Chrome/browser search.
 */
object AskInstalledAiSkill {

    const val TARGET_GEMINI = "gemini"
    const val TARGET_CLAUDE = "claude"

    const val PKG_GEMINI = "com.google.android.apps.bard"
    const val PKG_CLAUDE = "com.anthropic.claude"

    private const val WEB_GEMINI = "https://gemini.google.com/app"
    private const val WEB_CLAUDE = "https://claude.ai/new"

    fun normalizeTarget(rawTarget: String): String {
        val low = rawTarget.trim().lowercase(Locale.US)
        return when {
            "claude" in low || "anthropic" in low -> TARGET_CLAUDE
            else -> TARGET_GEMINI
        }
    }

    fun packageForTarget(target: String): String =
        if (normalizeTarget(target) == TARGET_CLAUDE) PKG_CLAUDE else PKG_GEMINI

    fun webUrlForTarget(target: String): String =
        if (normalizeTarget(target) == TARGET_CLAUDE) WEB_CLAUDE else WEB_GEMINI

    fun displayName(target: String): String =
        if (normalizeTarget(target) == TARGET_CLAUDE) "Claude" else "Gemini"

    fun isInstalled(context: Context, target: String): Boolean {
        val pkg = packageForTarget(target)
        return isPackageInstalled(context.packageManager, pkg)
    }

    private fun isPackageInstalled(pm: PackageManager, packageName: String): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, 0)
            }
            true
        }.getOrDefault(false)
    }

    fun sendToApp(
        context: Context,
        target: String,
        prompt: String
    ): AskAiResult {
        val normalized = normalizeTarget(target)
        val pkg = packageForTarget(normalized)
        val label = displayName(normalized)
        val cleanPrompt = prompt.trim()

        val clipboardCopied = if (cleanPrompt.isNotEmpty()) {
            copyToClipboard(context, label, cleanPrompt)
        } else {
            false
        }

        val pm = context.packageManager

        // 1. Prefer targeted text/plain SEND intent when we have a prompt.
        if (cleanPrompt.isNotEmpty()) {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, cleanPrompt)
                setPackage(pkg)
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (canResolve(pm, sendIntent)) {
                val started = runCatching {
                    context.startActivity(sendIntent)
                    true
                }.getOrDefault(false)
                if (started) {
                    val detail = "Sent prompt to $label (also copied to clipboard)."
                    DebugLog.info("AskInstalledAi", "ACTION_SEND ok target=$normalized pkg=$pkg")
                    return AskAiResult(
                        ok = true,
                        target = normalized,
                        packageName = pkg,
                        launchMode = "action_send",
                        clipboardCopied = clipboardCopied,
                        detail = detail
                    )
                }
            }
        }

        // 2. Fallback to launching the installed app directly (prompt already in clipboard).
        val launchIntent = pm.getLaunchIntentForPackage(pkg)?.apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (launchIntent != null) {
            val started = runCatching {
                context.startActivity(launchIntent)
                true
            }.getOrDefault(false)
            if (started) {
                val detail = if (cleanPrompt.isNotEmpty()) {
                    "Opened $label. Prompt copied — paste to send."
                } else {
                    "Opened $label."
                }
                DebugLog.info("AskInstalledAi", "LAUNCH ok target=$normalized pkg=$pkg")
                return AskAiResult(
                    ok = true,
                    target = normalized,
                    packageName = pkg,
                    launchMode = "launch_package",
                    clipboardCopied = clipboardCopied,
                    detail = detail
                )
            }
        }

        // 3. NEVER fall back to googlequicksearchbox / Chrome / browser search.
        val detail = if (cleanPrompt.isNotEmpty()) {
            "$label app ($pkg) is not installed. Prompt copied to clipboard — install $label to hand off directly."
        } else {
            "$label app ($pkg) is not installed."
        }
        DebugLog.warn("AskInstalledAi", "Strict target unavailable (no browser fallback): $detail")
        return AskAiResult(
            ok = false,
            target = normalized,
            packageName = pkg,
            launchMode = "not_installed",
            clipboardCopied = clipboardCopied,
            detail = detail
        )
    }

    private fun copyToClipboard(context: Context, label: String, text: String): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Kairos prompt for $label", text))
            true
        }.getOrDefault(false)
    }

    private fun canResolve(pm: PackageManager, intent: Intent): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(0)) != null
        } else {
            @Suppress("DEPRECATION")
            pm.resolveActivity(intent, 0) != null
        }
    }
}
