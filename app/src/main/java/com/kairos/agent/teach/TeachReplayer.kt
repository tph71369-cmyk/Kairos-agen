package com.kairos.agent.teach

import android.content.Context
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.kairos.agent.brain.GoalEngine
import com.kairos.agent.brain.LlmOutcome
import com.kairos.agent.brain.ProviderChain
import com.kairos.agent.brain.TaskTraceStore
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.device.DeviceIntents
import com.kairos.agent.memory.MemoryRepository
import com.kairos.agent.memory.SkillEntity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

sealed interface TeachReplayResult {
    data class Done(
        val skillName: String,
        val stepsCompleted: Int,
        val totalSteps: Int,
        val repairedCount: Int,
        val slotsUsed: Map<String, String>
    ) : TeachReplayResult

    data class PartlyDone(
        val skillName: String,
        val stepsCompleted: Int,
        val totalSteps: Int,
        val reason: String,
        val slotsUsed: Map<String, String>
    ) : TeachReplayResult

    data class FailedAtStep(
        val skillName: String,
        val failedStepIndex: Int,
        val totalSteps: Int,
        val reason: String,
        val slotsUsed: Map<String, String>
    ) : TeachReplayResult

    data class AskUserSlot(
        val skill: SkillEntity,
        val payload: TeachSkillPayload,
        val slot: TeachSlot,
        val collectedSlots: Map<String, String>
    ) : TeachReplayResult
}

/**
 * Zero-LLM replayer for Phase 6 Teach Mode skills.
 * - Matches trigger phrases before PendingTaskManager / local_only / cloud LLM.
 * - Extracts slots; asks only for missing required slots (never re-asks filled ones).
 * - Resolves targets by `SelectorBuilder` priority order, waits for screen settle, verifies expectation.
 * - On failure: tries fallback selectors -> local quantized action router (8s cap) -> optional vision fallback -> asks user.
 * - If a fallback succeeds, updates the stored selector and logs `"SKILL REPAIRED"`.
 * - Adaptive speed mode tightens settle delays after clean runs.
 * - `STOP` / `kill_switch` cancels immediately.
 */
class TeachReplayer(
    private val context: Context,
    private val memoryRepository: MemoryRepository,
    private val providerChain: ProviderChain? = null,
    private val modelRunner: TeachActionModelRunner = TeachActionModelRunner(context),
    private val traceStore: TaskTraceStore? = null
) {
    private val _lastRunReport = MutableStateFlow<SkillRunReport?>(null)
    val lastRunReport: StateFlow<SkillRunReport?> = _lastRunReport.asStateFlow()

    fun clearLastRunReport() {
        _lastRunReport.value = null
    }

    /** Executes the parameterized `download_movie_telegram_1dm` skill with full trace export. */
    suspend fun runTelegramTo1Dm(
        slots: DownloadMovieSlots,
        isStopped: () -> Boolean = { false },
        onProgress: (String) -> Unit = {}
    ): TelegramTo1DmResult {
        return TelegramTo1DmSkill(context = context, traceStore = traceStore)
            .run(slots = slots, isStopped = isStopped, onProgress = onProgress)
    }

    /** Executes a cached `NEEDS_CHOICE` option selection without re-querying Telegram. */
    suspend fun runTelegramCachedChoice(
        option: CachedBotOption,
        isStopped: () -> Boolean = { false },
        onProgress: (String) -> Unit = {}
    ): TelegramTo1DmResult {
        return TelegramTo1DmSkill(context = context, traceStore = traceStore)
            .selectCachedOption(option = option, isStopped = isStopped, onProgress = onProgress)
    }

    fun findMatchingTeachSkill(
        skills: List<SkillEntity>,
        rawInput: String
    ): Triple<SkillEntity, TeachSkillPayload, Map<String, String>>? =
        findBestMatchingTeachSkill(skills, rawInput)

    fun findBestMatchingTeachSkill(
        skills: List<SkillEntity>,
        rawInput: String
    ): Triple<SkillEntity, TeachSkillPayload, Map<String, String>>? {
        val result = matchBestSkillInternal(skills, rawInput)
        DebugLog.logSkillMatch(
            input = rawInput,
            bestSkill = result.bestSkillName,
            score = result.bestScore,
            slots = result.extractedSlots
        )
        return result.match
    }

    data class SkillMatchOutcome(
        val match: Triple<SkillEntity, TeachSkillPayload, Map<String, String>>?,
        val bestSkillName: String,
        val bestScore: Float,
        val extractedSlots: Map<String, String> = emptyMap()
    )

    enum class ForegroundGuardDecision {
        ALLOW,
        TRANSIENT_SYSTEM,
        BLOCKED_APP,
        RELAUNCH_EXPECTED
    }

    companion object {
        const val FUZZY_MATCH_THRESHOLD = 0.56f
        const val MAX_SELECTOR_RETRIES = 3
        private val fillerPrefixRegex = Regex("""^(?:hey\s+kairos|ok\s+kairos|kairos|please|can\s+you|could\s+you)\s+""", RegexOption.IGNORE_CASE)
        private val runPrefixRegex = Regex("""^(?:run|start|execute|do|play)\s+(?:skill\s+)?(.+)$""", RegexOption.IGNORE_CASE)

        private val blockingDialogKeywords = listOf(
            "update contacts",
            "sync contacts",
            "access your contacts",
            "turn on notifications",
            "enable notifications",
            "allow notifications",
            "rate this app",
            "rate us",
            "what's new",
            "back up your",
            "enable location",
            "later?"
        )

        private val safeDismissLabels = listOf(
            "not now",
            "maybe later",
            "later",
            "no thanks",
            "skip",
            "dismiss",
            "close",
            "cancel"
        )

        fun isBlockedPackage(packageName: String): Boolean {
            val pkg = packageName.trim().lowercase(java.util.Locale.US)
            if (pkg.isEmpty()) return false
            return pkg in AgentConfig.TEACH_BLOCKED_PACKAGES
        }

        fun isTransientSystemPackage(packageName: String): Boolean {
            val pkg = packageName.trim().lowercase(java.util.Locale.US)
            if (pkg.isEmpty()) return false
            return pkg in AgentConfig.TEACH_TRANSIENT_SYSTEM_PACKAGES
        }

        fun allowedPackagesForPayload(payload: TeachSkillPayload): Set<String> {
            val allNonBlocked = buildList {
                val primary = payload.primaryPackage.trim().lowercase(java.util.Locale.US)
                if (primary.isNotBlank() && primary != "global" && !isBlockedPackage(primary)) {
                    add(primary)
                }
                payload.steps.forEach { st ->
                    val p = st.packageName.trim().lowercase(java.util.Locale.US)
                    if (p.isNotBlank() && !isBlockedPackage(p)) add(p)
                }
            }
            val nonAccidental = allNonBlocked.filterNot { StepNormalizer.isAccidentalLaunchPackage(it) }.toSet()
            return if (nonAccidental.isNotEmpty()) nonAccidental else allNonBlocked.toSet()
        }

        fun evaluateForegroundGuard(
            activePackage: String,
            expectedPackage: String,
            allowedPackages: Set<String>
        ): ForegroundGuardDecision {
            val active = activePackage.trim().lowercase(java.util.Locale.US)
            val expected = expectedPackage.trim().lowercase(java.util.Locale.US)
            if (isBlockedPackage(active)) return ForegroundGuardDecision.BLOCKED_APP
            if (active.isEmpty()) return if (expected.isNotBlank()) ForegroundGuardDecision.RELAUNCH_EXPECTED else ForegroundGuardDecision.ALLOW
            if (expected.isNotBlank() && active == expected) return ForegroundGuardDecision.ALLOW
            if (StepNormalizer.isAccidentalLaunchPackage(active) && active != expected) {
                return ForegroundGuardDecision.RELAUNCH_EXPECTED
            }
            if (isTransientSystemPackage(active)) return ForegroundGuardDecision.TRANSIENT_SYSTEM
            if (expected.isNotBlank()) return ForegroundGuardDecision.RELAUNCH_EXPECTED
            if (allowedPackages.isNotEmpty() && active !in allowedPackages) return ForegroundGuardDecision.RELAUNCH_EXPECTED
            return ForegroundGuardDecision.ALLOW
        }

        /**
         * Detects blocking modal dialogs (e.g. "Update contacts?", "Rate us", "Turn on notifications")
         * and returns a SAFE dismiss button label if one is present. Never returns "OK" / "Allow" / "Update".
         */
        fun findBlockingDialogDismissLabel(screenTexts: List<String>): String? {
            if (screenTexts.isEmpty()) return null
            val normalized = screenTexts.map { it.trim() }.filter { it.isNotEmpty() }
            val hasBlockingContext = normalized.any { text ->
                val low = text.lowercase(java.util.Locale.US)
                blockingDialogKeywords.any { kw -> kw in low }
            }
            if (!hasBlockingContext) return null
            for (safe in safeDismissLabels) {
                val matched = normalized.firstOrNull { it.equals(safe, ignoreCase = true) }
                if (matched != null) return matched
            }
            return null
        }

        /**
         * Returns true when a failed step is safe to skip past into the next step.
         * Never skips after a failed TAP/TYPE/foreground guard/missing-node error so replay cannot
         * wander into a missing ViewGroup or unrelated "OK" dialog at step 5.
         */
        fun shouldContinueAfterFailure(
            failedStep: TeachStep,
            nextStep: TeachStep?,
            failReason: String
        ): Boolean {
            if (nextStep == null) return false
            val low = failReason.lowercase(java.util.Locale.US)
            if ("blocked" in low || "foreground" in low || "drift" in low || "node not found" in low) return false
            return failedStep.type == TeachStepType.WAIT_FOR && nextStep.type == TeachStepType.OPEN_APP
        }

        /** Confidence gate for TeachActionModelRunner predictions (blocking dialog guard always passes). */
        fun isModelPredictionTrusted(pred: TeachModelPrediction): Boolean {
            if (pred.fallbackReason == "blocking_dialog_guard") return true
            return pred.confidence >= AgentConfig.TEACH_MODEL_MIN_CONFIDENCE
        }

        /** Returns the single next missing required slot (never constants), or null when ready to replay. */
        fun findMissingSlot(payload: TeachSkillPayload, runtimeSlots: Map<String, String>): TeachSlot? {
            for (slot in payload.slots) {
                if (slot.required && runtimeSlots[slot.name].isNullOrBlank()) {
                    return slot
                }
            }
            val needsPrompt = payload.steps.firstOrNull { it.askUserAtReplay || it.isPassword }
            if (needsPrompt != null && runtimeSlots["__secret_${needsPrompt.id}"].isNullOrBlank()) {
                return TeachSlot(
                    name = "__secret_${needsPrompt.id}",
                    label = "sensitive value",
                    required = true,
                    promptEn = "Step ${payload.steps.indexOf(needsPrompt) + 1} needs a password or private input. Please enter it yourself on screen or reply here.",
                    promptMl = "ഈ ഘട്ടത്തിന് പാസ്‌വേഡ്/സ്വകാര്യ ഇൻപുട്ട് ആവശ്യമാണ്."
                )
            }
            return null
        }

        fun matchBestSkillInternal(
            skills: List<SkillEntity>,
            rawInput: String
        ): SkillMatchOutcome {
            var cleaned = rawInput.trim().trimEnd('.', '!', '?').replace(Regex("""\s+"""), " ")
            if (cleaned.isEmpty()) return SkillMatchOutcome(null, "none", 0f)
            while (fillerPrefixRegex.containsMatchIn(cleaned)) {
                cleaned = cleaned.replaceFirst(fillerPrefixRegex, "").trim()
            }
            if (cleaned.isEmpty()) return SkillMatchOutcome(null, "none", 0f)

            val cleanedLower = cleaned.lowercase(java.util.Locale.US)
            val runMatch = runPrefixRegex.matchEntire(cleaned)
            val candidateQuery = runMatch?.groupValues?.getOrNull(1)?.trim()?.lowercase(java.util.Locale.US)
            val isExplicitRun = !candidateQuery.isNullOrBlank()

            var bestScore = 0f
            var bestName = "none"
            var bestSlots: Map<String, String> = emptyMap()
            var bestTriple: Triple<SkillEntity, TeachSkillPayload, Map<String, String>>? = null

            for (skill in skills) {
                if (!skill.enabled) continue
                val payload = TeachSkillPayload.fromJsonString(skill.stepsJson) ?: continue
                val displayName = payload.skillName.ifBlank { skill.intentKey }

                // 1. Exact or slot-template trigger match (highest confidence)
                val slotExtracted = SlotDetector.matchTrigger(payload.triggers, cleaned)
                if (slotExtracted != null) {
                    val effectiveSlots = if (slotExtracted.isEmpty() && payload.slots.size == 1) {
                        SlotDetector.extractSlotFromRemainder(cleaned, displayName, payload.slots, payload.triggerVerb)
                    } else {
                        slotExtracted
                    }
                    return SkillMatchOutcome(
                        match = Triple(skill, payload, effectiveSlots),
                        bestSkillName = displayName,
                        bestScore = 1.0f,
                        extractedSlots = effectiveSlots
                    )
                }

                // 2. Fuzzy match against skill name (and "run <skill name>") + literal trigger phrases + verb prefix
                val skillLabel = displayName.trim().lowercase(java.util.Locale.US)
                val remainderSlots = SlotDetector.extractSlotFromRemainder(
                    cleanedInput = cleaned,
                    skillName = displayName,
                    slots = payload.slots,
                    triggerVerb = payload.triggerVerb
                )
                val skillPart = if (remainderSlots.isNotEmpty() && payload.slots.size == 1) {
                    val extractedVal = remainderSlots.values.first()
                    cleanedLower.replace(Regex("""^(?:run|start|execute|do|play)\s+(?:skill\s+)?"""), "")
                        .removeSuffix(extractedVal.lowercase(java.util.Locale.US))
                        .trim()
                        .removeSuffix("for")
                        .trim()
                } else {
                    cleanedLower
                }

                var skillScore = 0f
                if (skillLabel.isNotBlank()) {
                    if (isExplicitRun && candidateQuery != null) {
                        val runSim = fuzzySimilarity(candidateQuery, skillLabel)
                        skillScore = maxOf(skillScore, if (candidateQuery == skillLabel) 1.0f else runSim * 0.98f)
                    }
                    skillScore = maxOf(skillScore, fuzzySimilarity(cleanedLower, skillLabel))
                    if (skillPart.isNotBlank() && skillPart != cleanedLower) {
                        skillScore = maxOf(skillScore, fuzzySimilarity(skillPart, skillLabel) * 0.95f)
                    }
                }
                for (trig in payload.triggers) {
                    val t = trig.trim().lowercase(java.util.Locale.US)
                    if (t.isEmpty() || t.contains("{")) continue
                    skillScore = maxOf(skillScore, fuzzySimilarity(cleanedLower, t))
                    if (isExplicitRun && candidateQuery != null) {
                        skillScore = maxOf(skillScore, fuzzySimilarity(candidateQuery, t))
                    }
                    if (skillPart.isNotBlank() && skillPart != cleanedLower) {
                        skillScore = maxOf(skillScore, fuzzySimilarity(skillPart, t) * 0.94f)
                    }
                }
                if (payload.slots.size == 1 && remainderSlots.isNotEmpty()) {
                    val verb = payload.triggerVerb.trim().lowercase(java.util.Locale.US)
                        .ifBlank { SlotDetector.defaultVerbFromSkillName(displayName) }
                    if (verb.isNotBlank() && skillPart.equals(verb, ignoreCase = true)) {
                        skillScore = maxOf(skillScore, 0.92f)
                    }
                }

                if (skillScore > bestScore) {
                    bestScore = skillScore
                    bestName = displayName
                    bestSlots = remainderSlots
                    bestTriple = Triple(skill, payload, remainderSlots)
                }
            }

            // Avoid spurious fuzzy hits on very short generic words unless explicitly prefixed with "run ..."
            val minRequired = if (!isExplicitRun && cleanedLower.length < 4) 0.99f else FUZZY_MATCH_THRESHOLD
            val accepted = if (bestTriple != null && bestScore >= minRequired) bestTriple else null
            return SkillMatchOutcome(
                match = accepted,
                bestSkillName = bestName,
                bestScore = bestScore,
                extractedSlots = if (accepted != null) bestSlots else emptyMap()
            )
        }

        internal fun fuzzySimilarity(aRaw: String, bRaw: String): Float {
            val a = aRaw.trim().lowercase(java.util.Locale.US)
            val b = bRaw.trim().lowercase(java.util.Locale.US)
            if (a.isEmpty() || b.isEmpty()) return 0f
            if (a == b) return 1.0f

            val aTokens = a.split(Regex("""\s+""")).filter { it.isNotBlank() }.toSet()
            val bTokens = b.split(Regex("""\s+""")).filter { it.isNotBlank() }.toSet()
            val unionSize = (aTokens + bTokens).size.coerceAtLeast(1)
            val interSize = aTokens.intersect(bTokens).size
            val jaccard = interSize.toFloat() / unionSize.toFloat()
            val containment = if (bTokens.isNotEmpty()) interSize.toFloat() / bTokens.size.toFloat() else 0f

            val dist = levenshtein(a, b)
            val maxLen = maxOf(a.length, b.length).coerceAtLeast(1)
            val levSim = (1f - dist.toFloat() / maxLen.toFloat()).coerceIn(0f, 1f)

            return maxOf(levSim, jaccard, containment * if (aTokens.size <= bTokens.size + 2) 0.9f else 0.65f)
        }

        private fun levenshtein(s1: String, s2: String): Int {
            val m = s1.length
            val n = s2.length
            val prev = IntArray(n + 1) { it }
            val curr = IntArray(n + 1)
            for (i in 1..m) {
                curr[0] = i
                for (j in 1..n) {
                    val cost = if (s1[i - 1] == s2[j - 1]) 0 else 1
                    curr[j] = minOf(
                        curr[j - 1] + 1,
                        prev[j] + 1,
                        prev[j - 1] + cost
                    )
                }
                curr.copyInto(prev)
            }
            return prev[n]
        }
    }

    suspend fun replay(
        skill: SkillEntity,
        payload: TeachSkillPayload,
        runtimeSlots: Map<String, String>,
        settings: KairosSettings,
        language: String = "en",
        startFromStep: Int = 0,
        allowLlmFallback: Boolean = true,
        isStopped: () -> Boolean,
        onProgress: (String) -> Unit
    ): TeachReplayResult {
        val runStartMs = System.currentTimeMillis()
        val safeStart = startFromStep.coerceIn(0, (payload.steps.size - 1).coerceAtLeast(0))
        // Check missing required variables before touching the screen (constants are never asked)
        if (safeStart == 0) {
            findMissingSlot(payload, runtimeSlots)?.let { missing ->
                return TeachReplayResult.AskUserSlot(skill, payload, missing, runtimeSlots)
            }
        }

        val stepStatuses = mutableListOf<SkillStepRunStatus>()
        val stepPackages = mutableMapOf<Int, String>()
        fun emitReport(completedCount: Int, status: String, reason: String = "") {
            val report = SkillRunReport(
                skillName = payload.skillName,
                fromStep = safeStart,
                completed = completedCount,
                total = payload.steps.size,
                status = status,
                steps = stepStatuses.toList(),
                durationMs = (System.currentTimeMillis() - runStartMs).coerceAtLeast(0L)
            )
            _lastRunReport.value = report
            traceStore?.addTrace(TraceJsonlExporter.fromSkillRun(payload, report, stepPackages))
            DebugLog.logSkillRun(
                skillName = payload.skillName,
                fromStep = safeStart + 1,
                completed = completedCount,
                total = payload.steps.size,
                status = status,
                reason = reason
            )
        }

        val a11y = AgentAccessibilityService.instance
        if (a11y == null) {
            stepStatuses.add(SkillStepRunStatus(safeStart + 1, "Pre-check", "failed", "accessibility service off"))
            emitReport(0, "failed", "accessibility service off")
            return TeachReplayResult.FailedAtStep(
                skillName = payload.skillName,
                failedStepIndex = safeStart + 1,
                totalSteps = payload.steps.size,
                reason = "accessibility service off",
                slotsUsed = runtimeSlots
            )
        }

        val total = payload.steps.size
        if (total == 0) {
            emitReport(0, "failed", "Skill has no steps")
            return TeachReplayResult.FailedAtStep(payload.skillName, 1, 0, "Skill has no steps", runtimeSlots)
        }

        for (skipped in 0 until safeStart) {
            stepStatuses.add(SkillStepRunStatus(skipped + 1, payload.steps[skipped].humanLabel(), "skipped"))
        }

        DebugLog.info("Teach", "REPLAY skill \"${payload.skillName}\" from step ${safeStart + 1} with slots $runtimeSlots ($total step(s), llmFallback=$allowLlmFallback)")
        var completed = 0
        var repairedCount = 0
        val failedNotes = mutableListOf<String>()
        val mutableSteps = payload.steps.toMutableList()
        val artifacts = mutableMapOf<String, String>().apply { putAll(runtimeSlots) }
        val speedFactor = if (skill.successCount >= 3 && skill.failureCount == 0) 0.72f else 1.0f
        val allowedPackages = allowedPackagesForPayload(payload)

        for (idx in safeStart until mutableSteps.size) {
            val step = mutableSteps[idx]
            val stepNum = idx + 1
            if (isStopped()) {
                stepStatuses.add(SkillStepRunStatus(stepNum, step.humanLabel(), "stopped", "Stopped by user"))
                val status = if (completed > 0) "partly_done" else "stopped"
                emitReport(completed, status, "Stopped by user")
                return if (completed > 0) {
                    TeachReplayResult.PartlyDone(payload.skillName, completed, total, "Stopped by user", artifacts.toMap())
                } else {
                    TeachReplayResult.FailedAtStep(payload.skillName, stepNum, total, "Stopped by user", artifacts.toMap())
                }
            }
            val resolvedValue = resolvePlaceholders(step.value, artifacts)
            val dynamicText = if (!step.slotName.isNullOrBlank()) artifacts[step.slotName] else null
            onProgress("Teach \"${payload.skillName}\" ($stepNum/$total): ${step.humanLabel()}")

            // Deterministic foreground package guard + unexpected popup handler before non-OPEN_APP steps
            if (step.type != TeachStepType.OPEN_APP) {
                val expectedPkg = step.packageName.ifBlank {
                    payload.primaryPackage.takeUnless { it.equals("global", ignoreCase = true) }.orEmpty()
                }
                val (guardOk, guardReason) = enforceForegroundAndDialogGuard(
                    a11y = a11y,
                    step = step,
                    expectedPkg = expectedPkg,
                    allowedPackages = allowedPackages,
                    onProgress = onProgress
                )
                if (!guardOk) {
                    stepStatuses.add(SkillStepRunStatus(stepNum, step.humanLabel(), "failed", guardReason))
                    memoryRepository.recordSkillOutcome(skill, success = false)
                    emitReport(completed, if (completed > 0) "partly_done" else "failed", guardReason)
                    return if (completed > 0) {
                        TeachReplayResult.PartlyDone(payload.skillName, completed, total, guardReason, artifacts.toMap())
                    } else {
                        TeachReplayResult.FailedAtStep(payload.skillName, stepNum, total, guardReason, artifacts.toMap())
                    }
                }
            }

            val expectedPkg = step.packageName.ifBlank {
                payload.primaryPackage.takeUnless { it.equals("global", ignoreCase = true) }.orEmpty()
            }
            stepPackages[stepNum] = expectedPkg
            val stepTimeoutMs = step.timeoutMs.coerceIn(1_500L, 20_000L)
            val execResult = withTimeoutOrNull(stepTimeoutMs) {
                executeStep(
                    a11y = a11y,
                    step = step,
                    expectedPkg = expectedPkg,
                    resolvedValue = resolvedValue,
                    dynamicText = dynamicText,
                    runtimeSlots = artifacts,
                    settings = settings,
                    speedFactor = speedFactor,
                    allowLlmFallback = allowLlmFallback
                )
            } ?: Triple(false, null, "step timed out after ${stepTimeoutMs}ms")
            val (ok, repairedSelector, failReason) = execResult
            if (repairedSelector != null) {
                mutableSteps[idx] = step.copy(
                    selector = repairedSelector,
                    fallbackSelectors = (listOf(step.selector) + step.fallbackSelectors)
                        .distinctBy { "${it.viewIdResourceName}|${it.text}|${it.contentDescription}" }
                        .take(3)
                )
                repairedCount++
                DebugLog.info("Teach", "SKILL REPAIRED \"${payload.skillName}\" step $stepNum -> ${repairedSelector.summary()}")
            }
            if (!ok) {
                stepStatuses.add(SkillStepRunStatus(stepNum, step.humanLabel(), "failed", failReason))
                val updatedPayload = payload.copy(
                    steps = mutableSteps,
                    lastRunAt = System.currentTimeMillis(),
                    lastOutcome = "failed at step $stepNum: $failReason"
                )
                memoryRepository.updateSkill(skill.copy(stepsJson = updatedPayload.toJsonString(), lastUsedAt = System.currentTimeMillis()))
                memoryRepository.recordSkillOutcome(skill, success = false)
                DebugLog.warn("Teach", "REPLAY failed \"${payload.skillName}\" step $stepNum/$total: $failReason")
                val nextStep = mutableSteps.getOrNull(idx + 1)
                val safeToContinue = shouldContinueAfterFailure(step, nextStep, failReason)
                if (safeToContinue && !isStopped()) {
                    failedNotes.add("step $stepNum: $failReason")
                    continue
                }
                val isPartly = completed >= (total / 2).coerceAtLeast(1) && completed > 0
                emitReport(completed, if (isPartly) "partly_done" else "failed", "step $stepNum: $failReason")
                return if (isPartly) {
                    TeachReplayResult.PartlyDone(payload.skillName, completed, total, "step $stepNum failed: $failReason", artifacts.toMap())
                } else {
                    TeachReplayResult.FailedAtStep(payload.skillName, stepNum, total, failReason, artifacts.toMap())
                }
            }

            // Adaptive settle wait + verify expectation
            val waitMs = (step.avgSettleMs * speedFactor).toLong().coerceIn(220L, 2_800L)
            delay(waitMs)
            if (isStopped()) {
                stepStatuses.add(SkillStepRunStatus(stepNum, step.humanLabel(), "stopped", "Stopped by user"))
                emitReport(completed + 1, "partly_done", "Stopped by user")
                return TeachReplayResult.PartlyDone(payload.skillName, completed + 1, total, "Stopped by user", artifacts.toMap())
            }
            var stepStatus = if (repairedSelector != null) "repaired" else "ok"
            var stepNote = ""
            if (!step.verify.isEmpty() && step.type != TeachStepType.WAIT_FOR) {
                val verified = verifyExpectation(a11y, step.verify, timeoutMs = 2_400L)
                if (!verified && step.verify.expectedPackage.isNotBlank()) {
                    val curPkg = a11y.refreshTreeNow().packageName
                    if (!curPkg.equals(step.verify.expectedPackage, ignoreCase = true)) {
                        val reason = "step $stepNum expected ${step.verify.expectedPackage}, saw $curPkg"
                        DebugLog.warn("Teach", "REPLAY GUARD post-step drift: $reason — relaunching or pausing")
                        val relaunched = if (!StepNormalizer.isAccidentalLaunchPackage(step.verify.expectedPackage)) {
                            relaunchAndWaitForPackage(a11y, step.verify.expectedPackage, step.timeoutMs)
                        } else false
                        if (!relaunched) {
                            stepStatuses.add(SkillStepRunStatus(stepNum, step.humanLabel(), "failed", reason))
                            memoryRepository.recordSkillOutcome(skill, success = false)
                            emitReport(completed, if (completed > 0) "partly_done" else "failed", reason)
                            return if (completed > 0) {
                                TeachReplayResult.PartlyDone(payload.skillName, completed, total, reason, artifacts.toMap())
                            } else {
                                TeachReplayResult.FailedAtStep(payload.skillName, stepNum, total, reason, artifacts.toMap())
                            }
                        }
                        failedNotes.add(reason)
                        stepStatus = "uncertain"
                        stepNote = "$reason (recovered)"
                    }
                }
            }
            stepStatuses.add(SkillStepRunStatus(stepNum, step.humanLabel(), stepStatus, stepNote))
            completed++
        }

        val outcomeStr = when {
            failedNotes.isNotEmpty() -> "partly done (${failedNotes.joinToString("; ")})"
            repairedCount > 0 -> "done (repaired $repairedCount)"
            else -> "done"
        }
        val finalPayload = payload.copy(
            steps = mutableSteps,
            lastRunAt = System.currentTimeMillis(),
            lastOutcome = outcomeStr
        )
        memoryRepository.updateSkill(
            skill.copy(
                stepsJson = finalPayload.toJsonString(),
                lastUsedAt = System.currentTimeMillis()
            )
        )
        memoryRepository.recordSkillOutcome(skill, success = failedNotes.isEmpty())
        return if (failedNotes.isNotEmpty()) {
            emitReport(completed, "partly_done", failedNotes.joinToString("; "))
            DebugLog.warn("Teach", "REPLAY partly done \"${payload.skillName}\" ($completed/$total): ${failedNotes.joinToString("; ")}")
            TeachReplayResult.PartlyDone(payload.skillName, completed, total, failedNotes.joinToString("; "), artifacts.toMap())
        } else {
            emitReport(completed, "done", if (repairedCount > 0) "repaired $repairedCount" else "")
            DebugLog.info("Teach", "REPLAY done \"${payload.skillName}\" ($completed/$total, repaired=$repairedCount)")
            TeachReplayResult.Done(payload.skillName, completed, total, repairedCount, artifacts.toMap())
        }
    }

    private suspend fun executeStep(
        a11y: AgentAccessibilityService,
        step: TeachStep,
        expectedPkg: String,
        resolvedValue: String,
        dynamicText: String?,
        runtimeSlots: MutableMap<String, String>,
        settings: KairosSettings,
        speedFactor: Float,
        allowLlmFallback: Boolean
    ): Triple<Boolean, NodeSelector?, String> {
        return when (step.type) {
            TeachStepType.OPEN_APP -> {
                val pkg = step.packageName.ifBlank { resolvedValue }
                val opened = DeviceIntents.openApp(context, pkg)
                if (opened) {
                    delay((700L * speedFactor).toLong().coerceAtLeast(350L))
                    Triple(true, null, "")
                } else {
                    Triple(false, null, "app not installed ($pkg)")
                }
            }

            TeachStepType.PRESS_BACK -> {
                Triple(a11y.pressBack(), null, "")
            }

            TeachStepType.WAIT_FOR -> {
                val targetText = resolvePlaceholders(step.verify.expectedVisibleText.ifBlank { step.value }, runtimeSlots)
                val (found, _) = a11y.waitForUiChange(targetText = targetText.ifBlank { null }, timeoutMs = step.waitTimeoutMs)
                Triple(true, null, if (found) "" else "wait timed out")
            }

            TeachStepType.SCROLL -> {
                val dir = step.scrollDirection.ifBlank { "down" }
                var ok = true
                repeat(step.scrollAmount.coerceIn(1, 6)) {
                    ok = a11y.scroll(dir, preferNativeAction = true) && ok
                    delay(260L)
                }
                Triple(ok, null, if (ok) "" else "scroll failed")
            }

            TeachStepType.COPY_TEXT -> {
                val artifactKey = step.slotName?.takeIf { it.isNotBlank() }
                    ?: step.value.trim().trim('{', '}').takeIf { it.isNotBlank() }
                    ?: "copied_link"
                val expectUrl = artifactKey.contains("link", ignoreCase = true) || artifactKey.contains("url", ignoreCase = true)
                val candidate = a11y.readSelectedOrMatchingText(preferredId = null).ifBlank {
                    DeviceIntents.readClipboard(context)
                }
                val copied = if (expectUrl) {
                    val urlMatch = Regex("""https?://\S+""").find(candidate)?.value.orEmpty()
                    urlMatch.ifBlank { candidate }
                } else {
                    candidate
                }
                val verified = GoalEngine.verifyCopyHandoff(copied, expectUrl = expectUrl)
                if (copied.isNotBlank()) {
                    DeviceIntents.writeClipboard(context, copied)
                    runtimeSlots[artifactKey] = copied
                    if (expectUrl) runtimeSlots["copied_link"] = copied
                    runtimeSlots["copied_text"] = copied
                }
                DebugLog.logHandoff(
                    artifact = artifactKey,
                    verified = verified,
                    detail = if (copied.isNotBlank()) copied.take(80) else "empty"
                )
                if (verified) Triple(true, null, "")
                else Triple(false, null, "copy hand-off unverified ($artifactKey)")
            }

            TeachStepType.PASTE_INTO -> {
                val artifactKey = step.slotName?.takeIf { it.isNotBlank() }
                    ?: step.value.trim().trim('{', '}').takeIf { it.isNotBlank() }
                    ?: "copied_link"
                val artifact = runtimeSlots[artifactKey]
                    ?: runtimeSlots["copied_link"]
                    ?: runtimeSlots["copied_text"]
                    ?: DeviceIntents.readClipboard(context)
                if (artifact.isNotBlank()) {
                    DeviceIntents.writeClipboard(context, artifact)
                }
                val (pasted, resultingText) = a11y.pasteClipboardIntoTarget(
                    preferredId = null,
                    fieldHint = step.fieldHint.ifBlank { step.selector.text.ifBlank { step.selector.contentDescription } }.ifBlank { null }
                )
                val verified = pasted && GoalEngine.verifyPasteHandoff(resultingText, artifact)
                DebugLog.logHandoff(
                    artifact = artifactKey,
                    verified = verified,
                    detail = if (verified) "pasted" else "paste=${pasted} field=${resultingText.take(40)}"
                )
                if (verified) Triple(true, null, "")
                else Triple(false, null, "paste hand-off unverified ($artifactKey)")
            }

            TeachStepType.TAP, TeachStepType.LONG_PRESS -> {
                resolveAndActNode(
                    a11y = a11y,
                    step = step,
                    expectedPkg = expectedPkg,
                    dynamicText = dynamicText,
                    settings = settings,
                    allowLlmFallback = allowLlmFallback,
                    action = { node, bounds ->
                        if (step.type == TeachStepType.LONG_PRESS) {
                            (node.isLongClickable && node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) ||
                                a11y.tapBounds(bounds)
                        } else {
                            a11y.clickNodeOrBounds(node, bounds)
                        }
                    }
                )
            }

            TeachStepType.TYPE -> {
                val textToType = if (step.askUserAtReplay || step.isPassword) {
                    runtimeSlots["__secret_${step.id}"].orEmpty()
                } else {
                    resolvedValue
                }
                if (textToType.isEmpty() && !step.askUserAtReplay) {
                    return Triple(false, null, "empty text slot")
                }
                val result = resolveAndActNode(
                    a11y = a11y,
                    step = step,
                    expectedPkg = expectedPkg,
                    dynamicText = null,
                    settings = settings,
                    allowLlmFallback = allowLlmFallback,
                    action = { node, _ ->
                        a11y.setTextOnNode(node, textToType)
                    }
                )
                if (!result.first) {
                    if (!isForegroundStillExpected(a11y, expectedPkg)) {
                        return Triple(false, null, "foreground drift before fallback typing (expected $expectedPkg)")
                    }
                    // Fallback: type into focused / bottom-most input field
                    val ok = a11y.typeIntoBestField(textToType)
                    if (ok) Triple(true, null, "") else result
                } else {
                    result
                }
            }
        }
    }

    private suspend fun resolveAndActNode(
        a11y: AgentAccessibilityService,
        step: TeachStep,
        expectedPkg: String,
        dynamicText: String?,
        settings: KairosSettings,
        allowLlmFallback: Boolean,
        action: (AccessibilityNodeInfo, Rect) -> Boolean
    ): Triple<Boolean, NodeSelector?, String> {
        // Hard pre-tap foreground check right before touching any node or coordinate.
        val preTapSnap = a11y.refreshTreeNow()
        if (isBlockedPackage(preTapSnap.packageName)) {
            return Triple(false, null, "blocked app before tap (${preTapSnap.packageName})")
        }
        if (expectedPkg.isNotBlank() && !preTapSnap.packageName.equals(expectedPkg, ignoreCase = true) &&
            !isTransientSystemPackage(preTapSnap.packageName)
        ) {
            return Triple(false, null, "foreground mismatch before tap (expected=$expectedPkg, active=${preTapSnap.packageName})")
        }

        // Bounded selector retry chain (resourceId -> contentDesc -> text -> structural -> rel_bounds)
        // with pre-retry foreground verification and safe blocking-dialog dismissal.
        var lastSnap = preTapSnap
        for (attempt in 0 until MAX_SELECTOR_RETRIES) {
            if (attempt > 0) {
                delay(350L)
                lastSnap = a11y.refreshTreeNow()
                if (isBlockedPackage(lastSnap.packageName)) {
                    return Triple(false, null, "blocked app before tap (${lastSnap.packageName})")
                }
                if (expectedPkg.isNotBlank() && !lastSnap.packageName.equals(expectedPkg, ignoreCase = true) &&
                    !isTransientSystemPackage(lastSnap.packageName)
                ) {
                    return Triple(false, null, "foreground mismatch before tap (expected=$expectedPkg, active=${lastSnap.packageName})")
                }
                val retryTexts = lastSnap.nodes.flatMap { n ->
                    listOfNotNull(n.text.takeIf { it.isNotBlank() }, n.contentDescription.takeIf { it.isNotBlank() })
                }
                val retryDismiss = findBlockingDialogDismissLabel(retryTexts)
                if (retryDismiss != null && step.onUnexpectedDialog == UnexpectedDialogPolicy.DISMISS) {
                    val dismissSel = NodeSelector(text = retryDismiss, contentDescription = retryDismiss)
                    val dm = SelectorBuilder.findBestMatch(dismissSel, emptyList(), a11y.collectNodeCandidates())
                    if (dm != null) {
                        val dn = a11y.findNodeByCandidateKey(dm.candidate.key)
                        val dr = a11y.candidateToRect(dm.candidate)
                        if (dn != null) a11y.clickNodeOrBounds(dn, dr) else a11y.tapBounds(dr)
                        DebugLog.info("Teach", "REPLAY GUARD retry#$attempt dismissed \"$retryDismiss\"")
                        delay(400L)
                    }
                }
            }

            val candidates = a11y.collectNodeCandidates()
            val match = SelectorBuilder.findBestMatch(step.selector, step.fallbackSelectors, candidates, dynamicText)
            if (match != null) {
                val foundNode = a11y.findNodeByCandidateKey(match.candidate.key)
                val bounds = a11y.candidateToRect(match.candidate)
                if (!isForegroundStillExpected(a11y, expectedPkg)) {
                    return Triple(false, null, "foreground drifted right before tap (expected=$expectedPkg)")
                }
                val ok = if (foundNode != null) {
                    action(foundNode, bounds)
                } else if (step.type == TeachStepType.TAP && isForegroundStillExpected(a11y, expectedPkg)) {
                    a11y.tapBounds(bounds)
                } else {
                    false
                }
                if (ok) {
                    val repaired = if (attempt > 0 || match.matchedBy.startsWith("fallback#") || match.matchedBy == "rel_bounds") {
                        NodeSelector(
                            viewIdResourceName = match.candidate.viewIdResourceName,
                            text = if (step.slotName != null) "{${step.slotName}}" else match.candidate.text,
                            contentDescription = match.candidate.contentDescription,
                            className = match.candidate.className,
                            parentSignature = match.candidate.parentSignature,
                            siblingIndex = match.candidate.siblingIndex,
                            relLeft = match.candidate.relLeft,
                            relTop = match.candidate.relTop,
                            relRight = match.candidate.relRight,
                            relBottom = match.candidate.relBottom,
                            stabilityScore = SelectorBuilder.computeStabilityScore(
                                match.candidate.viewIdResourceName,
                                match.candidate.text,
                                match.candidate.contentDescription,
                                match.candidate.className,
                                match.candidate.parentSignature,
                                match.candidate.siblingIndex,
                                match.candidate.relRight,
                                match.candidate.relLeft
                            )
                        )
                    } else null
                    return Triple(true, repaired, "")
                }
            }
        }

        // Fast local quantized model router check (strict 8s cap, zero cloud calls).
        val localPred = modelRunner.predict(
            TeachModelInput(
                goal = step.humanLabel(),
                packageName = lastSnap.packageName,
                targetText = dynamicText ?: step.targetText,
                contentDesc = step.contentDesc,
                resourceId = step.resourceId,
                screenTexts = lastSnap.nodes.mapNotNull { it.text.takeIf { t -> t.isNotBlank() } }.take(16),
                actionHint = step.actionType
            )
        )
        val predTrusted = isModelPredictionTrusted(localPred)
        DebugLog.info(
            "TeachModel",
            "Predicted action=${localPred.actionType} conf=${"%.2f".format(localPred.confidence)} trusted=$predTrusted src=${localPred.source} ${localPred.latencyMs}ms"
        )
        if (!predTrusted) {
            DebugLog.warn(
                "TeachModel",
                "Below confidence gate (${"%.2f".format(localPred.confidence)} < ${"%.2f".format(AgentConfig.TEACH_MODEL_MIN_CONFIDENCE)}); skipping low-confidence model action"
            )
        } else if (localPred.actionType == "dismiss_dialog") {
            val texts = lastSnap.nodes.flatMap { n -> listOfNotNull(n.text.takeIf { it.isNotBlank() }, n.contentDescription.takeIf { it.isNotBlank() }) }
            val dismissLabel = findBlockingDialogDismissLabel(texts)
            if (dismissLabel != null) {
                val dismissSel = NodeSelector(text = dismissLabel, contentDescription = dismissLabel)
                val dm = SelectorBuilder.findBestMatch(dismissSel, emptyList(), a11y.collectNodeCandidates())
                if (dm != null) {
                    val dn = a11y.findNodeByCandidateKey(dm.candidate.key)
                    val dr = a11y.candidateToRect(dm.candidate)
                    if (dn != null) a11y.clickNodeOrBounds(dn, dr) else a11y.tapBounds(dr)
                    delay(400L)
                    return Triple(false, null, "auto-dismissed dialog ($dismissLabel); retry step")
                }
            }
        }

        // Vision Set-of-Marks fallback (strictly capped at 8s, disabled during local-only / taught-skill replay)
        val chain = providerChain
        if (allowLlmFallback && chain != null && !settings.localOnlyMode) {
            val recoveryOutcome = withTimeoutOrNull(AgentConfig.TEACH_PLANNER_TIMEOUT_MS) {
                runCatching {
                    val jpeg = a11y.captureJpegWithMarks()
                    val snap = a11y.refreshTreeNow()
                    if (isBlockedPackage(snap.packageName)) {
                        return@runCatching Triple(false, null, "blocked app (${snap.packageName})")
                    }
                    if (jpeg != null && snap.nodes.isNotEmpty()) {
                        val sys = "You are repairing a single UI step. Return ONLY JSON: {\"tool\":\"tap\",\"id\":<number>} or {\"tool\":\"done\",\"summary\":\"not found\"}."
                        val goal = "Find the element for: ${step.humanLabel()} (hint id=${step.selector.viewIdResourceName}, text=${dynamicText ?: step.selector.text}, desc=${step.selector.contentDescription}).\n${snap.toCompactText(45)}"
                        val outcome = chain.decideNextAction(sys, goal, jpeg, settings)
                        if (outcome is LlmOutcome.Action && outcome.action.id != null) {
                            val targetId = outcome.action.id
                            val node = snap.nodes.firstOrNull { it.id == targetId }
                            if (node != null && a11y.tapById(targetId, preferNativeNode = true)) {
                                val dm = context.resources.displayMetrics
                                val w = dm.widthPixels.coerceAtLeast(1).toFloat()
                                val h = dm.heightPixels.coerceAtLeast(1).toFloat()
                                val repaired = NodeSelector(
                                    viewIdResourceName = node.viewId,
                                    text = if (step.slotName != null) "{${step.slotName}}" else node.text,
                                    contentDescription = node.contentDescription,
                                    className = node.className,
                                    relLeft = (node.bounds.left / w).coerceIn(0f, 1f),
                                    relTop = (node.bounds.top / h).coerceIn(0f, 1f),
                                    relRight = (node.bounds.right / w).coerceIn(0f, 1f),
                                    relBottom = (node.bounds.bottom / h).coerceIn(0f, 1f),
                                    stabilityScore = 0.68f
                                )
                                return@runCatching Triple(true, repaired, "")
                            }
                        }
                    }
                    null
                }.onFailure { err ->
                    DebugLog.warn("Teach", "Vision fallback skipped after error: ${err.message}")
                }.getOrNull()
            }
            if (recoveryOutcome != null) return recoveryOutcome
            return Triple(false, null, "planner recovery timed out (${AgentConfig.TEACH_PLANNER_TIMEOUT_MS / 1000}s) or unavailable")
        }

        return Triple(false, null, "node not found (${step.selector.summary()})")
    }

    private fun isForegroundStillExpected(a11y: AgentAccessibilityService, expectedPkg: String): Boolean {
        val active = a11y.refreshTreeNow().packageName
        if (isBlockedPackage(active)) return false
        return expectedPkg.isBlank() || active.equals(expectedPkg, ignoreCase = true)
    }

    private suspend fun enforceForegroundAndDialogGuard(
        a11y: AgentAccessibilityService,
        step: TeachStep,
        expectedPkg: String,
        allowedPackages: Set<String>,
        onProgress: (String) -> Unit
    ): Pair<Boolean, String> {
        val snap = a11y.refreshTreeNow()
        val decision = evaluateForegroundGuard(snap.packageName, expectedPkg, allowedPackages)
        when (decision) {
            ForegroundGuardDecision.BLOCKED_APP -> {
                DebugLog.warn("Teach", "REPLAY GUARD blocked package=${snap.packageName}; refusing interaction")
                if (expectedPkg.isBlank()) {
                    return false to "blocked system app (${snap.packageName})"
                }
                onProgress("Blocked ${snap.packageName} — returning to ${expectedPkg.substringAfterLast('.')}")
                val relaunched = relaunchAndWaitForPackage(a11y, expectedPkg, step.timeoutMs)
                if (!relaunched) {
                    return false to "blocked app (${snap.packageName}); could not return to $expectedPkg"
                }
            }
            ForegroundGuardDecision.RELAUNCH_EXPECTED -> {
                if (expectedPkg.isBlank()) {
                    return false to "left allowed app scope (saw ${snap.packageName})"
                }
                DebugLog.warn("Teach", "REPLAY GUARD drift active=${snap.packageName} expected=$expectedPkg — relaunching")
                onProgress("Returning to ${expectedPkg.substringAfterLast('.')}…")
                val relaunched = relaunchAndWaitForPackage(a11y, expectedPkg, step.timeoutMs)
                if (!relaunched) {
                    return false to "app drifted to ${snap.packageName}; failed to return to $expectedPkg"
                }
            }
            ForegroundGuardDecision.TRANSIENT_SYSTEM -> {
                DebugLog.info("Teach", "REPLAY GUARD transient system sheet (${snap.packageName})")
            }
            ForegroundGuardDecision.ALLOW -> Unit
        }

        // Check for unexpected blocking modal dialogs (e.g., Telegram "Update contacts?")
        val postSnap = a11y.refreshTreeNow()
        val screenTexts = postSnap.nodes.flatMap { n -> listOfNotNull(n.text.takeIf { it.isNotBlank() }, n.contentDescription.takeIf { it.isNotBlank() }) }
        val dismissLabel = findBlockingDialogDismissLabel(screenTexts)
        if (dismissLabel != null) {
            DebugLog.info("Teach", "REPLAY GUARD unexpected dialog detected (policy=${step.onUnexpectedDialog.wireName}, dismiss=\"$dismissLabel\")")
            when (step.onUnexpectedDialog) {
                UnexpectedDialogPolicy.ABORT -> {
                    return false to "unexpected dialog blocked step (policy=abort)"
                }
                UnexpectedDialogPolicy.BACK -> {
                    a11y.pressBack()
                    delay(450L)
                }
                UnexpectedDialogPolicy.DISMISS -> {
                    val candidates = a11y.collectNodeCandidates()
                    val dismissSel = NodeSelector(text = dismissLabel, contentDescription = dismissLabel)
                    val match = SelectorBuilder.findBestMatch(dismissSel, emptyList(), candidates)
                    val dismissed = if (match != null) {
                        val node = a11y.findNodeByCandidateKey(match.candidate.key)
                        val rect = a11y.candidateToRect(match.candidate)
                        if (node != null) a11y.clickNodeOrBounds(node, rect) else a11y.tapBounds(rect)
                    } else {
                        a11y.pressBack()
                    }
                    DebugLog.info("Teach", "REPLAY GUARD dialog dismiss \"$dismissLabel\" ok=$dismissed")
                    delay(450L)
                }
            }
        }
        return true to ""
    }

    private suspend fun relaunchAndWaitForPackage(
        a11y: AgentAccessibilityService,
        targetPkg: String,
        timeoutMs: Long
    ): Boolean {
        val opened = DeviceIntents.openApp(context, targetPkg)
        if (!opened) return false
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(2_000L, 10_000L)
        while (System.currentTimeMillis() < deadline) {
            delay(350L)
            val cur = a11y.refreshTreeNow().packageName
            if (cur.equals(targetPkg, ignoreCase = true)) {
                delay(250L)
                return true
            }
        }
        return false
    }

    private suspend fun verifyExpectation(
        a11y: AgentAccessibilityService,
        expect: VerifyExpectation,
        timeoutMs: Long
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val snap = a11y.refreshTreeNow()
            val pkgOk = expect.expectedPackage.isBlank() || snap.packageName == expect.expectedPackage
            val textOk = expect.expectedVisibleText.isBlank() || snap.nodes.any {
                it.text.contains(expect.expectedVisibleText, ignoreCase = true) ||
                    it.contentDescription.contains(expect.expectedVisibleText, ignoreCase = true)
            }
            if (pkgOk && textOk) return true
            delay(300L)
        }
        return false
    }

    private fun resolvePlaceholders(raw: String, slots: Map<String, String>): String {
        var out = raw
        slots.forEach { (k, v) ->
            out = out.replace("{$k}", v, ignoreCase = true)
        }
        return out
    }
}
