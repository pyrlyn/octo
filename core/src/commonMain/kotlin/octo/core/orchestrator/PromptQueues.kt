package octo.core.orchestrator

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import octo.core.task.Attachment
import octo.core.task.OctoState
import octo.core.task.QueuedPrompt
import octo.core.task.TaskId

/** The messages each task holds until its agent is free; the caller holds the task's lock. */
internal class PromptQueues(
    private val state: MutableStateFlow<OctoState>,
    private val limit: Int,
) {
    fun add(
        id: TaskId,
        text: String,
        attachments: List<Attachment> = emptyList(),
    ) {
        val queue = queue(id)
        check(queue.size < limit) { "Task '${id.value}' already has $limit messages waiting" }
        insert(id, text, attachments) { queue, prompt -> queue + prompt }
    }

    /** Puts a prompt in front of all others, over the limit too: the agent had already taken it once. */
    fun addFirst(
        id: TaskId,
        text: String,
        attachments: List<Attachment>,
    ) = insert(id, text, attachments) { queue, prompt -> listOf(prompt) + queue }

    private fun insert(
        id: TaskId,
        text: String,
        attachments: List<Attachment>,
        place: (List<QueuedPrompt>, QueuedPrompt) -> List<QueuedPrompt>,
    ) = state.update { s ->
        s.change(id) { view ->
            val task = view.task
            // The queue's own ids count too, for a state file saved before the counter existed.
            val next = maxOf(task.lastQueuedId, task.queue.maxOfOrNull { it.id } ?: 0) + 1
            val queued = place(task.queue, QueuedPrompt(next, text, attachments))
            view.copy(task = task.copy(queue = queued, lastQueuedId = next))
        }
    }

    fun edit(
        id: TaskId,
        queuedId: Int,
        text: String,
    ) {
        check(queue(id).any { it.id == queuedId }) { "That message was already sent" }
        change(id) { queue -> queue.map { if (it.id == queuedId) it.copy(text = text) else it } }
    }

    /** Removes the prompt; returns it, or null when it was already sent. */
    fun remove(
        id: TaskId,
        queuedId: Int,
    ): QueuedPrompt? = queue(id).firstOrNull { it.id == queuedId }?.also { change(id) { queue -> queue - it } }

    /** Puts [prompt] back at the head, for one that could not be sent. */
    fun putBack(
        id: TaskId,
        prompt: QueuedPrompt,
    ) = change(id) { listOf(prompt) + it }

    private fun queue(id: TaskId) =
        state.value[id]
            ?.task
            ?.queue
            .orEmpty()

    private fun change(
        id: TaskId,
        change: (List<QueuedPrompt>) -> List<QueuedPrompt>,
    ) = state.update { s -> s.change(id) { it.copy(task = it.task.copy(queue = change(it.task.queue))) } }
}
