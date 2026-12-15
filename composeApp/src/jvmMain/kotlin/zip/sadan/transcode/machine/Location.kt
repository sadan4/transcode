package zip.sadan.transcode.machine

import kotlinx.serialization.Serializable

@Serializable data class Location(
    val machine: Machine,
    val path: String,
)
