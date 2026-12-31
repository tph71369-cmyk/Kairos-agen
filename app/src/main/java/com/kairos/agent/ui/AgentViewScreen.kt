package com.kairos.agent.ui

import android.app.Activity
import android.content.Context
import android.media.projection.MediaProjectionManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccessibilityNew
import androidx.compose.material.icons.outlined.Cast
import androidx.compose.material.icons.outlined.CastConnected
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.HelpOutline
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MonitorHeart
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.kairos.agent.brain.BenchmarkRunner
import com.kairos.agent.brain.CompletionOutcome
import com.kairos.agent.brain.Planner
import com.kairos.agent.brain.StepStatus
import com.kairos.agent.brain.SubgoalStatus
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.device.LiveScreenStream
import com.kairos.agent.device.OverlayController
import com.kairos.agent.device.SetOfMarks
import com.kairos.agent.service.AgentForegroundService
import com.kairos.agent.ui.components.BenchmarkPanel
import com.kairos.agent.ui.components.EmptyStatePanel
import com.kairos.agent.ui.components.HudCard
import com.kairos.agent.ui.components.KeyValueRow
import com.kairos.agent.ui.components.SectionHeader
import com.kairos.agent.ui.components.TaskTracePanel
import com.kairos.agent.ui.components.ToolTag
import com.kairos.agent.ui.theme.StateActingAmber
import com.kairos.agent.ui.theme.StateLimitedCoral
import com.kairos.agent.ui.theme.StateListeningGreen

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AgentViewScreen(
    liveStream: LiveScreenStream,
    overlayController: OverlayController,
    planner: Planner,
    benchmarkRunner: BenchmarkRunner,
    settings: KairosSettings,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val isLive by liveStream.isLive.collectAsStateWithLifecycle()
    val liveViewLost by liveStream.liveViewLost.collectAsStateWithLifecycle()
    val latestFrame by liveStream.latestFrame.collectAsStateWithLifecycle()
    val lastEvent by liveStream.lastEvent.collectAsStateWithLifecycle()
    val isSecure by liveStream.isSecureWindow.collectAsStateWithLifecycle()
    val framesCaptured by liveStream.framesCaptured.collectAsStateWithLifecycle()
    val framesSent by liveStream.framesSent.collectAsStateWithLifecycle()
    val a11yConnected by AgentAccessibilityService.isConnected.collectAsStateWithLifecycle()
    val a11yShotHealthy by AgentAccessibilityService.screenshotHealthy.collectAsStateWithLifecycle()
    val a11yShotStatus by AgentAccessibilityService.lastScreenshotStatus.collectAsStateWithLifecycle()
    val liveTree by AgentAccessibilityService.liveTree.collectAsStateWithLifecycle()
    val bubbleShowing by overlayController.isShowing.collectAsStateWithLifecycle()
    val plannerRunning by planner.isRunning.collectAsStateWithLifecycle()
    val plannerSteps by planner.steps.collectAsStateWithLifecycle()
    val plannerStatus by planner.statusMessage.collectAsStateWithLifecycle()
    val highlightId by planner.targetMarkId.collectAsStateWithLifecycle()
    val taskSpec by planner.taskSpec.collectAsStateWithLifecycle()
    val progressState by planner.progressState.collectAsStateWithLifecycle()
    val stuckBanner by planner.stuckBanner.collectAsStateWithLifecycle()
    val stuckAfterOpenApp by planner.stuckAfterOpenApp.collectAsStateWithLifecycle()
    val completionReport by planner.completionReport.collectAsStateWithLifecycle()
    val pendingChoices by planner.pendingAskChoices.collectAsStateWithLifecycle()
    val activePlannerModel by planner.activePlannerModel.collectAsStateWithLifecycle()
    val fallbackBanner by planner.fallbackBanner.collectAsStateWithLifecycle()
    val traces by planner.traceStore.traces.collectAsStateWithLifecycle()

    var selectedTab by remember { mutableIntStateOf(0) } // 0=Live & Planner, 1=Task Trace, 2=Benchmark
    var goalDraft by remember { mutableStateOf("") }
    var showMarks by remember { mutableStateOf(true) }
    var expandTree by remember { mutableStateOf(false) }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            liveStream.clearLiveViewLost()
            AgentForegroundService.startProjection(context, result.resultCode, data)
        }
    }

    fun requestLiveView() {
        val pm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(pm.createScreenCaptureIntent())
    }

    val ramMb = remember(framesCaptured) {
        val rt = Runtime.getRuntime()
        ((rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)).toInt()
    }

    val displayBitmap = remember(latestFrame, showMarks, liveTree.updatedAtMs, highlightId) {
        val src = latestFrame
        if (src == null || src.isRecycled) null
        else if (showMarks && liveTree.nodes.isNotEmpty() && !isSecure) {
            SetOfMarks.renderMarkedBitmap(
                source = src,
                nodes = liveTree.nodes,
                screenWidthPx = liveStream.screenWidthPx,
                screenHeightPx = liveStream.screenHeightPx,
                maxLongSide = 960,
                highlightId = highlightId
            )
        } else {
            src
        }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .widthIn(max = 820.dp)
            .padding(horizontal = 16.dp),
        contentPadding = PaddingValues(top = 12.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.nav_agent),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (activePlannerModel.isNotBlank()) {
                        ToolTag(
                            text = activePlannerModel,
                            accent = if (fallbackBanner != null) StateActingAmber else MaterialTheme.colorScheme.secondary
                        )
                    }
                    ToolTag(
                        text = if (isLive) "MIRROR ON" else "A11Y-FIRST",
                        accent = if (isLive) StateListeningGreen else MaterialTheme.colorScheme.primary
                    )
                    if (isSecure) {
                        ToolTag(text = "SECURE", accent = StateActingAmber)
                    }
                }
            }
        }

        // Phase 6d: Stuck after opening <app>: Continue / Cancel
        stuckAfterOpenApp?.let { appName ->
            item(key = "stuck_after_open_card") {
                HudCard(borderColor = StateActingAmber.copy(alpha = 0.75f)) {
                    Text(
                        text = "Stuck after opening $appName",
                        style = MaterialTheme.typography.titleSmall,
                        color = StateActingAmber
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "No action returned within 8s after opening $appName. Continue with a fresh planner attempt or cancel.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                val resumeGoal = planner.activeGoal.value
                                planner.dismissStuckAfterOpenApp()
                                if (resumeGoal.isNotBlank()) {
                                    planner.startTask(resumeGoal, settings)
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("stuck_continue_button")
                        ) {
                            Text("Continue")
                        }
                        OutlinedButton(
                            onClick = {
                                planner.dismissStuckAfterOpenApp()
                                planner.stop()
                            },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("stuck_cancel_button")
                        ) {
                            Text("Cancel")
                        }
                    }
                }
            }
        }

        // Phase 5d Planner fallback warning banner
        fallbackBanner?.let { banner ->
            item(key = "planner_fallback_banner") {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = StateActingAmber.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, StateActingAmber.copy(alpha = 0.65f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("agent_planner_fallback_banner")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = StateActingAmber)
                        Text(
                            text = banner,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }

        // One-tap MediaProjection recovery banner
        if (liveViewLost && !isLive) {
            item(key = "live_lost_banner") {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = StateActingAmber.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, StateActingAmber.copy(alpha = 0.65f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { requestLiveView() }
                        .testTag("live_view_lost_banner")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = StateActingAmber)
                        Text(
                            text = "Live view lost — tap to restore",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        ToolTag(text = "RESTORE", accent = StateActingAmber)
                    }
                }
            }
        }

        // Section tabs: Live & Planner | Task Trace | Benchmark
        item(key = "tabs") {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf("Live & Planner", "Task Trace (${traces.size})", "Benchmark").forEachIndexed { idx, label ->
                    FilterChip(
                        selected = selectedTab == idx,
                        onClick = { selectedTab = idx },
                        label = { Text(label) },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("agent_tab_$idx")
                    )
                }
            }
        }

        when (selectedTab) {
            1 -> {
                item(key = "trace_panel") {
                    TaskTracePanel(traces = traces, traceStore = planner.traceStore)
                }
            }
            2 -> {
                item(key = "benchmark_panel") {
                    BenchmarkPanel(benchmarkRunner = benchmarkRunner)
                }
            }
            else -> {
                // Live Mirror Preview Card
                item(key = "mirror") {
                    HudCard(
                        borderColor = if (isLive) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                        else MaterialTheme.colorScheme.outlineVariant
                    ) {
                        SectionHeader(
                            title = "Live Screen Mirror (optional)",
                            trailing = "cap:$framesCaptured · sent:$framesSent"
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Agent screenshots use Accessibility API 30+ automatically. Start Live View only for the human-visible mirror.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(10.dp))

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(16f / 10f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(MaterialTheme.colorScheme.background),
                            contentAlignment = Alignment.Center
                        ) {
                            if (displayBitmap != null && !displayBitmap.isRecycled) {
                                Image(
                                    bitmap = displayBitmap.asImageBitmap(),
                                    contentDescription = "Live tablet screen mirror",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize()
                                )
                            } else if (isSecure) {
                                EmptyStatePanel(
                                    icon = Icons.Outlined.Lock,
                                    title = "Secure Window Detected",
                                    body = "Agent continues with Accessibility tree only."
                                )
                            } else {
                                EmptyStatePanel(
                                    icon = Icons.Outlined.MonitorHeart,
                                    title = "Mirror Standby",
                                    body = "Tasks and demo verification work without Live View."
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            if (!isLive) {
                                Button(
                                    onClick = { requestLiveView() },
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag("start_live_view_button")
                                ) {
                                    Icon(Icons.Outlined.Cast, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Start Live View")
                                }
                            } else {
                                Button(
                                    onClick = { AgentForegroundService.stopProjection(context) },
                                    colors = ButtonDefaults.buttonColors(containerColor = StateLimitedCoral),
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag("stop_live_view_button")
                                ) {
                                    Icon(Icons.Outlined.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Stop Mirror")
                                }
                            }

                            OutlinedButton(
                                onClick = {
                                    if (bubbleShowing) overlayController.hide()
                                    else if (Settings.canDrawOverlays(context)) {
                                        overlayController.show(if (isLive) "Live mirror · ${lastEvent.name}" else "Agent ready")
                                    }
                                },
                                enabled = Settings.canDrawOverlays(context),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("toggle_overlay_button")
                            ) {
                                Icon(
                                    imageVector = if (bubbleShowing) Icons.Outlined.CastConnected else Icons.Outlined.Layers,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(if (bubbleShowing) "Hide Bubble" else "Overlay Bubble")
                            }
                        }

                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Show Set-of-Marks boxes",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Switch(checked = showMarks, onCheckedChange = { showMarks = it })
                        }
                    }
                }

                // Autonomous Planner Task Runner + Live Steps
                item(key = "planner") {
                    HudCard(
                        borderColor = if (plannerRunning) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                        else MaterialTheme.colorScheme.outlineVariant
                    ) {
                        SectionHeader(
                            title = "Autonomous Planner (${settings.effectiveGeminiPlannerModel()})",
                            trailing = if (plannerRunning) "RUNNING" else "${plannerSteps.size} steps"
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = plannerStatus,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = goalDraft,
                                onValueChange = { goalDraft = it },
                                placeholder = { Text("e.g. send hi to Amma on WhatsApp") },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("planner_goal_input")
                            )
                            if (plannerRunning) {
                                Button(
                                    onClick = { planner.stop() },
                                    colors = ButtonDefaults.buttonColors(containerColor = StateLimitedCoral),
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) {
                                    Icon(Icons.Outlined.Stop, contentDescription = "Stop task")
                                }
                            } else {
                                Button(
                                    enabled = goalDraft.isNotBlank(),
                                    onClick = {
                                        planner.startTask(goalDraft, settings)
                                        goalDraft = ""
                                    },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("planner_run_button")
                                ) {
                                    Icon(Icons.Outlined.PlayArrow, contentDescription = "Run task")
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            enabled = !plannerRunning,
                            onClick = { planner.runDemoTask() },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("planner_demo_task_button")
                        ) {
                            Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Run demo task (Settings → scroll → back)")
                        }
                        if (plannerSteps.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(10.dp))
                            plannerSteps.takeLast(8).forEach { step ->
                                val (icon, color) = when (step.status) {
                                    StepStatus.OK -> Icons.Outlined.CheckCircle to StateListeningGreen
                                    StepStatus.UNVERIFIED -> Icons.Outlined.HelpOutline to StateActingAmber
                                    StepStatus.RETRY -> Icons.Outlined.Refresh to StateActingAmber
                                    StepStatus.ASK_USER -> Icons.Outlined.HelpOutline to MaterialTheme.colorScheme.primary
                                    StepStatus.FAILED -> Icons.Outlined.ErrorOutline to StateLimitedCoral
                                    StepStatus.BLOCKED -> Icons.Outlined.WarningAmber to StateLimitedCoral
                                    StepStatus.RUNNING -> Icons.Outlined.PlayArrow to MaterialTheme.colorScheme.primary
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "#${step.number} ${step.action.tool}${step.action.id?.let { " [$it]" }.orEmpty()}${if (step.usedVision) " ·V" else ""} — ${step.detail}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }
                    }
                }

                // Phase 5c Stuck Banner
                stuckBanner?.let { banner ->
                    item(key = "stuck_banner") {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = StateActingAmber.copy(alpha = 0.16f),
                            border = BorderStroke(1.dp, StateActingAmber.copy(alpha = 0.7f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("planner_stuck_banner")
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = StateActingAmber)
                                Text(
                                    text = banner,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f)
                                )
                                ToolTag(text = "STALL", accent = StateActingAmber)
                            }
                        }
                    }
                }

                // Phase 5c Live TaskSpec + Subgoals + Budget Counter
                taskSpec?.let { spec ->
                    item(key = "task_spec") {
                        val ps = progressState
                        val totalSteps = ps?.stepsUsedTotal ?: 0
                        val activeSgSteps = ps?.currentSubgoal?.stepsUsed ?: 0
                        HudCard(borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)) {
                            SectionHeader(
                                title = "TaskSpec Plan",
                                trailing = "steps $totalSteps/${spec.maxSteps} · sg $activeSgSteps/${AgentConfig.MAX_SUBGOAL_STEPS}"
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = spec.goal,
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            if (spec.selectionCriteria.isNotBlank()) {
                                Text(
                                    text = "Selection rule: ${spec.selectionCriteria}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            (ps?.spec?.subgoals ?: spec.subgoals).forEach { sg ->
                                val (sgIcon, sgTint) = when (sg.status) {
                                    SubgoalStatus.DONE -> Icons.Outlined.CheckCircle to StateListeningGreen
                                    SubgoalStatus.ACTIVE -> Icons.Outlined.PlayArrow to MaterialTheme.colorScheme.primary
                                    SubgoalStatus.BLOCKED -> Icons.Outlined.ErrorOutline to StateLimitedCoral
                                    SubgoalStatus.SKIPPED -> Icons.Outlined.HelpOutline to MaterialTheme.colorScheme.onSurfaceVariant
                                    SubgoalStatus.PENDING -> Icons.Outlined.HelpOutline to MaterialTheme.colorScheme.onSurfaceVariant
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 3.dp),
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(sgIcon, contentDescription = null, tint = sgTint, modifier = Modifier.size(16.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "${sg.id} [${sg.status.name}] ${sg.description}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Text(
                                            text = if (sg.evidence.isNotBlank()) "Evidence: ${sg.evidence}" else "Criterion: ${sg.successCriterion}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                            if (pendingChoices.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(8.dp))
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    pendingChoices.forEachIndexed { idx, choice ->
                                        OutlinedButton(
                                            onClick = {
                                                planner.clearPendingAsk()
                                                if (choice.contains("Stop", ignoreCase = true)) {
                                                    planner.stop()
                                                } else {
                                                    planner.startTask(choice, settings)
                                                }
                                            },
                                            modifier = Modifier
                                                .heightIn(min = 48.dp)
                                                .testTag("planner_choice_$idx")
                                        ) {
                                            Text(choice, maxLines = 2)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Phase 5c Completion Report with Undo & Save as Skill
                completionReport?.let { report ->
                    item(key = "completion_report") {
                        val accent = when (report.outcome) {
                            CompletionOutcome.DONE -> StateListeningGreen
                            CompletionOutcome.PARTLY_DONE -> StateActingAmber
                            CompletionOutcome.ASK_USER -> MaterialTheme.colorScheme.primary
                            CompletionOutcome.STOPPED, CompletionOutcome.FAILED -> StateLimitedCoral
                        }
                        HudCard(borderColor = accent.copy(alpha = 0.55f)) {
                            SectionHeader(
                                title = "Completion Report",
                                trailing = report.outcome.label.uppercase()
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = report.displaySummary,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            if (report.undoRecords.isNotEmpty() || report.offerSaveSkill) {
                                Spacer(modifier = Modifier.height(10.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (report.undoRecords.isNotEmpty()) {
                                        OutlinedButton(
                                            onClick = { planner.undoLastChanges() },
                                            modifier = Modifier
                                                .heightIn(min = 48.dp)
                                                .testTag("planner_undo_changes_button")
                                        ) {
                                            Text("Undo changes (${report.undoRecords.size})")
                                        }
                                    }
                                    if (report.offerSaveSkill) {
                                        Button(
                                            onClick = { planner.saveCurrentAsSkill() },
                                            modifier = Modifier
                                                .heightIn(min = 48.dp)
                                                .testTag("planner_save_skill_button")
                                        ) {
                                            Text("Save as Skill")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Telemetry & RAM Budget Card
                item(key = "telemetry") {
                    HudCard {
                        SectionHeader(title = "Perception Telemetry")
                        Spacer(modifier = Modifier.height(8.dp))
                        KeyValueRow(
                            "Accessibility Service",
                            if (a11yConnected) "Connected (${liveTree.nodes.size} nodes)" else "Not enabled",
                            if (a11yConnected) StateListeningGreen else StateActingAmber
                        )
                        KeyValueRow(
                            "A11y Screenshot (API 30+)",
                            a11yShotStatus,
                            if (a11yShotHealthy) StateListeningGreen else StateActingAmber
                        )
                        KeyValueRow("Last Mirror Event", lastEvent.name, MaterialTheme.colorScheme.primary)
                        KeyValueRow("Mirror Frames Cap / Sent", "$framesCaptured / $framesSent")
                        KeyValueRow(
                            "App Heap Usage",
                            "$ramMb MB / ${AgentConfig.APP_RAM_BUDGET_MB} MB budget",
                            if (ramMb < AgentConfig.APP_RAM_BUDGET_MB) StateListeningGreen else StateLimitedCoral
                        )
                        KeyValueRow("Active Package", liveTree.packageName.ifBlank { "—" })
                    }
                }

                // Expandable Live Accessibility Tree
                item(key = "tree") {
                    HudCard {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable { expandTree = !expandTree },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Outlined.AccessibilityNew,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "Live UI Tree (${liveTree.nodes.size} nodes)",
                                    style = MaterialTheme.typography.titleSmall
                                )
                            }
                            Icon(
                                imageVector = if (expandTree) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                contentDescription = null
                            )
                        }
                        AnimatedVisibility(visible = expandTree) {
                            Column(
                                modifier = Modifier.padding(top = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                if (liveTree.nodes.isEmpty()) {
                                    Text(
                                        text = "Enable Kairos Accessibility Service in Readiness to stream the live UI hierarchy.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                } else {
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = MaterialTheme.colorScheme.background,
                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            text = liveTree.toCompactText(40),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.padding(10.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
