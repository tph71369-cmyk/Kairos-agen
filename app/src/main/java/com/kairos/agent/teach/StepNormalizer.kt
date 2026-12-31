package com.kairos.agent.teach

data class QualityReport(
    val stepCount: Int,
    val slotCount: Int,
    val warnings: List<String>
) {
    val hasWarnings: Boolean get() = warnings.isNotEmpty()
}

/**
 * Converts a stream of noisy raw accessibility events into clean semantic `TeachStep`s:
 * - Drops Kairos's own package, launchers/home screens, IME keyboards, status bar, and SystemUI noise.
 * - Never stores password field text (marks `isPassword = true`, `askUserAtReplay = true`).
 * - Merges consecutive `TEXT_CHANGED` events on the same field into ONE `type` step with the final text.
 * - Drops duplicate rapid taps / accidental double-clicks.
 * - Inserts `wait_for` steps when the screen took noticeable time to settle.
 * - Attaches `VerifyExpectation` per step from the following window state.
 */
object StepNormalizer {

    const val DEFAULT_DUPLICATE_TAP_MS = 350L
    const val SETTLE_WAIT_THRESHOLD_MS = 1_800L
    const val MAX_RECOMMENDED_STEPS = 25
    const val MAX_RECOMMENDED_SLOTS = 3

    private val ignoredPackages = setOf(
        "com.android.systemui",
        "com.android.launcher",
        "com.android.launcher2",
        "com.android.launcher3",
        "com.google.android.apps.nexuslauncher",
        "com.android.quickstep",
        "com.miui.home",
        "com.miui.home.recents",
        "com.mi.android.globallauncher",
        "com.sec.android.app.launcher",
        "com.oneplus.launcher",
        "net.oneplus.launcher",
        "com.oppo.launcher",
        "com.coloros.launcher",
        "com.realme.launcher",
        "com.vivo.launcher",
        "com.huawei.android.launcher",
        "com.teslacoilsw.launcher",
        "ch.deletescape.lawnchair.plah",
        "app.lawnchair",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.inputmethod.latin",
        "com.google.android.inputmethod.latin",
        "com.xiaomi.inputmethod",
        "com.baidu.input",
        "com.sohu.inputmethod.sogou",
        "com.touchtype.swiftkey",
        "com.samsung.android.honeyboard",
        "com.miui.securitycenter",
        "com.miui.cleanmaster",
        "com.miui.guardprovider",
        "com.miui.msa.global",
        "com.miui.analytics",
        "com.xiaomi.mipicks"
    )

    private val ignoredPackageSubstrings = listOf(
        "inputmethod",
        "keyboard",
        "gboard",
        "swiftkey",
        "honeyboard",
        "kairos",
        "systemui",
        "statusbar",
        "launcher",
        "trebuchet",
        "nexuslauncher",
        "quickstep",
        "miui.home",
        "lawnchair",
        "permissioncontroller",
        "securitycenter",
        "cleanmaster"
    )

    fun isAccidentalLaunchPackage(packageName: String): Boolean {
        val pkg = packageName.trim().lowercase(java.util.Locale.US)
        if (pkg.isEmpty()) return false
        return pkg in com.kairos.agent.core.AgentConfig.TEACH_ACCIDENTAL_LAUNCH_PACKAGES
    }

    /**
     * Strips accidental launch/drift steps (such as Google Search or MIUI Security/Cleaner)
     * from step 1 and from guard expectations unless that package is explicitly part of the skill.
     */
    fun stripAccidentalLaunchSteps(
        steps: List<TeachStep>,
        explicitTargetPackage: String? = null
    ): List<TeachStep> {
        if (steps.isEmpty()) return steps
        val explicit = explicitTargetPackage?.trim()?.lowercase(java.util.Locale.US).orEmpty()
        val hasRealTarget = steps.any { st ->
            val p = st.packageName.trim().lowercase(java.util.Locale.US)
            p.isNotBlank() && !isAccidentalLaunchPackage(p)
        }
        val allowGoogleSearch = explicit.isNotBlank() && isAccidentalLaunchPackage(explicit)
        if (allowGoogleSearch) return steps
        if (!hasRealTarget && explicit.isBlank()) return steps

        val cleaned = steps.filterNot { st ->
            val p = st.packageName.trim().lowercase(java.util.Locale.US)
            p.isNotBlank() && isAccidentalLaunchPackage(p) && p != explicit
        }
        return cleaned.map { st ->
            val verifyPkg = st.verify.expectedPackage.trim().lowercase(java.util.Locale.US)
            if (verifyPkg.isNotBlank() && isAccidentalLaunchPackage(verifyPkg) && verifyPkg != explicit) {
                st.copy(verify = st.verify.copy(expectedPackage = ""))
            } else {
                st
            }
        }
    }

    fun isNoisePackage(
        packageName: String,
        ownPackageName: String = "com.kairos.agent",
        extraNoisePackages: Set<String> = emptySet()
    ): Boolean {
        val pkg = packageName.trim().lowercase()
        if (pkg.isEmpty()) return true
        if (ownPackageName.isNotBlank() && pkg == ownPackageName.trim().lowercase()) return true
        if (pkg in ignoredPackages) return true
        if (extraNoisePackages.any { it.isNotBlank() && pkg == it.trim().lowercase() }) return true
        if (ignoredPackageSubstrings.any { it in pkg }) return true
        return false
    }

    fun evaluateQuality(steps: List<TeachStep>, slots: List<TeachSlot>): QualityReport {
        val warnings = buildList {
            if (steps.size > MAX_RECOMMENDED_STEPS) {
                add("${steps.size} steps captured (recommended ≤ $MAX_RECOMMENDED_STEPS). Consider trimming or re-recording.")
            }
            if (slots.size > MAX_RECOMMENDED_SLOTS) {
                add("${slots.size} variable slots detected (limit $MAX_RECOMMENDED_SLOTS). Extra fields were kept static.")
            }
        }
        return QualityReport(
            stepCount = steps.size,
            slotCount = slots.size,
            warnings = warnings
        )
    }

    fun trimToMaxSteps(steps: List<TeachStep>, maxSteps: Int = MAX_RECOMMENDED_STEPS): List<TeachStep> {
        if (steps.size <= maxSteps) return steps
        val withoutWaits = steps.filterNot { it.type == TeachStepType.WAIT_FOR }
        return if (withoutWaits.size <= maxSteps) withoutWaits else withoutWaits.take(maxSteps)
    }

    /** Keeps at most `maxSlots` variables and restores any overflow steps back to literal constants. */
    fun trimToMaxSlots(
        steps: List<TeachStep>,
        slots: List<TeachSlot>,
        maxSlots: Int = MAX_RECOMMENDED_SLOTS
    ): Pair<List<TeachStep>, List<TeachSlot>> {
        if (slots.size <= maxSlots) return steps to slots
        val kept = slots.take(maxSlots)
        val keptNames = kept.map { it.name }.toSet()
        val droppedByName = slots.drop(maxSlots).associate { it.name to it.example }
        val updatedSteps = steps.map { st ->
            val sn = st.slotName
            if (sn != null && sn !in keptNames) {
                val restored = st.exampleValue.ifBlank { droppedByName[sn].orEmpty() }
                st.copy(
                    slotName = null,
                    markedAsVariable = false,
                    value = if (st.type == TeachStepType.TYPE && restored.isNotBlank()) restored else st.value,
                    selector = if (st.type != TeachStepType.TYPE && restored.isNotBlank()) {
                        st.selector.copy(text = restored)
                    } else {
                        st.selector
                    }
                )
            } else {
                st
            }
        }
        return updatedSteps to kept
    }

    fun normalize(
        rawEvents: List<RawTeachEvent>,
        ownPackageName: String = "com.kairos.agent",
        extraNoisePackages: Set<String> = emptySet(),
        explicitTargetPackage: String? = null
    ): List<TeachStep> {
        val filtered = rawEvents
            .filterNot { isNoisePackage(it.packageName, ownPackageName, extraNoisePackages) }
            .sortedBy { it.timestampMs }

        if (filtered.isEmpty()) return emptyList()

        val steps = mutableListOf<TeachStep>()
        var currentPkg = ""
        var lastTapSelectorKey = ""
        var lastTapAtMs = 0L
        var lastStepAtMs = filtered.first().timestampMs

        var pendingTypeEvent: RawTeachEvent? = null
        var pendingTypeSelector: NodeSelector? = null
        var pendingTypeFinalText = ""
        var pendingTypeLastNonEmpty = ""
        var pendingTypeStartedAt = 0L
        var pendingTypeHint = ""
        var pendingTypeThumb: String? = null
        var pendingTypeMarkedVar = false
        var pendingTypeFieldKey = ""

        fun fieldKeyFor(ev: RawTeachEvent): String {
            val id = ev.viewIdResourceName.trim()
            return if (id.isNotEmpty()) {
                "${ev.packageName}|id:$id"
            } else {
                "${ev.packageName}|${ev.className}|${ev.parentSignature}|${ev.siblingIndex}"
            }
        }

        fun flushPendingType() {
            val ev = pendingTypeEvent ?: return
            val finalVal = if (ev.isPassword) "" else pendingTypeLastNonEmpty.ifBlank { pendingTypeFinalText }.trim()
            // Skip pure empty/noise text-change sessions on non-password fields
            if (!ev.isPassword && finalVal.isEmpty()) {
                pendingTypeEvent = null
                pendingTypeSelector = null
                pendingTypeFinalText = ""
                pendingTypeLastNonEmpty = ""
                pendingTypeStartedAt = 0L
                pendingTypeHint = ""
                pendingTypeThumb = null
                pendingTypeMarkedVar = false
                pendingTypeFieldKey = ""
                return
            }
            val sel = pendingTypeSelector ?: SelectorBuilder.build(ev.copy(text = ""))
            val step = TeachStep(
                type = TeachStepType.TYPE,
                packageName = ev.packageName,
                activityName = ev.activityName,
                selector = sel,
                value = if (ev.isPassword) "" else finalVal,
                timeoutMs = com.kairos.agent.core.AgentConfig.TEACH_DEFAULT_STEP_TIMEOUT_MS,
                onUnexpectedDialog = UnexpectedDialogPolicy.DISMISS,
                isPassword = ev.isPassword,
                askUserAtReplay = ev.isPassword,
                thumbnailPath = pendingTypeThumb ?: ev.thumbnailPath,
                avgSettleMs = 450L,
                fieldHint = pendingTypeHint.ifBlank { ev.fieldHint.ifBlank { ev.contentDescription } },
                markedAsVariable = pendingTypeMarkedVar && !ev.isPassword
            )
            steps.add(step)
            lastStepAtMs = ev.timestampMs
            pendingTypeEvent = null
            pendingTypeSelector = null
            pendingTypeFinalText = ""
            pendingTypeLastNonEmpty = ""
            pendingTypeStartedAt = 0L
            pendingTypeHint = ""
            pendingTypeThumb = null
            pendingTypeMarkedVar = false
            pendingTypeFieldKey = ""
        }

        fun maybeInsertWait(event: RawTeachEvent, settleLabel: String = "") {
            val gap = event.timestampMs - lastStepAtMs
            if (steps.isNotEmpty() && gap >= SETTLE_WAIT_THRESHOLD_MS && steps.last().type != TeachStepType.WAIT_FOR) {
                steps.add(
                    TeachStep(
                        type = TeachStepType.WAIT_FOR,
                        packageName = event.packageName,
                        value = settleLabel.ifBlank { event.windowTitle },
                        waitTimeoutMs = (gap + 1_200L).coerceIn(2_000L, 10_000L),
                        verify = VerifyExpectation(
                            expectedPackage = event.packageName,
                            expectedWindowTitle = event.windowTitle
                        ),
                        avgSettleMs = gap.coerceIn(500L, 4_000L)
                    )
                )
            }
        }

        for (ev in filtered) {
            when (ev.eventType) {
                RawTeachEventType.WINDOW_STATE_CHANGED -> {
                    // Attach verification to the previous action if this window transition followed it
                    if (steps.isNotEmpty() && pendingTypeEvent == null) {
                        val last = steps.last()
                        if (last.verify.isEmpty() && last.type != TeachStepType.WAIT_FOR) {
                            steps[steps.lastIndex] = last.copy(
                                verify = VerifyExpectation(
                                    expectedPackage = ev.packageName,
                                    expectedWindowTitle = ev.windowTitle
                                )
                            )
                        }
                    }
                    if (ev.packageName != currentPkg) {
                        flushPendingType()
                        if (currentPkg.isNotEmpty()) {
                            maybeInsertWait(ev, ev.windowTitle)
                        }
                        currentPkg = ev.packageName
                        steps.add(
                            TeachStep(
                                type = TeachStepType.OPEN_APP,
                                packageName = ev.packageName,
                                activityName = ev.activityName,
                                value = ev.packageName,
                                timeoutMs = com.kairos.agent.core.AgentConfig.TEACH_DEFAULT_STEP_TIMEOUT_MS,
                                onUnexpectedDialog = UnexpectedDialogPolicy.DISMISS,
                                verify = VerifyExpectation(
                                    expectedPackage = ev.packageName,
                                    expectedWindowTitle = ev.windowTitle
                                ),
                                thumbnailPath = ev.thumbnailPath,
                                avgSettleMs = 1_100L
                            )
                        )
                        lastStepAtMs = ev.timestampMs
                    }
                }

                RawTeachEventType.TEXT_CHANGED -> {
                    if (ev.packageName != currentPkg && currentPkg.isNotEmpty()) {
                        flushPendingType()
                    }
                    if (currentPkg.isEmpty()) {
                        currentPkg = ev.packageName
                        steps.add(
                            TeachStep(
                                type = TeachStepType.OPEN_APP,
                                packageName = ev.packageName,
                                value = ev.packageName,
                                verify = VerifyExpectation(expectedPackage = ev.packageName),
                                avgSettleMs = 1_100L
                            )
                        )
                    }
                    val selKey = fieldKeyFor(ev)
                    val prev = pendingTypeEvent
                    val sameField = prev != null && pendingTypeFieldKey == selKey
                    if (!sameField) {
                        flushPendingType()
                        pendingTypeStartedAt = ev.timestampMs
                        pendingTypeFieldKey = selKey
                        // Keep initial selector without typed literal text polluting it
                        pendingTypeSelector = SelectorBuilder.build(ev.copy(text = ""))
                        pendingTypeHint = ev.fieldHint.ifBlank { ev.contentDescription }
                        pendingTypeThumb = ev.thumbnailPath
                        pendingTypeMarkedVar = ev.markedAsVariable
                    } else {
                        if (pendingTypeHint.isBlank()) {
                            pendingTypeHint = ev.fieldHint.ifBlank { ev.contentDescription }
                        }
                        if (pendingTypeThumb == null && ev.thumbnailPath != null) {
                            pendingTypeThumb = ev.thumbnailPath
                        }
                        if (ev.markedAsVariable) {
                            pendingTypeMarkedVar = true
                        }
                    }
                    pendingTypeEvent = ev
                    val cleanText = if (ev.isPassword) "" else ev.text
                    pendingTypeFinalText = cleanText
                    if (cleanText.isNotBlank() && !ev.isPassword) {
                        pendingTypeLastNonEmpty = cleanText
                    }
                    // Ignore pure empty clearing right after a tap on a fresh field
                    if (cleanText.isEmpty() && !ev.isPassword && ev.timestampMs - pendingTypeStartedAt < 250L) {
                        continue
                    }
                }

                RawTeachEventType.CLICK -> {
                    flushPendingType()
                    if (currentPkg.isEmpty()) {
                        currentPkg = ev.packageName
                        steps.add(
                            TeachStep(
                                type = TeachStepType.OPEN_APP,
                                packageName = ev.packageName,
                                value = ev.packageName,
                                verify = VerifyExpectation(expectedPackage = ev.packageName),
                                avgSettleMs = 1_100L
                            )
                        )
                    }
                    val sel = SelectorBuilder.build(ev)
                    val tapKey = "${ev.packageName}|${sel.viewIdResourceName}|${sel.text}|${sel.contentDescription}|${"%.2f".format(sel.centerXFrac())},${"%.2f".format(sel.centerYFrac())}"
                    if (tapKey == lastTapSelectorKey && (ev.timestampMs - lastTapAtMs) in 0..DEFAULT_DUPLICATE_TAP_MS) {
                        continue
                    }
                    lastTapSelectorKey = tapKey
                    lastTapAtMs = ev.timestampMs
                    // Skip tiny top status-bar region taps (noise)
                    if (ev.bottomFrac in 0.001f..0.032f && ev.text.isBlank() && ev.contentDescription.isBlank()) {
                        continue
                    }
                    steps.add(
                        TeachStep(
                            type = TeachStepType.TAP,
                            packageName = ev.packageName,
                            activityName = ev.activityName,
                            selector = sel,
                            timeoutMs = com.kairos.agent.core.AgentConfig.TEACH_DEFAULT_STEP_TIMEOUT_MS,
                            onUnexpectedDialog = UnexpectedDialogPolicy.DISMISS,
                            isPassword = ev.isPassword,
                            askUserAtReplay = ev.isPassword,
                            thumbnailPath = ev.thumbnailPath,
                            avgSettleMs = 550L
                        )
                    )
                    lastStepAtMs = ev.timestampMs
                }

                RawTeachEventType.LONG_CLICK -> {
                    flushPendingType()
                    steps.add(
                        TeachStep(
                            type = TeachStepType.LONG_PRESS,
                            packageName = ev.packageName,
                            activityName = ev.activityName,
                            selector = SelectorBuilder.build(ev),
                            timeoutMs = com.kairos.agent.core.AgentConfig.TEACH_DEFAULT_STEP_TIMEOUT_MS,
                            onUnexpectedDialog = UnexpectedDialogPolicy.DISMISS,
                            thumbnailPath = ev.thumbnailPath,
                            avgSettleMs = 650L
                        )
                    )
                    lastStepAtMs = ev.timestampMs
                }

                RawTeachEventType.SCROLLED -> {
                    flushPendingType()
                    val dir = inferScrollDirection(ev)
                    val prev = steps.lastOrNull()
                    if (prev != null &&
                        prev.type == TeachStepType.SCROLL &&
                        prev.packageName == ev.packageName &&
                        prev.scrollDirection == dir
                    ) {
                        steps[steps.lastIndex] = prev.copy(scrollAmount = (prev.scrollAmount + 1).coerceAtMost(8))
                    } else {
                        steps.add(
                            TeachStep(
                                type = TeachStepType.SCROLL,
                                packageName = ev.packageName,
                                activityName = ev.activityName,
                                selector = SelectorBuilder.build(ev),
                                scrollDirection = dir,
                                scrollAmount = 1,
                                timeoutMs = com.kairos.agent.core.AgentConfig.TEACH_DEFAULT_STEP_TIMEOUT_MS,
                                onUnexpectedDialog = UnexpectedDialogPolicy.DISMISS,
                                thumbnailPath = ev.thumbnailPath,
                                avgSettleMs = 450L
                            )
                        )
                    }
                    lastStepAtMs = ev.timestampMs
                }

                RawTeachEventType.BACK_PRESSED -> {
                    flushPendingType()
                    steps.add(
                        TeachStep(
                            type = TeachStepType.PRESS_BACK,
                            packageName = ev.packageName,
                            activityName = ev.activityName,
                            timeoutMs = com.kairos.agent.core.AgentConfig.TEACH_DEFAULT_STEP_TIMEOUT_MS,
                            onUnexpectedDialog = UnexpectedDialogPolicy.DISMISS,
                            avgSettleMs = 450L
                        )
                    )
                    lastStepAtMs = ev.timestampMs
                }

                RawTeachEventType.FOCUSED -> {
                    // Flush typing session when focus actually moves to a different field
                    if (pendingTypeEvent != null) {
                        val focusKey = fieldKeyFor(ev)
                        if (focusKey != pendingTypeFieldKey) {
                            flushPendingType()
                        }
                    }
                }

                RawTeachEventType.WINDOW_CONTENT_CHANGED -> {
                    // Used only for settle timing / future verify context; never emits its own step
                }
            }
        }

        flushPendingType()
        return stripAccidentalLaunchSteps(steps, explicitTargetPackage)
    }

    private fun inferScrollDirection(ev: RawTeachEvent): String = when {
        ev.scrollDeltaY > 0 -> "down"
        ev.scrollDeltaY < 0 -> "up"
        ev.scrollDeltaX > 0 -> "right"
        ev.scrollDeltaX < 0 -> "left"
        ev.toIndex > ev.fromIndex && ev.fromIndex >= 0 -> "down"
        else -> "down"
    }
}
