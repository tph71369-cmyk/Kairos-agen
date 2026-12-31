package com.kairos.agent.teach

import com.kairos.agent.core.AgentConfig
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Raw accessibility event snapshot captured while Teach Mode is recording (never contains passwords). */
data class RawTeachEvent(
    val timestampMs: Long,
    val eventType: RawTeachEventType,
    val packageName: String,
    val activityName: String = "",
    val windowTitle: String = "",
    val className: String = "",
    val viewIdResourceName: String = "",
    val text: String = "",
    val contentDescription: String = "",
    val parentSignature: String = "",
    val siblingIndex: Int = -1,
    val leftFrac: Float = 0f,
    val topFrac: Float = 0f,
    val rightFrac: Float = 0f,
    val bottomFrac: Float = 0f,
    val isPassword: Boolean = false,
    val isEditable: Boolean = false,
    val isScrollable: Boolean = false,
    val scrollDeltaX: Int = 0,
    val scrollDeltaY: Int = 0,
    val fromIndex: Int = -1,
    val toIndex: Int = -1,
    val thumbnailPath: String? = null,
    val fieldHint: String = "",
    val markedAsVariable: Boolean = false
)

enum class RawTeachEventType {
    CLICK,
    LONG_CLICK,
    TEXT_CHANGED,
    SCROLLED,
    FOCUSED,
    WINDOW_STATE_CHANGED,
    WINDOW_CONTENT_CHANGED,
    BACK_PRESSED
}

/** Policy controlling how replay reacts when an unexpected modal dialog interrupts a step. */
enum class UnexpectedDialogPolicy(val wireName: String) {
    DISMISS("dismiss"),
    BACK("back"),
    ABORT("abort");

    companion object {
        fun fromWire(value: String?): UnexpectedDialogPolicy =
            entries.firstOrNull { it.wireName.equals(value?.trim(), ignoreCase = true) } ?: DISMISS
    }
}

/**
 * Ranked node selector using semantic descriptors (`viewIdResourceName`, `text`,
 * `contentDescription`) first, falling back to resolution-independent relative bounds (0..1 fractions)
 * rather than raw screen pixels.
 */
data class NodeSelector(
    val viewIdResourceName: String = "",
    val text: String = "",
    val contentDescription: String = "",
    val className: String = "",
    val parentSignature: String = "",
    val siblingIndex: Int = -1,
    val relLeft: Float = 0f,
    val relTop: Float = 0f,
    val relRight: Float = 0f,
    val relBottom: Float = 0f,
    val stabilityScore: Float = 0f
) {
    fun centerXFrac(): Float = (relLeft + relRight) * 0.5f
    fun centerYFrac(): Float = (relTop + relBottom) * 0.5f

    fun isEmpty(): Boolean =
        viewIdResourceName.isBlank() &&
            text.isBlank() &&
            contentDescription.isBlank() &&
            className.isBlank() &&
            relRight <= relLeft

    fun hasSemanticSelector(): Boolean =
        viewIdResourceName.isNotBlank() || text.isNotBlank() || contentDescription.isNotBlank()

    fun summary(): String = when {
        viewIdResourceName.isNotBlank() -> "#${viewIdResourceName.substringAfterLast("/")}"
        text.isNotBlank() -> "\"${text.take(24)}\""
        contentDescription.isNotBlank() -> "desc:\"${contentDescription.take(24)}\""
        className.isNotBlank() -> className.substringAfterLast(".")
        else -> "bounds(${"%.2f".format(centerXFrac())},${"%.2f".format(centerYFrac())})"
    }

    fun toJson(): JSONObject = JSONObject()
        .put("viewId", viewIdResourceName)
        .put("text", text)
        .put("desc", contentDescription)
        .put("cls", className)
        .put("parentSig", parentSignature)
        .put("siblingIdx", siblingIndex)
        .put("l", relLeft.toDouble())
        .put("t", relTop.toDouble())
        .put("r", relRight.toDouble())
        .put("b", relBottom.toDouble())
        .put("stability", stabilityScore.toDouble())

    companion object {
        fun fromJson(obj: JSONObject?): NodeSelector {
            if (obj == null) return NodeSelector()
            return NodeSelector(
                viewIdResourceName = obj.optString("viewId"),
                text = obj.optString("text"),
                contentDescription = obj.optString("desc"),
                className = obj.optString("cls"),
                parentSignature = obj.optString("parentSig"),
                siblingIndex = obj.optInt("siblingIdx", -1),
                relLeft = obj.optDouble("l", 0.0).toFloat(),
                relTop = obj.optDouble("t", 0.0).toFloat(),
                relRight = obj.optDouble("r", 0.0).toFloat(),
                relBottom = obj.optDouble("b", 0.0).toFloat(),
                stabilityScore = obj.optDouble("stability", 0.0).toFloat()
            )
        }
    }
}

enum class TeachStepType(val wireName: String, val canonicalActionType: String) {
    OPEN_APP("open_app", "open_app"),
    TAP("tap", "tap"),
    LONG_PRESS("long_press", "tap"),
    TYPE("type", "input_text"),
    SCROLL("scroll", "scroll"),
    PRESS_BACK("press_back", "back"),
    WAIT_FOR("wait_for", "wait"),
    COPY_TEXT("copy_text", "copy_text"),
    PASTE_INTO("paste_into", "paste_into");

    companion object {
        fun fromWire(value: String?): TeachStepType = when (value?.trim()?.lowercase()) {
            "open_app" -> OPEN_APP
            "tap" -> TAP
            "long_press" -> LONG_PRESS
            "type", "input_text", "input", "set_text", "action_set_text" -> TYPE
            "scroll" -> SCROLL
            "press_back", "back" -> PRESS_BACK
            "wait_for", "wait" -> WAIT_FOR
            "copy_text" -> COPY_TEXT
            "paste_into" -> PASTE_INTO
            else -> TAP
        }
    }
}

data class VerifyExpectation(
    val expectedPackage: String = "",
    val expectedWindowTitle: String = "",
    val expectedVisibleText: String = ""
) {
    fun isEmpty(): Boolean =
        expectedPackage.isBlank() && expectedWindowTitle.isBlank() && expectedVisibleText.isBlank()

    fun toJson(): JSONObject = JSONObject()
        .put("pkg", expectedPackage)
        .put("title", expectedWindowTitle)
        .put("text", expectedVisibleText)

    companion object {
        fun fromJson(obj: JSONObject?): VerifyExpectation {
            if (obj == null) return VerifyExpectation()
            return VerifyExpectation(
                expectedPackage = obj.optString("pkg"),
                expectedWindowTitle = obj.optString("title"),
                expectedVisibleText = obj.optString("text")
            )
        }
    }
}

data class TeachStep(
    val id: String = UUID.randomUUID().toString().take(8),
    val type: TeachStepType,
    /** Required foreground app guard package for this step. */
    val packageName: String = "",
    /** Optional Activity or Dialog class name observed when recording this step. */
    val activityName: String = "",
    val selector: NodeSelector = NodeSelector(),
    val fallbackSelectors: List<NodeSelector> = emptyList(),
    /** Text payload for TYPE or direction/text for SCROLL/WAIT_FOR. Replaced with `{slot}` when parameterized. */
    val value: String = "",
    val scrollDirection: String = "",
    val scrollAmount: Int = 1,
    val waitTimeoutMs: Long = 3_000L,
    /** Step-level replay timeout guard (default 5000ms). */
    val timeoutMs: Long = AgentConfig.TEACH_DEFAULT_STEP_TIMEOUT_MS,
    /** Behavior when an unexpected blocking modal dialog interrupts this step. */
    val onUnexpectedDialog: UnexpectedDialogPolicy = UnexpectedDialogPolicy.DISMISS,
    val verify: VerifyExpectation = VerifyExpectation(),
    val isPassword: Boolean = false,
    val askUserAtReplay: Boolean = false,
    val slotName: String? = null,
    val exampleValue: String = "",
    val thumbnailPath: String? = null,
    val avgSettleMs: Long = 600L,
    val fieldHint: String = "",
    val markedAsVariable: Boolean = false
) {
    val actionType: String get() = type.canonicalActionType
    val targetText: String get() = selector.text
    val contentDesc: String get() = selector.contentDescription
    val resourceId: String get() = selector.viewIdResourceName

    fun humanLabel(): String = when (type) {
        TeachStepType.OPEN_APP -> "Open ${packageName.substringAfterLast(".").ifBlank { value }}"
        TeachStepType.TAP -> "Tap ${selector.summary()}"
        TeachStepType.LONG_PRESS -> "Long-press ${selector.summary()}"
        TeachStepType.TYPE -> when {
            isPassword || askUserAtReplay -> "Type [ask user at replay]"
            !slotName.isNullOrBlank() -> "Type {$slotName} into ${selector.summary()}"
            else -> "Type \"${value.take(28)}\""
        }
        TeachStepType.SCROLL -> "Scroll ${scrollDirection.ifBlank { "down" }} (x$scrollAmount)"
        TeachStepType.PRESS_BACK -> "Press Back"
        TeachStepType.WAIT_FOR -> "Wait for ${value.ifBlank { verify.expectedVisibleText.ifBlank { verify.expectedPackage.ifBlank { "screen" } } }} (${waitTimeoutMs}ms)"
        TeachStepType.COPY_TEXT -> {
            val out = value.ifBlank { slotName.orEmpty().ifBlank { "copied_link" } }
            "Copy text into {$out}"
        }
        TeachStepType.PASTE_INTO -> {
            val src = value.ifBlank { slotName.orEmpty().ifBlank { "copied_link" } }
            "Paste {$src} into ${selector.summary()}"
        }
    }

    fun toJson(): JSONObject {
        val fbArr = JSONArray()
        fallbackSelectors.forEach { fbArr.put(it.toJson()) }
        return JSONObject()
            .put("id", id)
            .put("type", type.wireName)
            .put("actionType", actionType)
            .put("inputMethod", if (type == TeachStepType.TYPE) "set_text" else "")
            .put("pkg", packageName)
            .put("packageName", packageName)
            .put("activityName", activityName)
            .put("targetText", if (isPassword) "" else targetText)
            .put("contentDesc", if (isPassword) "" else contentDesc)
            .put("resourceId", resourceId)
            .put("selector", selector.toJson())
            .put("fallbacks", fbArr)
            .put("value", if (isPassword) "" else value)
            .put("scrollDir", scrollDirection)
            .put("scrollAmt", scrollAmount)
            .put("waitMs", waitTimeoutMs)
            .put("timeoutMs", timeoutMs)
            .put("onUnexpectedDialog", onUnexpectedDialog.wireName)
            .put("verify", verify.toJson())
            .put("isPassword", isPassword)
            .put("askUser", askUserAtReplay)
            .put("slot", slotName.orEmpty())
            .put("thumb", thumbnailPath.orEmpty())
            .put("settleMs", avgSettleMs)
            .put("fieldHint", fieldHint)
            .put("markedVar", markedAsVariable)
    }

    companion object {
        private fun optClean(obj: JSONObject, key: String): String {
            if (!obj.has(key) || obj.isNull(key)) return ""
            return obj.optString(key, "").trim().takeUnless { it.equals("null", ignoreCase = true) }.orEmpty()
        }

        fun fromJson(obj: JSONObject): TeachStep {
            val fbArr = obj.optJSONArray("fallbacks")
            val fallbacks = buildList {
                if (fbArr != null) {
                    for (i in 0 until fbArr.length()) {
                        fbArr.optJSONObject(i)?.let { add(NodeSelector.fromJson(it)) }
                    }
                }
            }
            val isPw = obj.optBoolean("isPassword", false)
            val parsedSelector = NodeSelector.fromJson(obj.optJSONObject("selector"))
            val mergedSelector = parsedSelector.copy(
                viewIdResourceName = parsedSelector.viewIdResourceName.ifBlank { optClean(obj, "resourceId") },
                text = if (isPw) "" else parsedSelector.text.ifBlank { optClean(obj, "targetText") },
                contentDescription = if (isPw) "" else parsedSelector.contentDescription.ifBlank { optClean(obj, "contentDesc") }
            )
            val rawActionType = optClean(obj, "type").ifBlank { optClean(obj, "actionType") }
            val resolvedPkg = optClean(obj, "packageName").ifBlank { optClean(obj, "pkg") }
            val resolvedTimeout = obj.optLong("timeoutMs", AgentConfig.TEACH_DEFAULT_STEP_TIMEOUT_MS)
                .coerceIn(1_000L, 20_000L)
            return TeachStep(
                id = optClean(obj, "id").ifBlank { UUID.randomUUID().toString().take(8) },
                type = TeachStepType.fromWire(rawActionType),
                packageName = resolvedPkg,
                activityName = optClean(obj, "activityName"),
                selector = mergedSelector,
                fallbackSelectors = fallbacks,
                value = if (isPw) "" else optClean(obj, "value"),
                scrollDirection = optClean(obj, "scrollDir"),
                scrollAmount = obj.optInt("scrollAmt", 1).coerceAtLeast(1),
                waitTimeoutMs = obj.optLong("waitMs", 3_000L).coerceIn(500L, 15_000L),
                timeoutMs = resolvedTimeout,
                onUnexpectedDialog = UnexpectedDialogPolicy.fromWire(optClean(obj, "onUnexpectedDialog")),
                verify = VerifyExpectation.fromJson(obj.optJSONObject("verify")),
                isPassword = isPw,
                askUserAtReplay = obj.optBoolean("askUser", isPw),
                slotName = optClean(obj, "slot").takeIf { it.isNotBlank() },
                thumbnailPath = optClean(obj, "thumb").takeIf { it.isNotBlank() },
                avgSettleMs = obj.optLong("settleMs", 600L).coerceIn(150L, 5_000L),
                fieldHint = optClean(obj, "fieldHint"),
                markedAsVariable = obj.optBoolean("markedVar", false)
            )
        }
    }
}

data class TeachSlot(
    val name: String,
    val label: String = name.replaceFirstChar { it.uppercase() },
    val required: Boolean = true,
    val example: String = "",
    val promptEn: String = "What value should I use for $name?",
    val promptMl: String = "$name എന്തായിരിക്കണം?"
) {
    fun toJson(): JSONObject = JSONObject()
        .put("name", name)
        .put("label", label)
        .put("required", required)
        .put("example", example)
        .put("promptEn", promptEn)
        .put("promptMl", promptMl)

    companion object {
        fun fromJson(obj: JSONObject): TeachSlot {
            val name = obj.optString("name")
            return TeachSlot(
                name = name,
                label = obj.optString("label").ifBlank { name.replaceFirstChar { it.uppercase() } },
                required = obj.optBoolean("required", true),
                example = obj.optString("example"),
                promptEn = obj.optString("promptEn").ifBlank { "What value should I use for $name?" },
                promptMl = obj.optString("promptMl").ifBlank { "$name എന്തായിരിക്കണം?" }
            )
        }
    }
}

/**
 * JSON payload stored inside existing Room `SkillEntity.stepsJson` (zero schema migration required).
 */
data class TeachSkillPayload(
    val skillName: String,
    val triggers: List<String>,
    val slots: List<TeachSlot>,
    val steps: List<TeachStep>,
    val primaryPackage: String = "global",
    val lastRunAt: Long = 0L,
    val lastOutcome: String = "",
    val passiveSuggestion: Boolean = false,
    val triggerVerb: String = ""
) {
    fun toJsonString(): String {
        val trigArr = JSONArray()
        triggers.filter { it.isNotBlank() }.distinct().forEach { trigArr.put(it.trim()) }
        val slotArr = JSONArray()
        slots.forEach { slotArr.put(it.toJson()) }
        val stepArr = JSONArray()
        steps.forEach { stepArr.put(it.toJson()) }
        val exObj = JSONObject()
        slots.forEach { if (it.example.isNotBlank()) exObj.put(it.name, it.example) }
        return JSONObject()
            .put("format", FORMAT_VERSION)
            .put("name", skillName.trim().ifBlank { "Taught Skill" })
            .put("primaryPackage", primaryPackage.ifBlank { "global" })
            .put("triggerVerb", triggerVerb.trim())
            .put("triggers", trigArr)
            .put("slots", slotArr)
            .put("steps", stepArr)
            .put("example", exObj)
            .put("lastRunAt", lastRunAt)
            .put("lastOutcome", lastOutcome)
            .put("passiveSuggestion", passiveSuggestion)
            .toString()
    }

    companion object {
        const val FORMAT_VERSION = "teach_v1"

        fun fromJsonString(raw: String): TeachSkillPayload? = runCatching {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("{")) return null
            val obj = JSONObject(trimmed)
            if (obj.optString("format") != FORMAT_VERSION) return null

            val triggers = buildList {
                val arr = obj.optJSONArray("triggers")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optString(i).trim().takeIf { it.isNotBlank() }?.let(::add)
                    }
                }
            }
            val slots = buildList {
                val arr = obj.optJSONArray("slots")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { add(TeachSlot.fromJson(it)) }
                    }
                }
            }
            val steps = buildList {
                val arr = obj.optJSONArray("steps")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { add(TeachStep.fromJson(it)) }
                    }
                }
            }
            TeachSkillPayload(
                skillName = obj.optString("name").ifBlank { "Taught Skill" },
                triggers = triggers,
                slots = slots,
                steps = steps,
                primaryPackage = obj.optString("primaryPackage").ifBlank { "global" },
                lastRunAt = obj.optLong("lastRunAt", 0L),
                lastOutcome = obj.optString("lastOutcome"),
                passiveSuggestion = obj.optBoolean("passiveSuggestion", false),
                triggerVerb = obj.optString("triggerVerb")
            )
        }.getOrNull()
    }
}

data class SkillStepRunStatus(
    val stepIndex: Int,
    val label: String,
    val status: String,
    val reason: String = ""
)

data class SkillRunReport(
    val skillName: String,
    val fromStep: Int,
    val completed: Int,
    val total: Int,
    val status: String,
    val steps: List<SkillStepRunStatus>,
    val durationMs: Long
) {
    fun formatReport(): String = buildString {
        appendLine("Skill run report: $skillName")
        appendLine("Status: $status ($completed/$total) from step ${fromStep + 1} · ${durationMs}ms")
        steps.forEach { s ->
            val reasonPart = if (s.reason.isNotBlank()) " — ${s.reason}" else ""
            appendLine("${s.stepIndex}. [${s.status}] ${s.label}$reasonPart")
        }
    }.trimEnd()
}
