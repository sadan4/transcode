# Transcode: desktop app for ffprobe-style inspection and bulk transcoding across local + SSH machines

## Context

Today: shell script `/home/meyer/Videos/movies/convert-testing/orig/convert` run in several terminals at once, possibly on several machines. Per file it does:
`ffmpeg -i "$input" -map 0 -c:a copy -c:s copy -c:v libsvtav1 "../av1/$name"`, then `rm` the original immediately, with no check.

Want: one Compose Multiplatform (desktop/JVM) app that
- browses video files on the local machine and on remote servers (SSH) and shows ffprobe info,
- queues bulk transcodes and lets the user pick which machine runs each job (local faster than server, or both at once in parallel),
- lets **any machine transcode any file** (user's decision): input copied to the worker, output copied back to the source machine,
- after a job finishes, lets the user play the output to check it before the original is deleted.

Project dir `/home/meyer/dev/kt/transcode` is empty. New project.

## Goals / non-goals / anti-goals

Goals
- Replace the multi-terminal workflow: pick files, pick machine, watch progress, review, accept.
- Default preset = exactly the script's ffmpeg args.
- Parallel jobs across machines and N concurrent jobs per machine.
- Encodes survive the app disconnecting (closed, crashed, laptop asleep, network drop): they run detached on the worker and the app re-attaches. (Decided 2026-12-12, OQ1.)

Non-goals (v1)
- Embedded video player (VLC external).
- Automatic load balancing (user picks the machine; queued jobs can be reassigned).
- Windows/macOS packaging polish (Linux first; nothing deliberately Linux-only except where noted).

Anti-goals (failure even if it "works")
- Deleting an original before the user accepted the output.
- Orphaned remote ffmpeg processes or temp files after cancel/failure.
- Needing a second SSH config or key setup separate from `~/.ssh/config`.

## Constraints / environment found

- NixOS. JDK 21 installed. `ffmpeg`, `ffprobe`, `ssh`, `rsync`, VLC 3.0.24 on PATH. No mpv, no sshfs.
- `~/.ssh/config` hosts: `sadanvps`, `10.0.0.97`. Keys include `id_mldsa44_ed25519` (post-quantum; unsupported by JVM SSH libs, hence the system-ssh decision).
- Use the latest stable Kotlin and libraries (as of 2026-12-12): Kotlin 2.5.0, Compose MP 1.13.0, coroutines 1.11.0, serialization 1.13.0, Kotest 6.2.7, Compose Hot Reload 1.3.0, Gradle 9.9.4. Sibling `sample-kmp` is only a reference for the project layout; its versions are outdated.
- Sibling `goodclipboardmanager/flake.nix` has a devShell with the LD_LIBRARY_PATH Compose desktop needs on NixOS. Copy it (trim the clipboard-specific bits).
- Remote hosts are assumed to have `ffmpeg`/`ffprobe` (the script already runs there). Path per host is configurable.

## Approaches considered

Transfer model (user picked **any machine, any file**)
- Any machine, any file: copy in, transcode, copy back. Picked: lets the fast local box chew through server files.
- Each machine its own files: no transfers, but can't use the faster machine on server files.
- Shared mount: no copies, but needs NFS/SMB setup that doesn't exist.

SSH method (user picked **system ssh + rsync**)
- System `ssh`/`rsync` subprocesses. Picked: full `~/.ssh/config` support, mldsa key works, ControlMaster multiplexing, resumable transfers with progress.
- sshj in-process: self-contained, but partial config support, no mldsa key, plain SFTP.
- (Dropped) helper agent installed on each server: more to deploy, no gain.

## Design

### Tech
- Single Gradle module `composeApp`, Kotlin JVM target, Compose Desktop, Material 3, `kotlinx-serialization-json`, coroutines. No DI framework; plain constructor wiring.
- `flake.nix` devShell (JDK 21, ffmpeg, rsync, LD_LIBRARY_PATH libs).
- Package `zip.sadan.transcode`.
- Tests: **Kotest** (JUnit5 runner, `kotest-runner-junit5` + `kotest-assertions-core`; `FunSpec`/`StringSpec` style, property tests via `kotest-property` for shell quoting).

### Machines
- `Machine` = `Local` | `Remote(alias)`. Remote list auto-loaded from `~/.ssh/config` `Host` entries (skip wildcards), plus manual add. Per-machine settings: enabled, max concurrent jobs (default 1), temp dir (default `~/.cache/transcode` on that machine), ffmpeg/ffprobe paths.
- `CommandRunner` interface, two impls:
  - `LocalRunner`: `ProcessBuilder`.
  - `SshRunner`: `ssh -o ControlMaster=auto -o ControlPath=<app runtime dir>/%C -o ControlPersist=10m -o BatchMode=yes <alias> -- <shell-quoted command>`. All remote args go through one shell-quoting helper (unit tested; filenames with spaces, quotes, `$`, unicode).
- Connection status per host (ping with `true`; show error text from stderr on failure, e.g. auth needed, so the user can run `ssh-add`).
- **Capability check on connect**, one ssh call: `command -v ffmpeg ffprobe rsync`, whether `find -printf` works (GNU), and `ffmpeg -hide_banner -encoders | grep -q libsvtav1`. Results show in the machine's settings.
  - No rsync: the machine can still be browsed and probed, but transfers to or from it fall back to `scp` (no resume, no progress percentage).
  - No GNU find: listing falls back to `ls -la --time-style=+%s`-style parsing (or a portable `stat` loop).
  - ffmpeg lacking the preset's encoder: that machine is greyed out as a worker for that preset in the transcode dialog.
- **Disk check before stage in**: `df -Pk <temp dir>` on the worker. If free space is under (input size × 2), the job waits in "blocked: low disk" instead of starting. Matters for `sadanvps` (VPS).

### File browser + info
- Left: machine tabs (Local + each enabled host). Path bar, directory listing (dirs + video files by extension filter, toggle "show all"), sizes, mtime. Multi-select, plus "select all videos recursively" on a folder.
  - Remote listing: `find <dir> -mindepth 1 -maxdepth 1 -printf '%y\t%s\t%T@\t%f\0'` (null-separated). Local uses `java.nio`.
- Right: info panel for the selected file from `ffprobe -v error -print_format json -show_format -show_streams`. Shows container, duration, size, overall bitrate; per stream codec, profile, resolution, fps, pix_fmt/HDR info, bitrate, language, title, channels/layout. Plus a "raw JSON" toggle. Cache probe results per (machine, path, mtime, size).

```
+-------------------------------------------------------------+
| [Local] [sadanvps] [10.0.0.97]        Queue (3 running) ▸   |
| /home/meyer/Videos/movies/orig                    [Up][Go]  |
|-------------------------------+-----------------------------|
| [x] Movie A.mkv     4.2G      | Movie A.mkv   mkv  2:01:33  |
| [x] Movie B.mkv     6.8G      | V0 h264 High 1920x1080 24p  |
| [ ] extras/                   | A1 ac3 5.1 eng              |
|                               | S2 subrip eng               |
| [Transcode 2 files on: Local ▾]  Preset: AV1 (script) ▾     |
+-------------------------------------------------------------+
```

### Transcode jobs
- "Transcode N files" dialog: worker machine, preset, output location. Default output root = `<selection root>/../av1/` on the source machine (matches script), with **subfolders mirrored** under it (`orig/extras/x.mkv` becomes `av1/extras/x.mkv`). Outputs then never land inside the source tree and same-named files in different subfolders never collide. The selection root is the browser directory the files were picked from. Options: custom output root; keep extension (default) or force `.mkv`. The dialog previews the resulting paths and flags conflicts (existing file, or two jobs writing the same path).
- Preset = name + ffmpeg args between input and output. Default preset "AV1 (script)": `-map 0 -c:a copy -c:s copy -c:v libsvtav1`. User can add/edit presets (args as a text field, plus optional fields for SVT `-preset`/`-crf` that fill in args).
- Job pipeline (state machine, each step shown in the queue):
  1. **Stage in**: if source ≠ worker, copy input to the worker's temp dir. Local↔remote: `rsync --partial --info=progress2 -s`. Remote↔remote (different hosts): two hops through local temp (no assumption the servers can SSH to each other). Same machine: no copy, read in place.
  2. **Encode**: `ffmpeg -nostdin -hide_banner -y -i in <preset args> -progress pipe:1 -nostats <tmp out>`. Progress from `out_time_us` / probed duration; show %, fps, speed, ETA. Last ~200 stderr lines kept for the log view. Output always goes to a temp name (`.<name>.partial.<ext>`) first.
  3. **Stage out**: copy result to the output path on the source machine (rsync, same hops rule), then rename into place. Never overwrite an existing output without asking (conflict marked at enqueue).
  4. **Cleanup**: remove worker temp files. Runs on failure/cancel too. Exception: a local worker keeps its job dir (encode output and staged input) until accept, reject or remove, so review plays both without the network.
  5. **Awaiting review**: shows input vs output side by side (size, % saved, duration match ±1s, stream count/codecs) and flags mismatches (e.g. duration differs, stream dropped).
- **Detached encodes** (local and remote alike): ffmpeg is launched in the job dir under `nohup` (and `setsid` when available), with `-progress progress.log`, stderr to `stderr.log`, its pid in `ffmpeg.pid` and its exit code in `exit.code`. The app saves the pid to the job store, then polls a status script every 2 s (last progress lines + RUNNING / EXIT:n / GONE). A failed poll means "reconnecting…" with backoff, never a failed job.
- **Cancel** = `kill -TERM <pid>`, then `-KILL` after 5 s, then cleanup. If the worker is unreachable the job is marked Cancelled with cleanup pending, retried later.
- **App close / crash**: on close the user picks "Keep encodes running" or "Cancel all". Running encodes are re-attached on the next launch (also after a crash). Jobs that were mid-transfer are cleaned up and restart (close) or come back Interrupted (crash).
  - Each job's temp files live in `<temp dir>/<job id>/`. Job id, worker and temp path are saved to the job store before stage in starts.
  - On startup: Encoding jobs with a saved pid are re-attached; Interrupted / cleanup-pending jobs get their job dir, hop dir and `.partial` output removed (and a leftover pid killed).
- Scheduler: per-machine semaphore = max concurrent. Transfers count toward the job's slot. Queued jobs can be reordered, reassigned to another machine, or removed. Failed jobs: retry button.
- Queue and settings saved to JSON in `~/.config/transcode/`. On restart, running encodes are re-attached; jobs that were mid-transfer come back as "interrupted" (retry or discard). Finished jobs awaiting review come back unchanged.

### Review (verify before delete)
- **Play output**: the local worker's kept copy when there is one, else a local file opens `vlc <path>`. Remote file: a loopback HTTP server (random token per file, byte ranges) streams it with `tail -c +N` over the app's multiplexed ssh, so the user's ssh config and keys apply and VLC can seek. VLC's own sftp access is not used: it ignores `~/.ssh/config`, tries only `id_rsa`/`id_dsa` and rejects ed25519 host keys. "Download & play" (rsync to local cache, deleted on accept/reject) stays for remote outputs without a kept copy. "Play original" works the same way (kept staged input first) for comparison.
- **Accept**: delete original (`rm --` locally or over SSH), mark done. Bulk accept allowed, with a confirm dialog listing the files.
- **Reject**: delete output, keep original, mark rejected (re-queue with another preset possible).
- Setting (off by default): "auto-accept when checks pass", for when trust is earned. It reproduces the script's behaviour safely.

### Code layout (proposed)
```
composeApp/src/jvmMain/kotlin/zip/sadan/transcode/
  Main.kt                         app window, wiring
  machine/  Machine.kt CommandRunner.kt LocalRunner.kt SshRunner.kt SshConfigParser.kt ShellQuote.kt
  fs/       FileLister.kt (local + remote impls)
  probe/    Ffprobe.kt ProbeModels.kt (serializable)
  transcode/ Preset.kt Job.kt JobRunner.kt Scheduler.kt Transfer.kt FfmpegProgress.kt
  review/   Player.kt Verify.kt
  store/    Settings.kt JobStore.kt
  ui/       BrowserScreen.kt InfoPanel.kt QueueScreen.kt TranscodeDialog.kt ReviewPanel.kt SettingsScreen.kt
composeApp/src/jvmTest/kotlin/zip/sadan/transcode/...   Kotest specs: parser/quoting/progress/verify/scheduler
flake.nix, settings.gradle.kts, build.gradle.kts, gradle/libs.versions.toml
```

### Left to the builder
- Exact visual styling, icons, theme (dark default).
- Whether the queue is a side panel or a separate tab.
- Video extension list default (mkv, mp4, m4v, avi, mov, webm, ts, m2ts, wmv, flv).
- rsync flag details and progress parsing.

## Build order (after approval: save this design to `docs/superpowers/specs/2026-12-12-transcode-design.md`, then write a step-by-step plan via superpowers:writing-plans)

1. Scaffold: Gradle + Compose desktop + flake.nix, empty window runs on NixOS.
2. `ShellQuote`, `SshConfigParser`, `CommandRunner` (local + ssh with ControlMaster), tests first.
3. File listing (local/remote) + browser UI with machine tabs.
4. ffprobe parsing + info panel.
5. `FfmpegProgress` parser + local-only encode job + queue UI.
6. Transfers (rsync stage in/out, 2-hop remote↔remote) + remote encode + cancel/cleanup.
7. Scheduler with per-machine concurrency, reassign/reorder, persistence.
8. Review: verify checks, VLC play (local, kept local-worker copies, ssh-backed HTTP stream, download fallback), accept/reject.

## Verification

- Kotest specs (`./gradlew :composeApp:jvmTest`, JUnit Platform enabled in Gradle): shell quoting edge cases, ssh config parsing, ffprobe JSON to models, `-progress` parsing, verify-check logic, scheduler concurrency limits.
- Integration: generate a short test clip (`ffmpeg -f lavfi -i testsrc2=duration=10 -f lavfi -i sine=duration=10 -c:v libx264 -c:a aac test.mkv`), then run each path:
  local→local, local file on `10.0.0.97`, `10.0.0.97` file on local, `10.0.0.97`→`sadanvps` (2-hop). Check output plays in VLC, streams match, temp dirs are empty afterwards, original gone only after Accept.
- Cancel mid-encode on a remote host, then `ssh host pgrep ffmpeg` shows nothing and temp files are gone.
- `kill -9` the app mid-encode (local and remote job). ffmpeg keeps running; on relaunch the jobs re-attach and finish. A ~2 min network cut mid-encode shows "reconnecting…" and resumes.
- Recursive selection with same-named files in two subfolders: outputs mirror into `av1/<sub>/` with no conflict.
- Run the app via `./gradlew :composeApp:run` inside `nix develop`. Check the UI by hand / with screenshots.
