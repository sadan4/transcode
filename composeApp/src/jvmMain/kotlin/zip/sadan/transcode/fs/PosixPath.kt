package zip.sadan.transcode.fs

object PosixPath {
    fun parent(p: String): String {
        val t = p.trimEnd('/')
        val i = t.lastIndexOf('/')
        return when {
            t.isEmpty() -> "/"
            i < 0 -> ""
            i == 0 -> "/"
            else -> t.substring(0, i)
        }
    }

    fun join(a: String, b: String): String = if (a.endsWith("/")) a + b else "$a/$b"

    /**
     * [p] with a leading `~` or `~/` replaced by [home]; any other path (including `~user/...`)
     * unchanged.
     */
    fun expandHome(p: String, home: String): String =
        when {
            p == "~" -> home
            p.startsWith("~/") -> join(home, p.removePrefix("~/"))
            else -> p
        }

    fun name(p: String): String = p.trimEnd('/').substringAfterLast('/')

    fun relativize(root: String, p: String): String =
        p.removePrefix(if (root.endsWith("/")) root else "$root/")

    /** Lowercase extension without the dot, or "" when the name has none. */
    fun extension(p: String): String {
        val n = name(p)
        val i = n.lastIndexOf('.')
        return if (i <= 0) "" else n.substring(i + 1).lowercase()
    }
}
