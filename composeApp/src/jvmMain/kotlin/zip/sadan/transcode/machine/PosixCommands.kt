package zip.sadan.transcode.machine

import zip.sadan.transcode.job.EncodeScripts
import zip.sadan.transcode.store.MachineSettings

/** POSIX `sh` and coreutils. Paths are passed as argv, never spliced into a script. */
object PosixCommands : RemoteCommands {
    private fun sh(
        script: String,
        vararg args: String,
    ) = Cmd(listOf("sh", "-c", script, "sh") + args)

    override fun mkdirs(dir: String) = Cmd(listOf("mkdir", "-p", "--", dir))

    override fun copy(
        from: String,
        to: String,
    ) = sh(COPY_SCRIPT, from, to)

    /**
     * `cp` in the background while the shell reports the target's size. Sizes come from `ls -ln`
     * rather than `wc -c`, which on some systems reads the whole file. A failed progress write
     * (SIGPIPE: ssh went away) kills the `cp`.
     */
    private val COPY_SCRIPT =
        $$"""
        size() { ls -ln -- "$1" 2>/dev/null | awk 'NR == 1 { print $5 }'; }
        total=$(size "$1")
        cp -- "$1" "$2" &
        pid=$!
        trap 'kill "$pid" 2>/dev/null; exit 1' HUP INT TERM PIPE
        while kill -0 "$pid" 2>/dev/null; do
            n=$(size "$2")
            echo "${n:-0} ${total:-0}"
            sleep 1
        done
        wait "$pid"
        """.trimIndent()

    override fun move(
        from: String,
        to: String,
        overwrite: Boolean,
    ) = Cmd(listOf("mv", if (overwrite) "-f" else "-n", "--", from, to))

    override fun remove(path: String) = Cmd(listOf("rm", "-f", "--", path))

    override fun removeTree(dir: String) = Cmd(listOf("rm", "-rf", "--", dir))

    override fun removeEmptyDir(dir: String) = Cmd(listOf("rmdir", "--", dir))

    // `test` has no `--` terminator (it would be an operand); callers pass absolute paths, so none
    // can look like an option.
    override fun exists(path: String) = Cmd(listOf("test", "-e", path))

    override fun nonEmptyFile(path: String) = Cmd(listOf("test", "-s", path))

    override fun readText(path: String) = Cmd(listOf("cat", "--", path))

    override fun tailLines(
        path: String,
        n: Int,
    ) = Cmd(listOf("tail", "-n", n.toString(), "--", path))

    override fun fileSize(path: String) = sh($$"wc -c < \"$1\"", path)

    override fun existingPaths(paths: List<String>) =
        sh(
            $$"for f; do [ -e \"$f\" ] && printf '%s\\0' \"$f\"; done; exit 0",
            *paths.toTypedArray(),
        )

    override fun freeBytes(dir: String) = sh($$"mkdir -p -- \"$1\" && df -Pk -- \"$1\"", dir)

    override fun parseFreeBytes(output: String) = DiskFree.parseDf(output)

    override fun exec(argv: List<String>) = Cmd(argv)

    override fun streamFrom(
        path: String,
        offset: Long,
    ) = Cmd(listOf("tail", "-c", "+${offset + 1}", "--", path))

    override fun capabilityProbe(settings: MachineSettings) = Cmd(listOf("sh", "-c", Capabilities.script(settings)))

    override fun launchEncode(
        jobDir: String,
        argv: List<String>,
    ) = Cmd(listOf("sh", "-c", EncodeScripts.launchScript(jobDir, argv)))

    override fun encodeStatus(
        jobDir: String,
        pid: Long,
    ) = Cmd(listOf("sh", "-c", EncodeScripts.statusScript(jobDir, pid)))

    override fun signalEncode(
        jobDir: String,
        pid: Long,
        signal: String,
    ) = Cmd(listOf("sh", "-c", EncodeScripts.signalScript(jobDir, pid, signal)))
}
