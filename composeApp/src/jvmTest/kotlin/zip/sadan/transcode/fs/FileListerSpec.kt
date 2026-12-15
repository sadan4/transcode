package zip.sadan.transcode.fs

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import zip.sadan.transcode.machine.LocalRunner
import java.nio.file.Files
import java.nio.file.Path

private fun tempTree(): Path {
    val root = Files.createTempDirectory("lister")
    Files.writeString(root.resolve($$"it's a $test \"x\".mkv"), "12345")
    Files.createDirectories(root.resolve("sub"))
    Files.writeString(root.resolve("sub/b.MP4"), "abc")
    Files.writeString(root.resolve("c.txt"), "x")
    Files.writeString(root.resolve(".hidden"), "x")
    return root
}

class FileListerSpec :
    FunSpec({
        test("parse non-recursive with tabs and newlines in name") {
            val out = "d\t4096\t1700000000.5\tsub\u0000f\t10\t1700000001.0\ta\tb\nc.mkv\u0000"
            FindOutput.parse("/m", out, recursive = false) shouldBe
                listOf(
                    FileEntry("sub", "/m/sub", true, 4096, 1700000000500),
                    FileEntry("a\tb\nc.mkv", "/m/a\tb\nc.mkv", false, 10, 1700000001000),
                )
        }

        test("parse recursive uses relative path") {
            val out = "f\t5\t1.0\tx/y.mkv\u0000"
            FindOutput.parse("/m", out, recursive = true) shouldBe
                listOf(FileEntry("y.mkv", "/m/x/y.mkv", false, 5, 1000))
        }

        test("parse at root has no double slash") {
            FindOutput.parse("/", "f\t1\t0\tz\u0000", recursive = false).single().path shouldBe "/z"
        }

        test("local recursive finds videos") {
            val root = tempTree()
            val got = LocalFileLister().listRecursive(root.toString(), setOf("mkv", "mp4"))
            got.map { it.name } shouldBe listOf($$"it's a $test \"x\".mkv", "b.MP4")
            got.map { it.path } shouldBe got.map { it.path }.sorted()
            got[0].size shouldBe 5
        }

        test("local list puts dirs first, includes hidden") {
            val root = tempTree()
            val got = LocalFileLister().list(root.toString())
            got.map { it.name to it.isDir } shouldBe
                listOf(
                    "sub" to true,
                    ".hidden" to false,
                    "c.txt" to false,
                    $$"it's a $test \"x\".mkv" to false,
                )
        }

        for (gnu in listOf(true, false)) {
            test("remote gnuFind=$gnu matches local") {
                val root = tempTree().toString()
                val remote = RemoteFileLister(LocalRunner(), gnu)
                val local = LocalFileLister()
                remote.list(root).map { it.name to it.isDir } shouldBe
                    local.list(root).map { it.name to it.isDir }
                remote.listRecursive(root, setOf("mkv", "mp4")).map { it.name } shouldBe
                    local.listRecursive(root, setOf("mkv", "mp4")).map { it.name }
            }
        }

        for (gnu in listOf(true, false)) {
            test("remote nonexistent dir throws IOException gnuFind=$gnu") {
                shouldThrow<java.io.IOException> {
                    RemoteFileLister(LocalRunner(), gnu).list("/nonexistent-dir-xyz")
                }
            }
        }

        test(
            "local dirSize sums regular files below, not following inner symlinks; a symlinked root is followed",
        ) {
            val root = tempTree()
            Files.createSymbolicLink(root.resolve("dirlink"), root.resolve("sub"))
            Files.createSymbolicLink(root.resolve("filelink"), root.resolve("c.txt"))
            val linkedRoot = Files.createTempDirectory("lroot").resolve("linked")
            Files.createSymbolicLink(linkedRoot, root)
            val local = LocalFileLister()
            local.dirSize(root.toString()) shouldBe 5 + 3 + 1 + 1
            local.dirSize(linkedRoot.toString()) shouldBe 10
            local.dirSize(root.resolve("sub").toString()) shouldBe 3
        }

        test("remote gnuFind dirSize matches local") {
            val root = tempTree()
            Files.createSymbolicLink(root.resolve("dirlink"), root.resolve("sub"))
            RemoteFileLister(LocalRunner(), true).dirSize(root.toString()) shouldBe
                LocalFileLister().dirSize(root.toString())
        }

        test("remote POSIX dirSize reports du disk usage") {
            val root = tempTree().toString()
            val size = RemoteFileLister(LocalRunner(), false).dirSize(root)
            (size > 0 && size % 1024 == 0L) shouldBe true
        }

        for (gnu in listOf(true, false)) {
            test("remote dirSize of a nonexistent dir throws IOException gnuFind=$gnu") {
                shouldThrow<java.io.IOException> {
                    RemoteFileLister(LocalRunner(), gnu).dirSize("/nonexistent-dir-xyz")
                }
            }
        }

        test("parse tolerates padded sizes from BSD wc") {
            FindOutput
                .parse("/m", "f\t     123\t0\tx.mkv\u0000", recursive = false)
                .single()
                .size shouldBe 123
        }

        test(
            "symlinks: dir links are dirs and not recursed, file links are files, symlinked root works",
        ) {
            val root = tempTree()
            Files.createSymbolicLink(root.resolve("dirlink"), root.resolve("sub"))
            Files.createSymbolicLink(root.resolve("vidlink.mkv"), root.resolve("sub/b.MP4"))
            val linkedRoot = Files.createTempDirectory("lroot").resolve("linked")
            Files.createSymbolicLink(linkedRoot, root)
            val local = LocalFileLister()
            val remote = RemoteFileLister(LocalRunner(), true)
            for (d in listOf(root.toString(), linkedRoot.toString())) {
                val l = local.list(d)
                l.first { it.name == "dirlink" }.isDir shouldBe true
                l.first { it.name == "vidlink.mkv" }.isDir shouldBe false
                remote.list(d).map { it.name to it.isDir } shouldBe l.map { it.name to it.isDir }
                val lr = local.listRecursive(d, setOf("mkv", "mp4"))
                lr.map { it.name }.sorted() shouldBe
                    listOf("b.MP4", $$"it's a $test \"x\".mkv", "vidlink.mkv").sorted()
                remote.listRecursive(d, setOf("mkv", "mp4")).map { it.name } shouldBe
                    lr.map { it.name }
            }
        }
    })
