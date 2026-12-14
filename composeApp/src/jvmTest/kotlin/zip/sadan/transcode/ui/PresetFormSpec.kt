package zip.sadan.transcode.ui

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import zip.sadan.transcode.Preset
import zip.sadan.transcode.preset.AudioCodec
import zip.sadan.transcode.preset.AudioSource
import zip.sadan.transcode.preset.PresetBuilder
import zip.sadan.transcode.preset.SubtitleMode
import zip.sadan.transcode.preset.VideoCodec

class PresetFormSpec :
    FunSpec({
        test("parseArgs splits quoted args") {
            PresetForm.parseArgs("-vf 'scale=1280:-2' -c:a copy").getOrThrow() shouldBe
                listOf("-vf", "scale=1280:-2", "-c:a", "copy")
        }

        test("parseArgs fails on bad quoting") {
            PresetForm.parseArgs("'oops").isFailure.shouldBeTrue()
        }

        test("parseExtensions normalises") {
            PresetForm.parseExtensions(" .MKV, mp4 ,, .Ts") shouldBe listOf("mkv", "mp4", "ts")
        }

        test("summary of a builder preset") {
            val b =
                PresetBuilder(
                    video = VideoCodec.AV1_SVT,
                    maxHeight = 1080,
                    audio = AudioCodec.OPUS,
                    audioBitrateK = 128,
                    stereoDownmix = true,
                    subtitles = SubtitleMode.DROP,
                )
            PresetForm.summary(Preset.fromBuilder("x", b)) shouldBe
                "AV1 (SVT-AV1) CRF 30, speed 6, 1080p · Opus 128 kb/s stereo · no subtitles"
        }

        test("summary of a preset converting only some audio codecs") {
            val b =
                PresetBuilder(
                    video = VideoCodec.COPY,
                    audio = AudioCodec.OPUS,
                    audioBitrateK = 128,
                    audioFrom = setOf(AudioSource.PCM, AudioSource.FLAC),
                )
            PresetForm.summary(Preset.fromBuilder("x", b)) shouldBe
                "Video copy · Opus from FLAC/PCM 128 kb/s · subtitles copy"
        }

        test("summary of a copy-everything builder preset") {
            PresetForm.summary(
                Preset.fromBuilder("x", PresetBuilder().withVideo(VideoCodec.COPY)),
            ) shouldBe "Video copy · audio copy · subtitles copy"
        }

        test("summary of a custom preset shows its args") {
            PresetForm.summary(
                Preset("x", listOf("-c:v", "libx265", "-vf", "scale=1280:-2")),
            ) shouldBe "Custom: -c:v libx265 -vf scale=1280:-2"
        }
    })
