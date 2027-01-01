---
title: Octo documentation
aliases:
  - Home
tags:
  - octo
  - moc
---

# Octo documentation

Octo is a desktop orchestrator for CLI coding agents, written in Kotlin. This note is the map of
the vault: every note under `docs/` is linked from here.

## Start here

- [[Overview]]: what Octo is, what works today and how it relates to other Pyrlyn projects.
- [[building]]: JDK, the shared builds, the Gradle tasks, Hot Reload and IDE setup.
- [[using-octo]]: agents, queued messages, the demo agent, permission modes and worktree setup.

## Using Octo

- [[configuration]]: every `config.json` key and feature flag.
- [[features]]: the optional features, one section per flag.
- [[remote-machines]]: tasks over SSH and moving a task between machines.
- [[remote-access]]: the JSON API, guest links and the `octo` command.
- [[plugins]]: the WebAssembly plugin ABI and its sandbox.

## How it is built

- [[architecture]]: goals, toolchain, modules, the adapter SPI, the status model, feature flags,
  the core API, persistence, security and testing.
- [[Modules]]: every Gradle module with its path, entry points and dependencies.
- [[research]]: the Phase 1 research the architecture builds on.

## Working on Octo

- [[contributing]]: checks, formatting and the CI workflows.
- [[building]]: the toolchain and the commands.
- [[remaining-work]]: what is left to do, by priority, with links to the task cards.

## Root files

These stay plain Markdown outside the vault's conventions:

- [README.md](../README.md): the short introduction and quick start.
- [AGENTS.md](../AGENTS.md): the project rules.
- [toolchain.md](../toolchain.md): every program and package the project uses, with versions.
- [plan/README.md](../plan/README.md): the creator's decisions; `plan/` holds one folder per task.
- [roadmap.md](../roadmap.md): approved work not yet in `plan/`.
- [ideas.md](../ideas.md): ideas not approved yet.
- [brand/README.md](../brand/README.md): the logo files and how to use them.

## Review notes

- [[2026-12-27-review-notes|Review notes (Dec 27)]]: remarks from the review of Dec 27, 2026.
