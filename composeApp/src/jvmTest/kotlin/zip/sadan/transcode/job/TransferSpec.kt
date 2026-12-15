package zip.sadan.transcode.job

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import zip.sadan.transcode.machine.Capabilities
import zip.sadan.transcode.machine.CommandRunner.Companion.run
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.MachineRegistry
import zip.sadan.transcode.machine.WindowsCommands
import zip.sadan.transcode.store.MachineSettings
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID

private val sshHost: String? = System.getenv("TRANSCODE_SSH_TEST_HOST")
private val windowsHost: String? = System.getenv("TRANSCODE_SSH_WINDOWS_TEST_HOST")

private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

class TransferSpec :
    FunSpec({
        test("remoteSpec gives a Windows drive path the SFTP form /C:/…") {
            Transfer.remoteSpec("w", "C:/x y/a.mkv") shouldBe "w:/C:/x y/a.mkv"
            Transfer.remoteSpec("box", "/m/a.mkv") shouldBe "box:/m/a.mkv"
            Transfer.remoteSpec("box", "rel/a.mkv") shouldBe "box:rel/a.mkv"
        }

        test("parseRsyncProgress reads the percentage") {
            Transfer.parseRsyncProgress("    32,768  45%   1.02MB/s    0:00:01") shouldBe 0.45
            Transfer.parseRsyncProgress("sending incremental file list") shouldBe null
        }

        test("rsyncArgv keeps the destination last and protects args") {
            val argv = Transfer.rsyncArgv("a", "h:/b c", Path.of("/c"))
            argv.last() shouldBe "h:/b c"
            argv shouldContain "--partial"
            argv shouldContain "-s"
        }

        test("scpArgv forces SFTP mode and ends with -- from to") {
            val argv = Transfer.scpArgv("-a", "h:/b", Path.of("/c"))
            argv.take(2) shouldBe listOf("scp", "-s")
            argv.takeLast(3) shouldBe listOf("--", "-a", "h:/b")
        }

        test("local copy and move handle hostile names and create parents") {
            val dir = Files.createTempDirectory("transfer-local")
            try {
                val registry = MachineRegistry(dir.resolve("ctl"))
                val transfer = Transfer(registry, { true }, { dir.resolve("hop-$it").toString() })
                val src = dir.resolve($$"it's a $test \"x\".mkv")
                val bytes = ByteArray(4096) { it.toByte() }
                Files.write(src, bytes)
                val dst = dir.resolve($$"a/b/c/it's a $test \"x\".mkv")
                transfer.copy(
                    "j",
                    Location(Machine.Local, src.toString()),
                    Location(Machine.Local, dst.toString()),
                    onProgress = {},
                )
                Files.readAllBytes(dst) shouldBe bytes
                Files.exists(src) shouldBe true

                val moved = dir.resolve("m/n/-moved.mkv")
                transfer.copy(
                    "j",
                    Location(Machine.Local, src.toString()),
                    Location(Machine.Local, moved.toString()),
                    move = true,
                    onProgress = {},
                )
                Files.readAllBytes(moved) shouldBe bytes
                Files.exists(src) shouldBe false
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("failed copy throws TransferException") {
            val dir = Files.createTempDirectory("transfer-fail")
            try {
                val transfer =
                    Transfer(
                        MachineRegistry(dir.resolve("ctl")),
                        { true },
                        { dir.resolve("hop-$it").toString() },
                    )
                val err =
                    runCatching {
                        transfer.copy(
                            "j",
                            Location(Machine.Local, dir.resolve("missing").toString()),
                            Location(Machine.Local, dir.resolve("x/y").toString()),
                            onProgress = {},
                        )
                    }.exceptionOrNull()
                (err is TransferException) shouldBe true
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        val remoteA = Location(Machine.Remote("a"), "/x/movie.mkv")
        val remoteB = Location(Machine.Remote("b"), "/y/movie.mkv")

        test("hop dir is removed when the second leg fails") {
            val dir = Files.createTempDirectory("transfer-hopfail")
            try {
                val hop = dir.resolve("hop-j")
                val transfer =
                    Transfer(MachineRegistry(dir.resolve("ctl")), { true }, { hop.toString() })
                var n = 0
                transfer.leg = { _, t, _ ->
                    if (++n == 1) {
                        Files.write(Path.of(t.path), byteArrayOf(1))
                        Files.write(hop.resolve(".movie.mkv.abc123"), byteArrayOf(1))
                    } else {
                        throw TransferException("boom")
                    }
                }
                runCatching { transfer.copyViaHop("j", remoteA, remoteB, onProgress = {}) }
                    .exceptionOrNull()
                    .let { (it is TransferException) shouldBe true }
                Files.exists(hop) shouldBe false
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("a hop dir that cannot be created throws TransferException") {
            val dir = Files.createTempDirectory("transfer-hopmkdir")
            try {
                val blocker = dir.resolve("file").also { Files.write(it, byteArrayOf(1)) }
                val transfer =
                    Transfer(
                        MachineRegistry(dir.resolve("ctl")),
                        { true },
                        { blocker.resolve("hop-$it").toString() },
                    )
                transfer.leg = { _, _, _ -> error("no leg may run") }
                val err =
                    runCatching {
                        transfer.copyViaHop("j", remoteA, remoteB, onProgress = {})
                    }.exceptionOrNull()
                (err is TransferException) shouldBe true
                err!!.message!! shouldContain "cannot create hop dir"
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("hop dir is removed when the transfer is cancelled") {
            val dir = Files.createTempDirectory("transfer-hopcancel")
            try {
                val hop = dir.resolve("hop-j")
                val transfer =
                    Transfer(MachineRegistry(dir.resolve("ctl")), { true }, { hop.toString() })
                val started = CompletableDeferred<Unit>()
                transfer.leg = { _, t, _ ->
                    Files.write(Path.of(t.path), byteArrayOf(1))
                    started.complete(Unit)
                    awaitCancellation()
                }
                val job =
                    launch(Dispatchers.Default) {
                        transfer.copyViaHop("j", remoteA, remoteB, onProgress = {})
                    }
                started.await()
                job.cancelAndJoin()
                Files.exists(hop) shouldBe false
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("remote transfers keep the SHA-256").config(enabledIf = { sshHost != null }) {
            val host = Machine.Remote(sshHost!!)
            val dir = Files.createTempDirectory("transfer-remote")
            val registry =
                MachineRegistry(
                    dir.resolve("ctl").also {
                        Files.createDirectories(
                            it,
                            java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                                java.nio.file.attribute.PosixFilePermissions.fromString(
                                    "rwx------",
                                ),
                            ),
                        )
                    },
                )
            val remoteDir = ".cache/transcode/transfer-test-${UUID.randomUUID()}"
            try {
                val transfer = Transfer(registry, { true }, { dir.resolve("hop-$it").toString() })
                val bytes = ByteArray(1024 * 1024).also { java.util.Random(7).nextBytes(it) }
                val expected = sha256(bytes)
                val local = dir.resolve("src.bin")
                Files.write(local, bytes)

                val r1 = Location(host, $$"$$remoteDir/up/it's a $test.bin")
                transfer.copy("j", Location(Machine.Local, local.toString()), r1, onProgress = {})

                val back = dir.resolve("down/back.bin")
                transfer.copy("j", r1, Location(Machine.Local, back.toString()), onProgress = {})
                sha256(Files.readAllBytes(back)) shouldBe expected

                val r2 = Location(host, "$remoteDir/hop/copy.bin")
                transfer.copyViaHop("j", r1, r2, onProgress = {})
                val back2 = dir.resolve("down/back2.bin")
                transfer.copy("j", r2, Location(Machine.Local, back2.toString()), onProgress = {})
                sha256(Files.readAllBytes(back2)) shouldBe expected
                Files.exists(dir.resolve($$"hop-j/it's a $test.bin")) shouldBe false
            } finally {
                registry.runner(host).run(listOf("rm", "-rf", "--", remoteDir))
                dir.toFile().deleteRecursively()
            }
        }

        test("Windows remote transfers (scp over SFTP) keep the SHA-256").config(
            enabledIf = { windowsHost != null },
        ) {
            val host = Machine.Remote(windowsHost!!)
            val dir = Files.createTempDirectory("transfer-win")
            val ctl = Files.createTempDirectory("tw")
            val registry = MachineRegistry(ctl)
            val runner = registry.runner(host)
            val probe = runner.run(WindowsCommands.capabilityProbe(MachineSettings(host)))
            check(probe.ok) { probe.stderr }
            val caps = Capabilities.parse(probe.stdout)
            registry.setOs(host, caps.os)
            val remoteDir = caps.resolve(".cache/transcode/transfer-test-${UUID.randomUUID()}")
            try {
                val transfer = Transfer(registry, { false }, { dir.resolve("hop-$it").toString() })
                val bytes = ByteArray(1024 * 1024).also { java.util.Random(7).nextBytes(it) }
                val local = dir.resolve("src.bin")
                Files.write(local, bytes)

                val r1 = Location(host, $$"$$remoteDir/up/it's a $test [1].bin")
                transfer.copy("j", Location(Machine.Local, local.toString()), r1, onProgress = {})
                val r2 = Location(host, "$remoteDir/same/copy.bin")
                transfer.copy("j", r1, r2, onProgress = {})
                val back = dir.resolve("down/back.bin")
                transfer.copy("j", r2, Location(Machine.Local, back.toString()), onProgress = {})
                sha256(Files.readAllBytes(back)) shouldBe sha256(bytes)
            } finally {
                runner.run(WindowsCommands.removeTree(remoteDir))
                dir.toFile().deleteRecursively()
                ctl.toFile().deleteRecursively()
            }
        }
    })
