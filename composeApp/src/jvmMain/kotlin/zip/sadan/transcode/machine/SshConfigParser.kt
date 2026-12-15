package zip.sadan.transcode.machine

object SshConfigParser {
    fun hosts(configText: String): List<String> {
        val seen = LinkedHashSet<String>()
        for (rawLine in configText.lineSequence()) {
            val line = stripComment(rawLine).trim()
            val keyEnd = line.indexOfFirst { it.isWhitespace() || it == '=' }
            if (keyEnd <= 0) continue
            if (!line.substring(0, keyEnd).equals("host", ignoreCase = true)) continue
            line
                .substring(keyEnd)
                .trimStart { it.isWhitespace() || it == '=' }
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() && '*' !in it && '?' !in it && !it.startsWith("!") }
                .forEach { seen += it }
        }
        return seen.toList()
    }

    private fun stripComment(line: String): String {
        for (i in line.indices) {
            if (line[i] == '#' && (i == 0 || line[i - 1].isWhitespace())) {
                return line.substring(0, i)
            }
        }
        return line
    }
}
