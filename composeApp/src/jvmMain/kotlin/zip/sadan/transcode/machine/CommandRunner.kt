package zip.sadan.transcode.machine

data class CommandResult(val exitCode: Int, val stdout: String, val stderr: String) {
    val ok
        get() = exitCode == 0
}

/** A command for a [CommandRunner]: an argv, plus one line written to its stdin when set. */
data class Cmd(val argv: List<String>, val stdin: String? = null)

interface CommandRunner {
    val machine: Machine

    /** Runs to completion; stdin gets [Cmd.stdin] (if any) and is then closed. */
    suspend fun run(cmd: Cmd): CommandResult

    /** Starts the process; stdin gets [Cmd.stdin] (if any) and is left open. */
    fun start(cmd: Cmd): RunningProcess
}

/**
 * Extensions rather than interface defaults, so a wrapper that delegates with `by` and overrides
 * [CommandRunner.run] sees these calls too.
 */
suspend fun CommandRunner.run(args: List<String>): CommandResult = run(Cmd(args))

fun CommandRunner.start(args: List<String>): RunningProcess = start(Cmd(args))
