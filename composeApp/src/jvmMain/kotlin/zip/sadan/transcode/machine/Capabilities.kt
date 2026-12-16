package zip.sadan.transcode.machine

import zip.sadan.transcode.fs.PosixPath
import zip.sadan.transcode.store.MachineSettings

data class Capabilities(
    val home: String,
    val ffmpeg: Boolean,
    val ffprobe: Boolean,
    /** rsync is installed and accepts `--info=progress2` (3.1+), which the transfer argv passes. */
    val rsync: Boolean,
    val gnuFind: Boolean,
    val encoders: Set<String>,
    /** Online CPUs as `nproc` reports them; null when the machine could not tell. */
    val cpus: Int? = null,
    /**
     * Every other command the app runs on this machine, by name: whether `command -v` found it.
     * Holds only the ones this machine needs (see [script]).
     */
    val tools: Map<String, Boolean> = emptyMap(),
    val os: RemoteOs = RemoteOs.Posix,
    /** `uname -s` from the POSIX probe; null from the Windows one. */
    val uname: String? = null,
    /** mkvtoolnix's mkvpropedit is on `PATH`; only the size-metadata fixup needs it. */
    val mkvpropedit: Boolean = false,
) {
    /**
     * Absolute paths stay; `~` / `~/x` expand to [home]; anything else is relative to [home]. On
     * Windows, `\\` in [path] count as `/`.
     */
    fun resolve(path: String): String =
        PosixPath.expandHome(PosixPath.normalize(path, os == RemoteOs.Windows), home).let {
            if (PosixPath.isAbsolute(it)) it else PosixPath.join(home, it)
        }

    /** Required tools that were not found; [OPTIONAL_TOOLS] are left out. */
    val missingTools: List<String>
        get() = tools.filter { [name, ok] -> !ok && name !in OPTIONAL_TOOLS }.keys.toList()

    companion object {
        /**
         * Run on every machine by the job runner, transfers, review actions, the disk-free check
         * and the stream server.
         */
        val CORE_TOOLS =
            listOf(
                "cat",
                "cp",
                "df",
                "kill",
                "mkdir",
                "mv",
                "nohup",
                "printf",
                "rm",
                "rmdir",
                "sed",
                "sleep",
                "tail",
                "test",
                "tr",
                "wc",
            )

        /**
         * Run only on remote machines, by the remote file lister (the local one lists through the
         * JVM). `awk` is added with GNU find, `du` without it.
         */
        val REMOTE_TOOLS = listOf("find")

        /** Run only on the local machine: ssh/scp to reach remotes, vlc to review. */
        val LOCAL_TOOLS = listOf("ssh", "scp", "vlc")

        /**
         * Used when present, with a fallback otherwise. `ps` is only probed (and needed) where
         * there is no /proc.
         */
        val OPTIONAL_TOOLS = setOf("setsid")

        private const val TOOL = "TOOL_"

        private fun probe(name: String) = "if command -v $name >/dev/null 2>&1; then echo $TOOL$name=1; else echo $TOOL$name=0; fi"

        fun script(s: MachineSettings): String {
            val ffmpeg = ShellQuote.quote(s.ffmpeg)
            val ffprobe = ShellQuote.quote(s.ffprobe)
            val local = s.machine == Machine.Local
            val tools =
                buildList {
                    addAll(this@Companion.CORE_TOOLS)
                    addAll(this@Companion.OPTIONAL_TOOLS)
                    if (local) {
                        addAll(this@Companion.LOCAL_TOOLS)
                    } else {
                        addAll(this@Companion.REMOTE_TOOLS)
                    }
                }
            return buildList {
                add($$"echo \"HOME=$HOME\"")
                add("echo \"UNAME=$(uname -s 2>/dev/null)\"")
                add(
                    "if command -v $ffmpeg >/dev/null 2>&1; then echo FFMPEG=1; else echo FFMPEG=0; fi",
                )
                add(
                    "if command -v $ffprobe >/dev/null 2>&1; then echo FFPROBE=1; else echo FFPROBE=0; fi",
                )
                add(
                    "if command -v rsync >/dev/null 2>&1 && rsync --info=progress2 --version >/dev/null 2>&1; then echo RSYNC=1; else echo RSYNC=0; fi",
                )
                add(
                    "echo \"CPUS=$(nproc 2>/dev/null || getconf _NPROCESSORS_ONLN 2>/dev/null)\"",
                )
                add("if find / -maxdepth 0 -printf x >/dev/null 2>&1; then gf=1; else gf=0; fi")
                add($$"echo \"GNUFIND=$gf\"")
                add(
                    "if command -v mkvpropedit >/dev/null 2>&1; then echo MKVPROPEDIT=1; else echo MKVPROPEDIT=0; fi",
                )
                tools.forEach { add(probe(it)) }
                if (!local) {
                    add($$"if [ \"$gf\" = 1 ]; then $${probe("awk")}; else $${probe("du")}; fi")
                }
                // ps only reads a pid's command line where /proc is missing (see
                // EncodeScripts.ownedPid).
                add("if [ ! -r /proc/self/cmdline ]; then ${probe("ps")}; fi")
                add("echo ENCODERS")
                add("$ffmpeg -hide_banner -encoders 2>/dev/null </dev/null || true")
            }.joinToString("\n")
        }

        fun parse(output: String): Capabilities {
            val lines = output.lines().map { it.trimEnd('\r') }
            val marker = lines.indexOf("ENCODERS")
            val head = if (marker >= 0) lines.subList(0, marker) else lines
            val tail = if (marker >= 0) lines.subList(marker + 1, lines.size) else emptyList()
            val kv =
                head
                    .mapNotNull { l ->
                        l
                            .indexOf('=')
                            .takeIf { it > 0 }
                            ?.let { l.substring(0, it) to l.substring(it + 1) }
                    }.toMap()
            val home = kv["HOME"]?.trim().orEmpty()
            require(home.isNotEmpty()) { "capability check did not report a HOME directory" }
            return Capabilities(
                home = home,
                ffmpeg = kv["FFMPEG"] == "1",
                ffprobe = kv["FFPROBE"] == "1",
                rsync = kv["RSYNC"] == "1",
                gnuFind = kv["GNUFIND"] == "1",
                encoders = parseEncoders(tail.joinToString("\n")),
                cpus = kv["CPUS"]?.trim()?.toIntOrNull()?.takeIf { it > 0 },
                os = if (kv["OS"]?.trim() == "windows") RemoteOs.Windows else RemoteOs.Posix,
                uname = kv["UNAME"]?.trim()?.takeIf { it.isNotEmpty() },
                mkvpropedit = kv["MKVPROPEDIT"]?.trim() == "1",
                tools =
                    kv
                        .filterKeys { it.startsWith(TOOL) }
                        .entries
                        .associate { [k, v] -> k.removePrefix(TOOL) to (v.trim() == "1") },
            )
        }

        /**
         * A transfer runs rsync locally as the client and on [remote] as the server, so both need
         * it. Local capabilities that were never checked do not block it.
         */
        fun rsyncUsable(
            local: Capabilities?,
            remote: Capabilities?,
        ): Boolean = local?.rsync != false && remote?.rsync == true

        fun parseEncoders(ffmpegEncodersOutput: String): Set<String> =
            ffmpegEncodersOutput
                .lineSequence()
                .dropWhile { !it.trim().startsWith("------") }
                .drop(1)
                .mapNotNull { it.trim().split(Regex("\\s+")).getOrNull(1) }
                .toSet()
    }
}
