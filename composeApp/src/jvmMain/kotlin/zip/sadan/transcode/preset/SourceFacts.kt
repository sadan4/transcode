package zip.sadan.transcode.preset

import zip.sadan.transcode.probe.ProbeResult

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
