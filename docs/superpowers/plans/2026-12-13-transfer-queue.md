# Transfer Queue Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Run copies (stage-in and stage-out) in a per-worker transfer queue that runs alongside encodes, so encode slots are only held while ffmpeg runs.

**Architecture:** The executor runs one phase per call: stage-in, encode, or stage-out, chosen by the job's state. Between phases, jobs rest in two new persisted states, `Staged` and `Encoded`. The scheduler's single dispatcher picks each phase's slot type: an encode slot (`maxConcurrent`), a transfer slot (`maxTransfers`), or none. It also caps run-ahead at `maxConcurrent` downloaded-or-downloading jobs per worker.

**Tech Stack:** Kotlin/JVM, kotlinx.coroutines, kotlinx.serialization, Compose Desktop, Kotest.

**Spec:** `docs/superpowers/specs/2026-12-13-transfer-queue-design.md`

## Global Constraints

- `MachineSettings.maxTransfers: Int = 1`, editable 1–16.
- Run-ahead per worker: `StagingIn` + `Staged` jobs ≤ `maxConcurrent`.
- Disk check unchanged (free ≥ 2 × `inputSize`), done only when a job leaves `Queued` / `BlockedLowDisk`.
- Stage-out with `source.machine == worker` uses no transfer slot. Hop copies count as one transfer on the worker.
- Transfer phases start only when the worker **and** the source are online.
- Queue copy: `Staged` → label "Downloaded", tooltip "Source copied to the worker; waiting for a free encode slot." `Encoded` → label "Encoded", tooltip "Encode finished; waiting for a free transfer slot to copy it back."
- Run tests from the repo root: `./gradlew --stop; env -u LD_LIBRARY_PATH ./gradlew :composeApp:jvmTest --tests '<Spec>'` (the daemon keeps a bad `LD_LIBRARY_PATH` otherwise).

## Review Focus

1. The worker's temp dir is wiped while a job sits `Staged` (reboot, manual cleanup). The encode phase fails with "staged input missing" and doesn't feed ffmpeg a missing file. Test in Task 2.
2. The user removes a `Staged` job while the dispatcher could start its encode. The job is never started while its cleanup runs. Test in Task 3.
3. The source server goes offline while a job is `Encoded`. The job waits with a wait reason, doesn't start a stage-out that fails, and doesn't burn its retry backoff. Test in Task 3.
4. A jobs.json from before this change holds a kept encode (`Encoding` + pid + error). It re-attaches at start and continues through `Encoded` to review. Test in Task 2 (runner) and Task 3 (re-attach ignores slots).
5. A shutdown (non-user cancel) right at the start of an encode or stage-out phase, while the job still shows `Staged` / `Encoded`. The job keeps its rest state; the staged input and encode aren't deleted. Test in Task 2.

---

### Task 1: Model, persistence, settings

**Files:**
- Modify: `composeApp/src/jvmMain/kotlin/zip/sadan/transcode/job/Job.kt`
- Modify: `composeApp/src/jvmMain/kotlin/zip/sadan/transcode/store/JobStore.kt` (`recover`)
- Modify: `composeApp/src/jvmMain/kotlin/zip/sadan/transcode/store/Settings.kt`
- Modify: `composeApp/src/jvmMain/kotlin/zip/sadan/transcode/ui/QueueScreen.kt` (`label`, `description` only: their `when` must stay exhaustive)
- Create: `composeApp/src/jvmTest/kotlin/zip/sadan/transcode/job/JobPhaseSpec.kt`
- Test: `composeApp/src/jvmTest/kotlin/zip/sadan/transcode/store/JobStoreSpec.kt`, `.../store/SettingsSpec.kt`

**Interfaces:**
- Produces:
  - `JobState.Staged` and `JobState.Encoded`, added after `StagingIn` and `Encoding` respectively. Neither is `active` or `terminal`.
  - `enum class Phase { StageIn, Encode, StageOut }`, in `Job.kt`.
  - `val Job.needsCopy: Boolean`, which is `source.machine != worker`.
  - `fun Job.nextPhase(): Phase?`:
    - `Queued` / `BlockedLowDisk` → `StageIn` if `needsCopy`, else `Encode`.
    - `Staged` → `Encode`.
    - `Encoding` with `encodePid != null` → `Encode` (re-attach).
    - `Encoded` → `StageOut`.
    - Anything else → `null`.
  - `fun Job.usesTransferSlot(phase: Phase): Boolean`: `StageIn`, or `StageOut` when `needsCopy`.
  - `MachineSettings.maxTransfers: Int = 1`.

- [ ] **Step 1: Write failing tests**

`JobPhaseSpec`:
```kotlin
test("nextPhase per state and copy need") {
    val local = job(source = Machine.Local, worker = Machine.Local)
    val pulled = job(source = Machine.Remote("srv"), worker = Machine.Local)
    local.nextPhase() shouldBe Phase.Encode
    pulled.nextPhase() shouldBe Phase.StageIn
    pulled.copy(state = JobState.BlockedLowDisk).nextPhase() shouldBe Phase.StageIn
    pulled.copy(state = JobState.Staged).nextPhase() shouldBe Phase.Encode
    pulled.copy(state = JobState.Encoding, encodePid = 1).nextPhase() shouldBe Phase.Encode
    pulled.copy(state = JobState.Encoding).nextPhase() shouldBe null
    pulled.copy(state = JobState.Encoded).nextPhase() shouldBe Phase.StageOut
    pulled.copy(state = JobState.AwaitingReview).nextPhase() shouldBe null
}
test("transfer slot: stage-in always, stage-out only across machines, encode never") {
    val pulled = job(source = Machine.Remote("srv"), worker = Machine.Local)
    val local = job(source = Machine.Local, worker = Machine.Local)
    pulled.usesTransferSlot(Phase.StageIn) shouldBe true
    pulled.usesTransferSlot(Phase.StageOut) shouldBe true
    pulled.usesTransferSlot(Phase.Encode) shouldBe false
    local.usesTransferSlot(Phase.StageOut) shouldBe false
}
test("Staged and Encoded are neither active nor terminal") {
    listOf(JobState.Staged, JobState.Encoded).forEach { it.active shouldBe false; it.terminal shouldBe false }
}
```
(Local `job(source, worker, state = Queued)` helper, same shape as `SchedulerSpec.job`.)

In `JobStoreSpec."load rules for interrupted states"`:
- Change: `byId["outpid"]!!.state shouldBe JobState.Encoded`. Pid and `finalMoveStarted` are still kept.
- Add: `staged` (`Staged`, `workerJobDir = "/w/s"`) and `encoded` (`Encoded`, `encodePid = 7`) both reload unchanged.

`SettingsSpec`: new test `"maxTransfers defaults to 1 and round trips"`. `MachineSettings(Machine.Local).maxTransfers shouldBe 1`. Then save `maxTransfers = 3`, reload with a new store, and get 3.

- [ ] **Step 2: Run, expect compile failure** (`Phase`, `Staged`, `maxTransfers` undefined)

Run: `./gradlew --stop; env -u LD_LIBRARY_PATH ./gradlew :composeApp:jvmTest --tests '*JobPhaseSpec' --tests '*JobStoreSpec' --tests '*SettingsSpec'`

- [ ] **Step 3: Implement**

- Add the states and helpers to `Job.kt`.
- In `recover`: `StagingOut` with `encodePid != null` → `Encoded`, and the KDoc says why (ffmpeg already exited 0). Everything else is unchanged; `Staged` / `Encoded` fall to `else -> job`.
- Add `maxTransfers` to `MachineSettings`.
- Add the two Queue labels and descriptions from Global Constraints.

- [ ] **Step 4: Run the same command, expect PASS**

- [ ] **Step 5: Commit** `git commit -m "add Staged/Encoded job states, phases and maxTransfers setting"`

---

### Task 2: JobRunner runs one phase per call

**Files:**
- Modify: `composeApp/src/jvmMain/kotlin/zip/sadan/transcode/job/JobRunner.kt`
- Test: `composeApp/src/jvmTest/kotlin/zip/sadan/transcode/job/JobRunnerSpec.kt`

**Interfaces:**
- Consumes: `Phase`, `Job.nextPhase()`, `Job.needsCopy`, `JobState.Staged/Encoded` (Task 1).
- Produces: `JobExecutor.execute` keeps its signature and runs the single phase `job.nextPhase()`. New KDoc contract:
  - `StageIn` → `Staged` | `Failed`.
  - `Encode` → `Encoded` | `Failed`.
  - `StageOut` → `AwaitingReview` | `Encoded` with `error` set (encode kept, retry later).
  - On coroutine cancellation it persists and rethrows. A non-user cancel leaves a `Staged` / `Encoded` job as it was.
  - `nextPhase() == null` throws `IllegalArgumentException`.

- [ ] **Step 1: Add a test helper and migrate the existing tests**

In `JobRunnerSpec`, add:
```kotlin
/** Runs phases until the job rests somewhere other than a phase boundary (Staged, or Encoded without an error). */
private suspend fun JobRunner.runToRest(job: Job, onProgress: (JobProgress) -> Unit, userCancelled: () -> Boolean): Job {
    var j = execute(job, onProgress, userCancelled)
    while (j.state == JobState.Staged || (j.state == JobState.Encoded && j.error == null)) j = execute(j, onProgress, userCancelled)
    return j
}
```
Then:
- Replace every `runner.execute(` / `e.runner().execute(` / `r.execute(` call with `runToRest(` (remote context included).
- Change the kept-encode expectations from `JobState.Encoding` to `JobState.Encoded` in these tests:
  - "stage-out still failing after 5 attempts…"
  - "Review Focus 3…"
  - "final mv failing outright…"
  - "a non-transport exception during stage-out…"
  - "shutdown during stage-out keeps the encode…"
  - "crash mid-copy during stage-out…" (`reloaded.state shouldBe JobState.Encoded`)
- Update the test names that say "Encoding + pid" to say "Encoded".

- [ ] **Step 2: Write failing tests for the new behaviour**

The local suite needs a worker that isn't the source. Add `FAKE = Machine.Remote("fake")`:
- In `Env.settings`, add `MachineSettings(FAKE, tempDir = "tmp-home/tc")`.
- In `Env.runner`, default `runnerFor` to `{ m -> if (m == FAKE) LocalRunner() else registry.runner(m) }`.
- Add `fun Env.pulledJob(input)`: like `job` but with `worker = FAKE`.
- Make `runner.copy` a plain local file copy (`File(from.path).copyTo(File(to.path), overwrite = true)`; delete the source when `move`).

The source stays `Local`, so ffprobe works unchanged. New tests:

```kotlin
test("pulled job: stage-in phase ends Staged with the probed input in the job dir, no encode started") {
    val r = e.runner().apply { copy = localCopy }
    val staged = r.execute(job, e::record) { false }
    staged.state shouldBe JobState.Staged
    staged.encodePid shouldBe null
    staged.inputDurationSec.shouldNotBeNull()
    File(e.jobDir(job), "in.mkv").exists() shouldBe true
    e.store.get(job.id) shouldBe staged
}
test("encode phase from Staged ends Encoded with pid kept and out.<ext> in the job dir; stage-out phase reaches AwaitingReview") {
    // staged = stage-in result as above
    val encoded = r.execute(staged, e::record) { false }
    encoded.state shouldBe JobState.Encoded
    encoded.encodePid.shouldNotBeNull()
    encoded.error shouldBe null
    File(e.jobDir(job), "out.mkv").exists() shouldBe true
    File(job.output.path).exists() shouldBe false
    val done = r.execute(encoded, e::record) { false }
    done.state shouldBe JobState.AwaitingReview
    e.streams(File(job.output.path)) shouldBe 2
    e.jobDir(job).exists() shouldBe false          // non-local worker: job dir cleaned up
}
test("Review Focus 1: Staged job whose staged input vanished -> Failed 'staged input missing', no ffmpeg launched") {
    File(e.jobDir(job), "in.mkv").delete()
    // runnerFor wrapped in SeamRunner counting isLaunchCall
    val result = r.execute(staged, e::record) { false }
    result.state shouldBe JobState.Failed
    result.error.shouldNotBeNull() shouldContain "staged input missing"
    launches shouldBe 0
}
test("Review Focus 5: shutdown at the start of an encode / stage-out phase leaves Staged / Encoded untouched") {
    // Seam blocks the first command of the phase (awaitCancellation) — `test -e` for Staged, `test -e final` for Encoded —
    // then cancelAndJoin with userCancelled = false.
    e.store.get(job.id)!!.state shouldBe JobState.Staged   // and in.mkv still exists
    // second half: Encoded state kept, out.mkv still exists, encodePid unchanged
}
test("user cancel of an encode phase started from Staged kills ffmpeg and removes the job dir -> Cancelled") {
    // SLOW_SHORT preset; wait for Encoding progress; cancel with userCancelled = true
    saved.state shouldBe JobState.Cancelled
    e.jobDir(job).exists() shouldBe false
    alive(pid) shouldBe false
}
test("Review Focus 4: a pre-upgrade kept encode (Encoding + pid + error) re-attaches and ends Encoded, then AwaitingReview") {
    // reuse the 'crash mid-copy' fixture (job dir with out.mkv + exit.code 0, dead pid) but persisted as
    // state = Encoding, error = "stage out failed (encode kept, will retry): x"
    r.execute(saved, e::record) { false }.state shouldBe JobState.Encoded
}
```

- [ ] **Step 3: Run, expect the new tests to FAIL**

Run: `./gradlew --stop; env -u LD_LIBRARY_PATH ./gradlew :composeApp:jvmTest --tests '*JobRunnerSpec'`

- [ ] **Step 4: Implement the phase split in `JobRunner`**

- `execute`: `when (requireNotNull(job.nextPhase()))`, with the existing catch structure.
  - Inside the catch, the "encoded" guard is now `phase == Phase.StageOut`: every exception there goes to `keepForRetry`.
  - The encode phase ends with `t.save(t.job.copy(state = JobState.Encoded))` right after `poll`. It keeps `error` as is: a re-attached pre-upgrade kept encode keeps its message, and the scheduler then applies backoff.
- Split `prepareAndLaunch`:
  - `private suspend fun prepare(t, onProgress)`: the reset save to `StagingIn`, then id check, mkdir, probe, and the copy when `needsCopy`.
  - `private suspend fun launch(t)`: save `Encoding`, then the NonCancellable launch and persist the pid.
- Per phase:
  - `StageIn` = `prepare`, then save `Staged`.
  - `Encode` from `Queued` = `prepare`, then `launch`, then poll.
  - `Encode` from `Staged`: `exists(worker, stagedInput)`. If it's missing, `throw Failure("staged input missing: $path")`. Otherwise `launch`, then poll.
  - `Encode` from `Encoding` + pid = poll.
  - `StageOut` = the existing `stageOut`.
- `keepForRetry` saves `state = JobState.Encoded`.
- `onCancelled`:
  - Add first: `if (!userCancelled && (job.state == JobState.Staged || job.state == JobState.Encoded)) { t.save(job); return }`.
  - The existing non-user `StagingOut` branch already routes to `keepForRetry`, which now gives `Encoded`.
- Update the class KDoc and the `JobExecutor` KDoc to the contract in Interfaces.

- [ ] **Step 5: Run `*JobRunnerSpec`, expect PASS.** If `TRANSCODE_SSH_TEST_HOST` is set in the environment, run it once with that too.

- [ ] **Step 6: Commit** `git commit -m "JobRunner: run one phase per execute; Staged/Encoded rest states"`

---

### Task 3: Scheduler: encode slots, transfer slots, run-ahead

**Files:**
- Modify: `composeApp/src/jvmMain/kotlin/zip/sadan/transcode/job/Scheduler.kt`
- Test: `composeApp/src/jvmTest/kotlin/zip/sadan/transcode/job/SchedulerSpec.kt`

**Interfaces:**
- Consumes: `Phase`, `Job.nextPhase()`, `Job.usesTransferSlot(phase)`, `MachineSettings.maxTransfers` (Task 1); the executor contract from Task 2.
- Produces: no public API change. `runningCount` counts every running phase. `waitReasons` now also covers `Staged` / `Encoded` jobs.

- [ ] **Step 1: Update the harness**

`FakeExecutor`:
- `Call` gains `phase: Phase`.
- On start it persists that phase's active state (`StageIn` → `StagingIn`, `StageOut` → `StagingOut`, `Encode` → `Encoding` unless it's already `Encoding`).
- It tracks concurrency separately for encodes and for transfers (`usesTransferSlot`). `maxConcurrent(m)` reports encodes; a new `maxTransfers(m)` reports transfers.
- A non-user cancel restores the state the job had at call start (today's `Queued` is the special case).

`Harness` / `harness()`:
- Gains `localTransfers: Int = 1` and `remoteTransfers: Int = 1`, passed as `maxTransfers` in `MachineSettings`.

`job()` helper:
- Gains `source: Machine = worker`, so existing tests keep jobs with no copy. A pulled job is `job("a", Machine.Local, source = REMOTE)`.

- [ ] **Step 2: Migrate the three kept-encode tests**

Affected tests:
- "a job kept for retry…"
- "keep-for-retry backoff doubles…"
- "cancel of a job waiting for a stage-out retry…"

Changes:
- They `finish` with `JobState.Encoded` (`encodePid = 99, workerJobDir = "/w/a", error = …`) instead of `Encoding`.
- Rename "Encoding with pid" to "Encoded with error" in their names.
- The re-executed call has `phase == Phase.StageOut`.

- [ ] **Step 3: Write failing tests**

```kotlin
test("a download runs while an encode runs; each kind has its own slot") {
    // localMax = 1, localTransfers = 1; a and b pulled from REMOTE onto Local
    // a: StageIn -> finish Staged -> a Encode starts AND b StageIn starts
    h.fake.calls.map { it.id to it.phase } shouldContainExactly listOf("a" to Phase.StageIn, "a" to Phase.Encode, "b" to Phase.StageIn) // last two any order
    h.fake.maxConcurrent(Machine.Local) shouldBe 1
    h.fake.maxTransfers(Machine.Local) shouldBe 1
}
test("run-ahead stops at maxConcurrent downloaded-or-downloading jobs") {
    // localMax = 1, localTransfers = 4; a, b, c pulled. a StageIn only (run-ahead 1); finish a Staged -> a Encode + b StageIn;
    // finish b Staged -> c not started (b Staged + a encoding: run-ahead full)
    delay(200); h.fake.started().count { it == "c" } shouldBe 0
    h.fake.finish("a", JobState.Encoded) // a leaves encode; b Encode starts, c StageIn starts (b no longer Staged)
}
test("a finished encode frees its encode slot before its stage-out, which waits for a transfer slot") {
    // localMax = 1, localTransfers = 1; a, b, c pulled. Drive: a in, a encode + b in; finish a Encoded while b's StageIn runs:
    // a StageOut does NOT start (transfer slot held by b), but no encode starts either (b is still downloading)
    // finish b Staged -> b Encode starts and a StageOut starts (transfer free); c waits (transfer slot busy)
    h.fake.maxTransfers(Machine.Local) shouldBe 1
}
test("stage-out on the same machine does not use a transfer slot") {
    // localTransfers = 1; p pulled (StageIn running, holding the slot); l local-only finishes Encoded -> l StageOut starts at once
}
test("maxTransfers = 2 runs two downloads at once") { /* localMax = 2, localTransfers = 2, three pulled jobs: 2 StageIn calls, third waits */ }
test("Staged job waits for a free encode slot without a second disk check") {
    // localMax = 1: e (local-only) encoding; s set to Staged in store; h.free = 0 -> finish e AwaitingReview -> s Encode starts
}
test("cancel / remove of Staged and Encoded jobs: Cancelled + cleanup; remove cleans up then removes") {
    h.scheduler.cancel("s"); h.state("s") shouldBe JobState.Cancelled; until { "s" in h.fake.cleaned }
    h.scheduler.remove("e"); until { h.store.get("e") == null }; h.fake.cleaned shouldContain "e"
}
test("Review Focus 2: a Staged job being removed is not started while its cleanup runs") {
    // free encode slot; fake.cleanup suspends on a gate; remove("s"); delay(300) -> no Encode call for s; open gate -> s gone
}
test("Review Focus 3: Encoded job waits with a reason while its source is offline, then stages out") {
    // a pulled, Encoded (no error); online[REMOTE] = false
    h.scheduler.waitReasons.value["a"] shouldBe "waiting: box offline"; h.fake.calls shouldHaveSize 0
    h.online[REMOTE] = true  // next tick -> a StageOut starts
}
test("Review Focus 4: a re-attached encode ignores slots but counts toward the encode limit") {
    // extend "a re-attached job counts toward its worker's limit": add a pulled q2 -> its StageIn still starts (transfer slot free)
}
```

- [ ] **Step 4: Run, expect FAIL**

Run: `./gradlew --stop; env -u LD_LIBRARY_PATH ./gradlew :composeApp:jvmTest --tests '*SchedulerSpec'`

- [ ] **Step 5: Implement in `Scheduler`**

- `Running(val worker: Machine, val phase: Phase, val transfer: Boolean)`.
- Holding the lock:
  - `hasEncodeSlot(w)`: running `Encode` count < `maxConcurrent`.
  - `hasTransferSlot(w)`: running `transfer` count < `maxTransfers`.
  - `hasRunAhead(w)`: running `StageIn` count + `Staged` jobs on `w` in `store.jobs.value` that aren't running < `maxConcurrent`. It reads the store fresh, because the tick's snapshot goes stale as jobs launch.
- `dispatch`, locked part:
  - Re-attach every `Encoding` + pid job that isn't running, with no checks, as today (drop `retryAt` for these).
  - `retryAt` / `retryBackoff` now track `Encoded` jobs that aren't running (`retainAll` over those).
- `startQueued`: walk the jobs in order and skip ids in `running`, `removing` or `cleanups`, and `cleanupPending` jobs.
  - `Queued` / `BlockedLowDisk`: the phase's slot (`StageIn` additionally needs `hasRunAhead`), worker online (and the source too for `StageIn`), then today's disk check and `BlockedLowDisk` logic.
  - `Staged`: encode slot and worker online.
  - `Encoded`: `retryAt` reached (else skip silently), a transfer slot when `usesTransferSlot`, worker and source online.
  - Offline gives the reason `"waiting: ${label(m)} ${notOnlineReason(m)}"` for the first machine that's offline.
  - The re-check under the lock before launch compares the current state and worker with the snapshot and re-tests the slot.
- `launchExecute(job)` computes `phase = job.nextPhase()!!` and `transfer = job.usesTransferSlot(phase)`.
- `settle`:
  - Result `Encoded` with error, not user-cancelled: backoff, as today.
  - Result `Staged` or `Encoded` while `entry.userCancelled`: `cancelRest(result)`.
  - Otherwise clear the backoff.
- `cancel` (job not running): `Staged` / `Encoded` → `cancelRest`. Rename `cancelKept` to `cancelRest`.
- `remove`: `Staged` / `Encoded` take the cleanup-then-remove path.
- Delete `isKeptEncode`. Update the class KDoc: two slot kinds, run-ahead, and the phases.

- [ ] **Step 6: Run `*SchedulerSpec`, expect PASS**

- [ ] **Step 7: Commit** `git commit -m "Scheduler: separate encode and transfer slots with bounded run-ahead"`

---

### Task 4: Settings and queue UI

**Files:**
- Modify: `composeApp/src/jvmMain/kotlin/zip/sadan/transcode/ui/SettingsScreen.kt`
- Modify: `composeApp/src/jvmMain/kotlin/zip/sadan/transcode/ui/QueueScreen.kt`

**Interfaces:**
- Consumes: `MachineSettings.maxTransfers`, `JobState.Staged/Encoded` (Task 1).

- [ ] **Step 1: Settings.** Next to the Max concurrent stepper, in the same row, add a "Max transfers" stepper. It uses the same `−` / value / `+` pattern, bounded 1–16 with `coerceIn(1, 16)`, and has no nproc button.
- [ ] **Step 2: Queue.**
  - `QueueRow.kept` = `job.state == JobState.Encoded && job.error != null`.
  - Show the wait reason when the state is `Queued`, `Staged` or `Encoded`.
  - Show the Cancel button for `Staged` and `Encoded` as well.
- [ ] **Step 3: Build and run the full suite**

Run: `./gradlew --stop; env -u LD_LIBRARY_PATH ./gradlew :composeApp:jvmTest`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 4: Smoke run** with the `run` skill: Settings shows Max transfers. Queue a pulled job; its row passes through Copying in → Downloaded → Encoding → Encoded → Copying out.
- [ ] **Step 5: Commit** `git commit -m "UI: Max transfers setting; Downloaded/Encoded queue states"`
