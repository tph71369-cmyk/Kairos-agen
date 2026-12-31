package com.kairos.agent.skills

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import com.kairos.agent.core.DebugLog
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

data class NightShieldConfig(
    val enabled: Boolean = true,
    val startHour: Int = 21,
    val startMinute: Int = 30,
    val endHour: Int = 5,
    val endMinute: Int = 0,
    val activeDays: Set<Int> = setOf(
        Calendar.MONDAY,
        Calendar.TUESDAY,
        Calendar.WEDNESDAY,
        Calendar.THURSDAY,
        Calendar.FRIDAY,
        Calendar.SATURDAY,
        Calendar.SUNDAY
    ),
    val extraProtectedPackages: Set<String> = emptySet(),
    val emergencyOverrideUntilMs: Long = 0L
) {
    fun formattedStart(): String = "%02d:%02d".format(startHour, startMinute)
    fun formattedEnd(): String = "%02d:%02d".format(endHour, endMinute)
}

/**
 * Automatic Night Shield digital curfew manager (default 21:30 -> 05:00).
 *
 * Dynamically resolves real installed packages for permanent protected apps
 * (Clock, WhatsApp, Kairos Agent, Phone Dialer, Emergency / System UI) so
 * blocking profiles can never lock the user out of alarms or urgent comms.
 */
object NightShieldManager {
    private const val PREFS_NAME = "kairos_night_shield"
    private const val KEY_CONFIG_JSON = "night_shield_cfg_v1"
    private const val KEY_LAST_ACTIVATED_DAY = "night_shield_last_day"

    const val REQUEST_CODE_START = 6101
    const val REQUEST_CODE_END = 6102
    const val ACTION_START = "com.kairos.agent.nightshield.START"
    const val ACTION_END = "com.kairos.agent.nightshield.END"

    const val THIRD_PARTY_LIMITATION_NOTE =
        "Honest limit: Without Android Device Owner / MDM privileges, third-party blockers rely on Accessibility & VPN permissions. Users can technically disable services in System Settings or reboot into Safe Mode."

    @Volatile private var cachedConfig: NightShieldConfig? = null
    @Volatile private var cachedProtectedPkgs: Set<String>? = null

    fun loadConfig(context: Context): NightShieldConfig {
        cachedConfig?.let { return it }
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CONFIG_JSON, null)
        val cfg = if (raw.isNullOrBlank()) NightShieldConfig()
        else runCatching { fromJson(JSONObject(raw)) }.getOrDefault(NightShieldConfig())
        cachedConfig = cfg
        return cfg
    }

    fun saveConfig(context: Context, config: NightShieldConfig) {
        val normalized = config.copy(
            startHour = config.startHour.coerceIn(0, 23),
            startMinute = config.startMinute.coerceIn(0, 59),
            endHour = config.endHour.coerceIn(0, 23),
            endMinute = config.endMinute.coerceIn(0, 59),
            extraProtectedPackages = config.extraProtectedPackages
                .map { it.trim().lowercase(Locale.US) }
                .filter { it.isNotEmpty() }
                .toSet()
        )
        cachedConfig = normalized
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CONFIG_JSON, toJson(normalized).toString())
            .apply()
        scheduleTransitions(context, normalized)
    }

    fun invalidateCache() {
        cachedConfig = null
        cachedProtectedPkgs = null
    }

    /** Pure time-window evaluation (handles overnight wrap e.g. 21:30 -> 05:00). */
    fun isInCurfewWindow(config: NightShieldConfig, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!config.enabled) return false
        if (config.emergencyOverrideUntilMs > nowMs) return false
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val day = cal.get(Calendar.DAY_OF_WEEK)
        val nowMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val startMin = config.startHour * 60 + config.startMinute
        val endMin = config.endHour * 60 + config.endMinute

        return if (startMin == endMin) {
            false
        } else if (startMin < endMin) {
            day in config.activeDays && nowMin in startMin until endMin
        } else {
            // Overnight: evening part belongs to today's activeDay; morning part belongs to yesterday's activeDay.
            if (nowMin >= startMin) {
                day in config.activeDays
            } else if (nowMin < endMin) {
                val yesterday = if (day == Calendar.SUNDAY) Calendar.SATURDAY else day - 1
                yesterday in config.activeDays
            } else {
                false
            }
        }
    }

    fun isNightShieldActive(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        return isInCurfewWindow(loadConfig(context), nowMs)
    }

    fun grantEmergencyOverride(context: Context, minutes: Int = 15, nowMs: Long = System.currentTimeMillis()): Long {
        val until = nowMs + minutes.coerceIn(5, 120) * 60_000L
        saveConfig(context, loadConfig(context).copy(emergencyOverrideUntilMs = until))
        DebugLog.warn("NightShield", "Emergency override active for ${minutes}m (until $until)")
        return until
    }

    fun clearEmergencyOverride(context: Context) {
        saveConfig(context, loadConfig(context).copy(emergencyOverrideUntilMs = 0L))
    }

    /**
     * Dynamically resolves real installed packages that MUST remain permanently accessible:
     * Kairos Agent, WhatsApp, Phone Dialer / Telecom / Emergency, Clock / Alarm, System UI.
     */
    fun resolvePermanentProtectedPackages(context: Context): Set<String> {
        cachedProtectedPkgs?.let { return it }
        val appCtx = context.applicationContext
        val pm = appCtx.packageManager
        val out = mutableSetOf(
            appCtx.packageName.lowercase(Locale.US),
            LockdownPolicyEngine.KAIROS_PKG,
            "com.whatsapp",
            "com.whatsapp.w4b",
            "com.android.systemui",
            "com.android.emergency",
            "com.google.android.apps.safetyhub",
            "com.android.deskclock",
            "com.google.android.deskclock",
            "com.miui.clock",
            "com.android.dialer",
            "com.google.android.dialer",
            "com.android.incallui",
            "com.android.server.telecom",
            "com.android.phone",
            "com.miui.phone",
            "com.android.contacts"
        )

        fun addHandlers(intent: Intent) {
            runCatching {
                pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY).forEach { ri ->
                    ri.activityInfo?.packageName?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }?.let(out::add)
                }
            }
        }
        // Dynamically resolve default Dialer & Clock apps on this device
        addHandlers(Intent(Intent.ACTION_DIAL, Uri.parse("tel:")))
        addHandlers(Intent(AlarmClock.ACTION_SHOW_ALARMS))
        addHandlers(Intent(AlarmClock.ACTION_SET_ALARM))

        cachedProtectedPkgs = out
        return out
    }

    fun isProtectedPackage(context: Context, packageName: String): Boolean {
        val pkg = packageName.trim().lowercase(Locale.US)
        if (pkg.isEmpty()) return true
        if (pkg in resolvePermanentProtectedPackages(context)) return true
        if (pkg in loadConfig(context).extraProtectedPackages) return true
        return pkg.contains(".dialer") || pkg.contains(".incallui") || pkg.contains(".telecom") || pkg.contains("deskclock")
    }

    fun scheduleTransitions(context: Context, config: NightShieldConfig = loadConfig(context)) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val startPi = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE_START,
            Intent(context, NightShieldReceiver::class.java).apply { action = ACTION_START },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val endPi = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE_END,
            Intent(context, NightShieldReceiver::class.java).apply { action = ACTION_END },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        if (!config.enabled) {
            am.cancel(startPi)
            am.cancel(endPi)
            return
        }
        val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.canScheduleExactAlarms() else true
        val startMs = nextTriggerMs(config.startHour, config.startMinute)
        val endMs = nextTriggerMs(config.endHour, config.endMinute)
        if (canExact) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, startMs, startPi)
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, endMs, endPi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, startMs, startPi)
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, endMs, endPi)
        }
        DebugLog.info(
            "NightShield",
            "Scheduled curfew ${config.formattedStart()}–${config.formattedEnd()} (exact=$canExact)"
        )
    }

    private fun nextTriggerMs(hour: Int, minute: Int, nowMs: Long = System.currentTimeMillis()): Long {
        return Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
            set(Calendar.MINUTE, minute.coerceIn(0, 59))
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= nowMs + 1_000L) add(Calendar.DAY_OF_YEAR, 1)
        }.timeInMillis
    }

    fun toJson(c: NightShieldConfig): JSONObject = JSONObject().apply {
        put("enabled", c.enabled)
        put("startHour", c.startHour)
        put("startMinute", c.startMinute)
        put("endHour", c.endHour)
        put("endMinute", c.endMinute)
        put("activeDays", JSONArray(c.activeDays.toList()))
        put("extraProtectedPackages", JSONArray(c.extraProtectedPackages.toList()))
        put("emergencyOverrideUntilMs", c.emergencyOverrideUntilMs)
    }

    fun fromJson(o: JSONObject): NightShieldConfig {
        val daysArr = o.optJSONArray("activeDays")
        val days = if (daysArr != null) {
            buildSet { for (i in 0 until daysArr.length()) add(daysArr.optInt(i)) }.ifEmpty {
                setOf(1, 2, 3, 4, 5, 6, 7)
            }
        } else setOf(1, 2, 3, 4, 5, 6, 7)
        val extraArr = o.optJSONArray("extraProtectedPackages")
        val extra = buildSet {
            if (extraArr != null) {
                for (i in 0 until extraArr.length()) {
                    extraArr.optString(i).trim().lowercase(Locale.US).takeIf { it.isNotEmpty() }?.let(::add)
                }
            }
        }
        return NightShieldConfig(
            enabled = o.optBoolean("enabled", true),
            startHour = o.optInt("startHour", 21).coerceIn(0, 23),
            startMinute = o.optInt("startMinute", 30).coerceIn(0, 59),
            endHour = o.optInt("endHour", 5).coerceIn(0, 23),
            endMinute = o.optInt("endMinute", 0).coerceIn(0, 59),
            activeDays = days,
            extraProtectedPackages = extra,
            emergencyOverrideUntilMs = o.optLong("emergencyOverrideUntilMs", 0L)
        )
    }
}

class NightShieldReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val appCtx = context.applicationContext
        NightShieldManager.scheduleTransitions(appCtx)
        when (intent?.action) {
            NightShieldManager.ACTION_START -> {
                ProtocolExecutor.executeNightShield(appCtx, active = true)
            }
            NightShieldManager.ACTION_END -> {
                ProtocolExecutor.executeNightShield(appCtx, active = false)
            }
        }
    }
}
