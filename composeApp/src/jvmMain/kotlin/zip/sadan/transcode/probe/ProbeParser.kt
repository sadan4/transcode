package zip.sadan.transcode.probe

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
private data class ProbeDocument(
    val format: ProbeFormat = ProbeFormat(),
    val streams: List<ProbeStream> = emptyList(),
    val chapters: List<ProbeChapter> = emptyList(),
)

object ProbeParser {
    private val json = Json { ignoreUnknownKeys = true }

    fun parse(json: String): ProbeResult {
        val doc = this.json.decodeFromString<ProbeDocument>(json)
        return ProbeResult(doc.format, doc.streams, json, doc.chapters)
    }
}
