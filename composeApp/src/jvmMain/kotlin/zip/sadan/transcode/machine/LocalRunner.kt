package zip.sadan.transcode.machine

class LocalRunner : CommandRunner {
    override val machine: Machine
        get() = Machine.Local

    override suspend fun run(cmd: Cmd): CommandResult = runToCompletion(cmd)

    override fun start(cmd: Cmd): RunningProcess = startProcess(cmd)
}
