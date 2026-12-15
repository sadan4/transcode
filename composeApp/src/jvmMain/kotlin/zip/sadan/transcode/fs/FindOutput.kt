package zip.sadan.transcode.fs

import java.math.BigDecimal

object FindOutput {
    /**
     * Parses NUL-separated `type\tsize\tmtime\tname` records; the name may itself contain tabs and
     * newlines.
     */
    fun parse(
        dir: String,
        output: String,
        recursive: Boolean,
    ): List<FileEntry> =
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
