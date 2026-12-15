package zip.sadan.transcode.preset

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import zip.sadan.transcode.Preset
import zip.sadan.transcode.probe.ProbeFormat
import zip.sadan.transcode.probe.ProbeResult
import zip.sadan.transcode.probe.ProbeStream

class CodecGuideSpec :
    FunSpec({
        fun facts(
            video: String = "h264",
            tenBit: Boolean = false,
            hdr: Boolean = false,
            audio: AudioFact = AudioFact("aac", null, 2),
            subs: Set<String> = emptySet(),
        ) = SourceFacts(setOf(VideoFact(video, tenBit, hdr)), setOf(audio), subs)

        fun target(b: PresetBuilder) = Target.of(Preset.fromBuilder("t", b))
        val av1 = PresetBuilder()
        val x264 = PresetBuilder().withVideo(VideoCodec.H264_X264)

        fun List<Note>.texts() = map { it.text }

        fun List<Note>.warnings() = filter { it.severity == Severity.WARN }.texts()

        fun List<Note>.find(part: String) =
            texts().firstOrNull { it.contains(part) }
                ?: error("no note containing '$part' in ${texts()}")

        test("h264 to av1 promises a saving") {
            CodecGuide.notes(facts(), target(av1), setOf("mkv")).find("H.264 → AV1") shouldContain
                "smaller"
        }

        test("hevc to h264 warns the file gets bigger") {
            val notes = CodecGuide.notes(facts(video = "hevc"), target(x264), setOf("mkv"))
            notes.warnings().any { it.contains("H.265 → H.264") && it.contains("bigger") } shouldBe
                true
        }

        test("same codec warns about generation loss") {
            CodecGuide.notes(facts(video = "av1"), target(av1), setOf("mkv")).warnings().any {
                it.contains("generation loss")
            } shouldBe true
        }

        test("HDR into x264 warns") {
            CodecGuide
                .notes(
                    facts(video = "hevc", tenBit = true, hdr = true),
                    target(x264),
                    setOf("mkv"),
                ).warnings()
                .any { it.contains("HDR") } shouldBe true
        }

        test("HDR into forced 8-bit AV1 warns HDR is lost, 10-bit keeps it") {
            val hdr = facts(video = "hevc", tenBit = true, hdr = true)
            CodecGuide
                .notes(hdr, target(av1.copy(bitDepth = BitDepth.EIGHT)), setOf("mkv"))
                .warnings()
                .any { it.contains("HDR") } shouldBe true
            CodecGuide.notes(hdr, target(av1), setOf("mkv")).warnings().any {
                it.contains("HDR")
            } shouldBe false
        }

        test("10-bit source into 8-bit warns about banding") {
            CodecGuide
                .notes(
                    facts(tenBit = true),
                    target(av1.copy(bitDepth = BitDepth.EIGHT)),
                    setOf("mkv"),
                ).warnings()
                .any { it.contains("banding") } shouldBe true
        }

        test("10-bit source into x264 at source depth warns about High 10 playback") {
            CodecGuide.notes(facts(tenBit = true), target(x264), setOf("mkv")).warnings().any {
                it.contains("High 10")
            } shouldBe true
        }

        test("TrueHD Atmos into Opus notes the saving and the lost Atmos") {
            val notes =
                CodecGuide.notes(
                    facts(audio = AudioFact("truehd", "Dolby TrueHD + Dolby Atmos", 8)),
                    target(av1.copy(audio = AudioCodec.OPUS)),
                    setOf("mkv"),
                )
            notes.find("TrueHD → Opus") shouldContain "smaller"
            notes.warnings().any { it.contains("Atmos") } shouldBe true
        }

        test("downmix of surround warns") {
            val notes =
                CodecGuide.notes(
                    facts(audio = AudioFact("ac3", null, 6)),
                    target(av1.copy(audio = AudioCodec.AAC, stereoDownmix = true)),
                    setOf("mkv"),
                )
            notes.warnings().any { it.contains("stereo") } shouldBe true
        }

        test("AV1 into .avi warns to force mkv; mkv is fine") {
            CodecGuide.notes(facts(), target(av1), setOf("avi")).warnings().any {
                it.contains(".avi") && it.contains("Force .mkv")
            } shouldBe true
            CodecGuide.notes(facts(), target(av1), setOf("mkv")).warnings().none {
                it.contains("Force .mkv")
            } shouldBe true
        }

        test("copied PGS subtitles into mp4 warn") {
            CodecGuide
                .notes(facts(subs = setOf("hdmv_pgs_subtitle")), target(av1), setOf("mp4"))
                .warnings()
                .any { it.contains("subtitle") } shouldBe true
        }

        test("full copy has no transcode warnings") {
            val copy = PresetBuilder(video = VideoCodec.COPY)
            CodecGuide
                .notes(
                    facts(video = "hevc", tenBit = true, hdr = true),
                    target(copy),
                    setOf("mkv"),
                ).warnings()
                .shouldBeEmpty()
        }

        test("custom preset maps known encoders, unknown ones give no video notes") {
            val t =
                Target.of(
                    Preset(
                        "c",
                        listOf("-c:v", "libx265", "-pix_fmt", "yuv420p", "-c:a", "libopus", "-sn"),
                    ),
                )
            t shouldBe
                Target(
                    VideoCodec.HEVC_X265,
                    BitDepth.EIGHT,
                    AudioCodec.OPUS,
                    false,
                    SubtitleMode.DROP,
                )
            val nv = Target.of(Preset("n", listOf("-c:v", "hevc_nvenc")))
            nv.video shouldBe null
            CodecGuide.notes(facts(), nv, setOf("mkv")).texts().none { it.contains("→") } shouldBe
                true
        }

        test("source facts from probes skip cover art and detect HDR and 10-bit") {
            val probe =
                ProbeResult(
                    ProbeFormat(),
                    listOf(
                        ProbeStream(
                            0,
                            codecType = "video",
                            codecName = "hevc",
                            pixFmt = "yuv420p10le",
                            colorTransfer = "smpte2084",
                        ),
                        ProbeStream(
                            1,
                            codecType = "video",
                            codecName = "mjpeg",
                            disposition = mapOf("attached_pic" to 1),
                        ),
                        ProbeStream(
                            2,
                            codecType = "audio",
                            codecName = "eac3",
                            profile = "Dolby Digital Plus + Dolby Atmos",
                            channels = 6,
                        ),
                        ProbeStream(3, codecType = "subtitle", codecName = "subrip"),
                    ),
                    "{}",
                )
            SourceFacts.from(listOf(probe)) shouldBe
                SourceFacts(
                    setOf(VideoFact("hevc", tenBit = true, hdr = true)),
                    setOf(AudioFact("eac3", "Dolby Digital Plus + Dolby Atmos", 6)),
                    setOf("subrip"),
                )
        }

        test("every codec has guide text and hints") {
            VideoCodec.entries.forEach { c ->
                CodecGuide.video
                    .getValue(c)
                    .pros
                    .isNotEmpty() shouldBe true
                c.crfRange?.let { r ->
                    r.forEach { CodecGuide.qualityHint(c, it).isNotBlank() shouldBe true }
                }
                c.speeds.forEach { CodecGuide.speedHint(c, it).isNotBlank() shouldBe true }
            }
            AudioCodec.entries.forEach {
                CodecGuide.audio
                    .getValue(it)
                    .pros
                    .isNotEmpty() shouldBe true
            }
        }

        test("generic transitions cover each source family") {
            SourceFamily.entries
                .filter { it != SourceFamily.OTHER }
                .forEach { f ->
                    VideoCodec.entries
                        .filter { it != VideoCodec.COPY }
                        .forEach { c -> CodecGuide.transition(f, c).shouldNotBeNull() }
                }
        }

        test("audio limited to FLAC notes only the FLAC track and says the rest is copied") {
            val f =
                SourceFacts(
                    setOf(VideoFact("h264", tenBit = false, hdr = false)),
                    setOf(AudioFact("flac", null, 2), AudioFact("aac", null, 2)),
                    emptySet(),
                )
            val notes =
                CodecGuide
                    .notes(
                        f,
                        target(
                            av1.copy(audio = AudioCodec.OPUS, audioFrom = setOf(AudioSource.FLAC)),
                        ),
                        setOf("mkv"),
                    ).texts()
            notes.any { it.startsWith("FLAC → Opus") } shouldBe true
            notes.none { it.startsWith("AAC → Opus") } shouldBe true
            notes shouldContain "AAC audio is copied unchanged."
        }

        test("audio limited to a codec no file has: container fit is not flagged") {
            val notes =
                CodecGuide.notes(
                    facts(),
                    target(av1.copy(audio = AudioCodec.OPUS, audioFrom = setOf(AudioSource.FLAC))),
                    setOf("mov"),
                )
            notes.texts() shouldContain
                "No audio track matches the preset's source codecs, so all audio is copied."
            notes.warnings().none { it.contains("Opus audio") } shouldBe true
        }
    })
