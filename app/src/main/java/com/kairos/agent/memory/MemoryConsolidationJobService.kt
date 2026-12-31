package com.kairos.agent.memory

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.kairos.agent.KairosApplication
import com.kairos.agent.core.DebugLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Nightly memory consolidation job run while charging via JobScheduler.
 * Zero extra dependencies required and survives device reboots.
 */
class MemoryConsolidationJobService : JobService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartJob(params: JobParameters?): Boolean {
        val app = application as? KairosApplication ?: return false
        scope.launch {
            runCatching {
                app.container.memoryRepository.consolidateNow()
            }.onFailure {
                DebugLog.error("ConsolidateJob", "Failed: ${it.message}")
            }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        scope.cancel()
        return true
    }

    companion object {
        private const val JOB_ID = 4201
        private const val PERIOD_MS = 24L * 60L * 60L * 1_000L

        fun scheduleNightly(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            if (scheduler.getPendingJob(JOB_ID) != null) return
            val info = JobInfo.Builder(
                JOB_ID,
                ComponentName(context, MemoryConsolidationJobService::class.java)
            )
                .setRequiresCharging(true)
                .setPeriodic(PERIOD_MS)
                .setPersisted(true)
                .build()
            val result = scheduler.schedule(info)
            DebugLog.info("ConsolidateJob", "Scheduled nightly consolidation (result=$result)")
        }
    }
}
