package zip.sadan.transcode.ui

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import zip.sadan.transcode.probe.ProbeFormat
import zip.sadan.transcode.probe.ProbeParser
import zip.sadan.transcode.probe.ProbeSideData
import zip.sadan.transcode.probe.ProbeStream

class ProbeDetailsSpec :
    FunSpec({
        val fixture =
            ProbeParser.parse(
                ProbeDetailsSpec::class.java.getResource("/probe-h264-aac.json")!!.readText(),
            )

        test("overview of the fixture") {
            ProbeDetails.overview(fixture) shouldContainExactly
                listOf(
                    Field("Container", "Matroska / WebM"),
                    Field("Duration", "0:00:02"),
                    Field("Size", "86.0 KiB"),
                    Field("Bitrate", "348 kb/s"),
                )
        }

        test("video stream of the fixture") {
            val v = fixture.streams[0]
            ProbeDetails.headline(v) shouldBe "H.264 · High · L1.3"
            ProbeDetails.fields(v) shouldContainExactly
                listOf(
                    Field("Resolution", "320 × 240"),
                    Field("Aspect", "4:3"),
                    Field("Frame rate", "24 fps"),
                    Field("Scan", "Progressive"),
                    Field("Pixels", "yuv420p · 8-bit 4:2:0"),
                    Field("Color", "limited range"),
                )
        }

        test("audio stream of the fixture") {
            val a = fixture.streams[1]
            ProbeDetails.headline(a) shouldBe "AAC · LC"
            ProbeDetails.fields(a) shouldContainExactly
                listOf(
                    Field("Channels", "mono · 1 channel"),
                    Field("Sample rate", "44.1 kHz"),
                )
        }

        test("hdr video with matroska bitrate tag, language and flags") {
            val s =
                ProbeStream(
                    0,
                    "video",
                    "hevc",
                    "Main 10",
                    3840,
                    2160,
                    "24000/1001",
                    "yuv420p10le",
                    "smpte2084",
                    "bt2020",
                    tags =
                        mapOf("BPS" to "41234567", "language" to "jpn", "title" to "Main feature"),
                    level = 153,
                    colorRange = "tv",
                    disposition = mapOf("default" to 1, "forced" to 0),
                    sideData = listOf(ProbeSideData("DOVI configuration record")),
                )
            ProbeDetails.headline(s) shouldBe "HEVC · Main 10 · L5.1"
            ProbeDetails.flags(s) shouldContainExactly listOf("Default")
            ProbeDetails.fields(s) shouldContainExactly
                listOf(
                    Field("Resolution", "3840 × 2160"),
                    Field("Frame rate", "23.976 fps"),
                    Field("Pixels", "yuv420p10le · 10-bit 4:2:0"),
                    Field("Color", "BT.2020, limited range"),
                    Field("Range", "Dolby Vision, HDR10 (PQ)"),
                    Field("Bitrate", "41.2 Mb/s"),
                    Field("Language", "Japanese (jpn)"),
                    Field("Title", "Main feature"),
                )
        }

        test("subtitles say whether they are bitmap and drop undetermined language") {
            val pgs =
                ProbeStream(
                    3,
                    "subtitle",
                    "hdmv_pgs_subtitle",
                    tags = mapOf("language" to "und"),
                    disposition = mapOf("forced" to 1, "hearing_impaired" to 1),
                )
            ProbeDetails.headline(pgs) shouldBe "PGS"
            ProbeDetails.flags(pgs) shouldContainExactly listOf("Forced", "SDH")
            ProbeDetails.fields(pgs) shouldContainExactly
                listOf(Field("Type", "Bitmap (needs OCR to convert to text)"))
        }

        test("cover art is an attachment, not video") {
            val art =
                ProbeStream(
                    4,
                    "video",
                    "mjpeg",
                    width = 600,
                    height = 600,
                    disposition = mapOf("attached_pic" to 1),
                )
            ProbeDetails.kindOf(art) shouldBe ProbeDetails.Kind.Attachment
            ProbeDetails.streamCounts(listOf(fixture.streams[0], art)) shouldBe
                "1 video · 1 attachment"
            ProbeDetails.streamCounts(fixture.streams) shouldBe "1 video · 1 audio"
        }

        test("unknown codec falls back to long name, then upper-cased name") {
            ProbeDetails.codecName(
                ProbeStream(0, "audio", "wavpack", codecLongName = "WavPack"),
            ) shouldBe "WavPack"
            ProbeDetails.codecName(ProbeStream(0, "audio", "wavpack")) shouldBe "WAVPACK"
        }

        test("track size comes from the matroska byte count, with its share of the file") {
            val file = ProbeFormat(duration = "100.0", size = "4000000")
            val v =
                ProbeStream(
                    0,
                    "video",
                    "h264",
                    tags = mapOf("NUMBER_OF_BYTES-eng" to "3000000", "BPS-eng" to "240000"),
                )
            ProbeDetails.fields(v, file) shouldContainExactly
                listOf(
                    Field("Bitrate", "240 kb/s"),
                    Field("Size", "2.9 MiB · 75% of file"),
                )
        }

        test("track size is estimated from bitrate and duration when not recorded") {
            val file = ProbeFormat(duration = "100.0", size = "40000000")
            val fromStream = ProbeStream(1, "audio", "aac", bitRate = "640000", duration = "50.0")
            ProbeDetails.fields(fromStream, file) shouldContainExactly
                listOf(
                    Field("Bitrate", "640 kb/s"),
                    Field("Size", "≈ 3.8 MiB · 10% of file"),
                )
            val fromTag =
                ProbeStream(
                    1,
                    "audio",
                    "aac",
                    bitRate = "640000",
                    tags = mapOf("DURATION" to "00:00:50.000000000"),
                )
            ProbeDetails.fields(fromTag, file).last() shouldBe
                Field("Size", "≈ 3.8 MiB · 10% of file")
            val fromFile = ProbeStream(1, "audio", "aac", bitRate = "320000")
            ProbeDetails.fields(fromFile, file).last() shouldBe
                Field("Size", "≈ 3.8 MiB · 10% of file")
        }

        test("no size without a byte count or a bitrate") {
            val file = ProbeFormat(duration = "100.0", size = "40000000")
            ProbeDetails.fields(
                ProbeStream(1, "audio", "aac", channels = 2),
                file,
            ) shouldContainExactly listOf(Field("Channels", "2 channels"))
            ProbeDetails.fields(ProbeStream(1, "audio", "aac", bitRate = "320000")).map {
                it.label
            } shouldContainExactly listOf("Bitrate")
        }

        test("bitrate and sample rate formatting") {
            formatBitrate(999_999) shouldBe "999 kb/s"
            formatBitrate(8_400_000) shouldBe "8.4 Mb/s"
            formatSampleRate(48_000) shouldBe "48 kHz"
            formatSampleRate(44_100) shouldBe "44.1 kHz"
        }

        test("removeAudioName names tracks by language, then title, then position") {
            val p =
                fixture.copy(
                    streams =
                        listOf(
                            ProbeStream(0, codecType = "video"),
                            ProbeStream(1, codecType = "audio", tags = mapOf("language" to "jpn")),
                            ProbeStream(2, codecType = "audio", tags = mapOf("title" to "Commentary")),
                            ProbeStream(3, codecType = "audio", tags = mapOf("language" to "und")),
                        ),
                )
            ProbeDetails.removeAudioName(p, listOf(2, 0, 1)) shouldBe
                "Remove audio: Japanese (jpn), Commentary, track 3"
        }
    })
