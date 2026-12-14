package zip.sadan.transcode.machine

import java.nio.file.Path

class SshRunner(val alias: String, private val controlDir: Path) : CommandRunner {
    override val machine: Machine
        get() = Machine.Remote(alias)

    override suspend fun run(args: List<String>): CommandResult =
        runToCompletion(buildArgv(alias, controlDir, args))

    override fun start(args: List<String>): RunningProcess =
        startProcess(buildArgv(alias, controlDir, args))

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

        fun buildArgv(alias: String, controlDir: Path, args: List<String>): List<String> =
            listOf("ssh") + sshOptions(controlDir) + listOf(alias, "--", ShellQuote.join(args))
    }
}
