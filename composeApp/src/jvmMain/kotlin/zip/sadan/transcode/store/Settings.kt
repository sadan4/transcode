package zip.sadan.transcode.store

import kotlinx.serialization.Serializable
import zip.sadan.transcode.Preset
import zip.sadan.transcode.job.QueueGroup
import zip.sadan.transcode.machine.Machine

@Serializable
data class Settings(
    val machines: List<MachineSettings> = listOf(MachineSettings(Machine.Local)),
    val manualHosts: List<String> = emptyList(),
    /** Worker the transcode dialog preselects; null preselects the source machine. */
    val defaultWorker: Machine? = null,
    /** The transcode dialog preselects Auto (overrides [defaultWorker]). */
    val defaultAuto: Boolean = false,
    /** Machine whose tab is selected at startup; null selects Local. */
    val startupMachine: Machine? = null,
    val presets: List<Preset> = listOf(Preset.DEFAULT),
    val videoExtensions: List<String> =
        listOf("mkv", "mp4", "m4v", "avi", "mov", "webm", "ts", "m2ts", "wmv", "flv"),
    val autoAccept: Boolean = false,
    /** Drops a job from the queue once its original is replaced. */
    val removeReplaced: Boolean = false,
    /**
     * Verification also measures and compares the audio levels of every track (decodes the
     * original and the output in full).
     */
    val verifyAudio: Boolean = false,
    /** Order of the queue screen's groups; see [QueueGroup.normalize] for lists missing a group. */
    val queueOrder: List<QueueGroup> = QueueGroup.DEFAULT_ORDER,
    /** Shows a tray icon; minimizing hides the window to it. */
    val minimizeToTray: Boolean = false,
) {
    fun machineSettings(m: Machine): MachineSettings = machines.firstOrNull { it.machine == m } ?: MachineSettings(m)
}
