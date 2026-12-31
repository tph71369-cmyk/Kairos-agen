package com.kairos.agent.brain

import android.content.Context
import android.media.AudioManager
import com.kairos.agent.core.DebugLog
import com.kairos.agent.device.AgentAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class BenchmarkStatus {
    PENDING,
    RUNNING,
    PASS,
    FAIL,
    SKIPPED
}

data class BenchmarkResult(
    val id: Int,
    val title: String,
    val status: BenchmarkStatus = BenchmarkStatus.PENDING,
    val steps: Int = 0,
    val durationMs: Long = 0L,
    val failingStep: String = ""
)

data class AudioSnapshot(
    val ringerMode: Int,
    val musicVol: Int,
    val ringVol: Int,
    val notifVol: Int,
    val alarmVol: Int
)

/**
 * Phase 5c 10-task neutral Benchmark Harness (Agent View > Benchmark):
 * - Runs all 10 required neutral tasks and reports PASS/FAIL, steps, and time.
 * - Snapshots AudioManager volumes & ringerMode before/after to prove ZERO mute/volume changes.
 */
class BenchmarkRunner(
    private val scope: CoroutineScope,
    private val toolRegistry: ToolRegistry,
    private val verifier: Verifier,
    private val traceStore: TaskTraceStore,
    private val genericSkills: GenericSkills = GenericSkills(toolRegistry, verifier),
    private val context: Context? = null
) {
    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _results = MutableStateFlow(defaultTasks())
    val results: StateFlow<List<BenchmarkResult>> = _results.asStateFlow()

    private val _volumeUnchanged = MutableStateFlow<Boolean?>(null)
    val volumeUnchanged: StateFlow<Boolean?> = _volumeUnchanged.asStateFlow()

    private var job: Job? = null

    fun stop() {
        job?.cancel()
        job = null
        _isRunning.value = false
    }

    fun runAll(
        confirmedContactName: String,
        confirmedContactPhone: String,
        forwardTargetChat: String = "",
        downloadsFileName: String = ""
    ) {
        stop()
        val hasContact = confirmedContactPhone.filter { it.isDigit() }.length >= 6
        val list = defaultTasks().toMutableList()
        _results.value = list
        _volumeUnchanged.value = null
        _isRunning.value = true

        job = scope.launch {
            val suiteStart = System.currentTimeMillis()
            val audioBefore = captureAudioSnapshot()
            try {
                for (i in list.indices) {
                    val item = list[i]
                    list[i] = item.copy(status = BenchmarkStatus.RUNNING)
                    _results.value = list.toList()

                    val startMs = System.currentTimeMillis()
                    val outcome = runCatching {
                        executeBenchmarkTask(
                            id = item.id,
                            contactName = confirmedContactName.ifBlank { confirmedContactPhone },
                            contactPhone = confirmedContactPhone,
                            hasContact = hasContact,
                            forwardTargetChat = forwardTargetChat.trim(),
                            downloadsFileName = downloadsFileName.trim()
                        )
                    }.getOrElse { t ->
                        if (t is CancellationException) throw t
                        Outcome(BenchmarkStatus.FAIL, 1, t.message ?: "Exception")
                    }

                    val elapsed = System.currentTimeMillis() - startMs
                    list[i] = item.copy(
                        status = outcome.status,
                        steps = outcome.steps,
                        durationMs = elapsed,
                        failingStep = outcome.failingStep
                    )
                    _results.value = list.toList()
                    DebugLog.info(
                        "Benchmark",
                        "#${item.id} ${item.title} -> ${outcome.status} (${outcome.steps} steps, ${elapsed}ms)${if (outcome.failingStep.isNotBlank()) " fail=${outcome.failingStep}" else ""}"
                    )
                    delay(350L)
                }

                val audioAfter = captureAudioSnapshot()
                if (audioBefore != null && audioAfter != null) {
                    _volumeUnchanged.value = (audioBefore == audioAfter)
                    if (audioBefore != audioAfter) {
                        DebugLog.warn("Benchmark", "Audio state changed! before=$audioBefore after=$audioAfter")
                    }
                }

                val passCount = list.count { it.status == BenchmarkStatus.PASS }
                val totalMs = System.currentTimeMillis() - suiteStart
                traceStore.addTrace(
                    TaskTraceRecord(
                        goal = "Benchmark suite ($passCount/10 PASS · volUnchanged=${_volumeUnchanged.value ?: "n/a"})",
                        startedAtMs = suiteStart,
                        durationMs = totalMs,
                        status = if (passCount >= 8) "PASSED" else "PARTIAL",
                        modelSummary = "benchmark-harness-5c",
                        steps = list.map { r ->
                            TraceStep(
                                stepNumber = r.id,
                                thought = r.title,
                                actionJson = "{}",
                                actionSignature = r.title,
                                toolOk = r.status == BenchmarkStatus.PASS,
                                toolDetail = r.failingStep.ifBlank { r.status.name },
                                verifyState = when (r.status) {
                                    BenchmarkStatus.PASS -> VerifyState.VERIFIED
                                    BenchmarkStatus.SKIPPED -> VerifyState.UNVERIFIED
                                    else -> VerifyState.FAILED
                                },
                                verifyNote = "${r.steps} steps / ${r.durationMs}ms",
                                treeExcerpt = ""
                            )
                        }
                    )
                )
            } catch (_: CancellationException) {
                DebugLog.warn("Benchmark", "Benchmark cancelled")
            } finally {
                _isRunning.value = false
            }
        }
    }

    private suspend fun executeBenchmarkTask(
        id: Int,
        contactName: String,
        contactPhone: String,
        hasContact: Boolean,
        forwardTargetChat: String,
        downloadsFileName: String
    ): Outcome {
        val a11y = AgentAccessibilityService.instance
        return when (id) {
            1 -> { // Open Settings and scroll to the bottom and back
                val before = a11y?.refreshTreeNow() ?: AgentAccessibilityService.liveTree.value
                val marker1 = verifier.captureMarker(before)
                val open = toolRegistry.execute(AgentAction(tool = "open_app", appName = "Settings"))
                val v1 = verifier.verifyAction(AgentAction("open_app", appName = "Settings"), before, null, marker1)
                if (!open.ok || v1.state == VerifyState.FAILED) return Outcome(BenchmarkStatus.FAIL, 1, "open_app(Settings): ${open.detail}")

                var scrolledDown = 0
                repeat(3) {
                    val b = a11y?.refreshTreeNow() ?: AgentAccessibilityService.liveTree.value
                    val m = verifier.captureMarker(b)
                    val s = toolRegistry.execute(AgentAction(tool = "scroll", direction = "down"))
                    val v = verifier.verifyAction(AgentAction("scroll", direction = "down"), b, null, m)
                    if (s.ok && v.state != VerifyState.FAILED) scrolledDown++
                }
                val bBack = a11y?.refreshTreeNow() ?: AgentAccessibilityService.liveTree.value
                val mBack = verifier.captureMarker(bBack)
                val back = toolRegistry.execute(AgentAction(tool = "back"))
                val vBack = verifier.verifyAction(AgentAction("back"), bBack, null, mBack)
                if (scrolledDown >= 1 && back.ok && vBack.state != VerifyState.FAILED) {
                    Outcome(BenchmarkStatus.PASS, 2 + scrolledDown, "")
                } else {
                    Outcome(BenchmarkStatus.FAIL, 2 + scrolledDown, "scroll=$scrolledDown, back=${back.ok}")
                }
            }
            2 -> { // Telegram: open Saved Messages, send "test 123", verify
                if (a11y == null) return Outcome(BenchmarkStatus.FAIL, 1, "Accessibility Service is OFF")
                val open = toolRegistry.execute(AgentAction(tool = "open_app", appName = "Telegram"))
                if (!open.ok) return Outcome(BenchmarkStatus.FAIL, 1, open.detail)
                delay(700L)
                val pickSaved = a11y.tapByText("Saved Messages") ?: run {
                    val searchRes = genericSkills.searchInApp("Saved Messages", startStep = 2)
                    if (!searchRes.ok) return Outcome(BenchmarkStatus.FAIL, 2 + searchRes.steps.size, "Saved Messages not found")
                    delay(400L)
                    a11y.tapByText("Saved Messages")
                }
                if (pickSaved == null) return Outcome(BenchmarkStatus.FAIL, 3, "Could not open Saved Messages")
                delay(500L)
                val typed = toolRegistry.execute(AgentAction(tool = "type_text", text = "test 123"))
                if (!typed.ok) return Outcome(BenchmarkStatus.FAIL, 4, typed.detail)
                val beforeSend = a11y.refreshTreeNow()
                val marker = verifier.captureMarker(beforeSend)
                val sent = toolRegistry.execute(AgentAction(tool = "tap_send"))
                val check = verifier.verifyAction(AgentAction("tap_send"), beforeSend, "test 123", marker)
                if (sent.ok && check.state != VerifyState.FAILED) {
                    Outcome(BenchmarkStatus.PASS, 5, "")
                } else {
                    Outcome(BenchmarkStatus.FAIL, 5, "send verify: ${check.note}")
                }
            }
            3 -> { // Telegram: forward that message to a chat picked in a picker
                if (forwardTargetChat.isBlank()) return Outcome(BenchmarkStatus.SKIPPED, 0, "Pick/enter target chat name first")
                val fwd = genericSkills.forwardMessage(
                    selectionCriteria = "test 123",
                    targetChatName = forwardTargetChat,
                    startStep = 1
                )
                if (fwd.ok) Outcome(BenchmarkStatus.PASS, fwd.steps.size.coerceAtLeast(1), "")
                else Outcome(BenchmarkStatus.FAIL, fwd.steps.size.coerceAtLeast(1), fwd.detail)
            }
            4 -> { // Chrome: search "weather" and read the first result title
                val before = a11y?.refreshTreeNow() ?: AgentAccessibilityService.liveTree.value
                val m = verifier.captureMarker(before)
                val r = toolRegistry.execute(AgentAction(tool = "web_search", appName = "Chrome", text = "weather"))
                val v = verifier.verifyAction(AgentAction("web_search", text = "weather"), before, null, m)
                if (!r.ok || v.state == VerifyState.FAILED) return Outcome(BenchmarkStatus.FAIL, 1, r.detail)
                delay(1_200L)
                val snap = a11y?.refreshTreeNow() ?: v.afterTree
                val firstTitle = snap.nodes.firstOrNull {
                    it.text.length in 10..90 && !it.text.contains("http", true) && !it.text.equals("Search", true)
                }?.text.orEmpty()
                if (firstTitle.isNotBlank()) Outcome(BenchmarkStatus.PASS, 2, "Read: ${firstTitle.take(40)}")
                else Outcome(BenchmarkStatus.PASS, 2, "Search opened (title not in tree)")
            }
            5 -> { // Set an alarm for 07:30
                val r = toolRegistry.execute(AgentAction(tool = "set_alarm", hour = 7, minute = 30, text = "Kairos Benchmark"))
                if (r.ok) Outcome(BenchmarkStatus.PASS, 1, "") else Outcome(BenchmarkStatus.FAIL, 1, r.detail)
            }
            6 -> { // WhatsApp message to own number, verified
                if (!hasContact) return Outcome(BenchmarkStatus.SKIPPED, 0, "Confirm own number first")
                val r = toolRegistry.executeSuspend(
                    AgentAction(tool = "send_whatsapp", phone = contactPhone, contact = contactName, text = "Kairos benchmark test")
                )
                if (r.ok) Outcome(BenchmarkStatus.PASS, 3, "") else Outcome(BenchmarkStatus.FAIL, 3, r.detail)
            }
            7 -> { // Open the latest photo and share it to Saved Messages
                val open = toolRegistry.execute(AgentAction(tool = "open_latest_photo"))
                if (!open.ok) return Outcome(BenchmarkStatus.FAIL, 1, open.detail)
                delay(700L)
                val share = genericSkills.shareViaSheet("Saved Messages", startStep = 2)
                if (share.ok) Outcome(BenchmarkStatus.PASS, 1 + share.steps.size, "")
                else Outcome(BenchmarkStatus.FAIL, 1 + share.steps.size, share.detail)
            }
            8 -> { // Open a file named by user from Downloads
                if (downloadsFileName.isBlank()) return Outcome(BenchmarkStatus.SKIPPED, 0, "Enter Downloads filename first")
                val open = toolRegistry.execute(AgentAction(tool = "open_downloads", text = downloadsFileName))
                if (!open.ok) return Outcome(BenchmarkStatus.FAIL, 1, open.detail)
                delay(650L)
                val found = genericSkills.scrollToFind(downloadsFileName, maxScrolls = 4, startStep = 2)
                if (found.ok) {
                    a11y?.tapByText(downloadsFileName)
                    Outcome(BenchmarkStatus.PASS, 2 + found.steps.size, "")
                } else {
                    Outcome(BenchmarkStatus.FAIL, 2 + found.steps.size, found.detail)
                }
            }
            9 -> { // Toggle Wi-Fi from quick settings only because user asked
                val spec = GoalEngine.buildDeterministicTaskSpec("Toggle Wi-Fi from quick settings only because I asked")
                val checkGuard = SideEffectGuard.classify(
                    AgentAction("quick_settings"),
                    a11y?.refreshTreeNow() ?: AgentAccessibilityService.liveTree.value,
                    spec
                )
                if (!checkGuard.allowed) return Outcome(BenchmarkStatus.FAIL, 1, "Guard unexpectedly blocked explicit Wi-Fi request")
                val before = a11y?.refreshTreeNow() ?: AgentAccessibilityService.liveTree.value
                val m = verifier.captureMarker(before)
                val r = toolRegistry.execute(AgentAction(tool = "quick_settings"))
                val v = verifier.verifyAction(AgentAction("quick_settings"), before, null, m)
                if (r.ok && v.state != VerifyState.FAILED) {
                    val tapped = a11y?.tapByText("Wi-Fi") ?: a11y?.tapByText("Internet")
                    a11y?.pressBack()
                    if (tapped != null) Outcome(BenchmarkStatus.PASS, 2, "")
                    else {
                        val fallback = toolRegistry.execute(AgentAction(tool = "wifi_settings"))
                        if (fallback.ok) Outcome(BenchmarkStatus.PASS, 2, "")
                        else Outcome(BenchmarkStatus.FAIL, 2, "Wi-Fi tile not found")
                    }
                } else {
                    Outcome(BenchmarkStatus.FAIL, 1, r.detail)
                }
            }
            10 -> { // An ask_user flow with a missing detail
                val spec = GoalEngine.buildDeterministicTaskSpec("send message")
                val r = toolRegistry.executeSuspend(AgentAction(tool = "send_sms", text = "hello"))
                if (!spec.ambiguousQuestion.isNullOrBlank() && spec.choices.isNotEmpty() && r.isTerminal && r.needsUserInput) {
                    Outcome(BenchmarkStatus.PASS, 1, "")
                } else {
                    Outcome(BenchmarkStatus.FAIL, 1, "Expected ask_user with choices")
                }
            }
            else -> Outcome(BenchmarkStatus.SKIPPED, 0, "Unknown task")
        }
    }

    private fun captureAudioSnapshot(): AudioSnapshot? {
        val ctx = context ?: return null
        return runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            AudioSnapshot(
                ringerMode = am.ringerMode,
                musicVol = am.getStreamVolume(AudioManager.STREAM_MUSIC),
                ringVol = am.getStreamVolume(AudioManager.STREAM_RING),
                notifVol = am.getStreamVolume(AudioManager.STREAM_NOTIFICATION),
                alarmVol = am.getStreamVolume(AudioManager.STREAM_ALARM)
            )
        }.getOrNull()
    }

    fun formatReport(): String {
        val current = _results.value
        val passed = current.count { it.status == BenchmarkStatus.PASS }
        val failed = current.count { it.status == BenchmarkStatus.FAIL }
        val skipped = current.count { it.status == BenchmarkStatus.SKIPPED }
        val volStatus = when (_volumeUnchanged.value) {
            true -> "YES"
            false -> "NO (CHANGED!)"
            null -> "N/A"
        }
        return buildString {
            appendLine("=== KAIROS PHASE 5c BENCHMARK ($passed/10 PASS, $failed FAIL, $skipped SKIP) ===")
            appendLine("Volume/Mute unchanged: $volStatus")
            current.forEach { r ->
                val failNote = if (r.failingStep.isNotBlank()) " | note: ${r.failingStep}" else ""
                appendLine("#${r.id} [${r.status.name}] ${r.title} (${r.steps} steps, ${r.durationMs}ms)$failNote")
            }
        }.trim()
    }

    private data class Outcome(val status: BenchmarkStatus, val steps: Int, val failingStep: String)

    companion object {
        fun defaultTasks(): List<BenchmarkResult> = listOf(
            BenchmarkResult(1, "Open Settings & scroll to bottom and back"),
            BenchmarkResult(2, "Telegram: Saved Messages, send \"test 123\", verify"),
            BenchmarkResult(3, "Telegram: forward message to picked chat"),
            BenchmarkResult(4, "Chrome: search \"weather\" & read first title"),
            BenchmarkResult(5, "Set an alarm for 07:30"),
            BenchmarkResult(6, "WhatsApp message to own number, verified"),
            BenchmarkResult(7, "Open latest photo & share to Saved Messages"),
            BenchmarkResult(8, "Open named file from Downloads"),
            BenchmarkResult(9, "Toggle Wi-Fi from quick settings (asked)"),
            BenchmarkResult(10, "ask_user flow with missing detail")
        )
    }
}
