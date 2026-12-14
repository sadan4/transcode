# Windows remote machines

A remote reached over ssh can be a Windows box running the Windows OpenSSH server. It is a full peer: source, destination, encode worker, browsable and reviewable. The controller (the machine running the app) stays Linux or macOS.

## Commands per OS

Every command the app runs on a machine comes from `RemoteCommands` (`machine/RemoteCommands.kt`), picked by `MachineRegistry.commands(machine)`:

- `PosixCommands` holds the existing `sh` scripts and coreutils argv.
- `WindowsCommands` holds Windows PowerShell 5.1 scripts with the same output contracts. Both use the same exit codes (0 ok or true, 1 false or missing, other values are errors, never 255).

Callers never build argv themselves. `MachineRegistry` records each remote's OS when its capability check succeeds, and treats remotes as POSIX until then.

## Transport

Windows OpenSSH runs the remote command through the account's login shell, `cmd.exe` by default and sometimes PowerShell. `SshRunner` now quotes only the args that need it. The Windows argv is fixed and made of plain characters, so it passes through either shell untouched:

```
powershell.exe -NoLogo -NoProfile -NonInteractive -ExecutionPolicy Bypass -EncodedCommand <bootstrap>
```

The script arrives as one base64 line on stdin (`Cmd.stdin`). The bootstrap:

- decodes it as UTF-8 and runs it;
- makes stdout UTF-8 with `\n` line ends;
- silences progress records, which would otherwise arrive on stderr as CLIXML;
- makes every error terminating, and maps an uncaught error to exit 2.

This avoids quoting problems, the 8191-character `cmd.exe` limit, and codepage damage to non-ASCII paths.

Inside scripts:

- **Values:** they appear only as `PsQuote` literals.
- **Files:** they are reached through .NET, so `[`, `]` and `*` in names are never wildcards.
- **Native programs:** they start through `Diagnostics.Process`, with a `WinQuote` (`CommandLineToArgvW`) command line, because PowerShell 5.1 mangles native arguments.

## Paths

Windows paths are kept with forward slashes, as `C:/Users/me/x.mkv`; Windows, ffmpeg and sftp accept them.

`PosixPath` treats `X:/` as a root, whose parent is `/`, a virtual root that lists the drives. `isAbsolute` replaces `startsWith("/")`. Typed `\` becomes `/` for Windows machines only.

For scp, a drive path is sent as `alias:/C:/…`, the Windows SFTP server's form. UNC paths are not supported.

## Detection

The capability check runs the POSIX probe first. On Auto, the PowerShell probe runs next for a remote in either of these cases:

- the POSIX probe fails, other than ssh's own exit 255;
- `uname` reports Git for Windows, MSYS2 or Cygwin `sh`.

`MachineSettings.os` (Auto, Posix or Windows, shown as "System" in Settings) can force one. Windows machines report no rsync, so their transfers use `scp -s`.

## Encodes

Windows OpenSSH puts a session's processes in a job object and kills them when the session ends. Verified on the test host: a `Start-Process` child dies, while a `Win32_Process.Create` (WMI) child survives, and so does one started with `CREATE_BREAKAWAY_FROM_JOB`.

`launchEncode` writes `encode.ps1` into the job dir and starts it through WMI. The wrapper writes the same files as the POSIX one (`ffmpeg.pid`, `stderr.log`, `exit.code`, each through a rename), so the following are unchanged:

- polling;
- reattach after a restart;
- cleanup.

Things learned on the real host:

- **PATH:** a WMI-started process does not get the ssh session's PATH. The launcher resolves the encoder with `Get-Command` and writes its full path into the wrapper.
- **Links:** WinGet puts `ffmpeg` on PATH as a symlink, and Windows refuses to start a program through it from an ssh session ("untrusted mount point"). Program paths are resolved to their link targets.
- **Ownership:** a pid is ours when its command line (from WMI) contains the job dir.
- **Stopping:** `TERM` and `KILL` both stop the process. A console program in another session cannot be sent Ctrl+C, and cancel deletes the output anyway.

## Testing

- **pwsh on Linux:** `WindowsCommandsSpec`, `WindowsFileOpsSpec`, `WindowsFileListerSpec` and `WindowsEncodeSpec` run the Windows scripts under `pwsh` when it is on PATH. Only the encode launch differs: pwsh on another OS starts the wrapper as a plain child instead of through WMI. One test parses every generated script with PowerShell's parser, so syntax errors in Windows-only branches still fail.
- **A real Windows host:** with `TRANSCODE_SSH_WINDOWS_TEST_HOST` set, the following run against it:
  - `WindowsHostSpec`
  - the Windows contexts in `JobRunnerSpec` (encode, remote source, cancel, reattach)
  - `TransferSpec`
  - `RunnerSpec`

  The host's ssh user needs ffmpeg and ffprobe on PATH.
