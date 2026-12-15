package zip.sadan.transcode.machine

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import zip.sadan.transcode.job.Transfer
import zip.sadan.transcode.job.TransferException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

/** Odd but legal names: quotes, `$`, backtick, wildcard brackets, non-ASCII. */
private const val ODD = $$"it's a $test `x` [1] ünï.mkv"

/**
 * A `cp` that writes the first half of its source, waits, then writes the rest, so the copy
 * script's progress lines are deterministic.
 */
private const val SLOW_CP =
    $$"""#!/bin/sh
shift
size=$(wc -c < "$1")
head -c $((size / 2)) "$1" > "$2"
sleep 2.5
cat "$1" > "$2"
"""

/** A `cp` that never finishes, recording its pid. */
private const val HUNG_CP =
    $$"""#!/bin/sh
echo $$ > "$CP_PID"
exec sleep 60
"""

private fun fakeCp(
    dir: Path,
    script: String,
): Path {
    val bin = Files.createDirectories(dir.resolve("bin"))
    bin.resolve("cp").also {
        it.writeText(script)
        it.toFile().setExecutable(true)
    }
    return bin
}

private fun alive(pid: Long) = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

class CopyProgressSpec :
    FunSpec({
        test("parseCopyProgress reads copied/total") {
            RemoteCommands.parseCopyProgress("50 200") shouldBe 0.25
            RemoteCommands.parseCopyProgress("200 200") shouldBe 1.0
            RemoteCommands.parseCopyProgress("300 200") shouldBe 1.0
            RemoteCommands.parseCopyProgress("0 0") shouldBe null
            RemoteCommands.parseCopyProgress("cp: cannot stat 'x'") shouldBe null
        }

        test("POSIX copy reports the target's size while cp runs") {
            val dir = Files.createTempDirectory("copyprog")
            try {
                val bin = fakeCp(dir, SLOW_CP)
                val src = dir.resolve(ODD).also { it.writeBytes(ByteArray(1000) { i -> i.toByte() }) }
                val dst = dir.resolve("out $ODD")
                val pb = ProcessBuilder(PosixCommands.copy(src.toString(), dst.toString()).argv)
                pb.environment()["PATH"] = "$bin:${System.getenv("PATH")}"
                val p = pb.redirectErrorStream(true).start()
                val lines = p.inputStream.bufferedReader().readLines()
                p.waitFor() shouldBe 0
                lines.mapNotNull(RemoteCommands::parseCopyProgress) shouldContain 0.5
                dst.readBytes() shouldBe src.readBytes()
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("POSIX copy kills cp when its reader goes away") {
            val dir = Files.createTempDirectory("copypipe")
            try {
                val bin = fakeCp(dir, HUNG_CP)
                val pidFile = dir.resolve("cp.pid")
                val src = dir.resolve("a").also { it.writeText("x") }
                val pb = ProcessBuilder(PosixCommands.copy(src.toString(), dir.resolve("b").toString()).argv)
                pb.environment()["PATH"] = "$bin:${System.getenv("PATH")}"
                pb.environment()["CP_PID"] = pidFile.toString()
                val p = pb.start()
                p.inputStream.bufferedReader().readLine()
                p.inputStream.close()
                p.waitFor(10, TimeUnit.SECONDS) shouldBe true
                val cp = Files.readString(pidFile).trim().toLong()
                val deadline = System.currentTimeMillis() + 5_000
                while (alive(cp) && System.currentTimeMillis() < deadline) Thread.sleep(50)
                alive(cp) shouldBe false
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("same-machine Transfer reports progress and keeps cp's error") {
            val dir = Files.createTempDirectory("copytransfer")
            try {
                val transfer =
                    Transfer(MachineRegistry(dir.resolve("ctl")), { true }, { dir.resolve("hop-$it").toString() })
                val src = dir.resolve("a").also { it.writeBytes(ByteArray(1 shl 20)) }
                val seen = mutableListOf<Double?>()
                transfer.copy(
                    "j",
                    Location(Machine.Local, src.toString()),
                    Location(Machine.Local, dir.resolve("b").toString()),
                ) { seen += it }
                seen.last() shouldBe 1.0
                Files.size(dir.resolve("b")) shouldBe (1L shl 20)

                val err =
                    runCatching {
                        transfer.copy(
                            "j",
                            Location(Machine.Local, dir.resolve("missing").toString()),
                            Location(Machine.Local, dir.resolve("c").toString()),
                        ) {}
                    }.exceptionOrNull()
                (err is TransferException) shouldBe true
                err!!.message!! shouldContain "missing"
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        context("Windows copy under pwsh").config(enabled = Pwsh.available) {
            test("prints progress lines and copies every byte") {
                val dir = Files.createTempDirectory("copywin")
                try {
                    val bytes = ByteArray(9 shl 20) { i -> (i * 31).toByte() }
                    val src = dir.resolve(ODD).also { it.writeBytes(bytes) }
                    val dst = dir.resolve("b").also { it.writeText("old and longer than nothing") }
                    val r = Pwsh.runner().run(WindowsCommands.copy(src.toString(), dst.toString()))
                    r.exitCode shouldBe 0
                    r.stdout.lines().first() shouldBe "0 ${bytes.size}"
                    dst.readBytes() shouldBe bytes
                } finally {
                    dir.toFile().deleteRecursively()
                }
            }

            test("a missing source fails with a message") {
                val dir = Files.createTempDirectory("copywin")
                try {
                    val r =
                        Pwsh.runner().run(
                            WindowsCommands.copy(dir.resolve("missing").toString(), dir.resolve("b").toString()),
                        )
                    r.exitCode shouldBe 2
                    r.stderr shouldContain "missing"
                } finally {
                    dir.toFile().deleteRecursively()
                }
            }
        }
    })
