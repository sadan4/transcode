package zip.sadan.transcode.machine

import java.nio.file.Path

class SshRunner(
    val alias: String,
    private val controlDir: Path,
) : CommandRunner {
    override val machine: Machine
        get() = Machine.Remote(alias)

    override suspend fun run(cmd: Cmd): CommandResult = runToCompletion(cmd.copy(argv = buildArgv(alias, controlDir, cmd.argv)))

    override fun start(cmd: Cmd): RunningProcess = startProcess(cmd.copy(argv = buildArgv(alias, controlDir, cmd.argv)))

    companion object {
        fun sshOptions(controlDir: Path): List<String> =
            listOf(
                "-o",
                "ControlMaster=auto",
                "-o",
                "ControlPath=$controlDir/%C",
                "-o",
                "ControlPersist=10m",
                "-o",
                "BatchMode=yes",
                "-o",
                "ConnectTimeout=10",
                "-o",
                "ServerAliveInterval=15",
                "-o",
                "ServerAliveCountMax=3",
            )

        /**
         * The remote command quotes only the args that need it, so a POSIX shell parses it as
         * [args] and a Windows `cmd.exe` or PowerShell login shell can run a command whose args are
         * all plain (see [PowerShell.cmd]).
         */
        fun buildArgv(
            alias: String,
            controlDir: Path,
            args: List<String>,
        ): List<String> =
            buildList {
                addAll(listOf("ssh"))
                addAll(this@Companion.sshOptions(controlDir))
                addAll(listOf(alias, "--", ShellQuote.joinMinimal(args)))
            }
    }
}
