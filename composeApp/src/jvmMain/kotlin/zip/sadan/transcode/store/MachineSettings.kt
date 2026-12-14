package zip.sadan.transcode.store

import kotlinx.serialization.Serializable
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.RemoteOs

@Serializable
data class MachineSettings(
    val machine: Machine,
    val enabled: Boolean = true,
    /** Encodes running at once on this worker. */
    val maxConcurrent: Int = 1,
    /** Copies to and from this worker running at once (stage-ins and stage-outs together). */
    val maxTransfers: Int = 1,
    val tempDir: String = ".cache/transcode",
    val ffmpeg: String = "ffmpeg",
    val ffprobe: String = "ffprobe",
    /** May the Auto worker use this machine. */
    val autoPool: Boolean = true,
    /** Which shell family the machine speaks; Auto finds out at the capability check. */
    val os: OsOverride = OsOverride.Auto,
    /**
     * The OS the last capability check found; used for commands after a restart until the machine
     * is checked again.
     */
    val detectedOs: RemoteOs? = null,
)
