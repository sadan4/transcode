package zip.sadan.transcode.fixup

import zip.sadan.transcode.fs.FileEntry

/**
 * Which picked files a size-metadata fixup edits. Only Matroska carries the statistics tags, so
 * other files are only counted ([notMkv]); files an unfinished job reads are left alone ([inUse]),
 * since editing them would corrupt that read.
 */
data class FixupPlan(
    val toFix: List<FileEntry>,
    val notMkv: Int,
    val inUse: List<FileEntry>,
) {
    companion object {
        /** [inUse] holds the paths of unfinished jobs' sources on the same machine. */
        fun of(
            files: List<FileEntry>,
            inUse: Set<String>,
        ): FixupPlan {
            val mkv = files.filter { !it.isDir && it.name.endsWith(".mkv", ignoreCase = true) }
            val [busy, free] = mkv.partition { it.path in inUse }
            return FixupPlan(free, files.count { !it.isDir } - mkv.size, busy)
        }
    }
}
