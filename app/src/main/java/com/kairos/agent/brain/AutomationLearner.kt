package com.kairos.agent.brain

import com.kairos.agent.core.DebugLog
import com.kairos.agent.memory.MemoryRepository
import com.kairos.agent.memory.SkillEntity
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

sealed interface LearningOutcome {
    data class Studying(val intentKey: String, val count: Int, val required: Int) : LearningOutcome
    data class Promoted(val intentKey: String, val stepCount: Int) : LearningOutcome
    data class Updated(val intentKey: String, val successCount: Int) : LearningOutcome
    data object Skipped : LearningOutcome
}

data class AutomationReplayResult(
    val ok: Boolean,
    val executedSteps: Int,
    val totalSteps: Int,
    val lastDetail: String,
    val slotsUsed: Map<String, String> = emptyMap()
)

data class ParameterizedTemplate(
    val triggerPattern: String,
    val actions: List<AgentAction>,
    val exampleSlots: Map<String, String>
)

/**
 * Watches successful command executions, studies repeating structural patterns,
 * and promotes stable workflows into local executable Room `SkillEntity` automations
 * so future runs execute deterministically with ZERO cloud API calls.
 *
 * Safety & parameterization rules:
 * - Stores slot placeholders (`{contact}`, `{text}`, `{app}`, `{query}`), NEVER literal user values
 *   in replayable steps (literals are kept only in `"example"` metadata).
 * - Promotes only after 2 structurally identical runs.
 * - Reuses existing `SkillEntity` rows (supports legacy JSON arrays, `auto_v2` parameterized objects,
 *   and Phase 6 `teach_v1` objects with zero Room schema migration).
 */
object AutomationLearner {
    const val STATUS_STUDYING = "auto_studying"
    const val STATUS_PROMOTED = "auto_promoted"
    const val STATUS_TEACH = "teach_v1"
    const val FORMAT_AUTO_V2 = "auto_v2"
    const val FORMAT_TEACH_V1 = "teach_v1"
    const val PROMOTE_AFTER_SUCCESSES = 2
    private const val MAX_ACTIONS = 10

    private val replayableTools = setOf(
        "open_app",
        "open_activity",
        "open_telegram_chat",
        "open_url",
        "send_whatsapp",
        "send_sms",
        "call_contact",
        "set_alarm",
        "set_timer",
        "web_search",
        "play_media_search",
        "tap_text",
        "scroll",
        "press_back",
        "press_home",
        "copy_text",
        "paste_text",
        "set_wifi",
        "set_hotspot",
        "set_bluetooth",
        "set_brightness"
    )

    private val blockedTools = setOf(
        "done",
        "ask_user",
        "wait_seconds",
        "send_voice_message",
        "delete_fact",
        "clear_all",
        "forget",
        "purchase",
        "install"
    )

    private val slotPlaceholderRegex = Regex("""\{(contact|text|app|query)\}""")

    fun normalizeTrigger(raw: String): String =
        GoalEngine.normalizeInstruction(raw)
            .trim()
            .lowercase(Locale.US)
            .trimEnd('.', '!', '?', ',', ';')
            .replace(Regex("""\s+"""), " ")
            .take(100)

    /**
     * Only promote deterministic, safe, non-ephemeral action sequences.
     * Rejects pure chat, voice notes, destructive actions, and node-ID-only taps.
     */
    fun isLearnable(rawGoal: String, actions: List<AgentAction>): Boolean {
        if (normalizeTrigger(rawGoal).length < 3) return false
        if (actions.isEmpty() || actions.size > MAX_ACTIONS) return false
        return actions.all { action ->
            val tool = action.tool.lowercase(Locale.US)
            if (tool in blockedTools) return@all false
            if (tool !in replayableTools) return@all false
            if (action.id != null && action.text.isNullOrBlank() && action.appName.isNullOrBlank()) return@all false
            true
        }
    }

    /**
     * Replaces concrete user values (contact, text, app, query) inside both the trigger phrase
     * and the action list with `{slot}` placeholders, keeping originals solely inside `exampleSlots`.
     */
    fun parameterize(rawGoal: String, actions: List<AgentAction>): ParameterizedTemplate {
        val examples = linkedMapOf<String, String>()
        var trigger = normalizeTrigger(rawGoal)

        fun registerSlot(slotName: String, rawValue: String?): String? {
            val clean = rawValue?.trim().orEmpty()
            if (clean.isEmpty()) return rawValue
            if (slotPlaceholderRegex.matches(clean)) return clean
            val needle = clean.lowercase(Locale.US)
            if (needle.length < 2 || needle !in trigger) return rawValue
            val existing = examples[slotName]
            if (existing == null) {
                examples[slotName] = clean
            }
            trigger = replaceWholeOrContained(trigger, needle, "{$slotName}")
            return "{$slotName}"
        }

        val parameterizedActions = actions.take(MAX_ACTIONS).map { a ->
            when (a.tool.lowercase(Locale.US)) {
                "send_whatsapp", "send_sms" -> a.copy(
                    contact = registerSlot("contact", a.contact),
                    text = registerSlot("text", a.text)
                )
                "call_contact" -> a.copy(
                    contact = registerSlot("contact", a.contact)
                )
                "open_app", "open_activity" -> a.copy(
                    appName = registerSlot("app", a.appName)
                )
                "web_search", "play_media_search" -> a.copy(
                    text = registerSlot("query", a.text),
                    appName = if (!a.appName.isNullOrBlank()) registerSlot("app", a.appName) else a.appName
                )
                else -> a
            }
        }

        // Remove any example entry whose placeholder isn't actually present in actions
        val usedSlots = parameterizedActions.flatMap { a ->
            listOfNotNull(a.contact, a.text, a.appName)
                .mapNotNull { slotPlaceholderRegex.find(it)?.groupValues?.get(1) }
        }.toSet()
        val cleanExamples = examples.filterKeys { it in usedSlots }

        return ParameterizedTemplate(
            triggerPattern = trigger,
            actions = parameterizedActions,
            exampleSlots = cleanExamples
        )
    }

    private fun replaceWholeOrContained(haystack: String, needle: String, placeholder: String): String {
        val wordBoundary = Regex("""(?<![a-z0-9])${Regex.escape(needle)}(?![a-z0-9])""", RegexOption.IGNORE_CASE)
        if (wordBoundary.containsMatchIn(haystack)) {
            return wordBoundary.replaceFirst(haystack, placeholder)
        }
        return haystack.replaceFirst(needle, placeholder, ignoreCase = true)
    }

    fun serializeActions(actions: List<AgentAction>): String {
        val arr = JSONArray()
        actions.take(MAX_ACTIONS).forEach { arr.put(it.toJson()) }
        return arr.toString()
    }

    fun serializeParameterized(template: ParameterizedTemplate): String {
        val actionsArr = JSONArray()
        template.actions.take(MAX_ACTIONS).forEach { actionsArr.put(it.toJson()) }
        val exObj = JSONObject()
        template.exampleSlots.forEach { (k, v) -> exObj.put(k, v) }
        return JSONObject()
            .put("format", FORMAT_AUTO_V2)
            .put("triggerPattern", template.triggerPattern)
            .put("actions", actionsArr)
            .put("example", exObj)
            .toString()
    }

    fun deserializeActions(stepsJson: String): List<AgentAction> = runCatching {
        val raw = stepsJson.trim()
        val arr = if (raw.startsWith("{")) {
            val obj = JSONObject(raw)
            if (obj.optString("format") == FORMAT_TEACH_V1) return emptyList()
            obj.optJSONArray("actions") ?: return emptyList()
        } else {
            JSONArray(raw)
        }
        buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: arr.optString(i)
                    .takeIf { it.trim().startsWith("{") }
                    ?.let { s -> runCatching { JSONObject(s) }.getOrNull() }
                    ?: continue
                add(AgentAction.fromJson(obj))
            }
        }
    }.getOrDefault(emptyList())

    fun readExampleSlots(stepsJson: String): Map<String, String> = runCatching {
        val raw = stepsJson.trim()
        if (!raw.startsWith("{")) return emptyMap()
        val obj = JSONObject(raw)
        val ex = obj.optJSONObject("example") ?: return emptyMap()
        buildMap {
            val keys = ex.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                put(k, ex.optString(k))
            }
        }
    }.getOrDefault(emptyMap())

    fun isTeachSkill(skill: SkillEntity): Boolean {
        if (skill.verificationSteps == STATUS_TEACH) return true
        return skill.stepsJson.trim().contains("\"format\":\"$FORMAT_TEACH_V1\"") ||
            skill.stepsJson.trim().contains("\"format\": \"$FORMAT_TEACH_V1\"")
    }

    /** Computes a canonical structural fingerprint (ignores literal user values once parameterized). */
    fun sequenceFingerprint(actions: List<AgentAction>): String =
        actions.joinToString("|") { a ->
            listOf(
                a.tool.lowercase(Locale.US),
                a.appName.orEmpty().lowercase(Locale.US),
                a.contact.orEmpty().lowercase(Locale.US),
                a.username.orEmpty().lowercase(Locale.US),
                a.text.orEmpty().lowercase(Locale.US),
                a.direction.orEmpty().lowercase(Locale.US),
                a.enabled?.toString().orEmpty()
            ).joinToString(":")
        }

    /** Matches a raw user command against a parameterized trigger pattern and extracts slot values. */
    fun matchPattern(pattern: String, rawInput: String): Map<String, String>? {
        val normPattern = normalizeTrigger(pattern)
        val normInput = normalizeTrigger(rawInput)
        if (normPattern == normInput) return emptyMap()
        if (!normPattern.contains("{")) return null

        val slotNames = mutableListOf<String>()
        val regexStr = buildString {
            append("^")
            var cursor = 0
            for (m in slotPlaceholderRegex.findAll(normPattern)) {
                append(Regex.escape(normPattern.substring(cursor, m.range.first)))
                slotNames.add(m.groupValues[1])
                append("(.+?)")
                cursor = m.range.last + 1
            }
            append(Regex.escape(normPattern.substring(cursor)))
            append("$")
        }
        val match = Regex(regexStr, RegexOption.IGNORE_CASE).matchEntire(normInput) ?: return null
        return buildMap {
            slotNames.forEachIndexed { idx, name ->
                val v = match.groupValues.getOrNull(idx + 1)?.trim().orEmpty()
                if (v.isEmpty()) return null
                put(name, v)
            }
        }
    }

    /** Substitutes runtime slots into parameterized actions; fails cleanly if a required placeholder is missing. */
    fun applySlots(actions: List<AgentAction>, slots: Map<String, String>): Pair<List<AgentAction>, String?> {
        val out = mutableListOf<AgentAction>()
        for (a in actions) {
            fun resolve(v: String?): String? {
                if (v == null) return null
                var res: String = v
                for (m in slotPlaceholderRegex.findAll(v)) {
                    val slot = m.groupValues[1]
                    val replacement = slots[slot]?.takeIf { it.isNotBlank() }
                        ?: return null
                    res = res.replace(m.value, replacement)
                }
                return res
            }
            if (a.contact != null && resolve(a.contact) == null) return emptyList<AgentAction>() to "missing slot {contact}"
            if (a.text != null && resolve(a.text) == null) return emptyList<AgentAction>() to "missing slot {text/query}"
            if (a.appName != null && resolve(a.appName) == null) return emptyList<AgentAction>() to "missing slot {app}"
            out.add(
                a.copy(
                    contact = resolve(a.contact),
                    text = resolve(a.text),
                    appName = resolve(a.appName)
                )
            )
        }
        return out to null
    }

    suspend fun recordSuccess(
        memoryRepository: MemoryRepository,
        rawGoal: String,
        appPackage: String,
        actions: List<AgentAction>
    ): LearningOutcome {
        if (!isLearnable(rawGoal, actions)) return LearningOutcome.Skipped
        val template = parameterize(rawGoal, actions)
        val intentKey = template.triggerPattern
        val newJson = serializeParameterized(template)
        val newFingerprint = sequenceFingerprint(template.actions)
        val existing = memoryRepository.findSkillByIntentKey(intentKey)

        if (existing == null) {
            memoryRepository.saveSkill(
                SkillEntity(
                    appPackage = appPackage.ifBlank { "global" },
                    intentKey = intentKey,
                    stepsJson = newJson,
                    verificationSteps = STATUS_STUDYING,
                    successCount = 1,
                    failureCount = 0,
                    lastUsedAt = System.currentTimeMillis(),
                    enabled = false
                )
            )
            DebugLog.info(
                "AutoLearn",
                "Studying \"$intentKey\" (1/$PROMOTE_AFTER_SUCCESSES, ${template.actions.size} step(s), slots=${template.exampleSlots.keys})"
            )
            return LearningOutcome.Studying(intentKey, 1, PROMOTE_AFTER_SUCCESSES)
        }

        val existingActions = deserializeActions(existing.stepsJson)
        val sameSequence = existingActions.isNotEmpty() && sequenceFingerprint(existingActions) == newFingerprint

        if (!sameSequence) {
            memoryRepository.updateSkill(
                existing.copy(
                    appPackage = appPackage.ifBlank { existing.appPackage },
                    stepsJson = newJson,
                    verificationSteps = STATUS_STUDYING,
                    successCount = 1,
                    failureCount = 0,
                    lastUsedAt = System.currentTimeMillis(),
                    enabled = false
                )
            )
            DebugLog.info("AutoLearn", "Sequence changed for \"$intentKey\" — re-studying (1/$PROMOTE_AFTER_SUCCESSES)")
            return LearningOutcome.Studying(intentKey, 1, PROMOTE_AFTER_SUCCESSES)
        }

        val nextCount = existing.successCount + 1
        val shouldPromote = existing.verificationSteps != STATUS_PROMOTED && nextCount >= PROMOTE_AFTER_SUCCESSES
        val nextStatus = if (shouldPromote || existing.verificationSteps == STATUS_PROMOTED) STATUS_PROMOTED else STATUS_STUDYING
        memoryRepository.updateSkill(
            existing.copy(
                stepsJson = newJson,
                verificationSteps = nextStatus,
                successCount = nextCount,
                lastUsedAt = System.currentTimeMillis(),
                enabled = nextStatus == STATUS_PROMOTED
            )
        )
        return if (shouldPromote) {
            DebugLog.info("AutoLearn", "PROMOTED \"$intentKey\" to local zero-API automation (${template.actions.size} step(s))")
            LearningOutcome.Promoted(intentKey, template.actions.size)
        } else if (nextStatus == STATUS_PROMOTED) {
            LearningOutcome.Updated(intentKey, nextCount)
        } else {
            LearningOutcome.Studying(intentKey, nextCount, PROMOTE_AFTER_SUCCESSES)
        }
    }

    /** Executes a promoted local skill sequentially with ZERO cloud API calls and slot substitution. */
    suspend fun replaySkill(
        skill: SkillEntity,
        toolRegistry: ToolRegistry,
        runtimeSlots: Map<String, String> = emptyMap(),
        isStopped: () -> Boolean,
        onProgress: (String) -> Unit
    ): AutomationReplayResult {
        val rawActions = deserializeActions(skill.stepsJson)
        if (rawActions.isEmpty()) {
            return AutomationReplayResult(false, 0, 0, "Learned automation has no executable steps.")
        }
        val (actions, slotErr) = applySlots(rawActions, runtimeSlots)
        if (slotErr != null) {
            return AutomationReplayResult(false, 0, rawActions.size, slotErr, runtimeSlots)
        }
        DebugLog.info("AutoLearn", "REPLAY skill \"${skill.intentKey}\" with slots $runtimeSlots")
        var executed = 0
        var lastDetail = ""
        for ((idx, action) in actions.withIndex()) {
            if (isStopped()) {
                return AutomationReplayResult(false, executed, actions.size, "Stopped before step ${idx + 1}.", runtimeSlots)
            }
            onProgress("Local automation (${idx + 1}/${actions.size}): ${action.tool}")
            val res = toolRegistry.executeSuspend(action)
            lastDetail = res.detail
            if (!res.ok) {
                DebugLog.warn(
                    "AutoLearn",
                    "Replay failed on \"${skill.intentKey}\" step ${idx + 1}/${actions.size} (${action.tool}): ${res.detail}"
                )
                return AutomationReplayResult(false, executed, actions.size, res.detail, runtimeSlots)
            }
            executed++
            if (idx < actions.lastIndex) delay(350L)
        }
        DebugLog.info("AutoLearn", "Replayed \"${skill.intentKey}\" locally ($executed/${actions.size} steps, 0 API calls)")
        return AutomationReplayResult(true, executed, actions.size, lastDetail, runtimeSlots)
    }

    /** Finds a matching promoted skill (exact OR slot-pattern) and returns (skill, extractedSlots). */
    fun findMatchingSkill(skills: List<SkillEntity>, rawInput: String): Pair<SkillEntity, Map<String, String>>? {
        for (skill in skills) {
            if (!isReplayableSkill(skill)) continue
            val matched = matchPattern(skill.intentKey, rawInput)
            if (matched != null) return skill to matched
        }
        return null
    }

    /** Checks whether a promoted auto-learned skill has valid executable JSON actions. */
    fun isReplayableSkill(skill: SkillEntity): Boolean {
        if (!skill.enabled || skill.verificationSteps != STATUS_PROMOTED) return false
        val raw = skill.stepsJson.trim()
        if (raw.contains("\"format\":\"$FORMAT_TEACH_V1\"") || raw.contains("\"format\": \"$FORMAT_TEACH_V1\"")) {
            return false
        }
        return deserializeActions(raw).isNotEmpty()
    }
}
