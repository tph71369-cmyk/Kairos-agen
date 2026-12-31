package com.kairos.agent.device

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.app.SearchManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.telephony.SmsManager
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.kairos.agent.brain.AppMatchResult
import com.kairos.agent.brain.AppMatcher
import com.kairos.agent.core.DebugLog
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

data class ContactMatch(
    val displayName: String,
    val phoneNumber: String
)

data class SmsSendResult(
    val ok: Boolean,
    val status: String,
    val partsCount: Int = 1
)

/**
 * Intent-first device actions + ContactsContract lookup + SmsManager direct SMS with delivery callback.
 * Never changes ringer, DND, or STREAM_MUSIC volume unless explicitly requested by the user.
 */
object DeviceIntents {

    fun openApp(context: Context, packageName: String): Boolean = runCatching {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        DebugLog.info("Intents", "openApp($packageName)")
        true
    }.getOrElse {
        DebugLog.warn("Intents", "openApp failed: ${it.message}")
        false
    }

    /** Looks up contacts by display name or phone digits via ContactsContract. */
    fun lookupContacts(context: Context, query: String): List<ContactMatch> {
        val clean = query.trim()
        if (clean.isEmpty()) return emptyList()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }

        val matches = mutableListOf<ContactMatch>()
        val seenNumbers = mutableSetOf<String>()
        runCatching {
            val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            val selection = "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ? OR ${ContactsContract.CommonDataKinds.Phone.NUMBER} LIKE ?"
            val like = "%$clean%"
            context.contentResolver.query(uri, projection, selection, arrayOf(like, like), null)?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (cursor.moveToNext() && matches.size < 10) {
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty().trim() else ""
                    val num = if (numIdx >= 0) cursor.getString(numIdx).orEmpty().trim() else ""
                    val norm = num.filter { it.isDigit() }
                    if (norm.length >= 6 && seenNumbers.add(norm)) {
                        matches.add(ContactMatch(name.ifBlank { num }, num))
                    }
                }
            }
        }.onFailure {
            DebugLog.warn("Contacts", "lookupContacts failed: ${it.message}")
        }
        if (matches.isNotEmpty()) return matches

        // Fuzzy fallback (handles typos / Manglish spellings like "hamraz" vs "hamras")
        val qLower = clean.lowercase()
        val fuzzyRanked = mutableListOf<Pair<ContactMatch, Int>>()
        runCatching {
            val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                var scanned = 0
                while (cursor.moveToNext() && scanned < 400) {
                    scanned++
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty().trim() else ""
                    val num = if (numIdx >= 0) cursor.getString(numIdx).orEmpty().trim() else ""
                    val norm = num.filter { it.isDigit() }
                    if (name.isEmpty() || norm.length < 6 || !seenNumbers.add(norm)) continue
                    val score = fuzzyContactScore(qLower, name.lowercase())
                    if (score > 0) {
                        fuzzyRanked.add(ContactMatch(name, num) to score)
                    }
                }
            }
        }
        return fuzzyRanked.sortedByDescending { it.second }.take(5).map { it.first }
    }

    private fun fuzzyContactScore(query: String, candidate: String): Int {
        if (candidate == query) return 100
        if (candidate.startsWith(query)) return 85
        val tokens = candidate.split(Regex("""[\s._-]+""")).filter { it.isNotEmpty() }
        var best = 0
        for (tok in tokens) {
            if (tok.startsWith(query) || query.startsWith(tok)) {
                best = maxOf(best, 70)
            } else {
                val dist = editDistance(query, tok)
                val maxLen = maxOf(query.length, tok.length).coerceAtLeast(1)
                if (dist <= 2 && dist.toFloat() / maxLen <= 0.45f) {
                    best = maxOf(best, 60 - dist * 15)
                }
            }
        }
        return best
    }

    private fun editDistance(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        if (m == 0) return n
        if (n == 0) return m
        val prev = IntArray(n + 1) { it }
        val cur = IntArray(n + 1)
        for (i in 1..m) {
            cur[0] = i
            for (j in 1..n) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            System.arraycopy(cur, 0, prev, 0, n + 1)
        }
        return prev[n]
    }

    /**
     * Direct SMS via SmsManager with multipart splitting and real sent/delivery PendingIntent callbacks.
     * Requires android.permission.SEND_SMS.
     */
    suspend fun sendSmsDirect(
        context: Context,
        phoneNumber: String,
        message: String
    ): SmsSendResult {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return SmsSendResult(false, "SEND_SMS permission not granted — enable in Readiness.")
        }
        val cleanPhone = phoneNumber.trim()
        val cleanMsg = message.trim()
        if (cleanPhone.filter { it.isDigit() }.length < 6) {
            return SmsSendResult(false, "Invalid phone number: $phoneNumber")
        }
        if (cleanMsg.isEmpty()) {
            return SmsSendResult(false, "SMS message body is empty.")
        }

        val smsManager = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }
        } catch (t: Throwable) {
            return SmsSendResult(false, "SmsManager unavailable: ${t.message}")
        } ?: return SmsSendResult(false, "SmsManager unavailable on this device.")

        val parts = smsManager.divideMessage(cleanMsg)
        val sentAction = "com.kairos.agent.SMS_SENT_${System.nanoTime()}"
        val deliveredAction = "com.kairos.agent.SMS_DELIVERED_${System.nanoTime()}"
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        val appCtx = context.applicationContext
        val deliveryReceiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                val ok = resultCode == Activity.RESULT_OK
                DebugLog.info("SMS", "Delivery callback: ok=$ok code=$resultCode to=$cleanPhone")
                runCatching { appCtx.unregisterReceiver(this) }
            }
        }
        runCatching {
            val dFilter = IntentFilter(deliveredAction)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appCtx.registerReceiver(deliveryReceiver, dFilter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appCtx.registerReceiver(deliveryReceiver, dFilter)
            }
        }

        val sentResult = withTimeoutOrNull(12_000L) {
            suspendCancellableCoroutine<SmsSendResult> { cont ->
                val sentReceiver = object : BroadcastReceiver() {
                    private var received = 0
                    private var anyFailure: String? = null
                    override fun onReceive(c: Context?, intent: Intent?) {
                        received++
                        if (resultCode != Activity.RESULT_OK) {
                            anyFailure = smsErrorText(resultCode)
                        }
                        if (received >= parts.size) {
                            runCatching { appCtx.unregisterReceiver(this) }
                            if (cont.isActive) {
                                if (anyFailure == null) {
                                    cont.resume(SmsSendResult(true, "SMS sent (${parts.size} part${if (parts.size > 1) "s" else ""})", parts.size))
                                } else {
                                    cont.resume(SmsSendResult(false, "SMS failed: $anyFailure", parts.size))
                                }
                            }
                        }
                    }
                }
                val sFilter = IntentFilter(sentAction)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    appCtx.registerReceiver(sentReceiver, sFilter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    appCtx.registerReceiver(sentReceiver, sFilter)
                }
                cont.invokeOnCancellation {
                    runCatching { appCtx.unregisterReceiver(sentReceiver) }
                }

                try {
                    if (parts.size > 1) {
                        val sentIntents = ArrayList<PendingIntent>(parts.size)
                        val delIntents = ArrayList<PendingIntent>(parts.size)
                        for (i in parts.indices) {
                            sentIntents.add(PendingIntent.getBroadcast(appCtx, i, Intent(sentAction).setPackage(appCtx.packageName), flags))
                            delIntents.add(PendingIntent.getBroadcast(appCtx, 100 + i, Intent(deliveredAction).setPackage(appCtx.packageName), flags))
                        }
                        smsManager.sendMultipartTextMessage(cleanPhone, null, parts, sentIntents, delIntents)
                    } else {
                        val sentPi = PendingIntent.getBroadcast(appCtx, 0, Intent(sentAction).setPackage(appCtx.packageName), flags)
                        val delPi = PendingIntent.getBroadcast(appCtx, 1, Intent(deliveredAction).setPackage(appCtx.packageName), flags)
                        smsManager.sendTextMessage(cleanPhone, null, cleanMsg, sentPi, delPi)
                    }
                    DebugLog.info("SMS", "Dispatched SMS (${parts.size} part) to $cleanPhone")
                } catch (t: Throwable) {
                    runCatching { appCtx.unregisterReceiver(sentReceiver) }
                    runCatching { appCtx.unregisterReceiver(deliveryReceiver) }
                    if (cont.isActive) {
                        cont.resume(SmsSendResult(false, "SMS error: ${t.message}", parts.size))
                    }
                }
            }
        }

        return sentResult ?: SmsSendResult(false, "SMS send confirmation timed out (12s)", parts.size)
    }

    private fun smsErrorText(code: Int): String = when (code) {
        SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "Generic radio failure"
        SmsManager.RESULT_ERROR_NO_SERVICE -> "No cellular service"
        SmsManager.RESULT_ERROR_NULL_PDU -> "Null PDU"
        SmsManager.RESULT_ERROR_RADIO_OFF -> "Radio/airplane mode off"
        else -> "Error code $code"
    }

    fun isWhatsAppInstalled(context: Context): Boolean {
        val pm = context.packageManager
        return listOf("com.whatsapp", "com.whatsapp.w4b").any { pkg ->
            runCatching { pm.getPackageInfo(pkg, 0); true }.getOrDefault(false)
        }
    }

    /**
     * Opens a WhatsApp chat directly with an optional prefilled message.
     * Auto-prefixes country code 91 for 10-digit Indian phone numbers.
     */
    fun openWhatsAppChat(context: Context, rawPhone: String, message: String? = null): Boolean {
        val digitsOnly = rawPhone.filter { it.isDigit() }
        if (digitsOnly.isEmpty()) return false
        val normalized = if (digitsOnly.length == 10 && !rawPhone.trim().startsWith("+")) {
            "91$digitsOnly"
        } else {
            digitsOnly
        }
        val encodedText = if (!message.isNullOrBlank()) "&text=${Uri.encode(message)}" else ""
        val uri = Uri.parse("https://api.whatsapp.com/send?phone=$normalized$encodedText")

        val candidates = listOf("com.whatsapp", "com.whatsapp.w4b", null)
        for (pkg in candidates) {
            val ok = runCatching {
                val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (pkg != null) setPackage(pkg)
                }
                context.startActivity(intent)
                DebugLog.info("Intents", "openWhatsAppChat(phone=$normalized, pkg=${pkg ?: "any"})")
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    fun openTelegramChat(context: Context, rawUsername: String): Boolean {
        val handle = rawUsername
            .trim()
            .removePrefix("https://t.me/")
            .removePrefix("http://t.me/")
            .removePrefix("t.me/")
            .removePrefix("@")
            .trim()
        if (handle.isEmpty()) return false

        val uris = listOf(
            Uri.parse("tg://resolve?domain=$handle"),
            Uri.parse("https://t.me/$handle")
        )
        val packages = listOf("org.telegram.messenger", "org.telegram.messenger.web", "org.thunderdog.challegram", null)
        for (uri in uris) {
            for (pkg in packages) {
                val ok = runCatching {
                    val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        if (pkg != null) setPackage(pkg)
                    }
                    context.startActivity(intent)
                    DebugLog.info("Intents", "openTelegramChat(handle=$handle, pkg=${pkg ?: "any"})")
                    true
                }.getOrDefault(false)
                if (ok) return true
            }
        }
        return false
    }

    fun setAlarm(context: Context, hour: Int, minute: Int, label: String = "Kairos Alarm"): Boolean = runCatching {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
            putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        DebugLog.info("Intents", "setAlarm($hour:${minute.toString().padStart(2, '0')} \"$label\")")
        true
    }.getOrElse {
        DebugLog.warn("Intents", "setAlarm failed: ${it.message}")
        false
    }

    fun setTimer(context: Context, seconds: Int, label: String = "Kairos Timer"): Boolean = runCatching {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds.coerceAtLeast(1))
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        DebugLog.info("Intents", "setTimer(${seconds}s \"$label\")")
        true
    }.getOrElse {
        DebugLog.warn("Intents", "setTimer failed: ${it.message}")
        false
    }

    fun webSearch(context: Context, query: String, preferChrome: Boolean = false): Boolean {
        val clean = query.trim()
        if (clean.isEmpty()) return false
        val encoded = Uri.encode(clean)
        if (preferChrome) {
            val chromeOk = runCatching {
                val i = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=$encoded")).apply {
                    setPackage("com.android.chrome")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(i)
                true
            }.getOrDefault(false)
            if (chromeOk) {
                DebugLog.info("Intents", "webSearch(Chrome): \"$clean\"")
                return true
            }
        }
        val searchOk = runCatching {
            val i = Intent(Intent.ACTION_WEB_SEARCH).apply {
                putExtra(SearchManager.QUERY, clean)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(i)
            true
        }.getOrDefault(false)
        if (searchOk) return true
        return openUrl(context, "https://www.google.com/search?q=$encoded")
    }

    fun playMediaSearch(context: Context, query: String, appPackage: String? = null): Boolean {
        val clean = query.trim()
        if (clean.isEmpty()) return false
        if (appPackage?.contains("youtube", ignoreCase = true) == true) {
            val ytOk = runCatching {
                val i = Intent(Intent.ACTION_SEARCH).apply {
                    setPackage("com.google.android.youtube")
                    putExtra("query", clean)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(i)
                true
            }.getOrDefault(false)
            if (ytOk) return true
            return openUrl(context, "https://www.youtube.com/results?search_query=${Uri.encode(clean)}")
        }
        val ok = runCatching {
            val i = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                putExtra(SearchManager.QUERY, clean)
                if (!appPackage.isNullOrBlank()) setPackage(appPackage)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(i)
            true
        }.getOrDefault(false)
        if (ok) return true
        return openUrl(context, "https://www.youtube.com/results?search_query=${Uri.encode(clean)}")
    }

    fun openUrl(context: Context, rawUrl: String): Boolean = runCatching {
        val url = rawUrl.trim().let {
            if (it.contains("://") || it.startsWith("magnet:")) it else "https://$it"
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        DebugLog.info("Intents", "openUrl($url)")
        true
    }.getOrElse {
        DebugLog.warn("Intents", "openUrl failed: ${it.message}")
        false
    }

    /**
     * Sends a download URL (http/https/magnet/ftp) directly to an installed download manager
     * (1DM, 1DM+, 1DM Lite, ADM, ADM Pro) and copies it to clipboard first as backup.
     * Falls back to ACTION_VIEW if no dedicated download manager package is found.
     */
    fun openUrlInDownloadManager(
        context: Context,
        rawUrl: String,
        preferredAppHint: String? = null
    ): Pair<Boolean, String> {
        val url = rawUrl.trim().let {
            if (it.contains("://") || it.startsWith("magnet:")) it else "https://$it"
        }
        if (url.isBlank() || url == "https://") return false to "Empty URL"
        writeClipboard(context, url)

        val knownManagers = listOf(
            "idm.internet.download.manager.plus" to "1DM+",
            "idm.internet.download.manager" to "1DM",
            "idm.internet.download.manager.adm.lite" to "1DM Lite",
            "com.dv.adm.pay" to "ADM Pro",
            "com.dv.adm" to "ADM",
            "com.junkfood.seal" to "Seal",
            "com.deniscerri.ytdl" to "YTDLnis"
        )
        val pm = context.packageManager
        val hint = preferredAppHint?.trim()?.lowercase().orEmpty()
        val ordered = if (hint.isNotBlank()) {
            knownManagers.sortedByDescending { (pkg, label) ->
                label.lowercase().contains(hint) || pkg.lowercase().contains(hint)
            }
        } else {
            knownManagers
        }

        // First try matching installed download managers via ACTION_VIEW, then ACTION_SEND
        for ((pkg, label) in ordered) {
            val installed = runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess
            if (!installed) continue
            val viewed = runCatching {
                val i = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(i)
                true
            }.getOrDefault(false)
            if (viewed) {
                DebugLog.info("Intents", "openUrlInDownloadManager($label) via ACTION_VIEW ok")
                return true to "Sent link to $label (and copied to clipboard)"
            }
            val sent = runCatching {
                val i = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, url)
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(i)
                true
            }.getOrDefault(false)
            if (sent) {
                DebugLog.info("Intents", "openUrlInDownloadManager($label) via ACTION_SEND ok")
                return true to "Shared link to $label (and copied to clipboard)"
            }
        }

        // Try matching any other installed app containing hint
        if (hint.isNotBlank()) {
            val customMatch = AppMatcher.match(hint, AppMatcher.listLaunchableApps(context))
            if (customMatch is AppMatchResult.Exact) {
                val pkg = customMatch.app.packageName
                val ok = shareTextToApp(context, url, pkg)
                if (ok) return true to "Shared link to ${customMatch.app.label} (and copied to clipboard)"
                val opened = openApp(context, pkg)
                if (opened) return true to "Copied link & opened ${customMatch.app.label} — paste into its URL field"
            }
        }

        // Final fallback: system ACTION_VIEW chooser/handler
        val fallbackOk = openUrl(context, url)
        return if (fallbackOk) {
            true to "Copied link & opened via system handler (no 1DM/ADM detected)"
        } else {
            false to "Copied link to clipboard, but failed to launch downloader"
        }
    }

    /** Shares plain text or a URL directly to an app package (or system share sheet if package blank). */
    fun shareTextToApp(context: Context, text: String, packageName: String? = null): Boolean = runCatching {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            if (!packageName.isNullOrBlank()) setPackage(packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val target = if (packageName.isNullOrBlank()) {
            Intent.createChooser(intent, "Share via Kairos").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            intent
        }
        context.startActivity(target)
        DebugLog.info("Intents", "shareTextToApp(pkg=${packageName ?: "chooser"}) ok")
        true
    }.getOrElse {
        DebugLog.warn("Intents", "shareTextToApp failed: ${it.message}")
        false
    }

    /**
     * Shares an audio Uri (FileProvider or SAF content Uri) via ACTION_SEND with audio MIME type
     * and read URI permission grant. Uses WhatsApp package when specified; avoids unofficial jid extras.
     */
    fun shareAudioToApp(
        context: Context,
        audioUri: Uri,
        mimeType: String = "audio/mp4",
        packageName: String? = "com.whatsapp",
        allowChooserFallback: Boolean = true
    ): Boolean {
        val candidates = if (!packageName.isNullOrBlank()) {
            buildList {
                add(packageName)
                if (packageName == "com.whatsapp") add("com.whatsapp.w4b")
                if (allowChooserFallback) add(null)
            }.distinct()
        } else listOf(null)

        for (pkg in candidates) {
            val ok = runCatching {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = mimeType.ifBlank { "audio/mp4" }
                    putExtra(Intent.EXTRA_STREAM, audioUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (pkg != null) setPackage(pkg)
                }
                val launch = if (pkg == null) {
                    Intent.createChooser(intent, "Send voice message").apply {
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                } else intent
                context.startActivity(launch)
                DebugLog.info("Intents", "shareAudioToApp(mime=$mimeType, pkg=${pkg ?: "chooser"}) ok")
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        DebugLog.warn("Intents", "shareAudioToApp failed for $audioUri (mime=$mimeType, pkg=$packageName)")
        return false
    }

    fun openSettingsPanel(context: Context, action: String): Boolean = runCatching {
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        DebugLog.info("Intents", "openSettings($action)")
        true
    }.getOrElse {
        DebugLog.warn("Intents", "openSettings failed ($action): ${it.message}")
        false
    }

    fun openWifiSettings(context: Context): Boolean =
        openSettingsPanel(context, Settings.Panel.ACTION_WIFI) ||
            openSettingsPanel(context, Settings.ACTION_WIFI_SETTINGS)

    fun openHotspotSettings(context: Context): Boolean =
        runCatching {
            val intent = Intent().apply {
                setClassName("com.android.settings", "com.android.settings.TetherSettings")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrElse {
            openSettingsPanel(context, Settings.ACTION_WIRELESS_SETTINGS) ||
                openWifiSettings(context)
        }

    fun openBluetoothSettings(context: Context): Boolean =
        openSettingsPanel(context, Settings.ACTION_BLUETOOTH_SETTINGS)

    fun openDisplaySettings(context: Context): Boolean =
        openSettingsPanel(context, Settings.ACTION_DISPLAY_SETTINGS)

    fun openDialer(context: Context, phoneNumber: String? = null): Boolean = runCatching {
        val intent = if (!phoneNumber.isNullOrBlank()) {
            Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phoneNumber"))
        } else {
            Intent(Intent.ACTION_DIAL)
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    }.getOrDefault(false)

    fun openSms(context: Context, phoneNumber: String, body: String): Boolean = runCatching {
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$phoneNumber")).apply {
            putExtra("sms_body", body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true
    }.getOrDefault(false)

    fun draftEmail(
        context: Context,
        to: String = "",
        subject: String = "",
        body: String = ""
    ): Boolean = runCatching {
        val recipient = to.trim()
        val uri = if (recipient.isNotBlank()) Uri.parse("mailto:${Uri.encode(recipient)}") else Uri.parse("mailto:")
        val intent = Intent(Intent.ACTION_SENDTO, uri).apply {
            if (subject.isNotBlank()) putExtra(Intent.EXTRA_SUBJECT, subject)
            if (body.isNotBlank()) putExtra(Intent.EXTRA_TEXT, body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        DebugLog.info("Intents", "draftEmail(to=$recipient, subjectLen=${subject.length}, bodyLen=${body.length})")
        true
    }.getOrElse {
        DebugLog.warn("Intents", "draftEmail failed: ${it.message}")
        false
    }

    /**
     * Opens email compose strictly for an email address (never WhatsApp/SMS).
     * If [preferGmail] is true and Gmail is installed, targets Gmail directly.
     */
    fun openEmailComposeForSend(
        context: Context,
        toEmail: String,
        subject: String = "",
        body: String = "",
        preferGmail: Boolean = false
    ): Boolean {
        val recipient = com.kairos.agent.brain.MessageChannelPolicy.extractEmail(toEmail) ?: return false
        val uri = Uri.parse("mailto:${Uri.encode(recipient)}")
        if (preferGmail) {
            val gmailOk = runCatching {
                val intent = Intent(Intent.ACTION_SENDTO, uri).apply {
                    setPackage("com.google.android.gm")
                    if (subject.isNotBlank()) putExtra(Intent.EXTRA_SUBJECT, subject)
                    if (body.isNotBlank()) putExtra(Intent.EXTRA_TEXT, body)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                DebugLog.info("Intents", "openEmailComposeForSend via Gmail to=$recipient")
                true
            }.getOrDefault(false)
            if (gmailOk) return true
        }
        return draftEmail(context, to = recipient, subject = subject, body = body)
    }

    data class EventTiming(
        val startMs: Long,
        val endMs: Long,
        val allDay: Boolean,
        val displayLabel: String
    )

    /**
     * Resolves date hints ("today", "tomorrow") and optional time hints ("at 3 pm", "10:30", "19:00").
     * When no time is supplied, creates an all-day event (UTC midnight boundaries as required by Android CalendarContract).
     */
    fun resolveEventTiming(
        dateHint: String? = null,
        timeHint: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): EventTiming {
        val cleanDate = dateHint.orEmpty().trim().lowercase(java.util.Locale.US)
        val cleanTime = timeHint.orEmpty().trim().lowercase(java.util.Locale.US)
        val dayOffset = when {
            cleanDate.contains("day after tomorrow") -> 2
            cleanDate.contains("tomorrow") || cleanDate.contains("naale") || cleanDate.contains("നാളെ") -> 1
            else -> 0
        }
        val dateLabel = when (dayOffset) {
            2 -> "day after tomorrow"
            1 -> "tomorrow"
            else -> "today"
        }

        val timeMatch = Regex("""(\d{1,2})(?::(\d{2}))?\s*(am|pm)?""", RegexOption.IGNORE_CASE).find(cleanTime)
        val hasExplicitTime = timeMatch != null && (
            cleanTime.contains("am") || cleanTime.contains("pm") || cleanTime.contains(":") ||
                cleanTime.toIntOrNull() in 0..23
            )

        if (!hasExplicitTime) {
            val localCal = java.util.Calendar.getInstance().apply {
                timeInMillis = nowMs
                add(java.util.Calendar.DAY_OF_YEAR, dayOffset)
            }
            val year = localCal.get(java.util.Calendar.YEAR)
            val month = localCal.get(java.util.Calendar.MONTH)
            val day = localCal.get(java.util.Calendar.DAY_OF_MONTH)
            val utcStart = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply {
                clear()
                set(year, month, day, 0, 0, 0)
            }
            val startMs = utcStart.timeInMillis
            val endMs = startMs + 24L * 60L * 60L * 1000L
            return EventTiming(
                startMs = startMs,
                endMs = endMs,
                allDay = true,
                displayLabel = "$dateLabel, all-day"
            )
        }

        var hour = timeMatch.groupValues[1].toIntOrNull() ?: 9
        val minute = (timeMatch.groupValues[2].toIntOrNull() ?: 0).coerceIn(0, 59)
        val ap = timeMatch.groupValues[3].lowercase(java.util.Locale.US)
        if (ap == "pm" && hour < 12) hour += 12
        if (ap == "am" && hour == 12) hour = 0
        hour = hour.coerceIn(0, 23)

        val cal = java.util.Calendar.getInstance().apply {
            timeInMillis = nowMs
            add(java.util.Calendar.DAY_OF_YEAR, dayOffset)
            set(java.util.Calendar.HOUR_OF_DAY, hour)
            set(java.util.Calendar.MINUTE, minute)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val startMs = cal.timeInMillis
        val endMs = startMs + 60L * 60L * 1000L
        val displayTime = String.format(java.util.Locale.US, "%02d:%02d", hour, minute)
        return EventTiming(
            startMs = startMs,
            endMs = endMs,
            allDay = false,
            displayLabel = "$dateLabel at $displayTime"
        )
    }

    fun addCalendarEvent(
        context: Context,
        title: String,
        startMs: Long = System.currentTimeMillis() + 3_600_000L,
        endMs: Long = startMs + 3_600_000L,
        allDay: Boolean = false,
        location: String = "",
        description: String = ""
    ): Boolean = runCatching {
        val intent = Intent(Intent.ACTION_INSERT).apply {
            data = android.provider.CalendarContract.Events.CONTENT_URI
            putExtra(android.provider.CalendarContract.Events.TITLE, title.ifBlank { "Kairos Event" })
            putExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, startMs)
            putExtra(android.provider.CalendarContract.EXTRA_EVENT_END_TIME, endMs)
            putExtra(android.provider.CalendarContract.EXTRA_EVENT_ALL_DAY, allDay)
            if (location.isNotBlank()) putExtra(android.provider.CalendarContract.Events.EVENT_LOCATION, location)
            if (description.isNotBlank()) putExtra(android.provider.CalendarContract.Events.DESCRIPTION, description)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        DebugLog.info("Intents", "addCalendarEvent(title=\"$title\", allDay=$allDay, startMs=$startMs)")
        true
    }.getOrElse {
        DebugLog.warn("Intents", "addCalendarEvent failed: ${it.message}")
        false
    }

    data class CalendarInsertResult(
        val ok: Boolean,
        val eventId: Long?,
        val verified: Boolean,
        val detail: String
    )

    fun hasWriteCalendarPermission(context: Context): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.WRITE_CALENDAR
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    fun hasReadCalendarPermission(context: Context): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.READ_CALENDAR
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    fun findDefaultCalendarId(context: Context): Long? = runCatching {
        val projection = arrayOf(
            android.provider.CalendarContract.Calendars._ID,
            android.provider.CalendarContract.Calendars.IS_PRIMARY,
            android.provider.CalendarContract.Calendars.VISIBLE,
            android.provider.CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL
        )
        var fallbackId: Long? = null
        context.contentResolver.query(
            android.provider.CalendarContract.Calendars.CONTENT_URI,
            projection,
            null,
            null,
            null
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(android.provider.CalendarContract.Calendars._ID)
            val primaryIdx = cursor.getColumnIndex(android.provider.CalendarContract.Calendars.IS_PRIMARY)
            val visibleIdx = cursor.getColumnIndex(android.provider.CalendarContract.Calendars.VISIBLE)
            val accessIdx = cursor.getColumnIndex(android.provider.CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL)
            while (cursor.moveToNext()) {
                if (idIdx < 0) continue
                val id = cursor.getLong(idIdx)
                val access = if (accessIdx >= 0) cursor.getInt(accessIdx) else android.provider.CalendarContract.Calendars.CAL_ACCESS_OWNER
                if (access < android.provider.CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR) continue
                val isPrimary = primaryIdx >= 0 && cursor.getInt(primaryIdx) == 1
                val isVisible = visibleIdx < 0 || cursor.getInt(visibleIdx) == 1
                if (isPrimary && isVisible) return@runCatching id
                if (fallbackId == null && isVisible) fallbackId = id
                if (fallbackId == null) fallbackId = id
            }
        }
        fallbackId
    }.getOrElse {
        DebugLog.warn("Calendar", "findDefaultCalendarId failed: ${it.message}")
        null
    }

    /**
     * Inserts an event directly via CalendarContract (requires WRITE_CALENDAR) and reads it back
     * to verify it persisted.
     */
    fun insertAndVerifyCalendarEvent(
        context: Context,
        title: String,
        startMs: Long,
        endMs: Long,
        allDay: Boolean,
        description: String = "",
        location: String = ""
    ): CalendarInsertResult {
        if (!hasWriteCalendarPermission(context)) {
            return CalendarInsertResult(false, null, false, "WRITE_CALENDAR permission is not granted.")
        }
        val calId = findDefaultCalendarId(context)
            ?: return CalendarInsertResult(false, null, false, "No writable calendar found on this device.")
        return runCatching {
            val tz = if (allDay) "UTC" else java.util.TimeZone.getDefault().id
            val values = android.content.ContentValues().apply {
                put(android.provider.CalendarContract.Events.CALENDAR_ID, calId)
                put(android.provider.CalendarContract.Events.TITLE, title.ifBlank { "Kairos Event" })
                put(android.provider.CalendarContract.Events.DTSTART, startMs)
                put(android.provider.CalendarContract.Events.DTEND, endMs)
                put(android.provider.CalendarContract.Events.ALL_DAY, if (allDay) 1 else 0)
                put(android.provider.CalendarContract.Events.EVENT_TIMEZONE, tz)
                if (description.isNotBlank()) put(android.provider.CalendarContract.Events.DESCRIPTION, description)
                if (location.isNotBlank()) put(android.provider.CalendarContract.Events.EVENT_LOCATION, location)
            }
            val uri = context.contentResolver.insert(android.provider.CalendarContract.Events.CONTENT_URI, values)
                ?: return CalendarInsertResult(false, null, false, "CalendarProvider returned null when saving \"$title\".")
            val eventId = uri.lastPathSegment?.toLongOrNull()
            var readBackOk = false
            context.contentResolver.query(
                uri,
                arrayOf(
                    android.provider.CalendarContract.Events._ID,
                    android.provider.CalendarContract.Events.TITLE,
                    android.provider.CalendarContract.Events.DTSTART
                ),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val savedTitle = cursor.getString(1).orEmpty()
                    val savedStart = cursor.getLong(2)
                    readBackOk = savedTitle.equals(title.ifBlank { "Kairos Event" }, ignoreCase = true) && savedStart == startMs
                }
            }
            if (readBackOk) {
                DebugLog.info("Calendar", "Inserted and verified eventId=$eventId title=\"$title\"")
                CalendarInsertResult(true, eventId, true, "Saved calendar event \"$title\" and verified it exists (id=$eventId).")
            } else {
                DebugLog.warn("Calendar", "Inserted eventId=$eventId title=\"$title\" but read-back failed")
                CalendarInsertResult(true, eventId, false, "Inserted \"$title\" (id=$eventId) but could not verify by read-back.")
            }
        }.getOrElse {
            DebugLog.warn("Calendar", "insertAndVerifyCalendarEvent failed: ${it.message}")
            CalendarInsertResult(false, null, false, "Failed to save calendar event \"$title\": ${it.message}")
        }
    }

    fun verifyCalendarEventExists(
        context: Context,
        title: String,
        startMs: Long,
        endMs: Long
    ): Boolean {
        if (!hasReadCalendarPermission(context)) return false
        return runCatching {
            val windowStart = startMs - 86_400_000L
            val windowEnd = endMs + 86_400_000L
            val projection = arrayOf(
                android.provider.CalendarContract.Events.TITLE,
                android.provider.CalendarContract.Events.DTSTART
            )
            val selection = "${android.provider.CalendarContract.Events.DTSTART} >= ? AND ${android.provider.CalendarContract.Events.DTSTART} <= ?"
            val args = arrayOf(windowStart.toString(), windowEnd.toString())
            context.contentResolver.query(
                android.provider.CalendarContract.Events.CONTENT_URI,
                projection,
                selection,
                args,
                null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val foundTitle = cursor.getString(0).orEmpty().trim()
                    if (foundTitle.equals(title.trim(), ignoreCase = true)) return@runCatching true
                }
            }
            false
        }.getOrDefault(false)
    }

    /**
     * Drafts a WhatsApp message to the user's own chat (never auto-sends).
     * If [selfPhone] is supplied, opens wa.me/<digits>?text=... directly; otherwise opens WhatsApp share composer
     * so the user can pick "You" / self chat and review before sending.
     */
    fun draftWhatsAppToSelf(
        context: Context,
        message: String,
        selfPhone: String? = null
    ): Boolean {
        val cleanPhone = selfPhone?.filter { it.isDigit() }.orEmpty()
        if (cleanPhone.length >= 7) {
            return openWhatsAppChat(context, cleanPhone, message)
        }
        val pkgs = listOf("com.whatsapp", "com.whatsapp.w4b")
        for (pkg in pkgs) {
            val ok = runCatching {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, message)
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                DebugLog.info("Intents", "draftWhatsAppToSelf via ACTION_SEND pkg=$pkg")
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        return runCatching {
            val url = "https://api.whatsapp.com/send?text=${Uri.encode(message)}"
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            DebugLog.info("Intents", "draftWhatsAppToSelf via whatsapp send URL")
            true
        }.getOrElse {
            DebugLog.warn("Intents", "draftWhatsAppToSelf failed: ${it.message}")
            false
        }
    }

    fun openMapsNavigation(context: Context, destination: String): Boolean = runCatching {
        val uri = Uri.parse("google.navigation:q=${Uri.encode(destination)}")
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    }.getOrDefault(false)

    fun setTorch(context: Context, enabled: Boolean): Boolean = runCatching {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = cm.cameraIdList.firstOrNull() ?: return false
        cm.setTorchMode(cameraId, enabled)
        DebugLog.info("Intents", "Torch=$enabled")
        true
    }.getOrElse {
        DebugLog.warn("Intents", "Torch failed: ${it.message}")
        false
    }

    fun dispatchMediaKey(context: Context, keyCode: Int): Boolean = runCatching {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        DebugLog.info("Intents", "MediaKey=$keyCode")
        true
    }.getOrDefault(false)

    fun openLatestPhoto(context: Context): Boolean = runCatching {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/*")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        DebugLog.info("Intents", "openLatestPhoto via ACTION_VIEW images")
        true
    }.getOrElse {
        runCatching {
            val fallback = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_APP_GALLERY)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(fallback)
            DebugLog.info("Intents", "openLatestPhoto fallback CATEGORY_APP_GALLERY")
            true
        }.getOrElse { e ->
            DebugLog.warn("Intents", "openLatestPhoto failed: ${e.message}")
            false
        }
    }

    fun openDownloads(context: Context): Boolean = runCatching {
        val intent = Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        DebugLog.info("Intents", "openDownloads via ACTION_VIEW_DOWNLOADS")
        true
    }.getOrElse { e ->
        DebugLog.warn("Intents", "openDownloads failed: ${e.message}")
        false
    }

    fun readClipboard(context: Context): String = runCatching {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
    }.getOrDefault("")

    fun writeClipboard(context: Context, text: String) {
        runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Kairos", text))
        }
    }
}
