# T74. Done

A review of core, storage, CLI, adapters and UI; every finding was re-checked against the code,
and the confirmed ones are fixed in one PR (link in the PR that closes this task).

Storage:

- A state read that fails no longer leaves the store empty for the next save to overwrite: saves
  are refused until Octo restarts (`RoomStateStore`).
- The in-memory fallback imports the JSON files of earlier versions but leaves them in place for
  the next start (`Storage.open`, `JsonImport`).

Processes and core:

- `ProcessLauncher.run` returns when a background grandchild keeps the pipes open: the output
  ends shortly after the process exits. `kill()` force-kills the process tree it saw when called.
- A message queued while a delivery is handed over is kept for the next turn (`AgentMessaging`).
- Cron runs once in the hour clocks repeat, and a time the clocks skip runs once they are past it.
- Removing a task stops it before its worktree goes; a removal that fails leaves the task whole.
- The runtime collector is registered before it starts; a queued task frees its slot only when
  it is not running; publishing finds the PR base before it commits and pushes.
- Setup tool ids are unique; diffs read git's C-quoted paths; a failed answer drops the files saved
  for it; queued prompts keep unique ids across restarts; idle compaction and snoozes share one
  wait.

CLI: `octo task wait` keeps waiting on a queued task.

Adapters:

- Reply timeouts say which request timed out; a JSON-RPC error code that is not an integer no
  longer breaks the read.
- Stopping an ACP agent mid-turn ends the turn as cancelled, not failed.
- Claude's open requests are withdrawn when its turn or process ends.
- Codex input tokens exclude cached ones; Cursor splits answers only for multi-select questions;
  the demo agent survives a closed stdin.

UI: comparison retry starts only the picks that failed; switching agent and publishing survive
closing the dialog; usage reload clears a stale error; alerts are not dropped while Settings is
open; `tokenCount` picks its unit after rounding; the diff list survives two entries with one
path; the transcript follows new output only while the user is at the end.

Tests: `EndToEndTest` puts only git on the PATH. Probing the agent CLIs installed on the machine
took 9-11 s each on a fresh HOME and timed the test out under load.

Left open:

- Concurrent forks share one `octo-fork-index`.
- Codex's per-turn `Usage.inputTokens` still counts cached tokens.
- A comparison retry with one failed pick is blocked, as creating needs two picks.
- The `AgentMessaging` handover race and the in-memory `Storage.open` wiring have no
  deterministic test.

Checked: `./gradlew check` green locally against `pyrlyn/packages` at the commit CI pins.
Regression tests cover each fix outside composables.
