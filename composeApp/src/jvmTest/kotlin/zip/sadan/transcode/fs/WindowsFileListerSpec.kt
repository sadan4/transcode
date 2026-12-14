package zip.sadan.transcode.fs

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.longs.shouldBeBetween
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import zip.sadan.transcode.machine.Cmd
import zip.sadan.transcode.machine.CommandResult
import zip.sadan.transcode.machine.CommandRunner
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.Pwsh
import zip.sadan.transcode.machine.RunningProcess

private fun tree(): Path {
    val root = Files.createTempDirectory("winlister")
    root.resolve("it's a \$test `x` [1].mkv").writeText("12345")
    Files.createDirectories(root.resolve("sub/deeper"))
    root.resolve("sub/b.MP4").writeText("abc")
    root.resolve("sub/deeper/c.mkv").writeText("abcdefg")
    root.resolve("c.txt").writeText("x")
    root.resolve(".hidden").writeText("x")
    return root
}

class WindowsFileListerSpec :
    FunSpec({
        test("the root lists ready drives as drive roots") {
            val runner =
                object : CommandRunner {
                    override val machine: Machine = Machine.Remote("w")

                    override suspend fun run(cmd: Cmd) =
                        CommandResult(0, "d\t0\t0\tD:\u0000d\t0\t0\tC:\u0000", "")

                    override fun start(cmd: Cmd): RunningProcess =
                        throw UnsupportedOperationException()
                }
            WindowsFileLister(runner).list("/") shouldBe
                listOf(FileEntry("C:", "C:/", true, 0, 0), FileEntry("D:", "D:/", true, 0, 0))
        }

        context("under pwsh").config(enabled = Pwsh.available) {
            val remote = WindowsFileLister(Pwsh.runner())
            val local = LocalFileLister()

            test("list matches the local lister, sizes and mtimes included") {
                val root = tree().toString()
                val got = remote.list(root)
                val want = local.list(root)
                got.map { Triple(it.name, it.path, it.isDir) } shouldBe
                    want.map { Triple(it.name, it.path, it.isDir) }
                got.zip(want)
                    .filter { !it.first.isDir }
                    .forEach { (g, w) ->
                        g.size shouldBe w.size
                        g.mtimeMs.shouldBeBetween(w.mtimeMs - 1000, w.mtimeMs + 1000)
                    }
            }

            test("listRecursive matches the local lister") {
                val root = tree().toString()
                fun List<FileEntry>.key() = map { listOf(it.name, it.path, it.isDir, it.size) }
                remote.listRecursive(root, setOf("mkv", "mp4")).key() shouldBe
                    local.listRecursive(root, setOf("mkv", "mp4")).key()
            }

            test("dirSize sums the files below, not following inner links") {
                val root = tree()
                Files.createSymbolicLink(root.resolve("dirlink"), root.resolve("sub"))
                remote.dirSize(root.toString()) shouldBe local.dirSize(root.toString())
            }

            test("dir links are dirs and are not recursed into") {
                val root = tree()
                Files.createSymbolicLink(root.resolve("dirlink"), root.resolve("sub"))
                remote.list(root.toString()).first { it.name == "dirlink" }.isDir shouldBe true
                remote
                    .listRecursive(root.toString(), setOf("mkv", "mp4"))
                    .map { it.name }
                    .sorted() shouldBe
                    listOf("b.MP4", "c.mkv", "it's a \$test `x` [1].mkv").sorted()
            }

            test("a missing dir throws IOException") {
                shouldThrow<java.io.IOException> { remote.list("/nonexistent-dir-xyz") }
                shouldThrow<java.io.IOException> { remote.dirSize("/nonexistent-dir-xyz") }
                shouldThrow<java.io.IOException> {
                    remote.listRecursive("/nonexistent-dir-xyz", setOf("mkv"))
                }
            }
        }
    })
