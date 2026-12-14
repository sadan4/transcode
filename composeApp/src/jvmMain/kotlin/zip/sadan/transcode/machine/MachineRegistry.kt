package zip.sadan.transcode.machine

import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

class MachineRegistry(val controlDir: Path) {
    private val local = LocalRunner()
    private val ssh = ConcurrentHashMap<String, SshRunner>()

    fun runner(machine: Machine): CommandRunner =
        when (machine) {
            Machine.Local -> local
            is Machine.Remote -> ssh.computeIfAbsent(machine.alias) { SshRunner(it, controlDir) }
        }
}
