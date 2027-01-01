package octo.core.orchestrator

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import octo.core.agent.AdapterRegistry
import octo.core.agent.AgentEvent
import octo.core.agent.AgentId
import octo.core.agent.AgentSession
import octo.core.agent.AgentSessionRef
import octo.core.agent.Capability
import octo.core.agent.MODEL_OPTION
import octo.core.agent.PermissionMode
import octo.core.agent.RequestResponse
import octo.core.agent.Role
import octo.core.agent.SessionSpec
import octo.core.agent.SessionStats
import octo.core.agent.StopReason
import octo.core.compare.AgentPick
import octo.core.git.TaskDiff
import octo.core.git.Workspace
import octo.core.handoff.Handoff
import octo.core.messaging.McpProvider
import octo.core.persist.StateStore
import octo.core.process.ProcessMonitor
import octo.core.process.ProcessUsage
import octo.core.process.usage
import octo.core.status.AgentState
import octo.core.status.AgentStatus
import octo.core.task.Attachment
import octo.core.task.Layout
import octo.core.task.NewAttachment
import octo.core.task.NewTask
import octo.core.task.OctoState
import octo.core.task.Task
import octo.core.task.TaskId
import octo.core.task.TaskPlace
import octo.core.task.TaskView
import octo.core.task.Transcript
import octo.core.task.TranscriptEntry
import octo.core.terms.TermsGate
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock

/**
 * Runs tasks: one worktree, one agent session and one supervisor job per task, so a crash in
 * one agent never reaches another. Lifecycle calls for the same task are serialized; different
 * tasks never wait on each other.
 */
@Suppress(
    // It implements the whole of OctoCore, so it carries that interface's size.
    "TooManyFunctions",
    "LargeClass",
)
class Orchestrator private constructor(
    private val machines: Machines,
    store: StateStore,
    private val terms: TermsGate,
    private val scope: CoroutineScope,
    private val newId: () -> String,
    private val mcp: McpProvider?,
    private val processes: ProcessMonitor?,
    private val defaultPermissionMode: PermissionMode,
    worktreeSetup: Map<String, String>,
    private val clock: Clock,
    recordCheckpoints: Boolean,
    agentLimits: Map<String?, Int>,
    relay: String,
    compactIdle: Long?,
    handoffFallbacks: List<AgentPick>?,
) : OctoCore {
    private val mutableState = MutableStateFlow(OctoState())
    private val transcripts = MutableStateFlow<Map<TaskId, List<TranscriptEntry>>>(emptyMap())
    private val runtimes = MutableStateFlow<Map<TaskId, Runtime>>(emptyMap())
    private val locks = MutableStateFlow<Map<TaskId, Mutex>>(emptyMap())
    private val handoffs = MutableStateFlow<Set<TaskId>>(emptySet())
    private val saver = StateSaver(store, ::warn)
    private val starts =
        StartQueue(agentLimits, scope, mutableState, ::withTask, { running(it) != null }) {
            launchAgent(it.id, it.resume, it.forkFrom)
        }
    private val setup = WorktreeSetup(worktreeSetup, transcripts) { machines[it.machine].workspace }
    private val attached = TaskAttachments(machines, transcripts)
    private val checkpoints =
        Checkpoints(recordCheckpoints, mutableState, transcripts, attached) { machines[it.machine].workspace }
    private val move = TaskMove(machines, relay)
    private val queues = PromptQueues(mutableState, MAX_QUEUED)
    private val compaction = compactIdle?.let { IdleCompaction(clock, it) }
    private val fallbacks = handoffFallbacks?.let { LimitFallbacks(machines, terms, clock, it) }

    override val state: StateFlow<OctoState> = mutableState.asStateFlow()

    override fun transcript(taskId: TaskId): Flow<List<TranscriptEntry>> =
        transcripts
            .map {
                it[taskId].orEmpty()
            }.distinctUntilChanged()

    override suspend fun createTask(request: NewTask): TaskId {
        val parent = request.parentId?.let { view(it).task }
        val machine = machines[request.machine]
        val adapter = machine.adapter(request.agent)
        terms.requireAcknowledged(adapter)
        val elsewhere = parent?.takeIf { it.machine != request.machine }
        val repo = machine.workspace.repoRoot(elsewhere?.let { move.repo(it, request.machine) } ?: request.repo)
        val mode = request.permissionMode ?: defaultPermissionMode
        val id = uniqueId()
        val slug = slug(request.title, id)
        val worktree = machine.worktree(repo, slug)
        val branch = "$BRANCH_PREFIX$slug"
        machine.workspace.createWorktree(repo, worktree, branch, request.baseRef)
        val task =
            Task(
                id,
                request.title,
                repo,
                worktree,
                branch,
                request.baseRef,
                request.agent,
                request.options,
                machine = request.machine,
                permissionMode = parent?.let { mode.atMost(it.permissionMode) } ?: mode,
                parentId = parent?.id,
                group = request.group,
                activeAtMs = nowMs(),
            )
        mutableState.update { it.copy(tasks = it.tasks + TaskView(task, AgentStatus.Starting)) }
        withTask(id) {
            if (setUp(id)) startAgent(id, resume = false)
            if (request.prompt != null || request.attachments.isNotEmpty()) {
                firstPrompt(id, request.prompt.orEmpty(), request.attachments)
            }
        }
        return id
    }

    override suspend fun branches(
        repo: String,
        machine: String?,
    ) = machines[machine].workspace.branches(repo)

    override suspend fun forkTask(taskId: TaskId): TaskId {
        val parent = view(taskId).task
        val machine = machines[parent.machine]
        val adapter = machine.adapter(parent.agent)
        terms.requireAcknowledged(adapter)
        val id = uniqueId()
        val title = "${parent.title} (fork)"
        val slug = slug(title, id)
        val worktree = machine.worktree(parent.repo, slug)
        val branch = "$BRANCH_PREFIX$slug"
        machine.workspace.forkWorktree(parent.repo, parent.worktree, worktree, branch)
        val forkFrom = parent.sessionRef.takeIf { Capability.Fork in adapter.capabilities }
        val native = forkFrom != null
        val task =
            Task(
                id,
                title,
                parent.repo,
                worktree,
                branch,
                parent.baseRef,
                parent.agent,
                parent.options,
                machine = parent.machine,
                permissionMode = parent.permissionMode,
                handoffFrom = if (native) parent.handoffFrom else parent.handoffFrom ?: adapter.displayName,
                handoffSummary = parent.handoffSummary,
                handoffFallbacks = parent.handoffFallbacks,
                parentId = parent.id,
                activeAtMs = nowMs(),
            )
        mutableState.update { it.copy(tasks = it.tasks + TaskView(task, AgentStatus.Starting)) }
        transcripts.update { it + (id to it[taskId].orEmpty()) }
        val how = if (native) "" else "; the next prompt carries the conversation over"
        note(id, TranscriptEntry.Notice("Forked from \"${parent.title}\"$how"))
        withTask(id) { if (setUp(id)) startAgent(id, resume = false, forkFrom = forkFrom) }
        return id
    }

    // The output is already in the setup entry right above the failure notice.
    private suspend fun setUp(id: TaskId): Boolean {
        val failure = setup.run(view(id).task) ?: return true
        apply(id, MutableStateFlow(AgentState.Initial), AgentEvent.Failed(failure))
        return false
    }

    private suspend fun firstPrompt(
        id: TaskId,
        prompt: String,
        attachments: List<NewAttachment>,
    ) {
        // A queued task keeps the prompt in its message queue until its agent starts.
        if (running(id) == null && view(id).status != AgentStatus.Queued) {
            note(
                id,
                TranscriptEntry.Notice("The first prompt was not sent because the agent did not start", error = true),
            )
        } else {
            attached.sending(view(id).task, attachments) { sendLocked(id, prompt, it) }
        }
    }

    override suspend fun sendPrompt(
        taskId: TaskId,
        text: String,
        attachments: List<NewAttachment>,
    ) {
        withTask(taskId) { attached.sending(view(taskId).task, attachments) { sendLocked(taskId, text, it) } }
    }

    private suspend fun sendLocked(
        id: TaskId,
        text: String,
        files: List<Attachment> = emptyList(),
    ) {
        if (view(id).status == AgentStatus.Queued) return queues.add(id, text, files)
        val runtime = running(id) ?: throw TaskNotRunningException(id)
        when (view(id).status) {
            AgentStatus.Working, AgentStatus.Blocked -> {
                if (!steer(id, runtime, text, files)) queues.add(id, text, files)
            }

            else -> {
                prompt(id, runtime, text, files)
            }
        }
    }

    private suspend fun prompt(
        id: TaskId,
        runtime: Runtime,
        text: String,
        files: List<Attachment> = emptyList(),
    ) {
        // Built before the new message lands, so the handoff ends with it exactly once.
        val task = view(id).task
        val from = task.handoffFrom
        val handedOver =
            from?.let {
                Handoff.build(transcripts.value[id].orEmpty(), text, it, summary = task.handoffSummary)
            } ?: text
        val sent = TaskAttachments.withPaths(task.revertNote?.let { "$it\n\n$handedOver" } ?: handedOver, files)
        val images = if (Capability.Images in runtime.capabilities) attached.images(task, files) else emptyList()
        // The first turn gets a starting point too, so it can be undone like any other.
        if (task.checkpoints.isEmpty()) checkpoints.record(id, runtime.run)
        note(id, TranscriptEntry.Text(Role.User, text, attachments = files, atMs = nowMs()))
        compaction?.cancel(id)
        val request = TurnRequest(text, files, task.handoffSummary, task.revertNote)
        startTurn(id, runtime, request) { runtime.session.prompt(sent, images) }
        updateView(id) { it.copy(task = it.task.copy(handoffFrom = null, handoffSummary = null, revertNote = null)) }
        if (from != null) note(id, TranscriptEntry.Notice("Handed the conversation over from $from"))
    }

    // Whatever the agent throws, the turn did not start and the caller hears why.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun startTurn(
        id: TaskId,
        runtime: Runtime,
        request: TurnRequest? = null,
        send: suspend () -> Unit,
    ) {
        runtime.request.value = request
        // Working before the agent says so: a sender in between queues instead of starting a
        // second turn the agent cannot take.
        apply(id, runtime.agent, AgentEvent.TurnStarted)
        try {
            send()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Back to idle without going through apply, which would send the next queued prompt
            // into the same failure.
            runtime.request.value = null
            val reduced = runtime.agent.updateAndGet { it.reduce(AgentEvent.TurnEnded(StopReason.Cancelled)) }
            updateView(id) { it.copy(task = it.task.copy(lastStatus = reduced.status), status = reduced.status) }
            throw e
        }
    }

    // Checked again under the lock: the task may have moved on since its time was set. A failure
    // only costs the saving, so it is a notice.
    private suspend fun compactIdle(id: TaskId) =
        withTask(id) {
            val runtime = running(id)?.takeIf { Capability.Compact in it.capabilities }
            val view = mutableState.value[id]
            if (runtime == null || view == null || compaction?.worthIt(view) != true) return@withTask
            compaction.started(id)
            note(id, TranscriptEntry.Notice("Compacting the idle conversation before its prompt cache expires"))
            runCatching { startTurn(id, runtime) { runtime.session.compact() } }.onFailure {
                if (it is CancellationException) throw it
                note(id, TranscriptEntry.Notice("Could not compact: ${it.message}", error = true))
            }
        }

    // Any failure means the turn could not take the text, and the queue is the declared fallback.
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    private suspend fun steer(
        id: TaskId,
        runtime: Runtime,
        text: String,
        files: List<Attachment>,
    ): Boolean {
        val steered =
            Capability.Steer in runtime.capabilities &&
                try {
                    runtime.session.steer(TaskAttachments.withPaths(text, files))
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    false
                }
        if (steered) {
            runtime.request.update { it?.plus(text, files) }
            note(id, TranscriptEntry.Text(Role.User, text, attachments = files, atMs = nowMs()))
        }
        return steered
    }

    override suspend fun editQueued(
        taskId: TaskId,
        queuedId: Int,
        text: String,
    ) {
        require(text.isNotBlank()) { "The message is empty" }
        withTask(taskId) { queues.edit(taskId, queuedId, text) }
    }

    override suspend fun removeQueued(
        taskId: TaskId,
        queuedId: Int,
    ) {
        withTask(taskId) {
            queues.remove(taskId, queuedId)?.let { attached.dropUnsent(view(taskId).task, it.attachments) }
        }
    }

    private fun deliverQueued(
        id: TaskId,
        runtime: Runtime,
    ) {
        if (view(id).task.queue.isEmpty()) return
        runtime.scope.launch { withTask(id) { sendQueued(id, runtime) } }
    }

    // The agent may have been stopped or prompted while this waited for the lock; then the next
    // idle sends the head instead.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun sendQueued(
        id: TaskId,
        runtime: Runtime,
    ) {
        if (running(id) !== runtime) return
        val head =
            view(id)
                .takeIf { it.status == AgentStatus.Idle }
                ?.task
                ?.queue
                ?.firstOrNull() ?: return
        queues.remove(id, head.id)
        try {
            prompt(id, runtime, head.text, head.attachments)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Kept, so the user can send it again or remove it.
            queues.putBack(id, head)
            note(id, TranscriptEntry.Notice("A queued message was not sent: ${e.message}", error = true))
        }
    }

    override suspend fun respond(
        taskId: TaskId,
        requestId: String,
        response: RequestResponse,
        attachments: Map<String, List<NewAttachment>>,
    ) {
        val session = (running(taskId) ?: throw TaskNotRunningException(taskId)).session
        attached.respond(view(taskId).task, session, requestId, response, attachments)
    }

    override suspend fun switchAgent(
        taskId: TaskId,
        agent: AgentId,
        model: String?,
        summary: Boolean,
    ) {
        // A second handoff waiting for the lock would only restart the agent the first one starts.
        if (taskId in handoffs.getAndUpdate { it + taskId }) throw HandoffInProgressException(taskId)
        try {
            withTask(taskId) { switchLocked(taskId, agent, model, summary) }
        } finally {
            handoffs.update { it - taskId }
        }
    }

    private suspend fun switchLocked(
        taskId: TaskId,
        agent: AgentId,
        model: String?,
        summary: Boolean,
    ) {
        val task = view(taskId).task
        val target = machines[task.machine].adapter(agent)
        terms.requireAcknowledged(target)
        val options = task.optionsOn(model)
        val runtime = running(taskId)
        val inPlace =
            agent == task.agent && model != null && runtime != null &&
                Capability.ModelSelection in target.capabilities && switchModel(runtime, model)
        if (inPlace) {
            updateView(taskId) { it.copy(task = it.task.copy(options = options)) }
            note(taskId, TranscriptEntry.Notice("Model: $model"))
            return
        }
        val written = if (summary) summarize(taskId, runtime) else null
        stopLocked(taskId, keepSlot = true)
        handOver(taskId, "Switched to ${target.displayName}${model?.let { " ($it)" }.orEmpty()}") {
            // An earlier summary still stands when the agent in between never took a prompt.
            it.copy(agent = agent, options = options, handoffSummary = written ?: it.handoffSummary)
        }
        startAgent(taskId, resume = false)
    }

    // Another agent's model name means nothing to the next one, so the old choice never carries over.
    private fun Task.optionsOn(model: String?) =
        options - MODEL_OPTION + listOfNotNull(model?.let { MODEL_OPTION to it })

    override suspend fun setHandoffFallbacks(
        taskId: TaskId,
        fallbacks: List<AgentPick>?,
    ) {
        withTask(taskId) { updateView(taskId) { it.copy(task = it.task.copy(handoffFallbacks = fallbacks)) } }
    }

    /** When [event] ends a turn on a usage limit, lets the next agent in line take the task over. */
    private fun passOnWhenLimited(
        id: TaskId,
        runtime: Runtime,
        event: AgentEvent,
    ) {
        if (event is AgentEvent.RateLimited) fallbacks?.limitHit(view(id).task, event.resetsAtMs)
        if (!event.cutsTurnShort && event !is AgentEvent.TurnEnded) return
        val request = runtime.request.getAndUpdate { null }
        val cutShort = request?.takeIf { event.cutsTurnShort && view(id).limit != null }
        // Not in the runtime's own scope, which ends with the agent that is about to be stopped.
        if (fallbacks != null && cutShort != null) scope.launch { leaveLimited(id, runtime, cutShort) }
    }

    // Whatever goes wrong, the task stays as the limit left it and Resume still works.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun leaveLimited(
        id: TaskId,
        runtime: Runtime,
        request: TurnRequest,
    ) {
        // A switch the user asked for goes first; it stops this agent anyway.
        if (id in handoffs.getAndUpdate { it + id }) return
        try {
            withTask(id) { passOn(id, runtime, request) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            note(id, TranscriptEntry.Notice("Could not hand over to another agent: ${e.message}", error = true))
        } finally {
            handoffs.update { it - id }
        }
    }

    /** Hands the task and [request] to the next agent in line, if there is one. */
    private suspend fun passOn(
        id: TaskId,
        runtime: Runtime,
        request: TurnRequest,
    ) {
        // The user may have stopped, switched or prompted the agent while this waited for the lock.
        val view = mutableState.value[id]?.takeIf { runtimes.value[id] === runtime && it.limit != null }
        val pick = view?.let { fallbacks?.next(it.task) } ?: return
        val registry = machines[view.task.machine].registry
        val from = registry[view.task.agent]?.displayName ?: view.task.agent.value
        val to = registry[pick.agent]?.displayName ?: pick.agent.value
        stopLocked(id, keepSlot = true)
        // From the queue it goes out once the next agent is ready, also when that waits for a slot.
        queues.addFirst(id, request.text, request.files)
        handOver(id, "$from hit its usage limit, switched to $to${pick.model?.let { " ($it)" }.orEmpty()}") {
            it.copy(
                agent = pick.agent,
                options = it.optionsOn(pick.model),
                handoffSummary = request.handoffSummary,
                revertNote = it.revertNote ?: request.revertNote,
            )
        }
        updateView(id) { it.copy(limit = null) }
        startAgent(id, resume = false)
    }

    override fun moveTargets(taskId: TaskId): List<String?> = move.targets(view(taskId).task)

    // Whatever stops the move, the task stays where it was and its agent comes back.
    @Suppress("TooGenericExceptionCaught")
    override suspend fun moveTask(
        taskId: TaskId,
        machine: String?,
    ) {
        withTask(taskId) {
            val task = view(taskId).task
            val repo = move.repo(task, machine)
            terms.requireAcknowledged(machines[machine].adapter(task.agent))
            val wasRunning = running(taskId) != null
            stopLocked(taskId)
            val moved =
                try {
                    move.move(task, machine, repo)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    note(taskId, TranscriptEntry.Notice("Not moved to ${where(machine)}: ${e.message}", error = true))
                    if (wasRunning) startAgent(taskId, resume = true)
                    throw e
                }
            checkpoints.forget(task)
            handOver(taskId, "Moved to ${where(machine)}") {
                it.copy(machine = machine, repo = moved.repo, worktree = moved.worktree, checkpoints = emptyList())
            }
            moved.leftBehind?.let { note(taskId, TranscriptEntry.Notice(it, error = true)) }
            if (setUp(taskId)) startAgent(taskId, resume = false)
        }
    }

    /** Starts the next session afresh after [change]: its first prompt carries the conversation over. */
    private fun handOver(
        id: TaskId,
        what: String,
        change: (Task) -> Task,
    ) {
        val task = view(id).task
        val from = task.handoffFrom ?: machines[task.machine].registry[task.agent]?.displayName ?: task.agent.value
        updateView(id) { it.copy(task = change(it.task).copy(sessionRef = null, handoffFrom = from)) }
        note(id, TranscriptEntry.Notice("$what; the next prompt carries the conversation over"))
    }

    /**
     * The leaving agent's own summary for the next one: its last message in one extra turn. Null,
     * with a notice saying why, when it cannot write one; the handoff then uses the transcript alone.
     */
    private suspend fun summarize(
        id: TaskId,
        runtime: Runtime?,
    ): String? {
        val view = view(id)
        val name = machines[view.task.machine].registry[view.task.agent]?.displayName ?: view.task.agent.value
        val unable =
            when {
                runtime == null -> "is not running"
                view.limit != null -> "hit its usage limit"
                view.status != AgentStatus.Idle || view.pending.isNotEmpty() -> "is busy"
                else -> null
            }
        return if (runtime == null || unable != null) noSummary(id, "$name $unable") else askSummary(id, runtime, name)
    }

    // Whatever goes wrong, the switch goes on without the summary.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun askSummary(
        id: TaskId,
        runtime: Runtime,
        name: String,
    ): String? {
        val asked = TranscriptEntry.Notice("Asking $name for a handoff summary")
        note(id, asked)
        val ended =
            try {
                startTurn(id, runtime) { runtime.session.prompt(SUMMARY_PROMPT) }
                withTimeoutOrNull(SUMMARY_TIMEOUT_MS) { runtime.agent.first { it.status != AgentStatus.Working } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return noSummary(id, "$name could not take the request: ${e.message}")
            }
        // The turn is cancelled first, so the agent stops writing before its session closes.
        val cancel = runCatching { if (ended == null) runtime.session.cancel() }
        cancel.onFailure { if (it is CancellationException) throw it }
        val entries = transcripts.value[id].orEmpty()
        val reply =
            entries
                .drop(entries.lastIndexOf(asked) + 1)
                .lastOrNull { it is TranscriptEntry.Text && it.role == Role.Assistant && !it.partial }
                ?.let { (it as TranscriptEntry.Text).text.trim() }
                ?.takeIf { it.isNotEmpty() }
        val why =
            when {
                ended == null -> "did not answer in time"
                ended.status != AgentStatus.Idle -> "is ${ended.status.name.lowercase()}"
                reply == null -> "wrote nothing"
                else -> null
            }
        return if (why == null) reply else noSummary(id, "$name $why")
    }

    private fun noSummary(
        id: TaskId,
        why: String,
    ): String? {
        note(id, TranscriptEntry.Notice("No summary: $why; the handoff uses the transcript alone"))
        return null
    }

    // Whatever the reason an agent refuses, the model still arrives through a fresh session.
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    private suspend fun switchModel(
        runtime: Runtime,
        model: String,
    ): Boolean =
        try {
            runtime.session.setModel(model)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }

    // Unsupported operations, errors from the agent and a dead process all leave the same outcome:
    // the mode waits for the next start.
    @Suppress("TooGenericExceptionCaught")
    override suspend fun setPermissionMode(
        taskId: TaskId,
        mode: PermissionMode,
    ) {
        withTask(taskId) {
            updateView(taskId) { it.copy(task = it.task.copy(permissionMode = mode)) }
            val runtime = running(taskId) ?: return@withTask
            val effective = effectiveMode(taskId) ?: return@withTask
            try {
                runtime.session.setPermissionMode(effective)
                note(taskId, TranscriptEntry.Notice("Permissions: ${effective.label}"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                note(
                    taskId,
                    TranscriptEntry.Notice(
                        "Permissions change to ${effective.label} on the next restart: ${e.message}",
                    ),
                )
            }
        }
    }

    override suspend fun cancel(taskId: TaskId) {
        (running(taskId) ?: throw TaskNotRunningException(taskId)).session.cancel()
    }

    override suspend fun stop(taskId: TaskId) {
        withTask(taskId) { stopLocked(taskId) }
    }

    override suspend fun restart(taskId: TaskId) {
        withTask(taskId) {
            stopLocked(taskId, keepSlot = true)
            startAgent(taskId, resume = true)
        }
    }

    override suspend fun startNow(taskId: TaskId) {
        withTask(taskId) { starts.startNow(taskId) }
    }

    override suspend fun removeTask(
        taskId: TaskId,
        deleteWorktree: Boolean,
        force: Boolean,
    ) {
        withTask(taskId) {
            val task = view(taskId).task
            // Looked up only when needed, so a task whose machine was removed can still be dropped.
            val workspace = if (deleteWorktree) machines[task.machine].workspace else null
            if (workspace != null && !force && workspace.isDirty(task.worktree)) {
                throw WorktreeDirtyException(taskId, task.worktree)
            }
            stopLocked(taskId)
            // A worktree git refuses to remove keeps the task, so its checkpoints and files stay with it.
            workspace?.removeWorktree(task.repo, task.worktree, force)
            checkpoints.forget(task)
            attached.dropAll(task)
            mutableState.update { state ->
                val layout =
                    state.layout.takeUnless { it.selectedTask == taskId } ?: state.layout.copy(selectedTask = null)
                state.copy(tasks = state.tasks.filterNot { it.task.id == taskId }, layout = layout)
            }
            transcripts.update { it - taskId }
        }
        locks.update { it - taskId }
    }

    override suspend fun diff(taskId: TaskId): TaskDiff {
        val task = view(taskId).task
        return machines[task.machine].workspace.diff(task.worktree, task.baseRef)
    }

    override suspend fun revert(
        taskId: TaskId,
        ref: String,
    ) {
        withTask(taskId) { running(taskId).let { checkpoints.revert(view(taskId), ref, it?.run, it?.session) } }
    }

    override suspend fun warn(warning: String) {
        mutableState.update { if (warning in it.warnings) it else it.copy(warnings = it.warnings + warning) }
    }

    override suspend fun updateLayout(layout: Layout) {
        mutableState.update { it.copy(layout = layout) }
    }

    override suspend fun markSeen(taskId: TaskId) {
        updateView(taskId) { it.copy(unseen = false) }
    }

    override suspend fun setPlace(
        taskId: TaskId,
        place: TaskPlace,
    ) {
        view(taskId)
        updateView(taskId) { it.copy(task = it.task.copy(place = place)) }
    }

    override val processUsage: Flow<Map<TaskId, ProcessUsage>> =
        processes?.usage(PROCESS_SAMPLE_MS) { localRoots(mutableState.value, runtimes.value) } ?: flowOf(emptyMap())

    /** Stops every agent and writes the state; owned by the app, not the UI, so it is not on [OctoCore]. */
    suspend fun close() {
        // Emptied first, so stopping one agent does not start a waiting one on the way out.
        starts.close().forEach { id -> updateView(id) { it.copy(status = AgentStatus.Stopped) } }
        mutableState.value.tasks.forEach { stop(it.task.id) }
        saver.close(mutableState.value, transcripts.value)
    }

    /** Starts the agent, or queues the task when its machine has no free slot. */
    private suspend fun startAgent(
        id: TaskId,
        resume: Boolean,
        // Never stored on the task, so a fork that fails to start cannot later resume its parent's session.
        forkFrom: AgentSessionRef? = null,
    ) {
        val start = Waiting(id, view(id).task.machine, resume, forkFrom)
        if (starts.start(start)) return
        updateView(id) { it.copy(status = AgentStatus.Queued, pending = emptyList(), failure = null) }
        val where = start.machine?.let { "'$it'" } ?: "This computer"
        note(
            id,
            TranscriptEntry.Notice(
                "Waiting for a free slot: $where already runs ${starts.limit(start.machine)} agents",
            ),
        )
    }

    /** A failure to start shows on the task as [AgentStatus.Failed] instead of throwing. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun launchAgent(
        id: TaskId,
        resume: Boolean,
        forkFrom: AgentSessionRef?,
    ) {
        // Two agents in one worktree would edit the same files, so every start goes through this check.
        if (running(id) != null) throw AgentAlreadyRunningException(id)
        val task = view(id).task
        val adapter = machines[task.machine].adapter(task.agent)
        terms.requireAcknowledged(adapter)
        val ref = forkFrom ?: task.sessionRef.takeIf { resume && Capability.Resume in adapter.capabilities }
        if (resume && task.sessionRef != null && ref == null) {
            note(id, TranscriptEntry.Notice("${adapter.displayName} cannot resume a session; started a fresh one"))
        }
        val agent = MutableStateFlow(AgentState.Initial)
        updateView(id) {
            it.copy(status = AgentStatus.Starting, pending = emptyList(), failure = null, stats = SessionStats())
        }
        val session =
            try {
                // Octo's MCP server listens on this machine's loopback, so a remote agent cannot reach it.
                val servers =
                    mcp?.takeIf { task.machine == null && Capability.Mcp in adapter.capabilities }?.servers(id)
                adapter.start(
                    SessionSpec(
                        task.worktree,
                        resume = ref,
                        options = task.options,
                        permissionMode = effectiveMode(id) ?: PermissionMode.Supervised,
                        mcpServers = servers.orEmpty(),
                        fork = forkFrom != null,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                apply(id, agent, AgentEvent.Failed(e.message ?: "The agent did not start"))
                return
            }
        val runtime = Runtime(session, agent, adapter.capabilities, scope)
        // Registered before the collector runs, so a stream that ends at once still finds it and frees the slot.
        runtime.job = runtime.scope.launch(start = CoroutineStart.LAZY) { collect(id, runtime) }
        runtimes.update { it + (id to runtime) }
        runtime.job.start()
    }

    // A broken event stream fails this task only.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun collect(
        id: TaskId,
        runtime: Runtime,
    ) {
        try {
            runtime.session.events.collect {
                // Taken while the task still reads as working, so no new turn changes files under it.
                if (it is AgentEvent.TurnEnded) checkpoints.record(id, runtime.run)
                if (it is AgentEvent.StatsUpdated) it.stats.promptCacheTtlMs?.let { ttl -> compaction?.cached(id, ttl) }
                if (apply(id, runtime.agent, it)) deliverQueued(id, runtime)
                passOnWhenLimited(id, runtime, it)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            apply(id, runtime.agent, AgentEvent.Failed(e.message ?: "The agent's event stream failed"))
        }
        // An agent that ended on its own frees its slot; a stop has taken it out of runtimes already.
        if (runtimes.value[id] === runtime) starts.free(id)
    }

    /** [keepSlot] holds on to the slot for a start right after, as a restart does. */
    private suspend fun stopLocked(
        id: TaskId,
        keepSlot: Boolean = false,
    ) {
        compaction?.cancel(id)
        val runtime = runtimes.value[id]
        if (runtime == null) {
            if (view(id).status == AgentStatus.Queued) updateView(id) { it.copy(status = AgentStatus.Stopped) }
            if (!keepSlot) starts.free(id)
            return
        }
        runtimes.update { it - id }
        runtime.agent.update { it.closing() }
        withContext(NonCancellable) {
            runtime.session.close()
            withTimeoutOrNull(STOP_TIMEOUT_MS) { runtime.job.join() } ?: runtime.job.cancel()
            runtime.supervisor.cancel()
        }
        // The stream may end without an exit event; a stop the user asked for still reads as stopped.
        val failed = view(id).status == AgentStatus.Failed
        if (!failed) updateView(id) { it.copy(status = AgentStatus.Stopped, pending = emptyList()) }
        // Freed once the process is gone, so the next agent never runs beside it over the limit.
        if (!keepSlot) starts.free(id)
    }

    /** Applies [event]; true when it made the agent idle. */
    private fun apply(
        id: TaskId,
        agent: MutableStateFlow<AgentState>,
        event: AgentEvent,
    ): Boolean {
        val before = agent.value.status
        val reduced = agent.updateAndGet { it.reduce(event) }
        transcripts.update { it + (id to Transcript.reduce(it[id].orEmpty(), event)) }
        val turnEnded = before != AgentStatus.Idle && reduced.status == AgentStatus.Idle
        updateView(id) { it.next(event, reduced).wokenBy(before, reduced.status) }
        return turnEnded
    }

    /** The task's mode as its agent can run it, saying so when that is a fallback; null without the adapter. */
    private fun effectiveMode(id: TaskId): PermissionMode? {
        val task = view(id).task
        val (mode, fallback) = machines[task.machine].effectiveMode(task) ?: return null
        fallback?.let { note(id, TranscriptEntry.Notice(it)) }
        return mode
    }

    private fun running(id: TaskId): Runtime? = runtimes.value[id]?.takeIf { it.job.isActive }

    private fun view(id: TaskId): TaskView = mutableState.value[id] ?: throw UnknownTaskException(id)

    private fun updateView(
        id: TaskId,
        change: (TaskView) -> TaskView,
    ) = mutableState.update { state ->
        state.change(id) { before ->
            val after = change(before)
            // Every status change goes through here, so this is the one place the sidebar's age is kept.
            if (after.status == before.status) after else after.copy(task = after.task.copy(activeAtMs = nowMs()))
        }
    }

    private fun nowMs() = clock.now().toEpochMilliseconds()

    private fun note(
        id: TaskId,
        entry: TranscriptEntry,
    ) {
        transcripts.update { it + (id to Transcript.add(it[id].orEmpty(), entry)) }
    }

    private suspend fun <T> withTask(
        id: TaskId,
        block: suspend () -> T,
    ): T = locks.updateAndGet { if (id in it) it else it + (id to Mutex()) }.getValue(id).withLock { block() }

    private fun uniqueId(): TaskId {
        val taken =
            mutableState.value.tasks
                .map { it.task.id }
                .toSet()
        return generateSequence { TaskId(newId()) }.first { it !in taken }
    }

    private suspend fun begin() {
        val loaded = saver.load()
        val tasks = loaded.state.tasks
        // Cold start: nothing is running yet; a restart resumes through the stored session ref.
        mutableState.value =
            OctoState(
                tasks = tasks.map { TaskView(it.task, AgentStatus.Stopped) },
                layout = loaded.state.layout,
                warnings = loaded.warnings,
            )
        transcripts.value = tasks.associate { it.task.id to it.transcript }
        saver.watch(scope, mutableState, transcripts)
        scope.launch { mutableState.wakeSnoozed(clock) }
        compaction?.let { scope.launch { it.run { id -> scope.launch { compactIdle(id) } } } }
    }

    companion object {
        const val BRANCH_PREFIX = "octo/"
        const val MAX_QUEUED = 20
        private const val STOP_TIMEOUT_MS = 10_000L

        /** Long enough for a few paragraphs from a slow model, short enough that a stuck one does not hold the switch. */
        private const val SUMMARY_TIMEOUT_MS = 120_000L

        private const val SUMMARY_PROMPT =
            "You are about to hand this task to another coding agent, which will continue in the same " +
                "worktree and branch. Do not run tools or change files. Reply with a short summary for it: " +
                "the goal, what is done, what you tried that did not work, what is left, and anything it " +
                "must know to carry on."
        private const val PROCESS_SAMPLE_MS = 2_000L

        /** Loads the saved state (every task comes back stopped) and starts saving changes. */
        suspend fun open(
            registry: AdapterRegistry,
            workspace: Workspace,
            store: StateStore,
            terms: TermsGate,
            worktrees: Path,
            scope: CoroutineScope,
            newId: () -> String = ::randomId,
            machines: Map<String, Machine> = emptyMap(),
            mcp: McpProvider? = null,
            processes: ProcessMonitor? = null,
            defaultPermissionMode: PermissionMode = PermissionMode.Supervised,
            /** A repository's top-level path to the command that prepares its new worktrees. */
            worktreeSetup: Map<String, String> = emptyMap(),
            /** Wall time, for snoozes that last until a given moment. */
            clock: Clock = Clock.System,
            /** Whether the `checkpoints` flag records the worktree around every turn. */
            checkpoints: Boolean = false,
            /** Live agents allowed per machine (null for this computer); a machine left out has no limit. */
            agentLimits: Map<String?, Int> = emptyMap(),
            /** A bare repository that carries a moving task between two remote machines. */
            relay: Path = Path(worktrees.parent ?: worktrees, "relay.git"),
            /**
             * With the `compact-idle` flag on, the tokens in the context from which an idle
             * conversation is compacted before its prompt cache expires; null when the flag is off.
             */
            compactIdle: Long? = null,
            /**
             * With the `handoff` flag on, the agents that take over from one that hit a usage limit,
             * for tasks without a list of their own; null when the flag is off.
             */
            handoffFallbacks: List<AgentPick>? = null,
        ): Orchestrator =
            Orchestrator(
                Machines(LocalMachine(registry, workspace, worktrees), machines),
                store,
                terms,
                scope,
                newId,
                mcp,
                processes,
                defaultPermissionMode,
                worktreeSetup.mapKeys { it.key.trimEnd('/') },
                clock,
                checkpoints,
                agentLimits,
                relay.toString(),
                compactIdle,
                handoffFallbacks,
            ).also {
                it.begin()
            }
    }
}
