package zip.sadan.transcode.ui

import zip.sadan.transcode.probe.ProbeFormat
import zip.sadan.transcode.probe.ProbeResult
import zip.sadan.transcode.probe.ProbeStream
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import kotlin.math.roundToInt

/** One labelled line in the info panel. */
data class Field(
    val label: String,
    val value: String,
)

/** Readable descriptions of an ffprobe result, kept free of Compose so they can be tested. */
object ProbeDetails {
    fun overview(p: ProbeResult): List<Field> {
        val f = p.format
        return listOfNotNull(
            field("Container", containerName(f)),
            field(
                "Duration",
                f.durationSec?.takeIf { it.isFinite() && it > 0 }?.let(::formatDuration),
            ),
            field("Size", f.sizeBytes?.takeIf { it > 0 }?.let(::formatBytes)),
            field("Bitrate", f.bitRate?.toLongOrNull()?.let(::formatBitrate)),
            field(
                "Chapters",
                p.chapters.size
                    .takeIf { it > 0 }
                    ?.toString(),
            ),
            field(
                "Title",
                f.tags.entries
                    .firstOrNull { it.key.equals("title", ignoreCase = true) }
                    ?.value
                    ?.takeIf { it.isNotBlank() },
            ),
        )
    }

    /** "Matroska / WebM" rather than "matroska,webm" when ffprobe gives the long name. */
    fun containerName(f: ProbeFormat): String? = f.formatLongName ?: f.formatName

    fun streamCounts(streams: List<ProbeStream>): String? {
        if (streams.isEmpty()) return null
        return streams
            .groupingBy { kindOf(it) }
            .eachCount()
            .entries
            .sortedBy { it.key.ordinal }
            .joinToString(" · ") { [kind, n] -> "$n ${kind.noun}" }
    }

    enum class Kind(
        val heading: String,
        val noun: String,
    ) {
        Video("Video", "video"),
        Audio("Audio", "audio"),
        Subtitle("Subtitles", "subtitle"),
        Attachment("Attachments", "attachment"),
        Other("Other", "other"),
    }

    /** Cover art is stored as a video stream but is not something anyone watches. */
    fun kindOf(s: ProbeStream): Kind =
        when (s.codecType) {
            "video" -> if (s.disposition["attached_pic"] == 1) Kind.Attachment else Kind.Video
            "audio" -> Kind.Audio
            "subtitle" -> Kind.Subtitle
            "attachment" -> Kind.Attachment
            else -> Kind.Other
        }

    /** "H.264 · High · L4.1" */
    fun headline(s: ProbeStream): String {
        val profile = s.profile?.takeIf { it.isNotBlank() && it != "unknown" }
        return listOfNotNull(codecName(s), profile, level(s)).joinToString(" · ")
    }

    fun codecName(s: ProbeStream): String {
        val name = s.codecName ?: return s.codecLongName ?: "Unknown codec"
        return codecNames[name] ?: s.codecLongName ?: name.uppercase(Locale.ROOT)
    }

    private fun level(s: ProbeStream): String? {
        val l = s.level?.takeIf { it > 0 } ?: return null
        val v =
            when (s.codecName) {
                "h264" -> l / 10.0
                "hevc" -> l / 30.0
                else -> return null
            }
        return "L" +
            BigDecimal(v).setScale(1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
    }

    /** Flags worth calling out next to the stream name. */
    fun flags(s: ProbeStream): List<String> =
        buildList {
            val d = s.disposition
            if (d["default"] == 1) add("Default")
            if (d["forced"] == 1) add("Forced")
            if (d["hearing_impaired"] == 1) add("SDH")
            if (d["visual_impaired"] == 1) add("Audio description")
            if (d["comment"] == 1) add("Commentary")
            if (d["attached_pic"] == 1) add("Cover art")
        }

    /** [file] supplies the fallback duration and total size used for the track's size. */
    fun fields(
        s: ProbeStream,
        file: ProbeFormat = ProbeFormat(),
    ): List<Field> =
        when (kindOf(s)) {
            Kind.Video -> videoFields(s, file)
            Kind.Audio -> audioFields(s, file)
            Kind.Subtitle -> subtitleFields(s)
            Kind.Attachment -> attachmentFields(s)
            Kind.Other -> listOfNotNull(field("Language", language(s)), field("Title", s.title))
        }

    private fun videoFields(
        s: ProbeStream,
        file: ProbeFormat,
    ): List<Field> =
        listOfNotNull(
            field(
                "Resolution",
                if (s.width != null && s.height != null) "${s.width} × ${s.height}" else null,
            ),
            field("Aspect", aspect(s)),
            field("Frame rate", s.fps?.let { "${formatFps(it)} fps" }),
            field("Scan", scan(s.fieldOrder)),
            field("Pixels", pixels(s)),
            field("Color", color(s)),
            field("Range", dynamicRange(s)),
            field("Bitrate", bitrate(s)),
            field("Size", size(s, file)),
            field("Language", language(s)),
            field("Title", s.title),
        )

    private fun audioFields(
        s: ProbeStream,
        file: ProbeFormat,
    ): List<Field> =
        listOfNotNull(
            field("Channels", channels(s)),
            field(
                "Sample rate",
                s.sampleRate
                    ?.toIntOrNull()
                    ?.takeIf { it > 0 }
                    ?.let(::formatSampleRate),
            ),
            field(
                "Bit depth",
                s.bitsPerRawSample
                    ?.toIntOrNull()
                    ?.takeIf { it > 0 }
                    ?.let { "$it-bit" },
            ),
            field("Bitrate", bitrate(s)),
            field("Size", size(s, file)),
            field("Language", language(s)),
            field("Title", s.title),
        )

    private fun subtitleFields(s: ProbeStream): List<Field> =
        listOfNotNull(
            field(
                "Type",
                if (s.codecName in bitmapSubtitles) {
                    "Bitmap (needs OCR to convert to text)"
                } else {
                    "Text"
                },
            ),
            field("Language", language(s)),
            field("Title", s.title),
        )

    private fun attachmentFields(s: ProbeStream): List<Field> =
        listOfNotNull(
            field("File", s.tag("filename")),
            field("Type", s.tag("mimetype")),
            field(
                "Size",
                if (s.width != null && s.height != null) "${s.width} × ${s.height}" else null,
            ),
            field("Title", s.title),
        )

    /** "16:9", plus the pixel shape when pixels are not square. */
    private fun aspect(s: ProbeStream): String? {
        val dar = s.displayAspectRatio?.takeIf { it != "0:1" && it != "N/A" } ?: return null
        val sar = s.sampleAspectRatio?.takeIf { it != "0:1" && it != "1:1" && it != "N/A" }
        return if (sar == null) dar else "$dar (anamorphic, SAR $sar)"
    }

    private fun scan(fieldOrder: String?): String? =
        when (fieldOrder) {
            null,
            "unknown",
            -> null

            "progressive" -> "Progressive"

            "tt",
            "tb",
            -> "Interlaced, top field first"

            "bb",
            "bt",
            -> "Interlaced, bottom field first"

            else -> "Interlaced ($fieldOrder)"
        }

    /** "yuv420p10le · 10-bit 4:2:0" */
    private fun pixels(s: ProbeStream): String? {
        val fmt = s.pixFmt ?: return null
        val depth = bitDepth(s)?.let { "$it-bit" }
        val chroma =
            chromaRegex
                .find(fmt)
                ?.groupValues
                ?.get(1)
                ?.let { "${it[0]}:${it[1]}:${it[2]}" }
        val desc = listOfNotNull(depth, chroma).joinToString(" ")
        return if (desc.isEmpty()) fmt else "$fmt · $desc"
    }

    fun bitDepth(s: ProbeStream): Int? {
        s.bitsPerRawSample
            ?.toIntOrNull()
            ?.takeIf { it > 0 }
            ?.let {
                return it
            }
        val fmt = s.pixFmt ?: return null
        depthRegex.find(fmt)?.let {
            return it.groupValues[1].toInt()
        }
        return if (chromaRegex.containsMatchIn(fmt) || fmt.startsWith("nv12")) 8 else null
    }

    private fun color(s: ProbeStream): String? {
        val space =
            (s.colorPrimaries ?: s.colorSpace)
                ?.takeIf { it != "unknown" }
                ?.let { colorNames[it] ?: it }
        val range =
            when (s.colorRange) {
                "tv" -> "limited range"
                "pc" -> "full range"
                else -> null
            }
        return listOfNotNull(space, range).joinToString(", ").ifEmpty { null }
    }

    fun dynamicRange(s: ProbeStream): String? {
        val dovi = s.sideData.any { it.type?.contains("DOVI", ignoreCase = true) == true }
        val base =
            when (s.colorTransfer) {
                "smpte2084" -> "HDR10 (PQ)"

                "arib-std-b67" -> "HLG"

                null,
                "unknown",
                -> null

                else -> "SDR"
            }
        return when {
            dovi && base != null && base != "SDR" -> "Dolby Vision, $base"
            dovi -> "Dolby Vision"
            else -> base
        }
    }

    /** "5.1(side) · 6 channels" */
    private fun channels(s: ProbeStream): String? {
        val n = s.channels?.takeIf { it > 0 }
        val count = n?.let { if (it == 1) "1 channel" else "$it channels" }
        val layout = s.channelLayout?.takeIf { it.isNotBlank() && it != "unknown" }
        return listOfNotNull(layout, count).joinToString(" · ").ifEmpty { null }
    }

    /** Matroska muxers put the rate in a `BPS` statistics tag instead of `bit_rate`. */
    private fun bitrate(s: ProbeStream): String? = bitsPerSecond(s)?.let(::formatBitrate)

    private fun bitsPerSecond(s: ProbeStream): Long? =
        (
            s.bitRate?.toLongOrNull()
                ?: s.tag("BPS")?.toLongOrNull()
                ?: s.tag("BPS-eng")?.toLongOrNull()
        )?.takeIf { it > 0 }

    /**
     * "1.2 GiB · 84% of file". Exact when the muxer wrote Matroska's `NUMBER_OF_BYTES` statistics
     * tag, otherwise estimated (marked "≈") from bitrate × duration.
     */
    private fun size(
        s: ProbeStream,
        file: ProbeFormat,
    ): String? {
        val exact =
            (s.tag("NUMBER_OF_BYTES") ?: s.tag("NUMBER_OF_BYTES-eng"))?.toLongOrNull()?.takeIf {
                it > 0
            }
        val bytes =
            exact
                ?: run {
                    val bps = bitsPerSecond(s) ?: return null
                    val seconds =
                        streamSeconds(s)
                            ?: file.durationSec?.takeIf { it.isFinite() && it > 0 }
                            ?: return null
                    (bps * seconds / 8).toLong().takeIf { it > 0 } ?: return null
                }
        val amount = (if (exact == null) "≈ " else "") + formatBytes(bytes)
        val total = file.sizeBytes?.takeIf { it > 0 } ?: return amount
        val pct = bytes * 100.0 / total
        val share = if (pct < 1) "<1%" else "${pct.roundToInt()}%"
        return "$amount · $share of file"
    }

    /** ffprobe's `duration`, or Matroska's `DURATION` tag ("00:42:10.123000000"). */
    private fun streamSeconds(s: ProbeStream): Double? {
        s.duration
            ?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it > 0 }
            ?.let {
                return it
            }
        val tag = s.tag("DURATION") ?: s.tag("DURATION-eng") ?: return null
        val parts = tag.split(':')
        if (parts.size != 3) return null
        val h = parts[0].toLongOrNull() ?: return null
        val m = parts[1].toLongOrNull() ?: return null
        val sec = parts[2].toDoubleOrNull() ?: return null
        return (h * 3600 + m * 60 + sec).takeIf { it > 0 }
    }

    /** "English (eng)", or the bare code when Java does not know it. */
    fun language(s: ProbeStream): String? {
        val code = s.language?.takeIf { it != "und" } ?: return null
        val name = Locale.of(code).getDisplayLanguage(Locale.ENGLISH)
        return if (name.isBlank() || name.equals(code, ignoreCase = true)) code else "$name ($code)"
    }

    /**
     * "Remove audio: Japanese (jpn), track 3" for the audio tracks at [indices] (`a:N`); each named
     * by language, else title, else its 1-based position among the audio tracks.
     */
    fun removeAudioName(
        p: ProbeResult,
        indices: List<Int>,
    ): String {
        val audio = p.streams.filter { it.codecType == "audio" }
        return "Remove audio: " +
            indices.sorted().joinToString(", ") { i ->
                audio.getOrNull(i)?.let { s -> language(s) ?: s.title?.takeIf { it.isNotBlank() } }
                    ?: "track ${i + 1}"
            }
    }

    private fun field(
        label: String,
        value: String?,
    ): Field? = value?.takeIf { it.isNotBlank() }?.let { Field(label, it) }

    private fun formatFps(v: Double): String = BigDecimal(v).setScale(3, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()

    private val chromaRegex = Regex("""(4[24][024])""")
    private val depthRegex = Regex("""p(9|1[0246])(le|be)?$""")

    private val bitmapSubtitles = setOf("hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle", "xsub")

    private val colorNames =
        mapOf(
            "bt709" to "BT.709",
            "bt2020" to "BT.2020",
            "bt2020nc" to "BT.2020",
            "bt2020c" to "BT.2020",
            "smpte170m" to "BT.601 (NTSC)",
            "bt470bg" to "BT.601 (PAL)",
            "smpte432" to "Display P3",
        )

    private val codecNames =
        mapOf(
            "h264" to "H.264",
            "hevc" to "HEVC",
            "av1" to "AV1",
            "vp9" to "VP9",
            "vp8" to "VP8",
            "mpeg2video" to "MPEG-2",
            "mpeg4" to "MPEG-4 Part 2",
            "vc1" to "VC-1",
            "prores" to "ProRes",
            "mjpeg" to "JPEG",
            "png" to "PNG",
            "aac" to "AAC",
            "ac3" to "Dolby Digital (AC-3)",
            "eac3" to "Dolby Digital Plus (E-AC-3)",
            "truehd" to "Dolby TrueHD",
            "dts" to "DTS",
            "flac" to "FLAC",
            "opus" to "Opus",
            "vorbis" to "Vorbis",
            "mp3" to "MP3",
            "mp2" to "MP2",
            "alac" to "ALAC",
            "pcm_s16le" to "PCM 16-bit",
            "pcm_s24le" to "PCM 24-bit",
            "pcm_s32le" to "PCM 32-bit",
            "subrip" to "SubRip (SRT)",
            "ass" to "ASS/SSA",
            "ssa" to "ASS/SSA",
            "webvtt" to "WebVTT",
            "mov_text" to "MP4 timed text",
            "hdmv_pgs_subtitle" to "PGS",
            "dvd_subtitle" to "VobSub",
            "dvb_subtitle" to "DVB subtitles",
            "ttf" to "TrueType font",
            "otf" to "OpenType font",
        )
}

/** "348 kb/s" below a megabit, "8.4 Mb/s" above. */
fun formatBitrate(bps: Long): String =
    if (bps < 1_000_000) {
        "${bps / 1000} kb/s"
    } else {
        String.format(Locale.ROOT, "%.1f Mb/s", bps / 1_000_000.0)
    }

/** "48 kHz", "44.1 kHz" */
fun formatSampleRate(hz: Int): String =
    BigDecimal(hz / 1000.0).setScale(1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() +
        " kHz"
