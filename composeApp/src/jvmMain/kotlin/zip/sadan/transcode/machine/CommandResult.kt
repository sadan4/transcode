package zip.sadan.transcode.machine

data class CommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
) {
    val ok
        get() = exitCode == 0
}
