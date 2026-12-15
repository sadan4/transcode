package zip.sadan.transcode.probe

data class ProbeResult(
    val format: ProbeFormat,
    val streams: List<ProbeStream>,
    val rawJson: String,
    val chapters: List<ProbeChapter> = emptyList(),
) {
    /** The first video stream with a size, cover art aside. */
    val mainVideo: ProbeStream?
        get() =
            streams.firstOrNull {
                it.codecType == "video" &&
                    it.width != null &&
                    it.height != null &&
                    it.disposition["attached_pic"] != 1
            }
}
