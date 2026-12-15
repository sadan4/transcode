package zip.sadan.transcode.machine

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import zip.sadan.transcode.store.MachineSettings
import zip.sadan.transcode.store.OsOverride
import zip.sadan.transcode.store.Settings
import zip.sadan.transcode.store.SettingsStore
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.io.path.readText

private val logger = KotlinLogging.logger {}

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
            logger.warn(e) { "cannot read $sshConfig" }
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

    init {
        // Commands are needed before the first check after a start (cleanup of interrupted jobs,
        // re-attaching encodes): use the override, else the OS the last check found.
        for (ms in settings.settings.value.machines) {
            val os =
                when (ms.os) {
                    OsOverride.Posix -> RemoteOs.Posix
                    OsOverride.Windows -> RemoteOs.Windows
                    OsOverride.Auto -> ms.detectedOs
                }
            if (os != null) registry.setOs(ms.machine, os)
        }
    }

    fun connect(machine: Machine) {
        var started = false
        statusState.update { m ->
            if (m[machine.id] == MachineStatus.Connecting) {
                m
            } else {
                started = true
                m + (machine.id to MachineStatus.Connecting)
            }
        }
        if (!started) return
        scope.launch {
            val result =
                try {
                    detect(machine, settings.settings.value.machineSettings(machine))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.warn(e) { "${machine.id}: connect failed" }
                    MachineStatus.Offline(e.message ?: e.toString())
                }
            statusState.update { it + (machine.id to result) }
        }
    }

    private fun rememberOs(
        machine: Machine,
        os: RemoteOs,
    ) {
        settings.update { s ->
            val next = s.machineSettings(machine).copy(detectedOs = os)
            s.copy(
                machines =
                    if (s.machines.any { it.machine == machine }) {
                        s.machines.map { if (it.machine == machine) next else it }
                    } else {
                        s.machines + next
                    },
            )
        }
    }

    private class Probe(
        val status: MachineStatus,
        val exitCode: Int?,
    )

    private suspend fun probe(
        machine: Machine,
        cmd: Cmd,
    ): Probe {
        val r = runnerFor(machine).run(cmd)
        return Probe(
            if (r.ok) {
                MachineStatus.Online(Capabilities.parse(r.stdout))
            } else {
                MachineStatus.Offline(r.stderr.trim().ifEmpty { "exit ${r.exitCode}" })
            },
            r.exitCode,
        )
    }

    private suspend fun probeWindows(
        machine: Machine,
        ms: MachineSettings,
    ): MachineStatus {
        val st = probe(machine, WindowsCommands.capabilityProbe(ms)).status
        return if (st is MachineStatus.Online && st.caps.os != RemoteOs.Windows) {
            MachineStatus.Offline("the PowerShell capability check did not report Windows")
        } else {
            st
        }
    }

    /**
     * Runs the capability check for [machine]'s OS: the POSIX one first unless [ms] says Windows.
     * On Auto, a remote whose POSIX check fails (other than ssh itself failing, exit 255), or is
     * answered by a Windows port of sh (Git for Windows, MSYS2, Cygwin), gets the PowerShell check
     * too. The local machine is always POSIX. Records the OS found in the registry.
     */
    private suspend fun detect(
        machine: Machine,
        ms: MachineSettings,
    ): MachineStatus {
        val remote = machine is Machine.Remote
        val status =
            if (remote && ms.os == OsOverride.Windows) {
                probeWindows(machine, ms)
            } else {
                val posix = probe(machine, PosixCommands.capabilityProbe(ms))
                val st = posix.status
                when {
                    !remote || ms.os == OsOverride.Posix -> {
                        st
                    }

                    st is MachineStatus.Online -> {
                        when {
                            WINDOWS_SH.containsMatchIn(st.caps.uname.orEmpty()) -> {
                                probeWindows(machine, ms)
                            }

                            // No UNAME line: the script was cut short, as `cmd.exe` does when it
                            // hands a multi-line script to Git's sh.exe. Every real POSIX machine
                            // reports one, but keep the answer if PowerShell is not there either.
                            st.caps.uname == null -> {
                                probeWindows(machine, ms).takeIf { it is MachineStatus.Online }
                                    ?: st
                            }

                            else -> {
                                st
                            }
                        }
                    }

                    posix.exitCode == SSH_FAILURE -> {
                        st
                    }

                    else -> {
                        when (val w = probeWindows(machine, ms)) {
                            is MachineStatus.Online -> {
                                w
                            }

                            else -> {
                                MachineStatus.Offline(
                                    "${(st as MachineStatus.Offline).error}; " +
                                        "PowerShell: ${(w as MachineStatus.Offline).error}",
                                )
                            }
                        }
                    }
                }
            }
        if (status is MachineStatus.Online) {
            val os = status.caps.os
            registry.setOs(machine, os)
            if (machine is Machine.Remote && ms.detectedOs != os) rememberOs(machine, os)
        }
        return status
    }

    fun capabilities(machine: Machine): Capabilities? = (statusState.value[machine.id] as? MachineStatus.Online)?.caps

    private companion object {
        const val SSH_FAILURE = 255
        val WINDOWS_SH = Regex("^(MINGW|MSYS|CYGWIN)", RegexOption.IGNORE_CASE)
    }
}
