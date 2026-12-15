package zip.sadan.transcode.machine

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

/** Odd but legal names: quotes, `$`, backtick, wildcard brackets, non-ASCII. */
private const val ODD = $$"it's a $test `x` [1] ünï.mkv"

/** [WindowsCommands] file operations under pwsh, against POSIX temp paths. */
class WindowsFileOpsSpec :
    FunSpec({
        val runner = Pwsh.runner()

        fun tmp(): Path = Files.createTempDirectory("winops")

        suspend fun run(cmd: Cmd) = runner.run(cmd)

        context("under pwsh").config(enabled = Pwsh.available) {
            test("mkdirs creates nested dirs and is idempotent") {
                val d = tmp().resolve("a/b c/$ODD")
                run(WindowsCommands.mkdirs(d.toString())).exitCode shouldBe 0
                run(WindowsCommands.mkdirs(d.toString())).exitCode shouldBe 0
                Files.isDirectory(d) shouldBe true
            }

            test("copy replaces the target") {
                val t = tmp()
                val a = t.resolve(ODD).also { it.writeText("new") }
                val b = t.resolve("b").also { it.writeText("old") }
                run(WindowsCommands.copy(a.toString(), b.toString())).exitCode shouldBe 0
                b.readText() shouldBe "new"
                a.exists() shouldBe true
            }

            test("move with overwrite replaces the target") {
                val t = tmp()
                val a = t.resolve(ODD).also { it.writeText("new") }
                val b = t.resolve("b").also { it.writeText("old") }
                run(WindowsCommands.move(a.toString(), b.toString(), overwrite = true))
                    .exitCode shouldBe 0
                b.readText() shouldBe "new"
                a.exists() shouldBe false
            }

            test("move with overwrite to a new path") {
                val t = tmp()
                val a = t.resolve("a").also { it.writeText("x") }
                run(WindowsCommands.move(a.toString(), t.resolve(ODD).toString(), overwrite = true))
                    .exitCode shouldBe 0
                t.resolve(ODD).readText() shouldBe "x"
            }

            test("move without overwrite leaves an existing target and the source alone") {
                val t = tmp()
                val a = t.resolve("a").also { it.writeText("new") }
                val b = t.resolve(ODD).also { it.writeText("old") }
                run(WindowsCommands.move(a.toString(), b.toString(), overwrite = false))
                    .exitCode shouldNotBe 0
                b.readText() shouldBe "old"
                a.readText() shouldBe "new"
                val c = t.resolve("c")
                run(WindowsCommands.move(a.toString(), c.toString(), overwrite = false))
                    .exitCode shouldBe 0
                c.readText() shouldBe "new"
            }

            test("remove deletes a file; a missing one is fine") {
                val f = tmp().resolve(ODD).also { it.writeText("x") }
                run(WindowsCommands.remove(f.toString())).exitCode shouldBe 0
                f.exists() shouldBe false
                run(WindowsCommands.remove(f.toString())).exitCode shouldBe 0
            }

            test("removeTree deletes a dir and its contents; a missing one is fine") {
                val d = tmp().resolve("job")
                Files.createDirectories(d.resolve("x"))
                d.resolve("x/$ODD").writeText("x")
                run(WindowsCommands.removeTree(d.toString())).exitCode shouldBe 0
                d.exists() shouldBe false
                run(WindowsCommands.removeTree(d.toString())).exitCode shouldBe 0
            }

            test("removeEmptyDir removes only an empty dir") {
                val t = tmp()
                val full = Files.createDirectories(t.resolve("full"))
                full.resolve("f").writeText("x")
                val empty = Files.createDirectories(t.resolve(ODD))
                run(WindowsCommands.removeEmptyDir(full.toString())).exitCode shouldNotBe 0
                full.exists() shouldBe true
                run(WindowsCommands.removeEmptyDir(empty.toString())).exitCode shouldBe 0
                empty.exists() shouldBe false
            }

            test("exists is 0 for files and dirs, 1 when missing") {
                val t = tmp()
                val f = t.resolve(ODD).also { it.writeText("") }
                run(WindowsCommands.exists(f.toString())).exitCode shouldBe 0
                run(WindowsCommands.exists(t.toString())).exitCode shouldBe 0
                run(WindowsCommands.exists(t.resolve("nope").toString())).exitCode shouldBe 1
            }

            test("nonEmptyFile is 0 only for a non-empty file") {
                val t = tmp()
                val full = t.resolve(ODD).also { it.writeText("x") }
                val empty = t.resolve("e").also { it.writeText("") }
                run(WindowsCommands.nonEmptyFile(full.toString())).exitCode shouldBe 0
                run(WindowsCommands.nonEmptyFile(empty.toString())).exitCode shouldBe 1
                run(WindowsCommands.nonEmptyFile(t.toString())).exitCode shouldBe 1
                run(WindowsCommands.nonEmptyFile(t.resolve("n").toString())).exitCode shouldBe 1
            }

            test("readText, tailLines and fileSize") {
                val f = tmp().resolve(ODD)
                f.writeText((1..5000).joinToString("\n", postfix = "\n") { "line $it ünï" })
                run(WindowsCommands.readText(f.toString())).stdout shouldBe f.readText()
                run(WindowsCommands.tailLines(f.toString(), 3)).stdout shouldBe
                    "line 4998 ünï\nline 4999 ünï\nline 5000 ünï\n"
                run(WindowsCommands.tailLines(f.toString(), 9000)).stdout shouldBe f.readText()
                run(WindowsCommands.fileSize(f.toString())).stdout.trim() shouldBe
                    Files.size(f).toString()
            }

            test("tailLines of a file without a final newline") {
                val f = tmp().resolve("p").also { it.writeText("a\nb\nc") }
                run(WindowsCommands.tailLines(f.toString(), 2)).stdout shouldBe "b\nc\n"
            }

            test("fileSize of a missing file fails") {
                val r = run(WindowsCommands.fileSize(tmp().resolve("n").toString()))
                r.exitCode shouldNotBe 0
                r.exitCode shouldNotBe 255
            }

            test("existingPaths prints the existing ones, NUL-terminated, in order") {
                val t = tmp()
                val a = t.resolve(ODD).also { it.writeText("x") }
                val b = t.resolve("b").also { it.writeText("x") }
                val r =
                    run(
                        WindowsCommands.existingPaths(
                            listOf(b.toString(), t.resolve("no").toString(), a.toString()),
                        ),
                    )
                r.exitCode shouldBe 0
                r.stdout shouldBe "$b\u0000$a\u0000"
            }

            test("freeBytes creates the dir and reports space") {
                val d = tmp().resolve("x/y")
                val r = run(WindowsCommands.freeBytes(d.toString()))
                r.exitCode shouldBe 0
                Files.isDirectory(d) shouldBe true
                (WindowsCommands.parseFreeBytes(r.stdout) > 0L) shouldBe true
            }

            test("streamFrom sends the bytes from an offset, unchanged") {
                val bytes = ByteArray(300_000) { (it * 7 % 256).toByte() }
                val f = tmp().resolve(ODD).also { it.writeBytes(bytes) }
                for (offset in listOf(0L, 1L, 299_999L, 300_000L)) {
                    val p = runner.start(WindowsCommands.streamFrom(f.toString(), offset))
                    p.closeStdin()
                    val got = p.process.inputStream.readBytes()
                    p.process.waitFor() shouldBe 0
                    got.contentEquals(bytes.copyOfRange(offset.toInt(), bytes.size)) shouldBe true
                }
            }
        }
    })
