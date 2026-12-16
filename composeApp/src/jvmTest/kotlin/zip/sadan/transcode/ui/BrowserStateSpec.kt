package zip.sadan.transcode.ui

import androidx.compose.ui.state.ToggleableState
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import zip.sadan.transcode.fs.FileEntry
import zip.sadan.transcode.fs.FileLister
import zip.sadan.transcode.machine.Machine

private class FakeLister(
    private val tree: Map<String, List<FileEntry>>,
) : FileLister {
    override suspend fun list(dir: String): List<FileEntry> = tree[dir] ?: throw java.io.IOException("no such dir: $dir")

    override suspend fun listRecursive(
        dir: String,
        extensions: Set<String>,
    ): List<FileEntry> =
        tree
            .filterKeys { it == dir || it.startsWith("$dir/") }
            .values
            .flatten()
            .filter { !it.isDir && it.name.substringAfterLast('.').lowercase() in extensions }
            .sortedBy { it.path }

    val sized = mutableListOf<String>()

    override suspend fun dirSize(dir: String): Long {
        sized += dir
        return tree
            .filterKeys { it == dir || it.startsWith("$dir/") }
            .values
            .flatten()
            .filter { !it.isDir }
            .sumOf { it.size }
    }
}

private fun file(
    dir: String,
    name: String,
    size: Long = 10,
    mtime: Long = 0,
) = FileEntry(name, "$dir/$name", false, size, mtime)

private fun dirEntry(
    dir: String,
    name: String,
) = FileEntry(name, "$dir/$name", true, 0, 0)

private val tree =
    mapOf(
        "/" to listOf(dirEntry("", "m")),
        "/m" to
            listOf(
                dirEntry("/m", ".cache"),
                dirEntry("/m", "extras"),
                file("/m", ".h.mkv"),
                file("/m", "a.mkv"),
                file("/m", "b.txt"),
                file("/m", "c.MP4"),
            ),
        "/m/.cache" to listOf(file("/m/.cache", "z.mkv")),
        "/m/extras" to
            listOf(
                file("/m/extras", ".w.mkv"),
                file("/m/extras", "x.mkv"),
                file("/m/extras", "y.srt"),
            ),
    )

private fun state(initial: String = "/m"): BrowserState {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    return BrowserState(Machine.Local, FakeLister(tree), scope, initial)
}

private val sortTree =
    mapOf(
        "/s" to
            listOf(
                dirEntry("/s", "big"),
                dirEntry("/s", "small"),
                dirEntry("/s", ".hid"),
                file("/s", "huge.mkv", 1000, 3),
                file("/s", "mid.mkv", 100, 1),
                file("/s", "tiny.mkv", 1, 2),
            ),
        "/s/big" to listOf(file("/s/big", "v.mkv", 500)),
        "/s/small" to listOf(file("/s/small", "v.mkv", 5)),
        "/s/.hid" to listOf(file("/s/.hid", "v.mkv", 7)),
    )

private fun sortState(lister: FakeLister = FakeLister(sortTree)) =
    BrowserState(
        Machine.Local,
        lister,
        CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        "/s",
    )

class BrowserStateSpec :
    FunSpec({
        test("default sort is by name with dirs first and computes no folder sizes") {
            val lister = FakeLister(sortTree)
            val s = sortState(lister)
            s.sort.value shouldBe BrowserState.Sort(BrowserState.SortKey.Name, descending = false)
            s.entries.value.map { it.name } shouldContainExactly
                listOf("big", "small", "huge.mkv", "mid.mkv", "tiny.mkv")
            lister.sized shouldBe emptyList()
            s.sortBy(BrowserState.SortKey.Name)
            s.entries.value.map { it.name } shouldContainExactly
                listOf("small", "big", "tiny.mkv", "mid.mkv", "huge.mkv")
        }

        test(
            "sorting by size computes visible folder sizes and mixes folders with files, largest first; again flips",
        ) {
            val lister = FakeLister(sortTree)
            val s = sortState(lister)
            s.sortBy(BrowserState.SortKey.Size)
            s.sort.value shouldBe BrowserState.Sort(BrowserState.SortKey.Size, descending = true)
            s.dirSizes.value shouldBe mapOf("/s/big" to 500L, "/s/small" to 5L)
            s.entries.value.map { it.name } shouldContainExactly
                listOf("huge.mkv", "big", "mid.mkv", "small", "tiny.mkv")
            s.sortBy(BrowserState.SortKey.Size)
            s.entries.value.map { it.name } shouldContainExactly
                listOf("tiny.mkv", "small", "mid.mkv", "big", "huge.mkv")
            s.showHidden = true
            s.dirSizes.value["/s/.hid"] shouldBe 7L
            lister.sized.sorted() shouldContainExactly listOf("/s/.hid", "/s/big", "/s/small")
        }

        test("folder sizes are cached across navigation and recomputed on refresh") {
            val lister = FakeLister(sortTree)
            val s = sortState(lister)
            s.sortBy(BrowserState.SortKey.Size)
            s.open("/s/big")
            s.open("/s")
            lister.sized.size shouldBe 2
            s.refresh()
            lister.sized.size shouldBe 4
        }

        test("a folder whose size fails sorts last in either direction") {
            val lister =
                object : FileLister by FakeLister(sortTree) {
                    override suspend fun dirSize(dir: String): Long = if (dir == "/s/big") throw java.io.IOException("denied") else 5
                }
            val s =
                BrowserState(
                    Machine.Local,
                    lister,
                    CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                    "/s",
                )
            s.sortBy(BrowserState.SortKey.Size)
            s.dirSizes.value shouldBe mapOf("/s/big" to null, "/s/small" to 5L)
            s.entries.value
                .last()
                .name shouldBe "big"
            s.sortBy(BrowserState.SortKey.Size)
            s.entries.value
                .last()
                .name shouldBe "big"
            s.error.value shouldBe null
        }

        test("sorting by modified puts newest first") {
            val s = sortState()
            s.sortBy(BrowserState.SortKey.Modified)
            s.entries.value
                .filter { !it.isDir }
                .map { it.name } shouldContainExactly
                listOf("huge.mkv", "tiny.mkv", "mid.mkv")
        }

        test("open loads entries and up goes to the parent") {
            val s = state("/")
            s.open("/m")
            s.dir.value shouldBe "/m"
            s.entries.value.map { it.name } shouldContainExactly listOf("extras", "a.mkv", "c.MP4")
            s.up()
            s.dir.value shouldBe "/"
            s.up()
            s.dir.value shouldBe "/"
        }

        test("on Windows, backslash paths open as slash paths and up() climbs to the drive list") {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val winTree =
                mapOf(
                    "/" to listOf(FileEntry("C:", "C:/", true, 0, 0)),
                    "C:/" to listOf(FileEntry("m", "C:/m", true, 0, 0)),
                    "C:/m" to emptyList(),
                )
            val s =
                BrowserState(
                    Machine.Remote("win"),
                    FakeLister(winTree),
                    scope,
                    "C:/",
                    home = "C:/",
                    windows = true,
                )
            s.open("C:\\m")
            s.dir.value shouldBe "C:/m"
            s.error.value shouldBe null
            s.up()
            s.dir.value shouldBe "C:/"
            s.up()
            s.dir.value shouldBe "/"
            s.entries.value.map { it.path } shouldContainExactly listOf("C:/")
        }

        test("on Windows, completion accepts backslashes") {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val s =
                BrowserState(
                    Machine.Remote("win"),
                    FakeLister(mapOf("C:/" to listOf(FileEntry("media", "C:/media", true, 0, 0)))),
                    scope,
                    "C:/",
                    windows = true,
                )
            s.completion("C:\\me") shouldBe "C:/media/"
        }

        test("a relative path is rejected with an error and no navigation; ~ expands to home") {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val s = BrowserState(Machine.Local, FakeLister(tree), scope, "/m", home = "/m")
            s.open("extras")
            s.dir.value shouldBe "/m"
            s.error.value shouldBe "not an absolute path: extras"
            s.entries.value.map { it.name } shouldContainExactly listOf("extras", "a.mkv", "c.MP4")
            s.open("~/extras")
            s.dir.value shouldBe "/m/extras"
            s.error.value shouldBe null
            s.open("~")
            s.dir.value shouldBe "/m"
        }

        test("completion replaces the last segment with the best matching folder plus a slash") {
            val s = state()
            s.completion("/m/ex") shouldBe "/m/extras/"
            s.completion("/m") shouldBe "/m/"
            s.completion("/m/extras") shouldBe "/m/extras/"
            s.completion("/m/zz") shouldBe null
            s.completion("/") shouldBe null
            s.completion("/m/") shouldBe null
            s.completion("/nope/x") shouldBe null
            s.completion("relative") shouldBe null
            s.completion("rel/x") shouldBe null
        }

        test("completion ignores case and matches letters in order") {
            val s = state()
            s.completion("/m/EX") shouldBe "/m/extras/"
            s.completion("/m/xtr") shouldBe "/m/extras/"
            s.completion("/m/etr") shouldBe "/m/extras/"
            s.completion("/m/a") shouldBe "/m/extras/"
            s.completion("/m/rx") shouldBe null
        }

        test("completion hides dot-folders unless showHidden or the segment starts with a dot") {
            val s = state()
            s.completion("/m/.") shouldBe "/m/.cache/"
            s.completion("/m/.C") shouldBe "/m/.cache/"
            s.completion("/m/ach") shouldBe null
            s.completion("/m/c") shouldBe null
            s.showHidden = true
            s.completion("/m/") shouldBe null
            s.completion("/m/c") shouldBe "/m/.cache/"
            s.completion("/m/ach") shouldBe "/m/.cache/"
        }

        test("completion expands ~ but keeps the typed text") {
            val s =
                BrowserState(
                    Machine.Local,
                    FakeLister(tree),
                    CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                    "/m",
                    home = "/m",
                )
            s.completion("~/E") shouldBe "~/extras/"
        }

        test("completion lists a folder once while typing within it, and again after refresh") {
            var listed = 0
            val counting =
                object : FileLister by FakeLister(tree) {
                    override suspend fun list(dir: String): List<FileEntry> {
                        if (dir == "/m") listed++
                        return tree[dir]!!
                    }
                }
            val s =
                BrowserState(
                    Machine.Local,
                    counting,
                    CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                    "/",
                )
            s.completion("/m/e")
            s.completion("/m/ex")
            listed shouldBe 1
            s.refresh()
            s.completion("/m/ext")
            listed shouldBe 2
        }

        test("showAll reveals non-video files") {
            val s = state()
            s.entries.value.map { it.name } shouldContainExactly listOf("extras", "a.mkv", "c.MP4")
            s.showAll = true
            s.entries.value.map { it.name } shouldContainExactly
                listOf("extras", "a.mkv", "b.txt", "c.MP4")
        }

        test("hidden entries are off by default and showHidden reveals them, respecting showAll") {
            val s = state()
            s.showHidden shouldBe false
            s.showHidden = true
            s.entries.value.map { it.name } shouldContainExactly
                listOf(".cache", "extras", ".h.mkv", "a.mkv", "c.MP4")
            s.showAll = true
            s.entries.value.map { it.name } shouldContainExactly
                listOf(".cache", "extras", ".h.mkv", "a.mkv", "b.txt", "c.MP4")
            s.showHidden = false
            s.entries.value.map { it.name } shouldContainExactly
                listOf("extras", "a.mkv", "b.txt", "c.MP4")
        }

        test("videosUnder lists videos recursively, honouring showHidden, without selecting") {
            val s = state()
            s.videosUnder("/m/extras").map { it.path } shouldBe listOf("/m/extras/x.mkv")
            s.showHidden = true
            s.videosUnder("/m/extras").map { it.path } shouldBe
                listOf("/m/extras/.w.mkv", "/m/extras/x.mkv")
            s.selected.value shouldBe emptySet()
        }

        test("selectAllVideos and selectRecursive skip hidden files and dirs unless showHidden") {
            val s = state()
            s.selectAllVideos()
            s.selected.value shouldBe setOf("/m/a.mkv", "/m/c.MP4")
            s.clearSelection()
            s.selectRecursive("/m")
            s.selected.value shouldBe setOf("/m/a.mkv", "/m/c.MP4", "/m/extras/x.mkv")
            s.clearSelection()
            s.showHidden = true
            s.selectAllVideos()
            s.selected.value shouldBe setOf("/m/.h.mkv", "/m/a.mkv", "/m/c.MP4")
            s.clearSelection()
            s.selectRecursive("/m")
            s.selected.value shouldBe
                setOf(
                    "/m/.cache/z.mkv",
                    "/m/.h.mkv",
                    "/m/a.mkv",
                    "/m/c.MP4",
                    "/m/extras/.w.mkv",
                    "/m/extras/x.mkv",
                )
        }

        test("selectRecursive inside a hidden dir keeps its files when showHidden is off") {
            val s = state()
            s.selectRecursive("/m/.cache")
            s.selected.value shouldBe setOf("/m/.cache/z.mkv")
        }

        test("a failing listing sets error and clears entries") {
            val s = state()
            s.open("/nope")
            s.error.value shouldBe "no such dir: /nope"
            s.entries.value shouldBe emptyList()
            s.loading.value shouldBe false
        }

        test("toggle adds then removes") {
            val s = state()
            s.toggle("/m/a.mkv")
            s.selected.value shouldBe setOf("/m/a.mkv")
            s.toggle("/m/a.mkv")
            s.selected.value shouldBe emptySet()
            s.selectionRoot.value shouldBe null
        }

        test(
            "toggleRange selects listed files between the last toggled entry and the target, either direction",
        ) {
            val s = sortState()
            s.toggle("/s/huge.mkv")
            s.toggleRange("/s/tiny.mkv")
            s.selected.value shouldBe setOf("/s/huge.mkv", "/s/mid.mkv", "/s/tiny.mkv")
            s.clearSelection()
            s.toggle("/s/tiny.mkv")
            s.toggleRange("/s/mid.mkv")
            s.selected.value shouldBe setOf("/s/mid.mkv", "/s/tiny.mkv")
        }

        test("toggleRange from a focused row skips folders") {
            val s = sortState()
            s.focus(s.entries.value.first { it.name == "big" })
            s.toggleRange("/s/mid.mkv")
            s.selected.value shouldBe setOf("/s/huge.mkv", "/s/mid.mkv")
        }

        test("toggleRange onto a selected target deselects the range") {
            val s = sortState()
            s.selectAllVideos()
            s.toggle("/s/huge.mkv")
            s.toggleRange("/s/mid.mkv")
            s.selected.value shouldBe setOf("/s/tiny.mkv")
        }

        test(
            "toggleRange without an anchor toggles a file and ignores a folder; navigating drops the anchor",
        ) {
            val s = sortState()
            s.toggleRange("/s/big")
            s.selected.value shouldBe emptySet()
            s.toggleRange("/s/mid.mkv")
            s.selected.value shouldBe setOf("/s/mid.mkv")
            s.refresh()
            s.toggleRange("/s/tiny.mkv")
            s.selected.value shouldBe setOf("/s/mid.mkv", "/s/tiny.mkv")
            s.toggleRange("/s/huge.mkv")
            s.selected.value shouldBe setOf("/s/huge.mkv", "/s/mid.mkv", "/s/tiny.mkv")
        }

        test(
            "toggleAllListed selects every listed file, not folders or hidden or filtered-out files, then deselects them",
        ) {
            val s = state()
            s.toggle("/m/extras/x.mkv")
            s.listedSelection() shouldBe ToggleableState.Off
            s.toggle("/m/a.mkv")
            s.listedSelection() shouldBe ToggleableState.Indeterminate
            s.toggleAllListed()
            s.selected.value shouldBe setOf("/m/extras/x.mkv", "/m/a.mkv", "/m/c.MP4")
            s.listedSelection() shouldBe ToggleableState.On
            s.toggleAllListed()
            s.selected.value shouldBe setOf("/m/extras/x.mkv")
            s.showAll = true
            s.toggleAllListed()
            s.selected.value shouldBe setOf("/m/extras/x.mkv", "/m/a.mkv", "/m/b.txt", "/m/c.MP4")
        }

        test("listedSelection is off for a folder with no listed files") {
            val s = state("/")
            s.listedSelection() shouldBe ToggleableState.Off
            s.toggleAllListed()
            s.selected.value shouldBe emptySet()
        }

        test("selectAllVideos selects only video files, not dirs") {
            val s = state()
            s.showAll = false
            s.selectAllVideos()
            s.selected.value shouldBe setOf("/m/a.mkv", "/m/c.MP4")
            s.showAll = true
            s.clearSelection()
            s.selectAllVideos()
            s.selected.value shouldBe setOf("/m/a.mkv", "/m/c.MP4")
        }

        test("selectionRoot is the dir where selection began and survives navigation") {
            val s = state()
            s.selectionRoot.value shouldBe null
            s.toggle("/m/a.mkv")
            s.selectionRoot.value shouldBe "/m"
            s.open("/m/extras")
            s.toggle("/m/extras/x.mkv")
            s.selectionRoot.value shouldBe "/m"
            s.clearSelection()
            s.selectionRoot.value shouldBe null
            s.selected.value shouldBe emptySet()
        }

        test("selectRecursive on an empty selection roots at the current dir") {
            val s = state()
            s.selectRecursive("/m/extras")
            s.selected.value shouldBe setOf("/m/extras/x.mkv")
            s.selectionRoot.value shouldBe "/m"
        }

        test("focus is cleared when navigating") {
            val s = state()
            s.focus(s.entries.value[1])
            s.focused.value?.name shouldBe "a.mkv"
            s.open("/m/extras")
            s.focused.value shouldBe null
        }

        test("selectRecursive failure sets error, keeps selection, clears busy") {
            val failing =
                object : FileLister {
                    override suspend fun list(dir: String) = emptyList<FileEntry>()

                    override suspend fun listRecursive(
                        dir: String,
                        extensions: Set<String>,
                    ): List<FileEntry> = throw java.io.IOException("ssh down")

                    override suspend fun dirSize(dir: String): Long = throw java.io.IOException("ssh down")
                }
            val s =
                BrowserState(
                    Machine.Local,
                    failing,
                    CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                    "/m",
                )
            s.toggle("/m/a.mkv")
            s.selectRecursive("/m/extras")
            s.error.value shouldBe "ssh down"
            s.selected.value shouldBe setOf("/m/a.mkv")
            s.busy.value shouldBe false
        }
    })
