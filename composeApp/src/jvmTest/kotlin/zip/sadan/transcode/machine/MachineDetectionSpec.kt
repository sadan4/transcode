package zip.sadan.transcode.machine

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zip.sadan.transcode.store.MachineSettings
import zip.sadan.transcode.store.OsOverride
import zip.sadan.transcode.store.SettingsStore
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds

private val box = Machine.Remote("box")

private const val POSIX_OK = "HOME=/home/u\nUNAME=Linux\nFFMPEG=1\nENCODERS\n"
private const val WINDOWS_OK = "HOME=C:/Users/u\nOS=windows\nFFMPEG=1\nENCODERS\n"

/** Answers the POSIX probe with [posix] and the PowerShell probe with [windows]. */
private class ProbeRunner(
    val posix: CommandResult,
    val windows: CommandResult,
) : CommandRunner {
    val calls = mutableListOf<String>()
    override val machine: Machine = box

    override suspend fun run(cmd: Cmd): CommandResult =
        if (cmd.argv.first() == PowerShell.EXE) {
            windows.also { calls += "windows" }
        } else {
            posix.also { calls += "posix" }
        }

    override fun start(cmd: Cmd): RunningProcess = throw UnsupportedOperationException()
}

private class Detect(
    posix: CommandResult,
    windows: CommandResult,
    os: OsOverride = OsOverride.Auto,
) {
    val tmp: Path = Files.createTempDirectory("detect")
    val registry = MachineRegistry(tmp.resolve("ctl"))
    val runner = ProbeRunner(posix, windows)
    val store =
        SettingsStore(tmp.resolve("s.json")).also { s ->
            s.update { it.copy(machines = listOf(MachineSettings(box, os = os))) }
        }
    val svc =
        MachineService(registry, store, CoroutineScope(Dispatchers.Default), tmp.resolve("none")) {
            runner
        }

    fun status(): MachineStatus {
        svc.connect(box)
        return runBlocking {
            withTimeout(10_000.milliseconds) {
                svc.status.first {
                    it[box.id] is MachineStatus.Online || it[box.id] is MachineStatus.Offline
                }
            }
        }[box.id]!!
    }
}

class MachineDetectionSpec :
    FunSpec({
        test("a POSIX host stays POSIX and the Windows probe never runs") {
            val d = Detect(CommandResult(0, POSIX_OK, ""), CommandResult(0, WINDOWS_OK, ""))
            (d.status() as MachineStatus.Online).caps.os shouldBe RemoteOs.Posix
            d.runner.calls shouldBe listOf("posix")
            d.registry.commands(box) shouldBe PosixCommands
        }

        test("a failing POSIX probe falls back to the PowerShell probe") {
            val d =
                Detect(
                    CommandResult(
                        1,
                        "",
                        "'sh' is not recognized as an internal or external command",
                    ),
                    CommandResult(0, WINDOWS_OK, ""),
                )
            (d.status() as MachineStatus.Online).caps.os shouldBe RemoteOs.Windows
            d.runner.calls shouldBe listOf("posix", "windows")
            d.registry.commands(box) shouldBe WindowsCommands
        }

        test("a POSIX probe answered by Git's or Cygwin's sh on Windows is redone in PowerShell") {
            val d =
                Detect(
                    CommandResult(
                        0,
                        "HOME=/c/Users/u\nUNAME=MINGW64_NT-10.0-19045\nENCODERS\n",
                        "",
                    ),
                    CommandResult(0, WINDOWS_OK, ""),
                )
            (d.status() as MachineStatus.Online).caps.home shouldBe "C:/Users/u"
            d.registry.commands(box) shouldBe WindowsCommands
        }

        test(
            "a POSIX probe cut short (no UNAME line, as cmd.exe passes it to Git's sh) is redone",
        ) {
            val d =
                Detect(
                    CommandResult(0, "HOME=/c/Users/u\n", ""),
                    CommandResult(0, WINDOWS_OK, ""),
                )
            (d.status() as MachineStatus.Online).caps.os shouldBe RemoteOs.Windows
        }

        test("a POSIX probe without UNAME stays POSIX when PowerShell is not there") {
            val d =
                Detect(CommandResult(0, "HOME=/h\nENCODERS\n", ""), CommandResult(1, "", "nope"))
            (d.status() as MachineStatus.Online).caps.os shouldBe RemoteOs.Posix
            d.registry.commands(box) shouldBe PosixCommands
        }

        test("the OS found is remembered and used after a restart, before reconnecting") {
            val d = Detect(CommandResult(1, "", "not recognized"), CommandResult(0, WINDOWS_OK, ""))
            d.status()
            d.store.settings.value
                .machineSettings(box)
                .detectedOs shouldBe RemoteOs.Windows
            // A restart: new registry and service over the same settings, nothing connected yet.
            val registry = MachineRegistry(d.tmp.resolve("ctl2"))
            MachineService(
                registry,
                SettingsStore(d.tmp.resolve("s.json")),
                CoroutineScope(Dispatchers.Default),
                d.tmp.resolve("none"),
            )
            registry.commands(box) shouldBe WindowsCommands
        }

        test("an OS override applies from the start, before any check") {
            val d =
                Detect(
                    CommandResult(0, POSIX_OK, ""),
                    CommandResult(0, WINDOWS_OK, ""),
                    OsOverride.Windows,
                )
            d.registry.commands(box) shouldBe WindowsCommands
        }

        test("ssh failing (exit 255) does not try PowerShell") {
            val d =
                Detect(
                    CommandResult(255, "", "Connection refused"),
                    CommandResult(0, WINDOWS_OK, ""),
                )
            d.status() shouldBe MachineStatus.Offline("Connection refused")
            d.runner.calls shouldBe listOf("posix")
        }

        test("both probes failing reports both errors") {
            val d =
                Detect(CommandResult(127, "", "sh: not found"), CommandResult(2, "", "ps broke"))
            val st = d.status().shouldBeInstanceOf<MachineStatus.Offline>()
            st.error shouldContain "sh: not found"
            st.error shouldContain "ps broke"
        }

        test("the Windows override runs only the PowerShell probe") {
            val d =
                Detect(
                    CommandResult(0, POSIX_OK, ""),
                    CommandResult(0, WINDOWS_OK, ""),
                    OsOverride.Windows,
                )
            (d.status() as MachineStatus.Online).caps.os shouldBe RemoteOs.Windows
            d.runner.calls shouldBe listOf("windows")
        }

        test("the POSIX override never tries PowerShell") {
            val d =
                Detect(
                    CommandResult(1, "", "nope"),
                    CommandResult(0, WINDOWS_OK, ""),
                    OsOverride.Posix,
                )
            d.status() shouldBe MachineStatus.Offline("nope")
            d.runner.calls shouldBe listOf("posix")
        }

        test("a Windows probe that says it is not Windows is not trusted") {
            val d =
                Detect(
                    CommandResult(1, "", "x"),
                    CommandResult(0, POSIX_OK, ""),
                    OsOverride.Windows,
                )
            d.status().shouldBeInstanceOf<MachineStatus.Offline>()
        }
    })
