package zip.sadan.transcode.job

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import zip.sadan.transcode.fs.PosixPath
import zip.sadan.transcode.machine.Cmd
import zip.sadan.transcode.machine.CommandRunner
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.MachineRegistry
import zip.sadan.transcode.machine.RemoteCommands
import zip.sadan.transcode.machine.ShellQuote
import zip.sadan.transcode.machine.SshRunner
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class Transfer(
    private val registry: MachineRegistry,
    private val hasRsync: (Machine) -> Boolean,
    private val hopDir: (jobId: String) -> String,
) {
    /**
     * Copies file `from` to exact path `to`, creating parent dirs on the destination. Same machine
     * -> `cp --` (or `mv --` when move=true). Local<->Remote -> rsync (or scp fallback).
     * Remote<->Remote (different hosts) -> two hops via hopDir(jobId) on local, hop dir removed
     * after. On failure/cancel a partial file may remain at `to`; the caller removes it.
     */
    suspend fun copy(
        jobId: String,
        from: Location,
        to: Location,
        move: Boolean = false,
        onProgress: (Double?) -> Unit,
    ) {
        when {
            from.machine == to.machine -> {
                copySameMachine(from, to, move, onProgress)
            }

            from.machine != Machine.Local && to.machine != Machine.Local -> {
                copyViaHop(jobId, from, to, onProgress)
            }

            else -> {
                copyAcross(from, to, onProgress)
            }
        }
    }

    /**
     * One local<->remote leg; replaceable so tests can drive the 2-hop cleanup without a real
     * remote.
     */
    internal var leg: suspend (Location, Location, (Double?) -> Unit) -> Unit = { f, t, p ->
        copyAcross(f, t, p)
    }

    internal suspend fun copyViaHop(
        jobId: String,
        from: Location,
        to: Location,
        onProgress: (Double?) -> Unit,
    ) {
        val dir = Path.of(hopDir(jobId))
        val hop = Location(Machine.Local, dir.resolve(PosixPath.name(from.path)).toString())
        try {
            try {
                withContext(Dispatchers.IO) { Files.createDirectories(dir) }
            } catch (e: IOException) {
                throw TransferException("cannot create hop dir $dir: $e")
            }
            leg(from, hop) { p -> onProgress(p?.let { it * 0.5 }) }
            leg(hop, to) { p -> onProgress(p?.let { 0.5 + it * 0.5 }) }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { dir.toFile().deleteRecursively() }
        }
    }

    private suspend fun copySameMachine(
        from: Location,
        to: Location,
        move: Boolean,
        onProgress: (Double?) -> Unit,
    ) {
        val runner = registry.runner(from.machine)
        onProgress(null)
        mkdirParent(to)
        val commands = registry.commands(from.machine)
        if (move) {
            val result = runnerRun(runner, commands.move(from.path, to.path, overwrite = true))
            if (!result.ok) throw TransferException(tail(result.stderr.lines()))
        } else {
            // A big file on a slow disk takes a while even on one machine: stream the copy's
            // progress lines.
            stream(runner, commands.copy(from.path, to.path)) { line ->
                RemoteCommands.parseCopyProgress(line)?.also(onProgress) != null
            }
        }
        onProgress(1.0)
    }

    /**
     * Runs [cmd] to completion, giving [onStdout] each stdout line; lines it returns false for, and
     * all of stderr, make up the [TransferException] message when the command fails.
     */
    private suspend fun stream(
        runner: CommandRunner,
        cmd: Cmd,
        onStdout: (String) -> Boolean,
    ) {
        val lines = ArrayDeque<String>()

        fun keep(line: String) {
            synchronized(lines) {
                lines.addLast(line)
                if (lines.size > STDERR_LINES) lines.removeFirst()
            }
        }
        val exit =
            try {
                runner
                    .start(cmd)
                    .await(onStdout = { if (!onStdout(it)) keep(it) }, onStderr = ::keep)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                throw TransferException("cannot start ${cmd.argv.first()}: ${e.message}")
            }
        if (exit != 0) {
            throw TransferException(
                synchronized(lines) { tail(lines.toList()) }
                    .ifBlank { "${cmd.argv.first()} exited with $exit" },
            )
        }
    }

    private suspend fun copyAcross(
        from: Location,
        to: Location,
        onProgress: (Double?) -> Unit,
    ) {
        val remote = (from.machine as? Machine.Remote ?: to.machine) as Machine.Remote
        mkdirParent(to)
        val controlDir = registry.controlDir
        val fromSpec = spec(from)
        val toSpec = spec(to)
        val useRsync = hasRsync(remote)
        val argv =
            if (useRsync) {
                rsyncArgv(fromSpec, toSpec, controlDir)
            } else {
                scpArgv(fromSpec, toSpec, controlDir)
            }
        onProgress(null)
        stream(registry.runner(Machine.Local), Cmd(argv)) { line ->
            useRsync && parseRsyncProgress(line)?.also(onProgress) != null
        }
        onProgress(1.0)
    }

    private suspend fun mkdirParent(to: Location) {
        val parent = PosixPath.parent(to.path)
        if (parent.isEmpty()) return
        val result =
            runnerRun(registry.runner(to.machine), registry.commands(to.machine).mkdirs(parent))
        if (!result.ok) throw TransferException(tail(result.stderr.lines()))
    }

    private suspend fun runnerRun(
        runner: CommandRunner,
        cmd: Cmd,
    ) = try {
        runner.run(cmd)
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        throw TransferException("cannot run ${cmd.argv.first()}: ${e.message}")
    }

    private fun spec(l: Location): String =
        when (val m = l.machine) {
            Machine.Local -> l.path
            is Machine.Remote -> remoteSpec(m.alias, l.path)
        }

    companion object {
        private const val STDERR_LINES = 20
        private val PERCENT = Regex("""(\d{1,3})%""")

        private fun tail(lines: List<String>): String = lines.filter { it.isNotBlank() }.takeLast(STDERR_LINES).joinToString("\n")

        fun rsyncArgv(
            from: String,
            to: String,
            controlDir: Path,
        ): List<String> =
            listOf(
                "rsync",
                "--partial",
                "--info=progress2",
                "-s",
                "-e",
                "ssh " +
                    SshRunner.sshOptions(controlDir).joinToString(" ") { ShellQuote.quote(it) },
                from,
                to,
            )

        /**
         * `-s`: SFTP protocol, so paths are taken literally rather than expanded by a remote shell.
         */
        fun scpArgv(
            from: String,
            to: String,
            controlDir: Path,
        ): List<String> =
            buildList {
                addAll(listOf("scp", "-s"))
                addAll(SshRunner.sshOptions(controlDir))
                addAll(listOf("--", from, to))
            }

        /**
         * A Windows drive path gets a leading `/` (`/C:/x`), the form Windows' SFTP server uses.
         */
        fun remoteSpec(
            alias: String,
            path: String,
        ): String =
            if (PosixPath.isAbsolute(path) && !path.startsWith("/")) {
                "$alias:/$path"
            } else {
                "$alias:$path"
            }

        fun parseRsyncProgress(line: String): Double? {
            val m = PERCENT.find(line) ?: return null
            return m.groupValues[1].toInt().coerceIn(0, 100) / 100.0
        }
    }
}
