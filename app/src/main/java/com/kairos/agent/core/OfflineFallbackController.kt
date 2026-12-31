package com.kairos.agent.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class QueuedAiRequest(
    val id: Long,
    val prompt: String,
    val createdAtMs: Long
)

data class OfflineStatus(
    val isOffline: Boolean = false,
    val queuedRequests: List<QueuedAiRequest> = emptyList(),
    val statusLine: String = "Online"
)

/**
 * Smart Offline Fallback: detects lost connectivity quickly so AI calls never hang,
 * queues deferred prompts safely on-device, and switches user guidance to offline tools.
 */
object OfflineFallbackController {
    private const val PREFS = "kairos_offline_queue"
    private const val KEY_QUEUE = "queued_prompts"
    private const val MAX_QUEUE = 25

    private val _status = MutableStateFlow(OfflineStatus())
    val status: StateFlow<OfflineStatus> = _status.asStateFlow()

    fun isNetworkAvailable(context: Context): Boolean = runCatching {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(false)

    fun refresh(context: Context): OfflineStatus {
        val online = isNetworkAvailable(context)
        val queue = loadQueue(context)
        val line = if (online) {
            if (queue.isEmpty()) "Online" else "Online • ${queue.size} queued prompt(s)"
        } else {
            "Offline — local tools ready (${queue.size} queued)"
        }
        val next = OfflineStatus(isOffline = !online, queuedRequests = queue, statusLine = line)
        _status.value = next
        return next
    }

    fun enqueuePrompt(context: Context, prompt: String, nowMs: Long = System.currentTimeMillis()): Int {
        val clean = prompt.trim().take(500)
        if (clean.isEmpty()) return loadQueue(context).size
        val next = (loadQueue(context) + QueuedAiRequest(nowMs, clean, nowMs)).takeLast(MAX_QUEUE)
        saveQueue(context, next)
        _status.value = _status.value.copy(
            queuedRequests = next,
            statusLine = if (_status.value.isOffline) "Offline — ${next.size} queued" else "Online • ${next.size} queued"
        )
        return next.size
    }

    fun popAllQueued(context: Context): List<QueuedAiRequest> {
        val cur = loadQueue(context)
        saveQueue(context, emptyList())
        _status.value = _status.value.copy(queuedRequests = emptyList(), statusLine = if (_status.value.isOffline) "Offline" else "Online")
        return cur
    }

    private fun loadQueue(context: Context): List<QueuedAiRequest> = runCatching {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_QUEUE, "[]") ?: "[]"
        val arr = JSONArray(raw)
        buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(QueuedAiRequest(o.optLong("id"), o.optString("p"), o.optLong("ts")))
            }
        }
    }.getOrDefault(emptyList())

    private fun saveQueue(context: Context, items: List<QueuedAiRequest>) {
        val arr = JSONArray()
        items.forEach { arr.put(JSONObject().put("id", it.id).put("p", it.prompt).put("ts", it.createdAtMs)) }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_QUEUE, arr.toString()).apply()
    }
}
