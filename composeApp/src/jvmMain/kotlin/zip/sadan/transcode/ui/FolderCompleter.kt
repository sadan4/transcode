package zip.sadan.transcode.ui

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import zip.sadan.transcode.fs.FileLister
import zip.sadan.transcode.fs.PosixPath

private val logger = KotlinLogging.logger {}

/** Completes the last segment of a typed path to a folder listed by [lister]. */
class FolderCompleter(
    private val lister: FileLister,
    /**
     * Home directory; a leading `~` expands to it. Null when unknown, and then such paths do not
     * complete.
     */
    private val home: String?,
) {
    /** Folder names of the last directory listed, so typing within one folder lists it once. */
    @Volatile private var cache: Pair<String, List<String>>? = null

    /** Forgets the cached listing, so the next [complete] lists the folder again. */
    fun clear() {
        cache = null
    }

    /**
     * [input] with its last segment replaced by the folder that best matches it (see [FuzzyMatch]),
     * ending in `/`. Dot-folders match only when [showHidden] is on or the segment starts with a
     * dot. Null when the last segment is empty, nothing matches, the folder cannot be listed, or
     * [input] is not absolute after expanding a leading `~`.
     */
    suspend fun complete(
        input: String,
        showHidden: Boolean,
    ): String? {
        val slash = input.lastIndexOf('/')
        if (slash < 0) return null
        val query = input.substring(slash + 1)
        if (query.isEmpty()) return null
        val typedDir = input.substring(0, slash + 1)
        val dir =
            PosixPath.trimDir(if (home != null) PosixPath.expandHome(typedDir, home) else typedDir)
        if (!PosixPath.isAbsolute(dir)) return null
        val names =
            cache?.takeIf { it.first == dir }?.second
                ?: try {
                    lister
                        .list(dir)
                        .filter { it.isDir }
                        .map { it.name }
                        .also { cache = dir to it }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.debug(e) { "completion: cannot list $dir" }
                    return null
                }
        val hidden = showHidden || query.startsWith(".")
        val match =
            FuzzyMatch.best(query, if (hidden) names else names.filterNot { it.startsWith(".") })
                ?: return null
        // A Windows machine's `/` lists drives (`C:`), whose paths are their own roots.
        if (dir == "/" && PosixPath.isAbsolute("$match/")) return "$match/"
        return "$typedDir$match/"
    }
}
