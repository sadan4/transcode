package zip.sadan.transcode.ui

object FuzzyMatch {
    /**
     * Best match for [query] among [names], ignoring case. Better matches first: a prefix in the
     * same case, a prefix in any case, a substring (earlier is better), then the letters of [query]
     * in order with gaps (tighter is better). Ties keep the order of [names]. Null when nothing
     * matches.
     */
    fun best(
        query: String,
        names: List<String>,
    ): String? =
        names
            .withIndex()
            .mapNotNull { [i, name] -> score(query, name)?.let { Triple(it, i, name) } }
            .minWithOrNull(
                compareBy<Triple<Score, Int, String>> { it.first.tier }
                    .thenBy { it.first.cost }
                    .thenBy { it.second },
            )?.third

    private data class Score(
        val tier: Int,
        val cost: Int,
    )

    private fun score(
        query: String,
        name: String,
    ): Score? {
        if (name.startsWith(query)) return Score(0, 0)
        if (name.startsWith(query, ignoreCase = true)) return Score(1, 0)
        val at = name.indexOf(query, ignoreCase = true)
        if (at >= 0) return Score(2, at)
        return tightestSpan(query, name)?.let { Score(3, it) }
    }

    /**
     * Length of the shortest stretch of [name] holding the letters of [query] in order, ignoring
     * case.
     */
    private fun tightestSpan(
        query: String,
        name: String,
    ): Int? {
        var best: Int? = null
        for (start in name.indices) {
            if (!name[start].equals(query[0], ignoreCase = true)) continue
            var q = 1
            var i = start + 1
            while (q < query.length && i < name.length) {
                if (name[i].equals(query[q], ignoreCase = true)) q++
                i++
            }
            if (q < query.length) break // no later start can match all of query either
            val span = i - start
            if (best == null || span < best) best = span
        }
        return best
    }
}
