package zip.sadan.transcode.machine

import zip.sadan.transcode.job.EncodeScripts
import zip.sadan.transcode.store.MachineSettings

/** The shell family a machine's commands are written for. */
enum class RemoteOs {
    Posix,
    Windows,
}

/**
 * Every command the app runs on a machine, written for that machine's OS. Run each through the
 * machine's [CommandRunner].
 *
 * Exit codes: 0 means done (or true, for a check), 1 means false or missing where a doc says so,
 * anything else is an error with a message on stderr. A Windows command never exits 255, which the
 * callers read as "ssh could not reach the machine".
 */
interface RemoteCommands {
    /** `mkdir -p`. */
    fun mkdirs(dir: String): Cmd

    /** Copies file [from] to [to], replacing [to]. */
    fun copy(from: String, to: String): Cmd

    /**
     * Renames file [from] to [to]. With [overwrite] it replaces [to]; without, an existing [to] is
     * left alone and the move does not happen (callers check the result with [exists]).
     */
    fun move(from: String, to: String, overwrite: Boolean): Cmd

    /** Deletes file [path]; a missing file is fine. */
    fun remove(path: String): Cmd

    /** Deletes [dir] and everything in it; a missing dir is fine. */
    fun removeTree(dir: String): Cmd

    /** Deletes [dir] only if it is empty; fails otherwise. */
    fun removeEmptyDir(dir: String): Cmd

    /** Exits 0 if [path] exists, 1 if not. */
    fun exists(path: String): Cmd

    /** Exits 0 if [path] is a non-empty file, 1 if it is missing or empty. */
    fun nonEmptyFile(path: String): Cmd

    /** Prints the file. */
    fun readText(path: String): Cmd

    /** Prints the last [n] lines of the file. */
    fun tailLines(path: String, n: Int): Cmd

    /** Prints the file's size in bytes. */
    fun fileSize(path: String): Cmd

    /** Prints each of [paths] that exists, each followed by NUL; exits 0. */
    fun existingPaths(paths: List<String>): Cmd

    /** Creates [dir] if needed and reports its filesystem's free space; see [parseFreeBytes]. */
    fun freeBytes(dir: String): Cmd

    fun parseFreeBytes(output: String): Long

    /** Runs a program with exactly [argv], passing its stdout, stderr and exit code through. */
    fun exec(argv: List<String>): Cmd

    /** Prints the file's bytes from [offset] (0-based) to its end. */
    fun streamFrom(path: String, offset: Long): Cmd

    /** The capability check; its stdout is read by [Capabilities.parse]. */
    fun capabilityProbe(settings: MachineSettings): Cmd

    /** Starts [argv] detached in [jobDir]; prints `PID:<n>` (see [EncodeScripts]). */
    fun launchEncode(jobDir: String, argv: List<String>): Cmd

    /** Prints the encode's status; read by [EncodeScripts.parseStatus]. */
    fun encodeStatus(jobDir: String, pid: Long): Cmd

    /**
     * Signals the encode [pid] if it is alive and ours: `0` (liveness), `TERM` or `KILL`. Exits 0
     * if signalled, 1 if dead or not ours.
     */
    fun signalEncode(jobDir: String, pid: Long, signal: String): Cmd

    companion object {
        fun of(os: RemoteOs): RemoteCommands =
            when (os) {
                RemoteOs.Posix -> PosixCommands
                RemoteOs.Windows -> WindowsCommands
            }
    }
}

/** POSIX `sh` and coreutils. Paths are passed as argv, never spliced into a script. */
object PosixCommands : RemoteCommands {
    private fun sh(script: String, vararg args: String) =
        Cmd(listOf("sh", "-c", script, "sh") + args)

    override fun mkdirs(dir: String) = Cmd(listOf("mkdir", "-p", "--", dir))

    override fun copy(from: String, to: String) = Cmd(listOf("cp", "--", from, to))

    override fun move(from: String, to: String, overwrite: Boolean) =
        Cmd(listOf("mv", if (overwrite) "-f" else "-n", "--", from, to))

    override fun remove(path: String) = Cmd(listOf("rm", "-f", "--", path))

    override fun removeTree(dir: String) = Cmd(listOf("rm", "-rf", "--", dir))

    override fun removeEmptyDir(dir: String) = Cmd(listOf("rmdir", "--", dir))

    // `test` has no `--` terminator (it would be an operand); callers pass absolute paths, so none
    // can look like an option.
    override fun exists(path: String) = Cmd(listOf("test", "-e", path))

    override fun nonEmptyFile(path: String) = Cmd(listOf("test", "-s", path))

    override fun readText(path: String) = Cmd(listOf("cat", "--", path))

    override fun tailLines(path: String, n: Int) =
        Cmd(listOf("tail", "-n", n.toString(), "--", path))

    override fun fileSize(path: String) = sh("wc -c < \"\$1\"", path)

    override fun existingPaths(paths: List<String>) =
        sh(
            "for f; do [ -e \"\$f\" ] && printf '%s\\0' \"\$f\"; done; exit 0",
            *paths.toTypedArray(),
        )

    override fun freeBytes(dir: String) = sh("mkdir -p -- \"\$1\" && df -Pk -- \"\$1\"", dir)

    override fun parseFreeBytes(output: String) = DiskFree.parseDf(output)

    override fun exec(argv: List<String>) = Cmd(argv)

    override fun streamFrom(path: String, offset: Long) =
        Cmd(listOf("tail", "-c", "+${offset + 1}", "--", path))

    override fun capabilityProbe(settings: MachineSettings) =
        Cmd(listOf("sh", "-c", Capabilities.script(settings)))

    override fun launchEncode(jobDir: String, argv: List<String>) =
        Cmd(listOf("sh", "-c", EncodeScripts.launchScript(jobDir, argv)))

    override fun encodeStatus(jobDir: String, pid: Long) =
        Cmd(listOf("sh", "-c", EncodeScripts.statusScript(jobDir, pid)))

    override fun signalEncode(jobDir: String, pid: Long, signal: String) =
        Cmd(listOf("sh", "-c", EncodeScripts.signalScript(jobDir, pid, signal)))
}
