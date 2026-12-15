package zip.sadan.transcode.machine

import java.io.File

/**
 * Runs Windows PowerShell commands on this machine through `pwsh`, which accepts the same flags.
 * Only for tests: pwsh 7 is more lenient than Windows PowerShell 5.1.
 */
object Pwsh {
    val available: Boolean =
        System.getenv("PATH").orEmpty().split(File.pathSeparator).any {
            File(it, "pwsh").canExecute()
        }

    fun runner(): CommandRunner =
        object : CommandRunner {
            private val local = LocalRunner()
            override val machine: Machine = Machine.Local

            override suspend fun run(cmd: Cmd): CommandResult = local.run(swap(cmd))

            override fun start(cmd: Cmd): RunningProcess = local.start(swap(cmd))

            private fun swap(cmd: Cmd) =
                if (cmd.argv.firstOrNull() == PowerShell.EXE) {
                    cmd.copy(argv = listOf("pwsh") + cmd.argv.drop(1))
                } else {
                    cmd
                }
        }
}
