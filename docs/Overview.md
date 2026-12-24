---
title: Octo overview
tags:
  - octo
  - overview
---

# Octo overview

Octo is an open, extensible desktop orchestrator for CLI coding agents. One window runs, shows and
coordinates several agents in parallel. Each task gets its own git worktree and branch, and each
agent is the command-line program the user installed and signed in to themselves.

## Who it is for

A developer who already uses one or more CLI coding agents under their own subscriptions and wants
to run several of them side by side on the same repository, review each task's diff and answer
their permission requests from one place. Octo never reads, stores or forwards an agent's
credentials; see [[architecture#9. Security and trust]].

## Current state

The README states the status as early development. What the repository holds today:

- **A desktop app** (`./gradlew :app:run`), built with Compose Multiplatform on the JVM. The build
  declares DMG, MSI and DEB package formats; CI does not build or publish packages.
- **Agent adapters** for Claude Code, Codex, Cursor, Grok Build, Kimi Code, MiMo Code and ZCode,
  plus Antigravity behind the `antigravity` flag and an in-process demo agent behind `demo-agent`.
  The transports are listed in [[architecture#3. Modules]].
- **Optional features**, each behind a flag that is off by default: publishing pull requests,
  agent messaging, presets, handoff, fork, compare, sidebar sections, the command palette, usage,
  checkpoints, triggers, the agent queue, idle compaction, file previews, notifications, the
  history rail, plugins, remote machines over SSH, moving tasks, the remote API and guest links.
  See [[features]], [[remote-machines]] and [[remote-access]].
- **The `octo` command** (`./gradlew :cli:installDist`), which drives a running Octo through the
  remote-access API; see [[remote-access]].
- **WebAssembly plugins** that add ACP agents and task actions; see [[plugins]].

Not built: a native headless daemon and PTY terminals. The core and the adapters compile for
Kotlin/Native targets so that a daemon can reuse them later, but only the JVM build runs; the
`pty-terminal` flag is reserved. See [[architecture#1. Goals and non-goals]].

Work is tracked as one folder per task under [`plan/`](../plan/); a task folder with a `done.md`
is finished. [roadmap.md](../roadmap.md) and [ideas.md](../ideas.md) are empty at present.

## Related Pyrlyn projects

The build includes three shared builds from [pyrlyn/packages](https://github.com/pyrlyn/packages),
found in a `packages/` folder above the checkout or through an environment variable
(see [[building]]):

| Shared build | Variable | What Octo takes from it |
| --- | --- | --- |
| `shared-settings` | `SHARED_SETTINGS_DIR` | ktlint, detekt, repositories and the optional remote build cache |
| `pyrlyn-wasm` | `KOTLIN_WASM_DIR` | The engine-neutral WebAssembly interface and its Chasm adapter, which run plugins |
| `pyrlyn-macos` | `KOTLIN_MACOS_DIR` | The macOS design's tokens and components that `design` draws with on macOS |

CI checks out `pyrlyn/packages` at a pinned commit for these.

## Where to go next

- [[building]] to build and run it.
- [[using-octo]] and [[configuration]] to use it.
- [[architecture]] and [[Modules]] to change it.
