# Transfer queue: overlap copies with encodes

## Context
Today a job holds one of its worker's `maxConcurrent` slots for its whole run: stage-in, encode, stage-out
(`Scheduler.hasSlot`, `JobRunner.execute`). On a "server holds the files, this PC encodes" setup with
`maxConcurrent = 1`, the CPU sits idle while the next source downloads over ssh, and the network sits idle while
ffmpeg runs. Goal: keep the encoder busy by moving network copies into their own queue.

User decisions:
- Downloads (stage-in) run in a separate transfer queue, alongside encodes.
- Uploads (stage-out) use the same transfer queue: a finished encode frees its encode slot at once.
- New per-machine setting **Max transfers** (default 1), next to Max concurrent. Stage-ins and stage-outs share it.
- Downloads run ahead by at most one input per encode slot, so disk use stays bounded.
- New queue state "Downloaded, waiting for encoder". Cancel/remove deletes the staged copy. After a restart the job
  keeps its download and waits again (no re-download).

## Approaches
1. **Scheduler drives phases (picked).** The executor runs one phase per call; jobs rest in persisted states
   between phases; the dispatcher, which already makes every start decision in queue order, picks the slot type per
   phase. Fits the single-dispatcher design, keeps queue-order fairness, and the rest states survive restarts.
2. One coroutine per job that waits on per-machine semaphores at phase boundaries. Fewer scheduler changes, but
   waiting jobs grab permits in wake-up order instead of queue order, wait reasons get split between two places, and
   restart recovery still needs the new persisted states. Rejected.
3. Only stage-in leaves the encode slot. Rejected by the user: uploads waste the slot the same way.

## Job states
Two new rest states (nothing running, not `active`):
- `Staged`: the source is copied into the worker job dir (`in.<ext>`) and probed; waits for an encode slot.
- `Encoded`: ffmpeg exited 0, `out.<ext>` is in the worker job dir, `encodePid` kept; waits for a transfer slot to
  stage out. Replaces today's "kept encode" (`Encoding` + `encodePid` + `error`) as the stage-out retry state:
  `keepForRetry` now saves `Encoded` (with `error`).

Flow:
- Needs a copy (`source.machine != worker`): `Queued` → [transfer slot] `StagingIn` → `Staged` → [encode slot]
  `Encoding` → `Encoded` → [transfer slot] `StagingOut` → `AwaitingReview`.
- No copy (source on the worker): `Queued` → [encode slot] `Encoding` → `Encoded` → [no slot] `StagingOut` →
  `AwaitingReview`. Probing happens in the encode phase, as today.

Copies that never leave one machine (stage-out when `source.machine == worker`) skip the transfer queue: they
start as soon as the job is `Encoded`. Hop copies (remote source, other remote worker) count as one transfer.

## Executor
`JobExecutor` runs exactly one phase per call, chosen by the job's state:
- Queued with a copy → stage-in: job dir, probe, copy. Returns `Staged` | `Failed`.
- Queued without a copy, or `Staged` → launch + poll. `Encoding` with `encodePid` → re-attach + poll. Returns
  `Encoded` | `Failed`. A `Staged` job whose `in.<ext>` is gone fails with "staged input missing".
- `Encoded` → stage-out. Returns `AwaitingReview` | `Encoded` with `error` (kept, retried later).

`prepareAndLaunch` splits into a stage-in part and a launch part. Cancellation rules per phase stay as today:
- A non-user cancel during stage-in cleans up and requeues.
- A non-user cancel during an encode leaves it detached.
- A non-user cancel during stage-out keeps the encode, so the job goes back to `Encoded`.
- A user cancel kills the encode and cleans up.

## Scheduler
Per worker it counts running coroutines by slot type:
- **encode slots** (`maxConcurrent`): running encode phases, re-attaches included.
- **transfer slots** (`maxTransfers`): running stage-ins and stage-outs that copy between machines.
- **run-ahead**: `StagingIn` + `Staged` jobs on the worker, at most `maxConcurrent`.

Dispatch, in queue order, one decision per job:
- `Encoding` + `encodePid`, not running (after a restart): re-attach, regardless of slots and `isOnline`, as today.
  It counts toward the encode slots.
- `Queued` / `BlockedLowDisk` with a copy: needs a free transfer slot, run-ahead room, worker and source online,
  and the disk check (free ≥ 2 × input, unchanged). Starts stage-in.
- `Queued` / `BlockedLowDisk` without a copy: needs a free encode slot, worker online, and the disk check. Starts
  the encode.
- `Staged`: needs a free encode slot and the worker online. No second disk check: the input already sits on the
  worker.
- `Encoded`: needs a transfer slot if the copy crosses machines, worker and source online, and its retry time
  reached. Today's kept-encode backoff (`retryAt` / `retryBackoff`) moves here.

Wait reasons cover `Staged` and `Encoded` too (e.g. "waiting: server offline").

User actions on the rest states:
- Cancel on `Staged` / `Encoded` → `Cancelled` + `cleanupPending`, then cleanup (as `cancelKept` does now).
- Remove on `Staged` / `Encoded` → the cleanup-then-remove path.
- Retry and reassign are not offered for `Staged` / `Encoded`.

## Persistence (`JobStore.recover`)
- `Staged` and `Encoded` stay as they are.
- `StagingOut` with `encodePid` → `Encoded` (was `Encoding`; ffmpeg already exited 0).
- `StagingIn` → `Interrupted`, unchanged.
- An old jobs.json with a kept encode (`Encoding` + pid) re-attaches, polls `EXIT:0` and becomes `Encoded`.

## Settings + UI
- `MachineSettings.maxTransfers: Int = 1`, plus a 1–16 stepper "Max transfers" under Max concurrent in Settings.
- Queue labels:
  - `Staged`: "Downloaded", tooltip "Source copied to the worker; waiting for a free encode slot."
  - `Encoded`: "Encoded", tooltip "Encode finished; waiting for a free transfer slot to copy it back."
- Both states show the Cancel button and wait reasons. The "kept" warning (`QueueRow.kept`) keys on
  `Encoded && error != null`.

## Non-goals
- Per-source-machine transfer limits. Slots count on the worker; a call made for this design.
- Accounting for the output size of encodes that are running or `Staged` in the disk check (today's rule stays).
- Bandwidth limiting.

## Tests
- `SchedulerSpec`: the fake executor gets the phase model. New cases:
  - a stage-in runs while an encode runs;
  - run-ahead stops at `maxConcurrent`;
  - `maxTransfers` is respected across stage-ins and stage-outs;
  - a finished encode frees its slot before its stage-out;
  - stage-outs on the same machine skip the transfer slot;
  - cancel/remove on `Staged` / `Encoded`;
  - the `Encoded` retry backoff.
- `JobRunnerSpec`: each phase from its state, a missing staged input, cancellation per phase.
- `JobStoreSpec`: the recovery mappings above.
- `SettingsSpec`: `maxTransfers` default and round-trip.
