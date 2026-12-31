package com.kairos.agent.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.kairos.agent.intelligence.GraphNode
import com.kairos.agent.intelligence.GraphNodeKind
import com.kairos.agent.intelligence.KnowledgeGraphSnapshot
import com.kairos.agent.ui.components.AetherSurfaceCard
import com.kairos.agent.ui.components.ToolTag
import com.kairos.agent.ui.theme.AetherAccent
import com.kairos.agent.ui.theme.AetherAccentBright
import com.kairos.agent.ui.theme.AetherBorder
import com.kairos.agent.ui.theme.AetherError
import com.kairos.agent.ui.theme.AetherSuccess
import com.kairos.agent.ui.theme.AetherSurfaceDim
import com.kairos.agent.ui.theme.AetherTextMuted
import com.kairos.agent.ui.theme.AetherTextPrimary
import com.kairos.agent.ui.theme.AetherTextSecondary
import com.kairos.agent.ui.theme.AetherWarning
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

private fun kindAccent(kind: GraphNodeKind): Color = when (kind) {
    GraphNodeKind.MEMORY_FACT -> AetherAccent
    GraphNodeKind.WIKI -> AetherSuccess
    GraphNodeKind.RESEARCH -> AetherAccentBright
    GraphNodeKind.VISUAL -> AetherWarning
    GraphNodeKind.TASK -> AetherTextPrimary
    GraphNodeKind.DECISION -> AetherError
    GraphNodeKind.LEARNING -> AetherSuccess
    GraphNodeKind.FLASHCARD_DECK -> AetherWarning
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun KnowledgeGraphTab(
    snapshot: KnowledgeGraphSnapshot,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier
) {
    var activeFilter by remember { mutableStateOf<GraphNodeKind?>(null) }
    var selectedNodeId by remember { mutableStateOf<String?>(null) }

    val visibleNodes = remember(snapshot, activeFilter) {
        if (activeFilter == null) snapshot.nodes else snapshot.nodes.filter { it.kind == activeFilter }
    }
    val visibleIds = remember(visibleNodes) { visibleNodes.map { it.id }.toSet() }
    val visibleEdges = remember(snapshot, visibleIds) {
        snapshot.edges.filter { it.fromId in visibleIds && it.toId in visibleIds }
    }
    val selectedNode = remember(snapshot, selectedNodeId) {
        selectedNodeId?.let { id -> snapshot.nodes.firstOrNull { it.id == id } }
    }
    val selectedNeighbors = remember(snapshot, selectedNodeId) {
        selectedNodeId?.let { snapshot.neighborsOf(it) }.orEmpty()
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "kg_summary") {
            AetherSurfaceCard(contentPadding = 14.dp) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Knowledge Graph",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = AetherTextPrimary
                        )
                        Text(
                            "${snapshot.nodes.size} nodes · ${snapshot.edges.size} links · ${snapshot.clusters.size} clusters · ${snapshot.isolatedNodeIds.size} unlinked",
                            style = MaterialTheme.typography.bodySmall,
                            color = AetherTextSecondary
                        )
                    }
                    IconButton(onClick = onRefresh, modifier = Modifier.testTag("kg_refresh_btn")) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "Rebuild knowledge graph", tint = AetherAccent)
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    FilterChip(
                        selected = activeFilter == null,
                        onClick = { activeFilter = null },
                        label = { Text("All (${snapshot.nodes.size})") },
                        modifier = Modifier.heightIn(min = 48.dp)
                    )
                    val presentKinds = remember(snapshot) { snapshot.nodes.map { it.kind }.distinct() }
                    presentKinds.forEach { kind ->
                        val count = snapshot.nodes.count { it.kind == kind }
                        FilterChip(
                            selected = activeFilter == kind,
                            onClick = { activeFilter = if (activeFilter == kind) null else kind },
                            label = { Text("${kind.label} ($count)") },
                            modifier = Modifier.heightIn(min = 48.dp)
                        )
                    }
                }
            }
        }

        if (visibleNodes.isEmpty()) {
            item(key = "kg_empty") {
                AetherSurfaceCard(contentPadding = 20.dp) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            Icons.Outlined.Hub,
                            contentDescription = null,
                            tint = AetherTextMuted,
                            modifier = Modifier.size(36.dp)
                        )
                        Text(
                            "Your graph will appear as you save knowledge",
                            style = MaterialTheme.typography.titleSmall,
                            color = AetherTextPrimary
                        )
                        Text(
                            "Add memory facts, Wiki notes, research briefs, visual mistakes, tasks, or decisions to see how concepts connect locally.",
                            style = MaterialTheme.typography.bodySmall,
                            color = AetherTextSecondary
                        )
                    }
                }
            }
        } else {
            item(key = "kg_canvas") {
                AetherSurfaceCard(highlighted = selectedNode != null, contentPadding = 12.dp) {
                    InteractiveGraphCanvas(
                        nodes = visibleNodes,
                        edges = visibleEdges,
                        selectedNodeId = selectedNodeId,
                        onSelectNode = { id -> selectedNodeId = if (selectedNodeId == id) null else id }
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        "Tap any node to inspect its links and shared concepts.",
                        style = MaterialTheme.typography.labelSmall,
                        color = AetherTextMuted
                    )
                }
            }
        }

        selectedNode?.let { node ->
            item(key = "kg_inspector") {
                AetherSurfaceCard(highlighted = true, contentPadding = 14.dp) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ToolTag(text = node.kind.label.uppercase(), accent = kindAccent(node.kind))
                        Text(
                            "${node.degree} connection${if (node.degree == 1) "" else "s"}",
                            style = MaterialTheme.typography.labelSmall,
                            color = AetherTextMuted
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(node.title, style = MaterialTheme.typography.titleSmall, color = AetherTextPrimary)
                    if (node.snippet.isNotBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(node.snippet, style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
                    }
                    if (selectedNeighbors.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Text("Connected To", style = MaterialTheme.typography.labelLarge, color = AetherAccent)
                        Spacer(modifier = Modifier.height(4.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            selectedNeighbors.take(8).forEach { (neighbor, edge) ->
                                FilterChip(
                                    selected = false,
                                    onClick = { selectedNodeId = neighbor.id },
                                    label = {
                                        Text(
                                            "${neighbor.kind.shortTag}: ${neighbor.title.take(22)} (${edge.label})",
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        if (snapshot.clusters.isNotEmpty()) {
            item(key = "kg_clusters") {
                AetherSurfaceCard(contentPadding = 14.dp) {
                    Text(
                        "Top Concept Clusters",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = AetherTextPrimary
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        snapshot.clusters.forEach { cluster ->
                            ToolTag(
                                text = "${cluster.topic.uppercase()} · ${cluster.nodeIds.size}N/${cluster.kinds.size}S",
                                accent = if (cluster.kinds.size >= 2) AetherSuccess else AetherAccent
                            )
                        }
                    }
                }
            }
        }

        if (snapshot.isolatedNodeIds.isNotEmpty()) {
            val isolatedNodes = snapshot.isolatedNodeIds.mapNotNull { id -> snapshot.nodes.firstOrNull { it.id == id } }
            item(key = "kg_isolated_header") {
                Text(
                    "Unlinked Notes (${isolatedNodes.size})",
                    style = MaterialTheme.typography.titleSmall,
                    color = AetherTextSecondary,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            items(isolatedNodes.take(6), key = { "iso_${it.id}" }) { node ->
                AetherSurfaceCard(contentPadding = 12.dp, onClick = { selectedNodeId = node.id }) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            node.title,
                            style = MaterialTheme.typography.bodyMedium,
                            color = AetherTextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        ToolTag(text = node.kind.shortTag, accent = AetherTextMuted)
                    }
                }
            }
        }
    }
}

@Composable
private fun InteractiveGraphCanvas(
    nodes: List<GraphNode>,
    edges: List<com.kairos.agent.intelligence.GraphEdge>,
    selectedNodeId: String?,
    onSelectNode: (String) -> Unit
) {
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    val positions = remember(nodes, canvasSize) {
        if (canvasSize.width <= 0 || canvasSize.height <= 0 || nodes.isEmpty()) {
            emptyMap()
        } else {
            val cx = canvasSize.width / 2f
            val cy = canvasSize.height / 2f
            val maxR = min(canvasSize.width, canvasSize.height) * 0.41f
            // Sort highest-degree nodes closer to the center for a clean hub-and-spoke layout.
            val sorted = nodes.sortedByDescending { it.degree }
            buildMap {
                sorted.forEachIndexed { idx, node ->
                    if (idx == 0 && sorted.size > 4 && node.degree > 0) {
                        put(node.id, Offset(cx, cy))
                    } else {
                        val ringIdx = if (sorted.size > 4 && sorted.first().degree > 0) idx - 1 else idx
                        val ringCount = (if (sorted.size > 4 && sorted.first().degree > 0) sorted.size - 1 else sorted.size).coerceAtLeast(1)
                        val innerTier = ringCount > 14 && ringIdx < ringCount / 2
                        val r = when {
                            sorted.size == 1 -> 0f
                            innerTier -> maxR * 0.56f
                            else -> maxR
                        }
                        val localIdx = if (innerTier) ringIdx else if (ringCount > 14) ringIdx - ringCount / 2 else ringIdx
                        val localCount = if (innerTier) (ringCount / 2).coerceAtLeast(1) else if (ringCount > 14) (ringCount - ringCount / 2).coerceAtLeast(1) else ringCount
                        val angle = (2.0 * PI * localIdx / localCount) - (PI / 2.0)
                        put(
                            node.id,
                            Offset(
                                x = cx + (cos(angle) * r).toFloat(),
                                y = cy + (sin(angle) * r).toFloat()
                            )
                        )
                    }
                }
            }
        }
    }

    val neighborIds = remember(edges, selectedNodeId) {
        if (selectedNodeId == null) emptySet()
        else buildSet {
            add(selectedNodeId)
            edges.forEach { e ->
                if (e.fromId == selectedNodeId) add(e.toId)
                if (e.toId == selectedNodeId) add(e.fromId)
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(280.dp)
            .background(AetherSurfaceDim, shape = MaterialTheme.shapes.medium)
            .onSizeChanged { canvasSize = it }
            .pointerInput(positions) {
                detectTapGestures { tap ->
                    var closestId: String? = null
                    var closestDist = 48f
                    positions.forEach { (id, pt) ->
                        val d = hypot(tap.x - pt.x, tap.y - pt.y)
                        if (d <= closestDist) {
                            closestDist = d
                            closestId = id
                        }
                    }
                    closestId?.let(onSelectNode)
                }
            }
            .testTag("kg_canvas")
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            // Subtle concentric guide rings
            val center = Offset(size.width / 2f, size.height / 2f)
            val maxR = min(size.width, size.height) * 0.41f
            drawCircle(color = AetherBorder.copy(alpha = 0.35f), radius = maxR * 0.56f, center = center, style = Stroke(1f))
            drawCircle(color = AetherBorder.copy(alpha = 0.25f), radius = maxR, center = center, style = Stroke(1f))

            // Draw edges
            edges.forEach { edge ->
                val a = positions[edge.fromId] ?: return@forEach
                val b = positions[edge.toId] ?: return@forEach
                val isFocus = selectedNodeId != null && (edge.fromId == selectedNodeId || edge.toId == selectedNodeId)
                val alpha = when {
                    selectedNodeId == null -> (0.25f + edge.weight * 0.06f).coerceAtMost(0.75f)
                    isFocus -> 0.9f
                    else -> 0.08f
                }
                val color = if (edge.explicitRef || isFocus) AetherAccentBright.copy(alpha = alpha) else AetherBorder.copy(alpha = alpha)
                val stroke = (if (isFocus) 3.2f else 1.4f + (edge.weight * 0.2f).coerceAtMost(2.5f))
                drawLine(color = color, start = a, end = b, strokeWidth = stroke)
            }

            // Draw nodes
            nodes.forEach { node ->
                val pt = positions[node.id] ?: return@forEach
                val accent = kindAccent(node.kind)
                val isSelected = node.id == selectedNodeId
                val isNeighbor = node.id in neighborIds
                val dimmed = selectedNodeId != null && !isNeighbor
                val radius = (12f + (node.degree * 2.5f).coerceAtMost(12f)) * (if (isSelected) 1.25f else 1f)
                val nodeAlpha = if (dimmed) 0.28f else 1f

                if (isSelected) {
                    drawCircle(color = accent.copy(alpha = 0.28f), radius = radius + 12f, center = pt)
                }
                drawCircle(color = accent.copy(alpha = nodeAlpha), radius = radius, center = pt)
                drawCircle(
                    color = AetherTextPrimary.copy(alpha = if (isSelected) 0.95f else nodeAlpha * 0.35f),
                    radius = radius,
                    center = pt,
                    style = Stroke(if (isSelected) 3f else 1.2f)
                )
            }
        }
    }
}
