package zip.sadan.transcode.machine

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

class PowerShellSpec :
    FunSpec({
        test("argv is plain enough to pass cmd.exe and PowerShell unquoted") {
            val c = PowerShell.cmd("exit 0")
            c.argv.first() shouldBe PowerShell.EXE
            c.argv.forEach { ShellQuote.joinForDisplay(listOf(it)) shouldBe it }
        }

        test("argv does not depend on the script; the script goes on stdin") {
            PowerShell.cmd("exit 1").argv shouldBe PowerShell.cmd("exit 2").argv
            PowerShell.cmd("exit 1").stdin!!.all { it.isLetterOrDigit() || it in "+/=" } shouldBe
                true
        }

        context("under pwsh").config(enabled = Pwsh.available) {
            val runner = Pwsh.runner()

            test("stdout is UTF-8 with LF and the exit code passes through") {
                val r = runner.run(PowerShell.cmd("[Console]::Out.WriteLine('hi ünï'); exit 3"))
                r.stdout shouldBe "hi ünï\n"
                r.exitCode shouldBe 3
            }

            test("an exit inside a function ends the script with that code") {
                runner.run(PowerShell.cmd("function f { exit 5 }; f")).exitCode shouldBe 5
            }

            test("an uncaught error exits 2 with the message on stderr") {
                val r = runner.run(PowerShell.cmd("throw 'boom'"))
                r.exitCode shouldBe 2
                r.stderr shouldContain "boom"
            }

            test("non-terminating cmdlet errors are fatal") {
                val r = runner.run(PowerShell.cmd("Get-Item -LiteralPath /no/such/thing; exit 0"))
                r.exitCode shouldBe 2
            }

            test("a script that ends normally exits 0") {
                runner.run(PowerShell.cmd($$"$x = 1")).exitCode shouldBe 0
            }
        }
    })
