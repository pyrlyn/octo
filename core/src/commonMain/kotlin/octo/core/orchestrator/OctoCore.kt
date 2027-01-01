package octo.core.orchestrator

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import octo.core.agent.AgentId
import octo.core.agent.PermissionMode
import octo.core.agent.RequestResponse
import octo.core.compare.AgentPick
import octo.core.git.TaskDiff
import octo.core.process.ProcessUsage
import octo.core.task.Layout
import octo.core.task.NewAttachment
import octo.core.task.NewTask
import octo.core.task.OctoState
import octo.core.task.TaskId
import octo.core.task.TaskPlace
import octo.core.task.TranscriptEntry

/** The only surface the UI uses; flow-based so a socket transport can serve it later. */
@Suppress(
    // Being the only surface, it grows with every screen; splitting it would give the UI a second door.
    "TooManyFunctions",
)
interface OctoCore {
    val state: StateFlow<OctoState>

    fun transcript(taskId: TaskId): Flow<List<TranscriptEntry>>

    /**
     * Creates the worktree and branch and starts the agent. Throws
     * [octo.core.terms.TermsNotAcknowledgedException] before touching the repository when the
     * agent's terms are still pending.
     */
    suspend fun createTask(request: NewTask): TaskId

    /** Branches of [repo] on [machine] (null for this computer) that a new task can start from. */
    suspend fun branches(
        repo: String,
        machine: String?,
    ): List<String>

    /**
     * Sends [text] to an idle agent. A busy agent is steered when its adapter can take the text
     * into the running turn; otherwise the text waits in [octo.core.task.Task.queue] and is sent
     * once the agent is idle. [attachments] are saved on the task's machine first; the agent gets
     * their paths, and pictures as well when its adapter takes them.
     */
    suspend fun sendPrompt(
        taskId: TaskId,
        text: String,
        attachments: List<NewAttachment> = emptyList(),
    )

    /** Replaces the text of a prompt that is still queued; throws when it was already sent. */
    suspend fun editQueued(
        taskId: TaskId,
        queuedId: Int,
        text: String,
    )

    /** Drops a queued prompt; one that was already sent is left alone. */
    suspend fun removeQueued(
        taskId: TaskId,
        queuedId: Int,
    )

    /**
     * Answers a request. [attachments], by question id, go only with [RequestResponse.Answers]:
     * they are saved on the task's machine and their paths added to that question's answer.
     */
    suspend fun respond(
        taskId: TaskId,
        requestId: String,
        response: RequestResponse,
        attachments: Map<String, List<NewAttachment>> = emptyMap(),
    )

    /**
     * A new task on a new branch that starts from this task's worktree as it is now, uncommitted
     * and untracked changes included, with the same agent and transcript. The agent forks its
     * own session when it can; otherwise the next prompt carries the conversation over.
     */
    suspend fun forkTask(taskId: TaskId): TaskId

    /**
     * Moves the task to [agent], optionally on [model]; the worktree and branch stay. The same
     * agent switches its model in place when it can. Otherwise a fresh session starts and the
     * next prompt goes out with a handoff built from the transcript. The old agent is stopped
     * before the new one starts; a second switch while one is under way throws
     * [HandoffInProgressException]. With [summary], a running idle agent first writes a summary
     * that goes out with the handoff; when it cannot, the transcript goes alone.
     */
    suspend fun switchAgent(
        taskId: TaskId,
        agent: AgentId,
        model: String?,
        summary: Boolean = false,
    )

    /**
     * Sets who takes the task over when its agent hits a usage limit, in order of preference;
     * null goes back to `handoffFallbacks` in `config.json`, and an empty list turns it off.
     */
    suspend fun setHandoffFallbacks(
        taskId: TaskId,
        fallbacks: List<AgentPick>?,
    )

    /**
     * The machines the task can move to with [moveTask] (null for this computer): those whose
     * `repos` in `config.json` map the task's repository to a clone there.
     */
    fun moveTargets(taskId: TaskId): List<String?> = emptyList()

    /**
     * Moves the task to [machine] with its branch and uncommitted work, into a new worktree there,
     * and deletes the old one. A fresh session starts there and the next prompt carries the
     * conversation over. A move that fails leaves the task where it was.
     */
    suspend fun moveTask(
        taskId: TaskId,
        machine: String?,
    ): Unit = throw UnsupportedOperationException("Moving tasks is not available")

    /**
     * Keeps [mode] on the task and switches a running agent to it; an agent that cannot switch in
     * place takes it on its next start, and one without the mode runs Supervised.
     */
    suspend fun setPermissionMode(
        taskId: TaskId,
        mode: PermissionMode,
    )

    /** Cancels the current turn; the agent keeps running. */
    suspend fun cancel(taskId: TaskId)

    /** Ends the agent process. */
    suspend fun stop(taskId: TaskId)

    /** Resumes the agent's own session when the adapter can, else starts a fresh one and says so. */
    suspend fun restart(taskId: TaskId)

    /** Starts a task waiting for a free slot at once, over its machine's limit; nothing otherwise. */
    suspend fun startNow(taskId: TaskId) = Unit

    /**
     * Stops the agent and forgets the task. The branch is always kept; a dirty worktree is only
     * deleted with [force], otherwise [WorktreeDirtyException] is thrown and nothing changes.
     */
    suspend fun removeTask(
        taskId: TaskId,
        deleteWorktree: Boolean,
        force: Boolean = false,
    )

    suspend fun diff(taskId: TaskId): TaskDiff

    /**
     * Brings the worktree's files back to the checkpoint on [ref] and forgets the later ones. The
     * agent's conversation is rolled back too when it can be; otherwise its next prompt says what
     * was reverted. Throws while a turn is running.
     */
    suspend fun revert(
        taskId: TaskId,
        ref: String,
    )

    suspend fun updateLayout(layout: Layout)

    /** Adds [warning] to [OctoState.warnings], for a problem found while Octo runs. */
    suspend fun warn(warning: String) = Unit

    /** Clears the "done" mark once the user has looked at the task. */
    suspend fun markSeen(taskId: TaskId)

    /** Pins, snoozes or settles the task, or puts it back among the active ones. */
    suspend fun setPlace(
        taskId: TaskId,
        place: TaskPlace,
    )

    /**
     * CPU and memory of each running agent on this computer, sampled every few seconds while
     * collected; a task on a remote machine or without a known process is left out.
     */
    val processUsage: Flow<Map<TaskId, ProcessUsage>>
}

/** No task has this id. */
class UnknownTaskException(
    id: TaskId,
) : IllegalArgumentException("No task '${id.value}'")

/** No registered adapter has this id, or its feature flag is off. */
class UnknownAgentException(
    id: AgentId,
) : IllegalArgumentException("Agent '${id.value}' is not available")

/** The call needs a running agent and the task has none. */
class TaskNotRunningException(
    id: TaskId,
) : IllegalStateException("Task '${id.value}' has no running agent")

/** The task already has a running agent. */
class AgentAlreadyRunningException(
    id: TaskId,
) : IllegalStateException("Task '${id.value}' already has a running agent")

/** A [OctoCore.switchAgent] call for this task is still under way. */
class HandoffInProgressException(
    id: TaskId,
) : IllegalStateException("Task '${id.value}' is already being handed to another agent")

/** The task's [worktree] has uncommitted changes the call would lose. */
class WorktreeDirtyException(
    id: TaskId,
    val worktree: String,
) : IllegalStateException("The worktree of task '${id.value}' has uncommitted changes: $worktree")
