package zip.sadan.transcode.job

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import zip.sadan.transcode.Preset
import zip.sadan.transcode.job.perf.EncodeSample
import zip.sadan.transcode.job.perf.Estimator
import zip.sadan.transcode.job.perf.LinkSample
import zip.sadan.transcode.job.perf.PerfData
import zip.sadan.transcode.job.perf.Work
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine

private val BOX = Machine.Remote("box")
private val NAS = Machine.Remote("nas")
private const val GB = 1_000_000_000L

/** One hour of 1080p. */
private const val HOUR_1080P = 1920.0 * 1080.0 * 3600.0

private fun job(
    id: String,
    source: Machine = Machine.Local,
    worker: Machine = source,
    size: Long = GB,
    state: JobState = JobState.Queued,
    auto: Boolean = true,
) =
    Job(
        id = id,
        source = Location(source, "/m/$id.mkv"),
        worker = worker,
        preset = Preset.DEFAULT,
        output = Location(source, "/m/out/$id.mkv"),
        state = state,
        inputSize = size,
        createdAt = 0,
        auto = auto,
    )

private fun auto(
    j: Job,
    candidates: Set<Machine> = setOf(Machine.Local, BOX, NAS),
    pixels: Double? = HOUR_1080P,
) = Balancer.Item.Auto(j, Work(pixels, j.inputSize), candidates)

private fun node(m: Machine, slots: Int = 1, free: Long? = Long.MAX_VALUE) =
    Balancer.Node(m, slots, free)

/** [rates] = pixel rate per machine for the default preset; every link runs at [link] bytes/s. */
private fun est(
    vararg rates: Pair<Machine, Double>,
    link: Double = 100e6,
    machines: List<Machine> = listOf(Machine.Local, BOX, NAS),
) =
    Estimator(
        PerfData(
            encode =
                rates.map { (m, r) ->
                    EncodeSample(
                        m.id,
                        Preset.DEFAULT.name,
                        pixelRate = r,
                        byteRate = r / 1000,
                        samples = 1,
                    )
                },
            links =
                machines.flatMap { a ->
                    machines.filter { it != a }.map { b -> LinkSample(a.id, b.id, link, 1) }
                },
        ),
    )

private fun Map<String, Balancer.Decision>.machine(id: String) =
    (getValue(id) as Balancer.Decision.Pick).machine

class BalancerSpec :
    FunSpec({
        test("a far machine 10x faster wins over the slow source machine") {
            val plan =
                Balancer.plan(
                    listOf(node(Machine.Local), node(BOX)),
                    listOf(auto(job("a"))),
                    est(Machine.Local to 1e6, BOX to 1e7),
                )
            val pick = plan.getValue("a").shouldBeInstanceOf<Balancer.Decision.Pick>()
            pick.machine shouldBe BOX
            pick.runnerUp shouldBe Machine.Local
        }

        test(
            "a link slow enough to cost more than the encode saves keeps the job on the source machine",
        ) {
            val plan =
                Balancer.plan(
                    listOf(node(Machine.Local), node(BOX)),
                    listOf(auto(job("a"))),
                    est(Machine.Local to 1e6, BOX to 1e7, link = 50_000.0),
                )
            plan.machine("a") shouldBe Machine.Local
        }

        test("a busy fast machine is waited for, until its backlog makes the slower one quicker") {
            // box is 3x local; one slot each; links are free for these sizes.
            val jobs = (1..4).map { job("j$it", size = 1) }
            val plan =
                Balancer.plan(
                    listOf(node(Machine.Local), node(BOX)),
                    jobs.map { auto(it) },
                    est(Machine.Local to 3e6, BOX to 9e6),
                )
            // box: 1/3, 2/3, then 1 h ties local's 1 h (source wins the tie), then 4/3 < local's 2
            // h.
            jobs.map { plan.machine(it.id) } shouldBe listOf(BOX, BOX, Machine.Local, BOX)
        }

        test("a running encode holds its slot for its remaining time") {
            val running = job("r", source = BOX, state = JobState.Encoding, auto = false)
            val plan =
                Balancer.plan(
                    listOf(node(Machine.Local), node(BOX)),
                    listOf(
                        Balancer.Item.Pinned(
                            running,
                            Work(null, 0),
                            remainingSec = 100_000.0,
                            running = true,
                        ),
                        auto(job("a")),
                    ),
                    est(Machine.Local to 1e6, BOX to 1e7),
                )
            plan.machine("a") shouldBe Machine.Local
        }

        test("waiting pinned jobs ahead in the queue count toward their worker's backlog") {
            val pinned = (1..3).map { job("p$it", source = BOX, auto = false) }
            val items =
                pinned.map { Balancer.Item.Pinned(it, Work(HOUR_1080P, GB)) } + auto(job("a"))
            val plan =
                Balancer.plan(
                    listOf(node(Machine.Local), node(BOX)),
                    items,
                    est(Machine.Local to 1e6, BOX to 3e6),
                )
            // box: 3 queued hours-at-3x = 3 x 2304 s, then 2304 s more > local's 6912 s alone.
            plan.machine("a") shouldBe Machine.Local
        }

        test(
            "an unmeasured machine is assumed as fast as the fastest measured one, so it gets tried",
        ) {
            val plan =
                Balancer.plan(
                    listOf(node(NAS), node(BOX)),
                    listOf(auto(job("a", source = Machine.Local))),
                    // Local (not a node here) was measured 4x nas; box never was, so it is assumed
                    // to match local.
                    est(NAS to 1e6, Machine.Local to 4e6),
                )
            plan.machine("a") shouldBe BOX
        }

        test(
            "with nothing measured, the source machine wins while it is free, and the next job spills",
        ) {
            val plan =
                Balancer.plan(
                    listOf(node(Machine.Local), node(BOX)),
                    listOf(auto(job("a")), auto(job("b"))),
                    Estimator(PerfData()),
                )
            plan.machine("a") shouldBe Machine.Local
            plan.machine("b") shouldBe BOX
        }

        test("without pixel counts, estimates go by bytes") {
            val plan =
                Balancer.plan(
                    listOf(node(Machine.Local), node(BOX)),
                    listOf(auto(job("a"), pixels = null)),
                    est(Machine.Local to 1e6, BOX to 1e8),
                )
            plan.machine("a") shouldBe BOX
        }

        test(
            "a machine without twice the input free is skipped; none with room = LowDisk; unknown space = None",
        ) {
            val nodes = listOf(node(Machine.Local, free = GB), node(BOX, free = 3 * GB))
            Balancer.plan(nodes, listOf(auto(job("a"))), est(Machine.Local to 1e7, BOX to 1e6))
                .machine("a") shouldBe BOX
            Balancer.plan(listOf(node(Machine.Local, free = GB)), listOf(auto(job("a"))), est())
                .getValue("a") shouldBe Balancer.Decision.LowDisk
            Balancer.plan(listOf(node(Machine.Local, free = null)), listOf(auto(job("a"))), est())
                .getValue("a")
                .shouldBeInstanceOf<Balancer.Decision.None>()
        }

        test("only candidates are considered; none at all = None") {
            val nodes = listOf(node(Machine.Local), node(BOX))
            Balancer.plan(
                    nodes,
                    listOf(auto(job("a"), candidates = setOf(Machine.Local))),
                    est(Machine.Local to 1e6, BOX to 1e9),
                )
                .machine("a") shouldBe Machine.Local
            Balancer.plan(nodes, listOf(auto(job("a"), candidates = setOf(NAS))), est())
                .getValue("a")
                .shouldBeInstanceOf<Balancer.Decision.None>()
        }

        test("more slots run more jobs side by side") {
            val jobs = (1..3).map { job("j$it", size = 1) }
            val plan =
                Balancer.plan(
                    listOf(node(Machine.Local, slots = 1), node(BOX, slots = 2)),
                    jobs.map { auto(it) },
                    est(Machine.Local to 1e6, BOX to 1.5e6),
                )
            jobs.map { plan.machine(it.id) } shouldBe listOf(BOX, BOX, Machine.Local)
        }

        test("simulate gives every placed job its finish time, copy out included") {
            // Local encodes an hour of 1080p in 1000 s; links move 1 GB in 10 s; out ratio 0.5.
            val e = est(Machine.Local to HOUR_1080P / 1000, link = 100e6)
            val running = job("r", state = JobState.Encoding, auto = false)
            val waiting = job("w", auto = false)
            val pulled = job("p", source = BOX, worker = Machine.Local, auto = false)
            val sim =
                Balancer.simulate(
                    listOf(node(Machine.Local)),
                    listOf(
                        Balancer.Item.Pinned(
                            running,
                            Work(HOUR_1080P, GB),
                            remainingSec = 100.0,
                            running = true,
                        ),
                        Balancer.Item.Pinned(waiting, Work(HOUR_1080P, GB)),
                        Balancer.Item.Pinned(pulled, Work(HOUR_1080P, GB)),
                        auto(job("a"), candidates = setOf(Machine.Local)),
                    ),
                    e,
                )
            sim.finishSec.getValue("r") shouldBe 100.0
            sim.finishSec.getValue("w") shouldBe 1100.0
            // Waits for the slot (its copy in is long done), encodes, then 0.5 GB back to box.
            sim.finishSec.getValue("p") shouldBe 2105.0
            sim.finishSec.getValue("a") shouldBe 3100.0
            sim.decisions.keys shouldBe setOf("a")
        }

        test(
            "simulate leaves out a pinned job whose worker is not a node and an unplaceable Auto job",
        ) {
            val sim =
                Balancer.simulate(
                    listOf(node(Machine.Local)),
                    listOf(
                        Balancer.Item.Pinned(job("x", source = BOX, auto = false), Work(null, GB)),
                        auto(job("a"), candidates = setOf(BOX)),
                    ),
                    est(),
                )
            sim.finishSec shouldBe emptyMap()
        }
    })
