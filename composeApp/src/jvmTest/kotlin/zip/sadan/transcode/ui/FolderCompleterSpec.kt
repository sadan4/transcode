package zip.sadan.transcode.ui

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import zip.sadan.transcode.fs.FileEntry
import zip.sadan.transcode.fs.FileLister

class FolderCompleterSpec :
    FunSpec({
        val tree =
            mapOf(
                "/home/u" to
                    listOf(
                        FileEntry("Videos", "/home/u/Videos", true, 0, 0),
                        FileEntry(".local", "/home/u/.local", true, 0, 0),
                        FileEntry("vid.mkv", "/home/u/vid.mkv", false, 1, 0),
                    ),
            )
        val listed = mutableListOf<String>()
        val lister =
            object : FileLister {
                override suspend fun list(dir: String): List<FileEntry> {
                    listed += dir
                    return tree[dir] ?: throw java.io.IOException("no such dir: $dir")
                }

                override suspend fun listRecursive(
                    dir: String,
                    extensions: Set<String>,
                ) = emptyList<FileEntry>()

                override suspend fun dirSize(dir: String) = 0L
            }

        beforeTest { listed.clear() }

        test("completes folders only, keeping a typed ~ as typed") {
            val c = FolderCompleter(lister, "/home/u")
            c.complete("/home/u/vi", showHidden = false) shouldBe "/home/u/Videos/"
            c.complete("~/vi", showHidden = false) shouldBe "~/Videos/"
        }

        test("dot-folders need showHidden or a leading dot") {
            val c = FolderCompleter(lister, "/home/u")
            c.complete("/home/u/lo", showHidden = false) shouldBe null
            c.complete("/home/u/lo", showHidden = true) shouldBe "/home/u/.local/"
            c.complete("/home/u/.l", showHidden = false) shouldBe "/home/u/.local/"
        }

        test("completes below a Windows drive root") {
            val drives =
                object : FileLister {
                    override suspend fun list(dir: String): List<FileEntry> {
                        listed += dir
                        if (dir != "C:/") throw java.io.IOException("no such dir: $dir")
                        return listOf(FileEntry("Users", "C:/Users", true, 0, 0))
                    }

                    override suspend fun listRecursive(
                        dir: String,
                        extensions: Set<String>,
                    ) = emptyList<FileEntry>()

                    override suspend fun dirSize(dir: String) = 0L
                }
            FolderCompleter(drives, "C:/Users/u").complete("C:/us", showHidden = false) shouldBe
                "C:/Users/"
            listed shouldBe listOf("C:/")
        }

        test("completing at the Windows drive list gives a drive root") {
            val drives =
                object : FileLister {
                    override suspend fun list(dir: String): List<FileEntry> =
                        if (dir == "/") {
                            listOf(FileEntry("C:", "C:/", true, 0, 0))
                        } else {
                            throw java.io.IOException("no such dir: $dir")
                        }

                    override suspend fun listRecursive(
                        dir: String,
                        extensions: Set<String>,
                    ) = emptyList<FileEntry>()

                    override suspend fun dirSize(dir: String) = 0L
                }
            FolderCompleter(drives, "C:/Users/u").complete("/c", showHidden = false) shouldBe "C:/"
        }

        test("a ~ path does not complete when home is unknown") {
            FolderCompleter(lister, null).complete("~/vi", showHidden = false) shouldBe null
        }

        test("lists a folder once until cleared") {
            val c = FolderCompleter(lister, "/home/u")
            c.complete("/home/u/v", showHidden = false)
            c.complete("/home/u/vi", showHidden = false)
            listed shouldBe listOf("/home/u")
            c.clear()
            c.complete("/home/u/vid", showHidden = false)
            listed shouldBe listOf("/home/u", "/home/u")
        }
    })
