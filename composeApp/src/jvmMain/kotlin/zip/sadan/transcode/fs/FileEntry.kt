package zip.sadan.transcode.fs

data class FileEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val mtimeMs: Long,
)
