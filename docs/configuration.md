---
title: Configuration
tags:
  - octo
  - reference
---

# Configuration

Octo reads `config.json` from the Octo home: `OCTO_HOME`, or the platform's app data folder.
Every key is optional.

| Key | What it sets | Details |
| --- | --- | --- |
| `flags` | Optional features, by flag name: `{ "flags": { "fork": true } }`. | [Flags](#flags) |
| `defaultPermissionMode` | Permission mode of new tasks: `Supervised` (default), `AutoAcceptEdits`, `Auto` or `FullAccess`. | [[using-octo#Permission modes]] |
| `worktreeSetup` | A repository's top-level path to a shell command run in each new worktree. | [[using-octo#Worktree setup]] |
| `machines` | Remote machines (`id`, `host`, optional `port`, `worktrees`, `maxRunningAgents`, `repos`). Needs `remote-ssh`. | [[remote-machines]] |
| `remoteAccess` | `port` (default 47470) and `publicUrl` of the remote API. Needs `remote-access`. | [[remote-access]] |
| `triggers` | Scheduled and webhook tasks. Needs `triggers`. | [[features#Triggers]] |
| `maxRunningAgents` | Agents allowed at once on this computer. Needs `queue`. | [[features#Agent queue]] |
| `compactIdleMinTokens` | Context size from which idle Claude conversations are compacted (200K by default; 0 compacts all). Needs `compact-idle`. | [[features#Compacting idle conversations]] |
| `handoffFallbacks` | Agents that take a task over when its agent hits a usage limit, in order: `[{ "agent": "codex", "model": "gpt-5" }, { "agent": "cursor" }]`; `model` is optional. Needs `handoff`. | [[features#Going on after a usage limit]] |
| `maxChildTasks` | Child tasks, forks included, one task may have (default 10); 0 turns the messaging `create_task` tool off. | [[features#Agent messaging]] |
| `notifications` | Turns single notification events off, such as `{ "done": false }`. Needs `notifications`. | [[features#Notifications]] |
| `appearance` | `theme` (`System`, `Light`, `Dark`), `transparency` (`Glass`, `Opaque`) and `density` (`Compact`, `Normal`, `Comfortable`). | |

## Flags

| Flag | Page |
| --- | --- |
| `demo-agent` | [[using-octo#Demo agent]] |
| `antigravity` | Runs Google Antigravity through its ACP server. |
| `git-publish`, `agent-messaging`, `presets`, `handoff`, `fork`, `compare`, `sections`, `palette`, `usage`, `checkpoints`, `triggers`, `queue`, `compact-idle`, `previews`, `notifications`, `history-rail`, `plugins` | [[features]] |
| `remote-ssh`, `move-task` | [[remote-machines]] |
| `remote-access`, `guest-share` | [[remote-access]] |
