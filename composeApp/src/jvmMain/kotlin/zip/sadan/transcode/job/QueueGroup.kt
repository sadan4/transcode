package zip.sadan.transcode.job

import kotlinx.serialization.Serializable

/**
 * The queue screen lists jobs group by group, in the order the settings give; jobs keep queue order
 * within a group.
 */
@Serializable
enum class QueueGroup(
    val label: String,
    val states: Set<JobState>,
) {
    /** Running a phase, so showing a progress bar. */
    InProgress("In progress", setOf(JobState.StagingIn, JobState.Encoding, JobState.StagingOut)),
    ReadyForReview("Ready for review", setOf(JobState.AwaitingReview)),

    /** Source copied onto the worker; waiting for an encode slot there. */
    Downloaded("Downloaded, waiting to encode", setOf(JobState.Staged)),
    InQueue("In queue", setOf(JobState.Queued, JobState.BlockedLowDisk, JobState.Encoded)),
    Stopped(
        "Failed, cancelled or interrupted",
        setOf(JobState.Failed, JobState.Cancelled, JobState.Interrupted),
    ),
    Done("Replaced or rejected", setOf(JobState.Accepted, JobState.Rejected)),
    ;

    companion object {
        val DEFAULT_ORDER: List<QueueGroup> = entries

        fun of(state: JobState): QueueGroup = entries.first { state in it.states }

        /**
         * [order] without duplicates, with each group it leaves out placed just before the next
         * group after it in default order (appended when there is none). An order saved before a
         * group existed so gets the new group next to the group it was split from.
         */
        fun normalize(order: List<QueueGroup>): List<QueueGroup> {
            val result = order.distinct().toMutableList()
            for (g in entries.reversed()) {
                if (g in result) continue
                val next = entries.drop(g.ordinal + 1).firstOrNull { it in result }
                result.add(next?.let { result.indexOf(it) } ?: result.size, g)
            }
            return result
        }

        /**
         * [jobs] (in queue order) grouped by [order]; stable, so queue order holds within each
         * group.
         */
        fun sort(
            jobs: List<Job>,
            order: List<QueueGroup>,
        ): List<Job> {
            val rank = normalize(order).withIndex().associate { [i, g] -> g to i }
            return jobs.sortedBy { rank.getValue(of(it.state)) }
        }

        /**
         * The [zip.sadan.transcode.store.JobStore.move] delta that swaps job [id] with its
         * neighbour one step in [direction] (-1 up, 1 down) in [sorted] (the [sort] of [jobs]), or
         * null when that neighbour is missing or in another group (moving across groups would
         * change nothing on screen).
         */
        fun moveDelta(
            jobs: List<Job>,
            sorted: List<Job>,
            id: String,
            direction: Int,
        ): Int? {
            val at = sorted.indexOfFirst { it.id == id }
            if (at < 0) return null
            val neighbour = sorted.getOrNull(at + direction) ?: return null
            if (of(neighbour.state) != of(sorted[at].state)) return null
            return jobs.indexOfFirst { it.id == neighbour.id } - jobs.indexOfFirst { it.id == id }
        }
    }
}
