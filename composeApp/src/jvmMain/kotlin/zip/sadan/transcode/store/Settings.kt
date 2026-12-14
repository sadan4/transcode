package zip.sadan.transcode.store

import io.github.oshai.kotlinlogging.KotlinLogging
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import zip.sadan.transcode.Preset
import zip.sadan.transcode.job.QueueGroup
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.RemoteOs

private val logger = KotlinLogging.logger {}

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

@Serializable
enum class OsOverride {
    Auto,
    Posix,
    Windows,
}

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
    /** Order of the queue screen's groups; see [QueueGroup.normalize] for lists missing a group. */
    val queueOrder: List<QueueGroup> = QueueGroup.DEFAULT_ORDER,
) {
    fun machineSettings(m: Machine): MachineSettings =
        machines.firstOrNull { it.machine == m } ?: MachineSettings(m)
}

class SettingsStore(private val file: Path) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }
    private val state = MutableStateFlow(load())

    val settings: StateFlow<Settings> = state

    @Synchronized
    fun update(transform: (Settings) -> Settings) {
        val next = transform(state.value)
        write(next)
        state.value = next
    }

    private fun load(): Settings {
        if (!file.exists()) return Settings()
        return try {
            json.decodeFromString<Settings>(file.readText())
        } catch (e: Exception) {
            val bad = file.resolveSibling(file.fileName.toString() + ".bad")
            logger.error(e) { "cannot read $file; moving it to $bad and using defaults" }
            Files.move(file, bad, StandardCopyOption.REPLACE_EXISTING)
            Settings()
        }
    }

    private fun write(s: Settings) {
        val dir = file.toAbsolutePath().parent
        Files.createDirectories(dir)
        val tmp = Files.createTempFile(dir, file.fileName.toString(), ".tmp")
        try {
            Files.writeString(tmp, json.encodeToString(Settings.serializer(), s))
            Files.move(
                tmp,
                file,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            Files.deleteIfExists(tmp)
        }
    }
}
