package com.kairos.agent.skills

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import java.util.Locale

data class SelectableAppItem(
    val packageName: String,
    val label: String,
    val icon: Drawable? = null,
    val categoryHint: String = "",
    val isInstalled: Boolean = true
)

/**
 * Least-privilege installed-app resolver for the Movie Allowance (Personal Movie Protocol) picker.
 *
 * Uses Android 11+ `<queries>` manifest declarations (launcher + media/download VIEW intents +
 * known download managers and media players) rather than broad `QUERY_ALL_PACKAGES`.
 */
object AllowedAppCatalog {

    val KNOWN_DOWNLOADER_PACKAGES: Set<String> = setOf(
        "idm.internet.download.manager",
        "idm.internet.download.manager.plus",
        "idm.internet.download.manager.adm.lite",
        "com.dv.adm",
        "com.dv.adm.pay",
        "org.proninyaroslav.libretorrent",
        "com.utorrent.client",
        "com.bittorrent.client",
        "com.gianlu.aria2app",
        "com.downloadmanager.app",
        "com.esaba.downloader"
    )

    val KNOWN_MEDIA_PLAYER_PACKAGES: Set<String> = setOf(
        "org.videolan.vlc",
        "org.videolan.vlc.debug",
        "com.mxtech.videoplayer.ad",
        "com.mxtech.videoplayer.pro",
        "is.xyz.mpv",
        "com.brouken.player",
        "app.marlboroadvance.mpvex"
    )

    /**
     * Queries installed apps visible through `<queries>`, deduplicates by package name,
     * excludes self and forbidden streaming apps, and sorts Download Managers and
     * Media Players first.
     */
    fun querySelectableApps(context: Context): List<SelectableAppItem> {
        val appCtx = context.applicationContext
        val pm = appCtx.packageManager
        val selfPkg = appCtx.packageName.lowercase(Locale.US)
        val dedup = LinkedHashMap<String, SelectableAppItem>()

        fun addCandidate(rawPkg: String?, labelOverride: String? = null, iconOverride: Drawable? = null) {
            val pkg = rawPkg?.trim()?.lowercase(Locale.US).orEmpty()
            if (pkg.isEmpty() || pkg == selfPkg) return
            if (pkg in PersonalMovieProtocol.FORBIDDEN_STREAMING_PACKAGES) return
            if (dedup.containsKey(pkg)) return

            val info = runCatching { getAppInfoCompat(pm, pkg) }.getOrNull()
            val label = labelOverride?.trim().takeUnless { it.isNullOrBlank() }
                ?: info?.let { runCatching { pm.getApplicationLabel(it).toString().trim() }.getOrNull() }
                    ?.takeIf { it.isNotBlank() }
                ?: fallbackReadableName(pkg)
            val icon = iconOverride
                ?: info?.let { runCatching { pm.getApplicationIcon(it) }.getOrNull() }
            dedup[pkg] = SelectableAppItem(
                packageName = pkg,
                label = label,
                icon = icon,
                categoryHint = inferCategoryHint(pkg, label),
                isInstalled = info != null || iconOverride != null || !labelOverride.isNullOrBlank()
            )
        }

        // 1. Explicit known download managers & media players
        (KNOWN_DOWNLOADER_PACKAGES + KNOWN_MEDIA_PLAYER_PACKAGES).forEach { pkg ->
            val info = runCatching { getAppInfoCompat(pm, pkg) }.getOrNull() ?: return@forEach
            val label = runCatching { pm.getApplicationLabel(info).toString().trim() }.getOrNull()
            val icon = runCatching { pm.getApplicationIcon(info) }.getOrNull()
            addCandidate(pkg, label, icon)
        }

        // 2. Media & download intent handlers (VLC, MX, mpv, torrent/download clients, etc.)
        val probeIntents = listOf(
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("file:///sample.mp4"), "video/*"),
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("file:///sample.mp3"), "audio/*"),
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("file:///sample.torrent"), "application/x-bittorrent"),
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("file:///sample.bin"), "application/octet-stream"),
            Intent(Intent.ACTION_VIEW, Uri.parse("magnet:?xt=urn:btih:0000000000000000000000000000000000000000"))
        )
        for (intent in probeIntents) {
            val matches = runCatching { queryActivitiesCompat(pm, intent) }.getOrDefault(emptyList())
            for (ri in matches) {
                val pkg = ri.activityInfo?.packageName ?: continue
                val label = runCatching { ri.loadLabel(pm).toString().trim() }.getOrNull()
                val icon = runCatching { ri.loadIcon(pm) }.getOrNull()
                addCandidate(pkg, label, icon)
            }
        }

        // 3. All launcher apps visible via ACTION_MAIN + CATEGORY_LAUNCHER
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val launchable = runCatching { queryActivitiesCompat(pm, launcherIntent) }.getOrDefault(emptyList())
        for (ri in launchable) {
            val pkg = ri.activityInfo?.packageName ?: continue
            val label = runCatching { ri.loadLabel(pm).toString().trim() }.getOrNull()
            val icon = runCatching { ri.loadIcon(pm) }.getOrNull()
            addCandidate(pkg, label, icon)
        }

        return dedup.values.sortedWith(
            compareBy<SelectableAppItem>(
                { priorityRank(it.categoryHint) },
                { it.label.lowercase(Locale.US) },
                { it.packageName }
            )
        )
    }

    /**
     * Resolves readable display info for a saved/allowed package name.
     * Always returns an item even if the package is currently uninstalled or not visible,
     * so manually configured legacy entries are preserved and removable.
     */
    fun resolveAppDisplay(
        context: Context,
        packageName: String,
        roleHint: String = ""
    ): SelectableAppItem {
        val pkg = packageName.trim().lowercase(Locale.US)
        val pm = context.applicationContext.packageManager
        val info = runCatching { getAppInfoCompat(pm, pkg) }.getOrNull()
        val label = info?.let { runCatching { pm.getApplicationLabel(it).toString().trim() }.getOrNull() }
            ?.takeIf { it.isNotBlank() }
            ?: fallbackReadableName(pkg)
        val icon = info?.let { runCatching { pm.getApplicationIcon(it) }.getOrNull() }
        val category = roleHint.ifBlank { inferCategoryHint(pkg, label) }
        return SelectableAppItem(
            packageName = pkg,
            label = label,
            icon = icon,
            categoryHint = category,
            isInstalled = info != null
        )
    }

    fun inferCategoryHint(packageName: String, label: String = ""): String {
        val pkg = packageName.lowercase(Locale.US)
        val lowLabel = label.lowercase(Locale.US)
        return when {
            pkg in KNOWN_DOWNLOADER_PACKAGES ||
                "download" in pkg || "torrent" in pkg || "aria2" in pkg ||
                "1dm" in lowLabel || "adm" in lowLabel || "downloader" in lowLabel -> "Download Manager"
            pkg in KNOWN_MEDIA_PLAYER_PACKAGES ||
                "vlc" in pkg || "mpv" in pkg || "videoplayer" in pkg || "mxtech" in pkg ||
                "vlc" in lowLabel || "media player" in lowLabel || "video player" in lowLabel -> "Media Player"
            else -> ""
        }
    }

    fun fallbackReadableName(packageName: String): String {
        val pkg = packageName.trim().lowercase(Locale.US)
        return when (pkg) {
            "org.videolan.vlc", "org.videolan.vlc.debug" -> "VLC"
            "idm.internet.download.manager" -> "1DM"
            "idm.internet.download.manager.plus" -> "1DM+"
            "idm.internet.download.manager.adm.lite" -> "1DM Lite"
            "com.dv.adm" -> "ADM"
            "com.dv.adm.pay" -> "ADM Pro"
            "com.mxtech.videoplayer.ad" -> "MX Player"
            "com.mxtech.videoplayer.pro" -> "MX Player Pro"
            "is.xyz.mpv" -> "mpv"
            else -> pkg.substringAfterLast('.')
                .replace('_', ' ')
                .replace('-', ' ')
                .trim()
                .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }
                .ifBlank { pkg }
        }
    }

    private fun priorityRank(categoryHint: String): Int = when (categoryHint) {
        "Download Manager" -> 0
        "Media Player" -> 1
        else -> 2
    }

    private fun queryActivitiesCompat(pm: PackageManager, intent: Intent) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }

    private fun getAppInfoCompat(pm: PackageManager, pkg: String) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getApplicationInfo(pkg, 0)
        }
}
