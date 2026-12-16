package zip.sadan.transcode.fixup

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import zip.sadan.transcode.fs.FileEntry
import zip.sadan.transcode.machine.Cmd
import zip.sadan.transcode.machine.CommandResult
import zip.sadan.transcode.machine.CommandRunner
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.PosixCommands
import zip.sadan.transcode.machine.RunningProcess

private fun file(path: String) = FileEntry(path.substringAfterLast('/'), path, isDir = false, size = 1, mtimeMs = 0)

private class FakeRunner(
    private val respond: suspend (Cmd) -> CommandResult,
) : CommandRunner {
    override val machine: Machine = Machine.Local
    val ran = mutableListOf<List<String>>()

    override suspend fun run(cmd: Cmd): CommandResult {
        ran += cmd.argv
        return respond(cmd)
    }

    override fun start(cmd: Cmd): RunningProcess = error("not used")
}

class StatsFixupSpec :
    FunSpec({
        val a = file("/m/a.MKV")
        val b = file("/m/b.mkv")
        val c = file("/m/c.mkv")

        test("argv carries the path verbatim") {
            StatsFixup.argv("/m/a 'b' \$c.mkv") shouldBe
                listOf("mkvpropedit", "/m/a 'b' \$c.mkv", "--add-track-statistics-tags")
        }

        test("extension match ignores case") {
            val plan = FixupPlan.of(listOf(a, b, file("/m/c.mp4")), emptySet())
            plan.toFix shouldContainExactly listOf(a, b)
            plan.notMkv shouldBe 1
        }

        test("plan of only non-mkv files is empty") {
            val plan = FixupPlan.of(listOf(file("/m/x.mp4"), file("/m/y.avi")), emptySet())
            plan.toFix shouldBe emptyList()
            plan.notMkv shouldBe 2
        }

        test("folders are ignored") {
            val dir = FileEntry("d.mkv", "/m/d.mkv", isDir = true, size = 0, mtimeMs = 0)
            val plan = FixupPlan.of(listOf(dir, b), emptySet())
            plan.toFix shouldContainExactly listOf(b)
            plan.notMkv shouldBe 0
        }

        test("in-use files are skipped") {
            val plan = FixupPlan.of(listOf(a, b), setOf(b.path))
            plan.toFix shouldContainExactly listOf(a)
            plan.inUse shouldContainExactly listOf(b)
        }

        test("exit 0 and 1 succeed, 2 fails with stderr") {
            val results =
                ArrayDeque(
                    listOf(CommandResult(0, "", ""), CommandResult(1, "", "warn"), CommandResult(2, "", "bad\n")),
                )
            val runner = FakeRunner { results.removeFirst() }
            val fixup = StatsFixup(runner, PosixCommands)
            fixup.run(listOf(a, b, c))
            runner.ran shouldContainExactly listOf(a, b, c).map { StatsFixup.argv(it.path) }
            fixup.progress.value.let {
                it.done shouldBe 3
                it.total shouldBe 3
                it.failures shouldBe listOf(FixupFailure(c.path, "bad"))
                it.finished shouldBe true
                it.cancelled shouldBe false
                it.current shouldBe null
            }
        }

        test("a failure without stderr reports the exit code") {
            val fixup = StatsFixup(FakeRunner { CommandResult(2, "", " \n") }, PosixCommands)
            fixup.run(listOf(a))
            fixup.progress.value.failures shouldBe listOf(FixupFailure(a.path, "exit 2"))
        }

        test("failures are collected and the run continues") {
            val runner = FakeRunner { throw IllegalStateException("ssh gone") }
            val fixup = StatsFixup(runner, PosixCommands)
            fixup.run(listOf(a, b, c))
            fixup.progress.value.let {
                it.done shouldBe 3
                it.failures.map { f -> f.reason } shouldBe List(3) { "ssh gone" }
                it.finished shouldBe true
            }
        }

        test("files that become in use during the run are skipped, not edited") {
            val busy = mutableSetOf<String>()
            val runner =
                FakeRunner {
                    busy += c.path
                    CommandResult(0, "", "")
                }
            val fixup = StatsFixup(runner, PosixCommands) { busy }
            fixup.run(listOf(a, b, c))
            runner.ran shouldContainExactly listOf(a, b).map { StatsFixup.argv(it.path) }
            fixup.progress.value.let {
                it.done shouldBe 3
                it.skipped shouldBe listOf(c.path)
                it.failures shouldBe emptyList()
            }
        }

        test("cancel waits for the current file") {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val runner =
                FakeRunner {
                    started.complete(Unit)
                    release.await()
                    CommandResult(0, "", "")
                }
            val fixup = StatsFixup(runner, PosixCommands)
            coroutineScope {
                val run = async { fixup.run(listOf(a, b, c)) }
                started.await()
                fixup.progress.value.current shouldBe a.path
                fixup.cancel()
                release.complete(Unit)
                run.await()
            }
            runner.ran.size shouldBe 1
            fixup.progress.value.let {
                it.done shouldBe 1
                it.cancelled shouldBe true
                it.finished shouldBe true
                it.failures shouldBe emptyList()
            }
        }
    })
