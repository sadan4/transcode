package zip.sadan.transcode.machine

class LocalRunner : CommandRunner {
    override val machine: Machine
        get() = Machine.Local

    override suspend fun run(args: List<String>): CommandResult = runToCompletion(args)

    override fun start(args: List<String>): RunningProcess = startProcess(args)
}
