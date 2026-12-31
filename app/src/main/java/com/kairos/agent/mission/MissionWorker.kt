package com.kairos.agent.mission

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.kairos.agent.core.DebugLog
import java.util.concurrent.TimeUnit

/**
 * Persistent, resumable background Mission Worker powered by WorkManager.
 *
 * Complements existing MemoryConsolidationJobService and AlarmManager receivers
 * without replacing them. Respects user pauses, cancellations, approval gates,
 * and step-level checkpoints.
 */
class MissionWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val missionId = inputData.getString(KEY_MISSION_ID)?.trim().orEmpty()
        if (missionId.isEmpty()) return Result.failure()

        val mission = MissionStore.getById(applicationContext, missionId) ?: return Result.failure()
        if (mission.status == MissionStatus.PAUSED || mission.status == MissionStatus.CANCELLED) {
            return Result.success()
        }
        if (mission.status == MissionStatus.COMPLETED) {
            return Result.success()
        }

        val outcome = MissionOrchestrator.executeMission(applicationContext, missionId)
        return when (outcome) {
            MissionExecutionOutcome.COMPLETED,
            MissionExecutionOutcome.PAUSED,
            MissionExecutionOutcome.CANCELLED,
            MissionExecutionOutcome.WAITING_APPROVAL -> Result.success()
            MissionExecutionOutcome.RETRYABLE_FAILURE -> {
                DebugLog.warn("MissionWorker", "Scheduling WorkManager retry for $missionId")
                Result.retry()
            }
            MissionExecutionOutcome.FAILED -> Result.failure()
        }
    }

    companion object {
        const val KEY_MISSION_ID = "mission_id"
        private const val WORK_NAME_PREFIX = "kairos_mission_"

        fun uniqueWorkName(missionId: String): String = "$WORK_NAME_PREFIX$missionId"

        fun buildWorkRequest(mission: Mission): OneTimeWorkRequest {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(
                    if (mission.requiresNetwork) NetworkType.CONNECTED else NetworkType.NOT_REQUIRED
                )
                .setRequiresCharging(mission.requiresCharging)
                .build()
            val input = Data.Builder()
                .putString(KEY_MISSION_ID, mission.id)
                .build()
            return OneTimeWorkRequestBuilder<MissionWorker>()
                .setConstraints(constraints)
                .setInputData(input)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
                .addTag(WORK_NAME_PREFIX + mission.id)
                .addTag("kairos_missions")
                .build()
        }

        fun enqueueMissionWork(context: Context, mission: Mission): String? = runCatching {
            val request = buildWorkRequest(mission)
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                uniqueWorkName(mission.id),
                ExistingWorkPolicy.KEEP,
                request
            )
            request.id.toString()
        }.onFailure { err ->
            DebugLog.warn("MissionWorker", "WorkManager enqueue skipped: ${err.message}")
        }.getOrNull()

        fun cancelMissionWork(context: Context, missionId: String) {
            runCatching {
                WorkManager.getInstance(context.applicationContext)
                    .cancelUniqueWork(uniqueWorkName(missionId))
            }
        }
    }
}
