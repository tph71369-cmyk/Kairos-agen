package com.kairos.agent.teach

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.kairos.agent.brain.TaskTraceRecord
import com.kairos.agent.brain.TaskTraceStore
import com.kairos.agent.brain.TraceStep
import com.kairos.agent.brain.VerifyState
import com.kairos.agent.core.DebugLog
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.device.DeviceIntents
import com.kairos.agent.device.UiNode
import com.kairos.agent.device.UiSnapshot
import com.kairos.agent.skills.DownloadProgressWatcher
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.util.Locale

data class DownloadMovieSlots(
    val query: String,
    val botChat: String = DEFAULT_MOVIE_BOT_CHAT,
    val linkBot: String = DEFAULT_LINK_BOT,
    val downloaderPkg: String = DEFAULT_DOWNLOADER_PKG,
    val preferSmaller: Boolean = false
) {
    companion object {
        const val SKILL_ID = "download_movie_telegram_1dm"
        const val DEFAULT_MOVIE_BOT_CHAT = "@PeruchazhiX1bot"
        const val DEFAULT_LINK_BOT = "@AdvanceLinkRobot"
        const val DEFAULT_DOWNLOADER_PKG = "idm.internet.download.manager"
        const val TELEGRAM_PKG = "org.telegram.messenger"
    }
}

enum class DownloadMovieOutcome(val wireName: String) {
    STARTED("started"),
    QUERY_SEND_FAILED("query_send_failed"),
    PENDING_1DM_START("pending_1dm_start"),
    NEEDS_USER_CHOICE("needs_user_choice"),
    LINK_READY_NO_1DM_START("link_ready_no_1dm_start"),
    PENDING_CHANNEL_APPROVAL("pending_approval"),
    TARGET_FILE_NOT_FOUND("target_file_not_found"),
    FORWARD_SEND_FAILED("forward_send_failed"),
    FORWARD_BLOCKED("forward_blocked"),
    NO_RESULTS("no_results"),
    BOT_LINK_PENDING("bot_link_pending"),
    LINK_TIMEOUT("link_timeout"),
    INVALID_URL("invalid_url"),
    ACCESSIBILITY_OFF("accessibility_off"),
    FAILED("failed")
}

data class ChatBaseline(
    val signatureCounts: Map<String, Int>,
    val messageCount: Int,
    val clickableCount: Int
)

data class LinkBotBaseline(
    val baselineHash: String,
    val messageSignatures: Set<String>,
    val urlSet: Set<String>
)

sealed class UniqueSelectionOutcome {
    data class Selected(val result: QualitySelectionResult) : UniqueSelectionOutcome()
    data class Ambiguous(val options: List<QualitySelectionResult>) : UniqueSelectionOutcome()
    data object None : UniqueSelectionOutcome()
}

data class CachedBotOption(
    val index: Int,
    val title: String,
    val sizeMb: Double?,
    val qualityTag: String,
    val nodeId: Int?
)

data class TelegramTo1DmResult(
    val ok: Boolean,
    val outcome: DownloadMovieOutcome,
    val summary: String,
    val selectedQualityReason: String = "",
    val gateState: GateState = GateState.NONE,
    val extractedUrl: String = "",
    val exportedTracePath: String = "",
    val trace: TaskTraceRecord? = null
)

/**
 * Parameterized end-to-end `download_movie_telegram_1dm` automation skill.
 *
 * Flow:
 * - Step A (Search): Launch Telegram (optional bot chat), clear composer draft, type `{query}`, send.
 * - Step B (Gate + Candidate Selection): Poll results. Run [ChannelGateHandler] if a channel gate
 *   appears; otherwise score candidates via [QualitySelector] and trigger `/start` or select winner.
 * - Step C (Forward with Fallback): Select delivered file message, forward to `link_bot`, confirm
 *   send. If forwarding is blocked/unavailable, records `forward_blocked` and exits cleanly without
 *   throwing `node not found`.
 * - Step D (Link Extraction & Validation): Wait for `"Your Link Generated!"` (with timeout), extract
 *   `Download:` URL, verify valid `http(s)` URL before switching apps.
 * - Step E (1DM Handoff): Launch 1DM, open Add Link / paste clipboard URL, wait for metadata,
 *   handle duplicate/overwrite prompt if shown, tap `START`.
 *
 * Exports a clean multi-app `.jsonl` trace (`outcome`, `gate_state`, `quality_reason`) to
 * `Downloads/Kairos/` via [TraceJsonlExporter.exportToFile].
 */
class TelegramTo1DmSkill(
    private val context: Context,
    private val traceStore: TaskTraceStore? = null
) {

    companion object {
        const val SKILL_NAME = DownloadMovieSlots.SKILL_ID
        private const val KAIROS_PKG = "com.kairos.mggzbg"
        private const val TELEGRAM_FOCUS_TIMEOUT_MS = 6_000L
        private const val COMPOSER_WAIT_TIMEOUT_MS = 5_000L
        private const val SEND_VERIFY_TIMEOUT_MS = 5_000L
        private const val RESULTS_TIMEOUT_MS = 10_000L
        private const val FORWARD_FIND_TIMEOUT_MS = 1_500L
        private const val FORWARD_POLL_MS = 250L
        private const val SEND_ASSIST_GRACE_MS = 900L
        private const val SEND_DISMISS_WAIT_MS = 700L
        private const val SEND_RETRY_VERIFY_WAIT_MS = 550L
        private const val LINK_GEN_TIMEOUT_MS = 25_000L
        private const val ONE_DM_START_TIMEOUT_MS = 7_500L
        private const val ONE_DM_POLL_MS = 500L
        private const val POLL_INTERVAL_MS = 650L
        const val ONE_DM_PLUS_PKG = "idm.internet.download.manager.plus"
        const val ONE_DM_PKG = "idm.internet.download.manager"
        private const val BOUNDED_RETRIES = 2
        private const val MAX_SEND_ATTEMPTS = 2
        const val SIZE_TOLERANCE_MB = 10.0
        private val oneDmStartLabels = listOf("start", "download", "add", "start download")
        private val requestedQualityRegex = Regex("""\b(2160p|4k|1080p|720p|480p)\b""", RegexOption.IGNORE_CASE)
        private val optionIndexRegex = Regex("""^(?:option|choice|pick|number|no\.?|#)?\s*(\d{1,2})\s*$""", RegexOption.IGNORE_CASE)
        private val optionSizeRegex = Regex("""(\d+(?:[.,]\d+)?)\s*(gb|gib|mb|mib|kb|kib)\b""", RegexOption.IGNORE_CASE)

        @Volatile var lastQueryMovie: String = ""
        @Volatile var cachedOptions: List<CachedBotOption> = emptyList()
        @Volatile var lastBotChat: String = DownloadMovieSlots.DEFAULT_MOVIE_BOT_CHAT
        @Volatile var lastLinkBot: String = DownloadMovieSlots.DEFAULT_LINK_BOT
        @Volatile var lastDownloaderPkg: String = DownloadMovieSlots.DEFAULT_DOWNLOADER_PKG

        fun cachePendingOptions(
            movieQuery: String,
            options: List<QualitySelectionResult>,
            botChat: String,
            linkBot: String,
            downloaderPkg: String
        ): List<CachedBotOption> {
            val cached = options.take(6).mapIndexed { idx, res ->
                val title = res.candidate.text.ifBlank { res.candidate.contentDesc }.trim()
                val sizeMb = res.parsedSizeMb ?: QualitySelector.parseSizeMb(title)
                val qTag = res.resolutionTag.takeIf { it != "unknown" }
                    ?: extractRequestedQuality(title).orEmpty()
                CachedBotOption(
                    index = idx + 1,
                    title = title,
                    sizeMb = sizeMb,
                    qualityTag = qTag,
                    nodeId = res.candidate.nodeId
                )
            }
            lastQueryMovie = movieQuery
            cachedOptions = cached
            lastBotChat = botChat
            lastLinkBot = linkBot
            lastDownloaderPkg = downloaderPkg
            return cached
        }

        fun clearCachedOptions() {
            cachedOptions = emptyList()
            lastQueryMovie = ""
        }

        /** Parses a size token in GB/MB/KB into MB for ±10 MB tolerance matching. */
        fun parseReplySizeMb(raw: String): Double? {
            val m = optionSizeRegex.find(raw) ?: return null
            val num = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
            if (num <= 0.0) return null
            return when (m.groupValues[2].lowercase(Locale.US)) {
                "gb", "gib" -> num * 1024.0
                "mb", "mib" -> num
                "kb", "kib" -> num / 1024.0
                else -> null
            }
        }

        /**
         * Matches a follow-up user reply (e.g. "959 MB", "956MB", "option 2", "720p") against
         * [options] cached from the last `NEEDS_CHOICE` result without re-querying Telegram.
         */
        fun matchCachedOption(
            userReply: String,
            options: List<CachedBotOption> = cachedOptions
        ): CachedBotOption? {
            if (options.isEmpty()) return null
            val trimmed = userReply.trim().trimEnd('.', '!', '?')
            if (trimmed.isEmpty()) return null

            // 1. Explicit option index ("option 2", "#2", "2")
            optionIndexRegex.matchEntire(trimmed)?.let { m ->
                val idx = m.groupValues[1].toIntOrNull()
                if (idx != null && idx in 1..options.size) {
                    return options[idx - 1]
                }
            }

            // 2. Size filter with ±10 MB tolerance (e.g. 956 MB matches 959.65 MB)
            parseReplySizeMb(trimmed)?.let { targetMb ->
                val sizeHit = options
                    .mapNotNull { opt ->
                        val optMb = opt.sizeMb ?: return@mapNotNull null
                        val diff = kotlin.math.abs(optMb - targetMb)
                        if (diff <= SIZE_TOLERANCE_MB) opt to diff else null
                    }
                    .minByOrNull { it.second }
                    ?.first
                if (sizeHit != null) return sizeHit
            }

            // 3. Explicit quality token ("720p", "1080p", "4k")
            extractRequestedQuality(trimmed)?.let { reqQ ->
                val qMatches = options.filter { opt ->
                    opt.qualityTag.equals(reqQ, ignoreCase = true) ||
                        normalizeForMatch(opt.title).contains(reqQ) ||
                        (reqQ == "2160p" && normalizeForMatch(opt.title).contains("4k"))
                }
                if (qMatches.isNotEmpty()) return qMatches.first()
            }

            // 4. Distinctive title token match (requires at least one non-generic token >= 3 chars)
            val normReply = normalizeForMatch(trimmed)
            val rTokens = normReply.split(" ").filter { it.length >= 3 && it !in titleStopwords }
            if (rTokens.isNotEmpty()) {
                val best = options.map { opt ->
                    val normTitle = normalizeForMatch(opt.title)
                    opt to rTokens.count { it in normTitle }
                }.filter { it.second > 0 }.maxByOrNull { it.second }
                if (best != null) return best.first
            }
            return null
        }
        private val titleStopwords = setOf("the", "a", "an", "movie", "film", "in", "on", "of", "for", "to", "and")
        private val composerPlaceholders = setOf("message", "type a message", "text message", "write a message")
        private val ignoredChromeLabels = setOf(
            "send", "attach", "emoji", "voice message", "message", "search",
            "navigate up", "back", "more options", "record", "stickers",
            "cancel", "not now", "update", "join", "join channel", "request to join",
            "mute", "unmute", "start", "restart", "bot menu", "open menu"
        )

        private val httpUrlRegex = Regex("""https?://[^\s"'<>()]+""", RegexOption.IGNORE_CASE)
        private val downloadLabelUrlRegex = Regex(
            """download\s*[:\-]?\s*(https?://[^\s"'<>()]+)""",
            RegexOption.IGNORE_CASE
        )
        private val forwardBlockedKeywords = listOf(
            "forwarding not allowed",
            "forwarding is not allowed",
            "forward is disabled",
            "can't forward",
            "cannot forward",
            "saving content is restricted",
            "copying and forwarding",
            "copying or forwarding",
            "protected content"
        )
        private val forwardControlLabels = listOf(
            "forward",
            "forward message",
            "share",
            "share message",
            "share link"
        )
        private val overflowLabels = listOf("more options", "more", "menu")
        private val duplicatePromptKeywords = listOf(
            "already exists",
            "duplicate",
            "overwrite",
            "replace existing",
            "redownload",
            "re-download"
        )
        private val duplicateConfirmLabels = listOf(
            "overwrite",
            "replace",
            "download again",
            "yes",
            "ok"
        )
        private val mediaQualityRegex = Regex(
            """\b(2160p|4k|1080p|720p|480p|fhd|hd|hevc|x265|x264|web-?dl|blu-?ray|remux|cam|hdcam|ts|mkv|mp4|mb|gb|start|download)\b""",
            RegexOption.IGNORE_CASE
        )
        private val movieCommandPatterns = listOf(
            Regex("""^download_movie_telegram_1dm\s+(.+)$""", RegexOption.IGNORE_CASE),
            Regex("""^(?:please\s+)?(?:download|downalod|get)\s+(?:movie\s+)?(.+?)\s+(?:from|via|in|on)\s+telegram\s+(?:to|with|using|via|in)\s+1dm\+?\.?$""", RegexOption.IGNORE_CASE),
            Regex("""^(?:please\s+)?(?:download|downalod|get)\s+(?:movie\s+)?(.+?)\s+(?:from|via|in|on)\s+telegram\.?$""", RegexOption.IGNORE_CASE),
            Regex("""^(?:please\s+)?(?:download|downalod|get)\s+movie\s+(.+?)(?:\s+(?:from|on|in)\s+telegram)?\.?$""", RegexOption.IGNORE_CASE)
        )

        /**
         * Parses an explicit Telegram-to-1DM movie download command into [DownloadMovieSlots],
         * honoring optional `"small"` / `"smaller"` flags.
         */
        fun parseCommand(rawInput: String): DownloadMovieSlots? {
            val trimmed = rawInput.trim().trimEnd('.', '!', '?')
            if (trimmed.isEmpty()) return null
            val preferSmaller = Regex("""\b(small|smaller|compact|low\s+size)\b""", RegexOption.IGNORE_CASE)
                .containsMatchIn(trimmed)
            for (pattern in movieCommandPatterns) {
                val match = pattern.matchEntire(trimmed) ?: continue
                val rawQuery = match.groupValues[1]
                    .replace(Regex("""\b(small|smaller|compact|low\s+size)\b""", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("""\s+"""), " ")
                    .trim()
                if (rawQuery.length >= 2) {
                    return DownloadMovieSlots(query = rawQuery, preferSmaller = preferSmaller)
                }
            }
            return null
        }

        /**
         * Extracts the generated download URL from screen text lines, prioritizing an explicit
         * `Download:` line and falling back to the last valid `http(s)` URL.
         */
        fun extractDownloadUrl(screenTexts: List<String>): String? {
            val joined = screenTexts.joinToString("\n")
            downloadLabelUrlRegex.findAll(joined).firstOrNull()?.let { m ->
                val clean = m.groupValues[1].trimEnd('.', ',', ';', ')', ']')
                if (isValidHttpUrl(clean)) return clean
            }
            return httpUrlRegex.findAll(joined)
                .map { it.value.trimEnd('.', ',', ';', ')', ']') }
                .firstOrNull { url ->
                    val low = url.lowercase(Locale.US)
                    !low.contains("t.me/") && !low.contains("telegram.me/") && isValidHttpUrl(url)
                }
        }

        /** Strict `http://` or `https://` URL check with non-empty host. */
        fun isValidHttpUrl(raw: String): Boolean {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return false
            return runCatching {
                val uri = URI(trimmed)
                val scheme = uri.scheme?.lowercase(Locale.US)
                (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
            }.getOrDefault(false)
        }

        /** Detects whether forwarding is restricted or unavailable from visible screen labels. */
        fun isForwardBlocked(screenTexts: List<String>): Boolean {
            val blob = screenTexts.joinToString(" ").lowercase(Locale.US)
            return forwardBlockedKeywords.any { it in blob }
        }

        /** Checks whether Telegram's forward sheet (recipient picker / caption + send bar) is still visible. */
        fun isForwardSheetVisible(screenTexts: List<String>): Boolean {
            val blob = screenTexts.joinToString(" ").lowercase(Locale.US)
            return blob.contains("forward to") ||
                blob.contains("forward message") ||
                blob.contains("write a comment") ||
                blob.contains("add a caption")
        }

        /** Resolves installed 1DM package in order: `idm.internet.download.manager.plus`, then `idm.internet.download.manager`. */
        fun resolveInstalled1DmPackage(context: Context): String? {
            val pm = context.packageManager
            for (pkg in listOf(ONE_DM_PLUS_PKG, ONE_DM_PKG)) {
                val installed = runCatching { pm.getPackageInfo(pkg, 0); true }.getOrDefault(false)
                if (installed) return pkg
            }
            return null
        }

        /**
         * Hands a validated URL off to the resolved 1DM package via `Intent.ACTION_VIEW` (`FLAG_ACTIVITY_NEW_TASK`),
         * falling back to launching 1DM with clipboard populated if the view intent isn't handled.
         */
        fun dispatchUrlTo1Dm(
            context: Context,
            url: String,
            resolvedPkg: String? = resolveInstalled1DmPackage(context),
            fileNameHint: String = ""
        ): Pair<Boolean, String> {
            DeviceIntents.writeClipboard(context, url)
            val pkg = resolvedPkg ?: ONE_DM_PKG
            val viewOk = runCatching {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (fileNameHint.isNotBlank()) putExtra("title", fileNameHint)
                }
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (viewOk) return true to "queued via ACTION_VIEW ($pkg)"

            val launchOk = runCatching {
                val launch = context.packageManager.getLaunchIntentForPackage(pkg)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                } ?: return@runCatching false
                context.startActivity(launch)
                true
            }.getOrDefault(false)
            return if (launchOk) {
                true to "launched $pkg with clipboard URL"
            } else {
                DeviceIntents.openUrlInDownloadManager(context, url, preferredAppHint = "1DM")
            }
        }

        /** Normalizes text for deterministic movie-title matching. */
        fun normalizeForMatch(raw: String): String = raw
            .lowercase(Locale.US)
            .replace(Regex("""[^a-z0-9]+"""), " ")
            .trim()

        /** Extracts an optional explicit resolution token (e.g. `720p`, `1080p`, `4k`). */
        fun extractRequestedQuality(raw: String): String? {
            val hit = requestedQualityRegex.find(raw)?.value?.lowercase(Locale.US) ?: return null
            return if (hit == "4k") "2160p" else hit
        }

        private fun coreMovieTokens(query: String): List<String> {
            val strippedQuality = query.replace(requestedQualityRegex, " ")
            val tokens = normalizeForMatch(strippedQuality)
                .split(" ")
                .filter { it.length >= 2 && it !in titleStopwords }
            return if (tokens.isNotEmpty()) tokens else normalizeForMatch(query).split(" ").filter { it.isNotBlank() }
        }

        private fun nodeSignature(text: String, desc: String): String =
            "${normalizeForMatch(text)}|${normalizeForMatch(desc)}"

        /** Snapshots visible non-editable chat nodes and clickable count BEFORE sending the query. */
        fun snapshotChatBaseline(snap: UiSnapshot): ChatBaseline {
            val counts = mutableMapOf<String, Int>()
            var msgCount = 0
            var clickCount = 0
            for (node in snap.nodes) {
                if (node.editable || node.className.contains("EditText", ignoreCase = true)) continue
                val text = node.text.trim()
                val desc = node.contentDescription.trim()
                if (text.isEmpty() && desc.isEmpty()) continue
                val sig = nodeSignature(text, desc)
                counts[sig] = (counts[sig] ?: 0) + 1
                msgCount++
                if (node.clickable) clickCount++
            }
            return ChatBaseline(signatureCounts = counts, messageCount = msgCount, clickableCount = clickCount)
        }

        /** Verifies BOTH that the composer EditText is empty AND a new outgoing text node matching the query appeared. */
        fun isQuerySentVerified(snap: UiSnapshot, query: String, baseline: ChatBaseline): Boolean {
            val editText = snap.nodes
                .filter { it.editable || it.className.contains("EditText", ignoreCase = true) }
                .maxByOrNull { it.bounds.bottom }
            val inputVal = editText?.text?.trim()?.lowercase(Locale.US).orEmpty()
            val inputEmpty = editText == null || inputVal.isEmpty() || inputVal in composerPlaceholders
            if (!inputEmpty) return false

            val normQuery = normalizeForMatch(query)
            if (normQuery.isEmpty()) return false
            val qTokens = coreMovieTokens(query)
            val seenCounts = mutableMapOf<String, Int>()
            for (node in snap.nodes) {
                if (node.editable || node.className.contains("EditText", ignoreCase = true)) continue
                val text = node.text.trim()
                val desc = node.contentDescription.trim()
                if (text.isEmpty() && desc.isEmpty()) continue
                val sig = nodeSignature(text, desc)
                val seen = (seenCounts[sig] ?: 0) + 1
                seenCounts[sig] = seen
                val prev = baseline.signatureCounts[sig] ?: 0
                if (seen <= prev) continue // Skip pre-existing message
                val normNode = normalizeForMatch("$text $desc")
                val matchesQuery = normNode.contains(normQuery) ||
                    (qTokens.isNotEmpty() && qTokens.all { it in normNode })
                if (matchesQuery) return true
            }
            return false
        }

        /**
         * Extracts ONLY new bot reply candidates that were NOT present in [baseline] and match
         * the normalized movie name (+ optional requested quality). Never returns old messages
         * or unrelated clickable rows.
         */
        fun extractNewMatchingCandidates(
            snap: UiSnapshot,
            query: String,
            baseline: ChatBaseline,
            requestedQuality: String? = extractRequestedQuality(query)
        ): List<QualityCandidate> {
            val qTokens = coreMovieTokens(query)
            if (qTokens.isEmpty()) return emptyList()
            val normQuery = normalizeForMatch(coreMovieTokens(query).joinToString(" "))
            val reqQ = requestedQuality?.lowercase(Locale.US)

            val seenCounts = mutableMapOf<String, Int>()
            var outgoingBubbleSkipped = false
            val matched = mutableListOf<QualityCandidate>()

            for (node in snap.nodes) {
                if (node.editable || node.className.contains("EditText", ignoreCase = true)) continue
                val text = node.text.trim()
                val desc = node.contentDescription.trim()
                val combined = "$text $desc".trim()
                if (combined.length < 3) continue
                val sig = nodeSignature(text, desc)
                val seen = (seenCounts[sig] ?: 0) + 1
                seenCounts[sig] = seen
                val prevCount = baseline.signatureCounts[sig] ?: 0
                if (seen <= prevCount) continue // Strict baseline guard: never scan old messages

                val lowText = text.lowercase(Locale.US)
                val lowDesc = desc.lowercase(Locale.US)
                if (lowText in ignoredChromeLabels || lowDesc in ignoredChromeLabels) continue

                val normNode = normalizeForMatch(combined)
                // Skip our own newly sent outgoing query bubble (exact match with no extra bot metadata/buttons).
                if (!outgoingBubbleSkipped && normNode == normQuery && !node.clickable) {
                    outgoingBubbleSkipped = true
                    continue
                }

                val tokenHits = qTokens.count { it in normNode }
                val requiredHits = if (qTokens.size <= 2) qTokens.size else kotlin.math.ceil(qTokens.size * 0.6).toInt()
                if (tokenHits < requiredHits) continue

                if (reqQ != null) {
                    val hasReqQuality = normNode.contains(reqQ) ||
                        (reqQ == "2160p" && normNode.contains("4k"))
                    if (!hasReqQuality && !node.clickable) continue
                }

                matched.add(
                    QualityCandidate(
                        id = "node_${node.id}",
                        text = text,
                        contentDesc = desc,
                        buttonLabel = if (node.clickable) text.ifBlank { desc } else "",
                        nodeId = node.id
                    )
                )
            }
            // Prefer clickable inline buttons / file rows when present.
            val clickableOnly = matched.filter { it.buttonLabel.isNotBlank() }
            return if (clickableOnly.isNotEmpty()) clickableOnly else matched
        }

        /**
         * Resolves a unique winner from new movie-matching candidates.
         * Stops with [UniqueSelectionOutcome.Ambiguous] instead of clicking a random file when
         * multiple candidates match without a clear unique winner.
         */
        fun resolveUniqueCandidate(
            candidates: List<QualityCandidate>,
            query: String,
            requestedQuality: String? = extractRequestedQuality(query),
            preferSmaller: Boolean = false
        ): UniqueSelectionOutcome {
            if (candidates.isEmpty()) return UniqueSelectionOutcome.None
            val reqQ = requestedQuality?.lowercase(Locale.US)
            val filtered = if (reqQ != null) {
                val qMatches = candidates.filter { c ->
                    val norm = normalizeForMatch(c.combinedText)
                    norm.contains(reqQ) || (reqQ == "2160p" && norm.contains("4k"))
                }
                if (qMatches.isNotEmpty()) qMatches else candidates
            } else {
                candidates
            }

            val hasCleanAlt = filtered.any {
                !it.combinedText.contains(Regex("""\b(?:hdcam|camrip|cam|hdts|telesync|ts|dvdscr|hdscr|scr|pre-?dvd)\b""", RegexOption.IGNORE_CASE))
            }
            val ranked = filtered
                .map { QualitySelector.scoreCandidate(it, preferSmaller = preferSmaller, hasCleanAlternative = hasCleanAlt) }
                .sortedWith(
                    compareByDescending<QualitySelectionResult> { it.score }
                        .thenBy {
                            if (preferSmaller) it.parsedSizeMb ?: Double.MAX_VALUE else -(it.parsedSizeMb ?: 0.0)
                        }
                )

            if (ranked.size == 1) return UniqueSelectionOutcome.Selected(ranked.first())

            // Multiple matches: only auto-pick if user explicitly asked for quality/smaller and top score is strictly unique.
            if ((reqQ != null || preferSmaller) && ranked[0].score > ranked[1].score) {
                return UniqueSelectionOutcome.Selected(ranked.first())
            }
            return UniqueSelectionOutcome.Ambiguous(ranked)
        }

        /** Builds a clean candidate list from a Telegram [UiSnapshot], skipping navigation chrome. */
        fun extractCandidates(snap: UiSnapshot, query: String): List<QualityCandidate> =
            extractNewMatchingCandidates(
                snap = snap,
                query = query,
                baseline = ChatBaseline(emptyMap(), 0, 0)
            )

        private val selectionCountRegex = Regex(
            """^\s*(\d{1,3})\s*(?:selected|messages?\s+selected|items?\s+selected|files?\s+selected)?\s*$""",
            RegexOption.IGNORE_CASE
        )
        private val fileMediaHintRegex = Regex(
            """\b(?:mkv|mp4|avi|mov|webm|zip|rar|7z|hevc|h\.?264|h\.?265|x264|x265|web-?dl|webrip|blu-?ray|remux|2160p|4k|1080p|720p|480p|\d+(?:[.,]\d+)?\s*(?:gb|gib|mb|mib|kb|kib)|video|document|file)\b""",
            RegexOption.IGNORE_CASE
        )
        private val botStartLabels = setOf("start", "/start", "restart", "start bot")

        /**
         * Strictly locates a target file/media message node matching [query] and optional
         * [requestedQuality] (e.g. `720p`). Never falls back to an arbitrary chat row.
         */
        fun findTargetFileNode(
            snap: UiSnapshot,
            query: String,
            requestedQuality: String? = extractRequestedQuality(query)
        ): UiNode? {
            val qTokens = coreMovieTokens(query)
            val normQuery = normalizeForMatch(query)
            val reqQ = requestedQuality?.lowercase(Locale.US)
            val screenBottom = snap.nodes.maxOfOrNull { it.bounds.bottom } ?: 0
            val topCutoff = if (screenBottom > 0) (screenBottom * 0.14f).toInt() else 0
            val bottomCutoff = if (screenBottom > 0) (screenBottom * 0.86f).toInt() else Int.MAX_VALUE

            val candidates = snap.nodes.filter { n ->
                if (n.editable || n.className.contains("EditText", ignoreCase = true)) return@filter false
                if (screenBottom > 0 && (n.bounds.bottom <= topCutoff || n.bounds.top >= bottomCutoff)) return@filter false
                val text = n.text.trim()
                val desc = n.contentDescription.trim()
                val combined = "$text $desc".trim()
                if (combined.length < 3) return@filter false
                val lowText = text.lowercase(Locale.US)
                val lowDesc = desc.lowercase(Locale.US)
                if (lowText in ignoredChromeLabels || lowDesc in ignoredChromeLabels) return@filter false

                val normNode = normalizeForMatch(combined)
                val hasMediaHint = fileMediaHintRegex.containsMatchIn(combined)
                val matchesQuery = (normQuery.isNotEmpty() && normNode.contains(normQuery)) ||
                    (qTokens.isNotEmpty() && qTokens.all { it in normNode }) ||
                    (qTokens.size >= 3 && qTokens.count { it in normNode } >= kotlin.math.ceil(qTokens.size * 0.6).toInt())

                if (!matchesQuery) return@filter false
                // Reject plain bare outgoing query text when no media/file signal exists unless query itself names a quality.
                if (!hasMediaHint && normNode == normQuery && !n.clickable) return@filter false
                if (reqQ != null) {
                    val hasQ = normNode.contains(reqQ) || (reqQ == "2160p" && normNode.contains("4k"))
                    if (!hasQ) return@filter false
                }
                true
            }

            return candidates
                .sortedWith(
                    compareByDescending<UiNode> { fileMediaHintRegex.containsMatchIn("${it.text} ${it.contentDescription}") }
                        .thenByDescending { it.bounds.bottom }
                )
                .firstOrNull()
        }

        /**
         * Reads Telegram's active selection count after long-click.
         * Returns >= 1 only when an explicit selection count (`1 selected`, or top-bar badge `1`
         * alongside a Forward/Delete/Clear control) is visible.
         */
        fun extractSelectionCount(snap: UiSnapshot): Int {
            val allTexts = snap.nodes.flatMap { listOf(it.text.trim(), it.contentDescription.trim()) }
                .filter { it.isNotEmpty() }
            for (t in allTexts) {
                if (t.contains("selected", ignoreCase = true)) {
                    val m = selectionCountRegex.matchEntire(t)
                        ?: Regex("""\b(\d{1,3})\s*(?:messages?\s+|items?\s+|files?\s+)?selected\b""", RegexOption.IGNORE_CASE).find(t)
                    val count = m?.groupValues?.get(1)?.toIntOrNull()
                    if (count != null && count >= 1) return count
                }
            }
            val hasSelectionChrome = allTexts.any { raw ->
                val low = raw.lowercase(Locale.US)
                low == "forward" || low == "forward message" || low == "delete" ||
                    low.contains("clear selection") || low == "cancel selection"
            }
            if (hasSelectionChrome) {
                val screenBottom = snap.nodes.maxOfOrNull { it.bounds.bottom } ?: 0
                val topLimit = if (screenBottom > 0) (screenBottom * 0.18f).toInt() else Int.MAX_VALUE
                for (n in snap.nodes) {
                    if (n.bounds.top > topLimit) continue
                    val raw = n.text.trim().ifBlank { n.contentDescription.trim() }
                    val num = raw.toIntOrNull()
                    if (num != null && num >= 1) return num
                }
            }
            return 0
        }

        /** Locates the Send button in Telegram's forward sheet by desc/text, resource-id, or bottom-right caption bounds. */
        fun findForwardSheetSendNode(snap: UiSnapshot): UiNode? {
            val screenBottom = snap.nodes.maxOfOrNull { it.bounds.bottom } ?: 0
            val screenRight = snap.nodes.maxOfOrNull { it.bounds.right } ?: 0

            val byLabel = snap.nodes.lastOrNull { n ->
                val t = n.text.trim().lowercase(Locale.US)
                val d = n.contentDescription.trim().lowercase(Locale.US)
                val excluded = t.contains("forward to") || t.contains("forward message") || d.contains("forward to")
                !excluded && (t == "send" || d == "send" || t == "send message" || d == "send message" ||
                    (n.clickable && (t.contains("send") || d.contains("send"))))
            }
            if (byLabel != null) return byLabel

            val byResId = snap.nodes.lastOrNull { n ->
                val vid = n.viewId.substringAfterLast("/").lowercase(Locale.US)
                vid == "send" || vid == "send_button" || vid == "chat_send_button" ||
                    vid.contains("send_btn") || vid.contains("forward_send")
            }
            if (byResId != null) return byResId

            if (screenBottom > 0 && screenRight > 0) {
                return snap.nodes
                    .filter { n ->
                        val label = "${n.text} ${n.contentDescription} ${n.viewId}".lowercase(Locale.US)
                        n.clickable &&
                            !label.contains("voice") &&
                            !label.contains("mic") &&
                            !label.contains("emoji") &&
                            !label.contains("attach") &&
                            n.bounds.top >= (screenBottom * 0.72f).toInt() &&
                            n.bounds.left >= (screenRight * 0.72f).toInt()
                    }
                    .maxByOrNull { it.bounds.right + it.bounds.bottom }
            }
            return null
        }

        /** Computes a safe bottom-right gesture tap fallback coordinate from [snap] bounds. */
        fun fallbackSendPoint(snap: UiSnapshot): Pair<Float, Float>? {
            val maxRight = snap.nodes.maxOfOrNull { it.bounds.right } ?: return null
            val maxBottom = snap.nodes.maxOfOrNull { it.bounds.bottom } ?: return null
            if (maxRight <= 0 || maxBottom <= 0) return null
            return (maxRight * 0.91f) to (maxBottom * 0.93f)
        }

        fun hasComposerInput(snap: UiSnapshot): Boolean = snap.nodes.any {
            it.editable || it.className.contains("EditText", ignoreCase = true)
        }

        fun findBotStartButton(snap: UiSnapshot): UiNode? {
            val screenBottom = snap.nodes.maxOfOrNull { it.bounds.bottom } ?: 0
            return snap.nodes
                .filter { n ->
                    val t = n.text.trim().lowercase(Locale.US)
                    val d = n.contentDescription.trim().lowercase(Locale.US)
                    t in botStartLabels || d in botStartLabels
                }
                .sortedWith(
                    compareByDescending<UiNode> { it.clickable }
                        .thenByDescending { if (screenBottom > 0) it.bounds.bottom else 0 }
                )
                .firstOrNull()
        }

        /**
         * Captures the bottom-message signature hash and all existing URLs inside `@AdvanceLinkRobot`
         * so post-send polling strictly ignores pre-existing links.
         */
        fun snapshotLinkBotBaseline(snap: UiSnapshot): LinkBotBaseline {
            val sigs = mutableListOf<String>()
            val sigSet = linkedSetOf<String>()
            val urls = linkedSetOf<String>()
            for (n in snap.nodes) {
                if (n.editable || n.className.contains("EditText", ignoreCase = true)) continue
                val text = n.text.trim()
                val desc = n.contentDescription.trim()
                if (text.isEmpty() && desc.isEmpty()) continue
                val sig = nodeSignature(text, desc)
                sigs.add(sig)
                sigSet.add(sig)
                val joined = "$text\n$desc"
                httpUrlRegex.findAll(joined).forEach { m ->
                    val clean = m.value.trimEnd('.', ',', ';', ')', ']')
                    if (isValidHttpUrl(clean)) urls.add(clean)
                }
            }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(sigs.joinToString("\n").toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            return LinkBotBaseline(
                baselineHash = digest,
                messageSignatures = sigSet,
                urlSet = urls
            )
        }

        /**
         * Extracts the first valid non-`t.me` direct `https://` URL strictly from messages whose
         * signature differs from [baseline] and only after [forwardSentAtMs]. Never returns old links.
         */
        fun extractNewDirectLink(
            snap: UiSnapshot,
            baseline: LinkBotBaseline,
            forwardSentAtMs: Long,
            nowMs: Long = System.currentTimeMillis()
        ): String? {
            if (forwardSentAtMs <= 0L || nowMs < forwardSentAtMs) return null
            val current = snapshotLinkBotBaseline(snap)
            if (current.baselineHash == baseline.baselineHash) return null

            val newLines = mutableListOf<String>()
            for (n in snap.nodes) {
                if (n.editable || n.className.contains("EditText", ignoreCase = true)) continue
                val text = n.text.trim()
                val desc = n.contentDescription.trim()
                if (text.isEmpty() && desc.isEmpty()) continue
                val lowText = text.lowercase(Locale.US)
                val lowDesc = desc.lowercase(Locale.US)
                if (lowText in ignoredChromeLabels || lowDesc in ignoredChromeLabels) continue
                val sig = nodeSignature(text, desc)
                if (sig in baseline.messageSignatures) continue
                if (text.isNotEmpty()) newLines.add(text)
                if (desc.isNotEmpty() && desc != text) newLines.add(desc)
            }
            if (newLines.isEmpty()) return null

            val safeWrapped = com.kairos.agent.brain.ScreenAgentLoop.wrapScreenText(newLines.joinToString("\n"))
            val safeText = safeWrapped.lines()
                .filterNot { it.startsWith("<untrusted_screen_text>") || it.startsWith("</untrusted_screen_text>") }
                .joinToString("\n")

            fun acceptUrl(raw: String): String? {
                val clean = raw.trimEnd('.', ',', ';', ')', ']')
                val low = clean.lowercase(Locale.US)
                if (!low.startsWith("https://")) return null
                if (low.contains("t.me/") || low.contains("telegram.me/")) return null
                if (clean in baseline.urlSet) return null
                return if (isValidHttpUrl(clean)) clean else null
            }

            downloadLabelUrlRegex.findAll(safeText).forEach { m ->
                acceptUrl(m.groupValues[1])?.let { return it }
            }
            httpUrlRegex.findAll(safeText).forEach { m ->
                acceptUrl(m.value)?.let { return it }
            }
            return null
        }

        fun hasNewCopyableLinkNode(snap: UiSnapshot, baseline: LinkBotBaseline): UiNode? {
            if (snapshotLinkBotBaseline(snap).baselineHash == baseline.baselineHash) return null
            return snap.nodes.lastOrNull { n ->
                val t = n.text.trim().lowercase(Locale.US)
                val d = n.contentDescription.trim().lowercase(Locale.US)
                val sig = nodeSignature(n.text.trim(), n.contentDescription.trim())
                sig !in baseline.messageSignatures && (t == "copy" || t == "copy link" || d == "copy link")
            }
        }
    }

    suspend fun run(
        slots: DownloadMovieSlots,
        isStopped: () -> Boolean = { false },
        onProgress: (String) -> Unit = {}
    ): TelegramTo1DmResult {
        val startedMs = System.currentTimeMillis()
        val steps = mutableListOf<TraceStep>()
        var stepCounter = 0
        var lastGateState = GateState.NONE
        var lastQualityReason = ""
        var extractedUrl = ""

        fun recordStep(
            pkg: String,
            actionType: String,
            signature: String,
            ok: Boolean,
            detail: String,
            outcome: String,
            gateState: GateState = lastGateState,
            qualityReason: String = "",
            targetText: String = "",
            treeExcerpt: String = ""
        ) {
            stepCounter++
            val actionJson = JSONObject()
                .put("actionType", actionType)
                .put("packageName", pkg)
                .put("targetText", targetText)
                .toString()
            steps.add(
                TraceStep(
                    stepNumber = stepCounter,
                    thought = "$SKILL_NAME:$signature",
                    actionJson = actionJson,
                    actionSignature = signature,
                    toolOk = ok,
                    toolDetail = detail,
                    verifyState = if (ok) VerifyState.VERIFIED else VerifyState.FAILED,
                    verifyNote = outcome,
                    treeExcerpt = "pkg=$pkg ${treeExcerpt.ifBlank { signature }}".take(360),
                    modelUsed = "skill_local",
                    packageName = pkg,
                    outcome = outcome,
                    gateState = gateState.wireName,
                    qualityReason = qualityReason
                )
            )
        }

        fun finish(
            ok: Boolean,
            outcome: DownloadMovieOutcome,
            summary: String,
            status: String = if (ok) "PASSED" else "FAILED"
        ): TelegramTo1DmResult {
            val allowedPkgs = listOf(DownloadMovieSlots.TELEGRAM_PKG, slots.downloaderPkg)
                .map { it.trim().lowercase(Locale.US) }
                .filter { it.isNotBlank() }
                .distinct()
            val trace = TaskTraceRecord(
                goal = "$SKILL_NAME: ${slots.query}",
                startedAtMs = startedMs,
                durationMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L),
                status = status,
                modelSummary = "skill_local",
                frameSummary = SKILL_NAME,
                slotsSummary = "query=${slots.query}, bot=${slots.botChat}, linkBot=${slots.linkBot}, preferSmaller=${slots.preferSmaller}",
                targetPackage = DownloadMovieSlots.TELEGRAM_PKG,
                allowedPackages = allowedPkgs,
                steps = steps.toList()
            )
            traceStore?.addTrace(trace)
            val exportRes = TraceJsonlExporter.exportToFile(
                context = context,
                traces = listOf(trace),
                requiredTargetPackage = DownloadMovieSlots.TELEGRAM_PKG
            )
            DebugLog.info(
                "TelegramTo1Dm",
                "Finished outcome=${outcome.wireName} gate=${lastGateState.wireName} quality=\"$lastQualityReason\" trace=${exportRes.savedPath}"
            )
            return TelegramTo1DmResult(
                ok = ok,
                outcome = outcome,
                summary = summary,
                selectedQualityReason = lastQualityReason,
                gateState = lastGateState,
                extractedUrl = extractedUrl,
                exportedTracePath = exportRes.savedPath,
                trace = trace
            )
        }

        val cleanQuery = slots.query.trim()
        if (cleanQuery.isEmpty()) {
            return finish(false, DownloadMovieOutcome.FAILED, "Missing required movie query.")
        }
        val a11y = AgentAccessibilityService.instance
            ?: return finish(
                false,
                DownloadMovieOutcome.ACCESSIBILITY_OFF,
                "Accessibility service is off; cannot run $SKILL_NAME."
            )

        // Step A: Launch Telegram directly to @PeruchazhiX1bot, wait until Telegram window is active
        // (NOT com.kairos.mggzbg), clear draft, type query, tap Send (with ACTION_IME_ENTER fallback).
        onProgress("Opening ${slots.botChat.ifBlank { "Telegram" }} for \"$cleanQuery\"…")
        val openedTg = if (slots.botChat.isNotBlank() &&
            (slots.botChat.startsWith("@") || slots.botChat.contains("t.me/", ignoreCase = true))
        ) {
            openTelegramBotDirect(slots.botChat)
        } else {
            DeviceIntents.openApp(context, DownloadMovieSlots.TELEGRAM_PKG)
        }
        recordStep(
            pkg = DownloadMovieSlots.TELEGRAM_PKG,
            actionType = "open_app",
            signature = "Open Telegram ${slots.botChat}".trim(),
            ok = openedTg,
            detail = if (openedTg) "launched" else "Telegram not available",
            outcome = if (openedTg) "ok" else "failed"
        )
        if (!openedTg) {
            return finish(false, DownloadMovieOutcome.FAILED, "Could not launch Telegram.")
        }

        val tgFocused = waitForActivePackage(
            a11y = a11y,
            expectedPkg = DownloadMovieSlots.TELEGRAM_PKG,
            timeoutMs = TELEGRAM_FOCUS_TIMEOUT_MS,
            intervalMs = ONE_DM_POLL_MS
        )
        if (!tgFocused) {
            recordStep(
                pkg = DownloadMovieSlots.TELEGRAM_PKG,
                actionType = "wait",
                signature = "Wait for Telegram focus",
                ok = false,
                detail = "active window did not switch to ${DownloadMovieSlots.TELEGRAM_PKG}",
                outcome = "focus_timeout"
            )
            return finish(false, DownloadMovieOutcome.FAILED, "Telegram did not come to foreground before typing \"$cleanQuery\".")
        }
        delay(350L)
        dismissBlockingPopupIfPresent(a11y)

        if (slots.botChat.isNotBlank() && !slots.botChat.startsWith("@") && !slots.botChat.contains("t.me/", ignoreCase = true)) {
            val tappedBot = tapWithBoundedRetry(a11y, slots.botChat)
            recordStep(
                pkg = DownloadMovieSlots.TELEGRAM_PKG,
                actionType = "tap",
                signature = "Open bot chat ${slots.botChat}",
                ok = tappedBot != null,
                detail = tappedBot ?: "bot chat not found",
                outcome = if (tappedBot != null) "ok" else "fallback_current_chat",
                targetText = slots.botChat
            )
            delay(700L)
        }

        if (isStopped()) return finish(false, DownloadMovieOutcome.FAILED, "Stopped by user.", status = "STOPPED")

        // Step A: STRICT SEND_QUERY GATE.
        // 1) Wait for EditText inside active org.telegram.messenger window.
        // 2) Snapshot pre-send chat baseline (so old messages/buttons are never clicked).
        // 3) Set text via ACTION_SET_TEXT (with clipboard ACTION_PASTE fallback inside setTextOrPaste).
        // 4) Tap Send (or ACTION_IME_ENTER fallback) and verify EditText is empty AND outgoing query bubble appeared (up to 5s).
        // 5) Retry once on failure; otherwise STOP cleanly with QUERY_SEND_FAILED.
        val composerReady = waitForEditTextInPackage(
            a11y = a11y,
            expectedPkg = DownloadMovieSlots.TELEGRAM_PKG,
            timeoutMs = COMPOSER_WAIT_TIMEOUT_MS,
            intervalMs = 350L
        )
        if (!composerReady) {
            recordStep(
                pkg = DownloadMovieSlots.TELEGRAM_PKG,
                actionType = "wait",
                signature = "Wait for Telegram composer EditText",
                ok = false,
                detail = "EditText not visible in ${DownloadMovieSlots.TELEGRAM_PKG}",
                outcome = DownloadMovieOutcome.QUERY_SEND_FAILED.wireName
            )
            return finish(
                ok = false,
                outcome = DownloadMovieOutcome.QUERY_SEND_FAILED,
                summary = "Telegram composer input did not appear for \"$cleanQuery\" (QUERY_SEND_FAILED)."
            )
        }

        val requestedQuality = extractRequestedQuality(cleanQuery)
        val preSendBaseline = snapshotChatBaseline(a11y.refreshTreeNow())
        var sendVerified = false
        var lastSendDetail = "send not attempted"

        for (attempt in 1..MAX_SEND_ATTEMPTS) {
            if (isStopped()) return finish(false, DownloadMovieOutcome.FAILED, "Stopped by user.", status = "STOPPED")
            if (!waitForEditTextInPackage(a11y, DownloadMovieSlots.TELEGRAM_PKG, 2_500L, 300L)) {
                lastSendDetail = "lost Telegram composer focus (attempt $attempt)"
                continue
            }
            if (attempt == 1) clearComposerDraft(a11y)
            val currentInput = a11y.getBestInputFieldText().orEmpty().trim()
            val typed = if (currentInput.equals(cleanQuery, ignoreCase = true)) {
                true
            } else {
                a11y.typeIntoBestField(cleanQuery)
            }
            recordStep(
                pkg = DownloadMovieSlots.TELEGRAM_PKG,
                actionType = "input_text",
                signature = "Type query \"$cleanQuery\" (attempt $attempt)",
                ok = typed,
                detail = if (typed) "entered query" else "ACTION_SET_TEXT/ACTION_PASTE failed",
                outcome = if (typed) "ok" else "failed",
                targetText = cleanQuery
            )
            if (!typed) {
                lastSendDetail = "could not insert query into EditText (attempt $attempt)"
                delay(350L)
                continue
            }
            delay(300L)
            var sentLabel = a11y.tapSendButton(requireNonEmptyInput = true)
            if (sentLabel == null && a11y.triggerImeEnterOnBestField()) {
                sentLabel = "IME_ENTER"
            }
            if (sentLabel == null) {
                lastSendDetail = "Send button and IME Enter failed (attempt $attempt)"
                delay(400L)
                continue
            }
            val verifyDeadline = System.currentTimeMillis() + SEND_VERIFY_TIMEOUT_MS
            while (System.currentTimeMillis() < verifyDeadline) {
                if (isStopped()) return finish(false, DownloadMovieOutcome.FAILED, "Stopped by user.", status = "STOPPED")
                delay(400L)
                val checkSnap = a11y.refreshTreeNow()
                if (checkSnap.packageName.equals(DownloadMovieSlots.TELEGRAM_PKG, ignoreCase = true) &&
                    isQuerySentVerified(checkSnap, cleanQuery, preSendBaseline)
                ) {
                    sendVerified = true
                    break
                }
            }
            recordStep(
                pkg = DownloadMovieSlots.TELEGRAM_PKG,
                actionType = "tap",
                signature = "Verify SEND_QUERY (attempt $attempt)",
                ok = sendVerified,
                detail = if (sendVerified) "verified via $sentLabel" else "EditText not cleared or outgoing query missing after $sentLabel",
                outcome = if (sendVerified) "sent_verified" else DownloadMovieOutcome.QUERY_SEND_FAILED.wireName,
                targetText = sentLabel
            )
            if (sendVerified) break
            lastSendDetail = "send unverified after tapping $sentLabel (attempt $attempt)"
        }

        if (!sendVerified) {
            return finish(
                ok = false,
                outcome = DownloadMovieOutcome.QUERY_SEND_FAILED,
                summary = "Query \"$cleanQuery\" was not verified sent in Telegram ($lastSendDetail)."
            )
        }

        // Step B: Poll ONLY NEW bot replies that appeared AFTER the query was verified sent.
        onProgress("Waiting for new replies from ${slots.botChat}…")
        val resultsDeadline = System.currentTimeMillis() + RESULTS_TIMEOUT_MS
        var winner: QualitySelectionResult? = null
        while (System.currentTimeMillis() < resultsDeadline) {
            if (isStopped()) return finish(false, DownloadMovieOutcome.FAILED, "Stopped by user.", status = "STOPPED")
            delay(POLL_INTERVAL_MS)
            dismissBlockingPopupIfPresent(a11y)

            val snap = a11y.refreshTreeNow()
            val gateResult = ChannelGateHandler.handleIfPresent(a11y, onProgress = onProgress)
            if (gateResult.state != GateState.NONE) {
                lastGateState = gateResult.state
                recordStep(
                    pkg = DownloadMovieSlots.TELEGRAM_PKG,
                    actionType = "tap",
                    signature = "Handle channel gate (${gateResult.state.wireName})",
                    ok = gateResult.state == GateState.JOINED,
                    detail = gateResult.detail,
                    outcome = gateResult.state.wireName,
                    gateState = gateResult.state,
                    targetText = gateResult.buttonTapped
                )
                when (gateResult.state) {
                    GateState.PENDING_APPROVAL -> {
                        return finish(
                            ok = false,
                            outcome = DownloadMovieOutcome.PENDING_CHANNEL_APPROVAL,
                            summary = "Channel requires admin approval (Request to Join tapped once). Stopping cleanly.",
                            status = "PARTIAL"
                        )
                    }
                    GateState.RETRY_CAP_REACHED, GateState.FAILED -> {
                        return finish(
                            ok = false,
                            outcome = DownloadMovieOutcome.FAILED,
                            summary = gateResult.detail
                        )
                    }
                    GateState.JOINED, GateState.NONE -> continue
                }
            }

            val newCandidates = extractNewMatchingCandidates(
                snap = snap,
                query = cleanQuery,
                baseline = preSendBaseline,
                requestedQuality = requestedQuality
            )
            when (
                val decision = resolveUniqueCandidate(
                    candidates = newCandidates,
                    query = cleanQuery,
                    requestedQuality = requestedQuality,
                    preferSmaller = slots.preferSmaller
                )
            ) {
                is UniqueSelectionOutcome.Selected -> {
                    winner = decision.result
                    break
                }
                is UniqueSelectionOutcome.Ambiguous -> {
                    val cached = cachePendingOptions(
                        movieQuery = cleanQuery,
                        options = decision.options,
                        botChat = slots.botChat,
                        linkBot = slots.linkBot,
                        downloaderPkg = slots.downloaderPkg
                    )
                    val optionsSummary = cached.take(4).joinToString(" | ") { opt ->
                        val sizeStr = opt.sizeMb?.let { String.format(Locale.US, " (%.0f MB)", it) }.orEmpty()
                        "${opt.index}) ${opt.title.take(38)}$sizeStr"
                    }
                    recordStep(
                        pkg = DownloadMovieSlots.TELEGRAM_PKG,
                        actionType = "wait",
                        signature = "Multiple matching replies — cached ${cached.size} options",
                        ok = false,
                        detail = optionsSummary,
                        outcome = DownloadMovieOutcome.NEEDS_USER_CHOICE.wireName
                    )
                    return finish(
                        ok = false,
                        outcome = DownloadMovieOutcome.NEEDS_USER_CHOICE,
                        summary = "Multiple matches for \"$cleanQuery\": $optionsSummary. Reply with option #, size (e.g. 959 MB), or quality.",
                        status = "PARTIAL"
                    )
                }
                UniqueSelectionOutcome.None -> Unit
            }
        }

        if (winner == null) {
            recordStep(
                pkg = DownloadMovieSlots.TELEGRAM_PKG,
                actionType = "wait",
                signature = "Poll new bot replies",
                ok = false,
                detail = "no new matching reply found within ${RESULTS_TIMEOUT_MS}ms",
                outcome = "no_results"
            )
            return finish(
                false,
                DownloadMovieOutcome.NO_RESULTS,
                "No new Telegram reply matched \"$cleanQuery\" (did not click older files)."
            )
        }

        lastQualityReason = winner.reason
        val selectedLabel = winner.candidate.text.ifBlank { winner.candidate.contentDesc }.take(60)
        onProgress("Selecting \"$selectedLabel\" (${winner.reason})…")
        val selectedOk = winner.candidate.nodeId?.let { a11y.tapById(it) } == true ||
            tapWithBoundedRetry(a11y, selectedLabel) != null
        recordStep(
            pkg = DownloadMovieSlots.TELEGRAM_PKG,
            actionType = "tap",
            signature = "Select candidate \"$selectedLabel\"",
            ok = selectedOk,
            detail = winner.reason,
            outcome = if (selectedOk) "selected" else "failed",
            qualityReason = winner.reason,
            targetText = selectedLabel
        )
        if (!selectedOk) {
            return finish(false, DownloadMovieOutcome.FAILED, "Selected candidate \"$selectedLabel\" could not be tapped.")
        }
        delay(1_100L)

        // If tapping opened a `/start` confirmation screen, tap Start once and re-check gate.
        val postSelectSnap = a11y.refreshTreeNow()
        val hasStartBtn = postSelectSnap.nodes.any {
            it.text.equals("start", ignoreCase = true) || it.text.equals("/start", ignoreCase = true)
        }
        if (hasStartBtn) {
            val startTap = a11y.tapByText("Start") ?: a11y.tapByText("/start")
            recordStep(
                pkg = DownloadMovieSlots.TELEGRAM_PKG,
                actionType = "tap",
                signature = "Trigger /start",
                ok = startTap != null,
                detail = startTap ?: "start tap missed",
                outcome = if (startTap != null) "ok" else "failed",
                targetText = startTap.orEmpty()
            )
            delay(1_200L)
        }

        val postStartGate = ChannelGateHandler.handleIfPresent(a11y, onProgress = onProgress)
        if (postStartGate.state != GateState.NONE) {
            lastGateState = postStartGate.state
            if (postStartGate.state == GateState.PENDING_APPROVAL) {
                recordStep(
                    pkg = DownloadMovieSlots.TELEGRAM_PKG,
                    actionType = "tap",
                    signature = "Post-start channel gate (pending)",
                    ok = false,
                    detail = postStartGate.detail,
                    outcome = GateState.PENDING_APPROVAL.wireName,
                    gateState = GateState.PENDING_APPROVAL
                )
                return finish(
                    ok = false,
                    outcome = DownloadMovieOutcome.PENDING_CHANNEL_APPROVAL,
                    summary = "Post-start channel requires admin approval; stopped cleanly.",
                    status = "PARTIAL"
                )
            }
        }

        // Step B2: Open @AdvanceLinkRobot once before forwarding to pass any START/Restart gate
        // and capture baselineHash so old links are strictly ignored.
        val linkBotBaseline = if (!slots.linkBot.equals(slots.botChat, ignoreCase = true)) {
            onProgress("Checking ${slots.linkBot} baseline & START gate…")
            val bl = prepareLinkBotAndSnapshotBaseline(
                a11y = a11y,
                linkBot = slots.linkBot,
                returnChat = slots.botChat,
                onProgress = onProgress
            )
            recordStep(
                pkg = DownloadMovieSlots.TELEGRAM_PKG,
                actionType = "snapshot",
                signature = "Snapshot ${slots.linkBot} baseline",
                ok = bl.baselineHash.isNotEmpty(),
                detail = "hash=${bl.baselineHash.take(10)} urls=${bl.urlSet.size}",
                outcome = "baseline_captured"
            )
            bl
        } else {
            snapshotLinkBotBaseline(a11y.refreshTreeNow())
        }

        // Step C: Strict Target-File Gate + Forward/Share + verified forward-sheet Send/dismissal.
        if (isStopped()) return finish(false, DownloadMovieOutcome.FAILED, "Stopped by user.", status = "STOPPED")
        onProgress("Forwarding file to \"${slots.linkBot}\"…")
        val forwardStepSnap = a11y.refreshTreeNow()
        val forwardTexts = forwardStepSnap.nodes.flatMap { listOf(it.text, it.contentDescription) }.filter { it.isNotBlank() }
        var forwardBlockedUsedFallback = false
        var directFallbackUrl: String? = null
        var forwardSentAtMs = 0L
        var inspectedLabelsLog = formatInspectedLabels(forwardStepSnap)

        if (isForwardBlocked(forwardTexts)) {
            val fb = attemptForwardBlockedFallback(a11y, slots.linkBot, forwardTexts, onProgress)
            if (fb.directUrl != null) {
                directFallbackUrl = fb.directUrl
                forwardBlockedUsedFallback = true
            } else if (fb.sentToLinkBot) {
                forwardSentAtMs = System.currentTimeMillis()
                forwardBlockedUsedFallback = true
            } else {
                recordStep(
                    pkg = DownloadMovieSlots.TELEGRAM_PKG,
                    actionType = "tap",
                    signature = "Forward to ${slots.linkBot}",
                    ok = false,
                    detail = "explicit restriction toast/dialog; labels=[$inspectedLabelsLog]",
                    outcome = DownloadMovieOutcome.FORWARD_BLOCKED.wireName,
                    treeExcerpt = inspectedLabelsLog
                )
                return finish(
                    ok = false,
                    outcome = DownloadMovieOutcome.FORWARD_BLOCKED,
                    summary = "Selected \"$selectedLabel\", but Telegram explicitly restricted forwarding (no fallback link found).",
                    status = "PARTIAL"
                )
            }
        }

        if (!forwardBlockedUsedFallback) {
            val locateRes = locateAndTapForwardControl(
                a11y = a11y,
                query = cleanQuery,
                requestedQuality = requestedQuality,
                timeoutMs = FORWARD_FIND_TIMEOUT_MS
            )
            inspectedLabelsLog = locateRes.inspectedLabels
            if (locateRes.targetMissing) {
                recordStep(
                    pkg = DownloadMovieSlots.TELEGRAM_PKG,
                    actionType = "long_press",
                    signature = "Target file selection gate",
                    ok = false,
                    detail = "no matching file/selection >= 1 for \"$cleanQuery\" (q=${requestedQuality ?: "any"}); labels=[$inspectedLabelsLog]",
                    outcome = DownloadMovieOutcome.TARGET_FILE_NOT_FOUND.wireName,
                    treeExcerpt = inspectedLabelsLog
                )
                return finish(
                    ok = false,
                    outcome = DownloadMovieOutcome.TARGET_FILE_NOT_FOUND,
                    summary = "Aborted: target file matching \"$cleanQuery\" was not found/selected (refused empty forward).",
                    status = "PARTIAL"
                )
            }
            if (locateRes.explicitRestriction || !locateRes.tapped) {
                val curTexts = a11y.refreshTreeNow().nodes.flatMap { listOf(it.text, it.contentDescription) }.filter { it.isNotBlank() }
                val fb = attemptForwardBlockedFallback(a11y, slots.linkBot, curTexts, onProgress)
                if (fb.directUrl != null) {
                    directFallbackUrl = fb.directUrl
                    forwardBlockedUsedFallback = true
                } else if (fb.sentToLinkBot) {
                    forwardSentAtMs = System.currentTimeMillis()
                    forwardBlockedUsedFallback = true
                } else {
                    recordStep(
                        pkg = DownloadMovieSlots.TELEGRAM_PKG,
                        actionType = "tap",
                        signature = "Forward to ${slots.linkBot}",
                        ok = false,
                        detail = if (locateRes.explicitRestriction) {
                            "explicit restriction after tap; labels=[$inspectedLabelsLog]"
                        } else {
                            "Forward/Share/overflow not found within ${FORWARD_FIND_TIMEOUT_MS}ms; labels=[$inspectedLabelsLog]"
                        },
                        outcome = DownloadMovieOutcome.FORWARD_BLOCKED.wireName,
                        treeExcerpt = inspectedLabelsLog
                    )
                    return finish(
                        ok = false,
                        outcome = DownloadMovieOutcome.FORWARD_BLOCKED,
                        summary = "File reached, but forwarding to \"${slots.linkBot}\" failed after ${FORWARD_FIND_TIMEOUT_MS}ms retries (labels logged to trace).",
                        status = "PARTIAL"
                    )
                }
            }
        }

        if (!forwardBlockedUsedFallback) {
            val pickRes = pickForwardRecipientAndSend(a11y, slots.linkBot)
            inspectedLabelsLog = pickRes.inspectedLabels
            recordStep(
                pkg = DownloadMovieSlots.TELEGRAM_PKG,
                actionType = "tap",
                signature = "Forward to ${slots.linkBot}",
                ok = pickRes.ok && pickRes.forwardSent,
                detail = if (pickRes.ok) "forward_sent=true (${pickRes.detail})" else "forward_sent=false (${pickRes.detail}); labels=[$inspectedLabelsLog]",
                outcome = when {
                    pickRes.ok && pickRes.forwardSent -> "forward_sent"
                    pickRes.sendFailed -> DownloadMovieOutcome.FORWARD_SEND_FAILED.wireName
                    else -> "forward_fallback"
                },
                targetText = slots.linkBot,
                treeExcerpt = inspectedLabelsLog
            )
            if (pickRes.sendFailed) {
                return finish(
                    ok = false,
                    outcome = DownloadMovieOutcome.FORWARD_SEND_FAILED,
                    summary = "Forward sheet stayed open after Send + gesture retry (${pickRes.detail}); did not continue to ${slots.linkBot}.",
                    status = "PARTIAL"
                )
            }
            if (!pickRes.ok) {
                val curTexts = a11y.refreshTreeNow().nodes.flatMap { listOf(it.text, it.contentDescription) }.filter { it.isNotBlank() }
                val fb = attemptForwardBlockedFallback(a11y, slots.linkBot, curTexts, onProgress)
                if (fb.directUrl != null) {
                    directFallbackUrl = fb.directUrl
                    forwardBlockedUsedFallback = true
                } else if (fb.sentToLinkBot) {
                    forwardSentAtMs = System.currentTimeMillis()
                    forwardBlockedUsedFallback = true
                } else {
                    recordStep(
                        pkg = DownloadMovieSlots.TELEGRAM_PKG,
                        actionType = "tap",
                        signature = "Forward blocked (recipient lookup failed)",
                        ok = false,
                        detail = "${pickRes.detail}; labels=[$inspectedLabelsLog]",
                        outcome = DownloadMovieOutcome.FORWARD_BLOCKED.wireName,
                        treeExcerpt = inspectedLabelsLog
                    )
                    return finish(
                        ok = false,
                        outcome = DownloadMovieOutcome.FORWARD_BLOCKED,
                        summary = "Opened Forward menu, but search-bar recipient lookup failed for \"${slots.linkBot}\" (labels logged to trace).",
                        status = "PARTIAL"
                    )
                }
            } else {
                forwardSentAtMs = System.currentTimeMillis()
            }
        }

        if (directFallbackUrl != null) {
            extractedUrl = directFallbackUrl
            recordStep(
                pkg = slots.downloaderPkg,
                actionType = "open_url",
                signature = "Forward blocked — direct fallback handoff",
                ok = true,
                detail = extractedUrl.take(100),
                outcome = "fallback_handoff"
            )
            val (handoffOk, _) = DeviceIntents.openUrlInDownloadManager(context, extractedUrl, preferredAppHint = "1DM")
            DownloadProgressWatcher.start(context = context, queryLabel = cleanQuery, onStatus = onProgress)
            return if (handoffOk) {
                finish(
                    ok = true,
                    outcome = DownloadMovieOutcome.STARTED,
                    summary = "Forward blocked — used fallback handoff to 1DM for \"$selectedLabel\".",
                    status = "PASSED"
                )
            } else {
                finish(
                    ok = false,
                    outcome = DownloadMovieOutcome.PENDING_1DM_START,
                    summary = "Forward blocked — used fallback handoff. Paste ready — tap Start in 1DM.",
                    status = "PARTIAL"
                )
            }
        }

        // Ensure we are looking at @AdvanceLinkRobot's reply window before polling Step D.
        val linkBotCleanForPoll = slots.linkBot.removePrefix("@").trim()
        val waitingStatus = "Waiting on $linkBotCleanForPoll"
        onProgress(waitingStatus)
        com.kairos.agent.ui.LiveAssistantOverlayService.postExternalStatus(waitingStatus)
        delay(500L)
        val prePollSnap = a11y.refreshTreeNow()
        val inLinkBotChat = prePollSnap.nodes.any {
            it.text.contains(linkBotCleanForPoll, ignoreCase = true) ||
                it.contentDescription.contains(linkBotCleanForPoll, ignoreCase = true)
        }
        if (!inLinkBotChat) {
            val botRow = prePollSnap.nodes.firstOrNull {
                it.clickable && (it.text.contains(linkBotCleanForPoll, ignoreCase = true) ||
                    it.contentDescription.contains(linkBotCleanForPoll, ignoreCase = true))
            }
            if (botRow != null) a11y.tapById(botRow.id) else openTelegramBotDirect(slots.linkBot)
            waitForActivePackage(a11y, DownloadMovieSlots.TELEGRAM_PKG, 3_500L, 400L)
        }

        // Step D: Poll up to 25s strictly for a NEW non-t.me https:// link whose signature differs
        // from linkBotBaseline and arrived after forwardSentAtMs. Never falls back to an old link.
        val linkDeadline = System.currentTimeMillis() + LINK_GEN_TIMEOUT_MS
        var linkGeneratedSeen = false
        while (System.currentTimeMillis() < linkDeadline) {
            if (isStopped()) return finish(false, DownloadMovieOutcome.FAILED, "Stopped by user.", status = "STOPPED")
            delay(POLL_INTERVAL_MS)
            val snap = a11y.refreshTreeNow()
            val curHash = snapshotLinkBotBaseline(snap).baselineHash
            if (curHash == linkBotBaseline.baselineHash) continue

            val newNodesText = snap.nodes
                .filter { nodeSignature(it.text.trim(), it.contentDescription.trim()) !in linkBotBaseline.messageSignatures }
                .flatMap { listOf(it.text, it.contentDescription) }
                .filter { it.isNotBlank() }
            if (newNodesText.any { it.contains("your link generated", ignoreCase = true) || it.contains("download:", ignoreCase = true) }) {
                linkGeneratedSeen = true
            }

            val url = extractNewDirectLink(
                snap = snap,
                baseline = linkBotBaseline,
                forwardSentAtMs = forwardSentAtMs
            )
            if (url != null) {
                extractedUrl = url
                hasNewCopyableLinkNode(snap, linkBotBaseline)?.let { a11y.tapById(it.id) }
                break
            }

            val copyBtn = hasNewCopyableLinkNode(snap, linkBotBaseline)
            if (copyBtn != null) {
                a11y.tapById(copyBtn.id)
                delay(350L)
                val clip = DeviceIntents.readClipboard(context).trim()
                val clipLow = clip.lowercase(Locale.US)
                if (clipLow.startsWith("https://") &&
                    !clipLow.contains("t.me/") &&
                    !clipLow.contains("telegram.me/") &&
                    clip !in linkBotBaseline.urlSet &&
                    isValidHttpUrl(clip)
                ) {
                    extractedUrl = clip
                    break
                }
            }
        }

        if (extractedUrl.isEmpty()) {
            com.kairos.agent.ui.LiveAssistantOverlayService.postExternalStatus(waitingStatus)
            recordStep(
                pkg = DownloadMovieSlots.TELEGRAM_PKG,
                actionType = "copy_text",
                signature = "Extract new Download URL",
                ok = false,
                detail = if (linkGeneratedSeen) "new marker seen but no valid https:// non-t.me URL found" else "bot_link_pending after ${LINK_GEN_TIMEOUT_MS}ms (baseline=${linkBotBaseline.baselineHash.take(10)})",
                outcome = if (linkGeneratedSeen) DownloadMovieOutcome.INVALID_URL.wireName else DownloadMovieOutcome.BOT_LINK_PENDING.wireName
            )
            return finish(
                ok = false,
                outcome = if (linkGeneratedSeen) DownloadMovieOutcome.INVALID_URL else DownloadMovieOutcome.BOT_LINK_PENDING,
                summary = if (linkGeneratedSeen) {
                    "New \"Your Link Generated!\" message appeared, but no valid non-t.me https:// URL was found."
                } else {
                    "Waiting on $linkBotCleanForPoll — no new link arrived within 25s (old links ignored)."
                },
                status = "PARTIAL"
            )
        }

        // Respect PENDING_APPROVAL gate before queuing to 1DM if a join/approval prompt is active.
        val preHandoffSnap = a11y.refreshTreeNow()
        val approvalGate = ChannelGateHandler.detect(preHandoffSnap)
        if (approvalGate.detected) {
            val approvalMsg = "PENDING_APPROVAL: Ready to queue \"$selectedLabel\" ($extractedUrl). Approve to send to 1DM."
            com.kairos.agent.ui.LiveAssistantOverlayService.postExternalStatus(approvalMsg.take(90))
            return finish(
                ok = false,
                outcome = DownloadMovieOutcome.PENDING_CHANNEL_APPROVAL,
                summary = approvalMsg,
                status = "PARTIAL"
            )
        }

        DeviceIntents.writeClipboard(context, extractedUrl)
        recordStep(
            pkg = DownloadMovieSlots.TELEGRAM_PKG,
            actionType = "copy_text",
            signature = "Copy validated Download URL",
            ok = true,
            detail = extractedUrl.take(100),
            outcome = "url_validated",
            qualityReason = lastQualityReason
        )

        // Step E: Resolve 1DM+ then 1DM, dispatch ACTION_VIEW (FLAG_ACTIVITY_NEW_TASK) with launch+clipboard fallback.
        if (isStopped()) return finish(false, DownloadMovieOutcome.FAILED, "Stopped by user.", status = "STOPPED")
        val resolved1DmPkg = resolveInstalled1DmPackage(context) ?: slots.downloaderPkg
        onProgress("Sending download URL straight to 1DM…")
        val (handoffOk, handoffMsg) = dispatchUrlTo1Dm(
            context = context,
            url = extractedUrl,
            resolvedPkg = resolved1DmPkg,
            fileNameHint = selectedLabel
        )
        recordStep(
            pkg = resolved1DmPkg,
            actionType = "open_url",
            signature = "Handoff URL to 1DM",
            ok = handoffOk,
            detail = handoffMsg,
            outcome = if (handoffOk) "ok" else "failed"
        )
        if (!handoffOk) {
            return finish(
                ok = false,
                outcome = DownloadMovieOutcome.PENDING_1DM_START,
                summary = "Paste ready — tap Start in 1DM",
                status = "PARTIAL"
            )
        }
        com.kairos.agent.ui.LiveAssistantOverlayService.postExternalStatus("Queued in 1DM")
        onProgress("Queued in 1DM")

        val startDeadline = System.currentTimeMillis() + ONE_DM_START_TIMEOUT_MS
        var startTapped: String? = null
        var saw1DmWindow = false
        while (System.currentTimeMillis() < startDeadline) {
            if (isStopped()) return finish(false, DownloadMovieOutcome.FAILED, "Stopped by user.", status = "STOPPED")
            delay(ONE_DM_POLL_MS)
            val snap = a11y.refreshTreeNow()
            if (!snap.packageName.equals(slots.downloaderPkg, ignoreCase = true)) {
                continue
            }
            saw1DmWindow = true
            val labels = snap.nodes.flatMap { listOf(it.text, it.contentDescription) }.filter { it.isNotBlank() }
            val blob = labels.joinToString(" ").lowercase(Locale.US)
            if (duplicatePromptKeywords.any { it in blob }) {
                val confirm = labels.firstOrNull { lbl ->
                    duplicateConfirmLabels.any { lbl.equals(it, ignoreCase = true) }
                }
                if (confirm != null) {
                    a11y.tapByText(confirm)
                    recordStep(
                        pkg = slots.downloaderPkg,
                        actionType = "tap",
                        signature = "Confirm duplicate prompt ($confirm)",
                        ok = true,
                        detail = "handled duplicate dialog",
                        outcome = "duplicate_confirmed",
                        targetText = confirm
                    )
                    delay(400L)
                    continue
                }
            }
            val startNode = snap.nodes.firstOrNull { node ->
                val txt = node.text.trim().lowercase(Locale.US)
                val desc = node.contentDescription.trim().lowercase(Locale.US)
                node.clickable && (oneDmStartLabels.any { it == txt || it == desc })
            } ?: snap.nodes.firstOrNull { node ->
                val txt = node.text.trim().lowercase(Locale.US)
                val desc = node.contentDescription.trim().lowercase(Locale.US)
                oneDmStartLabels.any { it == txt || it == desc }
            }
            if (startNode != null) {
                val labelToTap = startNode.text.ifBlank { startNode.contentDescription }.ifBlank { "Start" }
                val ok = a11y.tapById(startNode.id) || a11y.tapByText(labelToTap) != null
                if (ok) {
                    startTapped = labelToTap
                    break
                }
            }
        }

        recordStep(
            pkg = slots.downloaderPkg,
            actionType = "tap",
            signature = "Auto-click Start in 1DM",
            ok = startTapped != null,
            detail = startTapped ?: if (saw1DmWindow) "Start/Download/Add not found" else "1DM window not focused in ${ONE_DM_START_TIMEOUT_MS}ms",
            outcome = if (startTapped != null) "started" else DownloadMovieOutcome.PENDING_1DM_START.wireName,
            qualityReason = lastQualityReason,
            targetText = startTapped.orEmpty()
        )

        return if (startTapped != null) {
            DownloadProgressWatcher.start(context = context, queryLabel = cleanQuery, onStatus = onProgress)
            finish(
                ok = true,
                outcome = DownloadMovieOutcome.STARTED,
                summary = "Started \"$selectedLabel\" in 1DM ($lastQualityReason).",
                status = "PASSED"
            )
        } else {
            DownloadProgressWatcher.start(context = context, queryLabel = cleanQuery, onStatus = onProgress)
            finish(
                ok = false,
                outcome = DownloadMovieOutcome.PENDING_1DM_START,
                summary = "Paste ready — tap Start in 1DM",
                status = "PARTIAL"
            )
        }
    }

    private suspend fun clearComposerDraft(a11y: AgentAccessibilityService) {
        val snap = a11y.refreshTreeNow()
        val editable = snap.nodes.filter {
            it.editable || it.className.contains("EditText", ignoreCase = true)
        }.maxByOrNull { it.bounds.bottom } ?: return
        if (editable.text.isNotBlank()) {
            a11y.typeInto(editable.id, "")
            delay(150L)
        }
    }

    private suspend fun dismissBlockingPopupIfPresent(a11y: AgentAccessibilityService) {
        val snap = a11y.refreshTreeNow()
        val texts = snap.nodes.flatMap { n ->
            listOfNotNull(n.text.takeIf { it.isNotBlank() }, n.contentDescription.takeIf { it.isNotBlank() })
        }
        val dismissLabel = TeachReplayer.findBlockingDialogDismissLabel(texts) ?: return
        a11y.tapByText(dismissLabel)
        DebugLog.info("TelegramTo1Dm", "Dismissed blocking dialog via \"$dismissLabel\"")
        delay(400L)
    }

    private suspend fun tapWithBoundedRetry(
        a11y: AgentAccessibilityService,
        label: String,
        retries: Int = BOUNDED_RETRIES
    ): String? {
        repeat(retries.coerceAtLeast(1)) { attempt ->
            val tapped = a11y.tapByText(label)
            if (tapped != null) return tapped
            if (attempt < retries - 1) {
                dismissBlockingPopupIfPresent(a11y)
                delay(350L)
            }
        }
        return null
    }

    private fun openTelegramBotDirect(rawHandle: String): Boolean {
        val handle = rawHandle.trim()
            .removePrefix("https://t.me/")
            .removePrefix("http://t.me/")
            .removePrefix("t.me/")
            .removePrefix("@")
            .trim()
        if (handle.isNotEmpty()) {
            val directOk = runCatching {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/$handle")).apply {
                    setPackage(DownloadMovieSlots.TELEGRAM_PKG)
                    if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                DebugLog.info("TelegramTo1Dm", "Opened https://t.me/$handle in ${DownloadMovieSlots.TELEGRAM_PKG}")
                true
            }.getOrDefault(false)
            if (directOk) return true
        }
        return DeviceIntents.openTelegramChat(context, rawHandle)
    }

    private suspend fun waitForActivePackage(
        a11y: AgentAccessibilityService,
        expectedPkg: String,
        timeoutMs: Long,
        intervalMs: Long = 500L
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val pkg = a11y.refreshTreeNow().packageName.trim()
            if (pkg.equals(expectedPkg, ignoreCase = true) && !pkg.equals(KAIROS_PKG, ignoreCase = true)) {
                return true
            }
            delay(intervalMs)
        }
        return false
    }

    private suspend fun waitForEditTextInPackage(
        a11y: AgentAccessibilityService,
        expectedPkg: String,
        timeoutMs: Long,
        intervalMs: Long = 350L
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val snap = a11y.refreshTreeNow()
            val pkg = snap.packageName.trim()
            if (pkg.equals(expectedPkg, ignoreCase = true) && !pkg.equals(KAIROS_PKG, ignoreCase = true)) {
                val hasEditText = snap.nodes.any {
                    it.editable || it.className.contains("EditText", ignoreCase = true)
                }
                if (hasEditText) return true
            }
            delay(intervalMs)
        }
        return false
    }

    private data class ForwardFallbackResult(
        val directUrl: String? = null,
        val sentToLinkBot: Boolean = false
    )

    /**
     * When Telegram's Forward action is blocked/unavailable:
     * 1) Check visible text / screen links for a direct http(s) URL -> straight to 1DM.
     * 2) Try Copy Link / Share button; if clipboard gets a non-t.me URL -> 1DM,
     *    if clipboard gets a t.me link -> send via ACTION_SEND to @AdvanceLinkRobot.
     */
    private suspend fun attemptForwardBlockedFallback(
        a11y: AgentAccessibilityService,
        linkBot: String,
        screenTexts: List<String>,
        onProgress: (String) -> Unit
    ): ForwardFallbackResult {
        onProgress("Forward blocked — trying fallback handoff…")
        val direct = extractDownloadUrl(screenTexts)
        if (direct != null && isValidHttpUrl(direct)) {
            return ForwardFallbackResult(directUrl = direct)
        }

        val copiedBtn = a11y.tapByText("Copy Link") ?: a11y.tapByText("Copy link") ?: a11y.tapByText("Copy")
        if (copiedBtn != null) delay(450L)
        val clip = DeviceIntents.readClipboard(context).ifBlank { a11y.copyLinkFromScreen(keyword = null).orEmpty() }.trim()
        if (clip.isNotEmpty() && isValidHttpUrl(clip)) {
            val low = clip.lowercase(Locale.US)
            if (!low.contains("t.me/") && !low.contains("telegram.me/")) {
                return ForwardFallbackResult(directUrl = clip)
            }
            // Share t.me link to @AdvanceLinkRobot via ACTION_SEND / open chat and send link.
            val shared = runCatching {
                val i = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, clip)
                    setPackage(DownloadMovieSlots.TELEGRAM_PKG)
                    if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(i)
                true
            }.getOrDefault(false)
            if (shared || openTelegramBotDirect(linkBot)) {
                delay(600L)
                val focused = waitForActivePackage(a11y, DownloadMovieSlots.TELEGRAM_PKG, 3_500L, 400L)
                if (focused) {
                    val typed = a11y.typeIntoBestField(clip)
                    if (typed) {
                        delay(250L)
                        val sent = a11y.tapSendButton(requireNonEmptyInput = true) != null || a11y.triggerImeEnterOnBestField()
                        if (sent) return ForwardFallbackResult(sentToLinkBot = true)
                    }
                }
            }
        }

        // Last resort: try tapping Share sheet button directly.
        if (a11y.tapByText("Share") != null) {
            delay(500L)
            val botPick = tapWithBoundedRetry(a11y, linkBot) ?: tapWithBoundedRetry(a11y, linkBot.removePrefix("@"))
            if (botPick != null) return ForwardFallbackResult(sentToLinkBot = true)
        }
        return ForwardFallbackResult()
    }

    private data class ForwardControlResult(
        val tapped: Boolean,
        val explicitRestriction: Boolean,
        val inspectedLabels: String,
        val targetMissing: Boolean = false
    )

    private data class RecipientForwardResult(
        val ok: Boolean,
        val detail: String,
        val inspectedLabels: String,
        val forwardSent: Boolean = false,
        val sendFailed: Boolean = false
    )

    private fun formatInspectedLabels(snap: UiSnapshot): String = snap.nodes
        .flatMap { n -> listOfNotNull(n.text.trim().takeIf { it.isNotEmpty() }, n.contentDescription.trim().takeIf { it.isNotEmpty() }) }
        .distinct()
        .take(24)
        .joinToString(" | ")
        .take(320)

    /**
     * Strict Target-File Gate: requires a matched file/media message node (matching [query] and
     * optional [requestedQuality]) and confirmed selection count >= 1 after long-click before
     * opening Telegram's Forward sheet. Never forwards an empty selection.
     */
    private suspend fun locateAndTapForwardControl(
        a11y: AgentAccessibilityService,
        query: String,
        requestedQuality: String? = extractRequestedQuality(query),
        timeoutMs: Long = FORWARD_FIND_TIMEOUT_MS
    ): ForwardControlResult {
        val deadline = System.currentTimeMillis() + timeoutMs
        var longPressAttempts = 0
        var selectionConfirmed = false
        var overflowOpened = false
        var lastLabels = ""

        fun findForwardControl(snap: UiSnapshot) = snap.nodes
            .filter { n ->
                val t = n.text.trim().lowercase(Locale.US)
                val d = n.contentDescription.trim().lowercase(Locale.US)
                forwardControlLabels.any { lbl -> t == lbl || d == lbl || t.contains("forward") || d.contains("forward") || d == "share" }
            }
            .sortedWith(
                compareByDescending<UiNode> {
                    val combined = "${it.text} ${it.contentDescription}".lowercase(Locale.US)
                    combined.contains("forward")
                }.thenByDescending { it.clickable }
                    .thenBy { it.bounds.top }
            )
            .firstOrNull()

        val initialSnap = a11y.refreshTreeNow()
        val initialSelection = extractSelectionCount(initialSnap)
        if (initialSelection >= 1) {
            selectionConfirmed = true
        } else if (findTargetFileNode(initialSnap, query, requestedQuality) == null) {
            return ForwardControlResult(
                tapped = false,
                explicitRestriction = false,
                inspectedLabels = formatInspectedLabels(initialSnap),
                targetMissing = true
            )
        }

        while (System.currentTimeMillis() <= deadline) {
            val snap = a11y.refreshTreeNow()
            lastLabels = formatInspectedLabels(snap)
            val allTexts = snap.nodes.flatMap { listOf(it.text, it.contentDescription) }.filter { it.isNotBlank() }
            if (isForwardBlocked(allTexts)) {
                return ForwardControlResult(tapped = false, explicitRestriction = true, inspectedLabels = lastLabels)
            }

            if (extractSelectionCount(snap) >= 1) {
                selectionConfirmed = true
            }

            if (!selectionConfirmed) {
                val targetNode = findTargetFileNode(snap, query, requestedQuality)
                if (targetNode == null) {
                    return ForwardControlResult(
                        tapped = false,
                        explicitRestriction = false,
                        inspectedLabels = lastLabels,
                        targetMissing = true
                    )
                }
                if (longPressAttempts < 2) {
                    longPressAttempts++
                    a11y.longPressById(targetNode.id)
                    delay(400L)
                    val afterLong = a11y.refreshTreeNow()
                    if (extractSelectionCount(afterLong) >= 1) {
                        selectionConfirmed = true
                    } else if (longPressAttempts >= 2) {
                        return ForwardControlResult(
                            tapped = false,
                            explicitRestriction = false,
                            inspectedLabels = formatInspectedLabels(afterLong),
                            targetMissing = true
                        )
                    }
                    continue
                }
                return ForwardControlResult(
                    tapped = false,
                    explicitRestriction = false,
                    inspectedLabels = lastLabels,
                    targetMissing = true
                )
            }

            val matchNode = findForwardControl(snap)
            if (matchNode != null) {
                val tapped = a11y.performActionClickById(matchNode.id) || a11y.tapById(matchNode.id) ||
                    matchNode.text.takeIf { it.isNotBlank() }?.let { a11y.tapByText(it) != null } == true ||
                    matchNode.contentDescription.takeIf { it.isNotBlank() }?.let { a11y.tapByText(it) != null } == true
                if (tapped) {
                    com.kairos.agent.core.SkillSelectorCache.put(
                        skillKey = "telegram.forward_control",
                        label = matchNode.text.ifBlank { matchNode.contentDescription },
                        boundsLeft = matchNode.bounds.left,
                        boundsTop = matchNode.bounds.top,
                        boundsRight = matchNode.bounds.right,
                        boundsBottom = matchNode.bounds.bottom
                    )
                    delay(400L)
                    val postTexts = a11y.refreshTreeNow().nodes.flatMap { listOf(it.text, it.contentDescription) }.filter { it.isNotBlank() }
                    return ForwardControlResult(
                        tapped = true,
                        explicitRestriction = isForwardBlocked(postTexts),
                        inspectedLabels = lastLabels
                    )
                }
            }
            if (!overflowOpened) {
                val overflowNode = snap.nodes.firstOrNull { n ->
                    val t = n.text.trim().lowercase(Locale.US)
                    val d = n.contentDescription.trim().lowercase(Locale.US)
                    overflowLabels.any { it == t || it == d }
                }
                if (overflowNode != null) {
                    overflowOpened = true
                    a11y.tapById(overflowNode.id)
                    delay(350L)
                    continue
                }
            }
            delay(FORWARD_POLL_MS)
        }
        return ForwardControlResult(
            tapped = false,
            explicitRestriction = false,
            inspectedLabels = lastLabels,
            targetMissing = !selectionConfirmed
        )
    }

    /**
     * Picks `linkBot` inside Telegram's Forward sheet, tries `ACTION_CLICK` on Send, waits 700ms,
     * falls back to a single `dispatchGesture` tap at the Send node center (or bottom-right fallback)
     * if still visible, and verifies the forward sheet dismissed (`forwardSent = true`).
     */
    private suspend fun pickForwardRecipientAndSend(
        a11y: AgentAccessibilityService,
        linkBot: String
    ): RecipientForwardResult {
        delay(450L)
        val linkBotClean = linkBot.removePrefix("@").trim()
        val snapInitial = a11y.refreshTreeNow()
        val visibleRecipient = snapInitial.nodes.firstOrNull { n ->
            val t = n.text.trim().lowercase(Locale.US)
            val d = n.contentDescription.trim().lowercase(Locale.US)
            val needle = linkBotClean.lowercase(Locale.US)
            needle.isNotBlank() && (t.contains(needle) || d.contains(needle))
        }
        var picked: String? = if (visibleRecipient != null && a11y.tapById(visibleRecipient.id)) {
            visibleRecipient.text.ifBlank { visibleRecipient.contentDescription }.ifBlank { linkBot }.also { lbl ->
                com.kairos.agent.core.SkillSelectorCache.put(
                    skillKey = "telegram.forward_recipient.$linkBotClean",
                    label = lbl,
                    boundsLeft = visibleRecipient.bounds.left,
                    boundsTop = visibleRecipient.bounds.top,
                    boundsRight = visibleRecipient.bounds.right,
                    boundsBottom = visibleRecipient.bounds.bottom
                )
            }
        } else {
            tapWithBoundedRetry(a11y, linkBot) ?: tapWithBoundedRetry(a11y, linkBotClean)
        }
        if (picked == null && linkBotClean.isNotBlank()) {
            val snap = a11y.refreshTreeNow()
            val searchInput = snap.nodes.firstOrNull { it.editable || it.className.contains("EditText", ignoreCase = true) }
            if (searchInput != null) {
                a11y.tapById(searchInput.id)
                delay(200L)
            } else {
                val searchIcon = snap.nodes.firstOrNull { n ->
                    val t = n.text.trim().lowercase(Locale.US)
                    val d = n.contentDescription.trim().lowercase(Locale.US)
                    t == "search" || d == "search" || d.contains("search")
                }
                if (searchIcon != null) {
                    a11y.tapById(searchIcon.id)
                    delay(350L)
                }
            }
            a11y.typeIntoBestField(linkBotClean)
            delay(550L)
            picked = tapWithBoundedRetry(a11y, linkBotClean) ?: tapWithBoundedRetry(a11y, linkBot)
        }
        val labels = formatInspectedLabels(a11y.refreshTreeNow())
        if (picked == null) {
            return RecipientForwardResult(ok = false, detail = "recipient $linkBot not found", inspectedLabels = labels)
        }

        // Wait briefly for the recipient selection caption/Send bar to render.
        delay(400L)
        val preSendSnap = a11y.refreshTreeNow()
        val preSendTexts = preSendSnap.nodes.flatMap { listOf(it.text, it.contentDescription) }.filter { it.isNotBlank() }
        if (!isForwardSheetVisible(preSendTexts)) {
            return RecipientForwardResult(
                ok = true,
                detail = "forward_sheet_closed_immediately",
                inspectedLabels = labels,
                forwardSent = true
            )
        }

        // 1) Try ACTION_CLICK on located Send node first.
        val sendNode = findForwardSheetSendNode(preSendSnap)
        var actionMethod = "none"
        if (sendNode != null && a11y.performActionClickById(sendNode.id)) {
            actionMethod = "ACTION_CLICK"
        }
        delay(SEND_DISMISS_WAIT_MS)
        val afterActionSnap = a11y.refreshTreeNow()
        val afterActionTexts = afterActionSnap.nodes.flatMap { listOf(it.text, it.contentDescription) }.filter { it.isNotBlank() }
        if (!isForwardSheetVisible(afterActionTexts)) {
            return RecipientForwardResult(
                ok = true,
                detail = if (actionMethod == "none") "manual_tap_dismissed" else "confirmed via $actionMethod",
                inspectedLabels = labels,
                forwardSent = true
            )
        }

        // 2) Still visible after 700ms: dispatch a single gesture tap at Send center (or bottom-right fallback).
        val retryNode = findForwardSheetSendNode(afterActionSnap) ?: sendNode
        val gestureOk = if (retryNode != null) {
            actionMethod = "dispatchGesture(node)"
            a11y.tapBounds(retryNode.bounds)
        } else {
            val pt = fallbackSendPoint(afterActionSnap)
            if (pt != null) {
                actionMethod = "dispatchGesture(fallback ${pt.first.toInt()},${pt.second.toInt()})"
                a11y.tapAt(pt.first, pt.second)
            } else {
                false
            }
        }
        if (!gestureOk) {
            return RecipientForwardResult(
                ok = false,
                detail = "send button missing and fallback tap failed",
                inspectedLabels = labels,
                forwardSent = false,
                sendFailed = true
            )
        }

        delay(SEND_RETRY_VERIFY_WAIT_MS)
        val finalTexts = a11y.refreshTreeNow().nodes.flatMap { listOf(it.text, it.contentDescription) }.filter { it.isNotBlank() }
        val stillInSheet = isForwardSheetVisible(finalTexts)
        return RecipientForwardResult(
            ok = !stillInSheet,
            detail = if (stillInSheet) "forward sheet still open after $actionMethod" else "confirmed via $actionMethod",
            inspectedLabels = labels,
            forwardSent = !stillInSheet,
            sendFailed = stillInSheet
        )
    }

    /**
     * Opens [linkBot] once before forwarding to clear any `START` / `Restart` gate (via ACTION_CLICK
     * with dispatchGesture fallback) and snapshots `baselineHash` so pre-existing links are ignored.
     * Returns to [returnChat] afterwards when provided.
     */
    private suspend fun prepareLinkBotAndSnapshotBaseline(
        a11y: AgentAccessibilityService,
        linkBot: String,
        returnChat: String?,
        onProgress: (String) -> Unit
    ): LinkBotBaseline {
        val opened = openTelegramBotDirect(linkBot)
        if (!opened) return LinkBotBaseline(baselineHash = "", messageSignatures = emptySet(), urlSet = emptySet())
        waitForActivePackage(a11y, DownloadMovieSlots.TELEGRAM_PKG, 4_000L, 400L)
        delay(550L)
        dismissBlockingPopupIfPresent(a11y)

        var botSnap = a11y.refreshTreeNow()
        val startBtn = findBotStartButton(botSnap)
        if (startBtn != null || !hasComposerInput(botSnap)) {
            if (startBtn != null) {
                onProgress("Tapping ${startBtn.text.ifBlank { "START" }} in $linkBot…")
                val clicked = a11y.performActionClickById(startBtn.id) || a11y.tapBounds(startBtn.bounds)
                DebugLog.info("TelegramTo1Dm", "Bot START gate click -> $clicked (${startBtn.text})")
                delay(900L)
                botSnap = a11y.refreshTreeNow()
            }
        }
        val baseline = snapshotLinkBotBaseline(botSnap)

        if (!returnChat.isNullOrBlank() && !returnChat.equals(linkBot, ignoreCase = true)) {
            a11y.pressBack()
            delay(500L)
            val backSnap = a11y.refreshTreeNow()
            val cleanReturn = returnChat.removePrefix("@").trim()
            val backInSource = cleanReturn.isNotEmpty() && backSnap.nodes.any {
                it.text.contains(cleanReturn, ignoreCase = true) ||
                    it.contentDescription.contains(cleanReturn, ignoreCase = true)
            }
            if (!backInSource) {
                openTelegramBotDirect(returnChat)
                waitForActivePackage(a11y, DownloadMovieSlots.TELEGRAM_PKG, 3_500L, 400L)
                delay(450L)
            }
        }
        return baseline
    }

    /**
     * Taps a cached `NEEDS_CHOICE` option directly in Telegram WITHOUT re-typing a search query,
     * keeping the cache intact across retries so `@PeruchazhiX1bot` is never re-queried on failure.
     */
    suspend fun selectCachedOption(
        option: CachedBotOption,
        isStopped: () -> Boolean = { false },
        onProgress: (String) -> Unit = {}
    ): TelegramTo1DmResult {
        val movieQuery = lastQueryMovie.ifBlank { option.title }
        val linkBot = lastLinkBot

        val a11y = AgentAccessibilityService.instance ?: return TelegramTo1DmResult(
            ok = false,
            outcome = DownloadMovieOutcome.ACCESSIBILITY_OFF,
            summary = "Accessibility service is off; keeping cached option #${option.index} (\"${option.title.take(35)}\")."
        )
        if (!waitForActivePackage(a11y, DownloadMovieSlots.TELEGRAM_PKG, 3_000L, 350L)) {
            openTelegramBotDirect(lastBotChat)
            waitForActivePackage(a11y, DownloadMovieSlots.TELEGRAM_PKG, 4_000L, 400L)
        }

        onProgress("Selecting cached option #${option.index}: ${option.title.take(40)}…")
        val tapped = (option.nodeId?.let { a11y.tapById(it) } == true) ||
            tapWithBoundedRetry(a11y, option.title.take(40)) != null
        if (!tapped) {
            return TelegramTo1DmResult(
                ok = false,
                outcome = DownloadMovieOutcome.FAILED,
                summary = "Could not tap cached option #${option.index} in Telegram (cache kept for retry)."
            )
        }
        delay(1_100L)
        if (isStopped()) {
            return TelegramTo1DmResult(false, DownloadMovieOutcome.FAILED, "Stopped by user (cache kept).")
        }

        // Snapshot @AdvanceLinkRobot baseline + pass START/Restart gate before forwarding.
        val linkBotBaseline = if (!linkBot.equals(lastBotChat, ignoreCase = true)) {
            prepareLinkBotAndSnapshotBaseline(
                a11y = a11y,
                linkBot = linkBot,
                returnChat = lastBotChat,
                onProgress = onProgress
            )
        } else {
            snapshotLinkBotBaseline(a11y.refreshTreeNow())
        }

        // Strict target-file selection gate + forward-sheet Send/dismissal verification.
        val requestedQuality = extractRequestedQuality(movieQuery) ?: option.qualityTag.takeIf { it.isNotBlank() }
        val locateRes = locateAndTapForwardControl(
            a11y = a11y,
            query = movieQuery,
            requestedQuality = requestedQuality,
            timeoutMs = FORWARD_FIND_TIMEOUT_MS
        )
        if (locateRes.targetMissing) {
            return TelegramTo1DmResult(
                ok = false,
                outcome = DownloadMovieOutcome.TARGET_FILE_NOT_FOUND,
                summary = "Aborted: target file for option #${option.index} (\"${option.title.take(35)}\") not found/selected (cache kept)."
            )
        }

        var sentToLinkBot = false
        var forwardSentAtMs = 0L
        var directUrl: String? = null
        var inspectedLabels = locateRes.inspectedLabels

        if (locateRes.tapped && !locateRes.explicitRestriction) {
            val pickRes = pickForwardRecipientAndSend(a11y, linkBot)
            inspectedLabels = pickRes.inspectedLabels
            if (pickRes.sendFailed) {
                return TelegramTo1DmResult(
                    ok = false,
                    outcome = DownloadMovieOutcome.FORWARD_SEND_FAILED,
                    summary = "Forward sheet stayed open after Send + gesture retry (${pickRes.detail}); cache kept."
                )
            }
            if (pickRes.ok && pickRes.forwardSent) {
                sentToLinkBot = true
                forwardSentAtMs = System.currentTimeMillis()
            }
        }
        if (!sentToLinkBot) {
            val snapTexts = a11y.refreshTreeNow().nodes.flatMap { listOf(it.text, it.contentDescription) }.filter { it.isNotBlank() }
            val fb = attemptForwardBlockedFallback(a11y, linkBot, snapTexts, onProgress)
            directUrl = fb.directUrl
            sentToLinkBot = fb.sentToLinkBot
            if (sentToLinkBot) forwardSentAtMs = System.currentTimeMillis()
        }

        if (directUrl != null) {
            clearCachedOptions()
            val resolved1Dm = resolveInstalled1DmPackage(context) ?: DownloadMovieSlots.DEFAULT_DOWNLOADER_PKG
            val (ok, _) = dispatchUrlTo1Dm(context, directUrl, resolvedPkg = resolved1Dm, fileNameHint = option.title)
            if (ok) com.kairos.agent.ui.LiveAssistantOverlayService.postExternalStatus("Queued in 1DM")
            DownloadProgressWatcher.start(context = context, queryLabel = movieQuery, onStatus = onProgress)
            return TelegramTo1DmResult(
                ok = ok,
                outcome = if (ok) DownloadMovieOutcome.STARTED else DownloadMovieOutcome.PENDING_1DM_START,
                summary = if (ok) "Queued in 1DM for #${option.index}." else "Paste ready — tap Start in 1DM.",
                extractedUrl = directUrl
            )
        }
        if (sentToLinkBot) {
            clearCachedOptions()
            val botClean = linkBot.removePrefix("@").trim()
            val waitingMsg = "Waiting on $botClean"
            onProgress(waitingMsg)
            com.kairos.agent.ui.LiveAssistantOverlayService.postExternalStatus(waitingMsg)
            openTelegramBotDirect(linkBot)
            waitForActivePackage(a11y, DownloadMovieSlots.TELEGRAM_PKG, 3_500L, 400L)
            val deadline = System.currentTimeMillis() + LINK_GEN_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline && !isStopped()) {
                delay(POLL_INTERVAL_MS)
                val snap = a11y.refreshTreeNow()
                var url = extractNewDirectLink(snap, linkBotBaseline, forwardSentAtMs)
                if (url == null) {
                    val copyBtn = hasNewCopyableLinkNode(snap, linkBotBaseline)
                    if (copyBtn != null) {
                        a11y.tapById(copyBtn.id)
                        delay(350L)
                        val clip = DeviceIntents.readClipboard(context).trim()
                        val clipLow = clip.lowercase(Locale.US)
                        if (clipLow.startsWith("https://") &&
                            !clipLow.contains("t.me/") &&
                            !clipLow.contains("telegram.me/") &&
                            clip !in linkBotBaseline.urlSet &&
                            isValidHttpUrl(clip)
                        ) {
                            url = clip
                        }
                    }
                }
                if (url != null) {
                    val approvalGate = ChannelGateHandler.detect(snap)
                    if (approvalGate.detected) {
                        return TelegramTo1DmResult(
                            ok = false,
                            outcome = DownloadMovieOutcome.PENDING_CHANNEL_APPROVAL,
                            summary = "PENDING_APPROVAL: Ready to queue \"${option.title}\" ($url). Approve to send to 1DM.",
                            extractedUrl = url
                        )
                    }
                    val resolved1Dm = resolveInstalled1DmPackage(context) ?: DownloadMovieSlots.DEFAULT_DOWNLOADER_PKG
                    val (ok, _) = dispatchUrlTo1Dm(context, url, resolvedPkg = resolved1Dm, fileNameHint = option.title)
                    if (ok) com.kairos.agent.ui.LiveAssistantOverlayService.postExternalStatus("Queued in 1DM")
                    DownloadProgressWatcher.start(context = context, queryLabel = movieQuery, onStatus = onProgress)
                    return TelegramTo1DmResult(
                        ok = ok,
                        outcome = if (ok) DownloadMovieOutcome.STARTED else DownloadMovieOutcome.PENDING_1DM_START,
                        summary = if (ok) "Queued in 1DM for #${option.index}." else "Paste ready — tap Start in 1DM.",
                        extractedUrl = url
                    )
                }
            }
            com.kairos.agent.ui.LiveAssistantOverlayService.postExternalStatus(waitingMsg)
            return TelegramTo1DmResult(
                ok = false,
                outcome = DownloadMovieOutcome.BOT_LINK_PENDING,
                summary = "Waiting on $botClean — no new link arrived within 25s (old links ignored)."
            )
        }
        // Keep cached options intact so a retry never re-queries @PeruchazhiX1bot.
        DebugLog.warn("TelegramTo1Dm", "Cached option #${option.index} forward_blocked; labels=[$inspectedLabels]")
        traceStore?.addTrace(
            TaskTraceRecord(
                goal = "$SKILL_NAME: cached #${option.index} $movieQuery",
                status = "PARTIAL",
                modelSummary = "skill_local",
                frameSummary = SKILL_NAME,
                targetPackage = DownloadMovieSlots.TELEGRAM_PKG,
                steps = listOf(
                    TraceStep(
                        stepNumber = 1,
                        thought = "forward_blocked",
                        actionJson = JSONObject().put("actionType", "tap").put("packageName", DownloadMovieSlots.TELEGRAM_PKG).toString(),
                        actionSignature = "Forward cached option #${option.index}",
                        toolOk = false,
                        toolDetail = "labels=[$inspectedLabels]",
                        verifyState = VerifyState.FAILED,
                        verifyNote = DownloadMovieOutcome.FORWARD_BLOCKED.wireName,
                        treeExcerpt = inspectedLabels,
                        packageName = DownloadMovieSlots.TELEGRAM_PKG,
                        outcome = DownloadMovieOutcome.FORWARD_BLOCKED.wireName
                    )
                )
            )
        )
        TraceJsonlExporter.exportToFile(
            context = context,
            traces = traceStore?.traces?.value?.takeLast(1).orEmpty(),
            requiredTargetPackage = DownloadMovieSlots.TELEGRAM_PKG
        )
        return TelegramTo1DmResult(
            ok = false,
            outcome = DownloadMovieOutcome.FORWARD_BLOCKED,
            summary = "Forward/Share not found for option #${option.index} after ${FORWARD_FIND_TIMEOUT_MS}ms retries (cache kept; labels logged to trace)."
        )
    }
}
