package zip.sadan.transcode.machine

import java.util.Base64

/**
 * Runs PowerShell scripts on a Windows machine, whatever its ssh login shell (`cmd.exe` or
 * PowerShell).
 *
 * The argv is fixed and made only of characters neither shell treats specially: `-EncodedCommand`
 * carries a small bootstrap, and the script itself arrives as one base64 line on stdin. So there is
 * no quoting to get wrong, no command-line length limit, and no codepage to mangle non-ASCII paths.
 * The bootstrap makes stdout UTF-8 with `\n` line ends, silences progress records (which would
 * otherwise arrive on stderr as CLIXML), makes every error terminating, and maps an uncaught error
 * to exit 2 with its message on stderr. `exit <n>` in the script sets the exit code.
 *
 * Targets Windows PowerShell 5.1, the version every supported Windows ships with.
 */
object PowerShell {
    const val EXE = "powershell.exe"

    private val BOOTSTRAP =
        listOf(
                "\$ProgressPreference = 'SilentlyContinue'",
                "\$ErrorActionPreference = 'Stop'",
                "\$u = New-Object System.Text.UTF8Encoding \$false",
                "[Console]::OutputEncoding = \$u",
                "[Console]::Out.NewLine = \"`n\"",
                "\$s = \$u.GetString([Convert]::FromBase64String([Console]::In.ReadLine()))",
                "try { & ([ScriptBlock]::Create(\$s)) } " +
                    "catch { [Console]::Error.WriteLine(\$_.ToString()); exit 2 }",
                "exit 0",
            )
            .joinToString("\n")

    private val ARGV =
        listOf(
            EXE,
            "-NoLogo",
            "-NoProfile",
            "-NonInteractive",
            "-ExecutionPolicy",
            "Bypass",
            "-EncodedCommand",
            Base64.getEncoder().encodeToString(BOOTSTRAP.toByteArray(Charsets.UTF_16LE)),
        )

    fun cmd(script: String): Cmd =
        Cmd(ARGV, Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_8)))

    /** The script a [cmd] made by [PowerShell.cmd] carries; null for any other command. */
    fun script(cmd: Cmd): String? {
        if (cmd.argv != ARGV) return null
        val stdin = cmd.stdin ?: return null
        return try {
            String(Base64.getDecoder().decode(stdin), Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
