package zip.sadan.transcode.job.perf

import zip.sadan.transcode.job.Job
import zip.sadan.transcode.machine.Machine

/**
 * Time estimates from learned rates. What hasn't been measured is guessed optimistically, so the
 * balancer tries it and learns: an unmeasured machine encodes as fast as the fastest one measured
 * for that preset, and an unmeasured link runs at [DEFAULT_LINK].
 */
class Estimator(
    private val data: PerfData,
    private val liveLinks: Map<Pair<String, String>, Double> = emptyMap(),
) {
    fun encodeSec(
        work: Work,
        machine: Machine,
        preset: String,
    ): Double {
        val forPreset = data.encode.filter { it.preset == preset }
        val mine = forPreset.firstOrNull { it.machine == machine.id }
        val ps = work.pixelSeconds
        if (ps != null) {
            val rate =
                mine?.pixelRate
                    ?: forPreset.mapNotNull { it.pixelRate }.maxOrNull()
                    ?: DEFAULT_PIXEL_RATE
            return ps / rate
        }
        val rate =
            mine?.byteRate ?: forPreset.mapNotNull { it.byteRate }.maxOrNull() ?: DEFAULT_BYTE_RATE
        return work.bytes / rate
    }

    /**
     * Copy time; a remote-to-remote copy without its own measurement goes through Local (as
     * [zip.sadan.transcode.job.Transfer] does).
     */
    fun transferSec(
        bytes: Double,
        from: Machine,
        to: Machine,
    ): Double {
        if (from == to || bytes <= 0) return 0.0
        link(from, to)?.let {
            return bytes / it
        }
        if (from is Machine.Remote && to is Machine.Remote) {
            return bytes / (link(from, Machine.Local) ?: DEFAULT_LINK) +
                bytes / (link(Machine.Local, to) ?: DEFAULT_LINK)
        }
        return bytes / DEFAULT_LINK
    }

    /** Time to copy [job]'s encode from [worker] back to its source. */
    fun copyOutSec(
        job: Job,
        worker: Machine,
    ): Double = transferSec(job.inputSize * outRatio(job.preset.name), worker, job.source.machine)

    fun outRatio(preset: String): Double = data.outRatios.firstOrNull { it.preset == preset }?.ratio ?: DEFAULT_OUT_RATIO

    private fun link(
        from: Machine,
        to: Machine,
    ): Double? =
        liveLinks[from.id to to.id]
            ?: data.links.firstOrNull { it.from == from.id && it.to == to.id }?.bytesPerSec

    companion object {
        /** 1080p at realtime. */
        const val DEFAULT_PIXEL_RATE = 1920.0 * 1080.0
        const val DEFAULT_BYTE_RATE = 1_000_000.0
        const val DEFAULT_LINK = 100_000_000.0
        const val DEFAULT_OUT_RATIO = 0.5
    }
}
