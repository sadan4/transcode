# Fix size metadata — design (short)

## Intent

Files encoded before the statistics-tag fix (stale `NUMBER_OF_BYTES` / `BPS` copied from the
source by ffmpeg) show nonsense sizes like `75.2 GiB · 773% of file`. The user wants to repair
those files from the browser: one file at a time, or every video under a folder.

## Goals

- Context menu on a file: **Fix size metadata**.
- Context menu on a folder: **Fix size metadata recursively** (same video set as "Select all
  videos recursively", honouring hidden-file setting).
- Correct numbers afterwards, not merely hidden ones.

## Non-goals

- Non-Matroska containers (the tags are Matroska-only); they are skipped.
- Detecting which files are stale. Rewriting statistics on a correct file is harmless.
- Going through the encode queue / review.

## Approaches

1. **mkvpropedit in place** (picked). `mkvpropedit <file> --add-track-statistics-tags`
   recomputes every track's statistics and rewrites the tags in place. Fast (reads the file, no
   copy), exact. Needs mkvtoolnix on the machine holding the files.
2. ffmpeg remux through the queue with the tags cleared. No new dependency, but the numbers
   disappear instead of being corrected, every file is rewritten in full and needs review.

User chose 1.

## Design

- **Capability**: both capability probes (POSIX script, Windows PowerShell) report
  `MKVPROPEDIT=1|0`; `Capabilities.mkvpropedit: Boolean`. Called from `PATH` as `mkvpropedit`
  (no settings field — builder's call; add one later if a worker needs a custom path).
- **Menu**: files get a context menu (they have none today); folders get the new item below
  "Select all videos recursively". When the browsed machine is not online or lacks
  mkvpropedit, the confirm dialog shows the reason and its Fix button is disabled (Compose
  desktop context-menu items have no disabled state).
- **Confirm dialog**: "Fix size metadata in N .mkv files? They are edited in place." Lists
  skipped non-mkv count. Folder case lists recursively first (busy indicator while listing).
- **Running**: sequential, on the browsed machine, via `RemoteCommands.exec`. mkvpropedit exit 0
  and 1 (warnings) count as success, anything else is a failure with its stderr.
- **Files in use**: an `.mkv` that is the input of an unfinished job is skipped (editing it while
  it is copied or encoded would corrupt that read) and reported as skipped.
- **Progress**: bottom-bar line "Fixing metadata 12/40…", cancellable. Cancel takes effect
  between files; the file being edited finishes (killing mkvpropedit mid-write risks it). When done: summary
  ("Fixed 38, 2 failed") with failures (name + reason) viewable.
- **Refresh**: the browser reloads the listing (sizes/mtimes changed); reloading clears focus,
  and a file re-probes when focused again. The ffprobe cache keys on size + mtime, so edited
  files are probed fresh.

## Left to the builder

Exact UI placement of the progress/summary, class names, how the in-use check reaches the
scheduler's job list, and tests (command building, exit-code handling, skip rules, capability
parsing).
