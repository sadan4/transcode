package zip.sadan.transcode.fs

import zip.sadan.transcode.fs.FileLister.Companion.matching
import zip.sadan.transcode.fs.FileLister.Companion.sortedForList
import zip.sadan.transcode.machine.Cmd
import zip.sadan.transcode.machine.CommandRunner
import zip.sadan.transcode.machine.WindowsCommands
import java.io.IOException

/**
 * Lists files on a Windows machine through [WindowsCommands]. `/` lists the ready drives as `C:/`
 * and so on. Linked dirs (symlinks, junctions) show as dirs but are not entered when recursing.
 */
class WindowsFileLister(
    private val runner: CommandRunner,
) : FileLister {
    override suspend fun list(dir: String): List<FileEntry> {
        val d = PosixPath.trimDir(dir)
        val entries =
            if (d == "/") {
                FindOutput.parse(d, execute(WindowsCommands.listDrives()), recursive = false).map {
                    it.copy(path = it.name + "/")
                }
            } else {
                FindOutput.parse(d, execute(WindowsCommands.listDir(d)), recursive = false)
            }
        return entries.sortedForList()
    }

    override suspend fun listRecursive(
        dir: String,
        extensions: Set<String>,
    ): List<FileEntry> {
        val d = PosixPath.trimDir(dir)
        return FindOutput
            .parse(
                d,
                execute(WindowsCommands.listTree(d, extensions)),
                recursive = true,
            ).matching(extensions)
    }

    override suspend fun dirSize(dir: String): Long {
        val out = execute(WindowsCommands.treeSize(PosixPath.trimDir(dir)))
        return out.trim().toLongOrNull()
            ?: throw IOException("unexpected size output: ${out.trim()}")
    }

    private suspend fun execute(cmd: Cmd): String {
        val r = runner.run(cmd)
        if (!r.ok && r.stdout.isEmpty()) {
            throw IOException(r.stderr.trim().ifEmpty { "listing failed (exit ${r.exitCode})" })
        }
        return r.stdout
    }
}
