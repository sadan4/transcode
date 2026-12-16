package zip.sadan.transcode.preset

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.shouldBe

// libopus rejects side-channel layouts like 5.1(side); this remaps them to ones it accepts.
private const val OPUS_LAYOUTS = "aformat=channel_layouts=mono|stereo|3.0|quad|5.0|5.1|6.1|7.1"

class PresetBuilderSpec :
    FunSpec({
        val maps = listOf("-map", "0:V", "-map", "0:a?", "-map", "0:s?", "-map", "0:t?")
        val clearVideoStats = PresetBuilder.clearStatistics("s:v")

        test("default builder is SVT-AV1 10-bit, copying audio and subtitles") {
            PresetBuilder().toArgs() shouldBe
                maps +
                listOf(
                    "-c:v",
                    "libsvtav1",
                    "-crf",
                    "30",
                    "-preset",
                    "6",
                    "-pix_fmt",
                    "yuv420p10le",
                ) + clearVideoStats +
                listOf(
                    "-c:a",
                    "copy",
                    "-c:s",
                    "copy",
                )
        }

        test("x265 with named speed, 8-bit and a height cap") {
            PresetBuilder()
                .withVideo(VideoCodec.HEVC_X265)
                .copy(bitDepth = BitDepth.EIGHT, maxHeight = 1080)
                .toArgs() shouldBe
                maps +
                listOf(
                    "-c:v",
                    "libx265",
                    "-crf",
                    "22",
                    "-preset",
                    "medium",
                    "-pix_fmt",
                    "yuv420p",
                    "-vf",
                    "scale=-2:'min(1080,ih)'",
                ) + clearVideoStats +
                listOf(
                    "-c:a",
                    "copy",
                    "-c:s",
                    "copy",
                )
        }

        test("x264 keeps source bit depth by default") {
            PresetBuilder().withVideo(VideoCodec.H264_X264).toArgs() shouldBe
                maps +
                listOf(
                    "-c:v",
                    "libx264",
                    "-crf",
                    "20",
                    "-preset",
                    "slow",
                ) + clearVideoStats +
                listOf(
                    "-c:a",
                    "copy",
                    "-c:s",
                    "copy",
                )
        }

        test("VP9 uses constant quality mode") {
            PresetBuilder().withVideo(VideoCodec.VP9).toArgs() shouldBe
                maps +
                listOf(
                    "-c:v",
                    "libvpx-vp9",
                    "-crf",
                    "32",
                    "-b:v",
                    "0",
                    "-deadline",
                    "good",
                    "-cpu-used",
                    "2",
                ) + clearVideoStats +
                listOf(
                    "-c:a",
                    "copy",
                    "-c:s",
                    "copy",
                )
        }

        test("copy video ignores encoder options") {
            PresetBuilder(
                video = VideoCodec.COPY,
                quality = 30,
                speed = "6",
                bitDepth = BitDepth.TEN,
                filmGrain = 8,
                maxHeight = 720,
            ).toArgs() shouldBe maps + listOf("-c:v", "copy", "-c:a", "copy", "-c:s", "copy")
        }

        test("null quality and speed leave encoder defaults") {
            PresetBuilder(quality = null, speed = null, bitDepth = BitDepth.SOURCE)
                .toArgs() shouldBe
                maps + listOf("-c:v", "libsvtav1") + clearVideoStats +
                listOf("-c:a", "copy", "-c:s", "copy")
        }

        test("film grain on SVT") {
            val args = PresetBuilder(filmGrain = 8).toArgs()
            args.windowed(2).contains(listOf("-svtav1-params", "film-grain=8")) shouldBe true
        }

        test("audio encode with bitrate and downmix, dropped subtitles, extra args last") {
            PresetBuilder(
                audio = AudioCodec.OPUS,
                audioBitrateK = 128,
                stereoDownmix = true,
                subtitles = SubtitleMode.DROP,
                extraArgs = listOf("-metadata", "title="),
            ).toArgs() shouldBe
                listOf(
                    "-map",
                    "0:V",
                    "-map",
                    "0:a?",
                    "-c:v",
                    "libsvtav1",
                    "-crf",
                    "30",
                    "-preset",
                    "6",
                    "-pix_fmt",
                    "yuv420p10le",
                ) + clearVideoStats +
                listOf(
                    "-c:a",
                    "libopus",
                    "-b:a",
                    "128k",
                    "-ac",
                    "2",
                    "-filter:a",
                    OPUS_LAYOUTS,
                ) + PresetBuilder.clearStatistics("s:a") +
                listOf(
                    "-sn",
                    "-metadata",
                    "title=",
                )
        }

        test("copied audio ignores bitrate and downmix") {
            val args =
                PresetBuilder(audio = AudioCodec.COPY, audioBitrateK = 128, stereoDownmix = true)
                    .toArgs()
            args.contains("-b:a") shouldBe false
            args.contains("-ac") shouldBe false
        }

        test("withVideo resets quality, speed, bit depth and film grain") {
            val b = PresetBuilder(filmGrain = 10, quality = 12).withVideo(VideoCodec.H264_X264)
            b.quality shouldBe 20
            b.speed shouldBe "slow"
            b.bitDepth shouldBe BitDepth.SOURCE
            b.filmGrain shouldBe null
        }

        test("validate accepts defaults for every codec") {
            VideoCodec.entries.forEach { PresetBuilder().withVideo(it).validate().shouldBeEmpty() }
        }

        test("validate checks ranges per codec") {
            PresetBuilder()
                .withVideo(VideoCodec.H264_X264)
                .copy(quality = 55)
                .validate() shouldContainKey Field.QUALITY
            PresetBuilder().copy(quality = 55).validate() shouldNotContainKey Field.QUALITY
            PresetBuilder().copy(speed = "medium").validate() shouldContainKey Field.SPEED
            PresetBuilder()
                .withVideo(VideoCodec.HEVC_X265)
                .copy(filmGrain = 5)
                .validate() shouldContainKey Field.FILM_GRAIN
            PresetBuilder().copy(filmGrain = 99).validate() shouldContainKey Field.FILM_GRAIN
            PresetBuilder().copy(maxHeight = 10).validate() shouldContainKey Field.MAX_HEIGHT
            PresetBuilder()
                .copy(audio = AudioCodec.AAC, audioBitrateK = 5)
                .validate() shouldContainKey Field.AUDIO_BITRATE
        }

        test("audio limited to FLAC converts only the FLAC tracks of the file, by audio index") {
            val b =
                PresetBuilder(
                    video = VideoCodec.COPY,
                    audio = AudioCodec.OPUS,
                    audioBitrateK = 128,
                    stereoDownmix = true,
                    audioFrom = setOf(AudioSource.FLAC),
                )
            b.toArgs(listOf("aac", "flac", "flac")) shouldBe
                maps +
                listOf(
                    "-c:v",
                    "copy",
                    "-c:a",
                    "copy",
                    "-c:a:1",
                    "libopus",
                    "-b:a:1",
                    "128k",
                    "-ac:a:1",
                    "2",
                    "-filter:a:1",
                    OPUS_LAYOUTS,
                ) + PresetBuilder.clearStatistics("s:a:1") +
                listOf(
                    "-c:a:2",
                    "libopus",
                    "-b:a:2",
                    "128k",
                    "-ac:a:2",
                    "2",
                    "-filter:a:2",
                    OPUS_LAYOUTS,
                ) + PresetBuilder.clearStatistics("s:a:2") +
                listOf(
                    "-c:s",
                    "copy",
                )
        }

        test("audio limited to a codec the file lacks, or with unknown tracks, copies all audio") {
            val b =
                PresetBuilder(
                    video = VideoCodec.COPY,
                    audio = AudioCodec.OPUS,
                    audioFrom = setOf(AudioSource.FLAC),
                )
            val copyAll = maps + listOf("-c:v", "copy", "-c:a", "copy", "-c:s", "copy")
            b.toArgs(listOf("aac", null)) shouldBe copyAll
            b.toArgs() shouldBe copyAll
        }

        test("non-Opus audio encodes keep the source channel layout") {
            PresetBuilder(audio = AudioCodec.AAC).toArgs().contains("-filter:a") shouldBe false
        }

        test("statistics tags are cleared in both mkvmerge spellings, keeping the muxer's DURATION") {
            val keys =
                PresetBuilder.clearStatistics("s:v").chunked(2).map { (flag, kv) ->
                    flag shouldBe "-metadata:s:v"
                    kv
                }
            keys
                .containsAll(listOf("NUMBER_OF_BYTES=", "NUMBER_OF_BYTES-eng=", "BPS=", "BPS-eng="))
                .shouldBe(true)
            keys.contains("DURATION=") shouldBe false
        }

        test("PCM matches every pcm_ variant") {
            AudioSource.PCM.matches("pcm_s24le") shouldBe true
            AudioSource.PCM.matches("flac") shouldBe false
            AudioSource.TRUEHD.matches("truehd") shouldBe true
            AudioSource.FLAC.matches(null) shouldBe false
        }

        test("audio filter is ignored when audio is copied") {
            val b = PresetBuilder(audio = AudioCodec.COPY, audioFrom = setOf(AudioSource.FLAC))
            b.audioPerFile shouldBe false
            b.toArgs(listOf("flac")) shouldBe PresetBuilder().toArgs()
        }

        test("validate wants at least one source codec") {
            PresetBuilder(audio = AudioCodec.OPUS, audioFrom = emptySet())
                .validate() shouldContainKey Field.AUDIO_FROM
            PresetBuilder(audio = AudioCodec.OPUS, audioFrom = setOf(AudioSource.FLAC))
                .validate()
                .shouldBeEmpty()
        }
    })
