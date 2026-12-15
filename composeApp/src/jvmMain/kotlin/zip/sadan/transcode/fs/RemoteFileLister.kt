package zip.sadan.transcode.fs

import zip.sadan.transcode.fs.FileLister.Companion.matching
import zip.sadan.transcode.fs.FileLister.Companion.sortedForList
import zip.sadan.transcode.machine.CommandRunner
import zip.sadan.transcode.machine.CommandRunner.Companion.run
import java.io.IOException

class RemoteFileLister(
    private val runner: CommandRunner,
    private val gnuFind: Boolean,
) : FileLister {
    override suspend fun list(dir: String): List<FileEntry> {
        val argv =
            if (gnuFind) {
                listOf(
                    "find",
                    "-H",
                    dir,
                    "-mindepth",
                    "1",
                    "-maxdepth",
                    "1",
                    "-printf",
                    "%Y\\t%s\\t%T@\\t%f\\0",
                )
            } else {
                listOf("sh", "-c", POSIX_LIST_SCRIPT, "sh", dir)
            }
        return FindOutput.parse(dir, execute(argv), recursive = false).sortedForList()
    }

    override suspend fun listRecursive(
        dir: String,
        extensions: Set<String>,
    ): List<FileEntry> {
        val entries =
            if (gnuFind) {
                val argv =
                    listOf(
                        "find",
                        "-H",
                        dir,
                        "(",
                        "-type",
                        "f",
                        "-o",
                        "(",
                        "-type",
                        "l",
                        "-xtype",
                        "f",
                        ")",
                        ")",
                        "-printf",
                        "f\\t%s\\t%T@\\t%P\\0",
                    )
                FindOutput.parse(dir, execute(argv), recursive = true)
            } else {
                // Limitation: POSIX find cannot select symlinks to files portably, so they are
                // omitted here.
                FindOutput.parsePaths(execute(listOf("find", "-H", dir, "-type", "f", "-print0")))
            }
        return entries.matching(extensions)
    }

    override suspend fun dirSize(dir: String): Long {
        val out =
            if (gnuFind) {
                execute(listOf("sh", "-c", GNU_SIZE_SCRIPT, "sh", dir))
            } else {
                // Limitation: POSIX has no apparent-size option, so this is disk usage rounded to
                // KiB.
                execute(listOf("du", "-sk", dir))
            }
        val n =
            out
                .trim()
                .split(Regex("\\s+"), limit = 2)
                .first()
                .toLongOrNull()
                ?: throw IOException("unexpected size output: ${out.trim()}")
        return if (gnuFind) n else n * 1024
    }

    private suspend fun execute(argv: List<String>): String {
        val r = runner.run(argv)
        if (!r.ok && r.stdout.isEmpty()) {
            throw IOException(r.stderr.trim().ifEmpty { "listing failed (exit ${r.exitCode})" })
        }
        return r.stdout
    }

    private companion object {
        const val GNU_SIZE_SCRIPT =
            $$"[ -d \"$1\" ] || { echo \"not a directory: $1\" >&2; exit 1; }; " +
                $$"find -H \"$1\" -type f -printf '%s\\n' | awk '{ s += $1 } END { printf \"%.0f\\n\", s }'"

        const val POSIX_LIST_SCRIPT =
            $$"[ -d \"$1\" ] || { echo \"not a directory: $1\" >&2; exit 1; }; " +
                $$"for f in \"$1\"/* \"$1\"/.[!.]*; do [ -e \"$f\" ] || continue; " +
                $$"if [ -d \"$f\" ]; then t=d; else t=f; fi; " +
                $$"s=$(wc -c < \"$f\" 2>/dev/null || echo 0); " +
                $$"printf '%s\\t%s\\t0\\t%s\\0' \"$t\" \"$s\" \"${f##*/}\"; done"
    }
}
