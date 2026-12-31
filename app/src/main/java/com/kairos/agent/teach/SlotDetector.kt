package com.kairos.agent.teach

import org.json.JSONObject
import java.util.Locale

data class SlotDetectionResult(
    val steps: List<TeachStep>,
    val slots: List<TeachSlot>,
    val suggestedTriggers: List<String>
)

/** A typed field session candidate presented on the "What changes each time?" screen at Stop. */
data class TypedFieldCandidate(
    val stepIndex: Int,
    val stepId: String,
    val value: String,
    val packageName: String,
    val appLabel: String,
    val fieldHint: String,
    val thumbnailPath: String?,
    val isSearchOrMessage: Boolean,
    val markedDuringRecording: Boolean
)

/**
 * Conservative slot detector for Phase 6c Teach Mode.
 * - Default is **ZERO** variables. Never auto-creates a variable per text-change event.
 * - Constants (tapped button labels, menu items, bot buttons, un-selected text) stay fixed.
 * - Presents merged typed field sessions to the user ("What changes each time?") with
 *   auto-suggestion of the longest free-text search/message value (max 3 variables total).
 * - Only explicitly marked or user-selected variables become `{slot}` placeholders; their
 *   original literal values are stored strictly inside `TeachSlot.example`.
 */
object SlotDetector {

    const val MAX_SLOTS = 3

    private val searchHints = listOf("search", "query", "find", "lookup", "filter", "explore", "watch")
    private val messageHints = listOf("entry", "message", "compose", "reply", "chat", "caption", "comment", "input", "note", "body", "say")
    private val contactHints = listOf("contact", "recipient", "person", "friend", "chat_row", "conversations_row", "title", "to")
    private val placeholderNames = setOf(
        "my taught skill",
        "taught skill",
        "untitled skill",
        "new skill",
        "system launcher"
    )
    private val stopVerbs = setOf(
        "run", "start", "execute", "do", "play", "open", "my", "the", "a", "an", "on", "in", "via", "for", "to", "with"
    )

    /**
     * Conservative rule pass: defaults to ZERO variables unless a step already has a `slotName`
     * or was explicitly marked during recording (`markedAsVariable = true`).
     */
    fun detectByRules(
        skillName: String,
        steps: List<TeachStep>,
        packageToLabel: (String) -> String = { it.substringAfterLast(".").replaceFirstChar { c -> c.uppercase() } },
        triggerVerb: String = ""
    ): SlotDetectionResult {
        val explicitlyMarked = steps.mapIndexedNotNull { idx, step ->
            if (!step.isPassword && step.markedAsVariable && step.type == TeachStepType.TYPE && step.value.isNotBlank()) {
                idx
            } else {
                null
            }
        }.take(MAX_SLOTS).toSet()

        val hasPreassignedSlots = steps.any { !it.slotName.isNullOrBlank() }
        if (!hasPreassignedSlots && explicitlyMarked.isNotEmpty()) {
            return applySelectedVariables(
                skillName = skillName,
                triggerVerb = triggerVerb,
                steps = steps,
                selectedStepIndices = explicitlyMarked,
                packageToLabel = packageToLabel
            )
        }

        val slots = mutableListOf<TeachSlot>()
        val usedSlotNames = mutableSetOf<String>()

        val updatedSteps = steps.map { step ->
            if (step.isPassword || step.askUserAtReplay) {
                return@map step.copy(value = "", askUserAtReplay = true)
            }
            val existing = step.slotName?.takeIf { it.isNotBlank() }
            if (existing != null && slots.size < MAX_SLOTS) {
                if (existing !in usedSlotNames) {
                    usedSlotNames.add(existing)
                    slots.add(
                        buildSlot(
                            name = existing,
                            example = step.exampleValue.ifBlank { step.value.takeUnless { it.startsWith("{") }.orEmpty() }
                        )
                    )
                }
                return@map step.copy(value = if (step.type == TeachStepType.TYPE) "{$existing}" else step.value)
            }
            // Everything else stays a literal constant!
            step
        }

        val appLabel = resolvePrimaryAppLabel(updatedSteps, packageToLabel)
        val triggers = buildSuggestedTriggers(
            skillName = skillName,
            slots = slots,
            appLabel = appLabel,
            triggerVerb = triggerVerb
        )
        return SlotDetectionResult(
            steps = updatedSteps,
            slots = slots,
            suggestedTriggers = triggers
        )
    }

    /** Extracts typed field-session candidates for the "What changes each time?" picker. */
    fun extractVariableCandidates(
        steps: List<TeachStep>,
        packageToLabel: (String) -> String = { it.substringAfterLast(".").replaceFirstChar { c -> c.uppercase() } }
    ): List<TypedFieldCandidate> {
        val tappedLabels = steps
            .filter { it.type == TeachStepType.TAP || it.type == TeachStepType.LONG_PRESS }
            .flatMap { listOf(it.selector.text.trim(), it.selector.contentDescription.trim()) }
            .filter { it.isNotBlank() }
            .map { it.lowercase(Locale.US) }
            .toSet()

        return steps.mapIndexedNotNull { idx, step ->
            if (step.type != TeachStepType.TYPE || step.isPassword || step.askUserAtReplay) return@mapIndexedNotNull null
            val literal = step.exampleValue.ifBlank { step.value.takeUnless { it.startsWith("{") }.orEmpty() }.trim()
            if (literal.isEmpty()) return@mapIndexedNotNull null
            // Tapped button/menu/bot labels are constants, not variables
            if (literal.lowercase(Locale.US) in tappedLabels && !step.markedAsVariable) return@mapIndexedNotNull null

            val hint = step.fieldHint
                .ifBlank { step.selector.contentDescription }
                .ifBlank { step.selector.viewIdResourceName.substringAfterLast("/").replace('_', ' ') }
                .trim()
            val prevBlob = steps.getOrNull(idx - 1)?.let {
                "${it.selector.viewIdResourceName} ${it.selector.contentDescription} ${it.selector.text}"
            }.orEmpty()
            val hintBlob = "${step.selector.viewIdResourceName} ${step.selector.contentDescription} ${step.selector.parentSignature} $hint $prevBlob".lowercase(Locale.US)
            val isSearchOrMsg = searchHints.any { it in hintBlob } || messageHints.any { it in hintBlob }
            val appLabel = if (step.packageName.isNotBlank()) packageToLabel(step.packageName) else "App"

            TypedFieldCandidate(
                stepIndex = idx,
                stepId = step.id,
                value = literal,
                packageName = step.packageName,
                appLabel = appLabel,
                fieldHint = hint.ifBlank { "Text field" },
                thumbnailPath = step.thumbnailPath,
                isSearchOrMessage = isSearchOrMsg,
                markedDuringRecording = step.markedAsVariable
            )
        }
    }

    /**
     * Auto-suggests the best single variable candidate:
     * 1. Explicit "Mark as variable" candidate if the user marked one during recording.
     * 2. Longest free-text value typed into a search or message field.
     * 3. Longest typed non-empty value overall.
     */
    fun autoSuggestCandidateIndex(candidates: List<TypedFieldCandidate>): Int? {
        if (candidates.isEmpty()) return null
        val userMarked = candidates.firstOrNull { it.markedDuringRecording }
        if (userMarked != null) return userMarked.stepIndex

        val bestSearchOrMsg = candidates
            .filter { it.isSearchOrMessage }
            .maxByOrNull { it.value.length }
        if (bestSearchOrMsg != null) return bestSearchOrMsg.stepIndex

        return candidates.maxByOrNull { it.value.length }?.stepIndex
    }

    /**
     * Parameterizes ONLY the user-selected step indices (capped at `MAX_SLOTS = 3`).
     * Unselected steps remain fixed literal constants.
     */
    fun applySelectedVariables(
        skillName: String,
        triggerVerb: String = "",
        steps: List<TeachStep>,
        selectedStepIndices: Set<Int>,
        packageToLabel: (String) -> String = { it.substringAfterLast(".").replaceFirstChar { c -> c.uppercase() } }
    ): SlotDetectionResult {
        val cappedIndices = selectedStepIndices
            .filter { it in steps.indices }
            .sorted()
            .take(MAX_SLOTS)
            .toSet()

        val slots = mutableListOf<TeachSlot>()
        val usedSlotNames = mutableSetOf<String>()

        fun allocateSlot(base: String, example: String): String {
            var name = base
            var suffix = 2
            while (name in usedSlotNames) {
                name = "${base}_$suffix"
                suffix++
            }
            usedSlotNames.add(name)
            slots.add(buildSlot(name = name, example = example))
            return name
        }

        val updatedSteps = steps.mapIndexed { idx, step ->
            if (step.isPassword || step.askUserAtReplay) {
                return@mapIndexed step.copy(value = "", askUserAtReplay = true)
            }
            val literal = step.exampleValue.ifBlank { step.value.takeUnless { it.startsWith("{") }.orEmpty() }
            if (idx !in cappedIndices) {
                // Keep literal constant intact
                return@mapIndexed step.copy(
                    slotName = null,
                    markedAsVariable = false,
                    value = if (step.type == TeachStepType.TYPE) literal else step.value,
                    selector = if (step.type != TeachStepType.TYPE && step.selector.text.startsWith("{") && literal.isNotBlank()) {
                        step.selector.copy(text = literal)
                    } else {
                        step.selector
                    }
                )
            }

            val prevBlob = steps.getOrNull(idx - 1)?.let {
                "${it.selector.viewIdResourceName} ${it.selector.contentDescription} ${it.selector.text}"
            }.orEmpty()
            val hintBlob = "${step.selector.viewIdResourceName} ${step.selector.contentDescription} ${step.fieldHint} $prevBlob".lowercase(Locale.US)
            val baseName = when {
                searchHints.any { it in hintBlob } -> "query"
                contactHints.any { it in hintBlob } -> "contact"
                messageHints.any { it in hintBlob } -> "text"
                cappedIndices.size == 1 -> "value"
                else -> "text"
            }
            val slotName = allocateSlot(base = baseName, example = literal)
            if (step.type == TeachStepType.TYPE) {
                step.copy(
                    value = "{$slotName}",
                    slotName = slotName,
                    exampleValue = literal,
                    markedAsVariable = true
                )
            } else {
                step.copy(
                    slotName = slotName,
                    exampleValue = literal,
                    markedAsVariable = true,
                    selector = step.selector.copy(text = "{$slotName}")
                )
            }
        }

        val appLabel = resolvePrimaryAppLabel(updatedSteps, packageToLabel)
        val triggers = buildSuggestedTriggers(
            skillName = skillName,
            slots = slots,
            appLabel = appLabel,
            triggerVerb = triggerVerb
        )
        return SlotDetectionResult(
            steps = updatedSteps,
            slots = slots,
            suggestedTriggers = triggers
        )
    }

    /** Optional helper to parse a single Gemini JSON response proposing slot mappings for ambiguous steps. */
    fun applyLlmSlotProposal(base: SlotDetectionResult, rawJson: String): SlotDetectionResult = runCatching {
        val obj = JSONObject(rawJson.trim())
        val mapObj = obj.optJSONObject("slots") ?: return base
        val slots = base.slots.toMutableList()
        val updated = base.steps.mapIndexed { idx, step ->
            val proposed = mapObj.optString(idx.toString()).trim().trim('{', '}').lowercase(Locale.US)
            if (proposed in setOf("contact", "text", "query", "value", "app") && step.slotName == null && !step.isPassword) {
                val alreadyExists = slots.any { it.name == proposed }
                if (!alreadyExists && slots.size >= MAX_SLOTS) return@mapIndexed step
                val example = step.value.ifBlank { step.selector.text }
                if (example.isNotBlank() && !alreadyExists) {
                    slots.add(buildSlot(name = proposed, example = example))
                }
                if (step.type == TeachStepType.TYPE) {
                    step.copy(value = "{$proposed}", slotName = proposed, exampleValue = example)
                } else {
                    step.copy(
                        slotName = proposed,
                        exampleValue = example,
                        selector = step.selector.copy(text = "{$proposed}")
                    )
                }
            } else {
                step
            }
        }
        base.copy(steps = updated, slots = slots)
    }.getOrDefault(base)

    /** Picks a sensible default trigger verb from the skill name (e.g. "Search YouTube" -> "search"). */
    fun defaultVerbFromSkillName(skillName: String): String {
        val tokens = skillName.trim().lowercase(Locale.US)
            .split(Regex("""\s+"""))
            .filter { it.length >= 2 && it !in stopVerbs }
        return tokens.firstOrNull().orEmpty()
    }

    /**
     * Builds default EN / Manglish / Malayalam trigger templates from skill name, verb, and variables.
     * Examples for 1 variable `{query}`: `"run {name}"`, `"{name} {query}"`, `"{name} for {query}"`,
     * `"{verb} {query}"`, `"{query} {verb}"`, plus Manglish/Malayalam forms.
     */
    fun buildSuggestedTriggers(
        skillName: String,
        slots: List<TeachSlot>,
        appLabel: String,
        triggerVerb: String = ""
    ): List<String> {
        val rawName = skillName.trim().lowercase(Locale.US)
        val cleanName = rawName.takeUnless { it in placeholderNames }.orEmpty()
        val cleanVerb = triggerVerb.trim().lowercase(Locale.US)
            .ifBlank { defaultVerbFromSkillName(cleanName) }
        val cleanApp = appLabel.trim().lowercase(Locale.US)
            .takeUnless { it.isBlank() || "launcher" in it || it == "global" || it == "system ui" }
            .orEmpty()
        val hasContact = slots.any { it.name == "contact" }
        val hasText = slots.any { it.name == "text" }
        val hasQuery = slots.any { it.name == "query" }
        val appSuffix = if (cleanApp.isNotBlank()) " on $cleanApp" else ""

        return buildList {
            if (slots.size == 1) {
                val v = "{${slots.first().name}}"
                if (cleanName.isNotBlank()) {
                    add("run $cleanName for $v")
                    add("run $cleanName $v")
                    add("$cleanName for $v")
                    add("$cleanName $v")
                    add(cleanName)
                    add("run $cleanName")
                    add("$cleanName $v cheyyu")
                }
                if (cleanVerb.isNotBlank() && cleanVerb != cleanName) {
                    add("$cleanVerb $v")
                    add("$v $cleanVerb")
                    add("$cleanVerb $v cheyyu")
                }
                if (hasQuery) {
                    add("search $v$appSuffix")
                    add("$v തിരയുക")
                } else {
                    add("$v ചെയ്യുക")
                }
            } else {
                if (cleanName.isNotBlank()) {
                    add(cleanName)
                    add("run $cleanName")
                    add("$cleanName cheyyu")
                }
                if (hasText && hasContact) {
                    add("send {text} to {contact}$appSuffix")
                    add("{contact}inu {text} ayakku$appSuffix")
                    add("{contact}ിന് {text} അയയ്ക്കുക")
                } else if (hasQuery) {
                    add("search {query}$appSuffix")
                    add("find {query}$appSuffix")
                    add("{query} തിരയുക")
                } else if (hasText && cleanApp.isNotBlank()) {
                    add("type {text}$appSuffix")
                    add("$cleanApp il {text} type cheyyu")
                } else if (hasText) {
                    add("enter {text}")
                }
            }
        }.distinct()
    }

    /** Matches a raw user utterance against a skill's trigger phrases and extracts runtime slot values. */
    fun matchTrigger(triggers: List<String>, rawInput: String): Map<String, String>? {
        val input = rawInput.trim().trimEnd('.', '!', '?').replace(Regex("""\s+"""), " ")
        if (input.isEmpty()) return null
        val placeholderRegex = Regex("""\{([a-z0-9_]+)\}""")
        // Evaluate parameterized patterns with longer literal prefixes first so "{name} for {val}" beats "{name} {val}"
        val ordered = triggers.sortedWith(
            compareByDescending<String> { it.contains("{") }
                .thenByDescending { it.replace(placeholderRegex, "").trim().length }
        )
        for (rawTrigger in ordered) {
            val pattern = rawTrigger.trim().lowercase(Locale.US).trimEnd('.', '!', '?').replace(Regex("""\s+"""), " ")
            if (pattern.isEmpty()) continue
            if (pattern == input.lowercase(Locale.US)) return emptyMap()
            if (!pattern.contains("{")) continue

            val slotNames = mutableListOf<String>()
            val regexStr = buildString {
                append("^")
                var cursor = 0
                for (m in placeholderRegex.findAll(pattern)) {
                    append(Regex.escape(pattern.substring(cursor, m.range.first)))
                    slotNames.add(m.groupValues[1])
                    append("(.+?)")
                    cursor = m.range.last + 1
                }
                append(Regex.escape(pattern.substring(cursor)))
                append("$")
            }
            val match = Regex(regexStr, RegexOption.IGNORE_CASE).matchEntire(input) ?: continue
            val extracted = linkedMapOf<String, String>()
            var valid = true
            slotNames.forEachIndexed { i, name ->
                val v = match.groupValues.getOrNull(i + 1)?.trim().orEmpty()
                if (v.isEmpty()) valid = false else extracted[name] = v
            }
            if (valid) return extracted
        }
        return null
    }

    /**
     * Extracts a single variable value from the trailing words after a skill name or verb
     * (e.g. "run movie search for Dune" -> {"query": "Dune"}, "movie search Dune" -> {"query": "Dune"}).
     */
    fun extractSlotFromRemainder(
        cleanedInput: String,
        skillName: String,
        slots: List<TeachSlot>,
        triggerVerb: String = ""
    ): Map<String, String> {
        if (slots.size != 1) return emptyMap()
        val slotName = slots.first().name
        val stripped = cleanedInput.trim()
            .replace(Regex("""^(?:run|start|execute|do|play)\s+(?:skill\s+)?""", RegexOption.IGNORE_CASE), "")
            .trim()
        val prefixes = buildList {
            if (skillName.isNotBlank()) {
                add("$skillName for ")
                add("$skillName ")
            }
            val v = triggerVerb.ifBlank { defaultVerbFromSkillName(skillName) }
            if (v.isNotBlank()) {
                add("$v for ")
                add("$v ")
            }
        }.sortedByDescending { it.length }

        for (prefix in prefixes) {
            if (stripped.startsWith(prefix, ignoreCase = true)) {
                val remainder = stripped.substring(prefix.length).trim().trim('"', '\'')
                if (remainder.isNotEmpty()) {
                    return mapOf(slotName to remainder)
                }
            }
        }
        // Handle "for <value>" suffix anywhere after a partial/fuzzy skill name
        val forMatch = Regex("""\bfor\s+(.+)$""", RegexOption.IGNORE_CASE).find(stripped)
        if (forMatch != null) {
            val remainder = forMatch.groupValues[1].trim().trim('"', '\'')
            if (remainder.isNotEmpty() && !skillName.equals(remainder, ignoreCase = true)) {
                return mapOf(slotName to remainder)
            }
        }
        return emptyMap()
    }

    private fun buildSlot(name: String, example: String): TeachSlot {
        val (en, ml) = when (name) {
            "query" -> "What should I search for?" to "എന്താണ് തിരയേണ്ടത്?"
            "contact" -> "Who is this for?" to "ആർക്കാണ് അയയ്ക്കേണ്ടത്?"
            "text" -> "What text should I enter?" to "എന്താണ് ടൈപ്പ് ചെയ്യേണ്ടത്?"
            else -> "What value should I use for $name?" to "$name എന്തായിരിക്കണം?"
        }
        val exSuffix = if (example.isNotBlank()) " Say \"yes\" to use \"$example\"." else ""
        return TeachSlot(
            name = name,
            label = name.replace("_", " ").replaceFirstChar { it.uppercase() },
            required = true,
            example = example,
            promptEn = "$en$exSuffix",
            promptMl = if (example.isNotBlank()) "$ml (\"$example\" ഉപയോഗിക്കാൻ \"അതെ\" പറയൂ.)" else ml
        )
    }

    private fun resolvePrimaryAppLabel(
        steps: List<TeachStep>,
        packageToLabel: (String) -> String
    ): String = steps
        .firstOrNull { it.type == TeachStepType.OPEN_APP && it.packageName.isNotBlank() }
        ?.let { packageToLabel(it.packageName) }
        .orEmpty()
}
