package zip.sadan.transcode.machine

import zip.sadan.transcode.fs.PosixPath
import zip.sadan.transcode.store.MachineSettings

data class Capabilities(
    val home: String,
    val ffmpeg: Boolean,
    val ffprobe: Boolean,
    val rsync: Boolean,
    val gnuFind: Boolean,
    val encoders: Set<String>,
    /** Online CPUs as `nproc` reports them; null when the machine could not tell. */
    val cpus: Int? = null,
) {
    /** Absolute paths stay; `~` / `~/x` expand to [home]; anything else is relative to [home]. */
    fun resolve(path: String): String = PosixPath.expandHome(path, home).let { if (it.startsWith("/")) it else "$home/$it" }

    companion object {
        fun script(s: MachineSettings): String {
            val ffmpeg = ShellQuote.quote(s.ffmpeg)
            val ffprobe = ShellQuote.quote(s.ffprobe)
            return """
                echo "HOME=${'$'}HOME"
                if command -v $ffmpeg >/dev/null 2>&1; then echo FFMPEG=1; else echo FFMPEG=0; fi
                if command -v $ffprobe >/dev/null 2>&1; then echo FFPROBE=1; else echo FFPROBE=0; fi
                if command -v rsync >/dev/null 2>&1; then echo RSYNC=1; else echo RSYNC=0; fi
                echo "CPUS=${'$'}(nproc 2>/dev/null || getconf _NPROCESSORS_ONLN 2>/dev/null)"
                if find / -maxdepth 0 -printf x >/dev/null 2>&1; then echo GNUFIND=1; else echo GNUFIND=0; fi
                echo ENCODERS
                $ffmpeg -hide_banner -encoders 2>/dev/null </dev/null || true
            """.trimIndent()
        }

        fun parse(output: String): Capabilities {
            val lines = output.lines()
            val marker = lines.indexOf("ENCODERS")
            val head = if (marker >= 0) lines.subList(0, marker) else lines
            val tail = if (marker >= 0) lines.subList(marker + 1, lines.size) else emptyList()
            val kv = head.mapNotNull { l -> l.indexOf('=').takeIf { it > 0 }?.let { l.substring(0, it) to l.substring(it + 1) } }.toMap()
            val home = kv["HOME"]?.trim().orEmpty()
            require(home.isNotEmpty()) { "capability check did not report a HOME directory" }
            return Capabilities(
                home = home,
                ffmpeg = kv["FFMPEG"] == "1",
                ffprobe = kv["FFPROBE"] == "1",
                rsync = kv["RSYNC"] == "1",
                gnuFind = kv["GNUFIND"] == "1",
                encoders = parseEncoders(tail.joinToString("\n")),
                cpus = kv["CPUS"]?.trim()?.toIntOrNull()?.takeIf { it > 0 },
            )
        }

        fun parseEncoders(ffmpegEncodersOutput: String): Set<String> =
            ffmpegEncodersOutput.lineSequence()
                .dropWhile { !it.trim().startsWith("------") }
                .drop(1)
                .mapNotNull { it.trim().split(Regex("\\s+")).getOrNull(1) }
                .toSet()
    }
}
