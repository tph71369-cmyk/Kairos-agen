package com.kairos.agent

import android.app.Application
import android.os.Build
import com.kairos.agent.core.AppContainer
import com.kairos.agent.core.DebugLog
import com.kairos.agent.memory.MemoryConsolidationJobService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class KairosApplication : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        DebugLog.init(this)
        container = AppContainer(this)
        if (!"robolectric".equals(Build.FINGERPRINT, ignoreCase = true)) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                container.memoryRepository.ensureDefaultProfileCard()
            }
            runCatching { MemoryConsolidationJobService.scheduleNightly(this) }
        }
        DebugLog.info(
            "App",
            "Kairos Agent v${com.example.BuildConfig.VERSION_NAME} (code=${com.example.BuildConfig.VERSION_CODE}, id=${com.example.BuildConfig.APPLICATION_ID}) started"
        )
    }
}
