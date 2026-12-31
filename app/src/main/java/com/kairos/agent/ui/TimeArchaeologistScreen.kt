package com.kairos.agent.ui

import android.app.DatePickerDialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Insights
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.Timeline
import androidx.compose.material.icons.outlined.TrendingDown
import androidx.compose.material.icons.outlined.TrendingUp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kairos.agent.intelligence.PrivacySentinel
import com.kairos.agent.intelligence.SettingsDestination
import com.kairos.agent.intelligence.UsageStatsDiagnosticSnapshot
import com.kairos.agent.intelligence.UsageStatsQueryStatus
import com.kairos.agent.intelligence.AppUsageAggregate
import com.kairos.agent.intelligence.AppUsageSession
import com.kairos.agent.intelligence.ArchaeologistInsight
import com.kairos.agent.intelligence.DayUsageBucket
import com.kairos.agent.intelligence.HourlyActivityBucket
import com.kairos.agent.intelligence.InsightActionTarget
import com.kairos.agent.intelligence.InsightSeverity
import com.kairos.agent.intelligence.TimeArchaeologist
import com.kairos.agent.intelligence.TimeArchaeologistReport
import com.kairos.agent.intelligence.TimeRangePreset
import com.kairos.agent.intelligence.UsageCategoryEstimate
import com.kairos.agent.ui.components.AetherSurfaceCard
import com.kairos.agent.ui.components.ToolTag
import com.kairos.agent.ui.theme.AetherAccent
import com.kairos.agent.ui.theme.AetherAccentBright
import com.kairos.agent.ui.theme.AetherBgPrimary
import com.kairos.agent.ui.theme.AetherBorder
import com.kairos.agent.ui.theme.AetherError
import com.kairos.agent.ui.theme.AetherOnAccent
import com.kairos.agent.ui.theme.AetherSuccess
import com.kairos.agent.ui.theme.AetherSurfaceElevated
import com.kairos.agent.ui.theme.AetherTextMuted
import com.kairos.agent.ui.theme.AetherTextPrimary
import com.kairos.agent.ui.theme.AetherTextSecondary
import com.kairos.agent.ui.theme.AetherType
import com.kairos.agent.ui.theme.AetherWarning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TimeArchaeologistScreen(
    archaeologist: TimeArchaeologist,
    onBack: () -> Unit,
    onOpenStudyCompanion: () -> Unit,
    onOpenStudyTimer: () -> Unit,
    onOpenAppBlocking: () -> Unit,
    onOpenDailyPlanner: () -> Unit,
    onOpenAnalytics: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var selectedPreset by remember { mutableStateOf(TimeRangePreset.TODAY) }
    var customStartMs by remember { mutableStateOf<Long?>(null) }
    var customEndMs by remember { mutableStateOf<Long?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var refreshTick by remember { mutableIntStateOf(0) }
    var isLoading by remember { mutableStateOf(true) }
    var showUsageGuide by remember { mutableStateOf(false) }
    var showDiagnostics by remember { mutableStateOf(false) }
    var settingsFeedback by remember { mutableStateOf<String?>(null) }
    var rawReport by remember { mutableStateOf<TimeArchaeologistReport?>(null) }
    val diagnostic by archaeologist.lastDiagnostic.collectAsStateWithLifecycle()

    // Re-read Usage Access & activity automatically whenever returning from Android Settings.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(selectedPreset, customStartMs, customEndMs, refreshTick) {
        isLoading = true
        val built = withContext(Dispatchers.IO) {
            archaeologist.buildReport(
                preset = selectedPreset,
                customStartMs = customStartMs,
                customEndMs = customEndMs
            )
        }
        rawReport = built
        isLoading = false
    }

    val displayedReport = remember(rawReport, searchQuery) {
        rawReport?.let { TimeArchaeologist.filterReportByQuery(it, searchQuery) }
    }

    fun openCustomDatePicker() {
        val cal = Calendar.getInstance()
        val initialStart = customStartMs ?: (cal.timeInMillis - 2L * TimeArchaeologist.DAY_MS)
        cal.timeInMillis = initialStart
        DatePickerDialog(
            context,
            { _, startY, startM, startD ->
                val startCal = Calendar.getInstance().apply {
                    set(startY, startM, startD, 0, 0, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                val endInitial = Calendar.getInstance().apply {
                    timeInMillis = customEndMs ?: System.currentTimeMillis()
                }
                DatePickerDialog(
                    context,
                    { _, endY, endM, endD ->
                        val endCal = Calendar.getInstance().apply {
                            set(endY, endM, endD, 23, 59, 59)
                            set(Calendar.MILLISECOND, 999)
                        }
                        customStartMs = startCal.timeInMillis
                        customEndMs = endCal.timeInMillis
                        selectedPreset = TimeRangePreset.CUSTOM
                    },
                    endInitial.get(Calendar.YEAR),
                    endInitial.get(Calendar.MONTH),
                    endInitial.get(Calendar.DAY_OF_MONTH)
                ).apply { setTitle("Select end date") }.show()
            },
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH),
            cal.get(Calendar.DAY_OF_MONTH)
        ).apply { setTitle("Select start date") }.show()
    }

    fun handleInsightAction(target: InsightActionTarget) {
        when (target) {
            InsightActionTarget.STUDY_COMPANION -> onOpenStudyCompanion()
            InsightActionTarget.STUDY_TIMER -> onOpenStudyTimer()
            InsightActionTarget.APP_BLOCKING -> onOpenAppBlocking()
            InsightActionTarget.DAILY_PLANNER -> onOpenDailyPlanner()
            InsightActionTarget.ANALYTICS -> onOpenAnalytics()
            InsightActionTarget.USAGE_ACCESS_SETTINGS -> {
                val res = PrivacySentinel.openSettingsDestinationWithReport(context, SettingsDestination.USAGE_ACCESS)
                settingsFeedback = res.message
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(AetherBgPrimary)
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 860.dp)
                .align(Alignment.TopCenter),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item(key = "ta_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("archaeologist_back_btn")) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back", tint = AetherTextPrimary)
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Time Archaeologist",
                            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = AetherTextPrimary
                        )
                        Text(
                            text = "On-device timeline, patterns & focus estimates",
                            style = MaterialTheme.typography.bodySmall,
                            color = AetherTextSecondary
                        )
                    }
                    IconButton(
                        onClick = { refreshTick++ },
                        modifier = Modifier.testTag("archaeologist_refresh_btn")
                    ) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "Refresh usage data", tint = AetherAccentBright)
                    }
                }
            }

            item(key = "ta_privacy_strip") {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ToolTag(text = "ON-DEVICE ONLY", accent = AetherSuccess)
                    ToolTag(
                        text = if (rawReport?.usageAccessGranted == true) "USAGE ACCESS ON" else "KAIROS DATA ONLY",
                        accent = if (rawReport?.usageAccessGranted == true) AetherAccentBright else AetherWarning
                    )
                    ToolTag(
                        text = "QUERY: ${diagnostic.queryStatus.label.uppercase()}",
                        accent = when (diagnostic.queryStatus) {
                            UsageStatsQueryStatus.AVAILABLE -> AetherSuccess
                            UsageStatsQueryStatus.EMPTY_HISTORY, UsageStatsQueryStatus.NOT_CHECKED -> AetherAccentBright
                            UsageStatsQueryStatus.PERMISSION_DENIED -> AetherWarning
                            else -> AetherError
                        }
                    )
                }
            }

            if (!settingsFeedback.isNullOrBlank()) {
                item(key = "ta_settings_feedback") {
                    AetherSurfaceCard(highlighted = true, contentPadding = 12.dp) {
                        Text(settingsFeedback.orEmpty(), style = MaterialTheme.typography.bodySmall, color = AetherAccentBright)
                    }
                }
            }

            item(key = "ta_diagnostics_card") {
                UsageStatsDiagnosticsCard(
                    diagnostic = diagnostic,
                    expanded = showDiagnostics,
                    onToggle = { showDiagnostics = !showDiagnostics },
                    onOpenSettings = {
                        val res = PrivacySentinel.openSettingsDestinationWithReport(context, SettingsDestination.USAGE_ACCESS)
                        settingsFeedback = res.message
                    }
                )
            }

            if (rawReport?.usageAccessGranted == false) {
                item(key = "ta_usage_access_card") {
                    AetherSurfaceCard(
                        borderColor = AetherWarning.copy(alpha = 0.45f),
                        modifier = Modifier.testTag("archaeologist_usage_access_card")
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.Outlined.Lock, contentDescription = null, tint = AetherWarning, modifier = Modifier.size(20.dp))
                            Text(
                                text = "Optional Usage Access is disabled",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = AetherTextPrimary,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Android requires your explicit permission (PACKAGE_USAGE_STATS) to read device app timelines. " +
                                "Kairos processes history strictly on-device and never uploads it. Without access, this screen shows only available Kairos Study & Distraction Monitor data.",
                            style = MaterialTheme.typography.bodySmall,
                            color = AetherTextSecondary
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    val res = PrivacySentinel.openSettingsDestinationWithReport(context, SettingsDestination.USAGE_ACCESS)
                                    settingsFeedback = res.message
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = AetherAccent, contentColor = AetherOnAccent),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("archaeologist_open_usage_settings_btn")
                            ) {
                                Text("Enable Usage Access")
                            }
                            OutlinedButton(
                                onClick = { showUsageGuide = !showUsageGuide },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("archaeologist_toggle_guide_btn")
                            ) {
                                Text(if (showUsageGuide) "Hide Guide" else "How To")
                            }
                        }
                        AnimatedVisibility(visible = showUsageGuide) {
                            Column(
                                modifier = Modifier.padding(top = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text("1. Tap Enable Usage Access above.", style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
                                Text("2. Select Kairos Agent in Android Usage Access settings.", style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
                                Text("3. Toggle Permit usage access ON (or OFF anytime to disable).", style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
                                Text("4. Return to Kairos — this timeline refreshes automatically.", style = MaterialTheme.typography.bodySmall, color = AetherTextMuted)
                            }
                        }
                    }
                }
            }

            item(key = "ta_range_chips") {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    TimeRangePreset.entries.forEach { preset ->
                        val chipLabel = if (preset == TimeRangePreset.CUSTOM && selectedPreset == TimeRangePreset.CUSTOM) {
                            rawReport?.range?.label ?: "Custom"
                        } else {
                            preset.label
                        }
                        FilterChip(
                            selected = selectedPreset == preset,
                            onClick = {
                                if (preset == TimeRangePreset.CUSTOM) {
                                    openCustomDatePicker()
                                } else {
                                    selectedPreset = preset
                                }
                            },
                            label = { Text(chipLabel, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("archaeologist_range_${preset.name.lowercase(Locale.US)}")
                        )
                    }
                }
            }

            item(key = "ta_search") {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Search apps or packages in history") },
                    leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(Icons.Outlined.Close, contentDescription = "Clear search")
                            }
                        }
                    },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("archaeologist_search_input")
                )
            }

            if (isLoading && rawReport == null) {
                item(key = "ta_loading") {
                    AetherSurfaceCard {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Spacer(modifier = Modifier.height(8.dp))
                        Text("Analyzing local activity records…", style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
                    }
                }
            }

            val report = displayedReport
            if (report != null) {
                item(key = "ta_hero_summary") {
                    AetherSurfaceCard(highlighted = true, cornerRadius = 22.dp) {
                        Text(
                            text = "Recorded Time · ${report.range.label}",
                            style = MaterialTheme.typography.labelLarge,
                            color = AetherTextSecondary
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Bottom,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = TimeArchaeologist.formatDurationHuman(report.totalScreenTimeMs),
                                style = AetherType.TimerDisplay.copy(fontSize = 36.sp),
                                color = AetherTextPrimary
                            )
                            report.comparison?.takeIf { it.previousPeriodMs > 0L }?.let { cmp ->
                                val isDown = cmp.deltaMs <= 0L
                                val tint = if (isDown) AetherSuccess else AetherWarning
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = if (isDown) Icons.Outlined.TrendingDown else Icons.Outlined.TrendingUp,
                                        contentDescription = null,
                                        tint = tint,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(
                                        text = "${if (cmp.deltaMs > 0L) "+" else "-"}${TimeArchaeologist.formatDurationHuman(kotlin.math.abs(cmp.deltaMs))}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = tint
                                    )
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Category Breakdown (Estimates Only)",
                            style = MaterialTheme.typography.labelSmall,
                            color = AetherTextMuted
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            EstimateStatColumn("Focus est.", TimeArchaeologist.formatDurationHuman(report.focusEstimateMs), AetherSuccess, Modifier.weight(1f))
                            EstimateStatColumn("Distraction est.", TimeArchaeologist.formatDurationHuman(report.distractionEstimateMs), AetherWarning, Modifier.weight(1f))
                            EstimateStatColumn("Neutral est.", TimeArchaeologist.formatDurationHuman(report.neutralEstimateMs), AetherAccentBright, Modifier.weight(1f))
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        EstimateStackedBar(
                            focusMs = report.focusEstimateMs,
                            distractionMs = report.distractionEstimateMs,
                            neutralMs = report.neutralEstimateMs,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(10.dp)
                        )
                        if (report.dataSourcesUsed.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(10.dp))
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                report.dataSourcesUsed.forEach { src ->
                                    ToolTag(text = src.label, accent = AetherAccent)
                                }
                            }
                        }
                    }
                }

                item(key = "ta_hourly_chart") {
                    AetherSurfaceCard {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Outlined.Timeline, contentDescription = null, tint = AetherAccentBright, modifier = Modifier.size(18.dp))
                            Text(
                                text = "Hour-by-Hour Activity",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = AetherTextPrimary
                            )
                        }
                        Spacer(modifier = Modifier.height(12.dp))
                        val hasHourly = report.hourlyBuckets.any { it.totalMs > 0L }
                        if (hasHourly) {
                            HourlyActivityChart(
                                buckets = report.hourlyBuckets,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(112.dp)
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                listOf("0h", "6h", "12h", "18h", "23h").forEach { lbl ->
                                    Text(lbl, style = MaterialTheme.typography.labelSmall, color = AetherTextMuted)
                                }
                            }
                        } else {
                            Text(
                                text = "No hourly timestamp data recorded for this range.",
                                style = MaterialTheme.typography.bodySmall,
                                color = AetherTextMuted
                            )
                        }
                    }
                }

                if (report.dayBuckets.size > 1 || report.comparison != null) {
                    item(key = "ta_day_comparison") {
                        DayComparisonCard(days = report.dayBuckets, comparison = report.comparison)
                    }
                }

                item(key = "ta_switch_and_long") {
                    AetherSurfaceCard {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Outlined.SwapHoriz, contentDescription = null, tint = AetherWarning, modifier = Modifier.size(18.dp))
                            Text(
                                text = "Sessions & App Switching",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = AetherTextPrimary
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            EstimateStatColumn("Total sessions", report.timelineSessions.size.toString(), AetherTextPrimary, Modifier.weight(1f))
                            EstimateStatColumn("Long (20m+)", report.longSessions.size.toString(), AetherAccentBright, Modifier.weight(1f))
                            EstimateStatColumn("App switches", report.totalSwitchCount.toString(), AetherWarning, Modifier.weight(1f))
                        }
                        if (report.switchBursts.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            val timeFmt = SimpleDateFormat("HH:mm", Locale.US)
                            report.switchBursts.take(3).forEach { burst ->
                                Text(
                                    text = "• ${timeFmt.format(Date(burst.windowStartMs))} — ${burst.switchCount} switches (${burst.involvedApps.take(3).joinToString(", ")})",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = AetherTextSecondary
                                )
                            }
                        }
                    }
                }

                item(key = "ta_insights_header") {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Outlined.Insights, contentDescription = null, tint = AetherAccentBright, modifier = Modifier.size(18.dp))
                        Text(
                            text = "Insights & Quick Actions",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = AetherTextPrimary
                        )
                    }
                }

                items(report.insights, key = { "insight_${it.id}" }) { insight ->
                    InsightCard(
                        insight = insight,
                        onAction = insight.actionTarget?.let { target -> { handleInsightAction(target) } }
                    )
                }

                item(key = "ta_top_apps_header") {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Outlined.Apps, contentDescription = null, tint = AetherAccent, modifier = Modifier.size(18.dp))
                        Text(
                            text = "Most-Used Apps (${report.topApps.size})",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = AetherTextPrimary
                        )
                    }
                }

                if (report.topApps.isEmpty()) {
                    item(key = "ta_top_apps_empty") {
                        AetherSurfaceCard {
                            Text(
                                text = if (searchQuery.isNotBlank()) "No apps match \"$searchQuery\"." else "No app usage records found for ${report.range.label}.",
                                style = MaterialTheme.typography.bodySmall,
                                color = AetherTextMuted
                            )
                        }
                    }
                } else {
                    items(report.topApps.take(15), key = { "app_${it.packageName}_${it.source.name}" }) { app ->
                        TopAppUsageRow(app = app, archaeologist = archaeologist)
                    }
                }

                item(key = "ta_timeline_header") {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Outlined.History, contentDescription = null, tint = AetherTextSecondary, modifier = Modifier.size(18.dp))
                        Text(
                            text = "Activity Timeline",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = AetherTextPrimary
                        )
                    }
                }

                if (report.dayBuckets.isEmpty()) {
                    item(key = "ta_timeline_empty") {
                        AetherSurfaceCard {
                            Text(
                                text = if (searchQuery.isNotBlank()) "No timeline sessions match \"$searchQuery\"." else "Timeline is empty for ${report.range.label}.",
                                style = MaterialTheme.typography.bodySmall,
                                color = AetherTextMuted
                            )
                        }
                    }
                } else {
                    items(report.dayBuckets, key = { "day_${it.dayKey}" }) { day ->
                        DayTimelineCard(day = day, archaeologist = archaeologist)
                    }
                }

                item(key = "ta_privacy_footer") {
                    AetherSurfaceCard(contentPadding = 14.dp) {
                        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Outlined.Info, contentDescription = null, tint = AetherTextMuted, modifier = Modifier.size(18.dp))
                            Text(
                                text = report.privacyNote,
                                style = MaterialTheme.typography.bodySmall,
                                color = AetherTextMuted
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EstimateStatColumn(label: String, value: String, color: Color, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        Text(value, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"), color = color)
        Text(label, style = MaterialTheme.typography.labelSmall, color = AetherTextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun EstimateStackedBar(
    focusMs: Long,
    distractionMs: Long,
    neutralMs: Long,
    modifier: Modifier = Modifier
) {
    val total = (focusMs + distractionMs + neutralMs).coerceAtLeast(1L).toFloat()
    val fFrac = focusMs / total
    val dFrac = distractionMs / total
    val nFrac = neutralMs / total
    Canvas(modifier = modifier.clip(RoundedCornerShape(6.dp)).background(AetherSurfaceElevated)) {
        if (focusMs + distractionMs + neutralMs <= 0L) return@Canvas
        var x = 0f
        if (fFrac > 0f) {
            val w = size.width * fFrac
            drawRect(color = AetherSuccess, topLeft = Offset(x, 0f), size = Size(w, size.height))
            x += w
        }
        if (dFrac > 0f) {
            val w = size.width * dFrac
            drawRect(color = AetherWarning, topLeft = Offset(x, 0f), size = Size(w, size.height))
            x += w
        }
        if (nFrac > 0f) {
            val w = (size.width - x).coerceAtLeast(0f)
            drawRect(color = AetherAccent, topLeft = Offset(x, 0f), size = Size(w, size.height))
        }
    }
}

@Composable
private fun HourlyActivityChart(
    buckets: List<HourlyActivityBucket>,
    modifier: Modifier = Modifier
) {
    val maxMs = (buckets.maxOfOrNull { it.totalMs } ?: 0L).coerceAtLeast(1L).toFloat()
    val barColor = AetherAccentBright
    val trackColor = AetherSurfaceElevated
    Canvas(modifier = modifier) {
        val count = buckets.size.coerceAtLeast(1)
        val gap = 3.dp.toPx()
        val barWidth = ((size.width - gap * (count - 1)) / count).coerceAtLeast(2f)
        buckets.forEachIndexed { idx, bucket ->
            val x = idx * (barWidth + gap)
            drawRoundRect(
                color = trackColor,
                topLeft = Offset(x, 0f),
                size = Size(barWidth, size.height),
                cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx())
            )
            if (bucket.totalMs > 0L) {
                val frac = (bucket.totalMs / maxMs).coerceIn(0.06f, 1f)
                val barH = size.height * frac
                drawRoundRect(
                    color = barColor,
                    topLeft = Offset(x, size.height - barH),
                    size = Size(barWidth, barH),
                    cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx())
                )
            }
        }
    }
}

@Composable
private fun DayComparisonCard(
    days: List<DayUsageBucket>,
    comparison: com.kairos.agent.intelligence.PeriodComparison?
) {
    val maxDayMs = (days.maxOfOrNull { it.totalMs } ?: 0L).coerceAtLeast(1L).toFloat()
    AetherSurfaceCard {
        Text(
            text = "Daily Comparison",
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            color = AetherTextPrimary
        )
        if (comparison != null && comparison.previousPeriodMs > 0L) {
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "Previous equal period: ${TimeArchaeologist.formatDurationHuman(comparison.previousPeriodMs)}",
                style = MaterialTheme.typography.bodySmall,
                color = AetherTextMuted
            )
        }
        Spacer(modifier = Modifier.height(10.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            days.take(7).forEach { day ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = day.dayLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = AetherTextSecondary,
                        modifier = Modifier.width(84.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    LinearProgressIndicator(
                        progress = { (day.totalMs / maxDayMs).coerceIn(0f, 1f) },
                        color = AetherAccentBright,
                        trackColor = AetherSurfaceElevated,
                        modifier = Modifier
                            .weight(1f)
                            .height(8.dp)
                            .clip(RoundedCornerShape(4.dp))
                    )
                    Text(
                        text = TimeArchaeologist.formatDurationHuman(day.totalMs),
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = AetherTextPrimary,
                        modifier = Modifier.width(56.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun InsightCard(
    insight: ArchaeologistInsight,
    onAction: (() -> Unit)?
) {
    val accent = when (insight.severity) {
        InsightSeverity.POSITIVE -> AetherSuccess
        InsightSeverity.WATCH -> AetherWarning
        InsightSeverity.INFO -> AetherAccentBright
    }
    AetherSurfaceCard(borderColor = accent.copy(alpha = 0.35f), contentPadding = 14.dp) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = insight.title,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = AetherTextPrimary,
                modifier = Modifier.weight(1f)
            )
            if (insight.isEstimate) {
                ToolTag(text = "ESTIMATE", accent = AetherWarning)
            }
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = insight.detail,
            style = MaterialTheme.typography.bodySmall,
            color = AetherTextSecondary
        )
        if (onAction != null && !insight.actionLabel.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                onClick = onAction,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("insight_action_${insight.id}")
            ) {
                Text(insight.actionLabel)
            }
        }
    }
}

@Composable
private fun TopAppUsageRow(
    app: AppUsageAggregate,
    archaeologist: TimeArchaeologist
) {
    val badgeColor = when (app.categoryEstimate) {
        UsageCategoryEstimate.FOCUS_ESTIMATE -> AetherSuccess
        UsageCategoryEstimate.DISTRACTION_ESTIMATE -> AetherWarning
        UsageCategoryEstimate.NEUTRAL_ESTIMATE -> AetherAccent
    }
    AetherSurfaceCard(contentPadding = 14.dp) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            AppPackageIcon(packageName = app.packageName, archaeologist = archaeologist, size = 38.dp)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = app.appLabel,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = AetherTextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${app.sessionCount} session(s) · longest ${TimeArchaeologist.formatDurationHuman(app.longestSessionMs)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = AetherTextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { (app.sharePercent / 100f).coerceIn(0f, 1f) },
                    color = badgeColor,
                    trackColor = AetherSurfaceElevated,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = TimeArchaeologist.formatDurationHuman(app.totalMs),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
                    color = AetherTextPrimary
                )
                Text(
                    text = "${app.sharePercent.toInt()}% · ${app.categoryEstimate.label}",
                    style = MaterialTheme.typography.labelSmall,
                    color = badgeColor
                )
            }
        }
    }
}

@Composable
private fun DayTimelineCard(
    day: DayUsageBucket,
    archaeologist: TimeArchaeologist
) {
    val timeFmt = remember { SimpleDateFormat("HH:mm", Locale.US) }
    AetherSurfaceCard(contentPadding = 14.dp) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = day.dayLabel,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = AetherTextPrimary
            )
            Text(
                text = "${TimeArchaeologist.formatDurationHuman(day.totalMs)} · ${day.sessionCount} sessions",
                style = MaterialTheme.typography.labelMedium,
                color = AetherAccentBright
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        day.sessions.take(25).forEachIndexed { idx, session ->
            TimelineSessionRow(session = session, archaeologist = archaeologist, timeFmt = timeFmt)
            if (idx < minOf(day.sessions.size, 25) - 1) {
                HorizontalDivider(
                    color = AetherBorder.copy(alpha = 0.4f),
                    modifier = Modifier.padding(vertical = 6.dp)
                )
            }
        }
        if (day.sessions.size > 25) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Showing latest 25 of ${day.sessions.size} sessions. Use search above to narrow down.",
                style = MaterialTheme.typography.labelSmall,
                color = AetherTextMuted
            )
        }
    }
}

@Composable
private fun TimelineSessionRow(
    session: AppUsageSession,
    archaeologist: TimeArchaeologist,
    timeFmt: SimpleDateFormat
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        AppPackageIcon(packageName = session.packageName, archaeologist = archaeologist, size = 30.dp)
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = session.appLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    color = AetherTextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (session.isLongSession) {
                    ToolTag(text = "LONG", accent = AetherWarning)
                }
            }
            Text(
                text = "${timeFmt.format(Date(session.startMs))}–${timeFmt.format(Date(session.endMs))} · ${session.source.label}",
                style = MaterialTheme.typography.labelSmall,
                color = AetherTextMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Text(
            text = TimeArchaeologist.formatDurationHuman(session.durationMs),
            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
            color = AetherTextPrimary
        )
    }
}

@Composable
private fun AppPackageIcon(
    packageName: String,
    archaeologist: TimeArchaeologist,
    size: Dp
) {
    var bitmap by remember(packageName) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(packageName) {
        bitmap = withContext(Dispatchers.IO) {
            archaeologist.loadAppIcon(packageName)?.toImageBitmapSafe(96)
        }
    }
    val bmp = bitmap
    if (bmp != null) {
        Image(
            bitmap = bmp,
            contentDescription = null,
            modifier = Modifier
                .size(size)
                .clip(RoundedCornerShape(8.dp))
        )
    } else {
        Box(
            modifier = Modifier
                .size(size)
                .clip(RoundedCornerShape(8.dp))
                .background(AetherSurfaceElevated),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Outlined.Apps,
                contentDescription = null,
                tint = AetherAccentBright,
                modifier = Modifier.size(size * 0.56f)
            )
        }
    }
}

private fun Drawable.toImageBitmapSafe(px: Int): ImageBitmap? = runCatching {
    val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    setBounds(0, 0, canvas.width, canvas.height)
    draw(canvas)
    bmp.asImageBitmap()
}.getOrNull()

@Composable
private fun UsageStatsDiagnosticsCard(
    diagnostic: UsageStatsDiagnosticSnapshot,
    expanded: Boolean,
    onToggle: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    val statusAccent = when (diagnostic.queryStatus) {
        UsageStatsQueryStatus.AVAILABLE -> AetherSuccess
        UsageStatsQueryStatus.EMPTY_HISTORY, UsageStatsQueryStatus.NOT_CHECKED -> AetherAccentBright
        UsageStatsQueryStatus.PERMISSION_DENIED -> AetherWarning
        else -> AetherError
    }
    AetherSurfaceCard(
        contentPadding = 14.dp,
        modifier = Modifier.testTag("archaeologist_diagnostics_card")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "UsageStats Diagnostics",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = AetherTextPrimary
                )
                Text(
                    text = diagnostic.dataAvailabilityNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = AetherTextMuted,
                    maxLines = if (expanded) 4 else 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            ToolTag(text = diagnostic.queryStatus.label.uppercase(), accent = statusAccent)
        }
        Spacer(modifier = Modifier.height(6.dp))
        OutlinedButton(
            onClick = onToggle,
            modifier = Modifier
                .heightIn(min = 48.dp)
                .testTag("archaeologist_toggle_diagnostics_btn")
        ) {
            Text(if (expanded) "Hide Diagnostics" else "Show Diagnostics")
        }
        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "Access status: ${if (diagnostic.usageAccessGranted) "Granted (PACKAGE_USAGE_STATS)" else "Not granted"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = AetherTextSecondary
                )
                Text(
                    text = "Last successful query: ${if (diagnostic.lastSuccessfulQueryMs > 0L) fmt.format(Date(diagnostic.lastSuccessfulQueryMs)) else "None yet"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = AetherTextSecondary
                )
                Text(
                    text = "Last query attempt: ${if (diagnostic.lastQueryAttemptMs > 0L) fmt.format(Date(diagnostic.lastQueryAttemptMs)) else "Never"} (${diagnostic.lastRangeLabel.ifBlank { "—" }})",
                    style = MaterialTheme.typography.bodySmall,
                    color = AetherTextSecondary
                )
                Text(
                    text = "Records: ${diagnostic.rawEventCount} events · ${diagnostic.dailyStatsCount} daily stats · ${diagnostic.pairedSessionCount} sessions",
                    style = MaterialTheme.typography.bodySmall,
                    color = AetherTextSecondary
                )
                val orderLabel = when (diagnostic.eventsChronological) {
                    true -> "Chronological (verified)"
                    false -> "Out-of-order (sorted before pairing)"
                    null -> "No events returned"
                }
                Text(
                    text = "Event ordering: $orderLabel · Daily fallback: ${if (diagnostic.usedFallbackIntervalStats) "Yes" else "No"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = AetherTextMuted
                )
                if (!diagnostic.errorDetail.isNullOrBlank()) {
                    Text(
                        text = "Error: ${diagnostic.errorDetail}",
                        style = MaterialTheme.typography.labelSmall,
                        color = AetherError
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(
                    onClick = onOpenSettings,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("archaeologist_diag_open_settings_btn")
                ) {
                    Text("Open Usage Access Settings")
                }
            }
        }
    }
}

