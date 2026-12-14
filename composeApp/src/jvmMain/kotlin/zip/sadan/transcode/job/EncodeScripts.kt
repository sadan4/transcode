package zip.sadan.transcode.job

import zip.sadan.transcode.machine.ShellQuote

/**
 * What the status script saw in a worker job dir. [progressLines] is the tail of `progress.log`,
 * [stderrLines] the tail of `stderr.log`.
 */
sealed interface EncodeStatus {
    val progressLines: List<String>
    val stderrLines: List<String>

    data class Running(
        override val progressLines: List<String>,
        override val stderrLines: List<String> = emptyList(),
    ) : EncodeStatus

    data class Exited(
        val code: Int,
        override val progressLines: List<String>,
        override val stderrLines: List<String> = emptyList(),
    ) : EncodeStatus

    data class Gone(
        override val progressLines: List<String>,
        override val stderrLines: List<String> = emptyList(),
    ) : EncodeStatus
}

/**
 * Fixed shell templates for the detached encode. Each runs as `sh -c <script>` through the worker's
 * runner and interpolates values only through [ShellQuote].
 *
 * Files in the job dir: `progress.log` (ffmpeg `-progress`), `stderr.log`, `ffmpeg.pid`,
 * `exit.code`.
 */
object EncodeScripts {
    private const val STATUS = "STATUS:"
    private const val STDERR = "E:"
    private const val PROGRESS_TAIL = 40
    private val SIGNALS = setOf("0", "TERM", "KILL")

    fun ffmpegArgv(
        ffmpeg: String,
        input: String,
        args: List<String>,
        output: String,
        progressFile: String,
    ): List<String> =
        listOf(ffmpeg, "-nostdin", "-hide_banner", "-y", "-i", input) +
            args +
            listOf("-progress", progressFile, "-nostats", output)

    /**
     * Starts [argv] detached from the launching shell (and so from an ssh session): the wrapper has
     * stdin from /dev/null and stdout/stderr redirected, runs under `nohup`, and under `setsid`
     * when available. The wrapper records ffmpeg's pid, waits for it and writes its exit code
     * (atomically, via rename). The script itself prints `PID:<n>` as soon as `ffmpeg.pid` is
     * non-empty, or fails after about 5 s.
     */
    fun launchScript(jobDir: String, argv: List<String>): String {
        val wrapper =
            ShellQuote.join(argv) +
                " 2>stderr.log & p=\$!; " +
                "echo \"\$p\" >ffmpeg.pid; wait \"\$p\"; echo \"\$?\" >exit.code.tmp; mv -f exit.code.tmp exit.code"
        val detach = "sh -c ${ShellQuote.quote(wrapper)} </dev/null >/dev/null 2>&1 &"
        return script(
            "cd ${ShellQuote.quote(jobDir)} || exit 1",
            "rm -f ffmpeg.pid exit.code exit.code.tmp",
            "if command -v setsid >/dev/null 2>&1; then setsid nohup $detach else nohup $detach fi",
            "n=0",
            "while [ ! -s ffmpeg.pid ]; do",
            "  if [ \"\$n\" -ge 50 ]; then echo 'encoder did not start' >&2; exit 1; fi",
            "  if sleep 0.1 2>/dev/null; then n=\$((n + 1)); else sleep 1; n=\$((n + 10)); fi",
            "done",
            "echo \"PID:\$(cat ffmpeg.pid)\"",
        )
    }

    /**
     * Prints the last [PROGRESS_TAIL] lines of `progress.log` (if any), the last
     * [Job.MAX_LOG_LINES] lines of `stderr.log` (if any) each prefixed with `E:`, then one status
     * line: `STATUS:EXIT:<code>` if `exit.code` exists, else `STATUS:RUNNING` if [pid] is alive and
     * is our encode (its command line contains [jobDir]), else `STATUS:GONE`. Otherwise it
     * re-checks `exit.code` after 1 s, because the wrapper reaps ffmpeg just before it writes the
     * exit code.
     */
    fun statusScript(jobDir: String, pid: Long): String {
        val exited = "echo \"${STATUS}EXIT:\$(cat \"\$d/exit.code\")\""
        return script(
            *ownedPid(jobDir, pid),
            "if [ -f \"\$d/progress.log\" ]; then tail -n $PROGRESS_TAIL -- \"\$d/progress.log\"; echo; fi",
            "if [ -f \"\$d/stderr.log\" ]; then tail -n ${Job.MAX_LOG_LINES} -- \"\$d/stderr.log\" | sed 's/^/$STDERR/'; fi",
            "if [ -f \"\$d/exit.code\" ]; then $exited",
            "elif owned; then echo ${STATUS}RUNNING",
            "else sleep 1; if [ -f \"\$d/exit.code\" ]; then $exited; else echo ${STATUS}GONE; fi",
            "fi",
        )
    }

    /**
     * Sends `kill -<signal>` to [pid] only if it is alive and its command line contains [jobDir]
     * (so a pid recycled after a reboot is never signalled). Exits 0 when signalled, 1 when the pid
     * is dead or not ours. `signal = "0"` is a liveness check.
     */
    fun signalScript(jobDir: String, pid: Long, signal: String): String {
        require(signal in SIGNALS) { "unsupported signal: $signal" }
        return script(
            *ownedPid(jobDir, pid),
            "owned || exit 1",
            "kill ${ShellQuote.quote("-$signal")} \"\$p\" 2>/dev/null || exit 1",
        )
    }

    /**
     * Defines `d`, `p` and `owned()`: true if pid `p` is alive and its command line contains `d`.
     * Reads /proc/<p>/cmdline, falling back to `ps -ww -o args=` where there is no /proc. A zombie
     * has an empty cmdline and counts as not owned (it has exited).
     */
    private fun ownedPid(jobDir: String, pid: Long) =
        arrayOf(
            "d=${ShellQuote.quote(jobDir)}",
            "p=${ShellQuote.quote(pid.toString())}",
            "owned() {",
            "  kill -0 \"\$p\" 2>/dev/null || return 1",
            "  if [ -r \"/proc/\$p/cmdline\" ]; then a=\$(tr '\\000' ' ' <\"/proc/\$p/cmdline\" 2>/dev/null)",
            "  else a=\$(ps -ww -o args= -p \"\$p\" 2>/dev/null); fi",
            "  case \"\$a\" in *\"\$d\"*) return 0 ;; *) return 1 ;; esac",
            "}",
        )

    /**
     * Lines joined with newlines; no trimIndent, which could rewrite whitespace inside quoted
     * values.
     */
    private fun script(vararg lines: String) = lines.joinToString("\n")

    /**
     * The last `STATUS:` line wins; `E:` lines are stderr; other non-blank lines are progress.
     * Throws [IllegalArgumentException] if no valid status line is present (treated like a failed
     * poll by the runner).
     */
    fun parseStatus(output: String): EncodeStatus {
        val lines = output.lines().map { it.trimEnd('\r') }
        val status =
            lines.lastOrNull { it.startsWith(STATUS) }?.removePrefix(STATUS)
                ?: throw IllegalArgumentException("no status line in: ${output.takeLast(200)}")
        val stderr = lines.filter { it.startsWith(STDERR) }.map { it.removePrefix(STDERR) }
        val progress = lines.filter {
            it.isNotBlank() && !it.startsWith(STATUS) && !it.startsWith(STDERR)
        }
        return when {
            status == "RUNNING" -> EncodeStatus.Running(progress, stderr)
            status == "GONE" -> EncodeStatus.Gone(progress, stderr)
            status.startsWith("EXIT:") -> {
                val code =
                    status.removePrefix("EXIT:").trim().toIntOrNull()
                        ?: throw IllegalArgumentException("bad exit status: $status")
                EncodeStatus.Exited(code, progress, stderr)
            }
            else -> throw IllegalArgumentException("unknown status: $status")
        }
    }
}
