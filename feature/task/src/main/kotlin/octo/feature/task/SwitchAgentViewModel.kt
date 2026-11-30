package octo.feature.task

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import octo.core.agent.AgentId
import octo.core.agent.MODEL_OPTION
import octo.core.orchestrator.AgentCatalog
import octo.core.orchestrator.AgentInfo
import octo.core.orchestrator.OctoCore
import octo.core.status.AgentStatus
import octo.core.task.TaskId
import octo.feature.common.TermsNotice
import octo.feature.common.acceptAndRetry
import octo.feature.common.action
import octo.feature.common.childScope
import octo.feature.common.userMessage

data class SwitchAgentUiState(
    val agents: List<AgentInfo> = emptyList(),
    val loading: Boolean = true,
    val current: AgentId? = null,
    val currentModel: String = "",
    val agent: AgentId? = null,
    /** Empty leaves the choice to the agent. */
    val model: String = "",
    /** The task's agent is running and idle, so it can write a summary before it goes. */
    val canSummarize: Boolean = false,
    val summary: Boolean = false,
    val switching: Boolean = false,
    val done: Boolean = false,
    val terms: TermsNotice? = null,
    val error: String? = null,
) {
    val selectedAgent: AgentInfo? get() = agents.firstOrNull { it.id == agent }

    /** A model switch stays in the running session; anything else hands the conversation over. */
    val handsOver: Boolean get() = agent != current

    val canSwitch: Boolean
        get() =
            !switching && selectedAgent?.probe?.installed == true &&
                (agent != current || model.trim() != currentModel)
}

/** Moves a task to another agent or model; the worktree and branch stay. */
class SwitchAgentViewModel(
    private val core: OctoCore,
    private val catalog: AgentCatalog,
    private val taskId: TaskId,
    private val parent: CoroutineScope,
) {
    private val scope = parent.childScope()
    private val mutable = MutableStateFlow(SwitchAgentUiState())
    val state: StateFlow<SwitchAgentUiState> = mutable.asStateFlow()

    init {
        val task = core.state.value[taskId]?.task
        val model = task?.options?.get(MODEL_OPTION).orEmpty()
        val idle = core.state.value[taskId]?.let { it.status == AgentStatus.Idle && it.limit == null } == true
        mutable.update {
            it.copy(
                current = task?.agent,
                currentModel = model,
                agent = task?.agent,
                model = model,
                canSummarize = idle,
                summary = idle,
            )
        }
        scope.action(::fail) {
            val agents = catalog.agents(task?.machine)
            mutable.update { it.copy(agents = agents, loading = false) }
        }
    }

    // Another agent's model name means nothing to the new one, so the field starts empty there.
    fun selectAgent(id: AgentId) =
        mutable.update { it.copy(agent = id, model = if (id == it.current) it.currentModel else "") }

    fun editModel(value: String) = mutable.update { it.copy(model = value) }

    fun toggleSummary() = mutable.update { it.copy(summary = !it.summary) }

    fun switch() {
        val s = state.value.takeIf { it.canSwitch } ?: return
        val agent = s.selectedAgent ?: return
        mutable.update { it.copy(switching = true, error = null) }
        // Closing the dialog must not cut a switch short with the old agent stopped and the new one not started.
        parent.action(::fail) {
            catalog.pendingTerms(agent.id)?.let { terms ->
                mutable.update { it.copy(switching = false, terms = TermsNotice(agent, terms)) }
                return@action
            }
            // Only a fresh session needs it; a model switch in place keeps the conversation.
            val summary = s.summary && s.canSummarize && s.handsOver
            core.switchAgent(taskId, agent.id, s.model.trim().ifEmpty { null }, summary)
            mutable.update { it.copy(switching = false, done = true) }
        }
    }

    fun acceptTerms() {
        val notice = state.value.terms ?: return
        mutable.update { it.copy(terms = null) }
        scope.acceptAndRetry(catalog, notice, ::fail) { switch() }
    }

    fun declineTerms() = mutable.update { it.copy(terms = null) }

    fun close() = scope.cancel()

    private fun fail(e: Exception) =
        mutable.update { it.copy(loading = false, switching = false, error = e.userMessage) }
}
