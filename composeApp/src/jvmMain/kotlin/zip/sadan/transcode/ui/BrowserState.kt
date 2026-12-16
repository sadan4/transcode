package zip.sadan.transcode.ui

import androidx.compose.ui.state.ToggleableState
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import zip.sadan.transcode.fs.FileEntry
import zip.sadan.transcode.fs.FileLister
import zip.sadan.transcode.fs.PosixPath
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.store.Settings

private val logger = KotlinLogging.logger {}

class BrowserState(
    val machine: Machine,
    private val lister: FileLister,
    private val scope: CoroutineScope,
    initialDir: String,
    /** Home directory on [machine]; a leading `~` in [open] expands to it. */
    val home: String = initialDir,
    /** [machine] is Windows: typed `\\` become `/`. */
    private val windows: Boolean = false,
    private val videoExtensions: () -> Set<String> = { Settings().videoExtensions.toSet() },
) {
    private val dirState = MutableStateFlow(initialDir)
    private val rawEntries = MutableStateFlow<List<FileEntry>>(emptyList())
    private val entriesState = MutableStateFlow<List<FileEntry>>(emptyList())
    private val loadingState = MutableStateFlow(false)
    private val errorState = MutableStateFlow<String?>(null)
    private val selectedState = MutableStateFlow<Set<String>>(emptySet())
    private val selectionRootState = MutableStateFlow<String?>(null)
    private val focusedState = MutableStateFlow<FileEntry?>(null)

    /**
     * Path of the entry last focused or toggled in the current dir; where a [toggleRange] starts.
     */
    @Volatile private var anchor: String? = null
    private val showAllState = MutableStateFlow(false)
    private val showHiddenState = MutableStateFlow(false)
    private val busyState = MutableStateFlow(false)
    private val sortState = MutableStateFlow(Sort(SortKey.Name, descending = false))
    private val dirSizesState = MutableStateFlow<Map<String, Long?>>(emptyMap())
    private var loadJob: Job? = null
    private var sizeJob = SupervisorJob(scope.coroutineContext[Job])
    private val sizing =
        java.util.concurrent.ConcurrentHashMap
            .newKeySet<String>()
    private val sizePermits = Semaphore(4)
    private val selectedFiles = java.util.concurrent.ConcurrentHashMap<String, FileEntry>()

    private val completer = FolderCompleter(lister, home)

    val dir: StateFlow<String> = dirState
    val entries: StateFlow<List<FileEntry>> = entriesState
    val loading: StateFlow<Boolean> = loadingState
    val error: StateFlow<String?> = errorState
    val selected: StateFlow<Set<String>> = selectedState
    val focused: StateFlow<FileEntry?> = focusedState

    /** True while a recursive selection is being collected. */
    val busy: StateFlow<Boolean> = busyState
    val showAllFlow: StateFlow<Boolean> = showAllState
    val showHiddenFlow: StateFlow<Boolean> = showHiddenState
    val sort: StateFlow<Sort> = sortState

    /**
     * Computed folder sizes by path; a null value means computing it failed. Missing folders are
     * not computed yet.
     */
    val dirSizes: StateFlow<Map<String, Long?>> = dirSizesState

    enum class SortKey {
        Name,
        Size,
        Modified,
    }

    data class Sort(
        val key: SortKey,
        val descending: Boolean,
    )

    /**
     * Directory that was current when the selection went from empty to non-empty; null when nothing
     * is selected.
     */
    val selectionRoot: StateFlow<String?> = selectionRootState

    var showAll: Boolean
        get() = showAllState.value
        set(value) {
            showAllState.value = value
            applyFilter()
        }

    /** Whether dot-files and dot-dirs are listed and picked up by the select-all actions. */
    var showHidden: Boolean
        get() = showHiddenState.value
        set(value) {
            showHiddenState.value = value
            applyFilter()
        }

    init {
        open(initialDir)
    }

    /**
     * Sorts by [key]; picking the current key again flips the direction. Name starts ascending, the
     * others descending. Sorting by size computes the sizes of the listed folders in the
     * background, and folders sort among the files.
     */
    fun sortBy(key: SortKey) {
        sortState.update {
            if (it.key == key) {
                it.copy(descending = !it.descending)
            } else {
                Sort(key, descending = key != SortKey.Name)
            }
        }
        applyFilter()
    }

    /**
     * Lists [dir]; a leading `~` expands to [home]. A path that is still not absolute only sets
     * [error].
     */
    fun open(path: String) {
        val dir = PosixPath.trimDir(PosixPath.expandHome(PosixPath.normalize(path, windows), home))
        if (!PosixPath.isAbsolute(dir)) {
            errorState.value = "not an absolute path: $path"
            return
        }
        completer.clear()
        if (dir == dirState.value) {
            dirSizesState.update { m -> m.filterKeys { PosixPath.parent(it) != dir } }
        }
        sizeJob.cancel()
        sizeJob = SupervisorJob(scope.coroutineContext[Job])
        sizing.clear()
        dirState.value = dir
        focusedState.value = null
        anchor = null
        loadingState.value = true
        errorState.value = null
        loadJob?.cancel()
        loadJob =
            scope.launch {
                try {
                    rawEntries.value = lister.list(dir)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.warn(e) { "${machine.id}: cannot list $dir" }
                    rawEntries.value = emptyList()
                    errorState.value = e.message ?: e.toString()
                }
                applyFilter()
                loadingState.value = false
            }
    }

    fun up() = open(PosixPath.parent(dirState.value))

    fun refresh() = open(dirState.value)

    fun focus(entry: FileEntry?) {
        focusedState.value = entry
        anchor = entry?.path
    }

    fun toggle(path: String) {
        anchor = path
        val cur = selectedState.value
        if (path in cur) {
            setSelection(cur - path)
        } else {
            addToSelection(
                listOf(
                    rawEntries.value.firstOrNull { it.path == path }
                        ?: FileEntry(PosixPath.name(path), path, false, 0, 0),
                ),
            )
        }
    }

    /**
     * Shift-click: gives every listed file from the anchor (the entry last focused or toggled) to
     * [path] the state [path] does not have now, so the range is selected unless [path] already
     * was. Folders in the range are skipped. Without an anchor in the listing it is a plain
     * [toggle], which a folder ignores.
     */
    fun toggleRange(path: String) {
        val list = entriesState.value
        val from = anchor?.let { a -> list.indexOfFirst { it.path == a } } ?: -1
        val to = list.indexOfFirst { it.path == path }
        if (from < 0 || to < 0) {
            if (list.getOrNull(to)?.isDir != true) toggle(path)
            return
        }
        anchor = path
        val range = list.subList(minOf(from, to), maxOf(from, to) + 1).filter { !it.isDir }
        if (path in selectedState.value) {
            setSelection(selectedState.value - range.map { it.path }.toSet())
        } else {
            addToSelection(range)
        }
    }

    fun selectAllVideos() {
        val exts = videoExtensions()
        addToSelection(
            rawEntries.value.filter {
                !it.isDir &&
                    PosixPath.extension(it.name) in exts &&
                    (showHidden || !isHidden(it.name))
            },
        )
    }

    fun clearSelection() = setSelection(emptySet())

    /**
     * How many of the files listed in the current folder are selected: all, some, or none (also
     * when none are listed).
     */
    fun listedSelection(): ToggleableState {
        val files = entriesState.value.filter { !it.isDir }
        val sel = selectedState.value
        val n = files.count { it.path in sel }
        return when (n) {
            0 -> ToggleableState.Off
            files.size -> ToggleableState.On
            else -> ToggleableState.Indeterminate
        }
    }

    /**
     * Deselects the listed files of the current folder when all of them are selected, otherwise
     * selects them all.
     */
    fun toggleAllListed() {
        val files = entriesState.value.filter { !it.isDir }
        if (listedSelection() == ToggleableState.On) {
            setSelection(selectedState.value - files.map { it.path }.toSet())
        } else {
            addToSelection(files)
        }
    }

    /** Videos anywhere under [dir], following [showHidden]; throws when listing fails. */
    suspend fun videosUnder(dir: String): List<FileEntry> {
        val files = lister.listRecursive(dir, videoExtensions())
        if (showHidden) return files
        // Only segments below dir count, so recursing into a hidden dir the user opened still finds
        // its files.
        return files.filter { f -> PosixPath.relativize(dir, f.path).split('/').none(::isHidden) }
    }

    suspend fun selectRecursive(dir: String) {
        busyState.value = true
        try {
            addToSelection(videosUnder(dir))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "${machine.id}: cannot select files under $dir" }
            errorState.value = e.message ?: e.toString()
        } finally {
            busyState.value = false
        }
    }

    /**
     * [input] completed to a folder on [machine]; see [FolderCompleter.complete]. Follows
     * [showHidden].
     */
    suspend fun completion(input: String): String? = completer.complete(PosixPath.normalize(input, windows), showHidden)

    /** Entries of the selected files (sizes included), in selection order. */
    fun selectedEntries(): List<FileEntry> = selectedState.value.mapNotNull { selectedFiles[it] }

    private fun addToSelection(files: List<FileEntry>) {
        if (files.isEmpty()) return
        if (selectedState.value.isEmpty()) selectionRootState.value = dirState.value
        files.forEach { selectedFiles[it.path] = it }
        selectedState.value += files.map { it.path }
    }

    private fun setSelection(paths: Set<String>) {
        selectedFiles.keys.retainAll(paths)
        selectedState.value = paths
        if (paths.isEmpty()) selectionRootState.value = null
    }

    // Size results land from several threads; serialized so a list sorted with older sizes cannot
    // overwrite a newer one.
    @Synchronized
    private fun applyFilter() {
        val exts = videoExtensions()
        val showAll = showAllState.value
        val showHidden = showHiddenState.value
        val visible =
            rawEntries.value.filter {
                (showHidden || !isHidden(it.name)) &&
                    (showAll || it.isDir || PosixPath.extension(it.name) in exts)
            }
        val sort = sortState.value
        if (sort.key == SortKey.Size) computeSizes(visible.filter { it.isDir }.map { it.path })
        entriesState.value = visible.sortedWith(comparator(sort))
    }

    private fun comparator(sort: Sort): Comparator<FileEntry> {
        val byName = compareBy<FileEntry>({ it.name.lowercase() }, { it.name })
        return when (sort.key) {
            SortKey.Name -> {
                compareBy<FileEntry> { !it.isDir }
                    .then(if (sort.descending) byName.reversed() else byName)
            }

            SortKey.Modified -> {
                compareBy<FileEntry> { it.mtimeMs }
                    .let { if (sort.descending) it.reversed() else it }
                    .then(byName)
            }

            SortKey.Size -> {
                val sizes = dirSizesState.value
                val size = { e: FileEntry -> if (e.isDir) sizes[e.path] else e.size }
                // Folders without a size yet (or that failed) go last in either direction.
                val known = compareBy<FileEntry> { size(it) == null }
                val bySize = compareBy<FileEntry> { size(it) ?: 0L }
                known.then(if (sort.descending) bySize.reversed() else bySize).then(byName)
            }
        }
    }

    private fun computeSizes(dirs: List<String>) {
        val job = sizeJob
        for (d in dirs) {
            // Claim first, then check the live map: a finished size is stored before its claim is
            // released.
            if (!sizing.add(d)) continue
            if (d in dirSizesState.value) {
                sizing.remove(d)
                continue
            }
            scope.launch(job) {
                val size =
                    try {
                        sizePermits.withPermit { lister.dirSize(d) }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.debug(e) { "${machine.id}: cannot size $d" }
                        null
                    }
                dirSizesState.update { it + (d to size) }
                sizing.remove(d)
                if (sortState.value.key == SortKey.Size) applyFilter()
            }
        }
    }

    private fun isHidden(name: String) = name.startsWith(".")
}
