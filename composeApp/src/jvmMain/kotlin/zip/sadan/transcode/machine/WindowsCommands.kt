package zip.sadan.transcode.machine

import zip.sadan.transcode.job.Job
import zip.sadan.transcode.store.MachineSettings

/**
 * Windows PowerShell 5.1 scripts, each run through [PowerShell.cmd]. Values reach a script only as
 * [PsQuote] literals; native programs start through `Diagnostics.Process` with a [WinQuote] command
 * line, because PowerShell 5.1 mangles quotes and empty strings in native arguments. Paths use `/`,
 * which Windows accepts everywhere. Files are reached through .NET rather than cmdlets, so names
 * with `[`, `]` or `*` are never taken as wildcards.
 */
object WindowsCommands : RemoteCommands {
    /** Helpers every script gets. In these templates `$` is PowerShell's; `$${…}` is Kotlin's. */
    private const val PRELUDE =
        $$"""
        function Out-Raw([string]$s) { [Console]::Out.Write($s) }
        function Fail([string]$msg, [int]$code) { [Console]::Error.WriteLine($msg); exit $code }
        function Test-Any([string]$p) { [IO.File]::Exists($p) -or [IO.Directory]::Exists($p) }
        function Open-Shared([string]$p) {
            New-Object IO.FileStream($p, [IO.FileMode]::Open, [IO.FileAccess]::Read, [IO.FileShare]'ReadWrite, Delete')
        }
        function Send-File([string]$p, [long]$offset) {
            $fs = Open-Shared $p
            try {
                [void]$fs.Seek($offset, [IO.SeekOrigin]::Begin)
                [Console]::Out.Flush()
                $o = [Console]::OpenStandardOutput()
                $fs.CopyTo($o, 262144)
                $o.Flush()
            } finally { $fs.Dispose() }
        }
        function Read-Tail([string]$p, [int]$n, [string]$prefix = '') {
            $fs = Open-Shared $p
            try {
                $len = $fs.Length
                $size = [long]65536
                while ($true) {
                    $start = [Math]::Max([long]0, $len - $size)
                    $fs.Position = $start
                    $buf = New-Object byte[] ([int]($len - $start))
                    $got = 0
                    while ($got -lt $buf.Length) {
                        $k = $fs.Read($buf, $got, $buf.Length - $got)
                        if ($k -le 0) { break }
                        $got += $k
                    }
                    $nl = 0
                    $i = [Array]::IndexOf($buf, [byte]10, 0, $got)
                    while ($i -ge 0 -and $nl -le $n) {
                        $nl++
                        $i = if ($i + 1 -lt $got) { [Array]::IndexOf($buf, [byte]10, $i + 1, $got - $i - 1) } else { -1 }
                    }
                    if ($start -eq 0 -or $nl -gt $n) { break }
                    $size *= 4
                }
            } finally { $fs.Dispose() }
            $lines = New-Object System.Collections.Generic.List[string]
            $lines.AddRange([string[]][Text.Encoding]::UTF8.GetString($buf, 0, $got).Split([char]10))
            if ($lines[$lines.Count - 1] -eq '') { $lines.RemoveAt($lines.Count - 1) }
            if ($start -gt 0) { $lines.RemoveAt(0) }
            for ($j = [Math]::Max(0, $lines.Count - $n); $j -lt $lines.Count; $j++) { Out-Raw ($prefix + $lines[$j] + "`n") }
        }
        function Out-Entry([string]$t, [long]$s, [datetime]$m, [string]$name) {
            $sec = ($m - [datetime]'1970-01-01T00:00:00').TotalSeconds
            Out-Raw ("$t`t$s`t" + $sec.ToString('0.###', [Globalization.CultureInfo]::InvariantCulture) + "`t$name" + [char]0)
        }
        function Get-Dir([string]$p) {
            $d = New-Object IO.DirectoryInfo $p
            if (-not $d.Exists) { Fail "not a directory: $p" 1 }
            $d
        }
        function Test-Link($e) { ($e.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0 }
        function Test-Owned([int]$p, [string]$d) {
            $proc = Get-Process -Id $p -ErrorAction SilentlyContinue
            if ($null -eq $proc) { return $false }
            if ($proc.PSObject.Properties['CommandLine']) { $cl = $proc.CommandLine }
            else { $cl = (Get-CimInstance -ClassName Win32_Process -Filter "ProcessId = $p").CommandLine }
            return ($null -ne $cl) -and $cl.Contains($d)
        }
        function Get-Tree([string]$p) {
            $root = Get-Dir $p
            $stack = New-Object System.Collections.Stack
            $stack.Push($root)
            while ($stack.Count -gt 0) {
                $d = $stack.Pop()
                $items = $null
                try { $items = @($d.EnumerateFileSystemInfos()) } catch { }
                foreach ($e in $items) {
                    if ($e -is [IO.DirectoryInfo]) { if (-not (Test-Link $e)) { $stack.Push($e) } }
                    else { $e }
                }
            }
        }
        function Resolve-Exe([string]$name) {
            $c = Get-Command -Name $name -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
            if ($null -eq $c) { return $null }
            $p = $c.Path
            for ($k = 0; $k -lt 8; $k++) {
                $i = Get-Item -LiteralPath $p -Force
                if (-not $i.LinkType -or -not $i.Target) { break }
                $t = @($i.Target)[0]
                if (-not [IO.Path]::IsPathRooted($t)) { $t = [IO.Path]::Combine([IO.Path]::GetDirectoryName($p), $t) }
                $p = [IO.Path]::GetFullPath($t)
            }
            $p
        }
        function Invoke-Raw([string]$exe, [string]$argLine) {
            $path = Resolve-Exe $exe
            if ($null -eq $path) { Fail ('not found: ' + $exe) 127 }
            $psi = New-Object System.Diagnostics.ProcessStartInfo
            $psi.FileName = $path
            $psi.Arguments = $argLine
            $psi.UseShellExecute = $false
            $psi.CreateNoWindow = $true
            $psi.RedirectStandardInput = $true
            $psi.RedirectStandardOutput = $true
            $psi.RedirectStandardError = $true
            $p = [System.Diagnostics.Process]::Start($psi)
            $p.StandardInput.Close()
            [Console]::Out.Flush()
            $out = [Console]::OpenStandardOutput()
            $err = [Console]::OpenStandardError()
            $t = $p.StandardError.BaseStream.CopyToAsync($err)
            $p.StandardOutput.BaseStream.CopyTo($out)
            [void]$t.Wait()
            $out.Flush()
            $err.Flush()
            $p.WaitForExit()
            return $p.ExitCode
        }
        """.trimIndent()

    private fun ps(vararg lines: String): Cmd = PowerShell.cmd(PRELUDE + "\n" + lines.joinToString("\n"))

    private fun lit(s: String) = PsQuote.literal(s)

    override fun mkdirs(dir: String) = ps($$"[void][IO.Directory]::CreateDirectory($${lit(dir)})")

    override fun copy(
        from: String,
        to: String,
    ) = ps(
        // A chunked copy rather than File.Copy: CopyFileEx sizes the target up front, so its size
        // can't show progress.
        $$"$src = Open-Shared $${lit(from)}",
        "try {",
        $$"    $dst = New-Object IO.FileStream($${lit(to)}, [IO.FileMode]::Create, [IO.FileAccess]::Write, [IO.FileShare]::Read)",
        "    try {",
        $$"        $total = $src.Length",
        $$"        $done = [long]0",
        $$"        $buf = New-Object byte[] 4194304",
        $$"        $sw = [Diagnostics.Stopwatch]::StartNew()",
        $$"        Out-Raw \"0 $total`n\"",
        $$"        while (($k = $src.Read($buf, 0, $buf.Length)) -gt 0) {",
        $$"            $dst.Write($buf, 0, $k)",
        $$"            $done += $k",
        $$"            if ($sw.ElapsedMilliseconds -ge 1000) { Out-Raw \"$done $total`n\"; $sw.Restart() }",
        "        }",
        $$"    } finally { $dst.Dispose() }",
        $$"} finally { $src.Dispose() }",
    )

    /**
     * With [overwrite], `File.Replace` swaps the target in one step; without, `File.Move` refuses
     * an existing target itself, so a file that appears after the check is never overwritten.
     */
    override fun move(
        from: String,
        to: String,
        overwrite: Boolean,
    ) = ps(
        $$"$a = $${lit(from)}",
        $$"$b = $${lit(to)}",
        if (overwrite) {
            $$"if ([IO.File]::Exists($b)) { [IO.File]::Replace($a, $b, [NullString]::Value) } else { [IO.File]::Move($a, $b) }"
        } else {
            $$"if (Test-Any $b) { Fail \"$b exists\" 1 }; [IO.File]::Move($a, $b)"
        },
    )

    override fun remove(path: String) =
        ps(
            $$"$p = $${lit(path)}",
            $$"if ([IO.File]::Exists($p)) { [IO.File]::SetAttributes($p, 'Normal'); [IO.File]::Delete($p) }",
        )

    override fun removeTree(dir: String) =
        ps(
            $$"$p = $${lit(dir)}",
            $$"if ([IO.Directory]::Exists($p)) { [IO.Directory]::Delete($p, $true) }",
        )

    override fun removeEmptyDir(dir: String) = ps($$"[IO.Directory]::Delete($${lit(dir)}, $false)")

    override fun exists(path: String) = ps($$"if (Test-Any $${lit(path)}) { exit 0 } else { exit 1 }")

    override fun nonEmptyFile(path: String) =
        ps(
            $$"$f = New-Object IO.FileInfo $${lit(path)}",
            $$"if ($f.Exists -and $f.Length -gt 0) { exit 0 } else { exit 1 }",
        )

    override fun readText(path: String) = ps($$"Send-File $${lit(path)} 0")

    override fun tailLines(
        path: String,
        n: Int,
    ) = ps($$"Read-Tail $${lit(path)} $$n")

    override fun fileSize(path: String) =
        ps(
            $$"$f = New-Object IO.FileInfo $${lit(path)}",
            $$"if (-not $f.Exists) { Fail ('no such file: ' + $f.FullName) 1 }",
            $$"Out-Raw \"$($f.Length)`n\"",
        )

    override fun existingPaths(paths: List<String>) =
        ps(
            $$"foreach ($p in $${PsQuote.array(paths)}) { if (Test-Any $p) { Out-Raw ($p + [char]0) } }",
        )

    override fun freeBytes(dir: String) =
        ps(
            $$"$d = [IO.Directory]::CreateDirectory($${lit(dir)})",
            $$"$root = [IO.Path]::GetPathRoot($d.FullName)",
            $$"Out-Raw \"$((New-Object IO.DriveInfo $root).AvailableFreeSpace)`n\"",
        )

    override fun parseFreeBytes(output: String): Long =
        output.trim().toLongOrNull()
            ?: throw IllegalArgumentException("unexpected free space output: ${output.trim()}")

    override fun exec(argv: List<String>): Cmd =
        ps(
            $$"$code = Invoke-Raw $${lit(argv.first())} $${lit(WinQuote.join(argv.drop(1)))}",
            $$"exit $code",
        )

    override fun streamFrom(
        path: String,
        offset: Long,
    ) = ps($$"Send-File $${lit(path)} $$offset")

    override fun capabilityProbe(settings: MachineSettings): Cmd =
        ps(
            $$"function Has([string]$c) { if (Get-Command -Name $c -CommandType Application -ErrorAction SilentlyContinue) { 1 } else { 0 } }",
            $$"$ff = $${lit(settings.ffmpeg)}",
            $$"$f = Has $ff",
            $$"$h = $HOME -replace '\\\\', '/'",
            $$"Out-Raw \"HOME=$h`nOS=windows`nFFMPEG=$f`nFFPROBE=$(Has $${lit(settings.ffprobe)})`nMKVPROPEDIT=$(Has 'mkvpropedit')`n\"",
            "Out-Raw \"RSYNC=0`nGNUFIND=0`nCPUS=$([Environment]::ProcessorCount)`nENCODERS`n\"",
            $$"if ($f -eq 1) { $null = Invoke-Raw $ff '-hide_banner -encoders' }",
        )

    private const val PROGRESS_TAIL = 40
    private val SIGNALS = setOf("0", "TERM", "KILL")

    /**
     * `encode.ps1`, which [launchEncode] starts detached: it runs [argv] with stderr appended to
     * `stderr.log`, records the encoder's pid in `ffmpeg.pid` once it has started and, when it
     * ends, its exit code in `exit.code` (each via a rename, so readers never see half a file). An
     * encoder that cannot start gets exit code 127 and the reason in `stderr.log`. Same files as
     * the POSIX wrapper (see [zip.sadan.transcode.job.EncodeScripts]).
     */
    private fun wrapper(
        jobDir: String,
        argv: List<String>,
    ) = listOf(
        $$"$ErrorActionPreference = 'Stop'",
        $$"$d = $${lit(jobDir)}",
        $$"$w = New-Object IO.StreamWriter(($d + '/stderr.log'), $false, (New-Object System.Text.UTF8Encoding $false))",
        $$"$w.AutoFlush = $true",
        $$"$code = 127",
        "try {",
        $$"  $psi = New-Object System.Diagnostics.ProcessStartInfo",
        $$"  $psi.FileName = $exe",
        $$"  $psi.Arguments = $${lit(WinQuote.join(argv.drop(1)))}",
        $$"  $psi.WorkingDirectory = $d",
        $$"  $psi.UseShellExecute = $false",
        $$"  $psi.CreateNoWindow = $true",
        $$"  $psi.RedirectStandardInput = $true",
        $$"  $psi.RedirectStandardError = $true",
        $$"  $psi.StandardErrorEncoding = New-Object System.Text.UTF8Encoding $false",
        $$"  $p = [System.Diagnostics.Process]::Start($psi)",
        $$"  $p.StandardInput.Close()",
        $$"  [IO.File]::WriteAllText($d + '/ffmpeg.pid.tmp', [string]$p.Id)",
        $$"  [IO.File]::Move($d + '/ffmpeg.pid.tmp', $d + '/ffmpeg.pid')",
        // Not read to EOF: a child the encoder left behind may hold the pipe open.
        $$"  $t = $p.StandardError.ReadLineAsync()",
        $$"  while ($true) {",
        $$"    if ($t.Wait(500)) { if ($null -eq $t.Result) { break }; $w.WriteLine($t.Result); $t = $p.StandardError.ReadLineAsync() }",
        $$"    elseif ($p.HasExited) { break }",
        "  }",
        $$"  $p.WaitForExit()",
        $$"  $code = $p.ExitCode",
        $$"} catch { $w.WriteLine($_.ToString()) }",
        $$"$w.Close()",
        $$"[IO.File]::WriteAllText($d + '/exit.code.tmp', [string]$code)",
        $$"[IO.File]::Move($d + '/exit.code.tmp', $d + '/exit.code')",
    ).joinToString("\n")

    /**
     * Writes `encode.ps1` into [jobDir] and starts it outside the ssh session: Windows OpenSSH
     * kills a session's processes when it ends, so the wrapper is created by WMI
     * (`Win32_Process.Create`) instead. pwsh on another OS (only the tests) starts it as a plain
     * child, which outlives its parent there. Prints `PID:<n>` once `ffmpeg.pid` appears; fails
     * with the wrapper's message if the encoder could not start, or after about 15 s.
     */
    override fun launchEncode(
        jobDir: String,
        argv: List<String>,
    ): Cmd {
        val ps1 = "$jobDir/encode.ps1"
        val args =
            WinQuote.join(
                listOf(
                    "-NoLogo",
                    "-NoProfile",
                    "-NonInteractive",
                    "-ExecutionPolicy",
                    "Bypass",
                    "-File",
                    ps1,
                ),
            )
        return ps(
            $$"$d = $${lit(jobDir)}",
            $$"foreach ($n in 'ffmpeg.pid', 'ffmpeg.pid.tmp', 'exit.code', 'exit.code.tmp') { $f = $d + '/' + $n; if ([IO.File]::Exists($f)) { [IO.File]::Delete($f) } }",
            // Resolved here: WMI starts the wrapper without the ssh session's PATH.
            // Also resolves links: Windows will not start WinGet's ffmpeg link from an ssh session.
            $$"$exe = Resolve-Exe $${lit(argv.first())}",
            $$"if ($null -eq $exe) { Fail ('encoder not found: ' + $${lit(argv.first())}) 1 }",
            $$"$head = '$exe = ' + [char]39 + $exe.Replace([string][char]39, [string][char]39 + [char]39) + [char]39",
            $$"[IO.File]::WriteAllText($${lit(ps1)}, ($head + [char]10 + $${lit(wrapper(jobDir, argv))}), (New-Object System.Text.UTF8Encoding $true))",
            "if ([Environment]::OSVersion.Platform -eq 'Win32NT') {",
            $$"  $r = Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{ CommandLine = ('powershell.exe ' + $${lit(
                args,
            )}); CurrentDirectory = $d.Replace([char]47, [char]92) }",
            $$"  if ($r.ReturnValue -ne 0) { Fail \"could not start the encode wrapper (Win32_Process.Create returned $($r.ReturnValue))\" 2 }",
            "} else {",
            $$"  $psi = New-Object System.Diagnostics.ProcessStartInfo",
            $$"  $psi.FileName = [System.Diagnostics.Process]::GetCurrentProcess().MainModule.FileName",
            $$"  $psi.Arguments = $${lit(args)}",
            $$"  $psi.UseShellExecute = $false",
            $$"  $psi.RedirectStandardInput = $true",
            $$"  $psi.RedirectStandardOutput = $true",
            $$"  $psi.RedirectStandardError = $true",
            $$"  [void][System.Diagnostics.Process]::Start($psi)",
            "}",
            $$"$n = 0",
            $$"while (-not [IO.File]::Exists($d + '/ffmpeg.pid')) {",
            $$"  if ([IO.File]::Exists($d + '/exit.code')) { Fail ('encoder did not start: ' + [IO.File]::ReadAllText($d + '/stderr.log').Trim()) 1 }",
            $$"  if ($n -ge 150) { Fail 'encoder did not start' 1 }",
            "  Start-Sleep -Milliseconds 100",
            $$"  $n++",
            "}",
            $$"Out-Raw ('PID:' + [IO.File]::ReadAllText($d + '/ffmpeg.pid').Trim() + \"`n\")",
        )
    }

    /**
     * Same output as [zip.sadan.transcode.job.EncodeScripts.statusScript]: progress tail, `E:`
     * stderr lines, `STATUS:`.
     */
    override fun encodeStatus(
        jobDir: String,
        pid: Long,
    ): Cmd =
        ps(
            $$"$d = $${lit(jobDir)}",
            $$"$ec = $d + '/exit.code'",
            $$"if ([IO.File]::Exists($d + '/progress.log')) { Read-Tail ($d + '/progress.log') $$PROGRESS_TAIL; Out-Raw \"`n\" }",
            $$"if ([IO.File]::Exists($d + '/stderr.log')) { Read-Tail ($d + '/stderr.log') $${Job.MAX_LOG_LINES} 'E:' }",
            $$"if ([IO.File]::Exists($ec)) { Out-Raw ('STATUS:EXIT:' + [IO.File]::ReadAllText($ec).Trim() + \"`n\") }",
            $$"elseif (Test-Owned $$pid $d) { Out-Raw \"STATUS:RUNNING`n\" }",
            "else {",
            "  Start-Sleep -Seconds 1",
            $$"  if ([IO.File]::Exists($ec)) { Out-Raw ('STATUS:EXIT:' + [IO.File]::ReadAllText($ec).Trim() + \"`n\") }",
            "  else { Out-Raw \"STATUS:GONE`n\" }",
            "}",
        )

    /**
     * Like [zip.sadan.transcode.job.EncodeScripts.signalScript]. Windows has no signals a console
     * program in another session can be sent, so `TERM` stops the encode as `KILL` does.
     */
    override fun signalEncode(
        jobDir: String,
        pid: Long,
        signal: String,
    ): Cmd {
        require(signal in SIGNALS) { "unsupported signal: $signal" }
        return ps(
            $$"if (-not (Test-Owned $$pid $${lit(jobDir)})) { exit 1 }",
            if (signal == "0") "exit 0" else $$"Stop-Process -Id $$pid -Force",
        )
    }

    /** Ready drives as `d` records named `C:` (see [zip.sadan.transcode.fs.FindOutput]). */
    fun listDrives() =
        ps(
            $$"foreach ($v in [IO.DriveInfo]::GetDrives()) { if ($v.IsReady) { Out-Raw (\"d`t0`t0`t\" + $v.Name.TrimEnd('\\', '/') + [char]0) } }",
        )

    /** [dir]'s entries as `type\tsize\tmtime\tname` records; dir links count as dirs. */
    fun listDir(dir: String) =
        ps(
            $$"foreach ($e in (Get-Dir $${lit(dir)}).EnumerateFileSystemInfos()) {",
            $$"  if ($e -is [IO.DirectoryInfo]) { Out-Entry 'd' 0 $e.LastWriteTimeUtc $e.Name }",
            $$"  else { Out-Entry 'f' $e.Length $e.LastWriteTimeUtc $e.Name }",
            "}",
        )

    /**
     * Files below [dir] whose extension (lowercase, no dot) is in [extensions], as records with
     * `/`-separated relative paths. Linked dirs are not entered; unreadable dirs are skipped.
     */
    fun listTree(
        dir: String,
        extensions: Set<String>,
    ) = ps(
        $$"$exts = $${PsQuote.array(extensions.sorted())}",
        $$"$base = (Get-Dir $${lit(dir)}).FullName.TrimEnd('\\', '/').Length + 1",
        $$"foreach ($e in Get-Tree $${lit(dir)}) {",
        $$"  if ($exts -contains [IO.Path]::GetExtension($e.Name).TrimStart('.').ToLowerInvariant()) {",
        $$"    Out-Entry 'f' $e.Length $e.LastWriteTimeUtc $e.FullName.Substring($base).Replace('\\', '/')",
        "  }",
        "}",
    )

    /** Prints the total bytes of the files below [dir], not counting links. */
    fun treeSize(dir: String) =
        ps(
            $$"$sum = [decimal]0",
            $$"foreach ($e in Get-Tree $${lit(dir)}) { if (-not (Test-Link $e)) { $sum += $e.Length } }",
            $$"Out-Raw \"$sum`n\"",
        )
}
