package com.kairos.agent.teach

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.kairos.agent.brain.TaskTraceRecord
import com.kairos.agent.brain.TraceStep
import com.kairos.agent.brain.VerifyState
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.DebugLog
import org.json.JSONObject
import java.io.File
import java.util.Locale

data class TraceExportStats(
    val totalTraces: Int,
    val keptTraces: Int,
    val exportedSteps: Int,
    val droppedTraces: Int,
    val droppedSteps: Int
)

data class TraceExportResult(
    val jsonl: String,
    val stats: TraceExportStats,
    val outputFile: File? = null,
    val savedPath: String = ""
)

/**
 * Exports clean, successful, strictly in-app traces as JSONL for training
 * `training/train_kairos_teach_router.py`.
 *
 * Strips:
 * - Any trace whose status is not `"PASSED"` (or `"done"`).
 * - Any failed/unverified step (`!toolOk` or `verifyState == VerifyState.FAILED`).
 * - Any step from blocked MIUI/system cleaner apps (`com.miui.securitycenter`, etc.).
 * - Any step from launcher, IME, SystemUI, or permission controller noise.
 * - Any off-task drift into Telegram, Google Search, or unrelated apps outside `targetPackage`.
 * - Password-bearing lines (scrubbed before write).
 */
object TraceJsonlExporter {

    private val allowedSuccessStatuses = setOf("passed", "done", "ok", "success")

    private val blockingActionKeywords = listOf(
        "update contacts?",
        "sync contacts",
        "miui security",
        "cleaner"
    )

    fun exportFilteredJsonl(
        traces: List<TaskTraceRecord>,
        ownPackageName: String = "com.kairos.mggzbg",
        requiredTargetPackage: String? = null
    ): TraceExportResult {
        val sb = StringBuilder()
        var keptTraces = 0
        var droppedTraces = 0
        var exportedSteps = 0
        var droppedSteps = 0

        for (trace in traces) {
            if (trace.status.trim().lowercase(Locale.US) !in allowedSuccessStatuses) {
                droppedTraces++
                droppedSteps += trace.steps.size
                continue
            }

            val resolvedTarget = normalizePkg(requiredTargetPackage).ifBlank {
                inferTargetPackage(trace)
            }
            if (resolvedTarget.isNotBlank() && isForbiddenPackage(resolvedTarget, ownPackageName)) {
                droppedTraces++
                droppedSteps += trace.steps.size
                continue
            }

            val explicitAllowed = trace.allowedPackages
                .map { normalizePkg(it) }
                .filter { it.isNotBlank() && !isForbiddenPackage(it, ownPackageName) }
                .toSet()

            var keptInThisTrace = 0
            for (step in trace.steps) {
                val stepPkg = normalizePkg(step.packageName).ifBlank {
                    extractPackageFromStep(step)
                }
                if (!isStepCleanAndInApp(step, stepPkg, resolvedTarget, ownPackageName, explicitAllowed)) {
                    droppedSteps++
                    continue
                }
                val actionObj = parseActionJsonSafe(step.actionJson)
                val actionType = normalizeActionType(
                    actionObj?.optClean("actionType")
                        ?.ifBlank { actionObj.optClean("tool") }
                        ?.ifBlank { step.actionSignature.substringBefore(" ") }
                        .orEmpty()
                )
                val targetText = actionObj?.optClean("targetText")
                    ?.ifBlank { actionObj.optClean("text") }
                    .orEmpty()
                val contentDesc = actionObj?.optClean("contentDesc")
                    ?.ifBlank { actionObj.optClean("desc") }
                    .orEmpty()
                val resourceId = actionObj?.optClean("resourceId")
                    ?.ifBlank { actionObj.optClean("viewId") }
                    .orEmpty()
                val outcome = step.outcome.ifBlank {
                    if (step.toolOk && step.verifyState != VerifyState.FAILED) "ok" else "failed"
                }
                val gateState = step.gateState.ifBlank { GateState.NONE.wireName }
                val qualityReason = step.qualityReason

                val lineObj = JSONObject()
                    .put("trace_id", trace.id)
                    .put("goal", trace.goal)
                    .put("target_package", resolvedTarget)
                    .put("package_name", stepPkg)
                    .put("step_number", step.stepNumber)
                    .put("action_type", actionType)
                    .put("target_text", targetText)
                    .put("content_desc", contentDesc)
                    .put("resource_id", resourceId)
                    .put("thought", step.thought)
                    .put("tree_excerpt", step.treeExcerpt.take(360))
                    .put("model_used", step.modelUsed)
                    .put("verify_state", step.verifyState.name)
                    .put("outcome", outcome)
                    .put("gate_state", gateState)
                    .put("quality_reason", qualityReason)
                    .put("latency_ms", step.latencyMs)
                    .put("status", trace.status)

                sb.append(lineObj.toString()).append('\n')
                keptInThisTrace++
                exportedSteps++
            }

            if (keptInThisTrace > 0) keptTraces++ else droppedTraces++
        }

        return TraceExportResult(
            jsonl = sb.toString(),
            stats = TraceExportStats(
                totalTraces = traces.size,
                keptTraces = keptTraces,
                exportedSteps = exportedSteps,
                droppedTraces = droppedTraces,
                droppedSteps = droppedSteps
            )
        )
    }

    /**
     * Writes filtered JSONL to `Downloads/Kairos/kairos_traces_<timestamp>.jsonl` via
     * `MediaStore.Downloads` on API 29+ (falling back to `filesDir/exports/` on older APIs
     * or if MediaStore insertion fails).
     */
    fun exportToFile(
        context: Context,
        traces: List<TaskTraceRecord>,
        requiredTargetPackage: String? = null
    ): TraceExportResult {
        val result = exportFilteredJsonl(
            traces = traces,
            ownPackageName = context.packageName,
            requiredTargetPackage = requiredTargetPackage
        )
        val fileName = "kairos_traces_${System.currentTimeMillis()}.jsonl"
        val relativeDir = "${Environment.DIRECTORY_DOWNLOADS}/Kairos"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val savedViaMediaStore = runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/x-ndjson")
                    put(MediaStore.Downloads.RELATIVE_PATH, relativeDir)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return@runCatching null
                val wrote = resolver.openOutputStream(uri)?.use { out ->
                    out.write(result.jsonl.toByteArray(Charsets.UTF_8))
                    out.flush()
                    true
                } ?: false
                if (!wrote) {
                    runCatching { resolver.delete(uri, null, null) }
                    return@runCatching null
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                "Downloads/Kairos/$fileName"
            }.getOrNull()

            if (savedViaMediaStore != null) {
                DebugLog.info(
                    "TraceExport",
                    "Exported ${result.stats.exportedSteps} clean step(s) from ${result.stats.keptTraces}/${result.stats.totalTraces} trace(s) " +
                        "(dropped ${result.stats.droppedSteps} step(s)) -> $savedViaMediaStore"
                )
                return result.copy(savedPath = savedViaMediaStore)
            }
        }

        val dir = File(context.filesDir, "exports").apply { mkdirs() }
        val file = File(dir, fileName)
        file.writeText(result.jsonl, Charsets.UTF_8)
        val fallbackPath = file.absolutePath
        DebugLog.info(
            "TraceExport",
            "Exported ${result.stats.exportedSteps} clean step(s) from ${result.stats.keptTraces}/${result.stats.totalTraces} trace(s) " +
                "(dropped ${result.stats.droppedSteps} step(s)) -> $fallbackPath"
        )
        return result.copy(outputFile = file, savedPath = fallbackPath)
    }

    /** Converts a completed Teach skill replay run into a [TaskTraceRecord] ready for JSONL export. */
    fun fromSkillRun(
        payload: TeachSkillPayload,
        report: SkillRunReport,
        stepPackages: Map<Int, String> = emptyMap()
    ): TaskTraceRecord {
        val targetPkg = normalizePkg(payload.primaryPackage).takeUnless { it == "global" }.orEmpty()
        val mappedSteps = report.steps.mapNotNull { st ->
            val teachStep = payload.steps.getOrNull(st.stepIndex - 1)
            val pkg = normalizePkg(stepPackages[st.stepIndex].orEmpty())
                .ifBlank { normalizePkg(teachStep?.packageName.orEmpty()) }
                .ifBlank { targetPkg }
            val ok = st.status == "ok" || st.status == "repaired"
            val json = JSONObject()
                .put("tool", teachStep?.actionType ?: "tap")
                .put("actionType", teachStep?.actionType ?: "tap")
                .put("packageName", pkg)
                .put("targetText", if (teachStep?.isPassword == true) "" else teachStep?.targetText.orEmpty())
                .put("contentDesc", if (teachStep?.isPassword == true) "" else teachStep?.contentDesc.orEmpty())
                .put("resourceId", teachStep?.resourceId.orEmpty())
                .toString()
            TraceStep(
                stepNumber = st.stepIndex,
                thought = "teach:${payload.skillName}",
                actionJson = json,
                actionSignature = st.label,
                toolOk = ok,
                toolDetail = st.reason,
                verifyState = when {
                    ok -> VerifyState.VERIFIED
                    st.status == "uncertain" -> VerifyState.UNVERIFIED
                    else -> VerifyState.FAILED
                },
                verifyNote = st.status,
                treeExcerpt = "pkg=$pkg ${st.label}",
                latencyMs = teachStep?.avgSettleMs ?: 0L,
                modelUsed = "teach_local",
                packageName = pkg,
                outcome = st.status
            )
        }
        return TaskTraceRecord(
            goal = payload.skillName,
            durationMs = report.durationMs,
            status = if (report.status == "done") "PASSED" else report.status.uppercase(Locale.US),
            modelSummary = "teach_local",
            targetPackage = targetPkg,
            steps = mappedSteps
        )
    }

    internal fun isStepCleanAndInApp(
        step: TraceStep,
        stepPkg: String,
        targetPkg: String,
        ownPackageName: String,
        explicitAllowedPackages: Set<String> = emptySet()
    ): Boolean {
        if (!step.toolOk) return false
        if (step.verifyState == VerifyState.FAILED) return false
        if (stepPkg.isBlank()) return false
        if (isForbiddenPackage(stepPkg, ownPackageName)) return false

        val isExplicitlyAllowed = stepPkg in explicitAllowedPackages

        // Reject off-task drift into Google Search, Telegram, Play Store, etc. unless explicitly targeted.
        if (stepPkg in AgentConfig.TEACH_DRIFT_PACKAGES && stepPkg != targetPkg && !isExplicitlyAllowed) {
            return false
        }

        // Strict target-package scoping when a target app is known (multi-app skills list explicitAllowedPackages).
        if (targetPkg.isNotBlank() && targetPkg != "global" && stepPkg != targetPkg && !isExplicitlyAllowed) {
            return false
        }

        // Strip raw blocking dialog or password leakage steps.
        val combined = "${step.actionSignature} ${step.treeExcerpt}".lowercase(Locale.US)
        if (blockingActionKeywords.any { it in combined }) return false
        if ("password" in step.actionSignature.lowercase(Locale.US)) return false
        return true
    }

    private fun isForbiddenPackage(pkg: String, ownPackageName: String): Boolean {
        if (pkg.isBlank()) return true
        if (TeachReplayer.isBlockedPackage(pkg)) return true
        if (TeachReplayer.isTransientSystemPackage(pkg)) return true
        if (StepNormalizer.isNoisePackage(pkg, ownPackageName = ownPackageName)) return true
        return false
    }

    private fun inferTargetPackage(trace: TaskTraceRecord): String {
        val explicit = normalizePkg(trace.targetPackage)
        if (explicit.isNotBlank() && explicit != "global") return explicit
        val pkgCounts = linkedMapOf<String, Int>()
        for (step in trace.steps) {
            val p = normalizePkg(step.packageName).ifBlank { extractPackageFromStep(step) }
            if (p.isNotBlank() && !TeachReplayer.isBlockedPackage(p) && !TeachReplayer.isTransientSystemPackage(p)) {
                pkgCounts[p] = (pkgCounts[p] ?: 0) + 1
            }
        }
        return pkgCounts.maxByOrNull { it.value }?.key.orEmpty()
    }

    private fun extractPackageFromStep(step: TraceStep): String {
        val parsed = parseActionJsonSafe(step.actionJson)
        val fromJson = parsed?.optClean("packageName")
            ?.ifBlank { parsed.optClean("pkg") }
            ?.ifBlank { parsed.optClean("package") }
            .orEmpty()
        if (fromJson.isNotBlank()) return normalizePkg(fromJson)

        val pkgRegex = Regex("""(?:pkg|package|packageName)\s*[=:]\s*["']?([a-zA-Z0-9._]+)""")
        val fromTree = pkgRegex.find(step.treeExcerpt)?.groupValues?.getOrNull(1).orEmpty()
        if (fromTree.isNotBlank()) return normalizePkg(fromTree)

        return ""
    }

    private fun normalizeActionType(raw: String): String = when (raw.trim().lowercase(Locale.US)) {
        "tap", "click", "long_press" -> "tap"
        "type", "input_text", "input", "set_text" -> "input_text"
        "scroll", "swipe" -> "scroll"
        "back", "press_back" -> "back"
        "wait", "wait_for" -> "wait"
        "open_app", "launch" -> "open_app"
        "copy_text", "copy" -> "copy_text"
        "paste_into", "paste" -> "paste_into"
        "dismiss_dialog" -> "dismiss_dialog"
        else -> "tap"
    }

    private fun normalizePkg(raw: String?): String = raw?.trim()?.lowercase(Locale.US).orEmpty()

    private fun parseActionJsonSafe(raw: String): JSONObject? = runCatching {
        val trimmed = raw.trim()
        if (trimmed.startsWith("{")) JSONObject(trimmed) else null
    }.getOrNull()

    private fun JSONObject.optClean(key: String): String {
        if (!has(key) || isNull(key)) return ""
        return optString(key, "").trim().takeUnless { it.equals("null", ignoreCase = true) }.orEmpty()
    }
}
