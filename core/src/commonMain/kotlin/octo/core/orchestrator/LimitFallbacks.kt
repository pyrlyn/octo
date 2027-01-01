package octo.core.orchestrator

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import octo.core.agent.AgentEvent
import octo.core.agent.AgentId
import octo.core.agent.StopReason
import octo.core.compare.AgentPick
import octo.core.task.Attachment
import octo.core.task.Task
import octo.core.terms.TermsGate
import kotlin.time.Clock

/** What a turn was asked, so the next agent can be asked the same when a usage limit cuts the turn short. */
internal data class TurnRequest(
    val text: String,
    val files: List<Attachment>,
    /** The notes that went out with the prompt; an agent that refused the turn never used them. */
    val handoffSummary: String?,
    val revertNote: String?,
) {
    /** With a message that was steered into the running turn. */
    fun plus(
        text: String,
        files: List<Attachment>,
    ) = copy(text = "${this.text}\n\n$text", files = this.files + files)
}

/** True when [this] ends a turn that the agent did not finish on its own. */
internal val AgentEvent.cutsTurnShort: Boolean
    get() =
        when (this) {
            is AgentEvent.TurnEnded -> stopReason == StopReason.Error
            is AgentEvent.Failed, is AgentEvent.Exited -> true
            else -> false
        }

/**
 * Who takes a task over when its agent hits a usage limit: the task's own picks, or [defaults]
 * from `config.json`. It remembers each limit seen in this run, per machine, because an agent is
 * signed in separately on each one.
 */
internal class LimitFallbacks(
    private val machines: Machines,
    private val terms: TermsGate,
    private val clock: Clock,
    private val defaults: List<AgentPick>,
) {
    /** When each limited agent can work again; null when the provider did not say. */
    private val limited = MutableStateFlow<Map<Pair<String?, AgentId>, Long?>>(emptyMap())

    fun limitHit(
        task: Task,
        resetsAtMs: Long?,
    ) = limited.update { it + (task.machine to task.agent to resetsAtMs) }

    /** The first pick that can take [task] over now, or null. */
    suspend fun next(task: Task): AgentPick? =
        (task.handoffFallbacks ?: defaults).firstOrNull {
            it.agent != task.agent && !isLimited(task.machine, it.agent) && canStart(task.machine, it.agent)
        }

    private fun isLimited(
        machine: String?,
        agent: AgentId,
    ): Boolean {
        val key = machine to agent
        val hit = limited.value
        val until = hit[key]
        return key in hit && (until == null || clock.now().toEpochMilliseconds() < until)
    }

    // Accepting a vendor's terms is the user's to do, so an agent still waiting for that is passed over.
    private suspend fun canStart(
        machine: String?,
        agent: AgentId,
    ): Boolean {
        val adapter = machines[machine].registry[agent]
        return adapter != null && terms.pending(adapter) == null && adapter.probe().installed
    }
}
