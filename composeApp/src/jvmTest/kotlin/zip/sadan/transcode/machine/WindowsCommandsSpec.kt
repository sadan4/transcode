package zip.sadan.transcode.machine

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeEmpty
import zip.sadan.transcode.store.MachineSettings

/**
 * Runs [WindowsCommands] under pwsh on this machine. pwsh 7 accepts more than Windows PowerShell
 * 5.1, so a real Windows host (TRANSCODE_SSH_WINDOWS_TEST_HOST) is still the final check.
 */
class WindowsCommandsSpec :
    FunSpec({
        val runner = Pwsh.runner()

        context("under pwsh").config(enabled = Pwsh.available) {
            test("every script parses, Windows-only branches included") {
                val odd = $$"C:/it's a $x `y` [1]/job"
                val cmds =
                    listOf(
                        WindowsCommands.mkdirs(odd),
                        WindowsCommands.copy(odd, odd),
                        WindowsCommands.move(odd, odd, overwrite = true),
                        WindowsCommands.move(odd, odd, overwrite = false),
                        WindowsCommands.remove(odd),
                        WindowsCommands.removeTree(odd),
                        WindowsCommands.removeEmptyDir(odd),
                        WindowsCommands.exists(odd),
                        WindowsCommands.nonEmptyFile(odd),
                        WindowsCommands.readText(odd),
                        WindowsCommands.tailLines(odd, 3),
                        WindowsCommands.fileSize(odd),
                        WindowsCommands.existingPaths(listOf(odd, odd)),
                        WindowsCommands.freeBytes(odd),
                        WindowsCommands.exec(listOf("ffmpeg", odd, "")),
                        WindowsCommands.streamFrom(odd, 5),
                        WindowsCommands.capabilityProbe(MachineSettings(Machine.Remote("w"))),
                        WindowsCommands.launchEncode(odd, listOf("ffmpeg", "-i", odd)),
                        WindowsCommands.encodeStatus(odd, 42),
                        WindowsCommands.signalEncode(odd, 42, "0"),
                        WindowsCommands.signalEncode(odd, 42, "KILL"),
                        WindowsCommands.listDrives(),
                        WindowsCommands.listDir(odd),
                        WindowsCommands.listTree(odd, setOf("mkv")),
                        WindowsCommands.treeSize(odd),
                    )
                // Parses each script (and the encode wrapper it writes) without running it.
                val check =
                    PowerShell.cmd(
                        $$"""
                        $bad = 0
                        foreach ($b in $${PsQuote.array(cmds.map { it.stdin!! })}) {
                          $s = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($b))
                          $errs = $null
                          $ast = [System.Management.Automation.Language.Parser]::ParseInput($s, [ref]$null, [ref]$errs)
                          foreach ($e in $errs) { [Console]::Out.WriteLine($e.Message + ' :: ' + $e.Extent.Text); $bad++ }
                        }
                        exit $bad
                        """.trimIndent(),
                    )
                val r = runner.run(check)
                r.stdout shouldBe ""
                r.exitCode shouldBe 0
            }

            test("the encode launch passes WMI the job dir with backslashes") {
                val script =
                    String(
                        java.util.Base64
                            .getDecoder()
                            .decode(WindowsCommands.launchEncode("C:/j", listOf("ffmpeg")).stdin!!),
                    )
                val r =
                    runner.run(
                        PowerShell.cmd(
                            $$"""
                            $errs = $null
                            $ast = [System.Management.Automation.Language.Parser]::ParseInput($${PsQuote.literal(script)}, [ref]$null, [ref]$errs)
                            $m = $ast.Find({ param($n) $n -is [System.Management.Automation.Language.InvokeMemberExpressionAst] -and $n.Member.Value -eq 'Replace' -and $n.Expression.Extent.Text -eq '$d' }, $true)
                            [Console]::Out.Write($m.Extent.Text)
                            """.trimIndent(),
                        ),
                    )
                val replace = r.stdout
                runner
                    .run(PowerShell.cmd($$"$d = 'C:/a/b'; [Console]::Out.Write($${replace})"))
                    .stdout shouldBe "C:\\a\\b"
            }

            test("exec passes args through exactly, with stdout, stderr and exit code") {
                val args = listOf("a b", "it's", "\"q\"", "back\\slash\\", "", $$"$x `y", "ünï")
                val r =
                    runner.run(
                        WindowsCommands.exec(
                            listOf("sh", "-c", "printf '%s|' \"$@\"; echo err >&2; exit 4", "sh") +
                                args,
                        ),
                    )
                r.stdout shouldBe args.joinToString("") { "$it|" }
                r.stderr shouldBe "err\n"
                r.exitCode shouldBe 4
            }

            test("exec of a missing program fails without exit 255") {
                val r = runner.run(WindowsCommands.exec(listOf("transcode-no-such-program")))
                (r.exitCode != 0 && r.exitCode != 255) shouldBe true
                r.stderr.shouldNotBeEmpty()
            }

            test("the capability probe reports home, CPUs, ffmpeg and its encoders") {
                val r =
                    runner.run(
                        WindowsCommands.capabilityProbe(MachineSettings(Machine.Remote("w"))),
                    )
                r.exitCode shouldBe 0
                val caps = Capabilities.parse(r.stdout)
                caps.os shouldBe RemoteOs.Windows
                caps.home shouldBe System.getProperty("user.home")
                caps.ffmpeg shouldBe true
                caps.ffprobe shouldBe true
                caps.rsync shouldBe false
                (caps.cpus!! > 0) shouldBe true
                caps.encoders shouldContain "aac"
                r.stdout shouldContain "MKVPROPEDIT="
            }

            test("the capability probe reports a missing ffmpeg") {
                val r =
                    runner.run(
                        WindowsCommands.capabilityProbe(
                            MachineSettings(Machine.Remote("w"), ffmpeg = "/no/ffmpeg"),
                        ),
                    )
                r.exitCode shouldBe 0
                Capabilities.parse(r.stdout).ffmpeg shouldBe false
            }
        }
    })
