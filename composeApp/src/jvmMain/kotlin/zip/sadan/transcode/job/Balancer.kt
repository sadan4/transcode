package zip.sadan.transcode.job

import zip.sadan.transcode.job.perf.Estimator
import zip.sadan.transcode.job.perf.Work
import zip.sadan.transcode.machine.Machine

/**
 * Picks a worker for each Auto job by greedy earliest finish time: it walks the queue in order,
 * simulating each machine's encode slots, and gives each Auto job the machine where it would finish
 * soonest (copy in, wait for a slot, encode, copy out), reserving that slot for the jobs after it.
 * A busy fast machine can therefore beat an idle slow one, and later jobs spill to slower machines
 * once the fast one's backlog makes that quicker. Pure: no IO.
 */
object Balancer {
    /**
     * A machine Auto may use (online, in the pool); [freeBytes] null = disk check failed or
     * unknown.
     */
    data class Node(
        val machine: Machine,
        val slots: Int,
        val freeBytes: Long?,
    )

    sealed interface Item {
        val job: Job

        /**
         * A job whose worker is fixed and that will hold one of its encode slots; [remainingSec] =
         * time left of an encode already running, when known; [readySec] = time left of a stage-in
         * already running, when known.
         */
        data class Pinned(
            override val job: Job,
            val work: Work,
            val remainingSec: Double? = null,
            val running: Boolean = false,
            val readySec: Double? = null,
        ) : Item

        /**
         * An Auto job waiting to be bound; [candidates] = machines that can run its preset (others
         * are skipped).
         */
        data class Auto(
            override val job: Job,
            val work: Work,
            val candidates: Set<Machine>,
        ) : Item
    }

    sealed interface Decision {
        /** Best machine, and the next best (for the wait reason). Times are seconds from now. */
        data class Pick(
            val machine: Machine,
            val finishSec: Double,
            val runnerUp: Machine? = null,
            val runnerUpSec: Double? = null,
        ) : Decision

        /** Every candidate whose free space is known has less than twice the input free. */
        data object LowDisk : Decision

        data class None(
            val reason: String,
        ) : Decision
    }

    fun plan(
        nodes: List<Node>,
        items: List<Item>,
        est: Estimator,
    ): Map<String, Decision> = simulate(nodes, items, est).decisions

    /**
     * [decisions] for the Auto items; [finishSec] = estimated seconds from now until each item's
     * output is back on its source (copy out included), for every item that could be placed.
     */
    data class Simulation(
        val decisions: Map<String, Decision>,
        val finishSec: Map<String, Double>,
    )

    fun simulate(
        nodes: List<Node>,
        items: List<Item>,
        est: Estimator,
    ): Simulation {
        val slots = nodes.associate { it.machine to DoubleArray(it.slots.coerceAtLeast(1)) }
        val order = nodes.withIndex().associate { [i, n] -> n.machine to i }
        val decisions = LinkedHashMap<String, Decision>()
        val finish = LinkedHashMap<String, Double>()
        for (item in items) {
            val job = item.job
            when (item) {
                is Item.Pinned -> {
                    val s = slots[job.worker] ?: continue
                    val ready =
                        when {
                            item.running || job.state == JobState.Staged -> {
                                0.0
                            }

                            item.readySec != null -> {
                                item.readySec
                            }

                            else -> {
                                est.transferSec(
                                    job.inputSize.toDouble(),
                                    job.source.machine,
                                    job.worker,
                                )
                            }
                        }
                    val encode =
                        item.remainingSec ?: est.encodeSec(item.work, job.worker, job.preset.name)
                    val i = s.earliest()
                    s[i] = maxOf(s[i], ready) + encode
                    finish[job.id] = s[i] + est.copyOutSec(job, job.worker)
                }

                is Item.Auto -> {
                    val d = decide(item, nodes, slots, order, est)
                    decisions[job.id] = d
                    if (d is Decision.Pick) finish[job.id] = d.finishSec
                }
            }
        }
        return Simulation(decisions, finish)
    }

    private fun decide(
        item: Item.Auto,
        nodes: List<Node>,
        slots: Map<Machine, DoubleArray>,
        order: Map<Machine, Int>,
        est: Estimator,
    ): Decision {
        val job = item.job
        val src = job.source.machine
        val usable = nodes.filter { it.machine in item.candidates }
        if (usable.isEmpty()) {
            return Decision.None("no Auto machine online can run ${job.preset.name}")
        }
        val known = usable.filter { it.freeBytes != null }
        if (known.isEmpty()) {
            return Decision.None(
                "disk check failed on ${usable.joinToString { label(it.machine) }}",
            )
        }
        val roomy = known.filter { it.freeBytes!! >= job.inputSize * 2 }
        if (roomy.isEmpty()) return Decision.LowDisk

        data class Option(
            val machine: Machine,
            val start: Double,
            val encode: Double,
            val finish: Double,
        )
        val bytes = job.inputSize.toDouble()
        val options =
            roomy
                .map { n ->
                    val m = n.machine
                    val inT = est.transferSec(bytes, src, m)
                    val encT = est.encodeSec(item.work, m, job.preset.name)
                    val outT = est.copyOutSec(job, m)
                    val start = maxOf(slots.getValue(m).let { it[it.earliest()] }, inT)
                    Option(m, start, encT, start + encT + outT)
                }.sortedWith(
                    compareBy<Option>(
                        { it.finish },
                        { if (it.machine == src) 0 else 1 },
                        { order[it.machine] ?: Int.MAX_VALUE },
                    ),
                )
        val best = options.first()
        val s = slots.getValue(best.machine)
        s[s.earliest()] = best.start + best.encode
        val next = options.getOrNull(1)
        return Decision.Pick(best.machine, best.finish, next?.machine, next?.finish)
    }

    private fun DoubleArray.earliest(): Int = indices.minBy { this[it] }

    internal fun label(m: Machine): String =
        when (m) {
            Machine.Local -> "local"
            is Machine.Remote -> m.alias
        }
}
