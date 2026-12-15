package zip.sadan.transcode.probe

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.shouldBeBetween
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.MachineRegistry
import zip.sadan.transcode.store.SettingsStore
import java.nio.file.Files

class ProbeSpec :
    FunSpec({
        val fixture = ProbeSpec::class.java.getResource("/probe-h264-aac.json")!!.readText()

        test("parses fixture") {
            val r = ProbeParser.parse(fixture)
            r.streams.size shouldBe 2
            r.streams[0].summary() shouldBe "V0 h264 High 320x240 24fps yuv420p"
            r.streams[1].summary() shouldStartWith "A1 aac"
            r.format.durationSec!!.shouldBeBetween(1.9, 2.1, 0.0)
            r.rawJson shouldBe fixture
        }
        test("audio and subtitle summaries omit empty parts") {
            ProbeStream(
                1,
                "audio",
                "aac",
                "LC",
                channels = 1,
                channelLayout = "mono",
                tags = mapOf("language" to "eng"),
            ).summary() shouldBe "A1 aac LC 1ch mono eng"
            ProbeStream(2, "subtitle", "subrip", tags = mapOf("language" to "eng"))
                .summary() shouldBe "S2 subrip eng"
            ProbeStream(3, "data").summary() shouldBe "D3"
        }
        test("hdr marker and fractional fps") {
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
                )
            s.summary() shouldBe "V0 hevc Main 10 3840x2160 23.976fps yuv420p10le HDR(smpte2084)"
        }
        test("fps parsing") {
            ProbeStream(index = 0, avgFrameRate = "24000/1001")
                .fps!!
                .shouldBeBetween(23.975, 23.977, 0.0)
            ProbeStream(index = 0, avgFrameRate = "0/0").fps.shouldBeNull()
        }
        test("empty format has no duration") {
            ProbeParser
                .parse("""{"format":{},"streams":[]}""")
                .format.durationSec
                .shouldBeNull()
        }
        test("probe of missing file fails with stderr") {
            val dir = Files.createTempDirectory("probe-spec")
            val ffprobe = Ffprobe(MachineRegistry(dir), SettingsStore(dir.resolve("settings.json")))
            val r = ffprobe.probe(Location(Machine.Local, "/nonexistent.mkv"))
            r.isFailure shouldBe true
            r.exceptionOrNull()!!.message!! shouldContain "nonexistent.mkv"
        }
    })
