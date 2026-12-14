package zip.sadan.transcode.preset

import zip.sadan.transcode.Preset
import zip.sadan.transcode.probe.ProbeResult

enum class Severity {
    INFO,
    WARN,
}

data class Note(val severity: Severity, val text: String)

data class CodecInfo(val summary: String, val pros: List<String>, val cons: List<String>)

data class VideoFact(val codec: String, val tenBit: Boolean, val hdr: Boolean)

data class AudioFact(val codec: String, val profile: String?, val channels: Int?)

/** What the guide needs to know about the source files, merged over every probed file. */
data class SourceFacts(
    val video: Set<VideoFact>,
    val audio: Set<AudioFact>,
    val subtitles: Set<String>,
) {
    companion object {
        private val HDR_TRANSFERS = setOf("smpte2084", "arib-std-b67")
        private val DEEP_PIX = Regex("""(p010|p012|p016|10|12)(le|be)?$""")

        fun from(probes: List<ProbeResult>): SourceFacts {
            val streams = probes.flatMap { it.streams }
            return SourceFacts(
                video =
                    streams
                        .filter {
                            it.codecType == "video" &&
                                it.disposition["attached_pic"] != 1 &&
                                it.codecName != null
                        }
                        .map { s ->
                            val tenBit =
                                s.pixFmt?.let { DEEP_PIX.containsMatchIn(it) } == true ||
                                    (s.bitsPerRawSample?.toIntOrNull() ?: 0) >= 10
                            VideoFact(s.codecName!!, tenBit, s.colorTransfer in HDR_TRANSFERS)
                        }
                        .toSet(),
                audio =
                    streams
                        .filter { it.codecType == "audio" && it.codecName != null }
                        .map { AudioFact(it.codecName!!, it.profile, it.channels) }
                        .toSet(),
                subtitles =
                    streams
                        .filter { it.codecType == "subtitle" }
                        .mapNotNull { it.codecName }
                        .toSet(),
            )
        }
    }
}

/**
 * The parts of a preset the guide reasons about. Null fields are unknown (a custom preset the guide
 * can't read).
 */
data class Target(
    val video: VideoCodec?,
    val bitDepth: BitDepth = BitDepth.SOURCE,
    val audio: AudioCodec? = null,
    val downmix: Boolean = false,
    val subtitles: SubtitleMode? = null,
    /** Source codecs the audio encode is limited to; null means every track. */
    val audioFrom: Set<AudioSource>? = null,
) {
    /** Whether the audio track [a] is re-encoded rather than copied. */
    fun converts(a: AudioFact): Boolean =
        audio != null &&
            audio != AudioCodec.COPY &&
            (audioFrom == null || audioFrom.any { it.matches(a.codec) })

    companion object {
        private val VIDEO_FLAGS = setOf("-c:v", "-codec:v", "-vcodec")
        private val AUDIO_FLAGS = setOf("-c:a", "-codec:a", "-acodec")
        private val SUB_FLAGS = setOf("-c:s", "-codec:s", "-scodec")

        fun of(preset: Preset): Target {
            preset.builder?.let { b ->
                return Target(
                    b.video,
                    b.bitDepth,
                    b.audio,
                    b.stereoDownmix,
                    b.subtitles,
                    b.audioFrom,
                )
            }
            val args = preset.args
            fun last(flags: Set<String>): String? =
                args.zipWithNext().lastOrNull { it.first in flags }?.second
            val pixFmt = last(setOf("-pix_fmt"))
            return Target(
                video = last(VIDEO_FLAGS)?.let(VideoCodec::ofEncoder),
                bitDepth =
                    when {
                        pixFmt == null -> BitDepth.SOURCE
                        pixFmt.contains("10") || pixFmt.contains("12") -> BitDepth.TEN
                        else -> BitDepth.EIGHT
                    },
                audio = last(AUDIO_FLAGS)?.let(AudioCodec::ofEncoder),
                downmix = last(setOf("-ac")) == "2",
                subtitles =
                    when {
                        "-sn" in args -> SubtitleMode.DROP
                        last(SUB_FLAGS) == "copy" -> SubtitleMode.COPY
                        else -> null
                    },
            )
        }
    }
}

/**
 * Groups of source video codecs that behave alike when re-encoded. [rank] orders compression
 * efficiency.
 */
enum class SourceFamily(val label: String, val rank: Int) {
    INTERMEDIATE("ProRes/DNxHD/lossless", -1),
    LEGACY("MPEG-2/MPEG-4/VC-1", 0),
    H264("H.264", 1),
    VP9("VP9", 2),
    HEVC("H.265", 2),
    AV1("AV1", 3),
    OTHER("Other", -2),
}

/**
 * Plain-language codec advice: pros/cons for the preset editor and "what to expect" notes for real
 * files.
 */
object CodecGuide {
    val video: Map<VideoCodec, CodecInfo> =
        mapOf(
            VideoCodec.COPY to
                CodecInfo(
                    "Keeps the video stream bit for bit.",
                    listOf(
                        "No quality loss",
                        "Near instant, only remuxes",
                        "Handy when only audio or subtitles change",
                    ),
                    listOf("No size saving on video", "The codec must fit the output container"),
                ),
            VideoCodec.AV1_SVT to
                CodecInfo(
                    "Newest mainstream codec and the best compression offered here. A good default for archiving.",
                    listOf(
                        "Smallest files: roughly 30–50% below H.264 and 10–25% below H.265 at similar quality",
                        "Royalty free; plays in modern browsers, recent TVs, phones and GPUs",
                        "Film grain synthesis keeps grainy films small",
                        "Strong 10-bit and HDR support",
                    ),
                    listOf(
                        "Slow at low presets (0–3)",
                        "Devices from before about 2020 often lack hardware decoding and may stutter",
                        "Doesn't fit .avi, .mov or .ts files",
                    ),
                ),
            VideoCodec.HEVC_X265 to
                CodecInfo(
                    "Widely supported successor to H.264, used by UHD Blu-ray and most streaming services.",
                    listOf(
                        "Roughly 25–40% smaller than H.264 at similar quality",
                        "Hardware decoding on most TVs, phones and GPUs since about 2016",
                        "Good HDR10 support",
                    ),
                    listOf(
                        "Larger than AV1 at the same quality",
                        "Patent encumbered; limited playback in web browsers",
                        "The slower presets get very slow",
                    ),
                ),
            VideoCodec.H264_X264 to
                CodecInfo(
                    "The compatibility choice. It plays on practically anything.",
                    listOf(
                        "Plays everywhere, including old TVs, browsers and phones",
                        "Fast to encode",
                        "Mature, with very predictable quality",
                    ),
                    listOf(
                        "Largest files of the modern codecs",
                        "10-bit (High 10) and HDR are rarely supported by players",
                        "Converting H.265 or AV1 into H.264 makes files bigger",
                    ),
                ),
            VideoCodec.VP9 to
                CodecInfo(
                    "Google's royalty free codec, now largely superseded by AV1.",
                    listOf(
                        "Royalty free, with strong browser support",
                        "Efficiency similar to H.265",
                        "Supports 10-bit HDR",
                    ),
                    listOf(
                        "Very slow encoder",
                        "Weak TV and device hardware support outside Android and Chrome",
                        "AV1 gives smaller files for similar effort",
                    ),
                ),
        )

    val audio: Map<AudioCodec, CodecInfo> =
        mapOf(
            AudioCodec.COPY to
                CodecInfo(
                    "Keeps every audio track bit for bit.",
                    listOf("No quality loss", "Keeps lossless, Dolby Atmos and DTS:X tracks"),
                    listOf(
                        "Lossless tracks (TrueHD, DTS-HD MA, FLAC) can outweigh the video savings",
                    ),
                ),
            AudioCodec.OPUS to
                CodecInfo(
                    "The most efficient lossy audio codec.",
                    listOf(
                        "Transparent at about 96–128 kb/s for stereo and 256–384 kb/s for 5.1",
                        "Royalty free",
                    ),
                    listOf(
                        "Some older TVs and receivers can't play it",
                        "Doesn't fit .avi, .mov or .ts files",
                        "No passthrough to AV receivers",
                    ),
                ),
            AudioCodec.AAC to
                CodecInfo(
                    "The universal lossy audio codec.",
                    listOf("Plays everywhere", "Good at 128–192 kb/s for stereo"),
                    listOf("Needs more bitrate than Opus for the same quality"),
                ),
            AudioCodec.AC3 to
                CodecInfo(
                    "Dolby Digital, for older AV receivers and TVs.",
                    listOf("Passes through to almost any AV receiver", "Universal device support"),
                    listOf("Inefficient: 448–640 kb/s for 5.1", "At most 5.1 channels"),
                ),
        )

    fun qualityHint(codec: VideoCodec, crf: Int): String {
        // Upper bounds of: near transparent, high, good; anything above is small.
        val (transparent, high, good) =
            when (codec) {
                VideoCodec.AV1_SVT -> Triple(20, 30, 40)
                VideoCodec.HEVC_X265 -> Triple(18, 24, 28)
                VideoCodec.H264_X264 -> Triple(17, 22, 26)
                VideoCodec.VP9 -> Triple(20, 31, 40)
                VideoCodec.COPY -> return "Not used when copying"
            }
        return when {
            crf <= transparent -> "Near transparent, large files"
            crf <= high -> "High quality, a good archive range"
            crf <= good -> "Good quality, noticeably smaller"
            else -> "Small files with visible softening"
        } + ". Lower is better quality and bigger."
    }

    fun speedHint(codec: VideoCodec, speed: String): String =
        when (codec) {
            VideoCodec.AV1_SVT ->
                when (speed.toIntOrNull() ?: -1) {
                    in 0..3 -> "Very slow, best compression"
                    in 4..6 -> "Slow, recommended for archiving"
                    in 7..9 -> "Balanced"
                    in 10..13 -> "Fast, larger files"
                    else -> "Unknown preset"
                }
            VideoCodec.HEVC_X265,
            VideoCodec.H264_X264 ->
                when (speed) {
                    "ultrafast",
                    "superfast",
                    "veryfast",
                    "faster" -> "Fast, larger files"
                    "fast",
                    "medium" -> "Balanced"
                    "slow",
                    "slower" -> "Slow, smaller files"
                    "veryslow" -> "Very slow, small extra gains"
                    else -> "Unknown preset"
                }
            VideoCodec.VP9 ->
                when (speed.toIntOrNull() ?: -1) {
                    0,
                    1 -> "Very slow, best compression"
                    2,
                    3 -> "Balanced"
                    4,
                    5 -> "Fast, larger files"
                    else -> "Unknown speed"
                }
            VideoCodec.COPY -> "Not used when copying"
        }

    fun bitDepthHint(codec: VideoCodec): String =
        when (codec) {
            VideoCodec.AV1_SVT ->
                "10-bit is recommended even for 8-bit sources: slightly smaller files and less banding."
            VideoCodec.HEVC_X265 ->
                "10-bit reduces banding and keeps HDR; nearly all H.265 players handle it."
            VideoCodec.H264_X264 ->
                "Use 8-bit for compatibility. 10-bit H.264 (High 10) plays on very few devices."
            VideoCodec.VP9 ->
                "10-bit (profile 2) keeps HDR but has less hardware decoding support than 8-bit."
            VideoCodec.COPY -> "Not used when copying."
        }

    const val FILM_GRAIN_HINT =
        "Removes grain before encoding and re-creates it on playback. Saves many bits on grainy film; leave it off for clean or animated content. Use 4–10 for light grain and 15–25 for heavy grain."

    fun family(codecName: String): SourceFamily =
        when (codecName) {
            "h264" -> SourceFamily.H264
            "hevc" -> SourceFamily.HEVC
            "av1" -> SourceFamily.AV1
            "vp9" -> SourceFamily.VP9
            "prores",
            "dnxhd",
            "ffv1",
            "rawvideo",
            "huffyuv",
            "utvideo",
            "v210",
            "cfhd" -> SourceFamily.INTERMEDIATE
            "mpeg1video",
            "mpeg2video",
            "mpeg4",
            "msmpeg4v1",
            "msmpeg4v2",
            "msmpeg4v3",
            "wmv1",
            "wmv2",
            "wmv3",
            "vc1",
            "h263",
            "flv1",
            "vp6",
            "vp6f",
            "vp8",
            "theora",
            "mjpeg",
            "rv30",
            "rv40" -> SourceFamily.LEGACY
            else -> SourceFamily.OTHER
        }

    private fun short(codec: VideoCodec): String =
        when (codec) {
            VideoCodec.AV1_SVT -> "AV1"
            VideoCodec.HEVC_X265 -> "H.265"
            VideoCodec.H264_X264 -> "H.264"
            VideoCodec.VP9 -> "VP9"
            VideoCodec.COPY -> "copy"
        }

    private fun rank(codec: VideoCodec): Int =
        when (codec) {
            VideoCodec.H264_X264 -> 1
            VideoCodec.VP9,
            VideoCodec.HEVC_X265 -> 2
            VideoCodec.AV1_SVT -> 3
            VideoCodec.COPY -> 0
        }

    private fun sameCodec(from: SourceFamily, to: VideoCodec): Boolean =
        when (to) {
            VideoCodec.AV1_SVT -> from == SourceFamily.AV1
            VideoCodec.HEVC_X265 -> from == SourceFamily.HEVC
            VideoCodec.H264_X264 -> from == SourceFamily.H264
            VideoCodec.VP9 -> from == SourceFamily.VP9
            VideoCodec.COPY -> false
        }

    /**
     * What re-encoding video from [from] into [to] does to size and quality; null when there's
     * nothing to say.
     */
    fun transition(from: SourceFamily, to: VideoCodec): Note? {
        if (to == VideoCodec.COPY || from == SourceFamily.OTHER) return null
        val head = "${from.label} → ${short(to)}:"
        return when {
            from == SourceFamily.INTERMEDIATE ->
                Note(
                    Severity.INFO,
                    "$head expect a huge size cut, often over 90%. The source is an editing or mastering format; keep it if you might edit again.",
                )
            from == SourceFamily.LEGACY ->
                Note(
                    Severity.INFO,
                    "$head typically 50–80% smaller at similar quality, because older codecs are very inefficient.",
                )
            sameCodec(from, to) ->
                Note(
                    Severity.WARN,
                    "$head re-encoding to the same codec causes generation loss. Only worth it to shrink files at a lower quality (higher CRF).",
                )
            from.rank > rank(to) ->
                Note(
                    Severity.WARN,
                    "$head expect a bigger file at the same quality, since ${short(to)} is less efficient. Only worth it for devices that can't play ${from.label}.",
                )
            from.rank == rank(to) ->
                Note(
                    Severity.INFO,
                    "$head similar efficiency, so little size gain. You mostly trade compatibility, with some generation loss.",
                )
            else -> {
                val saving =
                    when {
                        from == SourceFamily.H264 && to == VideoCodec.AV1_SVT -> "30–50%"
                        from == SourceFamily.H264 && to == VideoCodec.HEVC_X265 -> "25–40%"
                        from == SourceFamily.H264 -> "20–35%"
                        else -> "10–25%"
                    }
                val extra =
                    if (from.rank >= 2) " A modest gain; each re-encode costs some quality." else ""
                Note(
                    Severity.INFO,
                    "$head roughly $saving smaller at similar visual quality.$extra",
                )
            }
        }
    }

    private val LOSSLESS_AUDIO = setOf("truehd", "mlp", "flac", "alac", "wavpack", "ape", "tta")

    private fun lossless(a: AudioFact): Boolean =
        a.codec in LOSSLESS_AUDIO ||
            a.codec.startsWith("pcm_") ||
            (a.codec == "dts" && a.profile?.contains("MA") == true)

    private fun audioLabel(a: AudioFact): String =
        when {
            a.codec == "dts" && a.profile?.contains("MA") == true -> "DTS-HD MA"
            a.codec.startsWith("pcm_") -> "PCM"
            else ->
                mapOf(
                    "truehd" to "TrueHD",
                    "flac" to "FLAC",
                    "alac" to "ALAC",
                    "aac" to "AAC",
                    "ac3" to "AC3",
                    "eac3" to "E-AC3",
                    "dts" to "DTS",
                    "mp3" to "MP3",
                    "mp2" to "MP2",
                    "opus" to "Opus",
                    "vorbis" to "Vorbis",
                    "mlp" to "MLP",
                )[a.codec] ?: a.codec
        }

    private fun audioShort(a: AudioCodec): String =
        when (a) {
            AudioCodec.OPUS -> "Opus"
            AudioCodec.AAC -> "AAC"
            AudioCodec.AC3 -> "AC3"
            AudioCodec.COPY -> "copy"
        }

    private class Fit(
        val video: Set<VideoCodec>,
        val audio: Set<AudioCodec>,
        val subtitles: Set<String>,
    )

    private val CONTAINERS: Map<String, Fit> = run {
        val mp4 =
            Fit(
                setOf(
                    VideoCodec.H264_X264,
                    VideoCodec.HEVC_X265,
                    VideoCodec.AV1_SVT,
                    VideoCodec.VP9,
                ),
                setOf(AudioCodec.AAC, AudioCodec.AC3, AudioCodec.OPUS),
                setOf("mov_text"),
            )
        val ts =
            Fit(
                setOf(VideoCodec.H264_X264, VideoCodec.HEVC_X265),
                setOf(AudioCodec.AAC, AudioCodec.AC3),
                setOf("dvb_subtitle", "dvb_teletext"),
            )
        val asf = Fit(emptySet(), emptySet(), emptySet())
        mapOf(
            "mp4" to mp4,
            "m4v" to mp4,
            "mov" to
                Fit(
                    setOf(VideoCodec.H264_X264, VideoCodec.HEVC_X265),
                    setOf(AudioCodec.AAC, AudioCodec.AC3),
                    setOf("mov_text"),
                ),
            "webm" to
                Fit(
                    setOf(VideoCodec.AV1_SVT, VideoCodec.VP9),
                    setOf(AudioCodec.OPUS),
                    setOf("webvtt"),
                ),
            "avi" to
                Fit(setOf(VideoCodec.H264_X264), setOf(AudioCodec.AC3, AudioCodec.AAC), emptySet()),
            "flv" to Fit(setOf(VideoCodec.H264_X264), setOf(AudioCodec.AAC), emptySet()),
            "wmv" to asf,
            "asf" to asf,
            "ts" to ts,
            "m2ts" to ts,
            "mts" to ts,
        )
    }

    /**
     * Notes about converting files described by [facts] with [target], written to files with
     * [outputExts] (lower case, without dot). Advisory only.
     */
    fun notes(facts: SourceFacts, target: Target, outputExts: Set<String>): List<Note> = buildList {
        videoNotes(facts, target)
        audioNotes(facts, target)
        if (target.subtitles == SubtitleMode.DROP && facts.subtitles.isNotEmpty())
            add(Note(Severity.INFO, "Subtitles are dropped."))
        containerNotes(facts, target, outputExts)
    }
        .distinct()

    private fun MutableList<Note>.videoNotes(facts: SourceFacts, target: Target) {
        val v = target.video ?: return
        if (v == VideoCodec.COPY) {
            add(Note(Severity.INFO, "Video is copied: no quality loss and no size change."))
            return
        }
        if (facts.video.isEmpty()) return
        facts.video
            .map { family(it.codec) }
            .distinct()
            .forEach { f -> transition(f, v)?.let(::add) }
        add(
            Note(
                Severity.INFO,
                "Every re-encode is lossy. Artifacts in low-bitrate sources get worse, never better. Your CRF decides the actual size.",
            ),
        )

        val hdr = facts.video.any { it.hdr }
        val deep = facts.video.any { it.tenBit }
        val high10 =
            Note(
                Severity.WARN,
                "The output will be 10-bit H.264 (High 10), which most TVs, phones and browsers can't play. Pick 8-bit for compatibility, or another codec.",
            )
        when {
            hdr && target.bitDepth == BitDepth.EIGHT ->
                add(
                    Note(
                        Severity.WARN,
                        "HDR will be lost: 8-bit output can't carry HDR, and colours will look washed out (no tone mapping is applied). Use 10-bit or same as source.",
                    ),
                )
            hdr && v == VideoCodec.H264_X264 ->
                add(
                    Note(
                        Severity.WARN,
                        "HDR sources need AV1 or H.265: H.264 HDR plays almost nowhere, and colours will look wrong on most players.",
                    ),
                )
            hdr ->
                add(
                    Note(
                        Severity.INFO,
                        "HDR is kept: the output stays 10-bit and the HDR colour tags carry over.",
                    ),
                )
            deep && target.bitDepth == BitDepth.EIGHT ->
                add(
                    Note(
                        Severity.WARN,
                        "10-bit source forced to 8-bit: gradients such as skies and dark scenes may show banding.",
                    ),
                )
            v == VideoCodec.H264_X264 &&
                (target.bitDepth == BitDepth.TEN || (deep && target.bitDepth == BitDepth.SOURCE)) ->
                add(high10)
        }
        if (hdr && v == VideoCodec.H264_X264 && target.bitDepth == BitDepth.TEN) add(high10)
    }

    private fun MutableList<Note>.audioNotes(facts: SourceFacts, target: Target) {
        val a = target.audio ?: return
        if (a == AudioCodec.COPY) return
        val to = audioShort(a)
        val (converted, copied) = facts.audio.partition(target::converts)
        if (copied.isNotEmpty()) {
            val labels = copied.map(::audioLabel).distinct().joinToString()
            add(
                Note(
                    Severity.INFO,
                    if (converted.isEmpty())
                        "No audio track matches the preset's source codecs, so all audio is copied."
                    else "$labels audio is copied unchanged.",
                ),
            )
        }
        converted.forEach { f ->
            val from = audioLabel(f)
            when {
                lossless(f) ->
                    add(
                        Note(
                            Severity.INFO,
                            "$from → $to: much smaller audio (often 70–90%), but no longer lossless.",
                        ),
                    )
                f.codec == a.encoder.removePrefix("lib") ->
                    add(
                        Note(
                            Severity.WARN,
                            "$from → $to: re-encoding to the same lossy codec loses quality and saves little. Use Copy instead.",
                        ),
                    )
                else ->
                    add(
                        Note(
                            Severity.INFO,
                            "$from → $to: lossy to lossy loses a little quality; the size change depends on the bitrate.",
                        ),
                    )
            }
            val profile = f.profile.orEmpty()
            if (profile.contains("Atmos") || profile.contains("DTS:X")) {
                add(
                    Note(
                        Severity.WARN,
                        "Dolby Atmos and DTS:X object data is dropped; only the base channels are encoded.",
                    ),
                )
            }
            val channels = f.channels ?: 0
            if (target.downmix && channels > 2)
                add(
                    Note(
                        Severity.WARN,
                        "Surround audio ($channels channels) is downmixed to stereo.",
                    ),
                )
            if (a == AudioCodec.AC3 && channels > 6 && !target.downmix) {
                add(
                    Note(
                        Severity.WARN,
                        "AC3 holds at most 5.1 channels, so 7.1 tracks may fail to encode. Enable stereo downmix or use Opus.",
                    ),
                )
            }
        }
    }

    private fun MutableList<Note>.containerNotes(
        facts: SourceFacts,
        target: Target,
        outputExts: Set<String>,
    ) {
        val force = "turn on “Force .mkv”"
        outputExts.sorted().forEach { ext ->
            val fit = CONTAINERS[ext] ?: return@forEach
            val v = target.video
            if (v != null && v != VideoCodec.COPY && v !in fit.video)
                add(Note(Severity.WARN, "${short(v)} video doesn't fit in .$ext files; $force."))
            val a = target.audio
            val convertsAny = target.audioFrom == null || facts.audio.any(target::converts)
            if (a != null && a != AudioCodec.COPY && a !in fit.audio && convertsAny)
                add(
                    Note(
                        Severity.WARN,
                        "${audioShort(a)} audio doesn't fit in .$ext files; $force.",
                    ),
                )
            if (target.subtitles == SubtitleMode.COPY) {
                val bad = facts.subtitles - fit.subtitles
                if (bad.isNotEmpty())
                    add(
                        Note(
                            Severity.WARN,
                            "Copied subtitles (${bad.sorted().joinToString()}) can't go into .$ext files; $force or drop subtitles.",
                        ),
                    )
            }
        }
    }
}
