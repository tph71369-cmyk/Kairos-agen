package com.kairos.agent.skills

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import com.example.R
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class MedicationRoutineConfig(
    val enabled: Boolean = false,
    val morningHour: Int = 7,
    val morningMinute: Int = 30,
    val afternoonHour: Int = 13,
    val afternoonMinute: Int = 0,
    val eveningWindDownHour: Int = 21,
    val eveningWindDownMinute: Int = 0,
    val hideSensitiveOnLockScreen: Boolean = true,
    val lastMorningAckDate: String = "",
    val lastAfternoonAckDate: String = "",
    val lastWakeTimeLabel: String = "",
    val lastSleepTimeLabel: String = ""
) {
    fun morningTimeLabel(): String = "%02d:%02d".format(morningHour, morningMinute)
    fun afternoonTimeLabel(): String = "%02d:%02d".format(afternoonHour, afternoonMinute)
    fun windDownTimeLabel(): String = "%02d:%02d".format(eveningWindDownHour, eveningWindDownMinute)
}

/**
 * Optional clinician-following ADHD routine support store (twice-daily reminders,
 * acknowledgement, sleep/wake tracking, evening wind-down).
 *
 * SAFETY: Never suggests changing medication dosage or timing.
 * PRIVACY: Notifications default to `VISIBILITY_PRIVATE` with generic lock-screen text.
 */
object MedicationRoutineStore {
    private const val PREFS_NAME = "kairos_medication_routine"
    private const val KEY_JSON = "med_routine_v1"
    const val CHANNEL_ID = "kairos_routine_private"
    const val LOCKSCREEN_GENERIC_TEXT = "Scheduled routine reminder"
    const val SAFETY_DISCLAIMER =
        "Follow only your clinician's prescribed schedule. Kairos never suggests dosage or timing changes."

    fun todayKey(nowMs: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))

    fun load(context: Context): MedicationRoutineConfig {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_JSON, null)
        if (raw.isNullOrBlank()) return MedicationRoutineConfig()
        return runCatching { fromJson(JSONObject(raw)) }.getOrDefault(MedicationRoutineConfig())
    }

    fun save(context: Context, config: MedicationRoutineConfig) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_JSON, toJson(config).toString())
            .apply()
    }

    fun acknowledgeDose(context: Context, isMorning: Boolean, nowMs: Long = System.currentTimeMillis()): MedicationRoutineConfig {
        val today = todayKey(nowMs)
        val cur = load(context)
        val next = if (isMorning) cur.copy(lastMorningAckDate = today) else cur.copy(lastAfternoonAckDate = today)
        save(context, next)
        return next
    }

    fun recordWakeTime(context: Context, nowMs: Long = System.currentTimeMillis()): MedicationRoutineConfig {
        val label = SimpleDateFormat("HH:mm", Locale.US).format(Date(nowMs))
        val next = load(context).copy(lastWakeTimeLabel = label)
        save(context, next)
        return next
    }

    fun recordSleepTime(context: Context, nowMs: Long = System.currentTimeMillis()): MedicationRoutineConfig {
        val label = SimpleDateFormat("HH:mm", Locale.US).format(Date(nowMs))
        val next = load(context).copy(lastSleepTimeLabel = label)
        save(context, next)
        return next
    }

    /** Returns privacy-safe notification title/body for lock screen vs unlocked display. */
    fun buildPrivacySafeNotificationContent(config: MedicationRoutineConfig, slotLabel: String): Pair<String, String> {
        return if (config.hideSensitiveOnLockScreen) {
            "Kairos Routine" to LOCKSCREEN_GENERIC_TEXT
        } else {
            "Kairos Routine Reminder" to "$slotLabel check-in (per your clinician's schedule)"
        }
    }

    fun postReminderNotification(context: Context, notificationId: Int, slotLabel: String) {
        val cfg = load(context)
        if (!cfg.enabled) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Routine Reminders", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Privacy-safe routine check-in notifications."
                    lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE
                }
            )
        }
        val (publicTitle, publicText) = "Kairos Routine" to LOCKSCREEN_GENERIC_TEXT
        val publicVersion = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(publicTitle)
            .setContentText(publicText)
            .build()

        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(if (cfg.hideSensitiveOnLockScreen) publicTitle else "Routine Check-In")
            .setContentText(if (cfg.hideSensitiveOnLockScreen) publicText else "$slotLabel reminder")
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(notificationId, notif) }
    }

    private fun toJson(c: MedicationRoutineConfig): JSONObject = JSONObject().apply {
        put("enabled", c.enabled)
        put("morningHour", c.morningHour)
        put("morningMinute", c.morningMinute)
        put("afternoonHour", c.afternoonHour)
        put("afternoonMinute", c.afternoonMinute)
        put("eveningWindDownHour", c.eveningWindDownHour)
        put("eveningWindDownMinute", c.eveningWindDownMinute)
        put("hideSensitiveOnLockScreen", c.hideSensitiveOnLockScreen)
        put("lastMorningAckDate", c.lastMorningAckDate)
        put("lastAfternoonAckDate", c.lastAfternoonAckDate)
        put("lastWakeTimeLabel", c.lastWakeTimeLabel)
        put("lastSleepTimeLabel", c.lastSleepTimeLabel)
    }

    private fun fromJson(o: JSONObject): MedicationRoutineConfig = MedicationRoutineConfig(
        enabled = o.optBoolean("enabled", false),
        morningHour = o.optInt("morningHour", 7).coerceIn(0, 23),
        morningMinute = o.optInt("morningMinute", 30).coerceIn(0, 59),
        afternoonHour = o.optInt("afternoonHour", 13).coerceIn(0, 23),
        afternoonMinute = o.optInt("afternoonMinute", 0).coerceIn(0, 59),
        eveningWindDownHour = o.optInt("eveningWindDownHour", 21).coerceIn(0, 23),
        eveningWindDownMinute = o.optInt("eveningWindDownMinute", 0).coerceIn(0, 59),
        hideSensitiveOnLockScreen = o.optBoolean("hideSensitiveOnLockScreen", true),
        lastMorningAckDate = o.optString("lastMorningAckDate", ""),
        lastAfternoonAckDate = o.optString("lastAfternoonAckDate", ""),
        lastWakeTimeLabel = o.optString("lastWakeTimeLabel", ""),
        lastSleepTimeLabel = o.optString("lastSleepTimeLabel", "")
    )
}
