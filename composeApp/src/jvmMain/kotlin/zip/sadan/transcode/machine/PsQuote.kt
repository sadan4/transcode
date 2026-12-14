package zip.sadan.transcode.machine

/** PowerShell literals: single-quoted strings expand nothing; `'` is escaped by doubling. */
object PsQuote {
    fun literal(s: String): String = "'" + s.replace("'", "''") + "'"

    fun array(xs: List<String>): String = xs.joinToString(", ", "@(", ")") { literal(it) }
}
