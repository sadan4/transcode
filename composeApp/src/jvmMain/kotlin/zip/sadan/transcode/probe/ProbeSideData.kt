package zip.sadan.transcode.probe

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable data class ProbeSideData(
    @SerialName("side_data_type") val type: String? = null,
)
