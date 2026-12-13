package zip.sadan.transcode.job

import zip.sadan.transcode.fs.PosixPath

data class PlannedOutput(val input: String, val output: String, val conflict: String?)

object OutputPlanner {
    fun defaultRoot(selectionRoot: String): String = PosixPath.join(PosixPath.parent(selectionRoot), "av1")

    fun plan(
        selectionRoot: String,
        inputs: List<String>,
        outputRoot: String,
        forceMkv: Boolean,
        existing: Set<String>,
        queuedOutputs: Set<String>,
    ): List<PlannedOutput> {
        val outputs = inputs.map { outputFor(selectionRoot, it, outputRoot, forceMkv) }
        val counts = outputs.groupingBy { it }.eachCount()
        val rootInside = isSameOrUnder(selectionRoot, outputRoot)
        return inputs.mapIndexed { i, input ->
            val out = outputs[i]
            val conflict = when {
                !outputRoot.startsWith("/") -> "output folder must be an absolute path"
                rootInside -> "output root inside source folder"
                out == input -> "output is the input"
                out in existing -> "exists"
                out in queuedOutputs -> "already queued"
                counts.getValue(out) > 1 -> "duplicate in batch"
                else -> null
            }
            PlannedOutput(input, out, conflict)
        }
    }

    private fun outputFor(root: String, input: String, outputRoot: String, forceMkv: Boolean): String {
        val rel = if (isUnder(root, input)) PosixPath.relativize(root, input) else PosixPath.name(input)
        val relOut = if (forceMkv) withMkv(rel) else rel
        return PosixPath.join(outputRoot, relOut)
    }

    private fun withMkv(rel: String): String {
        val slash = rel.lastIndexOf('/')
        val dot = rel.lastIndexOf('.')
        return if (dot > slash + 1) rel.substring(0, dot) + ".mkv" else "$rel.mkv"
    }

    private fun isUnder(root: String, p: String): Boolean = p.startsWith(root.trimEnd('/') + "/")

    private fun isSameOrUnder(root: String, p: String): Boolean =
        p.trimEnd('/') == root.trimEnd('/') || isUnder(root, p)
}
