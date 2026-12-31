package com.kairos.agent.teach

import com.kairos.agent.brain.AutomationLearner
import com.kairos.agent.memory.SkillEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TeachModeTest {

    @Test
    fun stepNormalizer_mergesFiftyTextChangesIntoOneFieldSessionAndDropsNoise() {
        val events = mutableListOf(
            // Noise packages (must all be ignored)
            RawTeachEvent(10L, RawTeachEventType.TEXT_CHANGED, "com.kairos.agent", text = "noise"),
            RawTeachEvent(20L, RawTeachEventType.TEXT_CHANGED, "com.google.android.inputmethod.latin", text = "k"),
            RawTeachEvent(30L, RawTeachEventType.TEXT_CHANGED, "com.miui.home", text = "home"),
            RawTeachEvent(40L, RawTeachEventType.WINDOW_STATE_CHANGED, "com.android.systemui", windowTitle = "Status"),

            // Real app launch + 50 incremental typing events in ONE field session
            RawTeachEvent(100L, RawTeachEventType.WINDOW_STATE_CHANGED, "com.google.android.youtube", windowTitle = "YouTube"),
            RawTeachEvent(200L, RawTeachEventType.CLICK, "com.google.android.youtube", viewIdResourceName = "com.google.android.youtube:id/menu_item_1", contentDescription = "Search")
        )
        val finalQuery = "malayalam relaxing piano music 2026 live stream mix"
        for (i in 1..50) {
            val end = ((i.toFloat() / 50f) * finalQuery.length).toInt().coerceIn(1, finalQuery.length)
            events.add(
                RawTeachEvent(
                    timestampMs = 300L + i * 25L,
                    eventType = RawTeachEventType.TEXT_CHANGED,
                    packageName = "com.google.android.youtube",
                    viewIdResourceName = "com.google.android.youtube:id/search_edit_text",
                    className = "android.widget.EditText",
                    text = finalQuery.substring(0, end),
                    fieldHint = "Search YouTube"
                )
            )
        }
        // Tapping a result/button flushes the field session
        events.add(
            RawTeachEvent(2_000L, RawTeachEventType.CLICK, "com.google.android.youtube", viewIdResourceName = "com.google.android.youtube:id/submit", text = "Search")
        )

        val steps = StepNormalizer.normalize(events, ownPackageName = "com.kairos.agent")
        val typeSteps = steps.filter { it.type == TeachStepType.TYPE }
        assertEquals("50 text changes in one field must merge into ONE TYPE step", 1, typeSteps.size)
        assertEquals(finalQuery, typeSteps[0].value)
        assertEquals("Search YouTube", typeSteps[0].fieldHint)
        assertTrue(steps.none { it.packageName == "com.kairos.agent" || it.packageName.contains("inputmethod") || it.packageName.contains("miui.home") })
    }

    @Test
    fun conservativeSlotDetection_defaultsToZeroAndKeepsTappedLabelsConstant() {
        val raw = listOf(
            RawTeachEvent(100L, RawTeachEventType.WINDOW_STATE_CHANGED, "com.whatsapp", windowTitle = "WhatsApp"),
            RawTeachEvent(200L, RawTeachEventType.CLICK, "com.whatsapp", viewIdResourceName = "com.whatsapp:id/menuitem_search", contentDescription = "Search"),
            RawTeachEvent(400L, RawTeachEventType.TEXT_CHANGED, "com.whatsapp", viewIdResourceName = "com.whatsapp:id/search_src_text", className = "android.widget.EditText", text = "Hamraz"),
            RawTeachEvent(700L, RawTeachEventType.CLICK, "com.whatsapp", viewIdResourceName = "com.whatsapp:id/conversations_row_contact_name", text = "Hamraz"),
            RawTeachEvent(1_000L, RawTeachEventType.TEXT_CHANGED, "com.whatsapp", viewIdResourceName = "com.whatsapp:id/entry", className = "android.widget.EditText", text = "running late tonight"),
            RawTeachEvent(1_400L, RawTeachEventType.CLICK, "com.whatsapp", viewIdResourceName = "com.whatsapp:id/send", contentDescription = "Send")
        )

        val steps = StepNormalizer.normalize(raw)
        val defaultResult = SlotDetector.detectByRules("Send Update", steps)

        // Phase 6c invariant: ZERO variables by default — no text_2..text_16!
        assertEquals(0, defaultResult.slots.size)
        assertTrue(defaultResult.steps.none { it.slotName != null })

        // Candidate extraction excludes tapped button/row labels ("Hamraz") and keeps message field
        val candidates = SlotDetector.extractVariableCandidates(steps)
        assertEquals(1, candidates.size)
        assertEquals("running late tonight", candidates[0].value)
        assertTrue(candidates[0].isSearchOrMessage)

        // Auto-suggest picks that single best candidate
        val suggestedStepIdx = SlotDetector.autoSuggestCandidateIndex(candidates)
        assertEquals(candidates[0].stepIndex, suggestedStepIdx)

        // Applying that single variable produces EXACTLY 1 slot and keeps literal out of replayable step
        val applied = SlotDetector.applySelectedVariables(
            skillName = "Send Update",
            triggerVerb = "send",
            steps = steps,
            selectedStepIndices = setOf(suggestedStepIdx!!)
        )
        assertEquals(1, applied.slots.size)
        assertEquals("running late tonight", applied.slots[0].example)
        assertFalse(applied.steps.any { it.value.contains("running late tonight") })
        assertTrue(applied.slots.none { it.name.startsWith("text_2") })
    }

    @Test
    fun variableAutoSuggest_picksLongestSearchOrMessageAndCapsAtThree() {
        val steps = listOf(
            TeachStep(type = TeachStepType.OPEN_APP, packageName = "com.example.shop"),
            TeachStep(type = TeachStepType.TYPE, packageName = "com.example.shop", selector = NodeSelector(viewIdResourceName = "id/qty"), value = "1", fieldHint = "Quantity"),
            TeachStep(type = TeachStepType.TYPE, packageName = "com.example.shop", selector = NodeSelector(viewIdResourceName = "id/search_box"), value = "wireless mechanical keyboard", fieldHint = "Search"),
            TeachStep(type = TeachStepType.TYPE, packageName = "com.example.shop", selector = NodeSelector(viewIdResourceName = "id/zip"), value = "673001", fieldHint = "PIN"),
            TeachStep(type = TeachStepType.TYPE, packageName = "com.example.shop", selector = NodeSelector(viewIdResourceName = "id/note"), value = "Leave at gate", fieldHint = "Message")
        )

        val candidates = SlotDetector.extractVariableCandidates(steps)
        assertEquals(4, candidates.size)
        val suggested = SlotDetector.autoSuggestCandidateIndex(candidates)
        assertEquals("Longest free-text search/message should be pre-selected", 2, suggested)

        // Selecting 4 steps is strictly capped at MAX_SLOTS = 3
        val capped = SlotDetector.applySelectedVariables(
            skillName = "Shop Lookup",
            steps = steps,
            selectedStepIndices = setOf(1, 2, 3, 4)
        )
        assertEquals(SlotDetector.MAX_SLOTS, capped.slots.size)
        assertTrue(capped.slots.none { it.name == "text_4" })

        // Quality warning flags > 25 steps or > 3 variables
        val fourSlots = (1..4).map { TeachSlot("v$it", example = "x$it") }
        val report = StepNormalizer.evaluateQuality(steps, fourSlots)
        assertTrue(report.hasWarnings)
        val (_, trimmedSlots) = StepNormalizer.trimToMaxSlots(capped.steps, fourSlots)
        assertEquals(3, trimmedSlots.size)
    }

    @Test
    fun triggersAndExtraction_handlesRunXForYAndXYAndAsksAtMostOnce() {
        val steps = listOf(
            TeachStep(type = TeachStepType.OPEN_APP, packageName = "org.telegram.messenger"),
            TeachStep(type = TeachStepType.TYPE, packageName = "org.telegram.messenger", selector = NodeSelector(viewIdResourceName = "id/search_field"), value = "Inception", fieldHint = "Search")
        )
        val applied = SlotDetector.applySelectedVariables(
            skillName = "Movie Search",
            triggerVerb = "find",
            steps = steps,
            selectedStepIndices = setOf(1),
            packageToLabel = { "Telegram" }
        )
        assertEquals(1, applied.slots.size)
        assertEquals("query", applied.slots[0].name)

        // Generated triggers include "run {name}", "{name} {value}", "{name} for {value}", "{verb} {value}"
        assertTrue(applied.suggestedTriggers.any { it.equals("run movie search", ignoreCase = true) })
        assertTrue(applied.suggestedTriggers.any { it.equals("movie search {query}", ignoreCase = true) })
        assertTrue(applied.suggestedTriggers.any { it.equals("movie search for {query}", ignoreCase = true) })
        assertTrue(applied.suggestedTriggers.any { it.equals("find {query}", ignoreCase = true) })

        val payload = TeachSkillPayload(
            skillName = "Movie Search",
            triggers = applied.suggestedTriggers,
            slots = applied.slots,
            steps = applied.steps,
            primaryPackage = "org.telegram.messenger",
            triggerVerb = "find"
        )
        val restored = TeachSkillPayload.fromJsonString(payload.toJsonString())!!
        assertEquals("find", restored.triggerVerb)
        val entity = SkillEntity(
            id = 7L,
            appPackage = restored.primaryPackage,
            intentKey = restored.skillName,
            stepsJson = restored.toJsonString(),
            verificationSteps = AutomationLearner.STATUS_TEACH,
            enabled = true
        )

        // "run movie search for Dune" extracts query=Dune without asking
        val m1 = TeachReplayer.matchBestSkillInternal(listOf(entity), "run movie search for Dune")
        assertNotNull(m1.match)
        assertEquals("Dune", m1.extractedSlots["query"])
        assertNull("Value supplied -> must ask 0 questions", TeachReplayer.findMissingSlot(restored, m1.extractedSlots))

        // "movie search Interstellar" extracts query=Interstellar
        val m2 = TeachReplayer.matchBestSkillInternal(listOf(entity), "movie search Interstellar")
        assertNotNull(m2.match)
        assertEquals("Interstellar", m2.extractedSlots["query"])

        // Fuzzy typo with trailing value: "movi search for Tenet"
        val m3 = TeachReplayer.matchBestSkillInternal(listOf(entity), "movi search for Tenet")
        assertNotNull(m3.match)
        assertEquals("Tenet", m3.extractedSlots["query"])

        // Missing value -> asks AT MOST ONE question, and after filling it asks 0 more
        val mMissing = TeachReplayer.matchBestSkillInternal(listOf(entity), "run movie search")
        assertNotNull(mMissing.match)
        val firstAsk = TeachReplayer.findMissingSlot(restored, mMissing.extractedSlots)
        assertNotNull(firstAsk)
        assertEquals("query", firstAsk!!.name)
        assertTrue(firstAsk.promptEn.contains("yes", ignoreCase = true))
        val afterFill = mMissing.extractedSlots + (firstAsk.name to firstAsk.example)
        assertNull("After answering 1 question, no more questions may be asked", TeachReplayer.findMissingSlot(restored, afterFill))
    }

    @Test
    fun selectorBuilder_prefersViewIdThenDescThenTextThenStructureThenRelativeBounds() {
        val candidates = listOf(
            NodeCandidate("c1", viewIdResourceName = "com.app:id/send_btn", text = "Submit", contentDescription = "Send message", className = "android.widget.ImageButton", parentSignature = "LinearLayout>FrameLayout", siblingIndex = 2, relLeft = 0.85f, relTop = 0.9f, relRight = 0.98f, relBottom = 0.97f),
            NodeCandidate("c2", viewIdResourceName = "com.app:id/other", text = "Send", contentDescription = "Send now", className = "android.widget.Button", parentSignature = "LinearLayout>FrameLayout", siblingIndex = 1, relLeft = 0.4f, relTop = 0.5f, relRight = 0.6f, relBottom = 0.58f)
        )

        val byId = SelectorBuilder.findBestMatch(
            NodeSelector(viewIdResourceName = "com.app:id/send_btn", text = "Send"),
            emptyList(),
            candidates
        )
        assertEquals("c1", byId!!.candidate.key)
        assertEquals("viewId", byId.matchedBy)

        val byDesc = SelectorBuilder.findBestMatch(
            NodeSelector(viewIdResourceName = "com.app:id/renamed_btn", contentDescription = "Send message", text = "Send"),
            emptyList(),
            candidates
        )
        assertEquals("c1", byDesc!!.candidate.key)
        assertEquals("desc_exact", byDesc.matchedBy)

        val byText = SelectorBuilder.findBestMatch(
            NodeSelector(viewIdResourceName = "com.app:id/renamed_btn", text = "Send"),
            emptyList(),
            candidates
        )
        assertEquals("c2", byText!!.candidate.key)
        assertEquals("text_exact", byText.matchedBy)

        val byStruct = SelectorBuilder.findBestMatch(
            NodeSelector(className = "android.widget.ImageButton", parentSignature = "LinearLayout>FrameLayout", siblingIndex = 2),
            emptyList(),
            candidates
        )
        assertEquals("c1", byStruct!!.candidate.key)
        assertEquals("structure+sibling", byStruct.matchedBy)

        val byBounds = SelectorBuilder.findBestMatch(
            NodeSelector(relLeft = 0.84f, relTop = 0.89f, relRight = 0.99f, relBottom = 0.98f),
            emptyList(),
            candidates
        )
        assertEquals("c1", byBounds!!.candidate.key)
        assertEquals("rel_bounds", byBounds.matchedBy)
    }

    @Test
    fun phase6c_passwordScrubbingAndShortUnrelatedRejection() {
        val raw = listOf(
            RawTeachEvent(100L, RawTeachEventType.WINDOW_STATE_CHANGED, "com.whatsapp", windowTitle = "WhatsApp"),
            RawTeachEvent(500L, RawTeachEventType.TEXT_CHANGED, "com.whatsapp", viewIdResourceName = "com.whatsapp:id/pin_input", className = "android.widget.EditText", text = "123456", isPassword = true)
        )
        val steps = StepNormalizer.normalize(raw)
        val pwStep = steps.first { it.type == TeachStepType.TYPE }
        assertTrue(pwStep.isPassword)
        assertTrue(pwStep.askUserAtReplay)
        assertEquals("", pwStep.value)

        val payload = TeachSkillPayload(
            skillName = "Morning Check",
            triggers = listOf("morning check"),
            slots = emptyList(),
            steps = listOf(TeachStep(type = TeachStepType.OPEN_APP, packageName = "com.whatsapp")),
            primaryPackage = "com.whatsapp"
        )
        val skillEntity = SkillEntity(
            id = 1L,
            appPackage = "com.whatsapp",
            intentKey = payload.skillName,
            stepsJson = payload.toJsonString(),
            verificationSteps = AutomationLearner.STATUS_TEACH,
            enabled = true
        )
        assertNull(TeachReplayer.matchBestSkillInternal(listOf(skillEntity), "hi").match)
    }
}
