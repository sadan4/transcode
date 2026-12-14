package zip.sadan.transcode.machine

object ShellQuote {
    fun quote(arg: String): String = "'" + arg.replace("'", "'\\''") + "'"

    fun join(args: List<String>): String = args.joinToString(" ") { quote(it) }

    /**
     * Like [join] but quotes an arg only when sh would otherwise change it. The first word is also
     * quoted if it contains `=`, which sh would take as a variable assignment.
     */
    fun joinMinimal(args: List<String>): String =
        args
            .mapIndexed { i, a ->
                if (PLAIN.matches(a) && !(i == 0 && '=' in a)) a else quote(a)
            }
            .joinToString(" ")

    private val PLAIN = Regex("""[A-Za-z0-9_@%+=:,./-]+""")

    /** Like [join] but quotes an arg only when needed; for showing args to people. */
    fun joinForDisplay(args: List<String>): String =
        args.joinToString(" ") { if (PLAIN.matches(it)) it else quote(it) }

    fun split(line: String): List<String> {
        val args = mutableListOf<String>()
        val cur = StringBuilder()
        var inToken = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '\'' -> {
                    val end = line.indexOf('\'', i + 1)
                    require(end >= 0) { "unterminated quote" }
                    cur.append(line, i + 1, end)
                    inToken = true
                    i = end
                }
                c == '"' -> {
                    i++
                    while (true) {
                        require(i < line.length) { "unterminated quote" }
                        val d = line[i]
                        if (d == '"') break
                        if (
                            d == '\\' &&
                                i + 1 < line.length &&
                                (line[i + 1] == '"' || line[i + 1] == '\\')
                        ) {
                            cur.append(line[i + 1])
                            i += 2
                        } else {
                            cur.append(d)
                            i++
                        }
                    }
                    inToken = true
                }
                c == '\\' -> {
                    if (i + 1 < line.length) {
                        i++
                        cur.append(line[i])
                    }
                    inToken = true
                }
                c.isWhitespace() -> {
                    if (inToken) {
                        args += cur.toString()
                        cur.setLength(0)
                        inToken = false
                    }
                }
                else -> {
                    cur.append(c)
                    inToken = true
                }
            }
            i++
        }
        if (inToken) args += cur.toString()
        return args
    }
}
