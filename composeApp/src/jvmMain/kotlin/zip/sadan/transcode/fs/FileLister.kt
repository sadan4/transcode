package zip.sadan.transcode.fs

import java.io.IOException
import java.math.BigDecimal
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import zip.sadan.transcode.machine.CommandRunner
import zip.sadan.transcode.machine.run

data class FileEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val mtimeMs: Long,
)

interface FileLister {
    /** Dirs first, then name (case-insensitive). */
    suspend fun list(dir: String): List<FileEntry>

    /** Files only, matching [extensions] (bare lowercase, no dot), sorted by path. */
    suspend fun listRecursive(dir: String, extensions: Set<String>): List<FileEntry>

    /**
     * Total bytes of the regular files below [dir]; a symlinked [dir] is followed, symlinks inside
     * it are not.
     */
    suspend fun dirSize(dir: String): Long
}

private val listOrder = compareBy<FileEntry>({ !it.isDir }, { it.name.lowercase() }, { it.name })

internal fun List<FileEntry>.sortedForList() = sortedWith(listOrder)

internal fun List<FileEntry>.matching(extensions: Set<String>) = filter {
    PosixPath.extension(it.name) in extensions
}
    .sortedBy { it.path }

class LocalFileLister : FileLister {
    override suspend fun list(dir: String): List<FileEntry> =
        withContext(Dispatchers.IO) {
            Files.newDirectoryStream(Path.of(dir))
                .use { stream ->
                    stream.mapNotNull { p ->
                        try {
                            val isDir = Files.isDirectory(p)
                            val attrs =
                                try {
                                    Files.readAttributes(p, BasicFileAttributes::class.java)
                                } catch (_: IOException) {
                                    Files.readAttributes(
                                        p,
                                        BasicFileAttributes::class.java,
                                        LinkOption.NOFOLLOW_LINKS,
                                    )
                                }
                            FileEntry(
                                p.fileName.toString(),
                                p.toString(),
                                isDir,
                                attrs.size(),
                                attrs.lastModifiedTime().toMillis(),
                            )
                        } catch (_: IOException) {
                            null
                        }
                    }
                }
                .sortedForList()
        }

    override suspend fun listRecursive(dir: String, extensions: Set<String>): List<FileEntry> =
        withContext(Dispatchers.IO) {
            val out = mutableListOf<FileEntry>()
            // A symlinked root is not followed by walkFileTree, so walk its target and re-prefix
            // paths with dir.
            val real = Path.of(dir).toRealPath()
            Files.walkFileTree(
                real,
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(
                        file: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        if (
                            !attrs.isDirectory &&
                                (!attrs.isSymbolicLink || Files.isRegularFile(file))
                        ) {
                            val size =
                                if (attrs.isSymbolicLink)
                                    runCatching { Files.size(file) }.getOrDefault(0L)
                                else attrs.size()
                            out +=
                                FileEntry(
                                    file.fileName.toString(),
                                    PosixPath.join(dir, real.relativize(file).toString()),
                                    false,
                                    size,
                                    attrs.lastModifiedTime().toMillis(),
                                )
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException) =
                        FileVisitResult.CONTINUE
                },
            )
            out.matching(extensions)
        }

    override suspend fun dirSize(dir: String): Long =
        withContext(Dispatchers.IO) {
            var total = 0L
            Files.walkFileTree(
                Path.of(dir).toRealPath(),
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(
                        file: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        if (attrs.isRegularFile) total += attrs.size()
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException) =
                        FileVisitResult.CONTINUE
                },
            )
            total
        }
}

class RemoteFileLister(private val runner: CommandRunner, private val gnuFind: Boolean) :
    FileLister {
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

    override suspend fun listRecursive(dir: String, extensions: Set<String>): List<FileEntry> {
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
            out.trim().split(Regex("\\s+"), limit = 2).first().toLongOrNull()
                ?: throw IOException("unexpected size output: ${out.trim()}")
        return if (gnuFind) n else n * 1024
    }

    private suspend fun execute(argv: List<String>): String {
        val r = runner.run(argv)
        if (!r.ok && r.stdout.isEmpty())
            throw IOException(r.stderr.trim().ifEmpty { "listing failed (exit ${r.exitCode})" })
        return r.stdout
    }

    private companion object {
        const val GNU_SIZE_SCRIPT =
            "[ -d \"\$1\" ] || { echo \"not a directory: \$1\" >&2; exit 1; }; " +
                "find -H \"\$1\" -type f -printf '%s\\n' | awk '{ s += \$1 } END { printf \"%.0f\\n\", s }'"

        const val POSIX_LIST_SCRIPT =
            "[ -d \"\$1\" ] || { echo \"not a directory: \$1\" >&2; exit 1; }; " +
                "for f in \"\$1\"/* \"\$1\"/.[!.]*; do [ -e \"\$f\" ] || continue; " +
                "if [ -d \"\$f\" ]; then t=d; else t=f; fi; " +
                "s=\$(wc -c < \"\$f\" 2>/dev/null || echo 0); " +
                "printf '%s\\t%s\\t0\\t%s\\0' \"\$t\" \"\$s\" \"\${f##*/}\"; done"
    }
}

object FindOutput {
    /**
     * Parses NUL-separated `type\tsize\tmtime\tname` records; the name may itself contain tabs and
     * newlines.
     */
    fun parse(dir: String, output: String, recursive: Boolean): List<FileEntry> =
        output
            .split('\u0000')
            .filter { it.isNotEmpty() }
            .mapNotNull { rec ->
                val f = rec.split('\t', limit = 4)
                if (f.size < 4) return@mapNotNull null
                val rel = f[3]
                FileEntry(
                    name = if (recursive) PosixPath.name(rel) else rel,
                    path = PosixPath.join(dir, rel),
                    isDir = f[0] == "d",
                    size = f[1].trim().toLongOrNull() ?: 0L,
                    mtimeMs = f[2].toBigDecimalOrNull()?.multiply(BigDecimal(1000))?.toLong() ?: 0L,
                )
            }

    /** Parses `find -print0` output of absolute file paths (size and mtime unknown). */
    fun parsePaths(output: String): List<FileEntry> =
        output
            .split('\u0000')
            .filter { it.isNotEmpty() }
            .map { FileEntry(PosixPath.name(it), it, false, 0L, 0L) }
}
