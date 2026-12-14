package zip.sadan.transcode.machine

data class CommandResult(val exitCode: Int, val stdout: String, val stderr: String) {
    val ok
        get() = exitCode == 0
}

interface CommandRunner {
    val machine: Machine

    /** Runs to completion with stdin closed immediately. */
    suspend fun run(args: List<String>): CommandResult

    /** Starts the process with stdin left open. */
    fun start(args: List<String>): RunningProcess
}
