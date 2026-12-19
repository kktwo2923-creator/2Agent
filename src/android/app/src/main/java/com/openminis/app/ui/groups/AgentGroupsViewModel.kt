package com.openminis.app.ui.groups

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.openminis.app.MinisApp
import com.openminis.app.agent.groups.AgentGroup
import com.openminis.app.agent.groups.AgentGroupRepositoryProvider
import com.openminis.app.agent.groups.AgentGroupRules
import com.openminis.app.agent.groups.GroupBudget
import com.openminis.app.agent.groups.GroupMember
import com.openminis.app.agent.groups.GroupMessage
import com.openminis.app.agent.groups.GroupRoutingMode
import com.openminis.app.data.model.SubAgentDefinition
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class AgentGroupsUiState(
    val groups: List<AgentGroup> = emptyList(),
    val roster: List<SubAgentDefinition> = emptyList(),
    /** Newest message per group id, for chat-list style previews. */
    val previews: Map<String, GroupMessage> = emptyMap(),
    val loading: Boolean = true,
    val error: String? = null,
)

/** List screen state: groups on disk plus the live sub-agent roster. */
class AgentGroupsViewModel(app: Application) : AndroidViewModel(app) {
    private val store = AgentGroupRepositoryProvider.get(app)
    private val repo = (app as MinisApp).providerRepository
    private val _state = MutableStateFlow(AgentGroupsUiState())
    val state: StateFlow<AgentGroupsUiState> = _state.asStateFlow()

    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            val roster = runCatching { repo.subAgents }.getOrDefault(emptyList())
            val groups = runCatching { store.groups() }.getOrDefault(emptyList())
            // Tail reads: a preview must not pull a whole transcript into memory.
            val previews = groups.mapNotNull { group ->
                runCatching { store.lastMessage(group.id) }.getOrNull()?.let { group.id to it }
            }.toMap()
            _state.update { it.copy(groups = groups, roster = roster, previews = previews, loading = false) }
        }
    }

    fun createGroup(
        name: String,
        goal: String,
        memo: String,
        routing: GroupRoutingMode,
        leadId: String?,
        members: List<GroupMember>,
        handoffLimit: Int,
        budget: GroupBudget,
        onResult: (id: String?, error: String?) -> Unit,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val outcome = runCatching {
                val group = AgentGroupRules.create(
                    name = name,
                    goal = goal,
                    memo = memo,
                    routing = routing,
                    leadId = leadId,
                    members = members,
                    handoffLimit = handoffLimit,
                    budget = budget,
                )
                store.save(group)
                group.id
            }
            val groups = runCatching { store.groups() }.getOrDefault(_state.value.groups)
            val error = outcome.exceptionOrNull()?.message
            _state.update { it.copy(groups = groups, error = error, previews = previewsOf(groups)) }
            withContext(Dispatchers.Main) { onResult(outcome.getOrNull(), error) }
        }
    }

    fun deleteGroup(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val outcome = runCatching { store.delete(id) }
            val groups = runCatching { store.groups() }.getOrDefault(emptyList())
            _state.update {
                it.copy(
                    groups = groups,
                    previews = previewsOf(groups),
                    error = outcome.exceptionOrNull()?.message,
                )
            }
        }
    }

    private fun previewsOf(groups: List<AgentGroup>): Map<String, GroupMessage> =
        groups.mapNotNull { group ->
            runCatching { store.lastMessage(group.id) }.getOrNull()?.let { group.id to it }
        }.toMap()

    fun dismissError() {
        _state.update { it.copy(error = null) }
    }
}
