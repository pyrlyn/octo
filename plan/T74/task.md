---
status: in progress
priority: P1
complexity: 3
readiness: 100%
agent: Claude Code / claude-opus-5-5
---

# T74. Fix bugs found in the project review

The creator asked for a review of the whole project and a fix for every bug it finds. A
read-only review covered core, storage, CLI, adapters and UI; each finding was re-checked
against the code before it went on this list. Done means every confirmed bug below is fixed
with a regression test where the code is testable, and `./gradlew check` is green.

Plan:

1. Storage: a failed state read must not let the next save delete every task
   (`RoomStateStore`); the in-memory fallback must not import and rename the JSON files of
   earlier versions (`Storage.open`).
2. Processes: `ProcessLauncher.run` must return when a background grandchild keeps the pipes
   open (`JvmProcessLauncher.awaitExit`); `kill()` force-kills the process tree it saw at kill
   time, not the one left after the root exited.
3. Messaging: a message queued while a delivery is handed over is kept (`AgentMessaging`).
4. CLI: `octo task wait` keeps waiting on a queued task.
5. UI: comparison retry starts only the picks that failed; switching agent or publishing
   survives closing the dialog; usage reload clears a stale error; alerts are not dropped
   while Settings is open; `tokenCount` picks its unit after rounding; the diff list does not
   crash on two entries with one path and opens each file at its top; the transcript follows
   new output only when already at the end.
6. Findings from the orchestrator and adapter reviews, once checked.

Check: a regression test per fix where the code is not a composable; `./gradlew check` green.
