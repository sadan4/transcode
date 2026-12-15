package zip.sadan.transcode.machine

/** A command for a [CommandRunner]: an argv, plus one line written to its stdin when set. */
data class Cmd(
    val argv: List<String>,
    val stdin: String? = null,
)
