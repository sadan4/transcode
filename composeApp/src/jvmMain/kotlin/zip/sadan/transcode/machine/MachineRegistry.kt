package zip.sadan.transcode.machine

import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

class MachineRegistry(
    val controlDir: Path,
) {
    private val local = LoggedRunner(LocalRunner())
    private val ssh = ConcurrentHashMap<String, CommandRunner>()
    private val oses = ConcurrentHashMap<String, RemoteOs>()

    fun runner(machine: Machine): CommandRunner =
        when (machine) {
            Machine.Local -> {
                local
            }

            is Machine.Remote -> {
                ssh.computeIfAbsent(machine.alias) {
                    LoggedRunner(SshRunner(it, controlDir))
                }
            }
        }

    /** The commands for [machine]'s OS, as last set by [setOs]; POSIX until then. */
    fun commands(machine: Machine): RemoteCommands =
        RemoteCommands.of(
            if (machine is Machine.Remote) oses[machine.id] ?: RemoteOs.Posix else RemoteOs.Posix,
        )

    /** Records [machine]'s OS; the local machine is always POSIX. */
    fun setOs(
        machine: Machine,
        os: RemoteOs,
    ) {
        if (machine is Machine.Remote) oses[machine.id] = os
    }
}
