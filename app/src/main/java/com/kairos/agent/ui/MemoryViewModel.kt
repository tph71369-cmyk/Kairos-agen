package com.kairos.agent.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.kairos.agent.memory.ConsolidationReport
import com.kairos.agent.memory.EpisodeEntity
import com.kairos.agent.memory.FactEntity
import com.kairos.agent.memory.MemoryRecallTrace
import com.kairos.agent.memory.MemoryRepository
import com.kairos.agent.memory.ProfileCardEntity
import com.kairos.agent.memory.SkillEntity
import com.kairos.agent.memory.SuggestionEntity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class MemoryViewModel(
    private val repository: MemoryRepository
) : ViewModel() {

    val facts: StateFlow<List<FactEntity>> = repository.facts
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val people: StateFlow<List<FactEntity>> = repository.people
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val episodes: StateFlow<List<EpisodeEntity>> = repository.episodes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val skills: StateFlow<List<SkillEntity>> = repository.skills
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val suggestions: StateFlow<List<SuggestionEntity>> = repository.suggestions
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val profileCard: StateFlow<ProfileCardEntity?> = repository.profileCard
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val lastRecallTrace: StateFlow<MemoryRecallTrace?> = repository.lastRecallTrace
    val lastConsolidation: StateFlow<ConsolidationReport?> = repository.lastConsolidation

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    fun dismissBanner() {
        _statusBanner.value = null
    }

    fun addFact(key: String, value: String, category: String, pinned: Boolean) {
        viewModelScope.launch {
            repository.rememberFact(key = key, value = value, category = category, pinned = pinned)
            _statusBanner.value = "Saved \"$key\"."
        }
    }

    fun updateFact(fact: FactEntity) {
        viewModelScope.launch {
            repository.updateFact(fact)
            _statusBanner.value = "Updated \"${fact.key}\"."
        }
    }

    fun togglePin(fact: FactEntity) {
        viewModelScope.launch { repository.togglePin(fact) }
    }

    fun deleteFact(id: Long) {
        viewModelScope.launch { repository.deleteFact(id) }
    }

    fun deleteEpisode(id: Long) {
        viewModelScope.launch { repository.deleteEpisode(id) }
    }

    fun deleteSkill(id: Long) {
        viewModelScope.launch { repository.deleteSkill(id) }
    }

    fun approveSuggestion(suggestion: SuggestionEntity) {
        viewModelScope.launch {
            repository.approveSuggestion(suggestion)
            _statusBanner.value = "Approved \"${suggestion.key}\"."
        }
    }

    fun dismissSuggestion(id: Long) {
        viewModelScope.launch { repository.dismissSuggestion(id) }
    }

    fun consolidateNow() {
        viewModelScope.launch {
            val report = repository.consolidateNow()
            _statusBanner.value = "Consolidated: merged ${report.mergedCount}, expired ${report.expiredCount}."
        }
    }

    fun clearAll() {
        viewModelScope.launch {
            repository.clearAllMemory()
            _statusBanner.value = "All memory cleared."
        }
    }

    suspend fun exportJson(): String = repository.exportToJson()

    fun importJson(raw: String) {
        viewModelScope.launch {
            runCatching {
                val count = repository.importFromJson(raw)
                _statusBanner.value = "Imported $count fact(s)."
            }.onFailure {
                _statusBanner.value = "Import failed: invalid JSON."
            }
        }
    }

    class Factory(private val repository: MemoryRepository) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return MemoryViewModel(repository) as T
        }
    }
}
