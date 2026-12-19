package com.openminis.app.ui.groups

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.openminis.app.MinisApp
import com.openminis.app.agent.groups.AgentGroup
import com.openminis.app.agent.groups.AgentGroupEngine
import com.openminis.app.agent.groups.AgentGroupLimits
import com.openminis.app.agent.groups.AgentGroupOrchestrator
import com.openminis.app.agent.groups.AgentGroupRepositoryProvider
import com.openminis.app.agent.groups.AgentGroupRules
import com.openminis.app.agent.groups.GroupBudget
import com.openminis.app.agent.groups.GroupTextRoute
import com.openminis.app.agent.groups.GroupMember
import com.openminis.app.agent.groups.GroupMessage
import com.openminis.app.agent.groups.GroupMessageQueue
import com.openminis.app.agent.groups.GroupRoutingMode
import com.openminis.app.agent.groups.GroupStatus
import com.openminis.app.agent.groups.GroupTask
import com.openminis.app.agent.groups.GroupTaskStatus
import com.openminis.app.agent.groups.GroupTurnEvent
import com.openminis.app.agent.groups.ProviderGroupMemberRunner
import com.openminis.app.data.model.SubAgentDefinition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class AgentGroupChatUiState(
    val groupId: String = "",
    val group: AgentGroup? = null,
    val messages: List<GroupMessage> = emptyList(),
    val roster: List<SubAgentDefinition> = emptyList(),
    val rosterNames: Map<String, String> = emptyMap(),
    /** Configured Model Groups as (id, name), for per-member model overrides. */
    val modelGroups: List<Pair<String, String>> = emptyList(),
    val loading: Boolean = true,
    val running: Boolean = false,
    val streamingSpeakerId: String? = null,
    val streamingSpeakerName: String = "",
    val streamingText: String = "",
    /** Follow-up messages sent while a round is running, oldest first. */
    val queued: List<String> = emptyList(),
    val notice: String? = null,
)

/** One group room: load/persist transcript, run turns through the orchestrator, edit settings/tasks. */
class AgentGroupChatViewModel(app: Application) : AndroidViewModel(app) {
    private val store = AgentGroupRepositoryProvider.get(app)
    private val repo = (app as MinisApp).providerRepository
    private val _state = MutableStateFlow(AgentGroupChatUiState())
    val state: StateFlow<AgentGroupChatUiState> = _state.asStateFlow()

    private val orchestrator by lazy {
        AgentGroupOrchestrator(
            store = store,
            runner = ProviderGroupMemberRunner(getApplication<Application>(), repo),
        )
    }

    private var turnJob: Job? = null

    /** Identity of the live turn loop; a cancelled loop that wakes late must not write over a newer one. */
    @Volatile
    private var turnToken: Any? = null
    private var savingSettings = false
    private val queue = GroupMessageQueue()

    private fun textModelGroups(): List<Pair<String, String>> = repo.config.value.modelGroups
        .filter { group -> repo.availableMemberEntries(group).any(GroupTextRoute::eligible) }
        .map { it.id to it.name }

    fun open(groupId: String) {
        if (groupId.isBlank()) return
        // A configuration change re-runs LaunchedEffect on the retained ViewModel; do not
        // wipe the live streaming state of a turn that is still in flight.
        val current = _state.value
        if (current.groupId == groupId && (current.running || turnJob?.isActive == true)) return
        val staleJob = if (current.groupId.isNotEmpty() && current.groupId != groupId) {
            // A retained ViewModel opening a different room must not let the old
            // room's turn keep writing its messages into the new room's state.
            turnToken = null
            queue.clear()
            turnJob.also { turnJob = null }
        } else null
        viewModelScope.launch(Dispatchers.IO) {
            // Wait for the old loop to unwind before loading the new room.
            staleJob?.cancelAndJoin()
            val roster = runCatching { repo.subAgents }.getOrDefault(emptyList())
            val names = roster.associate { it.id to it.name }
            val modelGroups = runCatching {
                textModelGroups()
            }.getOrDefault(emptyList())
            val group = runCatching { store.group(groupId) }.getOrNull()
            val messages = runCatching { store.messages(groupId) }.getOrDefault(emptyList())
            queue.clear()
            _state.value = AgentGroupChatUiState(
                groupId = groupId,
                group = group,
                messages = messages,
                roster = roster,
                rosterNames = names,
                modelGroups = modelGroups,
                loading = false,
            )
        }
    }

    fun send(rawText: String): Boolean {
        val snapshot = _state.value
        val group = snapshot.group ?: return false
        val text = rawText.trim()
        if (text.isEmpty()) return false
        if (savingSettings) return false
        if (group.status != GroupStatus.ACTIVE) {
            _state.update {
                it.copy(notice = "群组当前为${group.status.label}，请先恢复为进行中。")
            }
            return false
        }
        if (snapshot.running || turnJob?.isActive == true) {
            // Mira-style queue: a message sent mid-round waits for the next turn
            // instead of being dropped, and is picked up automatically when the
            // current round finishes normally.
            val accepted = queue.enqueue(text)
            _state.update {
                it.copy(
                    queued = queue.snapshot(),
                    notice = if (accepted) "已加入发送队列，本轮结束后自动发送。"
                    else "待发送队列已满（最多 ${AgentGroupLimits.QUEUE_MAX} 条），请稍后再发。",
                )
            }
            return accepted
        }
        startTurnLoop(text)
        return true
    }

    fun clearQueue() {
        queue.clear()
        _state.update { it.copy(queued = emptyList()) }
    }

    private fun startTurnLoop(firstText: String) {
        val snapshot = _state.value
        val groupId = snapshot.groupId
        val rosterNames = snapshot.rosterNames.ifEmpty {
            snapshot.roster.associate { it.id to it.name }
        }
        val token = Any()
        turnToken = token
        _state.update {
            it.copy(
                running = true,
                streamingSpeakerId = null,
                streamingSpeakerName = "",
                streamingText = "",
                notice = null,
            )
        }
        turnJob = viewModelScope.launch(Dispatchers.IO) {
            var next: String? = firstText
            while (next != null) {
                next = runTurn(groupId, next, rosterNames, token)
            }
        }
    }

    /** Runs one user turn; returns the next queued message when the loop should continue. */
    private suspend fun runTurn(
        groupId: String,
        text: String,
        rosterNames: Map<String, String>,
        token: Any,
    ): String? {
        if (turnToken !== token) return null
        _state.update {
            it.copy(streamingSpeakerId = null, streamingSpeakerName = "", streamingText = "")
        }
        // Coalesce fast stream deltas: publishing every token churns the whole chat
        // screen's Compose state; 60ms / 240 chars keeps streaming smooth.
        val pendingDelta = StringBuilder()
        var lastFlushNs = 0L
        fun flushDelta(speakerId: String) {
            if (pendingDelta.isEmpty()) return
            val chunk = pendingDelta.toString()
            pendingDelta.setLength(0)
            lastFlushNs = System.nanoTime()
            _state.update { s ->
                if (s.streamingSpeakerId == speakerId) s.copy(streamingText = s.streamingText + chunk) else s
            }
        }
        fun nextQueued(): String? {
            if (_state.value.group?.status != GroupStatus.ACTIVE) return null
            val next = queue.poll() ?: return null
            _state.update { it.copy(queued = queue.snapshot(), notice = null) }
            return next
        }
        return try {
            val result = orchestrator.sendUserMessage(groupId, text, rosterNames) { event ->
                when (event) {
                    is GroupTurnEvent.MessageAdded -> {
                        pendingDelta.setLength(0)
                        _state.update { s ->
                            val messages = if (s.messages.any { it.id == event.message.id }) s.messages
                            else s.messages + event.message
                            if (event.message.role == GroupMessage.ROLE_AGENT &&
                                event.message.speakerId == s.streamingSpeakerId
                            ) {
                                s.copy(
                                    messages = messages,
                                    streamingSpeakerId = null,
                                    streamingSpeakerName = "",
                                    streamingText = "",
                                )
                            } else {
                                s.copy(messages = messages)
                            }
                        }
                    }
                    is GroupTurnEvent.SpeakerStarted -> {
                        pendingDelta.setLength(0)
                        lastFlushNs = 0L
                        _state.update { s ->
                            s.copy(
                                streamingSpeakerId = event.speakerId,
                                streamingSpeakerName = event.speakerName,
                                streamingText = "",
                            )
                        }
                    }
                    is GroupTurnEvent.SpeakerDelta -> {
                        pendingDelta.append(event.delta)
                        val now = System.nanoTime()
                        if (pendingDelta.length >= 240 || now - lastFlushNs >= DELTA_FLUSH_INTERVAL_NS) {
                            flushDelta(event.speakerId)
                        }
                    }
                }
            }
            // stop() / pause() / a room switch may have retired this loop while the
            // call was in flight; a stale result must not clobber the new state.
            if (turnToken !== token) return null
            if (result == null) {
                queue.clear()
                _state.update {
                    it.copy(
                        queued = emptyList(),
                        running = false, streamingSpeakerId = null, streamingSpeakerName = "", streamingText = "",
                        notice = "群组不存在或已被删除。",
                    )
                }
                null
            } else {
                _state.update {
                    it.copy(
                        group = result.group,
                        messages = result.messages,
                        running = result.stoppedReason == null,
                        streamingSpeakerId = null,
                        streamingSpeakerName = "",
                        streamingText = "",
                        notice = result.stoppedReason,
                    )
                }
                // A round that stopped for a reason (budget, empty reply, error) does
                // not silently start the next queued message; it stays queued and the
                // next manual send resumes draining it.
                val next = if (result.stoppedReason == null) nextQueued() else null
                // The update above optimistically kept `running` true for a continued
                // loop; clear it when the queue is drained and the loop will exit.
                if (next == null) _state.update { it.copy(running = false) }
                next
            }
        } catch (e: CancellationException) {
            if (turnToken !== token) return null
            val group = runCatching { store.group(groupId) }.getOrNull()
            val messages = runCatching { store.messages(groupId) }.getOrDefault(_state.value.messages)
            _state.update {
                it.copy(
                    group = group ?: it.group,
                    messages = messages,
                    running = false,
                    streamingSpeakerId = null,
                    streamingSpeakerName = "",
                    streamingText = "",
                    notice = "已停止本轮。",
                )
            }
            null
        } catch (e: Throwable) {
            if (turnToken !== token) return null
            _state.update {
                it.copy(
                    running = false,
                    streamingSpeakerId = null,
                    streamingSpeakerName = "",
                    streamingText = "",
                    notice = e.message?.take(300) ?: "发送失败。",
                )
            }
            null
        }
    }

    fun stop() {
        // Retire the loop before cancelling it: its catch block then skips state
        // writes, so a message sent right after Stop starts a fresh loop without a
        // late "已停止本轮" overwriting the new turn.
        turnToken = null
        queue.clear()
        _state.update {
            it.copy(
                queued = emptyList(),
                running = false,
                streamingSpeakerId = null,
                streamingSpeakerName = "",
                streamingText = "",
                notice = "已停止本轮。",
            )
        }
        turnJob?.cancel()
        turnJob = null
    }

    /**
     * Pauses the group after the in-flight turn has actually stopped, so a late
     * cancellation write cannot race the status save and restore ACTIVE.
     */
    fun pause() {
        val groupId = _state.value.groupId
        val job = turnJob
        turnJob = null
        turnToken = null
        queue.clear()
        viewModelScope.launch(Dispatchers.IO) {
            job?.cancelAndJoin()
            val updated = runCatching {
                store.updateExisting(groupId) { AgentGroupRules.setStatus(it, GroupStatus.PAUSED) }
            }.getOrNull() ?: return@launch
            val messages = runCatching { store.messages(groupId) }.getOrDefault(_state.value.messages)
            _state.update {
                it.copy(
                    group = updated,
                    messages = messages,
                    running = false,
                    streamingSpeakerId = null,
                    streamingSpeakerName = "",
                    streamingText = "",
                    queued = emptyList(),
                    notice = "群组已暂停。",
                )
            }
        }
    }

    fun dismissNotice() {
        _state.update { it.copy(notice = null) }
    }

    fun updateGroup(
        name: String,
        goal: String,
        memo: String,
        routing: GroupRoutingMode,
        leadId: String?,
        members: List<GroupMember>,
        handoffLimit: Int,
        budget: GroupBudget,
        onDone: (String?) -> Unit = {},
    ) {
        if (savingSettings || _state.value.running || turnJob?.isActive == true) {
            onDone("请先停止本轮，或等待当前操作结束后再修改设置。")
            return
        }
        val groupId = _state.value.groupId
        savingSettings = true
        viewModelScope.launch {
            try {
                val outcome = withContext(Dispatchers.IO) {
                    runCatching {
                        val available = textModelGroups()
                        val edited = store.updateExisting(groupId) { current ->
                            val next = AgentGroupRules.editSettings(
                                current, name, goal, memo, routing, leadId, members, handoffLimit, budget,
                            )
                            require(next.members.all { seat ->
                                seat.modelGroupId == null || available.any { it.first == seat.modelGroupId }
                            }) { "有成员指定的模型组不可用，请重新选择文本模型组。" }
                            next
                        } ?: error("群组不存在。")
                        edited to available
                    }
                }
                outcome.getOrNull()?.let { (edited, available) ->
                    _state.update { it.copy(group = edited, modelGroups = available, notice = null) }
                }
                onDone(outcome.exceptionOrNull()?.let { it.message ?: "设置保存失败。" })
            } finally {
                savingSettings = false
            }
        }
    }

    fun setStatus(status: GroupStatus) {
        val groupId = _state.value.groupId
        viewModelScope.launch(Dispatchers.IO) {
            val updated = runCatching {
                store.updateExisting(groupId) { AgentGroupRules.setStatus(it, status) }
            }.getOrNull() ?: return@launch
            _state.update { it.copy(group = updated, notice = null) }
        }
    }

    fun addTask(title: String) {
        val groupId = _state.value.groupId
        val clean = title.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val outcome = runCatching {
                store.updateExisting(groupId) { AgentGroupEngine.putTask(it, GroupTask(title = clean)) }
            }
            outcome.getOrNull()?.let { updated -> _state.update { it.copy(group = updated) } }
            outcome.exceptionOrNull()?.message?.let { msg -> _state.update { it.copy(notice = msg) } }
        }
    }

    fun cycleTask(taskId: String) {
        val groupId = _state.value.groupId
        viewModelScope.launch(Dispatchers.IO) {
            val outcome = runCatching {
                store.updateExisting(groupId) { current ->
                    val task = current.tasks.firstOrNull { it.id == taskId } ?: return@updateExisting current
                    val next = when (task.status) {
                        GroupTaskStatus.TODO -> GroupTaskStatus.DOING
                        GroupTaskStatus.DOING -> GroupTaskStatus.DONE
                        GroupTaskStatus.DONE -> GroupTaskStatus.TODO
                    }
                    AgentGroupEngine.moveTask(current, taskId, next)
                }
            }
            outcome.getOrNull()?.let { updated -> _state.update { it.copy(group = updated) } }
        }
    }

    fun removeTask(taskId: String) {
        val groupId = _state.value.groupId
        viewModelScope.launch(Dispatchers.IO) {
            val outcome = runCatching {
                store.updateExisting(groupId) { AgentGroupEngine.removeTask(it, taskId) }
            }
            outcome.getOrNull()?.let { updated -> _state.update { it.copy(group = updated) } }
        }
    }

    /** Markdown export of the room as currently loaded, or null when no group is open. */
    fun exportMarkdown(): String? {
        val s = _state.value
        val group = s.group ?: return null
        return AgentGroupEngine.exportMarkdown(group, s.rosterNames, s.messages)
    }

    override fun onCleared() {
        turnJob?.cancel()
        super.onCleared()
    }

    companion object {
        const val MAX_MESSAGE_INPUT = AgentGroupLimits.MESSAGE_MAX
        private const val DELTA_FLUSH_INTERVAL_NS = 60_000_000L
    }
}
