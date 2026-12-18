---
title: Octo modules
tags:
  - octo
  - module
---

# Octo modules

The Gradle build has 28 modules, listed in [settings.gradle.kts](../settings.gradle.kts). This note
gives each one's path, purpose, entry points and dependencies. [[architecture#3. Modules]] explains
the design behind them in more depth.

Two convention plugins in [buildSrc](../buildSrc/src/main/kotlin/) set the shape of a module:

- `octo.kmp`: Kotlin Multiplatform with a `jvm` target and the host's native target (`macosArm64`,
  `linuxX64` or `mingwX64`); `-Pocto.allNativeTargets=true` builds all three.
- `octo.compose`: Kotlin/JVM with Compose Multiplatform.

Both compile with JDK 25 and treat every warning as an error.

## Dependency graph

```mermaid
graph TD
    app --> ui
    app --> storage
    app --> adapters["adapters:claude, codex, cursor, grok, kimi, mimo, zcode, antigravity, plugin"]
    app --> demo["adapters:demo"]
    ui --> features["feature:agents, devices, diff, newtask, onboarding, palette, settings, task, usage"]
    features --> common["feature:common"]
    common --> core
    common --> design
    adapters --> base["adapters:base"]
    base --> core
    demo --> core
    storage --> core
    cli --> core
    testing --> core
```

`testing` is a test-only dependency of the other modules. Neither `core` nor any UI module depends
on an adapter, and `design` depends on no other Octo module.

## core

Path: [core/](../core/). Plugin: `octo.kmp`. Depends on kotlinx-coroutines, kotlinx-io,
kotlinx-serialization and the `wasm` interface from pyrlyn-wasm; krontab on the JVM only.

The domain and everything that is not UI or agent-specific. `commonMain` holds the logic and
`jvmMain` the platform implementations. The packages under `octo.core`:

| Package | Holds |
| --- | --- |
| `agent` | The adapter SPI: `AgentAdapter`, `AgentEvent`, `PermissionMode` and the `AdapterRegistry` |
| `orchestrator` | `OctoCore`, the one interface the UI calls, and `Orchestrator`, which implements it; prompt queues, the start queue, checkpoints, idle compaction, task moves and worktree setup |
| `task`, `status` | `Task`, the transcript, attachments and the agent status model |
| `flags`, `config` | `FeatureFlag`, `FeatureFlags`, the core's flag list `CoreFlags`, and `config.json` (`OctoConfig`, `ConfigFile`) |
| `git` | Git, worktrees, the diff parser and the GitHub CLI wrapper, all through the process API |
| `process`, `remote` | `ProcessLauncher` and `ProcessMonitor`, their JVM implementations, and `SshProcessLauncher` for remote machines |
| `access`, `http` | The remote API (`RemoteApi`, `ApiBodies`), paired devices, guest shares and the loopback HTTP server |
| `messaging` | The agent-messaging MCP handler and its HTTP server |
| `plugins` | `PluginLoader`, `PluginManifest` and the plugin ABI |
| `publish`, `handoff`, `compare`, `preset`, `triggers`, `usage`, `notify`, `terms` | One optional feature's core logic each |
| `paths`, `io`, `persist`, `attachments` | `OctoPaths`, atomic files, the store interfaces and the attachment store |

Entry points: [OctoCore.kt](../core/src/commonMain/kotlin/octo/core/orchestrator/OctoCore.kt),
[AgentAdapter.kt](../core/src/commonMain/kotlin/octo/core/agent/AgentAdapter.kt),
[CoreFlags.kt](../core/src/commonMain/kotlin/octo/core/flags/CoreFlags.kt).

## storage

Path: [storage/](../storage/). Plugin: `octo.kmp` with Room and KSP. Depends on `core`.

Keeps everything Octo persists except its configuration in one SQLite database through Room and
the bundled SQLite driver. `Storage` opens the database and never fails: a database that cannot be
opened is moved aside, and failing that Octo runs on one in memory. The module implements the
core's store interfaces and imports the JSON files of earlier versions once. It has no `mingwX64`
target (`octo.windowsNative=false` in its `gradle.properties`); Windows uses it on the JVM.
Schemas are exported to [storage/schemas/](../storage/schemas/). See [[architecture#8. Persistence]].

Entry point: [Storage.kt](../storage/src/commonMain/kotlin/octo/storage/Storage.kt).

## adapters:base

Path: [adapters/base/](../adapters/base/). Plugin: `octo.kmp`. Depends on `core`.

The shared code adapters are built from:

- `CliAgentAdapter`: an agent that is the user's installed CLI, found on `PATH` and probed for its
  version.
- `BaseAgentAdapter`: a CLI whose whole session is one long-running process.
- `ProcessAgentSession`: a session over one process that speaks line-framed text.
- `JsonRpcPeer` and `JsonRpcAgentSession`: JSON-RPC 2.0 over newline-framed text.
- `AcpAgentAdapter` and `AcpSession`: a generic ACP client over stdio.

## adapters:&lt;agent&gt;

Plugin: `octo.kmp`. Each depends on `adapters:base`, except `demo`, which depends on `core` only.
Tests replay recorded transcripts from the module's `src/commonTest/fixtures/` folder.

| Module | Path | Adapter class |
| --- | --- | --- |
| `adapters:claude` | [adapters/claude/](../adapters/claude/) | `ClaudeAdapter` |
| `adapters:codex` | [adapters/codex/](../adapters/codex/) | `CodexAdapter` |
| `adapters:cursor` | [adapters/cursor/](../adapters/cursor/) | `CursorAdapter` |
| `adapters:grok` | [adapters/grok/](../adapters/grok/) | `GrokAdapter` |
| `adapters:kimi` | [adapters/kimi/](../adapters/kimi/) | `KimiAdapter` |
| `adapters:mimo` | [adapters/mimo/](../adapters/mimo/) | `MimoAdapter` |
| `adapters:zcode` | [adapters/zcode/](../adapters/zcode/) | `ZCodeAdapter` |
| `adapters:antigravity` | [adapters/antigravity/](../adapters/antigravity/) | `AntigravityAdapter` |
| `adapters:demo` | [adapters/demo/](../adapters/demo/) | `DemoAdapter`, in-process, no binary |
| `adapters:plugin` | [adapters/plugin/](../adapters/plugin/) | `PluginAgentAdapter`, for agents a plugin's manifest declares |

The transport and binary of each agent are in the table in [[architecture#3. Modules]]. The Claude
and Codex modules also read the agents' own history files for usage figures (`ClaudeHistory`,
`CodexHistory`).

## design

Path: [design/](../design/). Kotlin Multiplatform with Compose, `jvm` target only. Depends on the
Compose runtime, foundation and UI libraries and on the `macos` package from pyrlyn-macos.

The design system: tokens, the theme, the glass surface and the reusable controls. It knows no
Octo type. IBM Plex Mono is bundled under `design/src/jvmMain/resources/fonts`. Its one test,
`CrispShotsTest`, renders screenshots; CI runs it on Linux and Windows and uploads the pictures as
artifacts.

## feature:common

Path: [feature/common/](../feature/common/). Plugin: `octo.compose`. Depends on `core` and
`design`.

Pieces several features share that know Octo's types: the agent choice, the attachment input, the
directory picker, permission-mode and status labels, the vendor terms notice and `AppOpener`.

## feature:&lt;name&gt;

Plugin: `octo.compose`. Each depends on `feature:common`; `onboarding` also depends on `newtask`.
A feature holds its screens and their view models under `octo.feature.<name>`.

| Module | Path | Holds |
| --- | --- | --- |
| `feature:task` | [feature/task/](../feature/task/) | The task screen: transcript, composer, request panel, plan panel, context and token summaries, history rail, and the publish, share, switch-agent and move-task dialogs |
| `feature:diff` | [feature/diff/](../feature/diff/) | The diff view and `FilePreviewer` for the `previews` flag |
| `feature:newtask` | [feature/newtask/](../feature/newtask/) | The new-task dialog |
| `feature:onboarding` | [feature/onboarding/](../feature/onboarding/) | Onboarding, which ends by handing a draft to the new-task dialog |
| `feature:agents` | [feature/agents/](../feature/agents/) | The agents screen |
| `feature:usage` | [feature/usage/](../feature/usage/) | The usage screen |
| `feature:devices` | [feature/devices/](../feature/devices/) | The devices dialog for pairing |
| `feature:palette` | [feature/palette/](../feature/palette/) | The command palette |
| `feature:settings` | [feature/settings/](../feature/settings/) | The settings screen |

## ui

Path: [ui/](../ui/). Plugin: `octo.compose`. Depends on every `feature:*` module.

The shell: the window, sidebar, toolbar and notification tray. `ViewModels` builds every feature's
view model, `MainViewModel` holds the shell's state, and `octo.ui.window` holds the per-OS window
code. Entry point: [OctoApp.kt](../ui/src/main/kotlin/octo/ui/OctoApp.kt).

## app

Path: [app/](../app/). Plugin: `octo.compose` with Compose Hot Reload. Depends on `ui`, `storage`,
every adapter module and the Chasm WebAssembly runtime.

The desktop application. [Main.kt](../app/src/main/kotlin/octo/app/Main.kt) resolves the Octo home,
opens `Octo` and shows the window. [Adapters.kt](../app/src/main/kotlin/octo/app/Adapters.kt) lists
the built-in adapters in `builtInAdapters`; adding an agent means adding its adapter there.
`RemoteMachines.kt` wires the machines from `config.json`. Run it with `./gradlew :app:run`.

## cli

Path: [cli/](../cli/). Kotlin/JVM with the `application` plugin. Depends on `core` and Clikt.

The `octo` command. It talks to a running Octo only through the remote-access API and shares the
request and response bodies with the core. Main class: `octo.cli.MainKt`. Build it with
`./gradlew :cli:installDist`; usage is in [[remote-access]].

## testing

Path: [testing/](../testing/). Plugin: `octo.kmp`. Depends on `core`.

Test helpers the other modules use: `FakeProcessLauncher`, which replays recorded agent output
instead of running a real CLI, `FakeOctoCore` for view-model tests, `Events`, fixture loading and
temp directories.
