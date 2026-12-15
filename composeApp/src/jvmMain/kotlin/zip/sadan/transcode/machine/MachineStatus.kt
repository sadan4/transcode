package zip.sadan.transcode.machine

sealed interface MachineStatus {
    data object Unknown : MachineStatus

    data object Connecting : MachineStatus

    data class Online(
        val caps: Capabilities,
    ) : MachineStatus

    data class Offline(
        val error: String,
    ) : MachineStatus
}
