package com.kairos.agent.core

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.provider.Settings

/**
 * Optional, user-controlled Usage Access helper (`PACKAGE_USAGE_STATS`).
 *
 * Never required for core Kairos functionality. Only used when the user explicitly
 * enables Usage Access in Android Settings for the Personal Time Archaeologist feature.
 */
object UsageAccessHelper {

    const val EXPLANATION =
        "Optional: Grant Usage Access in Android Settings to let the Personal Time Archaeologist build an on-device screen-time timeline. Core assistant, voice, study, and firewall features work without it."

    fun isUsageAccessGranted(context: Context): Boolean = runCatching {
        val appCtx = context.applicationContext
        val appOps = appCtx.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                appCtx.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                appCtx.packageName
            )
        }
        mode == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    fun buildSettingsIntent(): Intent =
        Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun openUsageAccessSettings(context: Context): Boolean = runCatching {
        context.startActivity(buildSettingsIntent())
        true
    }.getOrDefault(false)
}
