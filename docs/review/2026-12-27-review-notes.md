---
title: Review notes (Dec 27)
tags:
  - octo
  - research
---

# Review notes (Dec 27)

Remarks from a review of `main` on 2026-12-27, centred on the core: attachments (including the fix in #105), the git workspace and worktree handling, task creation from the remote API, and process launching. No bugs were found; two robustness points follow.

## Attachment ownership checks only the depth of a path

`LocalAttachmentStore.owns` and `RemoteAttachmentStore.owns` ([AttachmentStore.kt](../../core/src/commonMain/kotlin/octo/core/attachments/AttachmentStore.kt) lines 73 and 110) accept any path with no `..` whose grandparent is the attachments root. They do not check that the middle segment is a task folder, so `<root>/./name` and, on a remote machine, `<root>//name` pass and name a file directly in the root; `<root>/<task>/` (a trailing slash) passes too and then fails in `rm -f`. Nothing outside the root is reachable, but the check is looser than the comment ("only files Octo wrote are touched").

Suggestion: check the middle segment with the same `TASK_FOLDER` pattern that `folder()` uses, and the last one against the `fileName()` shape (8 hex digits, a dash, safe characters).

Done as suggested.

## `baseRef` is passed to git without an end-of-options marker

`GitWorkspace.createWorktree` ([Workspace.kt](../../core/src/commonMain/kotlin/octo/core/git/Workspace.kt) line 150) passes `branch`, `path` and `baseRef` as positional arguments to `git worktree add`. `baseRef` comes from the window or from a paired device's `POST /tasks`; a value starting with `-` is read by git as an option instead of a ref, which gives a confusing error or a different worktree than asked for.

Suggestion: refuse a `baseRef` that starts with `-` where task requests are validated, or resolve it first with `git rev-parse --verify --end-of-options <ref>^{commit}` and pass the resulting commit.

Done: `GitWorkspace.createWorktree` refuses it.
