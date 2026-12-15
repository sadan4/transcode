package zip.sadan.transcode.review

import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.MachineRegistry
import zip.sadan.transcode.store.SettingsStore

/** RMS and peak level of one audio track per [AudioLevels.WINDOW_SEC] window, in dBFS. */
class TrackLevels(
    val rms: FloatArray,
    val peak: FloatArray,
) {
    val size: Int
        get() = rms.size

    val durationSec: Double
        get() = size * AudioLevels.WINDOW_SEC
}

/** Levels of every audio track of one file, in stream order (a:0, a:1, ...). */
class LevelSeries(
    val tracks: List<TrackLevels>,
)

object AudioLevels {
    const val WINDOW_SEC = 0.5

    /** Digital silence (-inf) and anything quieter is clamped to this. */
    const val FLOOR_DB = -90f

    private const val RATE = 48_000
    private const val ERROR_LINES = 5

    /**
     * Per track: downmix to mono (so a 7.1 original and a stereo output compare), cut into
     * [WINDOW_SEC] windows, measure them and log the levels from a filter named `ametadata@t<i>`.
     * Each track goes to its own output stream so a shorter track does not cut the others short.
     */
    fun filterGraph(tracks: Int): String =
        (0 until tracks).joinToString(";") { i ->
            "[0:a:$i]aformat=sample_fmts=fltp:sample_rates=$RATE:channel_layouts=mono," +
                "asetnsamples=n=${(RATE * WINDOW_SEC).toInt()}:p=0," +
                "astats=metadata=1:reset=1:measure_overall=RMS_level+Peak_level:measure_perchannel=none," +
                "ametadata@t$i=print[o$i]"
        }

    fun argv(
        ffmpeg: String,
        path: String,
        tracks: Int,
    ): List<String> {
        require(tracks > 0) { "no audio tracks" }
        return buildList {
            addAll(
                listOf(
                    ffmpeg,
                    "-hide_banner",
                    "-nostdin",
                    "-nostats",
                    "-loglevel",
                    "level+info",
                    "-i",
                    path,
                    "-filter_complex",
                    filterGraph(tracks),
                ),
            )
            repeat(tracks) { addAll(listOf("-map", "[o$it]")) }
            addAll(listOf("-f", "null", "-"))
        }
    }

    private val METADATA_LINE = Regex("""^\[ametadata@t(\d+) @ [^\]]*] (?:\[\w+] )?(.*)$""")
    private val PTS_TIME = Regex("""pts_time:(\S+)""")
    private const val RMS_KEY = "lavfi.astats.Overall.RMS_level="
    private const val PEAK_KEY = "lavfi.astats.Overall.Peak_level="

    /** Collects ffmpeg's stderr, as [argv] makes it log, into per-track levels. */
    class Parser(
        tracks: Int,
    ) {
        private val rms = List(tracks) { ArrayList<Float>() }
        private val peak = List(tracks) { ArrayList<Float>() }
        private val errors = ArrayDeque<String>()

        /** Seconds of audio measured so far, on the furthest track. */
        var progressSec = 0.0
            private set

        /** The last error lines ffmpeg logged. */
        val errorText: String
            get() = errors.joinToString("; ")

        fun accept(line: String) {
            val m = METADATA_LINE.find(line)
            if (m == null) {
                val err = line.removePrefix("[error] ").removePrefix("[fatal] ")
                if (err != line) {
                    errors.addLast(err.trim())
                    if (errors.size > ERROR_LINES) errors.removeFirst()
                }
                return
            }
            val track = m.groupValues[1].toInt()
            if (track !in rms.indices) return
            val body = m.groupValues[2]
            when {
                body.startsWith("frame:") -> {
                    rms[track] += FLOOR_DB
                    peak[track] += FLOOR_DB
                    PTS_TIME
                        .find(body)
                        ?.groupValues
                        ?.get(1)
                        ?.toDoubleOrNull()
                        ?.let { progressSec = maxOf(progressSec, it + WINDOW_SEC) }
                }

                body.startsWith(RMS_KEY) -> {
                    setLast(rms[track], body.substring(RMS_KEY.length))
                }

                body.startsWith(PEAK_KEY) -> {
                    setLast(peak[track], body.substring(PEAK_KEY.length))
                }
            }
        }

        fun result(): LevelSeries = LevelSeries(rms.indices.map { TrackLevels(rms[it].toFloatArray(), peak[it].toFloatArray()) })

        private fun setLast(
            list: ArrayList<Float>,
            value: String,
        ) {
            if (list.isEmpty()) return
            // "-inf" and "nan" do not parse: both mean silence here.
            list[list.lastIndex] = value
                .trim()
                .toFloatOrNull()
                ?.takeIf { !it.isNaN() }
                ?.coerceAtLeast(FLOOR_DB) ?: FLOOR_DB
        }
    }
}

/** Runs [AudioLevels.argv] with ffmpeg on the machine that holds the file. */
class AudioLevelAnalyzer(
    private val registry: MachineRegistry,
    private val settings: SettingsStore,
) {
    /**
     * Measures the first [tracks] audio tracks of [location]; [onProgress] gets 0..1 when
     * [durationSec] is known. Cancelling kills ffmpeg.
     */
    suspend fun levels(
        location: Location,
        tracks: Int,
        durationSec: Double?,
        onProgress: (Double) -> Unit = {},
    ): LevelSeries {
        if (tracks == 0) return LevelSeries(emptyList())
        val bin =
            settings.settings.value
                .machineSettings(location.machine)
                .ffmpeg
        val cmd = registry.commands(location.machine).exec(AudioLevels.argv(bin, location.path, tracks))
        val parser = AudioLevels.Parser(tracks)
        var reported = -1.0
        val process = registry.runner(location.machine).start(cmd)
        process.closeStdin()
        val code =
            process.await(onStdout = {}) { line ->
                parser.accept(line)
                val total = durationSec?.takeIf { it > 0 && it.isFinite() } ?: return@await
                val p = (parser.progressSec / total).coerceIn(0.0, 1.0)
                if (p - reported >= PROGRESS_STEP) {
                    reported = p
                    onProgress(p)
                }
            }
        if (code != 0) {
            throw ReviewException(
                "audio analysis of ${location.machine.id}:${location.path} failed: " +
                    parser.errorText.ifEmpty { "exit $code" },
            )
        }
        return parser.result()
    }

    private companion object {
        const val PROGRESS_STEP = 0.005
    }
}
