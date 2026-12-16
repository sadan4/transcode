package zip.sadan.transcode.machine

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zip.sadan.transcode.machine.CommandRunner.Companion.run
import zip.sadan.transcode.store.MachineSettings
import zip.sadan.transcode.store.SettingsStore
import java.nio.file.Files
import kotlin.time.Duration.Companion.milliseconds

class CapabilitiesSpec :
    FunSpec({
        val output =
            "HOME=/home/u\nFFMPEG=1\nFFPROBE=1\nRSYNC=0\nGNUFIND=1\nENCODERS\n Encoders:\n V..... = Video\n ------\n" +
                " V....D libsvtav1            SVT-AV1\n A....D aac                  AAC\n"

        test("parse reads keys and encoders") {
            Capabilities.parse(output) shouldBe
                Capabilities(
                    "/home/u",
                    ffmpeg = true,
                    ffprobe = true,
                    rsync = false,
                    gnuFind = true,
                    encoders = setOf("libsvtav1", "aac"),
                )
        }

        test("parse reads the OS, POSIX unless the probe says windows") {
            Capabilities.parse(output).os shouldBe RemoteOs.Posix
            Capabilities.parse("HOME=C:/Users/u\r\nOS=windows\r\nENCODERS\r\n").os shouldBe
                RemoteOs.Windows
        }

        test("parse trims CR from values") {
            Capabilities.parse("HOME=C:/Users/u\r\nCPUS=8\r\nFFMPEG=1\r\nENCODERS\r\n").let {
                it.home shouldBe "C:/Users/u"
                it.cpus shouldBe 8
                it.ffmpeg shouldBe true
            }
        }

        test("parse reads uname") {
            Capabilities.parse("HOME=/h\nUNAME=Linux\nENCODERS\n").uname shouldBe "Linux"
            Capabilities.parse(output).uname shouldBe null
        }

        test("on Windows, resolve accepts backslash paths") {
            val caps = Capabilities.parse("HOME=C:/Users/u\nOS=windows\nENCODERS\n")
            caps.resolve("D:\\scratch\\t") shouldBe "D:/scratch/t"
            caps.resolve(".cache\\t") shouldBe "C:/Users/u/.cache/t"
        }

        test("parse reads MKVPROPEDIT, false when 0 or missing") {
            Capabilities.parse("HOME=/h\nMKVPROPEDIT=1\nENCODERS\n").mkvpropedit shouldBe true
            Capabilities.parse("HOME=/h\nMKVPROPEDIT=0\nENCODERS\n").mkvpropedit shouldBe false
            Capabilities.parse(output).mkvpropedit shouldBe false
        }

        test("the POSIX probe reports mkvpropedit, which is not a required tool") {
            Capabilities.script(MachineSettings(Machine.Local)) shouldContain "MKVPROPEDIT="
            Capabilities.parse("HOME=/h\nMKVPROPEDIT=0\nENCODERS\n").missingTools shouldBe emptyList()
        }

        test("the POSIX probe reports uname") {
            Capabilities.script(MachineSettings(Machine.Remote("x"))) shouldContain "UNAME="
        }

        test("parse reads the CPU count, null when missing or not a positive number") {
            Capabilities.parse("HOME=/h\nCPUS=12\nENCODERS\n").cpus shouldBe 12
            Capabilities.parse(output).cpus shouldBe null
            Capabilities.parse("HOME=/h\nCPUS=\nENCODERS\n").cpus shouldBe null
            Capabilities.parse("HOME=/h\nCPUS=0\nENCODERS\n").cpus shouldBe null
        }

        test("resolve keeps absolute and anchors relative to home") {
            val caps = Capabilities.parse(output)
            caps.resolve(".cache/transcode") shouldBe "/home/u/.cache/transcode"
            caps.resolve("/tmp/x") shouldBe "/tmp/x"
        }

        test("resolve keeps Windows drive paths and anchors relative ones to a Windows home") {
            val caps = Capabilities.parse("HOME=C:/Users/u\nENCODERS\n")
            caps.resolve(".cache/transcode") shouldBe "C:/Users/u/.cache/transcode"
            caps.resolve("D:/scratch") shouldBe "D:/scratch"
            caps.resolve("~/x") shouldBe "C:/Users/u/x"
        }

        test("resolve expands a leading ~ to home") {
            val caps = Capabilities.parse(output)
            caps.resolve("~/.cache/transcode") shouldBe "/home/u/.cache/transcode"
            caps.resolve("~") shouldBe "/home/u"
        }

        test("parseDf multiplies available kilobytes") {
            DiskFree.parseDf(
                "Filesystem 1024-blocks Used Available Capacity Mounted on\n/dev/sda1 100 50 42 55% /\n",
            ) shouldBe 42L * 1024
        }

        test("parseDf handles spaces in the filesystem name and the mount point") {
            val header = "Filesystem 1024-blocks Used Available Capacity Mounted on\n"
            DiskFree.parseDf("$header//nas/my share 1000 400 600 40% /mnt/nas\n") shouldBe
                600L * 1024
            DiskFree.parseDf(header + "my pool/data 1000 400 77 84% /mnt/my disk\n") shouldBe
                77L * 1024
        }

        test("script run locally reports ffmpeg and libsvtav1") {
            val r =
                runBlocking {
                    LocalRunner()
                        .run(listOf("sh", "-c", Capabilities.script(MachineSettings(Machine.Local))))
                }
            r.ok shouldBe true
            val caps = Capabilities.parse(r.stdout)
            caps.ffmpeg shouldBe true
            caps.home.isNotEmpty() shouldBe true
            caps.cpus shouldBe Runtime.getRuntime().availableProcessors()
            caps.encoders shouldContain "libsvtav1"
        }

        test("parse reads tool probes; missingTools leaves out optional ones") {
            val caps =
                Capabilities.parse("HOME=/h\nTOOL_nohup=1\nTOOL_vlc=0\nTOOL_setsid=0\nENCODERS\n")
            caps.tools shouldBe mapOf("nohup" to true, "vlc" to false, "setsid" to false)
            caps.missingTools shouldBe listOf("vlc")
        }

        test("script probes local-only tools locally and listing tools remotely") {
            val local = Capabilities.script(MachineSettings(Machine.Local))
            val remote = Capabilities.script(MachineSettings(Machine.Remote("h")))
            (Capabilities.CORE_TOOLS + Capabilities.OPTIONAL_TOOLS).forEach {
                local shouldContain "TOOL_$it="
                remote shouldContain "TOOL_$it="
            }
            Capabilities.LOCAL_TOOLS.forEach {
                local shouldContain "TOOL_$it="
                remote shouldNotContain "TOOL_$it="
            }
            listOf("find", "awk", "du").forEach {
                remote shouldContain "TOOL_$it="
                local shouldNotContain "TOOL_$it="
            }
        }

        test("script run locally finds every required shell tool") {
            val r =
                runBlocking {
                    LocalRunner()
                        .run(listOf("sh", "-c", Capabilities.script(MachineSettings(Machine.Local))))
                }
            val caps = Capabilities.parse(r.stdout)
            caps.tools.keys shouldContainAll Capabilities.CORE_TOOLS + Capabilities.LOCAL_TOOLS
            caps.missingTools.filter { it !in Capabilities.LOCAL_TOOLS } shouldBe emptyList()
        }

        test("remote script checks find plus awk with GNU find, du without") {
            val r =
                runBlocking {
                    LocalRunner()
                        .run(
                            listOf(
                                "sh",
                                "-c",
                                Capabilities.script(MachineSettings(Machine.Remote("h"))),
                            ),
                        )
                }
            val caps = Capabilities.parse(r.stdout)
            caps.tools["find"] shouldBe true
            caps.tools.containsKey(if (caps.gnuFind) "awk" else "du") shouldBe true
            caps.tools.containsKey(if (caps.gnuFind) "du" else "awk") shouldBe false
            caps.missingTools shouldBe emptyList()
        }

        test("rsyncUsable needs rsync on the remote and, when known, locally") {
            val yes = Capabilities.parse("HOME=/h\nRSYNC=1\n")
            val no = Capabilities.parse("HOME=/h\nRSYNC=0\n")
            Capabilities.rsyncUsable(yes, yes) shouldBe true
            Capabilities.rsyncUsable(null, yes) shouldBe true
            Capabilities.rsyncUsable(no, yes) shouldBe false
            Capabilities.rsyncUsable(yes, no) shouldBe false
            Capabilities.rsyncUsable(yes, null) shouldBe false
        }

        test("freeBytes creates the directory and reports space") {
            val dir = Files.createTempDirectory("df").resolve("a b/c")
            (
                runBlocking { DiskFree.freeBytes(LocalRunner(), PosixCommands, dir.toString()) } >
                    0L
            ) shouldBe true
            Files.isDirectory(dir) shouldBe true
        }

        test("machine service connects local and orders machines") {
            val tmp = Files.createTempDirectory("ms")
            val cfg = tmp.resolve("config")
            Files.writeString(cfg, "Host alpha beta\nHost *\n")
            val store = SettingsStore(tmp.resolve("settings.json"))
            store.update { it.copy(manualHosts = listOf("beta", "gamma")) }
            val scope = CoroutineScope(Dispatchers.Default)
            val svc = MachineService(MachineRegistry(tmp.resolve("ctl")), store, scope, cfg)
            svc.allMachines.value shouldBe
                listOf(
                    Machine.Local,
                    Machine.Remote("alpha"),
                    Machine.Remote("beta"),
                    Machine.Remote("gamma"),
                )
            store.update { s ->
                s.copy(
                    machines =
                        s.machines + MachineSettings(Machine.Remote("beta"), enabled = false),
                )
            }
            val expected = listOf(Machine.Local, Machine.Remote("alpha"), Machine.Remote("gamma"))
            withTimeout(10_000.milliseconds) { svc.machines.first { it == expected } }
            svc.connect(Machine.Local)
            val st =
                withTimeout(30_000.milliseconds) {
                    svc.status.first { it[Machine.Local.id] is MachineStatus.Online }
                }
            (st[Machine.Local.id] as MachineStatus.Online).caps.ffmpeg shouldBe true
            svc.capabilities(Machine.Local)!!.ffmpeg shouldBe true
            svc.capabilities(Machine.Remote("alpha")) shouldBe null
        }

        class FakeRunner(
            val onRun: () -> CommandResult,
        ) : CommandRunner {
            override val machine: Machine = Machine.Local

            override suspend fun run(cmd: Cmd): CommandResult = onRun()

            override fun start(cmd: Cmd): RunningProcess = throw UnsupportedOperationException()
        }

        fun offlineFor(onRun: () -> CommandResult): MachineStatus? {
            val tmp = Files.createTempDirectory("ms")
            val svc =
                MachineService(
                    MachineRegistry(tmp.resolve("ctl")),
                    SettingsStore(tmp.resolve("s.json")),
                    CoroutineScope(Dispatchers.Default),
                    tmp.resolve("none"),
                ) {
                    FakeRunner(onRun)
                }
            svc.connect(Machine.Local)
            return runBlocking {
                withTimeout(10_000.milliseconds) {
                    svc.status.first { it[Machine.Local.id] is MachineStatus.Offline }
                }
            }[Machine.Local.id]
        }

        test("runner exception becomes Offline with its message") {
            offlineFor { throw java.io.IOException("boom") } shouldBe MachineStatus.Offline("boom")
        }

        test("non-zero exit becomes Offline with trimmed stderr") {
            offlineFor { CommandResult(255, "", " denied \n") } shouldBe
                MachineStatus.Offline("denied")
        }

        test("non-zero exit with empty stderr reports the exit code") {
            offlineFor { CommandResult(3, "", "") } shouldBe MachineStatus.Offline("exit 3")
        }

        test("output without HOME becomes Offline") {
            val st =
                offlineFor { CommandResult(0, "FFMPEG=1\nENCODERS\n", "") } as MachineStatus.Offline
            st.error shouldContain "HOME"
        }

        test("parse without HOME throws") {
            shouldThrow<IllegalArgumentException> {
                Capabilities.parse("HOME=\nFFMPEG=1\nENCODERS\n")
            }
            shouldThrow<IllegalArgumentException> { Capabilities.parse("FFMPEG=1\n") }
        }

        test("freeBytes throws with stderr on non-zero exit") {
            val e =
                shouldThrow<IllegalStateException> {
                    runBlocking {
                        DiskFree.freeBytes(
                            FakeRunner { CommandResult(1, "", "no space\n") },
                            PosixCommands,
                            "/x",
                        )
                    }
                }
            e.message shouldBe "no space"
        }
    })
