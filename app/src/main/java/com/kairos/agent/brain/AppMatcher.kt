package com.kairos.agent.brain

import android.content.Context
import android.content.Intent
import kotlin.math.max
import kotlin.math.min

data class InstalledApp(
    val label: String,
    val packageName: String
)

sealed interface AppMatchResult {
    data class Exact(val app: InstalledApp) : AppMatchResult
    data class Ambiguous(val candidates: List<InstalledApp>) : AppMatchResult
    data object NotFound : AppMatchResult
}

/**
 * Fuzzy installed-app matcher following Lesson #7 + trailing-word fix:
 * - "open brave rest" resolves to Brave: when the first meaningful word matches an
 *   installed app label with high confidence, trailing low-confidence words are ignored.
 * - Normalization + filler stripping + Levenshtein edit distance + initialism scoring ("LC player" ~ "VLC").
 * - Returns Ambiguous only when top two apps are genuinely close so Kairos asks instead of guessing.
 */
object AppMatcher {

    private val fillerWords = setOf(
        "the", "app", "application", "open", "launch", "player", "please", "now", "for", "me"
    )

    fun listLaunchableApps(context: Context): List<InstalledApp> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return runCatching {
            pm.queryIntentActivities(intent, 0)
                .map { info ->
                    InstalledApp(
                        label = info.loadLabel(pm).toString(),
                        packageName = info.activityInfo.packageName
                    )
                }
                .distinctBy { it.packageName }
                .sortedBy { it.label.lowercase() }
        }.getOrDefault(emptyList())
    }

    fun match(query: String, apps: List<InstalledApp>): AppMatchResult {
        val normQuery = normalize(query)
        if (normQuery.isBlank() || apps.isEmpty()) return AppMatchResult.NotFound

        val compactQuery = stripFillers(normQuery)
        val queryTokens = compactQuery.split(" ").filter { it.isNotBlank() }

        // 1. Direct full-query scoring
        val scored = apps.mapNotNull { app ->
            val score = scoreApp(normQuery, compactQuery, app.label)
            if (score >= 0.45f) app to score else null
        }.sortedByDescending { it.second }

        if (scored.isNotEmpty() && scored[0].second >= 0.96f) {
            return AppMatchResult.Exact(scored[0].first)
        }

        // 2. First-word high-confidence match (handles "open brave rest", "open whatsapp please okay", etc.)
        if (queryTokens.size >= 2) {
            val firstToken = queryTokens.first()
            if (firstToken.length >= 2) {
                val firstScored = apps.mapNotNull { app ->
                    val labelNorm = normalize(app.label)
                    val labelCompact = stripFillers(labelNorm)
                    val labelFirst = labelCompact.substringBefore(" ")
                    val exactWhole = labelCompact == firstToken || labelNorm == firstToken
                    val exactFirst = labelFirst == firstToken && firstToken.length >= 3
                    val simWhole = similarity(firstToken, labelCompact)
                    val simFirst = similarity(firstToken, labelFirst)
                    val s = when {
                        exactWhole -> 1.0f
                        exactFirst -> 0.93f
                        max(simWhole, simFirst) >= 0.85f -> max(simWhole, simFirst) * 0.95f
                        else -> 0f
                    }
                    if (s >= 0.80f) app to s else null
                }.sortedByDescending { it.second }

                if (firstScored.isNotEmpty()) {
                    val top = firstScored[0]
                    val second = firstScored.getOrNull(1)
                    return if (second != null && (top.second - second.second) <= 0.08f && second.second >= 0.88f) {
                        AppMatchResult.Ambiguous(listOf(top.first, second.first))
                    } else {
                        AppMatchResult.Exact(top.first)
                    }
                }
            }
        }

        if (scored.isEmpty()) return AppMatchResult.NotFound
        val top = scored[0]
        val second = scored.getOrNull(1)
        return if (second != null && (top.second - second.second) <= 0.10f) {
            AppMatchResult.Ambiguous(listOf(top.first, second.first))
        } else if (top.second >= 0.56f) {
            AppMatchResult.Exact(top.first)
        } else {
            AppMatchResult.NotFound
        }
    }

    private fun scoreApp(normQuery: String, compactQuery: String, rawLabel: String): Float {
        val normLabel = normalize(rawLabel)
        val compactLabel = stripFillers(normLabel)
        if (normLabel.isEmpty()) return 0f

        if (normLabel == normQuery || (compactLabel.isNotEmpty() && compactLabel == compactQuery)) {
            return 1.0f
        }

        val labelInitials = normLabel.split(" ")
            .filter { it.isNotEmpty() }
            .joinToString("") { it.first().toString() }
        val queryInitials = normQuery.split(" ")
            .filter { it.isNotEmpty() }
            .joinToString("") { it.first().toString() }

        var best = 0f

        if (compactQuery.length >= 2 && compactLabel.contains(compactQuery)) {
            val ratio = compactQuery.length.toFloat() / max(compactLabel.length, 1).toFloat()
            best = max(best, 0.72f + (ratio * 0.22f))
        } else if (compactLabel.length >= 2 && compactQuery.contains(compactLabel)) {
            val ratio = compactLabel.length.toFloat() / max(compactQuery.length, 1).toFloat()
            best = max(best, 0.78f + (ratio * 0.16f))
        }

        val qNoSpaces = normQuery.replace(" ", "")
        val lNoSpaces = normLabel.replace(" ", "")
        if (compactQuery.length >= 2 && compactLabel.length >= 2) {
            best = max(best, similarity(compactQuery, compactLabel))
        }
        if (qNoSpaces.length >= 2 && lNoSpaces.length >= 2) {
            best = max(best, similarity(qNoSpaces, lNoSpaces) * 0.92f)
        }
        if (labelInitials.length >= 2 && (labelInitials == compactQuery || labelInitials == queryInitials)) {
            best = max(best, 0.85f)
        }
        val labelFirst = normLabel.substringBefore(" ")
        if (compactQuery.length >= 2 && labelFirst.length >= 2) {
            val firstSim = similarity(compactQuery, labelFirst)
            if (firstSim >= 0.60f) best = max(best, firstSim * 0.94f)
        }

        return best.coerceIn(0f, 1f)
    }

    private fun normalize(text: String): String =
        text.lowercase()
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun stripFillers(norm: String): String =
        norm.split(" ")
            .filter { it.isNotBlank() && it !in fillerWords }
            .joinToString(" ")
            .ifBlank { norm }

    private fun similarity(a: String, b: String): Float {
        val dist = levenshtein(a, b)
        val maxLen = max(a.length, b.length)
        return if (maxLen == 0) 1f else 1f - (dist.toFloat() / maxLen.toFloat())
    }

    private fun levenshtein(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        val prev = IntArray(n + 1) { it }
        val curr = IntArray(n + 1)
        for (i in 1..m) {
            curr[0] = i
            for (j in 1..n) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(
                    min(curr[j - 1] + 1, prev[j] + 1),
                    prev[j - 1] + cost
                )
            }
            System.arraycopy(curr, 0, prev, 0, n + 1)
        }
        return prev[n]
    }
}
