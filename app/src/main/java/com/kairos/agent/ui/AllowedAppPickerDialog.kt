package com.kairos.agent.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kairos.agent.skills.AllowedAppCatalog
import com.kairos.agent.skills.SelectableAppItem
import com.kairos.agent.ui.components.ToolTag
import com.kairos.agent.ui.theme.AetherAccent
import com.kairos.agent.ui.theme.AetherAccentBright
import com.kairos.agent.ui.theme.AetherBorder
import com.kairos.agent.ui.theme.AetherError
import com.kairos.agent.ui.theme.AetherOnAccent
import com.kairos.agent.ui.theme.AetherSurfaceElevated
import com.kairos.agent.ui.theme.AetherTextMuted
import com.kairos.agent.ui.theme.AetherTextPrimary
import com.kairos.agent.ui.theme.AetherTextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun AllowedAppIcon(
    drawable: Drawable?,
    contentDescription: String,
    size: Dp = 36.dp
) {
    val bitmap: ImageBitmap? = remember(drawable) {
        drawable?.toSafeImageBitmap()
    }
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = contentDescription,
            modifier = Modifier
                .size(size)
                .clip(RoundedCornerShape(9.dp))
        )
    } else {
        Box(
            modifier = Modifier
                .size(size)
                .clip(RoundedCornerShape(9.dp))
                .background(AetherSurfaceElevated),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Outlined.Apps,
                contentDescription = contentDescription,
                tint = AetherAccentBright,
                modifier = Modifier.size(size * 0.56f)
            )
        }
    }
}

@Composable
internal fun AllowedAppRow(
    item: SelectableAppItem,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        AllowedAppIcon(
            drawable = item.icon,
            contentDescription = "${item.label} icon"
        )
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = item.label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = AetherTextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (item.categoryHint.isNotBlank()) {
                    ToolTag(
                        text = item.categoryHint,
                        accent = AetherAccentBright
                    )
                }
            }
            val secondary = buildString {
                append(item.packageName)
                if (!item.isInstalled) append(" · saved")
            }
            Text(
                text = secondary,
                style = MaterialTheme.typography.labelSmall,
                color = AetherTextMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        IconButton(
            onClick = onRemove,
            modifier = Modifier.testTag("movie_remove_app_${item.packageName}")
        ) {
            Icon(
                imageVector = Icons.Outlined.DeleteOutline,
                contentDescription = "Remove ${item.label}",
                tint = AetherError
            )
        }
    }
}

@Composable
internal fun AddAllowedAppButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .testTag("movie_add_allowed_app")
    ) {
        Icon(
            imageVector = Icons.Outlined.Add,
            contentDescription = null,
            modifier = Modifier.size(18.dp)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text("+ Add Allowed App")
    }
}

@Composable
internal fun InstalledAppPickerDialog(
    context: Context,
    alreadyAllowed: Set<String>,
    onDismiss: () -> Unit,
    onConfirmSelection: (List<String>) -> Unit
) {
    var loading by remember { mutableStateOf(true) }
    var apps by remember { mutableStateOf<List<SelectableAppItem>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }

    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) { AllowedAppCatalog.querySelectableApps(context) }
        loading = false
    }

    val filtered = remember(apps, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) apps
        else apps.filter {
            it.label.lowercase().contains(q) ||
                it.packageName.lowercase().contains(q) ||
                it.categoryHint.lowercase().contains(q)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Select Allowed Apps",
                style = MaterialTheme.typography.titleMedium,
                color = AetherTextPrimary
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Pick download managers (1DM, ADM, etc.), media players (VLC, MX, mpv), or other non-streaming apps.",
                    style = MaterialTheme.typography.bodySmall,
                    color = AetherTextSecondary
                )
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.Search,
                            contentDescription = "Search apps",
                            tint = AetherTextMuted
                        )
                    },
                    placeholder = { Text("Search installed apps") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("app_picker_search")
                )
                when {
                    loading -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(160.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(color = AetherAccent)
                        }
                    }
                    filtered.isEmpty() -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(120.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (apps.isEmpty()) "No compatible apps found." else "No apps match \"$query\".",
                                style = MaterialTheme.typography.bodySmall,
                                color = AetherTextMuted
                            )
                        }
                    }
                    else -> {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            items(filtered, key = { it.packageName }) { app ->
                                val isExisting = app.packageName in alreadyAllowed
                                val isChecked = isExisting || app.packageName in selected
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 56.dp)
                                        .clickable(enabled = !isExisting) {
                                            selected = if (app.packageName in selected) {
                                                selected - app.packageName
                                            } else {
                                                selected + app.packageName
                                            }
                                        }
                                        .testTag("app_picker_row_${app.packageName}"),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    AllowedAppIcon(
                                        drawable = app.icon,
                                        contentDescription = "${app.label} icon",
                                        size = 34.dp
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = app.label,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = if (isExisting) AetherTextMuted else AetherTextPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        val sub = buildString {
                                            if (app.categoryHint.isNotBlank()) {
                                                append(app.categoryHint)
                                                append(" · ")
                                            }
                                            append(app.packageName)
                                            if (isExisting) append(" · Added")
                                        }
                                        Text(
                                            text = sub,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = AetherTextMuted,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Checkbox(
                                        checked = isChecked,
                                        enabled = !isExisting,
                                        onCheckedChange = { checked ->
                                            selected = if (checked) selected + app.packageName
                                            else selected - app.packageName
                                        }
                                    )
                                }
                                HorizontalDivider(color = AetherBorder.copy(alpha = 0.4f))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirmSelection(selected.toList()) },
                enabled = selected.isNotEmpty(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = AetherAccent,
                    contentColor = AetherOnAccent
                ),
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("app_picker_confirm")
            ) {
                Text(if (selected.isEmpty()) "Add Selected" else "Add Selected (${selected.size})")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text("Cancel")
            }
        }
    )
}

private fun Drawable.toSafeImageBitmap(): ImageBitmap? = runCatching {
    if (this is BitmapDrawable && bitmap != null && !bitmap.isRecycled) {
        return bitmap.asImageBitmap()
    }
    val w = intrinsicWidth.takeIf { it > 0 } ?: 96
    val h = intrinsicHeight.takeIf { it > 0 } ?: 96
    val bmp = Bitmap.createBitmap(w.coerceAtMost(192), h.coerceAtMost(192), Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    setBounds(0, 0, canvas.width, canvas.height)
    draw(canvas)
    bmp.asImageBitmap()
}.getOrNull()
