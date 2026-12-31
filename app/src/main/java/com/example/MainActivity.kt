package com.example

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kairos.agent.KairosApplication
import com.kairos.agent.skills.MorningWakeupScheduler
import com.kairos.agent.ui.KairosApp
import com.kairos.agent.ui.KairosViewModel
import com.kairos.agent.ui.LiveAssistantOverlayService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class MainActivity : ComponentActivity() {
    private val _openStudyEvent = MutableStateFlow(0L)
    val openStudyEvent: StateFlow<Long> = _openStudyEvent.asStateFlow()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        val app = application as KairosApplication
        // Avoid redundant scheduling & service starts on rotation/recreation.
        if (savedInstanceState == null) {
            runCatching {
                MorningWakeupScheduler.scheduleDaily(
                    context = this,
                    hour = MorningWakeupScheduler.DEFAULT_HOUR,
                    minute = MorningWakeupScheduler.DEFAULT_MINUTE
                )
            }
            if (LiveAssistantOverlayService.canDrawOverlays(this)) {
                LiveAssistantOverlayService.start(this, requestPermissionIfMissing = false)
            }
        }
        handleNavigationIntent(intent)
        setContent {
            val vm: KairosViewModel = viewModel(
                factory = KairosViewModel.Factory(
                    preferencesRepository = app.container.preferencesRepository,
                    voiceCoordinator = app.container.voiceCoordinator,
                    appContext = app.applicationContext
                )
            )
            KairosApp(
                viewModel = vm,
                openStudyEvent = openStudyEvent
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNavigationIntent(intent)
    }

    private fun handleNavigationIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_STUDY_TAB, false) == true) {
            _openStudyEvent.value = System.currentTimeMillis()
            intent.removeExtra(EXTRA_OPEN_STUDY_TAB)
        }
    }

    /** Optional hook for a Settings/HUD toggle to grant overlay permission and start immediately. */
    fun startLiveOverlayOrRequestPermission() {
        LiveAssistantOverlayService.start(this, requestPermissionIfMissing = true)
    }

    companion object {
        const val EXTRA_OPEN_STUDY_TAB = "open_study_tab"
    }
}
