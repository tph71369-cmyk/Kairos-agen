package com.kairos.agent.core

import java.util.concurrent.ConcurrentHashMap

data class CachedSelectorEntry(
    val skillKey: String,
    val label: String,
    val resourceId: String = "",
    val boundsLeft: Int = 0,
    val boundsTop: Int = 0,
    val boundsRight: Int = 0,
    val boundsBottom: Int = 0,
    val savedAtMs: Long = System.currentTimeMillis()
)

/**
 * Lightweight in-memory selector/bounds cache for repeat skills (TelegramTo1DmSkill,
 * Spotify, WhatsApp) to cut redundant tree scans, retries, and LLM tokens.
 */
object SkillSelectorCache {
    private const val MAX_AGE_MS = 30 * 60_000L // 30 minutes
    private val cache = ConcurrentHashMap<String, CachedSelectorEntry>()

    fun put(
        skillKey: String,
        label: String,
        resourceId: String = "",
        boundsLeft: Int = 0,
        boundsTop: Int = 0,
        boundsRight: Int = 0,
        boundsBottom: Int = 0
    ) {
        if (skillKey.isBlank() || (label.isBlank() && resourceId.isBlank())) return
        cache[skillKey] = CachedSelectorEntry(
            skillKey = skillKey,
            label = label,
            resourceId = resourceId,
            boundsLeft = boundsLeft,
            boundsTop = boundsTop,
            boundsRight = boundsRight,
            boundsBottom = boundsBottom
        )
    }

    fun get(skillKey: String, nowMs: Long = System.currentTimeMillis()): CachedSelectorEntry? {
        val entry = cache[skillKey] ?: return null
        if (nowMs - entry.savedAtMs > MAX_AGE_MS) {
            cache.remove(skillKey)
            return null
        }
        return entry
    }

    fun remove(skillKey: String) {
        cache.remove(skillKey)
    }

    fun clear() {
        cache.clear()
    }
}
