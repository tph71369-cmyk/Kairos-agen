package com.kairos.agent.brain

import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.ProviderOrderMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import java.util.Locale

data class ProviderStats(
    val providerId: String,
    val stage: String,
    val medianLatencyMs: Long,
    val successRate: Double,
    val sampleCount: Int,
    val modelTag: String = "",
    val autoDemoted: Boolean = false
)

/**
 * Tracks rolling median latency and success rate per (providerId, stage) for Phase 6d
 * adaptive ordering, auto-demotion of slow Groq gpt-oss models (>8s median), and hedged races.
 */
class ProviderLatencyTracker(
    private val windowSize: Int = 12,
    private val slowGroqMedianMs: Long = AgentConfig.GROQ_SLOW_MEDIAN_MS
) {
    private data class Sample(val latencyMs: Long, val ok: Boolean, val modelTag: String)

    private val lock = Any()
    private val samplesByKey = mutableMapOf<String, ArrayDeque<Sample>>()
    private val demotedNotes = mutableMapOf<String, String>()

    private fun key(providerId: String, stage: String): String = "${providerId.lowercase(Locale.US)}:${stage.lowercase(Locale.US)}"

    fun record(
        providerId: String,
        stage: String,
        latencyMs: Long,
        ok: Boolean,
        modelTag: String = ""
    ) {
        val k = key(providerId, stage)
        synchronized(lock) {
            val deque = samplesByKey.getOrPut(k) { ArrayDeque() }
            deque.addLast(Sample(latencyMs.coerceAtLeast(1L), ok, modelTag))
            while (deque.size > windowSize) deque.removeFirst()

            val stats = computeStatsLocked(providerId, stage, deque)
            if (isSlowGroqGptOss(providerId, stats.modelTag, stats.medianLatencyMs, stats.sampleCount)) {
                val secs = "%.1f".format(Locale.US, stats.medianLatencyMs / 1000.0)
                demotedNotes[k] = "Groq gpt-oss auto-demoted (median ${secs}s > ${slowGroqMedianMs / 1000}s)"
            } else if (demotedNotes.containsKey(k) && stats.medianLatencyMs <= slowGroqMedianMs) {
                demotedNotes.remove(k)
            }
        }
    }

    fun statsFor(providerId: String, stage: String): ProviderStats = synchronized(lock) {
        val deque = samplesByKey[key(providerId, stage)] ?: return ProviderStats(
            providerId = providerId,
            stage = stage,
            medianLatencyMs = 0L,
            successRate = 1.0,
            sampleCount = 0
        )
        computeStatsLocked(providerId, stage, deque)
    }

    fun activeDemotionNote(): String? = synchronized(lock) {
        demotedNotes.values.firstOrNull()
    }

    fun isDemoted(providerId: String, stage: String): Boolean = synchronized(lock) {
        val deque = samplesByKey[key(providerId, stage)] ?: return false
        val stats = computeStatsLocked(providerId, stage, deque)
        stats.autoDemoted
    }

    fun orderIds(
        availableIds: List<String>,
        mode: ProviderOrderMode,
        manualOrderCsv: String,
        stage: String
    ): List<String> {
        if (availableIds.size <= 1) return availableIds
        if (mode == ProviderOrderMode.MANUAL) {
            val desired = manualOrderCsv.split(",")
                .map { it.trim().lowercase(Locale.US) }
                .filter { it.isNotEmpty() }
            val byLower = availableIds.associateBy { it.lowercase(Locale.US) }
            val ordered = mutableListOf<String>()
            for (token in desired) {
                val matched = byLower[token] ?: byLower[normalizeProviderAlias(token)]
                matched?.let { if (it !in ordered) ordered.add(it) }
            }
            availableIds.forEach { if (it !in ordered) ordered.add(it) }
            return ordered
        }

        // AUTO mode: healthy & fast first, auto-demoted / low-success last; preserve original order on ties
        return synchronized(lock) {
            availableIds.withIndex().sortedWith(
                compareBy<IndexedValue<String>>(
                    { iv ->
                        val dq = samplesByKey[key(iv.value, stage)]
                        if (dq == null || dq.isEmpty()) 0
                        else {
                            val st = computeStatsLocked(iv.value, stage, dq)
                            when {
                                st.autoDemoted -> 2
                                st.sampleCount >= 3 && st.successRate < 0.4 -> 1
                                else -> 0
                            }
                        }
                    },
                    { iv ->
                        val dq = samplesByKey[key(iv.value, stage)]
                        if (dq == null || dq.isEmpty()) Long.MAX_VALUE / 2
                        else computeStatsLocked(iv.value, stage, dq).medianLatencyMs
                    },
                    { iv -> iv.index }
                )
            ).map { it.value }
        }
    }

    private fun computeStatsLocked(providerId: String, stage: String, deque: ArrayDeque<Sample>): ProviderStats {
        if (deque.isEmpty()) {
            return ProviderStats(providerId, stage, 0L, 1.0, 0)
        }
        val sorted = deque.map { it.latencyMs }.sorted()
        val mid = sorted.size / 2
        val median = if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2L
        val okCount = deque.count { it.ok }
        val rate = okCount.toDouble() / deque.size.toDouble()
        val lastModel = deque.lastOrNull { it.modelTag.isNotBlank() }?.modelTag.orEmpty()
        val demoted = isSlowGroqGptOss(providerId, lastModel, median, deque.size) ||
            (deque.size >= 3 && rate < 0.35)
        return ProviderStats(
            providerId = providerId,
            stage = stage,
            medianLatencyMs = median,
            successRate = rate,
            sampleCount = deque.size,
            modelTag = lastModel,
            autoDemoted = demoted
        )
    }

    private fun isSlowGroqGptOss(
        providerId: String,
        modelTag: String,
        medianMs: Long,
        sampleCount: Int
    ): Boolean {
        val isGroq = providerId.equals("groq_llm", ignoreCase = true)
        val isGptOss = modelTag.contains("gpt-oss", ignoreCase = true)
        return isGroq && isGptOss && sampleCount >= 1 && medianMs > slowGroqMedianMs
    }

    companion object {
        fun normalizeProviderAlias(raw: String): String = when (val clean = raw.trim().lowercase(Locale.US)) {
            "cerebras", "cerebras_llm" -> "cerebras_llm"
            "mistral", "mistral_llm" -> "mistral_llm"
            "groq", "groq_llm" -> "groq_llm"
            "gemini", "gemini_llm" -> "gemini_llm"
            "openrouter", "openrouter_llm", "or" -> "openrouter_llm"
            else -> clean
        }
    }
}

/**
 * Result wrapper for a hedged race between a primary and backup provider call.
 */
data class HedgeRaceResult<T>(
    val value: T,
    val winnerName: String,
    val hedged: Boolean,
    val attemptedProviders: List<String>,
    val elapsedMs: Long
)

/**
 * Starts [primaryCall] immediately. If it has not produced a valid response within [hedgeDelayMs],
 * starts [backupCall] in parallel. Returns the first valid response and cancels the slower call.
 */
suspend fun <T> runHedgedRace(
    primaryName: String,
    backupName: String?,
    hedgeDelayMs: Long = AgentConfig.HEDGE_DELAY_MS,
    isValid: (T) -> Boolean,
    primaryCall: suspend () -> T,
    backupCall: (suspend () -> T)? = null,
    onHedge: (primary: String, backup: String, winner: String, elapsedMs: Long) -> Unit = { _, _, _, _ -> },
    clockMs: () -> Long = { System.currentTimeMillis() }
): HedgeRaceResult<T> = coroutineScope {
    val startMs = clockMs()
    if (backupName == null || backupCall == null) {
        val out = primaryCall()
        return@coroutineScope HedgeRaceResult(
            value = out,
            winnerName = primaryName,
            hedged = false,
            attemptedProviders = listOf(primaryName),
            elapsedMs = (clockMs() - startMs).coerceAtLeast(1L)
        )
    }

    val primaryDeferred = CompletableDeferred<T>()
    val primaryJob = launch {
        runCatching { primaryCall() }
            .onSuccess { primaryDeferred.complete(it) }
            .onFailure { primaryDeferred.completeExceptionally(it) }
    }

    val timerDeferred = CompletableDeferred<Unit>()
    val timerJob = launch {
        delay(hedgeDelayMs.coerceAtLeast(1L))
        timerDeferred.complete(Unit)
    }

    // Wait for either primary completion OR hedge delay expiring
    val primaryFinishedFirst = select<Boolean> {
        primaryDeferred.onAwait { true }
        timerDeferred.onAwait { false }
    }

    if (primaryFinishedFirst) {
        timerJob.cancel()
        val pOut = primaryDeferred.await()
        if (isValid(pOut)) {
            return@coroutineScope HedgeRaceResult(
                value = pOut,
                winnerName = primaryName,
                hedged = false,
                attemptedProviders = listOf(primaryName),
                elapsedMs = (clockMs() - startMs).coerceAtLeast(1L)
            )
        }
        // Primary failed fast -> run backup immediately
        val bOut = backupCall()
        val winner = if (isValid(bOut)) backupName else primaryName
        val elapsed = (clockMs() - startMs).coerceAtLeast(1L)
        onHedge(primaryName, backupName, winner, elapsed)
        return@coroutineScope HedgeRaceResult(
            value = if (isValid(bOut)) bOut else bOut,
            winnerName = winner,
            hedged = true,
            attemptedProviders = listOf(primaryName, backupName),
            elapsedMs = elapsed
        )
    }

    // Hedge delay elapsed with no answer from primary -> launch backup in parallel!
    val backupDeferred = CompletableDeferred<T>()
    val backupJob = launch {
        runCatching { backupCall() }
            .onSuccess { backupDeferred.complete(it) }
            .onFailure { backupDeferred.completeExceptionally(it) }
    }

    val firstDone = select<Pair<String, T>> {
        primaryDeferred.onAwait { primaryName to it }
        backupDeferred.onAwait { backupName to it }
    }

    if (isValid(firstDone.second)) {
        if (firstDone.first == primaryName) backupJob.cancel() else primaryJob.cancel()
        val elapsed = (clockMs() - startMs).coerceAtLeast(1L)
        onHedge(primaryName, backupName, firstDone.first, elapsed)
        return@coroutineScope HedgeRaceResult(
            value = firstDone.second,
            winnerName = firstDone.first,
            hedged = true,
            attemptedProviders = listOf(primaryName, backupName),
            elapsedMs = elapsed
        )
    }

    // First finisher wasn't valid -> wait for the other provider
    val secondResult = if (firstDone.first == primaryName) {
        backupName to backupDeferred.await()
    } else {
        primaryName to primaryDeferred.await()
    }
    val elapsed = (clockMs() - startMs).coerceAtLeast(1L)
    val winner = if (isValid(secondResult.second)) secondResult.first else firstDone.first
    val value = if (isValid(secondResult.second)) secondResult.second else firstDone.second
    onHedge(primaryName, backupName, winner, elapsed)
    HedgeRaceResult(
        value = value,
        winnerName = winner,
        hedged = true,
        attemptedProviders = listOf(primaryName, backupName),
        elapsedMs = elapsed
    )
}
