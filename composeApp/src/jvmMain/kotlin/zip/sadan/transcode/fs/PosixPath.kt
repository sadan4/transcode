package zip.sadan.transcode.fs

/**
 * Paths on any machine, written with `/`. POSIX paths start at `/`; Windows paths start at a drive
 * root such as `C:/` (Windows accepts `/` everywhere), and a drive root's parent is `/`, which
 * lists the drives.
 */
object PosixPath {
    private val DRIVE = Regex("""^[A-Za-z]:/*$""")
    private val DRIVE_PATH = Regex("""^[A-Za-z]:/""")

    /** True for `/…` and `X:/…`. */
    fun isAbsolute(p: String): Boolean = p.startsWith("/") || DRIVE_PATH.containsMatchIn(p)

    /** [p] without trailing slashes, except that a root (`/`, `X:/`) keeps its slash. */
    fun trimDir(p: String): String {
        if (DRIVE.matches(p)) return p.substring(0, 2) + "/"
        return p.trimEnd('/').ifEmpty { "/" }
    }

    /**
     * A path typed for a Windows machine ([windows]) with `\` turned into `/` and a bare drive
     * (`D:`) into its root; unchanged otherwise, since `\` is an ordinary character in POSIX names.
     */
    fun normalize(
        p: String,
        windows: Boolean,
    ): String {
        if (!windows) return p
        val s = p.replace('\\', '/')
        return if (DRIVE.matches(s)) trimDir(s) else s
    }

    fun parent(p: String): String {
        val t = trimDir(p)
        if (t == "/" || DRIVE.matches(t)) return "/"
        val i = t.lastIndexOf('/')
        return when {
            i < 0 -> ""
            i == 0 -> "/"
            i == 2 && DRIVE_PATH.containsMatchIn(t) -> t.substring(0, 3)
            else -> t.substring(0, i)
        }
    }

    fun join(
        a: String,
        b: String,
    ): String = if (a.endsWith("/")) a + b else "$a/$b"

    /**
     * [p] with a leading `~` or `~/` replaced by [home]; any other path (including `~user/...`)
     * unchanged.
     */
    fun expandHome(
        p: String,
        home: String,
    ): String =
        when {
            p == "~" -> home
            p.startsWith("~/") -> join(home, p.removePrefix("~/"))
            else -> p
        }

    fun name(p: String): String = p.trimEnd('/').substringAfterLast('/')

    fun relativize(
        root: String,
        p: String,
    ): String = p.removePrefix(if (root.endsWith("/")) root else "$root/")

    /** Lowercase extension without the dot, or "" when the name has none. */
    fun extension(p: String): String {
        val n = name(p)
        val i = n.lastIndexOf('.')
        return if (i <= 0) "" else n.substring(i + 1).lowercase()
    }
}
