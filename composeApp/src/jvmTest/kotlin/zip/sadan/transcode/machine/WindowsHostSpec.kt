package zip.sadan.transcode.machine

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.flow.first
import zip.sadan.transcode.fs.WindowsFileLister
import zip.sadan.transcode.job.Transfer
import zip.sadan.transcode.store.MachineSettings
import zip.sadan.transcode.store.SettingsStore
import java.nio.file.Files
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds

private val windowsHost: String? = System.getenv("TRANSCODE_SSH_WINDOWS_TEST_HOST")

/**
 * [WindowsCommands] and [WindowsFileLister] against a real Windows host, whose Windows PowerShell
 * 5.1 is stricter than the pwsh the other Windows specs run under.
 */
class WindowsHostSpec :
    FunSpec({
        context("Windows host").config(enabledIf = { windowsHost != null }) {
            val host = Machine.Remote(windowsHost ?: "unset")
            val local = Files.createTempDirectory("winhost")
            val registry = MachineRegistry(Files.createTempDirectory("wh"))
            val runner = registry.runner(host)
            val w = WindowsCommands
            val caps =
                runner.run(w.capabilityProbe(MachineSettings(host))).let {
                    check(it.ok) { it.stderr }
                    Capabilities.parse(it.stdout)
                }
            registry.setOs(host, caps.os)
            val root = caps.resolve(".cache/transcode-hosttest-${UUID.randomUUID()}")
            val odd = $$"$$root/it's a $x `y` [1] ünï"

            afterSpec {
                runner.run(w.removeTree(root))
                local.toFile().deleteRecursively()
            }

            test("Auto detection finds Windows behind the cmd.exe login shell") {
                val tmp = Files.createTempDirectory("detect")
                val reg = MachineRegistry(Files.createTempDirectory("wd"))
                val svc =
                    MachineService(
                        reg,
                        SettingsStore(tmp.resolve("s.json")),
                        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default),
                        tmp.resolve("none"),
                    )
                svc.connect(host)
                val st =
                    kotlinx.coroutines
                        .runBlocking {
                            kotlinx.coroutines.withTimeout(60_000.milliseconds) {
                                svc.status.first {
                                    it[host.id] is MachineStatus.Online ||
                                        it[host.id] is MachineStatus.Offline
                                }
                            }
                        }[host.id]
                (st as MachineStatus.Online).caps.os shouldBe RemoteOs.Windows
                reg.commands(host) shouldBe WindowsCommands
            }

            test("the probe reports Windows, a drive-path home and CPUs") {
                caps.os shouldBe RemoteOs.Windows
                caps.home.matches(Regex("^[A-Za-z]:/.*")) shouldBe true
                (caps.cpus!! > 0) shouldBe true
            }

            test("file operations on odd names") {
                runner.run(w.mkdirs(odd)).exitCode shouldBe 0
                val bytes = ByteArray(200_000) { (it * 31 % 256).toByte() }
                val src = local.resolve("src.bin").also { Files.write(it, bytes) }
                val a = "$odd/a.bin"
                Transfer(registry, { false }, { local.resolve("hop-$it").toString() }).copy(
                    "t",
                    Location(Machine.Local, src.toString()),
                    Location(host, a),
                ) {}
                runner.run(w.fileSize(a)).stdout.trim() shouldBe "200000"
                runner.run(w.exists(a)).exitCode shouldBe 0
                runner.run(w.nonEmptyFile(a)).exitCode shouldBe 0
                runner.run(w.exists("$odd/none")).exitCode shouldBe 1

                val b = "$odd/b.bin"
                runner.run(w.copy(a, b)).exitCode shouldBe 0
                runner.run(w.move(a, b, overwrite = false)).exitCode shouldNotBe 0
                runner.run(w.exists(a)).exitCode shouldBe 0
                runner.run(w.move(a, b, overwrite = true)).exitCode shouldBe 0
                runner.run(w.exists(a)).exitCode shouldBe 1
                runner.run(w.existingPaths(listOf(a, b))).stdout shouldBe "$b\u0000"

                val p = runner.start(w.streamFrom(b, 100_000))
                p.closeStdin()
                val got = p.process.inputStream.readBytes()
                p.process.waitFor() shouldBe 0
                got.contentEquals(bytes.copyOfRange(100_000, bytes.size)) shouldBe true

                (w.parseFreeBytes(runner.run(w.freeBytes(odd)).stdout) > 0L) shouldBe true
                runner.run(w.remove(b)).exitCode shouldBe 0
                runner.run(w.removeEmptyDir(odd)).exitCode shouldBe 0
            }

            test("tail reads the last lines of a long file") {
                runner.run(w.mkdirs(odd)).exitCode shouldBe 0
                val log = local.resolve("log.txt")
                Files.writeString(log, (1..20_000).joinToString("\n", postfix = "\n") { "l$it ü" })
                val remote = "$odd/log.txt"
                Transfer(registry, { false }, { local.resolve("hop-$it").toString() }).copy(
                    "t",
                    Location(Machine.Local, log.toString()),
                    Location(host, remote),
                ) {}
                runner.run(w.tailLines(remote, 2)).stdout shouldBe "l19999 ü\nl20000 ü\n"
            }

            test("exec passes the exit code through") {
                runner.run(w.exec(listOf("cmd.exe", "/c", "exit 3"))).exitCode shouldBe 3
            }

            test("the lister lists drives, dirs, files below and sizes") {
                val lister = WindowsFileLister(runner)
                lister.list("/").map { it.path } shouldContain "C:/"
                runner.run(w.mkdirs("$odd/sub")).exitCode shouldBe 0
                val src = local.resolve("v.mkv").also { Files.write(it, ByteArray(10)) }
                Transfer(registry, { false }, { local.resolve("hop-$it").toString() }).copy(
                    "t",
                    Location(Machine.Local, src.toString()),
                    Location(host, "$odd/sub/v.mkv"),
                ) {}
                lister.list(odd).map { it.name to it.isDir } shouldContain ("sub" to true)
                lister.listRecursive(odd, setOf("mkv")).map { it.path } shouldBe
                    listOf("$odd/sub/v.mkv")
                (lister.dirSize(odd) >= 10L) shouldBe true
            }
        }
    })
