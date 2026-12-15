package zip.sadan.transcode.machine

object DiskFree {
    /** Creates [dir] on the runner's machine if needed and returns its free bytes. */
    suspend fun freeBytes(
        runner: CommandRunner,
        commands: RemoteCommands,
        dir: String,
    ): Long {
        val r = runner.run(commands.freeBytes(dir))
        if (!r.ok) throw IllegalStateException(r.stderr.trim().ifEmpty { "exit ${r.exitCode}" })
        return commands.parseFreeBytes(r.stdout)
    }

    /**
     * Available KiB from the last line of `df -Pk`, times 1024. Anchored on the Capacity column
     * (`NN%`, preceded by three numbers) rather than on column positions, so spaces in the
     * filesystem name or mount point don't matter.
     */
    fun parseDf(output: String): Long {
        val cols =
            output
                .trim()
                .lines()
                .last()
                .trim()
                .split(Regex("\\s+"))
        val capacity =
            cols.indices.firstOrNull { i ->
                i >= 3 &&
                    CAPACITY.matches(cols[i]) &&
                    (i - 3 until i).all { cols[it].toLongOrNull() != null }
            } ?: throw IllegalArgumentException("unparseable df output: $output")
        return cols[capacity - 1].toLong() * 1024
    }

    private val CAPACITY = Regex("""\d+%""")
}
