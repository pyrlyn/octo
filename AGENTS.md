# AGENTS.md — Octo

Before changes, read the current
[Pyrlyn organization policy](https://github.com/pyrlyn/.github/blob/main/docs/Home.md),
including the Markdown filename rule. Apply only
[engineering profiles](https://github.com/pyrlyn/.github/blob/main/docs/profiles/index.md)
relevant to this repository.

Follow more-specific project and nested agent instructions without silently waiving
mandatory organization safety or owner-approval rules. If applicable instructions conflict
or the canonical policy is unavailable for a policy-sensitive change, ask the maintainer.

If an `AGENTS.md` or `CLAUDE.md` exists higher in the tree, follow it too; on conflict, ask the creator.

## What this project is

Octo is an open, extensible desktop orchestrator for CLI coding agents (Claude Code, Codex CLI,
Cursor, Grok CLI, Antigravity and more), written in Kotlin. It runs several agents in parallel,
each in its own git worktree, on the user's own subscriptions.

## Where things are

- `plan/` — tasks, one folder per task; `plan/README.md` holds decisions and reference.
- `roadmap.md` — approved work not yet in `plan/`.
- `ideas.md` — unapproved ideas.
- `docs/research.md` — Phase 1 research; `docs/architecture.md` — Phase 2 architecture.
- `toolchain.md` — programs and packages the project uses.

## Rules

- Code, docs, comments, commits and PR text in English.
- Every change goes through a PR. Do not push `main` directly and never force-push.
- Core and every adapter have tests. Adapters are tested against recorded or fake agent output;
  no real accounts or credentials in tests.
- Tests never touch the real `HOME`: point every agent's config directory at a temp dir.
- ktlint and detekt must be clean.
- Optional features sit behind a feature flag; the core works with every flag off.
- Third-party libraries are wrapped behind our own interfaces. A new third-party dependency
  needs the creator's approval.
- Adding an agent means adding an adapter module and registering it; no changes to core or UI.

## Documentation

The repository root is the Obsidian vault (`.obsidian/`); notes live in `docs/` and start
from `docs/Home.md`. This vault uses internal wiki-links and embeds; use
Markdown links for external URLs and source files.
Follow the [organization Markdown vault rules](https://github.com/pyrlyn/.github/blob/main/docs/markdown-vault.md).

## CI workflows

The project-specific CUE definitions are in `ci/cue` and use [pyrlyn/ci](https://github.com/pyrlyn/ci).
Follow the [CUE-generated CI profile](https://github.com/pyrlyn/.github/blob/main/docs/profiles/ci-cue.md).
Use these actual generator commands:

```bash
bash ci/cue/gen.sh         # write the workflows
bash ci/cue/gen.sh check   # fail when they differ
bash ci/cue/gen.sh update  # take the newest pyrlyn/ci, then write them
```
