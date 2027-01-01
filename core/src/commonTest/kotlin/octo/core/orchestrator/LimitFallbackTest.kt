package octo.core.orchestrator

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import octo.core.agent.AgentEvent
import octo.core.agent.AgentId
import octo.core.agent.Capability
import octo.core.agent.MODEL_OPTION
import octo.core.agent.StopReason
import octo.core.agent.VendorTerms
import octo.core.compare.AgentPick
import octo.core.status.AgentStatus
import octo.core.task.NewAttachment
import octo.core.task.NewTask
import octo.core.task.TaskId
import octo.core.task.TranscriptEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LimitFallbackTest {
    private val fake = FakeAdapter()
    private val second = FakeAdapter(id = AgentId("second"), displayName = "Second")
    private val third = FakeAdapter(id = AgentId("third"), displayName = "Third")
    private val both = listOf(AgentPick(second.id, "large"), AgentPick(third.id))

    private suspend fun TestScope.limitable(
        fallbacks: List<AgentPick>? = both,
        agentLimits: Map<String?, Int> = emptyMap(),
    ): Setup {
        var ids = 0
        return setup(
            fake,
            others = listOf(second, third),
            handoffFallbacks = fallbacks,
            agentLimits = agentLimits,
            newId = { "id${++ids}" },
        )
    }

    private suspend fun TestScope.started(
        s: Setup,
        agent: AgentId = fake.id,
        files: List<NewAttachment> = emptyList(),
    ): TaskId {
        val id =
            s.core.createTask(
                NewTask(
                    "/src/app",
                    "main",
                    agent,
                    "Fix",
                    "Fix the login",
                    mapOf(MODEL_OPTION to "small"),
                    attachments = files,
                ),
            )
        testScheduler.runCurrent()
        return id
    }

    private fun TestScope.hitLimit(
        adapter: FakeAdapter,
        resetsAtMs: Long? = null,
    ) {
        adapter.sessions
            .last()
            .emit(AgentEvent.RateLimited(resetsAtMs), AgentEvent.TurnEnded(StopReason.Error, message = "limit"))
        testScheduler.runCurrent()
    }

    private fun Setup.view(id: TaskId) = core.state.value[id]!!

    @Test
    fun aLimitHandsTheInterruptedRequestToTheFirstPick() =
        runTest {
            val s = limitable()
            val id = started(s)
            hitLimit(fake)

            val task = s.view(id).task
            assertEquals(second.id, task.agent)
            assertEquals(mapOf(MODEL_OPTION to "large"), task.options)
            assertEquals(emptyList(), task.queue)
            assertNull(s.view(id).limit)
            assertEquals(AgentStatus.Working, s.view(id).status)
            assertTrue(fake.sessions.single().closed)
            val prompt =
                second.sessions
                    .single()
                    .prompts
                    .single()
            assertTrue(prompt.startsWith("You are taking over this task from Fake."), prompt)
            assertTrue(prompt.endsWith("\n\nFix the login"), prompt)
            val notices =
                s.core
                    .transcript(id)
                    .first()
                    .filterIsInstance<TranscriptEntry.Notice>()
                    .map { it.text }
            assertTrue(
                "Fake hit its usage limit, switched to Second (large); the next prompt carries the conversation over" in
                    notices,
                notices.toString(),
            )
        }

    @Test
    fun picksThatCannotTakeTheTaskArePassedOver() =
        runTest {
            val asking =
                FakeAdapter(
                    id = AgentId("asking"),
                    terms = VendorTerms("1", "Read these first", "https://example.com"),
                )
            second.installed = false
            val picks = listOf(fake.id, AgentId("unknown"), second.id, asking.id, third.id).map { AgentPick(it) }
            val s = setup(fake, others = listOf(second, asking, third), handoffFallbacks = picks)
            val id = started(s)
            hitLimit(fake)
            assertEquals(third.id, s.view(id).task.agent)
        }

    @Test
    fun anExhaustedListWaitsForTheLimitToLift() =
        runTest {
            val s = limitable()
            val id = started(s)
            hitLimit(fake)
            hitLimit(second)
            assertEquals(third.id, s.view(id).task.agent)
            assertTrue(
                third.sessions
                    .single()
                    .prompts
                    .single()
                    .endsWith("\n\nFix the login"),
            )

            hitLimit(third)
            assertEquals(third.id, s.view(id).task.agent)
            assertNotNull(s.view(id).limit)
            assertEquals(AgentStatus.Failed, s.view(id).status)
            assertEquals(1, third.sessions.size)
        }

    @Test
    fun anAgentWhoseLimitLiftedCountsAgain() =
        runTest {
            val s = limitable(listOf(AgentPick(second.id)))
            val first = started(s, second.id)
            hitLimit(second, resetsAtMs = 1_000)
            assertEquals(second.id, s.view(first).task.agent)

            val early = started(s)
            hitLimit(fake)
            assertEquals(fake.id, s.view(early).task.agent, "second is still limited")

            testScheduler.advanceTimeBy(1_001)
            val late = started(s)
            hitLimit(fake)
            assertEquals(second.id, s.view(late).task.agent)
        }

    @Test
    fun aTasksOwnListReplacesTheConfigs() =
        runTest {
            val s = limitable()
            val id = started(s)
            s.core.setHandoffFallbacks(id, listOf(AgentPick(third.id)))
            hitLimit(fake)
            assertEquals(third.id, s.view(id).task.agent)

            val nobody = started(s)
            s.core.setHandoffFallbacks(nobody, emptyList())
            hitLimit(fake)
            assertEquals(fake.id, s.view(nobody).task.agent)

            s.core.close()
            val again = setup(home = s.home, handoffFallbacks = both)
            assertEquals(listOf(AgentPick(third.id)), again.view(id).task.handoffFallbacks)
            assertEquals(emptyList(), again.view(nobody).task.handoffFallbacks)
        }

    @Test
    fun withoutTheFlagALimitOnlyWaits() =
        runTest {
            val s = limitable(fallbacks = null)
            val id = started(s)
            s.core.setHandoffFallbacks(id, both)
            hitLimit(fake)
            assertEquals(fake.id, s.view(id).task.agent)
            assertNotNull(s.view(id).limit)
            assertEquals(emptyList(), second.sessions)
        }

    @Test
    fun aTurnTheAgentFinishedIsNotHandedOver() =
        runTest {
            val s = limitable()
            val id = started(s)
            fake.sessions.single().emit(AgentEvent.RateLimited(null), AgentEvent.TurnEnded(StopReason.EndTurn))
            testScheduler.runCurrent()
            fake.sessions.single().emit(AgentEvent.Exited(0))
            testScheduler.runCurrent()
            assertEquals(fake.id, s.view(id).task.agent)
        }

    @Test
    fun anAgentThatExitsOnItsLimitHandsOverToo() =
        runTest {
            val s = limitable()
            val id = started(s)
            fake.sessions.single().run {
                emit(AgentEvent.RateLimited(null), AgentEvent.Exited(1))
                channel.close()
            }
            testScheduler.runCurrent()
            assertEquals(second.id, s.view(id).task.agent)
            assertEquals(
                1,
                second.sessions
                    .single()
                    .prompts.size,
            )
        }

    @Test
    fun steeredTextGoesAlongAndQueuedPromptsFollow() =
        runTest {
            val steering = FakeAdapter(setOf(Capability.Steer))
            val s = setup(steering, others = listOf(second), handoffFallbacks = listOf(AgentPick(second.id)))
            val id = started(s)
            s.core.sendPrompt(id, "Only on macOS")
            steering.sessions.single().refuseSteer = true
            s.core.sendPrompt(id, "Then the docs")
            hitLimit(steering)

            val session = second.sessions.single()
            assertTrue(
                session.prompts.single().endsWith("\n\nFix the login\n\nOnly on macOS"),
                session.prompts.single(),
            )
            assertEquals(
                listOf("Then the docs"),
                s
                    .view(id)
                    .task.queue
                    .map { it.text },
            )
            session.emit(AgentEvent.TurnEnded(StopReason.EndTurn))
            testScheduler.runCurrent()
            assertEquals("Then the docs", session.prompts.last())
        }

    @Test
    fun theRequestsFilesGoAlongAndOutliveTheQueue() =
        runTest {
            val log = NewAttachment("build.log", "text/plain", "boom".encodeToByteArray())
            second.failStart = true
            val s = limitable()
            val id = started(s, files = listOf(log))
            hitLimit(fake)

            val queued =
                s
                    .view(id)
                    .task.queue
                    .single()
            val file = Path(queued.attachments.single().path)
            s.core.removeQueued(id, queued.id)
            assertTrue(SystemFileSystem.exists(file), "the message it came from still shows it")
        }

    @Test
    fun theRequestWaitsInTheQueueWhenTheNextAgentDoesNotStart() =
        runTest {
            second.failStart = true
            val s = limitable()
            val id = started(s)
            hitLimit(fake)
            assertEquals(AgentStatus.Failed, s.view(id).status)
            assertEquals(
                listOf("Fix the login"),
                s
                    .view(id)
                    .task.queue
                    .map { it.text },
            )

            second.failStart = false
            s.core.restart(id)
            testScheduler.runCurrent()
            assertEquals(
                1,
                second.sessions
                    .single()
                    .prompts.size,
            )
        }

    @Test
    fun aStoppedAgentIsNotHandedOver() =
        runTest {
            val s = limitable()
            val id = started(s)
            fake.sessions.single().emit(AgentEvent.RateLimited(null))
            testScheduler.runCurrent()
            s.core.stop(id)
            testScheduler.runCurrent()
            assertEquals(fake.id, s.view(id).task.agent)
            assertEquals(AgentStatus.Stopped, s.view(id).status)
        }
}
