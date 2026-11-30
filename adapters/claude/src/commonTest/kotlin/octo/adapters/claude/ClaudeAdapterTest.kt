package octo.adapters.claude

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import octo.core.agent.AgentEvent
import octo.core.agent.AgentSessionRef
import octo.core.agent.AuthState
import octo.core.agent.Capability
import octo.core.agent.ContextParts
import octo.core.agent.LogStream
import octo.core.agent.McpServer
import octo.core.agent.PermissionKind
import octo.core.agent.PermissionMode
import octo.core.agent.PlanEntry
import octo.core.agent.PromptImage
import octo.core.agent.RequestResponse
import octo.core.agent.Role
import octo.core.agent.SessionSpec
import octo.core.agent.SessionStats
import octo.core.agent.StopReason
import octo.core.agent.ToolStatus
import octo.testing.Events
import octo.testing.FakeProcess
import octo.testing.FakeProcessLauncher
import octo.testing.readFixture
import octo.testing.replay
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ClaudeAdapterTest {
    private val binaries = mapOf("claude" to "/bin/claude")

    private fun TestScope.adapter(script: suspend FakeProcess.() -> Unit): Pair<ClaudeAdapter, FakeProcessLauncher> {
        val launcher = FakeProcessLauncher(backgroundScope, binaries, script)
        return ClaudeAdapter(launcher, StandardTestDispatcher(testScheduler)) { "new-id" } to launcher
    }

    private fun TestScope.fixture(name: String) = adapter { replay(readFixture("src/commonTest/fixtures/$name")) }

    @Test
    fun newSessionArgs() =
        runTest {
            val (adapter, launcher) = fixture("turn.transcript")
            adapter.start(SessionSpec("/repo", options = mapOf(ClaudeAdapter.OPTION_MODEL to "opus")))
            val spec = launcher.launched.single()
            assertEquals("/bin/claude", spec.command)
            assertEquals("/repo", spec.workingDir)
            assertTrue(
                spec.args.containsAll(listOf("-p", "--permission-prompt-tool", "stdio", "--include-partial-messages")),
            )
            assertEquals(
                listOf("--model=opus", "--permission-mode=default", "--session-id=new-id"),
                spec.args.takeLast(3),
            )
        }

    @Test
    fun permissionModesMapToClaudesOwn() =
        runTest {
            val (adapter, launcher) = fixture("permission-mode.transcript")
            assertEquals(PermissionMode.entries.toSet(), adapter.permissionModes)
            assertEquals(
                listOf("default", "acceptEdits", "auto", "bypassPermissions"),
                PermissionMode.entries.map { ClaudeAdapter.nativeMode(it) },
            )
            val session = adapter.start(SessionSpec("/repo", permissionMode = PermissionMode.Auto))
            assertTrue("--permission-mode=auto" in launcher.launched.single().args)
            session.setPermissionMode(PermissionMode.AutoAcceptEdits)
            assertFailsWith<IllegalStateException> { session.setPermissionMode(PermissionMode.FullAccess) }
        }

    @Test
    fun aRunningSessionSwitchesItsModel() =
        runTest {
            val (adapter, _) = fixture("model.transcript")
            adapter.start(SessionSpec("/repo")).setModel("sonnet")
        }

    @Test
    fun mcpServersGoInAsConfigWithTheTokenInTheEnvironment() =
        runTest {
            val (adapter, launcher) = fixture("turn.transcript")
            val octo = McpServer("octo", "http://127.0.0.1:1/mcp", mapOf("Authorization" to "Bearer secret"))
            adapter.start(SessionSpec("/repo", mcpServers = listOf(octo)))
            val spec = launcher.launched.single()
            val config = spec.args.single { it.startsWith("--mcp-config=") }
            assertEquals(
                """--mcp-config={"mcpServers":{"octo":{"type":"http","url":"http://127.0.0.1:1/mcp",""" +
                    """"headers":{"Authorization":"${'$'}{OCTO_MCP_0_0}"}}}}""",
                config,
            )
            assertTrue(spec.args.none { "secret" in it })
            assertEquals("Bearer secret", spec.env["OCTO_MCP_0_0"])
            assertFalse("--strict-mcp-config" in spec.args)
        }

    @Test
    fun resumeArgs() =
        runTest {
            val (adapter, launcher) = fixture("turn.transcript")
            val session = adapter.start(SessionSpec("/repo", resume = AgentSessionRef("old")))
            assertEquals(
                "--resume=old",
                launcher.launched
                    .single()
                    .args
                    .last(),
            )
            assertEquals(
                AgentEvent.SessionReady(AgentSessionRef("old")),
                Events(backgroundScope, session).next<AgentEvent.SessionReady>(),
            )
        }

    @Test
    fun aForkResumesACopyUnderItsOwnId() =
        runTest {
            val (adapter, launcher) = fixture("turn.transcript")
            val session = adapter.start(SessionSpec("/fork", resume = AgentSessionRef("old"), fork = true))
            val args = launcher.launched.single().args
            assertTrue("--resume=old" in args)
            assertTrue("--fork-session" in args)
            val id = args.single { it.startsWith("--session-id=") }.removePrefix("--session-id=")
            assertTrue(id != "old")
            assertEquals(
                AgentEvent.SessionReady(AgentSessionRef(id)),
                Events(backgroundScope, session).next<AgentEvent.SessionReady>(),
            )
        }

    @Test
    fun turnMapsToEvents() =
        runTest {
            val (adapter, _) = fixture("turn.transcript")
            val session = adapter.start(SessionSpec("/repo"))
            session.prompt("List the files")
            val events = Events(backgroundScope, session).drain()

            assertEquals(AgentEvent.SessionReady(AgentSessionRef("new-id")), events[0])
            assertEquals(AgentEvent.TurnStarted, events[1])
            assertTrue(AgentEvent.SessionReady(AgentSessionRef("sess-1")) in events)
            assertEquals(
                listOf("Look", "ing."),
                events.filterIsInstance<AgentEvent.MessageDelta>().map { it.text },
            )
            assertTrue(AgentEvent.Thought("Use ls.") in events)
            assertTrue(AgentEvent.Message(Role.Assistant, "Looking.") in events)
            assertTrue(AgentEvent.Log(LogStream.Protocol, "not json at all") in events)

            val bash = events.filterIsInstance<AgentEvent.ToolCall>().filter { it.id == "tu1" }
            assertEquals(listOf(ToolStatus.InProgress, ToolStatus.Completed), bash.map { it.status })
            assertEquals("Bash: ls", bash.first().title)
            assertEquals("execute", bash.first().kind)
            assertEquals("a.txt\nb.txt", bash.last().detail)

            assertEquals(
                AgentEvent.PlanUpdated(listOf(PlanEntry("List", true), PlanEntry("Report", false))),
                events.filterIsInstance<AgentEvent.PlanUpdated>().single(),
            )
            val end = events.filterIsInstance<AgentEvent.TurnEnded>().single()
            assertEquals(StopReason.EndTurn, end.stopReason)
            assertEquals(120L, end.usage?.inputTokens)
            assertEquals(0.012, end.usage?.costUsd)
            assertEquals(AgentEvent.Exited(0), events.last())

            // The subagent's 90k-token message is not the session's context.
            assertEquals(
                listOf(
                    SessionStats(model = "claude-opus-5-5"),
                    SessionStats(
                        contextUsed = 1208,
                        contextParts = ContextParts(cacheRead = 1000, cacheWrite = 200, input = 8),
                    ),
                    SessionStats(
                        contextWindow = 200_000,
                        inputTokens = 120,
                        outputTokens = 30,
                        cacheReadTokens = 2000,
                        cacheWriteTokens = 200,
                    ),
                ),
                events.filterIsInstance<AgentEvent.StatsUpdated>().map { it.stats },
            )
        }

    @Test
    fun picturesGoOutAsImageBlocks() =
        runTest {
            val (adapter, _) = fixture("image.transcript")
            assertTrue(Capability.Images in adapter.capabilities)
            val session = adapter.start(SessionSpec("/repo"))
            val events = Events(backgroundScope, session)
            val png = PromptImage("/home/a/shot.png", "image/png", byteArrayOf(1, 2, 3))
            val bmp = PromptImage("/home/a/old.bmp", "image/bmp", byteArrayOf(4))
            session.prompt("What is this?", listOf(png, bmp))
            events.next<AgentEvent.TurnEnded>()
            session.prompt("Only a bitmap", listOf(bmp))
            val ends = events.drain().filterIsInstance<AgentEvent.TurnEnded>()
            assertEquals(listOf(StopReason.EndTurn, StopReason.EndTurn), ends.map { it.stopReason })
        }

    @Test
    fun theCacheLifetimeComesFromEachRequestAndCompactIsAPrompt() =
        runTest {
            val (adapter, _) = fixture("compact.transcript")
            val session = adapter.start(SessionSpec("/repo"))
            session.prompt("Read the logs")
            session.compact()
            val events = Events(backgroundScope, session).drain()

            // The subagent's 5-minute cache is not the session's; a request read wholly from the
            // cache keeps the hour it was written with.
            assertEquals(
                listOf(3_600_000L, 3_600_000L),
                events.filterIsInstance<AgentEvent.StatsUpdated>().mapNotNull { it.stats.promptCacheTtlMs },
            )
            assertEquals(2, events.filterIsInstance<AgentEvent.TurnEnded>().size)
        }

    @Test
    fun permissionsAndQuestionsRoundTrip() =
        runTest {
            val (adapter, launcher) = fixture("permission.transcript")
            val session = adapter.start(SessionSpec("/repo"))
            val events = Events(backgroundScope, session)
            session.prompt("Clean up")

            val bash = events.next<AgentEvent.PermissionRequested>()
            assertEquals("perm-1", bash.id)
            assertEquals("Bash: rm a.txt", bash.title)
            assertEquals(
                listOf(PermissionKind.AllowOnce, PermissionKind.AllowAlways, PermissionKind.RejectOnce),
                bash.options.map { it.kind },
            )
            session.respond("perm-1", RequestResponse.Option(ClaudeSession.ALLOW_ALWAYS))

            val ask = events.next<AgentEvent.QuestionAsked>()
            assertEquals("Which format?", ask.questions.single().id)
            assertEquals(listOf("Summary", "Detailed"), ask.questions.single().options)
            session.respond("ask-1", RequestResponse.Answers(mapOf("Which format?" to "Summary")))

            val write = events.next<AgentEvent.PermissionRequested>()
            assertEquals(2, write.options.size)
            session.respond("perm-2", RequestResponse.Option(ClaudeSession.REJECT))

            val all = events.drain()
            assertEquals(
                listOf("perm-1", "ask-1", "perm-2", "perm-3"),
                all.filterIsInstance<AgentEvent.RequestResolved>().map { it.id },
            )
            assertEquals(StopReason.EndTurn, all.filterIsInstance<AgentEvent.TurnEnded>().single().stopReason)
            assertEquals(
                6,
                launcher.processes
                    .single()
                    .written.size,
            )
        }

    @Test
    fun requestsLeftOpenAreResolvedWhenTheTurnOrTheProcessEnds() =
        runTest {
            val (adapter, _) = fixture("open-request.transcript")
            val session = adapter.start(SessionSpec("/repo"))
            val events = Events(backgroundScope, session)
            session.prompt("One")
            events.next<AgentEvent.TurnEnded>()
            assertTrue(AgentEvent.RequestResolved("perm-1") in events.seen)
            session.prompt("Two")
            val all = events.drain()
            assertEquals(
                listOf("perm-1", "perm-2"),
                all.filterIsInstance<AgentEvent.RequestResolved>().map { it.id },
            )
            assertTrue(all.indexOf(AgentEvent.RequestResolved("perm-2")) < all.indexOf(AgentEvent.Exited(1)))
        }

    @Test
    fun unansweredControlRequestsFailInsteadOfCancelling() =
        runTest {
            // The core rethrows a cancellation as its own, which would leave the task starting forever.
            fun assertPlainFailure(failure: Throwable?) =
                assertTrue(failure is IllegalStateException && failure !is CancellationException, "$failure")

            val (silent, _) = adapter { while (true) readLine() ?: break }
            assertPlainFailure(runCatching { silent.start(SessionSpec("/repo")) }.exceptionOrNull())

            val (adapter, _) =
                adapter {
                    readLine()
                    emit("""{"type":"control_response","response":{"subtype":"success","request_id":"req_1"}}""")
                    while (true) readLine() ?: break
                }
            val session = adapter.start(SessionSpec("/repo"))
            assertPlainFailure(runCatching { session.cancel() }.exceptionOrNull())
            assertPlainFailure(runCatching { session.setModel("sonnet") }.exceptionOrNull())
            session.close()
        }

    @Test
    fun cancelAndErrorTurns() =
        runTest {
            val (adapter, _) = fixture("cancel.transcript")
            val session = adapter.start(SessionSpec("/repo"))
            val events = Events(backgroundScope, session)
            session.prompt("Work")
            session.cancel()
            assertEquals(StopReason.Cancelled, events.next<AgentEvent.TurnEnded>().stopReason)

            session.prompt("Again")
            val failed = events.next<AgentEvent.TurnEnded>()
            assertEquals(StopReason.Error, failed.stopReason)
            assertEquals("API Error: 529 overloaded", failed.message)
            assertEquals(AgentEvent.Exited(1), events.drain().last())
        }

    @Test
    fun probeReadsVersionAndLogin() =
        runTest {
            val (adapter, _) =
                adapter {
                    when (spec.args) {
                        listOf("--version") -> emit("2.1.304 (Claude Code)")
                        else -> emit("""{"loggedIn":true,"authMethod":"claude.ai"}""")
                    }
                }
            val probe = adapter.probe()
            assertEquals("2.1.304", probe.version)
            assertTrue(probe.versionDrift)
            assertEquals(AuthState.LoggedIn, probe.auth)
        }
}
