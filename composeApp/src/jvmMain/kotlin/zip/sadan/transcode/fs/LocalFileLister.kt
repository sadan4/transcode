package zip.sadan.transcode.fs

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import zip.sadan.transcode.fs.FileLister.Companion.matching
import zip.sadan.transcode.fs.FileLister.Companion.sortedForList
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

class LocalFileLister : FileLister {
    override suspend fun list(dir: String): List<FileEntry> =
        withContext(Dispatchers.IO) {
            Files
                .newDirectoryStream(Path.of(dir))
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
                }.sortedForList()
        }

    override suspend fun listRecursive(
        dir: String,
        extensions: Set<String>,
    ): List<FileEntry> =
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
                                if (attrs.isSymbolicLink) {
                                    runCatching { Files.size(file) }.getOrDefault(0L)
                                } else {
                                    attrs.size()
                                }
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

                    override fun visitFileFailed(
                        file: Path,
                        exc: IOException,
                    ) = FileVisitResult.CONTINUE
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

                    override fun visitFileFailed(
                        file: Path,
                        exc: IOException,
                    ) = FileVisitResult.CONTINUE
                },
            )
            total
        }
}
