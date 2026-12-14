package zip.sadan.transcode.machine

import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import zip.sadan.transcode.store.Settings
import zip.sadan.transcode.store.SettingsStore

class MachineService(
    private val registry: MachineRegistry,
    private val settings: SettingsStore,
    private val scope: CoroutineScope,
    private val sshConfig: Path = Path(System.getProperty("user.home"), ".ssh/config"),
    private val runnerFor: (Machine) -> CommandRunner = registry::runner,
) {
    private val sshHosts: List<String> =
        try {
            if (sshConfig.exists()) SshConfigParser.hosts(sshConfig.readText()) else emptyList()
        } catch (e: java.io.IOException) {
            emptyList()
        }

    private fun all(s: Settings): List<Machine> =
        (listOf<Machine>(Machine.Local) + (sshHosts + s.manualHosts).map { Machine.Remote(it) })
            .distinct()

    val allMachines: StateFlow<List<Machine>> =
        settings.settings
            .map(::all)
            .stateIn(scope, SharingStarted.Eagerly, all(settings.settings.value))

    val machines: StateFlow<List<Machine>> =
        settings.settings
            .map { s -> all(s).filter { s.machineSettings(it).enabled } }
            .stateIn(
                scope,
                SharingStarted.Eagerly,
                settings.settings.value.let { s ->
                    all(s).filter { s.machineSettings(it).enabled }
                },
            )

    private val statusState = MutableStateFlow<Map<String, MachineStatus>>(emptyMap())
    val status: StateFlow<Map<String, MachineStatus>> = statusState

    fun connect(machine: Machine) {
        var started = false
        statusState.update { m ->
            if (m[machine.id] == MachineStatus.Connecting) m
            else {
                started = true
                m + (machine.id to MachineStatus.Connecting)
            }
        }
        if (!started) return
        scope.launch {
            val result =
                try {
                    val script =
                        Capabilities.script(settings.settings.value.machineSettings(machine))
                    val r = runnerFor(machine).run(listOf("sh", "-c", script))
                    if (r.ok) MachineStatus.Online(Capabilities.parse(r.stdout))
                    else MachineStatus.Offline(r.stderr.trim().ifEmpty { "exit ${r.exitCode}" })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    MachineStatus.Offline(e.message ?: e.toString())
                }
            statusState.update { it + (machine.id to result) }
        }
    }

    fun capabilities(machine: Machine): Capabilities? =
        (statusState.value[machine.id] as? MachineStatus.Online)?.caps
}
