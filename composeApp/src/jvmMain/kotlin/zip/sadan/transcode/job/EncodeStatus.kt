package zip.sadan.transcode.job

/**
 * What the status script saw in a worker job dir. [progressLines] is the tail of `progress.log`,
 * [stderrLines] the tail of `stderr.log`.
 */
sealed interface EncodeStatus {
    val progressLines: List<String>
    val stderrLines: List<String>

    data class Running(
        override val progressLines: List<String>,
        override val stderrLines: List<String> = emptyList(),
    ) : EncodeStatus

    data class Exited(
        val code: Int,
        override val progressLines: List<String>,
        override val stderrLines: List<String> = emptyList(),
    ) : EncodeStatus

    data class Gone(
        override val progressLines: List<String>,
        override val stderrLines: List<String> = emptyList(),
    ) : EncodeStatus
}
