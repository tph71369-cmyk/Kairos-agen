package com.kairos.agent.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.kairos.agent.core.ChatMessage
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.HudStatus
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.core.OrbState
import com.kairos.agent.core.PersonaStyle
import com.kairos.agent.core.PreferencesRepository
import com.kairos.agent.core.SettingBoolKey
import com.kairos.agent.core.SettingStringKey
import com.kairos.agent.core.SttLanguage
import com.kairos.agent.core.WakeWordMode
import com.kairos.agent.memory.MemoryRepository
import com.kairos.agent.voice.SttEngineTestReport
import com.kairos.agent.voice.VoiceCoordinator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.json.JSONObject

class KairosViewModel(
    private val preferencesRepository: PreferencesRepository,
    private val voiceCoordinator: VoiceCoordinator,
    private val appContext: Context
) : ViewModel() {

    val settings: StateFlow<KairosSettings> = preferencesRepository.settings
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = KairosSettings()
        )

    val orbState: StateFlow<OrbState> = voiceCoordinator.orbState
    val liveCaption: StateFlow<String> = voiceCoordinator.liveCaption
    val messages: StateFlow<List<ChatMessage>> = voiceCoordinator.messages
    val isServiceActive: StateFlow<Boolean> = voiceCoordinator.isServiceActive
    val sttTestRunning: StateFlow<Boolean> = voiceCoordinator.sttTestRunning
    val sttTestReports: StateFlow<List<SttEngineTestReport>> = voiceCoordinator.sttTestReports
    val llmTestRunning: StateFlow<Boolean> = voiceCoordinator.llmTestRunning
    val llmTestReports: StateFlow<List<com.kairos.agent.brain.LlmEngineTestReport>> = voiceCoordinator.llmTestReports
    val micCalRunning: StateFlow<Boolean> = voiceCoordinator.micCalRunning
    val micCalStatus: StateFlow<String> = voiceCoordinator.micCalStatus
    val wakeTestRunning: StateFlow<Boolean> = voiceCoordinator.wakeTestRunning
    val wakeTestResult: StateFlow<String> = voiceCoordinator.wakeTestResult
    val voskStatus: StateFlow<String> = voiceCoordinator.voskManager.status
    val followUpRemainingSec: StateFlow<Int> = voiceCoordinator.wakeWordCoordinator.followUpRemainingSec
    val pendingTask: StateFlow<com.kairos.agent.brain.PendingTask?> = voiceCoordinator.pendingTask
    val dialogTestResults: StateFlow<List<com.kairos.agent.brain.DialogTestResult>> = voiceCoordinator.dialogTestResults
    val recordingCountdownSec: StateFlow<Int> = voiceCoordinator.recordingCountdownSec
    val recordingPrompt: StateFlow<String?> = voiceCoordinator.recordingPrompt
    val requestAudioFilePicker: StateFlow<Boolean> = voiceCoordinator.requestAudioFilePicker
    val routingTestResults: StateFlow<List<VoiceCoordinator.RoutingSampleResult>> = voiceCoordinator.routingTestResults
    val activeTtsModel: StateFlow<String> = voiceCoordinator.ttsChain.activeTtsModel
    val lastTtsError: StateFlow<String> = voiceCoordinator.ttsChain.lastTtsError

    val hudStatus: StateFlow<HudStatus> = combine(
        settings,
        voiceCoordinator.rateLimitManager.countdownsSec,
        voiceCoordinator.ttsChain.lastEngineUsed,
        voiceCoordinator.isPaused,
        voiceCoordinator.isServiceActive,
        voiceCoordinator.listener.liveDbFs,
        voiceCoordinator.sttChain.lastEngineUsed
    ) { arr ->
        val currentSettings = arr[0] as KairosSettings
        @Suppress("UNCHECKED_CAST")
        val cooldowns = arr[1] as Map<String, Int>
        val lastTts = arr[2] as String
        val paused = arr[3] as Boolean
        val active = arr[4] as Boolean
        val dbFs = arr[5] as Float
        val lastStt = arr[6] as String
        val quantizedDb = (kotlin.math.round(dbFs / 3f) * 3f).coerceIn(-60f, 0f)
        val quantizedLvl = (kotlin.math.round(voiceCoordinator.readAudioLevel() * 10f) / 10f).coerceIn(0f, 1f)
        HudStatus(
            micLevel = quantizedLvl,
            micDbFs = quantizedDb,
            sttEngine = lastStt.ifBlank { voiceCoordinator.sttChain.chainLabel(currentSettings) },
            ttsEngine = lastTts.ifBlank { voiceCoordinator.ttsChain.chainLabel() },
            isOnline = checkIsOnline(appContext),
            quotaCountdownSec = cooldowns.values.maxOrNull() ?: 0,
            quotaLabel = voiceCoordinator.rateLimitManager.primaryCooldownLabel(),
            memoryEnabled = currentSettings.memoryEnabled,
            isPaused = paused || !active
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = HudStatus(isOnline = checkIsOnline(appContext))
    )

    private val _composerText = MutableStateFlow("")
    val composerText: StateFlow<String> = _composerText.asStateFlow()

    init {
        voiceCoordinator.onPrefillComposer = { transcript ->
            _composerText.value = transcript
        }
    }

    private val _showDebugSheet = MutableStateFlow(false)
    val showDebugSheet: StateFlow<Boolean> = _showDebugSheet.asStateFlow()

    /** Read strictly inside Canvas draw phase without triggering recomposition. */
    fun readAudioLevel(): Float = voiceCoordinator.readAudioLevel()

    fun selectOrbState(state: OrbState) {
        voiceCoordinator.setOrbStatePreview(state)
        DebugLog.info("OrbSim", "Preview state -> ${state.name}")
    }

    fun toggleListeningService() {
        if (voiceCoordinator.isServiceActive.value) {
            voiceCoordinator.stopListeningService()
        } else {
            voiceCoordinator.startListeningService()
        }
    }

    fun togglePause() {
        if (!voiceCoordinator.isServiceActive.value) {
            voiceCoordinator.startListeningService()
        } else {
            voiceCoordinator.togglePause()
        }
    }

    fun triggerStop() {
        voiceCoordinator.triggerStop()
    }

    fun updateComposerText(value: String) {
        _composerText.value = value
    }

    fun sendMessage(rawText: String? = null) {
        val text = (rawText ?: _composerText.value).trim()
        if (text.isEmpty()) return
        _composerText.value = ""
        voiceCoordinator.submitTextTurn(text, speakReply = true, isAnswerChip = false)
    }

    fun sendChoiceAnswer(choice: String) {
        val text = choice.trim()
        if (text.isEmpty()) return
        voiceCoordinator.submitTextTurn(text, speakReply = true, isAnswerChip = true)
    }

    fun startNewConversation() {
        voiceCoordinator.startNewConversation(settings.value.effectiveAssistantName())
    }

    fun runPendingTaskNow() {
        voiceCoordinator.runPendingTaskNow()
    }

    fun cancelPendingTask() {
        voiceCoordinator.cancelPendingTask()
    }

    fun editPendingSlot(slotKey: String, value: String) {
        voiceCoordinator.editPendingSlot(slotKey, value)
    }

    fun attachAudioFileUri(uriString: String) {
        voiceCoordinator.attachAudioFileUri(uriString)
    }

    fun consumeAudioFilePickerRequest() {
        voiceCoordinator.consumeAudioFilePickerRequest()
    }

    fun runDialogTests() {
        voiceCoordinator.runDialogTests()
    }

    fun runRoutingTests() {
        voiceCoordinator.runRoutingTests()
    }

    fun undoLastChanges() {
        voiceCoordinator.undoLastChatChanges()
    }

    fun saveSkillFromGoal(goal: String) {
        viewModelScope.launch {
            voiceCoordinator.saveSkillFromGoal(goal)
        }
    }

    fun setDebugSheetVisible(visible: Boolean) {
        _showDebugSheet.value = visible
    }

    fun updateSettingString(key: SettingStringKey, value: String) {
        viewModelScope.launch { preferencesRepository.updateString(key, value) }
    }

    fun updateSettingBool(key: SettingBoolKey, value: Boolean) {
        viewModelScope.launch { preferencesRepository.updateBool(key, value) }
    }

    fun updatePersona(style: PersonaStyle) {
        viewModelScope.launch { preferencesRepository.updatePersona(style) }
    }

    fun updateWakeWordMode(mode: WakeWordMode) {
        viewModelScope.launch { preferencesRepository.updateWakeWordMode(mode) }
    }

    fun updateSttLanguage(language: SttLanguage) {
        viewModelScope.launch { preferencesRepository.updateSttLanguage(language) }
    }

    fun updateFollowUpWindowSec(seconds: Int) {
        viewModelScope.launch { preferencesRepository.updateFollowUpWindowSec(seconds) }
    }

    fun updateWakeIdleMinutes(minutes: Int) {
        viewModelScope.launch { preferencesRepository.updateWakeIdleMinutes(minutes) }
    }

    fun runSttEngineTest() {
        voiceCoordinator.runSttEngineTest()
    }

    fun runLlmEngineTest() {
        voiceCoordinator.runLlmEngineTest()
    }

    fun runWakeWordTest() {
        voiceCoordinator.runWakeWordTest()
    }

    fun runMicCalibration() {
        voiceCoordinator.runMicCalibration()
    }

    fun resetModelDefaults() {
        viewModelScope.launch { preferencesRepository.resetModelDefaults() }
    }

    fun clearTtsFailureCache() {
        voiceCoordinator.ttsChain.geminiEngine.clearFailureCache()
    }

    suspend fun buildBackupJson(memoryRepository: MemoryRepository): String {
        val memJson = memoryRepository.exportToJson()
        val base = JSONObject(preferencesRepository.exportBackupJson(memoryJson = memJson))
        base.put("tasks_backup", com.kairos.agent.tasks.TaskRepository.getInstance(appContext).exportJson())
        base.put("gesture_settings", com.kairos.agent.skills.GestureConfigStore.toJson(com.kairos.agent.skills.GestureConfigStore.load(appContext)))
        com.kairos.agent.core.BackupBundleCodec.enrichBackup(appContext, base)
        return base.toString(2)
    }

    suspend fun restoreBackupJson(rawJson: String, memoryRepository: MemoryRepository): String {
        val root = JSONObject(rawJson)
        val settingsCount = if (root.has("settings") || root.has("groq_api_key") || root.has("gemini_api_key") || root.has("openrouter_api_key")) {
            preferencesRepository.importSettingsJson(rawJson)
        } else 0
        val memoryObj = root.optJSONObject("memory")
        val factsImported = when {
            memoryObj != null -> memoryRepository.importFromJson(memoryObj.toString())
            root.has("facts") -> memoryRepository.importFromJson(rawJson)
            else -> 0
        }
        val tasksImported = root.optJSONObject("tasks_backup")?.let {
            com.kairos.agent.tasks.TaskRepository.getInstance(appContext).importJson(it)
        } ?: 0
        val gestureRestored = root.optJSONObject("gesture_settings")?.let {
            val loaded = com.kairos.agent.skills.GestureConfigStore.fromJson(it)
            com.kairos.agent.skills.GestureConfigStore.save(appContext, loaded)
            com.kairos.agent.skills.FrontGestureWatcher.reloadGestureSettings(appContext)
            true
        } ?: false
        val extSummary = com.kairos.agent.core.BackupBundleCodec.restoreExtensions(appContext, root)
        val extras = buildList {
            if (gestureRestored) add("gesture settings")
            addAll(extSummary.sectionsRestored)
        }
        val extraText = if (extras.isEmpty()) "." else ", plus ${extras.joinToString(", ")}."
        return "Restored v${extSummary.formatVersion} backup: $settingsCount settings, $factsImported memories, $tasksImported tasks$extraText"
    }

    private fun checkIsOnline(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)

    class Factory(
        private val preferencesRepository: PreferencesRepository,
        private val voiceCoordinator: VoiceCoordinator,
        private val appContext: Context
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return KairosViewModel(preferencesRepository, voiceCoordinator, appContext) as T
        }
    }
}
