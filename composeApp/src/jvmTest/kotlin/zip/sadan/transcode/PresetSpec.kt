package zip.sadan.transcode

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import zip.sadan.transcode.machine.ShellQuote
import zip.sadan.transcode.preset.AudioCodec
import zip.sadan.transcode.preset.AudioSource
import zip.sadan.transcode.preset.PresetBuilder
import zip.sadan.transcode.preset.VideoCodec
import zip.sadan.transcode.probe.ProbeFormat
import zip.sadan.transcode.probe.ProbeResult
import zip.sadan.transcode.probe.ProbeStream

class PresetSpec :
    FunSpec({
        test("default preset requires libsvtav1") {
            Preset.DEFAULT.requiredEncoders() shouldBe setOf("libsvtav1")
        }
        test("collects encoders from all flag forms and skips copy") {
            Preset("x", ShellQuote.split("-c:v libx265 -c:a:0 libopus -c:s copy -vcodec h264"))
                .requiredEncoders() shouldBe setOf("libx265", "libopus", "h264")
        }
        test("codec long forms and bare -c") {
            Preset(
                "x",
                ShellQuote.split(
                    "-codec:v libx264 -codec:a:1 aac -acodec ac3 -scodec srt -c mpeg4",
                ),
            ).requiredEncoders() shouldBe setOf("libx264", "aac", "ac3", "srt", "mpeg4")
        }
        test("ignores unrelated flags and trailing flag without value") {
            Preset("x", listOf("-map", "0", "-crf", "30", "-c:v")).requiredEncoders() shouldBe
                emptySet()
        }
        test("old JSON without builder decodes as a custom preset") {
            val p = Json.decodeFromString<Preset>("""{"name":"x","args":["-c:v","libx265"]}""")
            p shouldBe Preset("x", listOf("-c:v", "libx265"))
            p.builder shouldBe null
        }
        test("builder preset round-trips and materialises args") {
            val b = PresetBuilder().withVideo(VideoCodec.HEVC_X265)
            val p = Preset.fromBuilder("hevc", b)
            p.args shouldBe b.toArgs()
            p.requiredEncoders() shouldBe setOf("libx265")
            Json.decodeFromString<Preset>(Json.encodeToString(Preset.serializer(), p)) shouldBe p
        }
        test("per-file audio builder requires its audio encoder and resolves args from the probe") {
            val b =
                PresetBuilder(
                    video = VideoCodec.COPY,
                    audio = AudioCodec.OPUS,
                    audioFrom = setOf(AudioSource.FLAC),
                )
            val p = Preset.fromBuilder("flac", b)
            p.requiredEncoders() shouldBe setOf("libopus")
            val probe =
                ProbeResult(
                    ProbeFormat(),
                    listOf(
                        ProbeStream(0, codecType = "video", codecName = "h264"),
                        ProbeStream(1, codecType = "audio", codecName = "flac"),
                        ProbeStream(2, codecType = "audio", codecName = "aac"),
                    ),
                    "{}",
                )
            p.argsFor(probe) shouldBe b.toArgs(listOf("flac", "aac"))
            Preset("x", listOf("-c:v", "copy")).argsFor(probe) shouldBe listOf("-c:v", "copy")
        }
        test("builder preset regenerates args saved by an older version") {
            val b = PresetBuilder(audio = AudioCodec.OPUS)
            val stale = Preset("old", listOf("-c:a", "libopus"), b)
            stale.argsFor(ProbeResult(ProbeFormat(), emptyList(), "{}")) shouldBe b.toArgs()
        }

        test("removeAudio stream-copies everything but the picked audio tracks") {
            val p = Preset.removeAudio("drop", listOf(2, 0, 2))
            p.args shouldBe listOf("-map", "0", "-map", "-0:a:0", "-map", "-0:a:2", "-c", "copy")
            p.requiredEncoders() shouldBe emptySet()
            p.argsFor(ProbeResult(ProbeFormat(), emptyList(), "{}")) shouldBe p.args
        }
    })
