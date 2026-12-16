# Fix Size Metadata Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Browser context-menu action that rewrites Matroska track statistics in place with `mkvpropedit --add-track-statistics-tags`, for one file or every video under a folder.

**Architecture:** Capability probes learn whether `mkvpropedit` exists on each machine. A small `fixup` package plans which files to touch (mkv only, not in use by unfinished jobs) and runs `mkvpropedit` sequentially on the browsed machine through its `CommandRunner`, publishing progress as a `StateFlow`. `AppModel` owns one run per machine; the browser shows the menu items, a confirm dialog and a bottom-bar progress/summary line.

**Tech Stack:** Kotlin, Compose Desktop, kotlinx.coroutines, Kotest.

**Spec:** `docs/superpowers/specs/2026-12-16-fix-size-metadata-design.md`

## Global Constraints

- Package root `zip.sadan.transcode`; tests in Kotest `FunSpec` under `composeApp/src/jvmTest`.
- Command: argv exactly `["mkvpropedit", <path>, "--add-track-statistics-tags"]`, built through `RemoteCommands.exec` (POSIX passes argv; Windows wraps it in PowerShell).
- Exit 0 and 1 = success (1 is mkvpropedit's "warnings"); anything else = failure with trimmed stderr (fallback `"exit <code>"`).
- Only `.mkv` (case-insensitive) files are fixed; others are counted as skipped.
- A file that is the `source.path` of a job on the same machine whose `state.terminal` is false is skipped as in use.
- Run tests with `LD_LIBRARY_PATH` unset (see memory). Format with `./gradlew :composeApp:ktlintFormat`, check with `ktlintCheck`.
- Menu copy: files "Fix size metadata", folders "Fix size metadata recursively".

## Review Focus

1. Cancel while a file is being edited: killing mkvpropedit mid-write can corrupt the file. Cancel takes effect between files; the current file finishes. (Task 2 test `cancel waits for the current file`.)
2. Machine drops mid-run: every remaining command fails. Each is recorded as a failure and the run still ends with a summary instead of hanging. (Task 2 test `failures are collected and the run continues`.)
3. Folder with no `.mkv` files: dialog says there is nothing to fix and its Fix button is disabled. (Task 2 test `plan of only non-mkv files is empty`; Task 4 dialog.)
4. Uppercase `.MKV` and paths with spaces, quotes or `$`: fixed like any other (Task 2 tests `extension match ignores case`, `argv carries the path verbatim`).
5. File in the selection that is being encoded: skipped and listed, not edited (Task 2 test `in-use files are skipped`).

---

### Task 1: Detect mkvpropedit

**Files:**
- Modify: `composeApp/src/jvmMain/kotlin/zip/sadan/transcode/machine/Capabilities.kt`
- Modify: `composeApp/src/jvmMain/kotlin/zip/sadan/transcode/machine/WindowsCommands.kt` (`capabilityProbe`)
- Test: `composeApp/src/jvmTest/kotlin/zip/sadan/transcode/machine/CapabilitiesSpec.kt`

**Interfaces:**
- Produces: `Capabilities.mkvpropedit: Boolean = false` (constructor param after `uname`), parsed from `MKVPROPEDIT=1`.

- [ ] **Step 1: Failing tests** in `CapabilitiesSpec`:
  - `parse reads MKVPROPEDIT`: `Capabilities.parse("HOME=/h\nMKVPROPEDIT=1\nENCODERS\n").mkvpropedit shouldBe true`; same with `=0` and with the key absent → `false`.
  - `posix probe reports mkvpropedit`: `Capabilities.script(MachineSettings(Machine.Local))` `shouldContain "MKVPROPEDIT="`.
  - In `WindowsCommandsSpec` real-pwsh probe test (already gated on pwsh), add `caps.mkvpropedit shouldBe (<whether mkvpropedit is on PATH>)` — or, if that is awkward, assert the probe text contains `MKVPROPEDIT=`.
- [ ] **Step 2: Run** `./gradlew -q :composeApp:jvmTest --tests 'zip.sadan.transcode.machine.*'` → FAIL (unresolved `mkvpropedit`).
- [ ] **Step 3: Implement.** POSIX `script`: `if command -v mkvpropedit >/dev/null 2>&1; then echo MKVPROPEDIT=1; else echo MKVPROPEDIT=0; fi` before `ENCODERS`. Windows probe: add `MKVPROPEDIT=$(Has 'mkvpropedit')` to the first `Out-Raw` line. `parse`: `mkvpropedit = kv["MKVPROPEDIT"]?.trim() == "1"`. Not a required tool: do not add to `CORE_TOOLS`/`tools`, so `missingTools` is unchanged.
- [ ] **Step 4: Run** same command → PASS.
- [ ] **Step 5: Commit** `feat: detect mkvpropedit in capability probes`.

### Task 2: Fixup planning and runner

**Files:**
- Create: `composeApp/src/jvmMain/kotlin/zip/sadan/transcode/fixup/FixupPlan.kt`
- Create: `composeApp/src/jvmMain/kotlin/zip/sadan/transcode/fixup/StatsFixup.kt`
- Test: `composeApp/src/jvmTest/kotlin/zip/sadan/transcode/fixup/StatsFixupSpec.kt`

**Interfaces:**
- Produces:
  - `data class FixupPlan(val toFix: List<FileEntry>, val notMkv: Int, val inUse: List<FileEntry>)` with `companion fun of(files: List<FileEntry>, inUse: Set<String>): FixupPlan` (dirs ignored; order kept).
  - `data class FixupFailure(val path: String, val reason: String)`
  - `data class FixupProgress(val done: Int, val total: Int, val current: String?, val failures: List<FixupFailure>, val finished: Boolean, val cancelled: Boolean)`
  - `class StatsFixup(private val runner: CommandRunner, private val commands: RemoteCommands)`:
    - `companion fun argv(path: String): List<String>`
    - `val progress: StateFlow<FixupProgress>`
    - `suspend fun run(files: List<FileEntry>)` — sequential; sets `finished = true` at the end.
    - `fun cancel()` — sets a flag checked before each file; never cancels an in-flight command.
  - Exception from `runner.run` (other than `CancellationException`) → failure with `e.message ?: e.toString()`; continue.

- [ ] **Step 1: Failing tests** in `StatsFixupSpec` (fake `CommandRunner` recording argv and returning scripted `CommandResult`s; `PosixCommands` as `commands`; `FileEntry` built like `BrowserStateSpec` does):
  - `argv carries the path verbatim`: `StatsFixup.argv("/m/a 'b' \$c.mkv") shouldBe listOf("mkvpropedit", "/m/a 'b' \$c.mkv", "--add-track-statistics-tags")`.
  - `extension match ignores case`: `FixupPlan.of([a.MKV, b.mkv, c.mp4], emptySet())` → `toFix` = a, b; `notMkv` = 1.
  - `plan of only non-mkv files is empty`: `toFix` empty, `notMkv` = 2.
  - `in-use files are skipped`: `inUse = setOf(b.path)` → `toFix` = [a], `inUse` = [b].
  - `exit 0 and 1 succeed, 2 fails with stderr`: results 0, 1, 2(stderr `"bad\n"`) → `progress.value` `done == 3`, `failures == listOf(FixupFailure(c.path, "bad"))`, `finished == true`.
  - `failures are collected and the run continues`: runner throws `IllegalStateException("ssh gone")` for every call on 3 files → 3 failures, `done == 3`, `finished`.
  - `cancel waits for the current file`: runner suspends on the first file until a `CompletableDeferred` completes; call `cancel()` while it waits, then complete → exactly 1 command ran, `cancelled == true`, `finished == true`, `done == 1`.
- [ ] **Step 2: Run** `./gradlew -q :composeApp:jvmTest --tests 'zip.sadan.transcode.fixup.*'` → FAIL (unresolved).
- [ ] **Step 3: Implement** the interfaces above. `run` uses `runner.run(commands.exec(argv(path)))`.
- [ ] **Step 4: Run** same command → PASS.
- [ ] **Step 5: Commit** `feat: plan and run mkvpropedit statistics fixups`.

### Task 3: Recursive video listing as a reusable call

**Files:**
- Modify: `composeApp/src/jvmMain/kotlin/zip/sadan/transcode/ui/BrowserState.kt`
- Test: `composeApp/src/jvmTest/kotlin/zip/sadan/transcode/ui/BrowserStateSpec.kt`

**Interfaces:**
- Produces: `suspend fun BrowserState.videosUnder(dir: String): List<FileEntry>` — the listing + hidden filter `selectRecursive` does today, throwing on lister errors. `selectRecursive` becomes busy/error handling around `videosUnder` + `addToSelection`.

- [ ] **Step 1: Failing test** `videosUnder honours hidden setting`: with `FakeLister` returning `/d/a.mkv` and `/d/.h/b.mkv`, `videosUnder("/d")` = [a]; after enabling show-hidden = [a, b]. Existing `selectRecursive` tests stay green.
- [ ] **Step 2: Run** `./gradlew -q :composeApp:jvmTest --tests 'zip.sadan.transcode.ui.BrowserStateSpec'` → FAIL.
- [ ] **Step 3: Extract** `videosUnder` from `selectRecursive`.
- [ ] **Step 4: Run** → PASS.
- [ ] **Step 5: Commit** `refactor: expose recursive video listing`.

### Task 4: Wire into the app and browser UI

**Files:**
- Modify: `composeApp/src/jvmMain/kotlin/zip/sadan/transcode/AppModel.kt`
- Modify: `composeApp/src/jvmMain/kotlin/zip/sadan/transcode/ui/BrowserScreen.kt`
- Modify: `composeApp/src/jvmMain/kotlin/zip/sadan/transcode/ui/App.kt`
- Create: `composeApp/src/jvmMain/kotlin/zip/sadan/transcode/ui/FixupDialog.kt`
- Test: `composeApp/src/jvmTest/kotlin/zip/sadan/transcode/AppModelSpec.kt`

**Interfaces:**
- Consumes: Task 1 `Capabilities.mkvpropedit`; Task 2 `FixupPlan`, `StatsFixup`, `FixupProgress`; Task 3 `videosUnder`.
- Produces (AppModel):
  - `fun inUsePaths(machine: Machine): Set<String>` — `jobStore.jobs.value` filtered to `!state.terminal && source.machine == machine`, mapped to `source.path`.
  - `fun fixupUnavailable(machine: Machine): String?` — `"not connected"`/`"offline"` unless status is `Online`; `"mkvpropedit not found"` when `caps.mkvpropedit` is false; else null.
  - `val fixups: StateFlow<Map<String, StatsFixup>>` keyed by machine id; `fun startFixup(machine: Machine, files: List<FileEntry>, onDone: () -> Unit)` — creates a `StatsFixup(registry.runner(m), registry.commands(m))`, stores it, runs it on the model scope (outlives composition), calls `onDone` when finished. Refuses (no-op) while a run for that machine is unfinished.
  - `fun dismissFixup(machine: Machine)` removes a finished run.

- [ ] **Step 1: Failing tests** in `AppModelSpec`: `inUsePaths lists sources of unfinished jobs on that machine only` (one queued job on Local, one finished job on Local, one queued on a remote → only the first path); `fixupUnavailable without capabilities says not connected`.
- [ ] **Step 2: Run** `./gradlew -q :composeApp:jvmTest --tests 'zip.sadan.transcode.AppModelSpec'` → FAIL.
- [ ] **Step 3: Implement AppModel members** above.
- [ ] **Step 4: Run** → PASS.
- [ ] **Step 5: UI.**
  - `BrowserScreen`: new param `onFixMetadata: (BrowserState, FileEntry) -> Unit`. Folder `ContextMenuArea` gets `ContextMenuItem("Fix size metadata recursively")` after the existing item; file rows get a `ContextMenuArea` with `ContextMenuItem("Fix size metadata")`.
  - `FixupDialog(machineLabel, plan: FixupPlan?, listingError: String?, unavailable: String?, onFix, onDismiss)`: title "Fix size metadata"; while `plan == null && listingError == null` shows "Finding videos…"; body `"Fix size metadata in N .mkv file(s)? They are edited in place with mkvpropedit."`, then lines for `notMkv` ("M non-mkv file(s) skipped") and `inUse` ("K file(s) skipped: queued or encoding" + names); `unavailable` shown in error colour. Fix button enabled only when `unavailable == null && plan.toFix.isNotEmpty()`. Empty plan text: "Nothing to fix: no .mkv files."
  - `App`: on `onFixMetadata`, open the dialog; for a folder call `state.videosUnder(entry.path)` in a coroutine, for a file use `listOf(entry)`; build `FixupPlan.of(files, model.inUsePaths(state.machine))`. Fix → `model.startFixup(state.machine, plan.toFix) { state.refresh() }`.
  - Bottom bar (in `BrowserScreen`, for `state.machine`): while running `"Fixing metadata ${done}/${total}…"` with a Cancel text button (`fixup.cancel()`); when finished `"Fixed ${done - failures.size} of ${total}"` + `", ${failures.size} failed"` + `" (cancelled)"` as applicable, a "Details" button listing `name: reason` for failures when non-empty, and a dismiss ✕ (`model.dismissFixup`).
- [ ] **Step 6: Verify** `./gradlew -q :composeApp:jvmTest` and `./gradlew -q :composeApp:ktlintCheck` exit 0; GUI smoke run (memory `gui-smoke-run`): right-click a file and a folder, menu items present, dialog opens with counts; with mkvpropedit available (`nix shell nixpkgs#mkvtoolnix-cli`) fix a copy of a stale-tag mkv and confirm the info panel Size shows a plausible percentage after re-focusing.
- [ ] **Step 7: Commit** `feat: fix size metadata from the browser context menu`.
