package zip.sadan.transcode.fs

private val listOrder = compareBy<FileEntry>({ !it.isDir }, { it.name.lowercase() }, { it.name })

interface FileLister {
    /** Dirs first, then name (case-insensitive). */
    suspend fun list(dir: String): List<FileEntry>

    /** Files only, matching [extensions] (bare lowercase, no dot), sorted by path. */
    suspend fun listRecursive(
        dir: String,
        extensions: Set<String>,
    ): List<FileEntry>

    /**
     * Total bytes of the regular files below [dir]; a symlinked [dir] is followed, symlinks inside
     * it are not.
     */
    suspend fun dirSize(dir: String): Long

    companion object {
        internal fun List<FileEntry>.sortedForList() = sortedWith(listOrder)

        internal fun List<FileEntry>.matching(extensions: Set<String>) =
            filter {
                PosixPath.extension(it.name) in extensions
            }.sortedBy { it.path }
    }
}
