package zip.sadan.transcode.machine

/**
 * Quotes args for a Windows command line as `CommandLineToArgvW` and the MSVC runtime parse it
 * (what ffmpeg and most native programs use), e.g. for `ProcessStartInfo.Arguments`.
 */
object WinQuote {
    private val NEEDS_QUOTES = Regex("""[\s"]""")

    fun quote(arg: String): String {
        if (arg.isNotEmpty() && !NEEDS_QUOTES.containsMatchIn(arg)) return arg
        val sb = StringBuilder("\"")
        var backslashes = 0
        for (c in arg) {
            when (c) {
                '\\' -> {
                    backslashes++
                }

                '"' -> {
                    sb.append("\\".repeat(backslashes * 2 + 1)).append('"')
                    backslashes = 0
                }

                else -> {
                    sb.append("\\".repeat(backslashes)).append(c)
                    backslashes = 0
                }
            }
        }
        return sb.append("\\".repeat(backslashes * 2)).append('"').toString()
    }

    fun join(args: List<String>): String = args.joinToString(" ") { quote(it) }
}
