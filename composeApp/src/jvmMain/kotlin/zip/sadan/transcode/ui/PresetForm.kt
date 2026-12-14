package zip.sadan.transcode.ui

import zip.sadan.transcode.Preset
import zip.sadan.transcode.machine.ShellQuote
import zip.sadan.transcode.preset.AudioCodec
import zip.sadan.transcode.preset.AudioSource
import zip.sadan.transcode.preset.SubtitleMode
import zip.sadan.transcode.preset.VideoCodec

object PresetForm {
    fun parseArgs(text: String): Result<List<String>> = runCatching {
        ShellQuote.split(text)
    }
        .recoverCatching { throw IllegalArgumentException(it.message ?: "invalid quoting") }

    fun parseExtensions(text: String): List<String> =
        text.split(',').map { it.trim().lowercase().trimStart('.') }.filter { it.isNotEmpty() }

    /** One line describing [preset], shown on its collapsed card in Settings. */
    fun summary(preset: Preset): String {
        val b = preset.builder ?: return "Custom: ${ShellQuote.joinForDisplay(preset.args)}"
        val video =
            if (b.video == VideoCodec.COPY) "Video copy"
            else
                buildList {
                        add("${b.video.label} CRF ${b.quality ?: b.video.defaultQuality}")
                        add("speed ${b.speed ?: b.video.defaultSpeed}")
                        b.maxHeight?.let { add("${it}p") }
                    }
                    .joinToString(", ")
        val audio =
            if (b.audio == AudioCodec.COPY) "audio copy"
            else
                buildList {
                        add(b.audio.label)
                        b.audioFrom?.let { from ->
                            add(
                                "from " +
                                    AudioSource.entries
                                        .filter { it in from }
                                        .joinToString("/") { it.label },
                            )
                        }
                        b.audioBitrateK?.let { add("$it kb/s") }
                        if (b.stereoDownmix) add("stereo")
                    }
                    .joinToString(" ")
        val subtitles = if (b.subtitles == SubtitleMode.COPY) "subtitles copy" else "no subtitles"
        return listOf(video, audio, subtitles).joinToString(" · ")
    }
}
