package zip.sadan.transcode.probe

import io.github.oshai.kotlinlogging.KotlinLogging
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.MachineRegistry
import zip.sadan.transcode.store.SettingsStore
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException

private val logger = KotlinLogging.logger {}

class Ffprobe(
    private val registry: MachineRegistry,
    private val settings: SettingsStore,
) {
    private data class Key(
        val machineId: String,
        val path: String,
        val size: Long,
        val mtime: Long,
    )

    private val cache = ConcurrentHashMap<Key, ProbeResult>()

    suspend fun probe(
        location: Location,
        sizeHint: Long? = null,
        mtimeHint: Long? = null,
    ): Result<ProbeResult> {
        val key =
            if (sizeHint != null && mtimeHint != null) {
                Key(location.machine.id, location.path, sizeHint, mtimeHint)
            } else {
                null
            }
        key
            ?.let { cache[it] }
            ?.let {
                return Result.success(it)
            }
        val bin =
            settings.settings.value
                .machineSettings(location.machine)
                .ffprobe
        val argv =
            listOf(
                bin,
                "-v",
                "error",
                "-print_format",
                "json",
                "-show_format",
                "-show_streams",
                "-show_chapters",
                location.path,
            )
        return try {
            val res =
                registry
                    .runner(location.machine)
                    .run(registry.commands(location.machine).exec(argv))
            if (!res.ok) {
                logger.debug {
                    "ffprobe of ${location.machine.id}:${location.path} failed: exit ${res.exitCode}"
                }
                Result.failure(
                    RuntimeException(res.stderr.trim().ifEmpty { "exit ${res.exitCode}" }),
                )
            } else {
                val parsed = ProbeParser.parse(res.stdout)
                key?.let { cache[it] = parsed }
                Result.success(parsed)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "ffprobe of ${location.machine.id}:${location.path} failed" }
            Result.failure(e)
        }
    }
}
