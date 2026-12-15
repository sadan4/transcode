package zip.sadan.transcode.job

import zip.sadan.transcode.fs.PosixPath

/**
 * Encodes go to a hidden [TEMP_DIR] next to each original, on the same filesystem, so replacing the
 * original after review is a rename.
 */
object OutputPlanner {
    const val TEMP_DIR = ".transcode"

    fun plan(
        inputs: List<String>,
        forceMkv: Boolean,
        existing: Set<String>,
        queuedOutputs: Set<String>,
    ): List<PlannedOutput> {
        val outputs = inputs.map { outputFor(it, forceMkv) }
        val counts = outputs.groupingBy { it }.eachCount()
        return inputs.mapIndexed { i, input ->
            val out = outputs[i]
            val target = targetFor(input, out)
            val conflict =
                when {
                    out in existing -> {
                        "exists"
                    }

                    out in queuedOutputs -> {
                        "already queued"
                    }

                    counts.getValue(out) > 1 -> {
                        "duplicate in batch"
                    }

                    target != input && target in existing -> {
                        "would overwrite ${PosixPath.name(target)}"
                    }

                    else -> {
                        null
                    }
                }
            PlannedOutput(input, out, target, conflict)
        }
    }

    /** Every path [plan] needs to know the existence of. */
    fun pathsToCheck(
        inputs: List<String>,
        forceMkv: Boolean,
    ): List<String> =
        inputs
            .flatMap {
                val out = outputFor(it, forceMkv)
                listOf(out, targetFor(it, out))
            }.distinct()

    fun outputFor(
        input: String,
        forceMkv: Boolean,
    ): String {
        val name = PosixPath.name(input)
        return PosixPath.join(
            PosixPath.join(PosixPath.parent(input), TEMP_DIR),
            if (forceMkv) stem(name) + ".mkv" else name,
        )
    }

    /** The original's folder and name with [output]'s extension. */
    fun targetFor(
        input: String,
        output: String,
    ): String =
        PosixPath.join(
            PosixPath.parent(input),
            stem(PosixPath.name(input)) + ext(PosixPath.name(output)),
        )

    /** True when [path] sits directly in a [TEMP_DIR]. */
    fun inTempDir(path: String): Boolean = PosixPath.name(PosixPath.parent(path)) == TEMP_DIR

    private fun stem(name: String): String = name.lastIndexOf('.').takeIf { it > 0 }?.let { name.substring(0, it) } ?: name

    private fun ext(name: String): String = name.lastIndexOf('.').takeIf { it > 0 }?.let { name.substring(it) } ?: ""
}
