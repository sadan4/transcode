package zip.sadan.transcode.job.perf

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import zip.sadan.transcode.machine.Machine
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.exists
import kotlin.io.path.readText

private val logger = KotlinLogging.logger {}

/**
 * Learned encode and link speeds, persisted to [file] as exponentially weighted averages (recent
 * samples count most, since speeds drift). Rates of copies still running are kept in memory only
 * and override the stored link rate while they run, so a link that just slowed down is seen before
 * its copy finishes.
 */
class PerfStats(
    private val file: Path,
) : PerfRecorder {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = true
        }
    private val state = MutableStateFlow(load())
    val data: StateFlow<PerfData> = state

    private data class Live(
        val from: String,
        val to: String,
        val bytesPerSec: Double,
    )

    private val live = ConcurrentHashMap<String, Live>()

    /** The stored data plus the rates of running copies. */
    fun estimator(): Estimator =
        Estimator(
            state.value,
            live.values
                .groupBy { it.from to it.to }
                .mapValues { [_, l] -> l.map { it.bytesPerSec }.average() },
        )

    override fun encode(
        machine: Machine,
        preset: String,
        pixelRate: Double?,
        byteRate: Double?,
    ) {
        if (pixelRate.usable() == null && byteRate.usable() == null) return
        update { d ->
            val old = d.encode.firstOrNull { it.machine == machine.id && it.preset == preset }
            val next =
                EncodeSample(
                    machine.id,
                    preset,
                    pixelRate = ewma(old?.pixelRate, pixelRate.usable()),
                    byteRate = ewma(old?.byteRate, byteRate.usable()),
                    samples = (old?.samples ?: 0) + 1,
                )
            d.copy(encode = d.encode.filter { it !== old } + next)
        }
    }

    override fun transfer(
        from: Machine,
        to: Machine,
        bytesPerSec: Double,
    ) {
        val rate = bytesPerSec.usable() ?: return
        update { d ->
            val old = d.links.firstOrNull { it.from == from.id && it.to == to.id }
            val next =
                LinkSample(from.id, to.id, ewma(old?.bytesPerSec, rate)!!, (old?.samples ?: 0) + 1)
            d.copy(links = d.links.filter { it !== old } + next)
        }
    }

    override fun live(
        key: String,
        from: Machine,
        to: Machine,
        bytesPerSec: Double?,
    ) {
        val rate = bytesPerSec.usable()
        if (rate == null) live.remove(key) else live[key] = Live(from.id, to.id, rate)
    }

    override fun outRatio(
        preset: String,
        ratio: Double,
    ) {
        val r = ratio.usable() ?: return
        update { d ->
            val old = d.outRatios.firstOrNull { it.preset == preset }
            val next = RatioSample(preset, ewma(old?.ratio, r)!!, (old?.samples ?: 0) + 1)
            d.copy(outRatios = d.outRatios.filter { it !== old } + next)
        }
    }

    /**
     * Forgets what was learned about [machine] (its encodes and its links either way), or
     * everything when null.
     */
    fun reset(machine: Machine? = null) {
        update { d ->
            if (machine == null) {
                PerfData()
            } else {
                d.copy(
                    encode = d.encode.filter { it.machine != machine.id },
                    links = d.links.filter { it.from != machine.id && it.to != machine.id },
                )
            }
        }
    }

    @Synchronized
    private fun update(transform: (PerfData) -> PerfData) {
        val next = transform(state.value)
        try {
            write(next)
        } catch (e: Exception) {
            logger.warn(e) { "cannot write $file" }
        }
        state.value = next
    }

    private fun load(): PerfData {
        if (!file.exists()) return PerfData()
        return try {
            json.decodeFromString<PerfData>(file.readText())
        } catch (e: Exception) {
            logger.error(e) { "cannot read $file; moving it aside to .bad" }
            try {
                Files.move(
                    file,
                    file.resolveSibling(file.fileName.toString() + ".bad"),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (e2: Exception) {
                logger.warn(e2) { "cannot move $file aside" }
            }
            PerfData()
        }
    }

    private fun write(d: PerfData) {
        val dir = file.toAbsolutePath().parent
        Files.createDirectories(dir)
        val tmp = Files.createTempFile(dir, file.fileName.toString(), ".tmp")
        try {
            Files.writeString(tmp, json.encodeToString(PerfData.serializer(), d))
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

    companion object {
        /** Weight of the newest sample. */
        const val ALPHA = 0.3

        internal fun ewma(
            old: Double?,
            sample: Double?,
        ): Double? =
            when {
                sample == null -> old
                old == null -> sample
                else -> old + ALPHA * (sample - old)
            }

        private fun Double?.usable(): Double? = this?.takeIf { it.isFinite() && it > 0.0 }
    }
}
