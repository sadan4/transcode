package zip.sadan.transcode.machine

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import zip.sadan.transcode.log.Logging
import zip.sadan.transcode.machine.CommandRunner.Companion.run
import zip.sadan.transcode.machine.CommandRunner.Companion.start

class LoggedRunnerSpec :
    FunSpec({
        test("describe quotes args as a shell would read them") {
            LoggedRunner.describe(Cmd(listOf("test", "-e", "a b"))) shouldBe "test -e 'a b'"
        }

        test("describe shows stdin") {
            LoggedRunner.describe(Cmd(listOf("cat"), "hi")) shouldBe "cat <<< hi"
        }

        test("describe decodes a PowerShell script") {
            LoggedRunner.describe(PowerShell.cmd("Write-Output 'x'")) shouldBe
                "powershell script: Write-Output 'x'"
        }

        test("PowerShell.script is null for other commands") {
            PowerShell.script(Cmd(listOf("powershell.exe"), "abc")) shouldBe null
        }

        test("clip keeps the start, clipStart the end") {
            Logging.clip("abcdef", 3) shouldBe "abc… (3 more chars)"
            Logging.clipStart("abcdef", 3) shouldBe "(3 chars before) …def"
        }

        test("a wrapped runner passes results through") {
            val r =
                runBlocking {
                    LoggedRunner(LocalRunner()).run(listOf("sh", "-c", "echo o; echo e >&2; exit 3"))
                }
            r.exitCode shouldBe 3
            r.stdout shouldBe "o\n"
            r.stderr shouldBe "e\n"
        }

        test("a started process is passed through") {
            val p = LoggedRunner(LocalRunner()).start(listOf("sh", "-c", "exit 4"))
            runBlocking { p.await({}, {}) } shouldBe 4
        }
    })
