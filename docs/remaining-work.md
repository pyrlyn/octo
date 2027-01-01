---
title: Remaining work
tags:
  - octo
  - reference
---

# Remaining work

As of 2026-12-31 Octo is in active development and has no release. The desktop app, eight agent
adapters, the optional features in [[features]], remote machines, the remote API and the `octo`
command work, and CI on `main` is green. Of the task cards in [plan/](../plan/README.md), 22 have no
`done.md`; four of those are already in the code and only need closing. The cards stay the record of
detail; this note puts them in order.

## P1: first usable release

- [ ] **Finish the macOS design.** The shell, task screen and composer follow the design; the other
  screens still need a pass against their frames. Done when all 27 screens match in both themes.
  Source: [T63](../plan/T63/task.md), [#79](https://github.com/pyrlyn/octo/pull/79).
- [ ] **Integrated terminal per task.** A shell in the task's worktree, local or over ssh, behind
  `pty-terminal`. Done when the card's list holds; the PTY and terminal libraries need approval
  first. Source: [T43](../plan/T43/task.md).
- [ ] **First installable build.** The build declares DMG, MSI and DEB, but CI builds no packages and
  the repository has no license file. Done when a tagged release carries packages that start on each
  system. Source: [[Overview#Current state]], [[Status]].

## P2: planned scope

- [ ] **Hand over on a usage limit.** The last part of the session handoff. Done when `handoffFallbacks`
  picks the next agent on its own and T62 is closed. Source: [T62.4](../plan/T62.4/task.md),
  [T62](../plan/T62/task.md).
- [ ] **Clearer task conversations.** Plan mode, mentions of another task, grouped tool activity with
  diffs per call. Source: [T44](../plan/T44/task.md), [T49](../plan/T49/task.md),
  [T50](../plan/T50/task.md).
- [ ] **Start work from GitHub.** Open a task from an issue or pull request.
  Source: [T46](../plan/T46/task.md).
- [ ] **Several accounts per agent.** Agent instances with their own config directory.
  Source: [T45](../plan/T45/task.md).
- [ ] **Dev servers of a task.** List, open and stop what a task left running.
  Source: [T48](../plan/T48/task.md).
- [ ] **Robustness remarks.** Stricter attachment ownership, `baseRef` values that start with `-`,
  Codex per-turn input tokens that still count cached ones, retry of a comparison with one failed
  agent. Source: [[2026-12-27-review-notes]], [T74](../plan/T74/done.md).

## P3: polish

- [ ] **Setup and sharing.** First-run setup, import of existing sessions, prompt links, pairing by QR
  code. Source: [T55](../plan/T55/task.md), [T51](../plan/T51/task.md), [T47](../plan/T47/task.md),
  [T56](../plan/T56/task.md).
- [ ] **Navigation and settings.** Sidebar grouped by repository, keyboard navigation and custom
  shortcuts, settings per repository. Source: [T52](../plan/T52/task.md),
  [T53](../plan/T53/task.md), [T57](../plan/T57/task.md).
- [ ] **Background service.** The core without the desktop app, as a user service.
  Source: [T54](../plan/T54/task.md).
- [ ] **Close finished cards.** Add `done.md` to [T39](../plan/T39/task.md),
  [T70](../plan/T70/task.md), [T71](../plan/T71/task.md) and [T73](../plan/T73/task.md) after
  checking what is left; T73 still lists the design file's move to IBM Plex Mono.

## In progress

No feature pull request is open. Dependency updates are listed in
[#104](https://github.com/pyrlyn/octo/issues/104); Java 27 waits there for its checks.
