package com.kairos.agent.brain

import com.kairos.agent.core.AgentConfig
import com.kairos.agent.device.UiSnapshot
import org.json.JSONArray
import org.json.JSONObject

enum class SubgoalStatus {
    PENDING,
    ACTIVE,
    DONE,
    BLOCKED,
    SKIPPED
}

enum class SubgoalKind {
    OPEN_APP,
    SEARCH,
    CHOOSE_ONE,
    SEND_MESSAGE,
    FORWARD_MESSAGE,
    COPY_ARTIFACT,
    PASTE_ARTIFACT,
    SHARE,
    WAIT_DOWNLOAD,
    READ_CONTENT,
    NAVIGATE,
    GENERAL
}

data class Subgoal(
    val id: String,
    val description: String,
    val successCriterion: String,
    val kind: SubgoalKind = SubgoalKind.GENERAL,
    val targetKeyword: String = "",
    val app: String = "",
    val inputArtifact: String = "",
    val outputArtifact: String = "",
    val status: SubgoalStatus = SubgoalStatus.PENDING,
    val evidence: String = "",
    val stepsUsed: Int = 0,
    val startedAtMs: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("description", description)
        put("successCriterion", successCriterion)
        put("kind", kind.name)
        put("status", status.name)
        if (targetKeyword.isNotBlank()) put("targetKeyword", targetKeyword)
        if (app.isNotBlank()) put("app", app)
        if (inputArtifact.isNotBlank()) put("inputArtifact", inputArtifact)
        if (outputArtifact.isNotBlank()) put("outputArtifact", outputArtifact)
        if (evidence.isNotBlank()) put("evidence", evidence)
        put("stepsUsed", stepsUsed)
    }

    companion object {
        fun fromJson(obj: JSONObject, index: Int): Subgoal {
            val id = obj.optString("id").ifBlank { "SG${index + 1}" }
            val desc = obj.optString("description").ifBlank { obj.optString("title") }.ifBlank { "Step ${index + 1}" }
            val crit = obj.optString("successCriterion").ifBlank { obj.optString("criterion") }.ifBlank { "Expected state visible on screen" }
            val kind = GoalEngine.inferSubgoalKind("$desc $crit")
            val keyword = obj.optString("targetKeyword").ifBlank { GoalEngine.extractPrimaryKeyword(desc) }
            val appName = obj.optString("app").ifBlank { GoalEngine.inferAppFromClause(desc) }
            val inArt = obj.optString("inputArtifact").ifBlank { GoalEngine.inferInputArtifact(kind) }
            val outArt = obj.optString("outputArtifact").ifBlank { GoalEngine.inferOutputArtifact(kind, desc) }
            return Subgoal(
                id = id,
                description = desc.trim(),
                successCriterion = crit.trim(),
                kind = kind,
                targetKeyword = keyword,
                app = appName,
                inputArtifact = inArt,
                outputArtifact = outArt
            )
        }
    }
}

enum class RiskCategory {
    NONE,
    MUTE_UNMUTE,
    VOLUME_KEY,
    DND_RINGER,
    DELETE,
    DIFFERENT_CHAT,
    CHANGE_SETTINGS,
    INSTALL,
    PURCHASE,
    SEND,
    CALL,
    GRANT_PERMISSION
}

data class TaskSpec(
    val goal: String,
    val originalInstruction: String,
    val normalizedInstruction: String,
    val subgoals: List<Subgoal>,
    val constraints: List<String> = emptyList(),
    val forbiddenActions: List<String> = defaultForbiddenActions(),
    val allowedRiskyCategories: Set<RiskCategory> = emptySet(),
    val maxSteps: Int = AgentConfig.MAX_AUTONOMOUS_STEPS,
    val maxSeconds: Int = AgentConfig.MAX_TASK_SECONDS,
    val selectionCriteria: String = "best match or first clear result",
    val ambiguousQuestion: String? = null,
    val choices: List<String> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("goal", goal)
        put("subgoals", JSONArray().apply { subgoals.forEach { put(it.toJson()) } })
        put("constraints", JSONArray().apply { constraints.forEach { put(it) } })
        put("forbiddenActions", JSONArray().apply { forbiddenActions.forEach { put(it) } })
        put("maxSteps", maxSteps)
        put("maxSeconds", maxSeconds)
        if (!ambiguousQuestion.isNullOrBlank()) put("ambiguousQuestion", ambiguousQuestion)
        if (choices.isNotEmpty()) put("choices", JSONArray().apply { choices.forEach { put(it) } })
    }

    companion object {
        fun defaultForbiddenActions(): List<String> = listOf(
            "volume_keys",
            "mute_or_unmute",
            "dnd_or_ringer_toggle",
            "notification_toggle",
            "delete_content",
            "install_or_purchase"
        )
    }
}

data class ActionLedgerEntry(
    val stepNumber: Int,
    val screenSignature: String,
    val targetElement: String,
    val action: String,
    val subgoalId: String,
    val outcome: String,
    val timestampMs: Long = System.currentTimeMillis()
)

data class UndoRecord(
    val id: String,
    val description: String,
    val undoAction: AgentAction,
    val previousClipboard: String? = null,
    val timestampMs: Long = System.currentTimeMillis()
)

data class ProgressState(
    val spec: TaskSpec,
    val currentSubgoalIndex: Int = 0,
    val notes: Map<String, String> = emptyMap(),
    val evidenceBySubgoal: Map<String, String> = emptyMap(),
    val ledger: List<ActionLedgerEntry> = emptyList(),
    val undoRecords: List<UndoRecord> = emptyList(),
    val stepsUsedTotal: Int = 0,
    val noProgressStreak: Int = 0,
    val unchangedScreenStreak: Int = 0,
    val lastScreenSignature: String = "",
    val stuckBannerText: String? = null,
    val startTimeMs: Long = System.currentTimeMillis(),
    val hasChosenOptionForSubgoal: Set<String> = emptySet()
) {
    val currentSubgoal: Subgoal?
        get() = spec.subgoals.getOrNull(currentSubgoalIndex)

    val completedSubgoals: List<Subgoal>
        get() = spec.subgoals.filter { it.status == SubgoalStatus.DONE }

    val pendingSubgoals: List<Subgoal>
        get() = spec.subgoals.filter { it.status != SubgoalStatus.DONE && it.status != SubgoalStatus.SKIPPED }

    val isAllDone: Boolean
        get() = spec.subgoals.isNotEmpty() && spec.subgoals.all { it.status == SubgoalStatus.DONE || it.status == SubgoalStatus.SKIPPED }

    fun withActiveSubgoalStarted(nowMs: Long = System.currentTimeMillis()): ProgressState {
        val sg = currentSubgoal ?: return this
        if (sg.status == SubgoalStatus.ACTIVE && sg.startedAtMs > 0L) return this
        val updated = spec.subgoals.mapIndexed { idx, item ->
            if (idx == currentSubgoalIndex) {
                item.copy(
                    status = SubgoalStatus.ACTIVE,
                    startedAtMs = if (item.startedAtMs > 0L) item.startedAtMs else nowMs
                )
            } else item
        }
        return copy(spec = spec.copy(subgoals = updated))
    }

    fun markCurrentDone(evidence: String, nowMs: Long = System.currentTimeMillis()): ProgressState {
        val sg = currentSubgoal ?: return this
        val updated = spec.subgoals.mapIndexed { idx, item ->
            if (idx == currentSubgoalIndex) {
                item.copy(status = SubgoalStatus.DONE, evidence = evidence.take(120))
            } else item
        }
        val nextIdx = updated.indexOfFirst { it.status != SubgoalStatus.DONE && it.status != SubgoalStatus.SKIPPED }
            .let { if (it < 0) updated.size else it }
        val activated = updated.mapIndexed { idx, item ->
            if (idx == nextIdx && item.status == SubgoalStatus.PENDING) {
                item.copy(status = SubgoalStatus.ACTIVE, startedAtMs = nowMs)
            } else item
        }
        return copy(
            spec = spec.copy(subgoals = activated),
            currentSubgoalIndex = nextIdx,
            evidenceBySubgoal = evidenceBySubgoal + (sg.id to evidence.take(120)),
            noProgressStreak = 0,
            unchangedScreenStreak = 0,
            stuckBannerText = null
        )
    }

    fun markCurrentBlocked(reason: String): ProgressState {
        val sg = currentSubgoal ?: return this
        val updated = spec.subgoals.mapIndexed { idx, item ->
            if (idx == currentSubgoalIndex) item.copy(status = SubgoalStatus.BLOCKED, evidence = reason.take(120))
            else item
        }
        return copy(
            spec = spec.copy(subgoals = updated),
            stuckBannerText = "Stuck on ${sg.id}: ${sg.description.take(48)}"
        )
    }

    fun incrementStepForCurrent(madeProgress: Boolean, screenUnchanged: Boolean, newScreenSig: String): ProgressState {
        val updated = spec.subgoals.mapIndexed { idx, item ->
            if (idx == currentSubgoalIndex) item.copy(stepsUsed = item.stepsUsed + 1) else item
        }
        val nextNoProgress = if (madeProgress) 0 else noProgressStreak + 1
        val nextUnchanged = if (screenUnchanged) unchangedScreenStreak + 1 else 0
        return copy(
            spec = spec.copy(subgoals = updated),
            stepsUsedTotal = stepsUsedTotal + 1,
            noProgressStreak = nextNoProgress,
            unchangedScreenStreak = nextUnchanged,
            lastScreenSignature = newScreenSig
        )
    }

    fun withNote(key: String, value: String): ProgressState =
        if (value.isBlank()) this else copy(notes = notes + (key to value.take(120)))

    fun withLedgerEntry(entry: ActionLedgerEntry): ProgressState =
        copy(ledger = ledger + entry)

    fun withUndo(record: UndoRecord): ProgressState =
        copy(undoRecords = undoRecords + record)

    fun withChosenOption(subgoalId: String): ProgressState =
        copy(hasChosenOptionForSubgoal = hasChosenOptionForSubgoal + subgoalId)

    fun formatForPrompt(lastSteps: List<String>): String = buildString {
        appendLine("TASK_SPEC_GOAL: ${spec.goal}")
        appendLine("BUDGET: steps=${stepsUsedTotal}/${spec.maxSteps} | currentSubgoalSteps=${currentSubgoal?.stepsUsed ?: 0}/${AgentConfig.MAX_SUBGOAL_STEPS}")
        appendLine("SELECTION_RULE: ${spec.selectionCriteria}. Pick EXACTLY ONE option; never tap multiple alternatives.")
        appendLine("FORBIDDEN: ${spec.forbiddenActions.joinToString(", ")} (NEVER press volume keys or mute/DND/notification controls unless explicitly allowed).")
        appendLine("SUBGOALS:")
        spec.subgoals.forEach { sg ->
            val ev = evidenceBySubgoal[sg.id]?.let { " [evidence: $it]" }.orEmpty()
            val cur = if (sg.id == currentSubgoal?.id) " <-- CURRENT" else ""
            appendLine("- ${sg.id} [${sg.status.name}] ${sg.description} | criterion: ${sg.successCriterion}$ev$cur")
        }
        if (notes.isNotEmpty()) {
            appendLine("SCRATCHPAD_NOTES: " + notes.entries.joinToString("; ") { "${it.key}=${it.value}" })
        }
        if (lastSteps.isNotEmpty()) {
            appendLine("LAST_5_STEPS:")
            lastSteps.takeLast(5).forEach { appendLine("  $it") }
        }
        if (!stuckBannerText.isNullOrBlank()) {
            appendLine("STALL_STATE: $stuckBannerText — try a different strategy or replan from current screen.")
        }
        val activeId = currentSubgoal?.id ?: "DONE"
        appendLine("REQUIRED: In \"thought\" explicitly include \"[$activeId]\" naming the active subgoal this action serves. Do NOT act for completed subgoals.")
    }.trim()
}

enum class CompletionOutcome(val label: String) {
    DONE("Done"),
    PARTLY_DONE("Partly Done"),
    FAILED("Failed"),
    STOPPED("Stopped"),
    ASK_USER("Needs Input")
}

data class CompletionReport(
    val outcome: CompletionOutcome,
    val goal: String,
    val completedSubgoals: List<String>,
    val pendingSubgoals: List<String>,
    val stoppedAtStep: Int,
    val stoppedAtSubgoal: String,
    val reason: String,
    val undoRecords: List<UndoRecord> = emptyList(),
    val offerSaveSkill: Boolean = false,
    val spokenSummary: String,
    val displaySummary: String,
    val askChoices: List<String> = emptyList()
)

object GoalEngine {

    private val typoReplacements = listOf(
        Regex("\\b8n\\b", RegexOption.IGNORE_CASE) to "in",
        Regex("\\bdownalod\\b", RegexOption.IGNORE_CASE) to "download",
        Regex("\\bdwnld\\b", RegexOption.IGNORE_CASE) to "download",
        Regex("\\bperchazhi\\b", RegexOption.IGNORE_CASE) to "peruchazhi",
        Regex("\\bwtsp\\b", RegexOption.IGNORE_CASE) to "whatsapp",
        Regex("\\bwhtsapp\\b", RegexOption.IGNORE_CASE) to "whatsapp",
        Regex("\\bwatsapp\\b", RegexOption.IGNORE_CASE) to "whatsapp",
        Regex("\\btelgram\\b", RegexOption.IGNORE_CASE) to "telegram",
        Regex("\\btele\\b", RegexOption.IGNORE_CASE) to "telegram",
        Regex("\\bfwd\\b", RegexOption.IGNORE_CASE) to "forward",
        Regex("\\bmsg\\b", RegexOption.IGNORE_CASE) to "message",
        Regex("\\bpls\\b", RegexOption.IGNORE_CASE) to "please",
        Regex("\\bsrch\\b", RegexOption.IGNORE_CASE) to "search",
        Regex("\\bsetings\\b", RegexOption.IGNORE_CASE) to "settings",
        Regex("\\bsettigns\\b", RegexOption.IGNORE_CASE) to "settings",
        Regex("\\bcalender\\b", RegexOption.IGNORE_CASE) to "calendar",
        Regex("\\bnotificaton\\b", RegexOption.IGNORE_CASE) to "notification"
    )

    fun normalizeInstruction(raw: String): String {
        var out = raw.trim().replace(Regex("\\s+"), " ")
        typoReplacements.forEach { (pattern, replacement) ->
            out = pattern.replace(out, replacement)
        }
        return out
    }

    fun detectAllowedRiskyCategories(normalizedText: String): Set<RiskCategory> {
        val lower = normalizedText.lowercase()
        val allowed = mutableSetOf<RiskCategory>()
        if (Regex("\\b(mute|unmute|silence chat|silent notification)\\b").containsMatchIn(lower)) {
            allowed.add(RiskCategory.MUTE_UNMUTE)
        }
        if (Regex("\\b(volume|louder|quieter|turn up|turn down|sound level)\\b").containsMatchIn(lower)) {
            allowed.add(RiskCategory.VOLUME_KEY)
        }
        if (Regex("\\b(do not disturb|dnd|ringer|silent mode|vibrate mode)\\b").containsMatchIn(lower)) {
            allowed.add(RiskCategory.DND_RINGER)
        }
        if (Regex("\\b(delete|remove|erase|clear all)\\b").containsMatchIn(lower)) {
            allowed.add(RiskCategory.DELETE)
        }
        if (Regex("\\b(toggle|turn on|turn off|enable|disable|change|switch)\\s+(wi-?fi|wifi|bluetooth|airplane|hotspot|dark mode|brightness|settings)\\b").containsMatchIn(lower) ||
            Regex("\\b(wi-?fi|wifi|bluetooth)\\s+(on|off|toggle)\\b").containsMatchIn(lower) ||
            lower.contains("toggle wi-fi") || lower.contains("toggle wifi") || lower.contains("only because i asked")
        ) {
            allowed.add(RiskCategory.CHANGE_SETTINGS)
        }
        if (Regex("\\b(install|update app)\\b").containsMatchIn(lower)) {
            allowed.add(RiskCategory.INSTALL)
        }
        if (Regex("\\b(buy|purchase|checkout|order now|pay )\\b").containsMatchIn(lower)) {
            allowed.add(RiskCategory.PURCHASE)
        }
        if (Regex("\\b(forward|share to|send to)\\b").containsMatchIn(lower)) {
            allowed.add(RiskCategory.DIFFERENT_CHAT)
        }
        return allowed
    }

    private val actionableVerbRegex = Regex(
        """\b(?:open|launch|close|kill|force\s+stop|forcestop|send|message|msg|text|whatsapp|sms|telegram|call|dial|video\s+call|search|find|look\s+up|download|get|install|uninstall|forward|share|copy|paste|type|tap|click|scroll|swipe|press|back|home|recents|screenshot|set\s+(?:an?\s+)?(?:alarm|timer|reminder)|alarm|timer|remind|wake\s+me|turn\s+(?:on|off)|switch\s+(?:on|off)|toggle|enable|disable|mute|unmute|dnd|brightness|volume|wifi|wi-fi|bluetooth|hotspot|tethering|airplane|dark\s+mode|study\s+mode|play|pause|resume|skip|next|previous|navigate|directions|route|read|check|show|list|remember|save|note|forget|pin|recall|delete|erase|clear|upload|reply|join|start|run)\b""",
        RegexOption.IGNORE_CASE
    )
    private val nonActionableComplaintRegex = Regex(
        """\b(?:wasting|waste\s+my|api\s+tokens?|my\s+tokens?|fool|idiot|stupid|dumb|useless|shut\s+up|myre|myru|poda|fuck|shit|wtf|suck|worst|annoying|broken|hate\s+you|stop\s+wasting)\b""",
        RegexOption.IGNORE_CASE
    )
    private val metaSubgoalRegex = Regex(
        """\b(?:acknowledge|acknowledgment|acknowledgement|apologiz|apology|complaint|display\s+an?\s+(?:acknowledg|message|response|reply)|minimize\s+(?:unnecessary|token)|save\s+tokens?|token\s+consumption|waste\s+tokens?|api\s+tokens?|respond\s+to\s+(?:the\s+)?user|reply\s+to\s+(?:the\s+)?user|answer\s+(?:the\s+)?user|stop\s+wasting)\b""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Returns true ONLY when the user is requesting a concrete device/app/tool action.
     * Returns false for chat, venting, complaints, insults, token complaints, or pure Q&A.
     */
    fun isActionableTask(rawText: String): Boolean {
        val cleaned = normalizeInstruction(rawText).trim()
        if (cleaned.isEmpty()) return false
        val lower = cleaned.lowercase()
        val hasDeviceTarget = PendingTaskManager.extractAppFromText(cleaned) != null ||
            Regex("""(?:https?://|t\.me/@?|@[A-Za-z0-9_]{3,}|wi-?fi|hotspot|bluetooth|alarm|timer|battery|brightness|volume|dnd|study\s+mode|screen|screenshot)""", RegexOption.IGNORE_CASE)
                .containsMatchIn(cleaned)
        if (nonActionableComplaintRegex.containsMatchIn(lower) && !hasDeviceTarget) {
            return false
        }
        // Pure question without an explicit device target is conversational Q&A, not UI automation
        val isPureQuestion = Regex("""^(?:what|who|why|how|when|where|which|can\s+you\s+explain|explain|define|tell\s+me\s+about|is\s+it|are\s+you|do\s+you)\b""", RegexOption.IGNORE_CASE)
            .containsMatchIn(lower)
        if (isPureQuestion && !hasDeviceTarget) {
            return false
        }
        return actionableVerbRegex.containsMatchIn(lower)
    }

    /** Returns true for planner-invented meta-subgoals that never manipulate device UI. */
    fun isMetaSubgoal(description: String): Boolean =
        metaSubgoalRegex.containsMatchIn(description)

    fun buildDeterministicTaskSpec(rawInstruction: String): TaskSpec {
        val normalized = normalizeInstruction(rawInstruction)
        val lower = normalized.lowercase()
        val allowedRisky = detectAllowedRiskyCategories(normalized)
        val forbidden = TaskSpec.defaultForbiddenActions().filterNot { f ->
            when (f) {
                "volume_keys" -> RiskCategory.VOLUME_KEY in allowedRisky
                "mute_or_unmute" -> RiskCategory.MUTE_UNMUTE in allowedRisky
                "dnd_or_ringer_toggle" -> RiskCategory.DND_RINGER in allowedRisky
                "delete_content" -> RiskCategory.DELETE in allowedRisky
                "install_or_purchase" -> RiskCategory.INSTALL in allowedRisky || RiskCategory.PURCHASE in allowedRisky
                else -> false
            }
        }

        // Split multi-sentence / multi-clause instructions into ordered subgoals
        val rawClauses = normalized
            .split(Regex("(?:\\s*,?\\s+(?:and\\s+then|then|after\\s+that|next)\\s+|(?<=[.!?])\\s+|\\s*;\\s+|\\s+and\\s+(?=(?:open|search|find|send|forward|share|copy|paste|download|scroll|set|read|tap|wait|toggle|join)\\b))", RegexOption.IGNORE_CASE))
            .map { it.trim().trimEnd('.', ',', ';') }
            .filter { it.length >= 2 }

        val clauses = if (rawClauses.isEmpty()) listOf(normalized) else rawClauses.take(8)
        val downloadSpec = if (clauses.size == 1) parseDownloadFromApp(normalized) else null
        val subgoals = if (downloadSpec != null) {
            val (item, app) = downloadSpec
            val now = System.currentTimeMillis()
            val itemKeyword = extractPrimaryKeyword(item).ifBlank { item.take(24) }
            listOf(
                Subgoal(
                    id = "SG1",
                    description = "Open $app",
                    successCriterion = inferSuccessCriterion("Open $app", SubgoalKind.OPEN_APP),
                    kind = SubgoalKind.OPEN_APP,
                    targetKeyword = app,
                    status = SubgoalStatus.ACTIVE,
                    startedAtMs = now
                ),
                Subgoal(
                    id = "SG2",
                    description = "Search for $item in $app",
                    successCriterion = inferSuccessCriterion("Search $item", SubgoalKind.SEARCH),
                    kind = SubgoalKind.SEARCH,
                    targetKeyword = itemKeyword,
                    status = SubgoalStatus.PENDING
                ),
                Subgoal(
                    id = "SG3",
                    description = "Download $item",
                    successCriterion = inferSuccessCriterion("Download $item", SubgoalKind.WAIT_DOWNLOAD),
                    kind = SubgoalKind.WAIT_DOWNLOAD,
                    targetKeyword = itemKeyword,
                    status = SubgoalStatus.PENDING
                )
            )
        } else {
            var currentApp = ""
            var lastProducedArtifact = ""
            clauses.mapIndexed { idx, clause ->
                val kind = inferSubgoalKind(clause)
                val detectedApp = inferAppFromClause(clause)
                if (detectedApp.isNotBlank()) {
                    currentApp = detectedApp
                }
                val outArtifact = inferOutputArtifact(kind, clause)
                val inArtifact = when {
                    kind == SubgoalKind.PASTE_ARTIFACT && lastProducedArtifact.isNotBlank() -> lastProducedArtifact
                    kind == SubgoalKind.FORWARD_MESSAGE && lastProducedArtifact.isNotBlank() -> lastProducedArtifact
                    else -> inferInputArtifact(kind)
                }
                if (outArtifact.isNotBlank()) {
                    lastProducedArtifact = outArtifact
                }
                Subgoal(
                    id = "SG${idx + 1}",
                    description = clause,
                    successCriterion = inferSuccessCriterion(clause, kind),
                    kind = kind,
                    targetKeyword = extractPrimaryKeyword(clause),
                    app = currentApp,
                    inputArtifact = inArtifact,
                    outputArtifact = outArtifact,
                    status = if (idx == 0) SubgoalStatus.ACTIVE else SubgoalStatus.PENDING,
                    startedAtMs = if (idx == 0) System.currentTimeMillis() else 0L
                )
            }
        }

        val constraints = buildList {
            add("Max ${AgentConfig.MAX_SUBGOAL_STEPS} steps and 45s per subgoal")
            add("Max ${AgentConfig.MAX_AUTONOMOUS_STEPS} total steps per task")
            add("Pick exactly one matching option when alternatives appear")
            if (RiskCategory.MUTE_UNMUTE !in allowedRisky) add("Do not mute chats or toggle notifications")
            if (RiskCategory.VOLUME_KEY !in allowedRisky) add("Do not press volume keys")
        }

        val selectionCriteria = when {
            lower.contains("1080") -> "1080p quality, first matching result"
            lower.contains("720") -> "720p quality, first matching result"
            lower.contains("480") -> "480p quality, first matching result"
            lower.contains("smallest") || lower.contains("small size") -> "smallest file size"
            lower.contains("largest") || lower.contains("best quality") || lower.contains("hd") -> "highest quality"
            lower.contains("malayalam") -> "Malayalam language, first matching result"
            lower.contains("english") -> "English language, first matching result"
            lower.contains("latest") || lower.contains("newest") -> "most recent item"
            else -> "first clear matching result"
        }

        val (ambiguousQ, choices) = detectAmbiguity(normalized)

        return TaskSpec(
            goal = normalized.take(180),
            originalInstruction = rawInstruction,
            normalizedInstruction = normalized,
            subgoals = subgoals,
            constraints = constraints,
            forbiddenActions = forbidden,
            allowedRiskyCategories = allowedRisky,
            maxSteps = AgentConfig.MAX_AUTONOMOUS_STEPS,
            maxSeconds = AgentConfig.MAX_TASK_SECONDS,
            selectionCriteria = selectionCriteria,
            ambiguousQuestion = ambiguousQ,
            choices = choices
        )
    }

    fun detectAmbiguity(normalized: String): Pair<String?, List<String>> {
        val lower = normalized.lowercase().trim()
        return when {
            lower in setOf("open", "open app", "launch", "launch app") ->
                "Which app would you like me to open?" to listOf("Settings", "Chrome", "Telegram", "WhatsApp")
            lower in setOf("send message", "send a message", "send sms", "message", "text", "send whatsapp") ->
                "Who should I send the message to?" to listOf("Saved Messages", "My own number", "Pick a contact")
            Regex("^(?:send|forward|share)\\s+(?:it|this|that)$", RegexOption.IGNORE_CASE).matches(lower) ->
                "Where should I send it?" to listOf("Saved Messages", "WhatsApp", "Telegram", "Share sheet")
            Regex("^(?:set\\s+(?:an\\s+)?alarm)$", RegexOption.IGNORE_CASE).matches(lower) ->
                "What time should I set the alarm for?" to listOf("07:00", "07:30", "08:00", "09:00")
            else -> null to emptyList()
        }
    }

    fun parseTaskSpecJson(raw: String, fallbackInstruction: String): TaskSpec {
        val fallback = buildDeterministicTaskSpec(fallbackInstruction)
        val obj = runCatching {
            val cleaned = cleanModelText(raw)
            val s = cleaned.indexOf('{')
            val e = cleaned.lastIndexOf('}')
            if (s < 0 || e <= s) return fallback
            JSONObject(cleaned.substring(s, e + 1))
        }.getOrNull() ?: return fallback

        val goal = obj.optString("goal").ifBlank { fallback.goal }
        val sgArr = obj.optJSONArray("subgoals")
        val subgoals = if (sgArr != null && sgArr.length() > 0) {
            (0 until sgArr.length().coerceAtMost(8)).mapNotNull { idx ->
                sgArr.optJSONObject(idx)?.let { Subgoal.fromJson(it, idx) }
            }.filterNot { isMetaSubgoal(it.description) }
        } else {
            fallback.subgoals
        }.mapIndexed { idx, sg ->
            if (idx == 0) sg.copy(status = SubgoalStatus.ACTIVE, startedAtMs = System.currentTimeMillis())
            else sg
        }

        val constraintsArr = obj.optJSONArray("constraints")
        val constraints = if (constraintsArr != null && constraintsArr.length() > 0) {
            (0 until constraintsArr.length()).mapNotNull { constraintsArr.optString(it).takeIf(String::isNotBlank) }
        } else fallback.constraints

        val maxSteps = obj.optInt("maxSteps", AgentConfig.MAX_AUTONOMOUS_STEPS).coerceIn(1, AgentConfig.MAX_AUTONOMOUS_STEPS)
        val maxSeconds = obj.optInt("maxSeconds", AgentConfig.MAX_TASK_SECONDS).coerceIn(30, 300)
        val ambig = obj.optString("ambiguousQuestion").takeIf { it.isNotBlank() && it != "null" }
            ?: fallback.ambiguousQuestion
        val choicesArr = obj.optJSONArray("choices")
        val choices = if (choicesArr != null && choicesArr.length() > 0) {
            (0 until choicesArr.length()).mapNotNull { choicesArr.optString(it).takeIf(String::isNotBlank) }.take(5)
        } else fallback.choices

        return fallback.copy(
            goal = goal,
            subgoals = subgoals,
            constraints = constraints,
            maxSteps = maxSteps,
            maxSeconds = maxSeconds,
            ambiguousQuestion = ambig,
            choices = choices
        )
    }

    fun taskSpecPrompt(normalizedInstruction: String, memoryBlock: String, currentPkg: String): String = buildString {
        appendLine("Convert the user instruction into a strict TaskSpec JSON before taking any device action.")
        appendLine("INSTRUCTION: $normalizedInstruction")
        appendLine("CURRENT_APP: ${currentPkg.ifBlank { "unknown" }}")
        if (memoryBlock.isNotBlank()) {
            appendLine()
            appendLine(memoryBlock)
        }
        appendLine()
        appendLine("Return ONE JSON object ONLY (no markdown):")
        appendLine("""{"goal":"short normalized goal","subgoals":[{"id":"SG1","description":"...","successCriterion":"observable screen state","targetKeyword":"optional"}],"constraints":["..."],"forbiddenActions":["volume_keys","mute_or_unmute","dnd_or_ringer_toggle"],"maxSteps":25,"maxSeconds":240,"ambiguousQuestion":null,"choices":[]}""")
        appendLine("Rules: Split multi-part device actions into 1-6 ordered subgoals. Every subgoal must target observable UI state. NEVER emit meta-subgoals like acknowledging complaints, displaying chat replies, or minimizing token usage. For pure chat/complaints return subgoals:[].")
    }.trim()

    fun checkSubgoalAlreadyMet(subgoal: Subgoal, tree: UiSnapshot, notes: Map<String, String>): String? {
        val pkg = tree.packageName.lowercase()
        val kw = subgoal.targetKeyword.trim().lowercase()
        return when (subgoal.kind) {
            SubgoalKind.OPEN_APP -> {
                if (kw.isNotBlank() && pkg.contains(kw)) {
                    "App \"$kw\" is already open ($pkg)"
                } else null
            }
            SubgoalKind.CHOOSE_ONE -> {
                notes["chosen_item_${subgoal.id}"]?.let { "Already chose \"$it\"" }
            }
            SubgoalKind.SEARCH -> {
                if (notes["searched_${subgoal.id}"] != null && tree.nodes.size >= 4) {
                    "Search results already visible for \"${notes["searched_${subgoal.id}"]}\""
                } else null
            }
            SubgoalKind.SEND_MESSAGE -> {
                notes["sent_${subgoal.id}"]?.let { "Message already sent & verified ($it)" }
            }
            SubgoalKind.FORWARD_MESSAGE -> {
                notes["forwarded_${subgoal.id}"]?.let { "Forwarded & verified ($it)" }
            }
            SubgoalKind.SHARE -> {
                notes["shared_${subgoal.id}"]?.let { "Shared ($it)" }
            }
            SubgoalKind.WAIT_DOWNLOAD -> {
                val lowerText = tree.nodes.joinToString(" ") { "${it.text} ${it.contentDescription}" }.lowercase()
                if (kw.isNotBlank() && lowerText.contains(kw) &&
                    (lowerText.contains("completed") || lowerText.contains("downloaded") || lowerText.contains("100%"))
                ) {
                    "Download completed for \"$kw\""
                } else null
            }
            else -> null
        }
    }

    /**
     * Checks Anti-Repeat Ledger + Selection Rule:
     * - Blocks exact same (screenSignature, target, action) unless screen changed since last attempt.
     * - Blocks tapping a second alternative search result during a CHOOSE_ONE subgoal.
     */
    fun checkRepeatViolation(
        state: ProgressState,
        screenSignature: String,
        action: AgentAction,
        activeSubgoal: Subgoal
    ): String? {
        val target = actionTargetElement(action)
        val isChoiceTap = activeSubgoal.kind == SubgoalKind.CHOOSE_ONE &&
            action.tool in setOf("tap", "tap_text")
        if (isChoiceTap && activeSubgoal.id in state.hasChosenOptionForSubgoal) {
            return "Selection rule: already chose one option for ${activeSubgoal.id}; never tap a second alternative."
        }
        val exactPrior = state.ledger.lastOrNull {
            it.screenSignature == screenSignature &&
                it.action == action.tool &&
                it.targetElement == target &&
                it.subgoalId == activeSubgoal.id
        }
        if (exactPrior != null && exactPrior.outcome != "ok_screen_changed") {
            return "Anti-repeat: already ran ${action.tool}($target) on this unchanged screen (${exactPrior.outcome})."
        }
        return null
    }

    /**
     * Validates that the planner's `thought` references the active subgoal (and not a completed one).
     * Allows deterministic/empty-thought actions internally when tagged by caller.
     */
    fun validateThoughtSubgoal(
        thought: String?,
        activeSubgoal: Subgoal,
        completedIds: Set<String>
    ): String? {
        val t = thought.orEmpty().trim()
        if (t.isEmpty()) return null
        val mentionedIds = Regex("\\bSG\\d+\\b", RegexOption.IGNORE_CASE)
            .findAll(t)
            .map { it.value.uppercase() }
            .toSet()
        if (mentionedIds.isNotEmpty() && activeSubgoal.id.uppercase() !in mentionedIds) {
            val bad = mentionedIds.firstOrNull { it in completedIds }
            return if (bad != null) {
                "Action thought serves completed subgoal $bad instead of active ${activeSubgoal.id}."
            } else {
                "Action thought targets ${mentionedIds.joinToString(",")} instead of active ${activeSubgoal.id}."
            }
        }
        return null
    }

    fun actionTargetElement(action: AgentAction): String =
        when {
            action.id != null -> "#${action.id}"
            !action.appName.isNullOrBlank() -> action.appName
            !action.contact.isNullOrBlank() -> action.contact
            !action.username.isNullOrBlank() -> action.username
            !action.phone.isNullOrBlank() -> action.phone
            !action.text.isNullOrBlank() -> action.text.take(36)
            !action.direction.isNullOrBlank() -> action.direction
            else -> "screen"
        }

    fun screenSignature(tree: UiSnapshot, treeHash: Int): String =
        "${tree.packageName}|${tree.windowTitle.take(24)}|$treeHash"

    fun scoreProgress(
        prevHash: Int,
        nextHash: Int,
        prevPkg: String,
        nextPkg: String,
        prevNodesCount: Int,
        nextNodesCount: Int,
        criterionJustMet: Boolean,
        newInfoCaptured: Boolean
    ): Boolean = criterionJustMet ||
        newInfoCaptured ||
        nextHash != prevHash ||
        (nextPkg.isNotBlank() && nextPkg != prevPkg) ||
        kotlin.math.abs(nextNodesCount - prevNodesCount) >= 3

    fun buildCompletionReport(
        state: ProgressState,
        outcome: CompletionOutcome,
        reason: String,
        offerSaveSkill: Boolean = false,
        askChoices: List<String> = emptyList()
    ): CompletionReport {
        val completedLabels = state.spec.subgoals
            .filter { it.status == SubgoalStatus.DONE }
            .map { "${it.id}: ${it.description}${if (it.evidence.isNotBlank()) " (${it.evidence})" else ""}" }
        val pendingLabels = state.spec.subgoals
            .filter { it.status != SubgoalStatus.DONE && it.status != SubgoalStatus.SKIPPED }
            .map { "${it.id}: ${it.description}" }
        val activeSg = state.currentSubgoal?.id ?: "complete"
        val stoppedStep = state.stepsUsedTotal

        val spoken = when (outcome) {
            CompletionOutcome.DONE -> "Done. Completed ${completedLabels.size} subgoals for ${state.spec.goal.take(40)}."
            CompletionOutcome.PARTLY_DONE -> "Partly done: ${completedLabels.size} of ${state.spec.subgoals.size} finished. ${reason.take(60)}"
            CompletionOutcome.STOPPED -> "Stopped at step $stoppedStep, subgoal $activeSg."
            CompletionOutcome.ASK_USER -> reason.split(".").firstOrNull()?.take(90) ?: "Need your choice to continue."
            CompletionOutcome.FAILED -> "Failed at step $stoppedStep, subgoal $activeSg. ${reason.take(60)}"
        }.split(Regex("\\s+")).take(AgentConfig.MAX_SPOKEN_WORDS).joinToString(" ")

        val display = buildString {
            appendLine("${outcome.label.uppercase()} · ${state.spec.goal}")
            appendLine("Progress: ${completedLabels.size}/${state.spec.subgoals.size} subgoals · Steps: $stoppedStep/${state.spec.maxSteps}")
            if (completedLabels.isNotEmpty()) {
                appendLine("Completed:")
                completedLabels.forEach { appendLine("  ✓ $it") }
            }
            if (pendingLabels.isNotEmpty()) {
                appendLine("Pending:")
                pendingLabels.forEach { appendLine("  • $it") }
            }
            if (reason.isNotBlank()) {
                appendLine("Note: $reason")
            }
            if (outcome != CompletionOutcome.DONE && outcome != CompletionOutcome.ASK_USER) {
                appendLine("Stopped at: step $stoppedStep, subgoal $activeSg")
            }
            if (state.undoRecords.isNotEmpty()) {
                appendLine("Undo available: ${state.undoRecords.size} reversible change(s).")
            }
        }.trim()

        return CompletionReport(
            outcome = outcome,
            goal = state.spec.goal,
            completedSubgoals = completedLabels,
            pendingSubgoals = pendingLabels,
            stoppedAtStep = stoppedStep,
            stoppedAtSubgoal = activeSg,
            reason = reason,
            undoRecords = state.undoRecords,
            offerSaveSkill = offerSaveSkill && outcome == CompletionOutcome.DONE && state.stepsUsedTotal >= 2,
            spokenSummary = spoken,
            displaySummary = display,
            askChoices = askChoices
        )
    }

    private val downloadFromAppRegex = Regex(
        """^(?:please\s+)?(?:download|get)\s+(.+?)\s+(?:from|on|in)\s+(telegram|whatsapp|chrome|youtube|browser|drive)(?:\s+app)?$""",
        RegexOption.IGNORE_CASE
    )

    /** Parses single-clause requests like "download <item> from telegram" -> Pair(item, appLabel). */
    fun parseDownloadFromApp(raw: String): Pair<String, String>? {
        val cleaned = normalizeInstruction(raw).trimEnd('.', '!', '?')
        val m = downloadFromAppRegex.matchEntire(cleaned) ?: return null
        val item = m.groupValues[1].trim()
        val rawApp = m.groupValues[2].trim().lowercase()
        if (item.isBlank()) return null
        val app = when (rawApp) {
            "telegram" -> "Telegram"
            "whatsapp" -> "WhatsApp"
            "chrome" -> "Chrome"
            "youtube" -> "YouTube"
            "drive" -> "Drive"
            else -> rawApp.replaceFirstChar { it.uppercase() }
        }
        return item to app
    }

    internal fun inferSubgoalKind(text: String): SubgoalKind {
        val l = text.lowercase()
        return when {
            "paste" in l -> SubgoalKind.PASTE_ARTIFACT
            "copy" in l -> SubgoalKind.COPY_ARTIFACT
            "forward" in l -> SubgoalKind.FORWARD_MESSAGE
            "share" in l -> SubgoalKind.SHARE
            "wait" in l && "download" in l -> SubgoalKind.WAIT_DOWNLOAD
            "download" in l && ("check" in l || "finish" in l || "complete" in l) -> SubgoalKind.WAIT_DOWNLOAD
            l.startsWith("download ") -> SubgoalKind.WAIT_DOWNLOAD
            "search" in l || "look up" in l || "find " in l -> SubgoalKind.SEARCH
            "choose" in l || "pick" in l || "select" in l -> SubgoalKind.CHOOSE_ONE
            "send" in l || "message" in l || "reply" in l || "whatsapp" in l || "sms" in l -> SubgoalKind.SEND_MESSAGE
            "read" in l || "tell me" in l -> SubgoalKind.READ_CONTENT
            "open" in l || "launch" in l || "go to" in l -> SubgoalKind.OPEN_APP
            "scroll" in l || "back" in l -> SubgoalKind.NAVIGATE
            else -> SubgoalKind.GENERAL
        }
    }

    internal fun inferAppFromClause(clause: String): String {
        val l = clause.lowercase()
        return when {
            "1dm" in l || "1 dm" in l -> "1DM"
            "adm" in l -> "ADM"
            "telegram" in l -> "Telegram"
            "whatsapp" in l -> "WhatsApp"
            "chrome" in l -> "Chrome"
            "youtube" in l -> "YouTube"
            "drive" in l -> "Drive"
            "settings" in l -> "Settings"
            else -> {
                val m = Regex("""(?:open|launch|go\s+to|in|into)\s+(?:app\s+)?([A-Z][A-Za-z0-9+._-]{1,24}|app\s+[A-Za-z0-9])""").find(clause)
                m?.groupValues?.getOrNull(1)?.trim().orEmpty()
            }
        }
    }

    internal fun inferOutputArtifact(kind: SubgoalKind, clause: String): String {
        val l = clause.lowercase()
        return when {
            kind == SubgoalKind.COPY_ARTIFACT && ("link" in l || "url" in l) -> "{copied_link}"
            kind == SubgoalKind.COPY_ARTIFACT -> "{copied_text}"
            kind == SubgoalKind.CHOOSE_ONE -> "{chosen_item}"
            kind == SubgoalKind.SEARCH && ("reply" in l || "item" in l) -> "{chosen_item}"
            else -> ""
        }
    }

    internal fun inferInputArtifact(kind: SubgoalKind): String = when (kind) {
        SubgoalKind.PASTE_ARTIFACT -> "{copied_link}"
        else -> ""
    }

    private fun inferSuccessCriterion(clause: String, kind: SubgoalKind): String = when (kind) {
        SubgoalKind.OPEN_APP -> "Target app is in foreground"
        SubgoalKind.SEARCH -> "Search results are visible on screen"
        SubgoalKind.CHOOSE_ONE -> "Exactly one matching item is selected/opened"
        SubgoalKind.SEND_MESSAGE -> "Input box is empty and outgoing message appears"
        SubgoalKind.FORWARD_MESSAGE -> "Forwarded message is visible in target chat"
        SubgoalKind.COPY_ARTIFACT -> "Clipboard contains expected text or URL matching hand-off"
        SubgoalKind.PASTE_ARTIFACT -> "Target field contains the pasted artifact value"
        SubgoalKind.SHARE -> "Share destination received the item"
        SubgoalKind.WAIT_DOWNLOAD -> "Download progress reaches completed state"
        SubgoalKind.READ_CONTENT -> "Requested text/title is extracted from screen"
        SubgoalKind.NAVIGATE -> "Screen scroll position or window updated"
        SubgoalKind.GENERAL -> "Expected UI change for \"${clause.take(40)}\" is visible"
    }

    internal fun extractPrimaryKeyword(clause: String): String {
        val stopWords = setOf(
            "open", "launch", "go", "to", "the", "a", "an", "and", "then", "in", "on", "for",
            "search", "find", "look", "up", "send", "forward", "share", "message", "chat", "app",
            "from", "with", "that", "this", "it", "please", "my", "me", "read", "first", "result"
        )
        return clause.split(Regex("[^a-zA-Z0-9@._-]+"))
            .firstOrNull { it.length >= 3 && it.lowercase() !in stopWords }
            .orEmpty()
    }

    private val urlHandoffRegex = Regex("""^(?:https?|ftp)://\S+|^magnet:\?\S+""", RegexOption.IGNORE_CASE)

    /** Verifies a copy hand-off matches expected content (e.g. URL regex when copying a link). */
    fun verifyCopyHandoff(clipboardText: String, expectUrl: Boolean): Boolean {
        val trimmed = clipboardText.trim()
        if (trimmed.isEmpty()) return false
        return if (expectUrl) urlHandoffRegex.containsMatchIn(trimmed) else true
    }

    /** Verifies a paste hand-off actually placed the expected artifact into the target field. */
    fun verifyPasteHandoff(fieldText: String, expectedArtifact: String): Boolean {
        val field = fieldText.trim()
        val expected = expectedArtifact.trim()
        if (field.isEmpty() || expected.isEmpty()) return false
        return field.contains(expected, ignoreCase = true) ||
            (expected.length >= 16 && field.contains(expected.take(16), ignoreCase = true))
    }
}
