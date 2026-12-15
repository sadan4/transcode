package zip.sadan.transcode.job

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import zip.sadan.transcode.Preset
import zip.sadan.transcode.job.perf.EncodeSample
import zip.sadan.transcode.job.perf.Estimator
import zip.sadan.transcode.job.perf.PerfData
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.store.JobStore
import zip.sadan.transcode.store.MachineSettings
import zip.sadan.transcode.store.SettingsStore
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import io.kotest.matchers.string.shouldContain as shouldContainText

private val REMOTE = Machine.Remote("box")

/**
 * Stands in for [JobRunner]: each execute runs the job's next phase and suspends until the test
 * calls [finish] for that job. It persists state the way the real executor does: the phase's active
 * state on start, the result on return, Cancelled on a user cancel and the state it started from on
 * any other cancel.
 */
private class FakeExecutor(
    private val store: JobStore,
) : JobExecutor {
    data class Call(
        val id: String,
        val worker: Machine,
        val phase: Phase,
        val atMs: Long,
    )

    val calls = CopyOnWriteArrayList<Call>()
    val cleaned = CopyOnWriteArrayList<String>()
    val cleanedAt = CopyOnWriteArrayList<Long>()

    /**
     * When set, a cancelled execute waits (uncancellably) for it before persisting, like a slow
     * cancel cleanup.
     */
    @Volatile var cancelGate: CompletableDeferred<Unit>? = null
    val cancelSeen = ConcurrentHashMap<String, Boolean>()
    private val gates = ConcurrentHashMap<String, CompletableDeferred<Job>>()

    /** Running calls per (worker, holds a transfer slot), and the most seen at once. */
    private val active = HashMap<Pair<Machine, Boolean>, Int>()
    private val maxActive = HashMap<Pair<Machine, Boolean>, Int>()

    /** Most encodes seen at once on [m]. */
    fun maxConcurrent(m: Machine): Int = synchronized(this) { maxActive[m to false] ?: 0 }

    /** Most cross-machine copies seen at once on [m]. */
    fun maxTransfers(m: Machine): Int = synchronized(this) { maxActive[m to true] ?: 0 }

    fun phases(): List<Pair<String, Phase>> = calls.map { it.id to it.phase }

    fun started(): List<String> = calls.map { it.id }

    /**
     * Waits until [id] is executing, then makes its execute return the job in [state] (plus
     * [edit]).
     */
    suspend fun finish(
        id: String,
        state: JobState,
        edit: (Job) -> Job = { it },
    ) {
        until { gates[id] != null }
        gates.remove(id)!!.complete(edit(store.get(id)!!.copy(state = state)))
    }

    override suspend fun execute(
        job: Job,
        onProgress: (JobProgress) -> Unit,
        userCancelled: () -> Boolean,
    ): Job {
        val gate = CompletableDeferred<Job>()
        val phase = requireNotNull(job.nextPhase()) { "${job.id} in ${job.state} has no phase" }
        val key = job.worker to job.usesTransferSlot(phase)
        synchronized(this) {
            val n = (active[key] ?: 0) + 1
            active[key] = n
            maxActive[key] = maxOf(maxActive[key] ?: 0, n)
        }
        calls += Call(job.id, job.worker, phase, System.currentTimeMillis())
        val running =
            when (phase) {
                Phase.StageIn -> JobState.StagingIn
                Phase.Encode -> JobState.Encoding
                Phase.StageOut -> JobState.StagingOut
            }
        if (job.state != running) store.upsert(job.copy(state = running))
        onProgress(JobProgress(running, null, null, null, null))
        gates[job.id] = gate
        try {
            return gate.await().also(store::upsert)
        } catch (e: CancellationException) {
            val user = userCancelled()
            cancelSeen[job.id] = user
            cancelGate?.let { g -> withContext(NonCancellable) { g.await() } }
            store.upsert(
                store.get(job.id)!!.copy(state = if (user) JobState.Cancelled else job.state),
            )
            throw e
        } finally {
            gates.remove(job.id, gate)
            synchronized(this) { active[key] = active[key]!! - 1 }
        }
    }

    /**
     * Default mirrors a successful [JobRunner.cleanupInterrupted]: clears cleanupPending on the
     * stored job.
     */
    @Volatile
    var cleanup: suspend (Job) -> Unit = { j ->
        store.get(j.id)?.let { store.upsert(it.copy(cleanupPending = false)) }
    }

    override suspend fun cleanupInterrupted(job: Job) {
        cleaned += job.id
        cleanedAt += System.currentTimeMillis()
        cleanup(job)
    }
}

private suspend fun until(
    timeoutMs: Long = 5_000,
    cond: () -> Boolean,
) {
    withTimeout(timeoutMs.milliseconds) { while (!cond()) delay(10.milliseconds) }
}

/**
 * [source] defaults to the worker: no copies. A job pulled from a server is `job("a",
 * Machine.Local, source = REMOTE)`.
 */
private fun job(
    id: String,
    worker: Machine = Machine.Local,
    state: JobState = JobState.Queued,
    inputSize: Long = 0,
    source: Machine = worker,
) = Job(
    id = id,
    source = Location(source, "/media/$id.mkv"),
    worker = worker,
    preset = Preset.DEFAULT,
    output = Location(Machine.Local, "/media/av1/$id.mkv"),
    state = state,
    inputSize = inputSize,
    createdAt = 1000L,
)

private class Harness(
    localMax: Int = 1,
    remoteMax: Int = 1,
    recheckIntervalMs: Long = 30_000,
    localTransfers: Int = 1,
    remoteTransfers: Int = 1,
    val online: MutableMap<Machine, Boolean> =
        ConcurrentHashMap(mapOf(Machine.Local to true, REMOTE to true)),
    @Volatile var free: Long? = Long.MAX_VALUE,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    /** isOnline throws this many more times before answering. */
    @Volatile var onlineThrows = 0

    /** When set, freeBytes throws with this message. */
    @Volatile var freeError: String? = null
    val connectRequests = CopyOnWriteArrayList<Machine>()

    /** Machines Auto may use. */
    @Volatile var pool: List<Machine> = emptyList()

    @Volatile var estimator = Estimator(PerfData())

    /** Machines missing the preset's encoders. */
    val cannotRun: MutableSet<Machine> = ConcurrentHashMap.newKeySet()
    private val dir = Files.createTempDirectory("scheduler-spec")
    val store = JobStore(dir.resolve("jobs.json"))
    val settings =
        SettingsStore(dir.resolve("settings.json")).apply {
            update {
                it.copy(
                    machines =
                        listOf(
                            MachineSettings(
                                Machine.Local,
                                maxConcurrent = localMax,
                                maxTransfers = localTransfers,
                            ),
                            MachineSettings(
                                REMOTE,
                                maxConcurrent = remoteMax,
                                maxTransfers = remoteTransfers,
                            ),
                        ),
                )
            }
        }
    val fake = FakeExecutor(store)
    val finished = CopyOnWriteArrayList<Job>()
    val scope = CoroutineScope(SupervisorJob() + dispatcher)
    val scheduler =
        Scheduler(
            store,
            fake,
            settings,
            isOnline = {
                if (onlineThrows > 0) {
                    onlineThrows--
                    throw IllegalStateException("isOnline exploded")
                }
                online[it] == true
            },
            freeBytes = { freeError?.let { throw IOException(it) } ?: free },
            scope = scope,
            onJobFinished = { finished += it },
            recheckIntervalMs = recheckIntervalMs,
            connect = { connectRequests += it },
            pool = { pool },
            canRun = { m, _ -> m !in cannotRun },
            estimator = { estimator },
        )

    fun state(id: String) = store.get(id)?.state
}

class SchedulerSpec :
    FunSpec({
        val harnesses = mutableListOf<Harness>()

        fun harness(
            localMax: Int = 1,
            remoteMax: Int = 1,
            recheckIntervalMs: Long = 30_000,
            free: Long? = Long.MAX_VALUE,
            localTransfers: Int = 1,
        ) = Harness(
            localMax,
            remoteMax,
            recheckIntervalMs,
            localTransfers = localTransfers,
            free = free,
        ).also(harnesses::add)

        afterEach {
            harnesses.forEach { it.scope.cancel() }
            harnesses.clear()
        }

        test("one slot per machine: L1 and R1 run, L2/L3 wait; finishing L1 starts L2") {
            val h = harness()
            h.scheduler.start()
            h.scheduler.enqueue(listOf(job("L1"), job("L2"), job("L3"), job("R1", REMOTE)))
            until { h.fake.calls.size == 2 }
            delay(200.milliseconds)
            h.fake.started() shouldContainExactlyInAnyOrder listOf("L1", "R1")
            h.state("L2") shouldBe JobState.Queued
            h.state("L3") shouldBe JobState.Queued
            h.scheduler.runningCount.value shouldBe 2

            h.fake.finish("L1", JobState.AwaitingReview)
            until { h.fake.calls.size == 3 }
            h.fake.started().last() shouldBe "L2"
            delay(200.milliseconds)
            h.fake.calls shouldHaveSize 3
            h.state("L3") shouldBe JobState.Queued
            h.fake.maxConcurrent(Machine.Local) shouldBe 1
            h.fake.maxConcurrent(REMOTE) shouldBe 1
        }

        test("local max 2 runs two local jobs at once") {
            val h = harness(localMax = 2)
            h.scheduler.start()
            h.scheduler.enqueue(listOf(job("a"), job("b"), job("c")))
            until { h.fake.calls.size == 2 }
            delay(200.milliseconds)
            h.fake.calls shouldHaveSize 2
            h.fake.maxConcurrent(Machine.Local) shouldBe 2
            h.scheduler.runningCount.value shouldBe 2
            h.state("c") shouldBe JobState.Queued
        }

        test("progress is published while a job runs and dropped when it stops") {
            val h = harness()
            h.scheduler.start()
            h.scheduler.enqueue(listOf(job("a")))
            until { h.scheduler.progress.value["a"] != null }
            h.scheduler.progress.value["a"]!!
                .phase shouldBe JobState.Encoding
            h.fake.finish("a", JobState.Failed)
            until { h.scheduler.runningCount.value == 0 }
            h.scheduler.progress.value["a"] shouldBe null
        }

        test("cancel on a running job cancels it with userCancelled() == true") {
            val h = harness()
            h.scheduler.start()
            h.scheduler.enqueue(listOf(job("a")))
            until { h.fake.calls.size == 1 }
            h.scheduler.cancel("a")
            until { h.fake.cancelSeen["a"] != null }
            h.fake.cancelSeen["a"] shouldBe true
            until { h.scheduler.runningCount.value == 0 }
            h.state("a") shouldBe JobState.Cancelled
        }

        test("cancel on a queued or blocked job marks it Cancelled without executing it") {
            val h = harness()
            h.scheduler.start()
            h.scheduler.enqueue(listOf(job("a"), job("b")))
            until { h.fake.calls.size == 1 }
            h.scheduler.cancel("b")
            h.state("b") shouldBe JobState.Cancelled
            h.fake.finish("a", JobState.AwaitingReview)
            until { h.scheduler.runningCount.value == 0 }
            delay(200.milliseconds)
            h.fake.started() shouldContainExactly listOf("a")
        }

        test("shutdown(cancelEncodes = false) cancels with userCancelled() == false and joins") {
            val h = harness()
            h.scheduler.start()
            h.scheduler.enqueue(listOf(job("a"), job("r", REMOTE)))
            until { h.fake.calls.size == 2 }
            h.scheduler.shutdown(cancelEncodes = false)
            h.fake.cancelSeen shouldBe mapOf("a" to false, "r" to false)
            h.scheduler.runningCount.value shouldBe 0
        }

        test("shutdown(cancelEncodes = true) cancels with userCancelled() == true") {
            val h = harness()
            h.scheduler.start()
            h.scheduler.enqueue(listOf(job("a")))
            until { h.fake.calls.size == 1 }
            h.scheduler.shutdown(cancelEncodes = true)
            h.fake.cancelSeen shouldBe mapOf("a" to true)
        }

        test("shutdown with a dispatcher that resumes cancelled jobs inline") {
            val h = Harness(localMax = 2, dispatcher = Dispatchers.Unconfined).also(harnesses::add)
            h.scheduler.start()
            h.scheduler.enqueue(listOf(job("a"), job("b")))
            until { h.fake.calls.size == 2 }
            h.scheduler.shutdown(cancelEncodes = true)
            h.fake.cancelSeen shouldBe mapOf("a" to true, "b" to true)
            h.scheduler.runningCount.value shouldBe 0
        }

        test("shutdown stops dispatching") {
            val h = harness()
            h.scheduler.start()
            h.scheduler.shutdown(cancelEncodes = false)
            h.scheduler.enqueue(listOf(job("a")))
            delay(200.milliseconds)
            h.fake.calls shouldHaveSize 0
        }

        test("low disk blocks the job; enough space again starts it on the recheck tick") {
            val h = harness(recheckIntervalMs = 100, free = 100)
            h.scheduler.start()
            h.scheduler.enqueue(listOf(job("a", inputSize = 100)))
            until { h.state("a") == JobState.BlockedLowDisk }
            delay(250.milliseconds)
            h.fake.calls shouldHaveSize 0
            h.free = 1000
            until { h.fake.calls.size == 1 }
            h.fake.started() shouldContainExactly listOf("a")
        }

        test("unknown free space skips the job without blocking it") {
            val h = harness(recheckIntervalMs = 50, free = null)
            h.scheduler.start()
            h.scheduler.enqueue(listOf(job("a", inputSize = 100)))
            delay(250.milliseconds)
            h.fake.calls shouldHaveSize 0
            h.state("a") shouldBe JobState.Queued
            h.free = 1000
            until { h.fake.calls.size == 1 }
        }

        test("offline worker: queued job waits until it is online") {
            val h = harness(recheckIntervalMs = 50)
            h.online[REMOTE] = false
            h.scheduler.start()
            h.scheduler.enqueue(listOf(job("r", REMOTE)))
            delay(250.milliseconds)
            h.fake.calls shouldHaveSize 0
            h.online[REMOTE] = true
            until { h.fake.calls.size == 1 }
        }

        test("reassign a queued job from Local to Remote runs it on Remote") {
            val h = harness()
            h.scheduler.start()
            h.scheduler.enqueue(listOf(job("L1"), job("L2")))
            until { h.fake.calls.size == 1 }
            h.scheduler.reassign("L2", REMOTE)
            until { h.fake.calls.size == 2 }
            h.fake.calls.last() shouldBe
                h.fake.calls
                    .last()
                    .copy(id = "L2", worker = REMOTE)
            h.store.get("L2")!!.worker shouldBe REMOTE
        }

        test("reassign is refused for a running or finished job") {
            val h = harness()
            h.store.upsert(job("done", state = JobState.AwaitingReview))
            h.scheduler.start()
            h.scheduler.enqueue(listOf(job("a")))
            until { h.fake.calls.size == 1 }
            h.scheduler.reassign("a", REMOTE)
            h.scheduler.reassign("done", REMOTE)
            h.store.get("a")!!.worker shouldBe Machine.Local
            h.store.get("done")!!.worker shouldBe Machine.Local
        }

        test("retry of a Failed job adds a new Queued copy with runtime fields cleared") {
            val h = harness()
            val failed =
                job("f", state = JobState.Failed, inputSize = 1234)
                    .copy(
                        error = "ffmpeg exited 1",
                        log = listOf("boom"),
                        workerJobDir = "/w/f",
                        encodePid = 7,
                        finishedAt = 2000,
                    )
            h.store.upsert(failed)
            h.scheduler.retry("f")
            val copy =
                h.store.jobs.value
                    .single { it.id != "f" }
            copy.state shouldBe JobState.Queued
            copy.error shouldBe null
            copy.log shouldBe emptyList()
            copy.workerJobDir shouldBe null
            copy.encodePid shouldBe null
            copy.cleanupPending shouldBe false
            copy.finishedAt shouldBe null
            copy.source shouldBe failed.source
            copy.output shouldBe failed.output
            copy.inputSize shouldBe 1234
            h.store.get("f") shouldBe failed
        }

        test("retry is refused for a queued job") {
            val h = harness()
            h.store.upsert(job("q"))
            h.scheduler.retry("q")
            h.store.jobs.value
                .map { it.id } shouldBe listOf("q")
        }

        test(
            "start(): cleans up Interrupted and cleanupPending jobs once each, re-attaches Encoding jobs even when offline",
        ) {
            val h = harness()
            h.online[REMOTE] = false
            h.store.upsert(job("i1", state = JobState.Interrupted))
            h.store.upsert(job("i2", state = JobState.Interrupted).copy(cleanupPending = true))
            h.store.upsert(job("c1", state = JobState.Cancelled).copy(cleanupPending = true))
            h.store.upsert(job("ok", state = JobState.AwaitingReview))
            h.store.upsert(
                job("e1", REMOTE, JobState.Encoding).copy(encodePid = 42, workerJobDir = "/w/e1"),
            )
            h.store.upsert(job("q1", REMOTE))
            h.scheduler.start()
            until { h.fake.calls.size == 1 && h.fake.cleaned.size == 3 }
            delay(200.milliseconds)
            h.fake.cleaned shouldContainExactlyInAnyOrder listOf("i1", "i2", "c1")
            h.fake.started() shouldContainExactly listOf("e1")
            h.scheduler.runningCount.value shouldBe 1
        }

        test("a re-attached job counts toward its worker's limit") {
            val h = harness()
            h.store.upsert(
                job("e1", state = JobState.Encoding).copy(encodePid = 42, workerJobDir = "/w/e1"),
            )
            h.store.upsert(job("q1"))
            h.store.upsert(job("p1", Machine.Local, source = REMOTE))
            h.scheduler.start()
            // Review Focus 4: the re-attach holds the encode slot; a download still starts beside
            // it.
            until { h.fake.calls.size == 2 }
            delay(200.milliseconds)
            h.fake.phases() shouldContainExactlyInAnyOrder
                listOf("e1" to Phase.Encode, "p1" to Phase.StageIn)
            h.fake.finish("e1", JobState.AwaitingReview) { it.copy(encodePid = null) }
            until { h.fake.calls.size == 3 }
            h.fake.started().last() shouldBe "q1"
        }

        test("onJobFinished is called with the job when it reaches AwaitingReview") {
            val h = harness()
            h.scheduler.start()
            h.scheduler.enqueue(listOf(job("a"), job("r", REMOTE)))
            until { h.fake.calls.size == 2 }
            h.fake.finish("a", JobState.AwaitingReview)
            h.fake.finish("r", JobState.Failed)
            until { h.finished.isNotEmpty() && h.scheduler.runningCount.value == 0 }
            delay(100.milliseconds)
            h.finished.map { it.id to it.state } shouldBe listOf("a" to JobState.AwaitingReview)
        }

        test(
            "a job kept for retry (Encoded with error) is re-executed after the recheck interval and finishes once",
        ) {
            val recheck = 300L
            val h = harness(recheckIntervalMs = recheck)
            h.scheduler.start()
            h.scheduler.enqueue(listOf(job("a")))
            h.fake.finish("a", JobState.Encoded) {
                it.copy(encodePid = 99, workerJobDir = "/w/a", error = "stage out failed")
            }
            val keptAt = System.currentTimeMillis()
            until { h.scheduler.runningCount.value == 0 }
            h.finished shouldHaveSize 0

            until { h.fake.calls.size == 2 }
            val second = h.fake.calls[1]
            second.id shouldBe "a"
            second.phase shouldBe Phase.StageOut
            (second.atMs - keptAt) shouldBeGreaterThanOrEqual recheck - 20
            h.scheduler.runningCount.value shouldBe 1

            h.fake.finish("a", JobState.AwaitingReview) { it.copy(encodePid = null, error = null) }
            until { h.finished.isNotEmpty() }
            delay((recheck * 2).milliseconds)
            h.finished.map { it.id } shouldBe listOf("a")
            h.fake.calls shouldHaveSize 2
        }

        test("keep-for-retry backoff doubles per consecutive kept result") {
            val recheck = 150L
            val h = harness(recheckIntervalMs = recheck)
            h.scheduler.start()
            h.scheduler.enqueue(listOf(job("a")))
            val kept: (Job) -> Job = {
                it.copy(encodePid = 99, workerJobDir = "/w/a", error = "stage out failed")
            }
            h.fake.finish("a", JobState.Encoded, kept)
            until { h.fake.calls.size == 2 }
            val firstKept = System.currentTimeMillis()
            h.fake.finish("a", JobState.Encoded, kept)
            until(timeoutMs = 5_000) { h.fake.calls.size == 3 }
            (h.fake.calls[2].atMs - firstKept) shouldBeGreaterThanOrEqual 2 * recheck - 20
        }

        test("cancel of a job waiting for a stage-out retry marks it Cancelled and cleans it up") {
            val h = harness(recheckIntervalMs = 10_000)
            h.scheduler.start()
            h.scheduler.enqueue(listOf(job("a")))
            h.fake.finish("a", JobState.Encoded) {
                it.copy(encodePid = 99, workerJobDir = "/w/a", error = "x")
            }
            until { h.scheduler.runningCount.value == 0 }
            h.scheduler.cancel("a")
            h.state("a") shouldBe JobState.Cancelled
            until { h.fake.cleaned.contains("a") }
            h.fake.calls shouldHaveSize 1
        }

        test("remove: Queued goes at once, Interrupted after cleanup, running is refused") {
            val h = harness()
            h.store.upsert(job("i", state = JobState.Interrupted))
            h.scheduler.enqueue(listOf(job("a"), job("q")))
            h.scheduler.start()
            until { h.fake.calls.size == 1 }
            until { h.fake.cleaned.contains("i") }
            h.scheduler.remove("q")
            h.store.get("q") shouldBe null
            h.scheduler.remove("a")
            h.store.get("a").shouldNotBeNull()
            h.scheduler.remove("i")
            until { h.store.get("i") == null }
            h.fake.cleaned.count { it == "i" } shouldBe 2
        }

        test("remove keeps the job when its cleanup throws, and a later remove tries again") {
            val h = harness()
            h.fake.cleanup = { throw IOException("worker exploded") }
            h.store.upsert(job("i", state = JobState.Interrupted))
            h.scheduler.remove("i")
            until { h.fake.cleaned.size == 1 }
            delay(200.milliseconds)
            h.store.get("i").shouldNotBeNull()
            h.scheduler.remove("i")
            until { h.fake.cleaned.size == 2 }
            delay(200.milliseconds)
            h.store.get("i").shouldNotBeNull()
        }

        test("remove keeps the job with an error when cleanup leaves it cleanupPending") {
            val h = harness()
            h.fake.cleanup = { j ->
                h.store.upsert(
                    j.copy(cleanupPending = true, error = "cleanup pending: box offline"),
                )
            }
            h.store.upsert(job("c", REMOTE, JobState.Cancelled).copy(cleanupPending = true))
            h.scheduler.remove("c")
            until {
                h.store
                    .get("c")
                    ?.error
                    ?.contains("not removed") == true
            }
            h.store.get("c")!!.error shouldBe
                "cleanup pending: box offline; not removed until cleanup succeeds"
            h.store.get("c")!!.cleanupPending shouldBe true
        }

        test("remove of a cleanupPending job whose cleanup succeeds removes it") {
            val h = harness()
            h.store.upsert(job("c", state = JobState.Cancelled).copy(cleanupPending = true))
            h.scheduler.remove("c")
            until { h.store.get("c") == null }
            h.fake.cleaned shouldContainExactly listOf("c")
        }

        test("remove of a job holding review copies cleans it up first, then removes it") {
            val h = harness()
            h.store.upsert(
                job("r", state = JobState.AwaitingReview)
                    .copy(workerJobDir = "/w/r", reviewCopy = "/w/r/out.mkv"),
            )
            h.scheduler.remove("r")
            until { h.store.get("r") == null }
            h.fake.cleaned shouldContainExactly listOf("r")
        }

        test("retry is refused while the old job's cleanup is pending or running") {
            val h = harness()
            val gate = CompletableDeferred<Unit>()
            h.fake.cleanup = { j ->
                gate.await()
                h.store.upsert(j.copy(cleanupPending = false))
            }
            h.store.upsert(job("p", state = JobState.Failed).copy(cleanupPending = true))
            h.store.upsert(job("i", state = JobState.Interrupted))
            h.scheduler.retry("p")
            h.scheduler.start()
            until { h.fake.cleaned.size == 2 }
            h.scheduler.retry("i")
            h.scheduler.retry("p")
            h.store.jobs.value
                .map { it.id } shouldBe listOf("p", "i")

            gate.complete(Unit)
            until { h.store.get("p")?.cleanupPending == false }
            delay(100.milliseconds)
            h.scheduler.retry("i")
            h.scheduler.retry("p")
            h.store.jobs.value shouldHaveSize 4
        }

        test("the dispatcher survives an exception and starts the job on a later tick") {
            val h = harness(recheckIntervalMs = 50)
            h.onlineThrows = 1
            h.scheduler.start()
            h.scheduler.enqueue(listOf(job("a")))
            until { h.fake.calls.size == 1 }
            h.onlineThrows shouldBe 0
        }

        test(
            "shutdown(cancelEncodes = true) timing out marks unfinished jobs Cancelled + cleanupPending",
        ) {
            val h = harness()
            val gate = CompletableDeferred<Unit>()
            h.fake.cancelGate = gate
            h.scheduler.start()
            h.scheduler.enqueue(listOf(job("a")))
            until { h.fake.calls.size == 1 }
            h.scheduler.shutdown(cancelEncodes = true, timeoutMs = 200)
            h.store.get("a")!!.let {
                it.state shouldBe JobState.Cancelled
                it.cleanupPending shouldBe true
            }
            gate.complete(Unit)
        }

        test(
            "shutdown(cancelEncodes = false) timing out leaves unfinished jobs to be re-attached",
        ) {
            val h = harness()
            val gate = CompletableDeferred<Unit>()
            h.fake.cancelGate = gate
            h.scheduler.start()
            h.scheduler.enqueue(listOf(job("a")))
            until { h.fake.calls.size == 1 }
            h.scheduler.shutdown(cancelEncodes = false, timeoutMs = 200)
            h.store.get("a")!!.let {
                it.state shouldBe JobState.Encoding
                it.cleanupPending shouldBe false
            }
            gate.complete(Unit)
        }

        test(
            "wait reasons: offline worker, failed disk check, unknown free space; cleared when the job starts",
        ) {
            val h = harness(recheckIntervalMs = 50)
            h.online[REMOTE] = false
            h.scheduler.start()
            h.scheduler.enqueue(listOf(job("r", REMOTE)))
            until { h.scheduler.waitReasons.value["r"] == "waiting: box offline" }
            h.freeError = "df: no such file"
            h.online[REMOTE] = true
            until { h.scheduler.waitReasons.value["r"] == "disk check failed: df: no such file" }
            h.freeError = null
            h.free = null
            until { h.scheduler.waitReasons.value["r"] == "disk check failed: free space unknown" }
            h.fake.calls shouldHaveSize 0
            h.state("r") shouldBe JobState.Queued
            h.free = Long.MAX_VALUE
            until { h.fake.calls.size == 1 }
            until { h.scheduler.waitReasons.value["r"] == null }
        }

        test(
            "start, enqueue and reassign ask to connect the workers and sources of unfinished jobs",
        ) {
            val h = harness()
            h.online[REMOTE] = false
            val src = Machine.Remote("src")

            fun on(
                id: String,
                worker: Machine,
                state: JobState,
                pending: Boolean = false,
            ) = job(id, worker, state)
                .copy(
                    source = Location(src, "/m/$id.mkv"),
                    output = Location(src, "/av1/$id.mkv"),
                    cleanupPending = pending,
                )
            h.store.upsert(on("q", REMOTE, JobState.Queued))
            h.store.upsert(
                on("done", Machine.Remote("old"), JobState.Accepted)
                    .copy(source = Location(Machine.Remote("oldsrc"), "/m/d.mkv")),
            )
            h.store.upsert(on("c", Machine.Remote("gone"), JobState.Cancelled, pending = true))
            h.scheduler.start()
            h.connectRequests.toSet() shouldBe setOf(REMOTE, src, Machine.Remote("gone"))

            h.connectRequests.clear()
            h.scheduler.enqueue(listOf(on("n", Machine.Remote("new"), JobState.Queued)))
            h.connectRequests.toSet() shouldBe setOf(Machine.Remote("new"), src)

            h.connectRequests.clear()
            h.scheduler.reassign("q", Machine.Remote("other"))
            h.connectRequests.toSet() shouldBe setOf(Machine.Remote("other"), src)
        }

        test(
            "a pending cleanup is retried while its worker is online, with doubling backoff, until it succeeds",
        ) {
            val recheck = 150L
            val h = harness(recheckIntervalMs = recheck)
            val failing: suspend (Job) -> Unit = { j ->
                h.store.get(j.id)?.let {
                    h.store.upsert(
                        it.copy(cleanupPending = true, error = "cleanup pending: box offline"),
                    )
                }
            }
            h.fake.cleanup = failing
            h.online[REMOTE] = false
            h.store.upsert(job("c", REMOTE, JobState.Cancelled).copy(cleanupPending = true))
            h.scheduler.start()
            until { h.fake.cleaned.size == 1 }
            delay((recheck * 4).milliseconds)
            h.fake.cleaned shouldHaveSize 1

            h.online[REMOTE] = true
            until { h.fake.cleaned.size == 3 }
            (h.fake.cleanedAt[2] - h.fake.cleanedAt[1]) shouldBeGreaterThanOrEqual 2 * recheck - 20
            h.fake.cleanup = { j ->
                h.store.get(j.id)?.let {
                    h.store.upsert(it.copy(cleanupPending = false, error = null))
                }
            }
            until(timeoutMs = 10_000) { !h.store.get("c")!!.cleanupPending }
            val n = h.fake.cleaned.size
            delay((recheck * 6).milliseconds)
            h.fake.cleaned shouldHaveSize n
        }

        context("transfer queue") {
            fun pulled(
                id: String,
                inputSize: Long = 0,
            ) = job(id, Machine.Local, inputSize = inputSize, source = REMOTE)

            test("a download runs while an encode runs; each kind has its own slot") {
                val h = harness()
                h.scheduler.start()
                h.scheduler.enqueue(listOf(pulled("a"), pulled("b")))
                until { h.fake.calls.size == 1 }
                delay(200.milliseconds)
                h.fake.phases() shouldContainExactly listOf("a" to Phase.StageIn)
                h.state("b") shouldBe JobState.Queued

                h.fake.finish("a", JobState.Staged)
                until { h.fake.calls.size == 3 }
                h.fake.phases().drop(1) shouldContainExactlyInAnyOrder
                    listOf("a" to Phase.Encode, "b" to Phase.StageIn)
                h.scheduler.runningCount.value shouldBe 2
                h.fake.maxConcurrent(Machine.Local) shouldBe 1
                h.fake.maxTransfers(Machine.Local) shouldBe 1
            }

            test("run-ahead stops at maxConcurrent downloaded-or-downloading jobs") {
                val h = harness(localTransfers = 4)
                h.scheduler.start()
                h.scheduler.enqueue(listOf(pulled("a"), pulled("b"), pulled("c")))
                until { h.fake.calls.size == 1 }
                delay(200.milliseconds)
                h.fake.phases() shouldContainExactly listOf("a" to Phase.StageIn)

                h.fake.finish("a", JobState.Staged)
                until { h.fake.calls.size == 3 }
                h.fake.finish("b", JobState.Staged)
                delay(300.milliseconds)
                // a encodes, b waits downloaded: the run-ahead is full, c doesn't download yet.
                h.fake.phases().drop(1) shouldContainExactlyInAnyOrder
                    listOf("a" to Phase.Encode, "b" to Phase.StageIn)
                h.state("b") shouldBe JobState.Staged
                h.state("c") shouldBe JobState.Queued

                h.fake.finish("a", JobState.AwaitingReview)
                until { h.fake.calls.size == 5 }
                h.fake.phases().drop(3) shouldContainExactlyInAnyOrder
                    listOf("b" to Phase.Encode, "c" to Phase.StageIn)
            }

            test(
                "a finished encode frees its encode slot at once; its stage-out waits for a transfer slot",
            ) {
                val h = harness()
                h.scheduler.start()
                h.scheduler.enqueue(listOf(pulled("a"), pulled("b"), pulled("c")))
                h.fake.finish("a", JobState.Staged)
                until { h.fake.calls.size == 3 } // a Encode, b StageIn

                h.fake.finish("a", JobState.Encoded) {
                    it.copy(encodePid = 9, workerJobDir = "/w/a")
                }
                delay(300.milliseconds)
                // b's download holds the only transfer slot; nothing else is ready to encode.
                h.fake.calls shouldHaveSize 3
                h.state("a") shouldBe JobState.Encoded

                h.fake.finish("b", JobState.Staged)
                until { h.fake.calls.size == 5 }
                // Queue order: a's stage-out gets the transfer slot before c's download.
                h.fake.phases().drop(3) shouldContainExactlyInAnyOrder
                    listOf("b" to Phase.Encode, "a" to Phase.StageOut)
                delay(200.milliseconds)
                h.state("c") shouldBe JobState.Queued
                h.fake.maxTransfers(Machine.Local) shouldBe 1
                h.fake.maxConcurrent(Machine.Local) shouldBe 1
            }

            test("stage-out on the same machine does not use a transfer slot") {
                val h = harness(localMax = 2)
                h.scheduler.start()
                h.scheduler.enqueue(listOf(pulled("p"), job("l")))
                until { h.fake.calls.size == 2 } // p StageIn holds the transfer slot, l encodes
                h.fake.finish("l", JobState.Encoded) {
                    it.copy(encodePid = 9, workerJobDir = "/w/l")
                }
                until { h.fake.calls.size == 3 }
                h.fake.phases().last() shouldBe ("l" to Phase.StageOut)
                h.fake.maxTransfers(Machine.Local) shouldBe 1
            }

            test("maxTransfers = 2 runs two downloads at once") {
                val h = harness(localMax = 2, localTransfers = 2)
                h.scheduler.start()
                h.scheduler.enqueue(listOf(pulled("a"), pulled("b"), pulled("c")))
                until { h.fake.calls.size == 2 }
                delay(200.milliseconds)
                h.fake.phases() shouldContainExactly
                    listOf("a" to Phase.StageIn, "b" to Phase.StageIn)
                h.state("c") shouldBe JobState.Queued
                h.fake.maxTransfers(Machine.Local) shouldBe 2
            }

            test("a Staged job waits for a free encode slot, without a second disk check") {
                val h = harness()
                h.store.upsert(
                    pulled("s", inputSize = 100)
                        .copy(state = JobState.Staged, workerJobDir = "/w/s"),
                )
                h.free = 0
                h.store.upsert(
                    job("e", state = JobState.Encoding).copy(encodePid = 1, workerJobDir = "/w/e"),
                )
                h.scheduler.start()
                until { h.fake.calls.size == 1 }
                delay(200.milliseconds)
                h.fake.started() shouldContainExactly listOf("e")
                h.state("s") shouldBe JobState.Staged

                h.fake.finish("e", JobState.AwaitingReview)
                until { h.fake.calls.size == 2 }
                h.fake.phases().last() shouldBe ("s" to Phase.Encode)
            }

            test(
                "cancel of Staged / Encoded marks them Cancelled and cleans up; remove cleans up then removes",
            ) {
                val h =
                    harness(
                        localMax = 0,
                    ) // nothing encodes; the Encoded job's source is offline so it stays put
                h.online[REMOTE] = false
                h.store.upsert(pulled("s").copy(state = JobState.Staged, workerJobDir = "/w/s"))
                h.store.upsert(
                    pulled("e")
                        .copy(state = JobState.Encoded, workerJobDir = "/w/e", encodePid = 3),
                )
                h.store.upsert(pulled("s2").copy(state = JobState.Staged, workerJobDir = "/w/s2"))
                h.store.upsert(
                    pulled("e2")
                        .copy(state = JobState.Encoded, workerJobDir = "/w/e2", encodePid = 4),
                )
                h.scheduler.start()
                h.scheduler.cancel("s")
                h.scheduler.cancel("e")
                h.state("s") shouldBe JobState.Cancelled
                h.state("e") shouldBe JobState.Cancelled
                until { h.fake.cleaned.containsAll(listOf("s", "e")) }
                h.scheduler.remove("s2")
                h.scheduler.remove("e2")
                until { h.store.get("s2") == null && h.store.get("e2") == null }
                h.fake.cleaned shouldContain "s2"
                h.fake.cleaned shouldContain "e2"
                h.fake.calls shouldHaveSize 0
            }

            test(
                "remove of an Encoded job whose worker is unreachable cancels it, so a later cleanup can't leave it to stage out a deleted file",
            ) {
                val h = harness(recheckIntervalMs = 100)
                h.store.upsert(
                    pulled("e")
                        .copy(state = JobState.Encoded, workerJobDir = "/w/e", encodePid = 3),
                )
                h.online[REMOTE] = false // the stage-out waits; the worker (Local) is online
                val reachable =
                    java.util.concurrent.atomic
                        .AtomicBoolean(false)
                h.fake.cleanup = { j ->
                    val cur = h.store.get(j.id)!!
                    h.store.upsert(
                        if (reachable.get()) {
                            cur.copy(cleanupPending = false, encodePid = null)
                        } else {
                            cur.copy(
                                cleanupPending = true,
                                error = "cleanup pending: local offline",
                            )
                        },
                    )
                }
                h.scheduler.start()
                h.scheduler.remove("e")
                until {
                    h.store
                        .get("e")
                        ?.error
                        ?.contains("not removed") == true
                }
                h.state("e") shouldBe JobState.Cancelled

                reachable.set(true)
                h.online[REMOTE] = true
                until(timeoutMs = 5_000) { h.store.get("e")?.cleanupPending == false }
                delay(300.milliseconds)
                h.state("e") shouldBe JobState.Cancelled
                h.fake.calls shouldHaveSize 0
            }

            test(
                "Review Focus 2: a Staged job being removed is not started while its cleanup runs",
            ) {
                val h = harness()
                val gate = CompletableDeferred<Unit>()
                h.fake.cleanup = { j ->
                    gate.await()
                    h.store.get(j.id)?.let { h.store.upsert(it.copy(cleanupPending = false)) }
                }
                h.store.upsert(pulled("s").copy(state = JobState.Staged, workerJobDir = "/w/s"))
                h.scheduler.remove("s")
                h.scheduler.start()
                delay(300.milliseconds)
                h.fake.calls shouldHaveSize 0
                gate.complete(Unit)
                until { h.store.get("s") == null }
                h.fake.calls shouldHaveSize 0
            }

            test(
                "Review Focus 3: an Encoded job waits with a reason while its source is offline, then stages out",
            ) {
                val h = harness(recheckIntervalMs = 200)
                h.online[REMOTE] = false
                h.store.upsert(
                    pulled("a")
                        .copy(state = JobState.Encoded, workerJobDir = "/w/a", encodePid = 5),
                )
                h.scheduler.start()
                until { h.scheduler.waitReasons.value["a"] != null }
                h.scheduler.waitReasons.value["a"] shouldBe "waiting: box offline"
                delay(300.milliseconds)
                h.fake.calls shouldHaveSize 0

                h.online[REMOTE] = true
                until { h.fake.calls.size == 1 }
                h.fake.phases() shouldContainExactly listOf("a" to Phase.StageOut)
                until {
                    h.scheduler.waitReasons.value["a"] == null
                } // published when the tick that started it ends
            }

            test("a Queued download waits while its source is offline") {
                val h = harness(recheckIntervalMs = 200)
                h.online[REMOTE] = false
                h.scheduler.start()
                h.scheduler.enqueue(listOf(pulled("a")))
                until { h.scheduler.waitReasons.value["a"] != null }
                h.scheduler.waitReasons.value["a"] shouldBe "waiting: box offline"
                h.fake.calls shouldHaveSize 0
            }
        }

        context("auto") {
            /**
             * [rates] = byte rate per machine for the default preset (estimates go by bytes: workOf
             * gives nothing).
             */
            fun rates(vararg rates: Pair<Machine, Double>) =
                Estimator(
                    PerfData(
                        encode =
                            rates.map { [m, r] ->
                                EncodeSample(m.id, Preset.DEFAULT.name, byteRate = r, samples = 1)
                            },
                    ),
                )

            fun autoJob(
                id: String,
                source: Machine = Machine.Local,
                inputSize: Long = 1_000_000_000,
            ) = job(id, worker = source, source = source, inputSize = inputSize).copy(auto = true)

            test("an Auto job is bound to the machine expected to finish first and started there") {
                val h = harness()
                h.pool = listOf(Machine.Local, REMOTE)
                h.estimator = rates(Machine.Local to 1e6, REMOTE to 100e6)
                h.scheduler.start()
                h.scheduler.enqueue(listOf(autoJob("a")))
                until { h.fake.calls.size == 1 }
                h.fake.calls
                    .single()
                    .let { it.worker to it.phase } shouldBe
                    (REMOTE to Phase.StageIn)
                h.store.get("a")!!.worker shouldBe REMOTE
                h.store.get("a")!!.auto shouldBe true
            }

            test(
                "an Auto job waits for a busy fast machine rather than run on an idle slow one, with a reason",
            ) {
                val h = harness()
                h.pool = listOf(Machine.Local, REMOTE)
                h.estimator = rates(Machine.Local to 1e6, REMOTE to 100e6)
                h.scheduler.start()
                h.scheduler.enqueue(
                    listOf(
                        job("busy", REMOTE, inputSize = 1_000_000_000),
                        autoJob("a", source = REMOTE),
                    ),
                )
                until { h.scheduler.waitReasons.value["a"] != null }
                h.fake.started() shouldContainExactly listOf("busy")
                h.scheduler.waitReasons.value["a"]!! shouldContainText "auto: waiting for box"
                h.scheduler.autoPicks.value["a"]!!
                    .machine shouldBe REMOTE
                h.state("a") shouldBe JobState.Queued

                h.fake.finish("busy", JobState.AwaitingReview)
                until { h.fake.calls.size == 2 }
                h.fake.calls
                    .last()
                    .let { Triple(it.id, it.worker, it.phase) } shouldBe
                    Triple("a", REMOTE, Phase.Encode)
                h.scheduler.autoPicks.value["a"] shouldBe null
            }

            test(
                "with nothing measured, the first job stays on its source and the next spills to the free machine",
            ) {
                val h = harness()
                h.pool = listOf(Machine.Local, REMOTE)
                h.scheduler.start()
                h.scheduler.enqueue(listOf(autoJob("a"), autoJob("b")))
                until { h.fake.calls.size == 2 }
                h.fake.calls.map {
                    Triple(it.id, it.worker, it.phase)
                } shouldContainExactlyInAnyOrder
                    listOf(
                        Triple("a", Machine.Local, Phase.Encode),
                        Triple("b", REMOTE, Phase.StageIn),
                    )
            }

            test("queue ETA covers running, waiting and Auto jobs; unplaceable ones are counted") {
                val h = harness()
                h.pool = listOf(Machine.Local)
                h.estimator = rates(Machine.Local to 1e6, REMOTE to 1e6)
                h.scheduler.start()
                h.scheduler.queueEta.value shouldBe null
                h.scheduler.enqueue(
                    listOf(
                        job("a", inputSize = 1_000_000_000),
                        job("b", inputSize = 1_000_000_000),
                        autoJob("c"),
                    ),
                )
                until {
                    h.scheduler.queueEta.value
                        ?.jobs == 3
                }
                // Local runs one at a time, 1000 s each; c (Auto) can only go to Local.
                h.scheduler.queueEta.value!!
                    .finishSec shouldBe 3000.0
                h.scheduler.queueEta.value!!
                    .unestimated shouldBe 0

                h.cannotRun += Machine.Local
                h.scheduler.enqueue(listOf(autoJob("d")))
                until {
                    h.scheduler.queueEta.value
                        ?.jobs == 4
                }
                h.scheduler.queueEta.value!!
                    .unestimated shouldBe 2

                listOf("c", "d").forEach { h.scheduler.cancel(it) }
                h.fake.finish("a", JobState.AwaitingReview)
                h.fake.finish("b", JobState.AwaitingReview)
                until { h.scheduler.queueEta.value == null }
            }

            test("machines outside the pool, offline or missing the encoders are not used") {
                val h = harness()
                h.pool = listOf(Machine.Local, REMOTE)
                h.estimator = rates(Machine.Local to 1e6, REMOTE to 100e6)
                h.cannotRun += REMOTE
                h.scheduler.start()
                h.scheduler.enqueue(listOf(autoJob("a")))
                until { h.fake.calls.size == 1 }
                h.fake.calls
                    .single()
                    .worker shouldBe Machine.Local

                h.cannotRun.clear()
                h.online[REMOTE] = false
                h.scheduler.enqueue(listOf(autoJob("b")))
                until { h.scheduler.waitReasons.value["b"] != null }
                h.scheduler.autoPicks.value["b"]!!
                    .machine shouldBe Machine.Local
            }

            test("no pool machine able to run it: the job waits with a reason") {
                val h = harness()
                h.pool = listOf(REMOTE)
                h.cannotRun += REMOTE
                h.scheduler.start()
                h.scheduler.enqueue(listOf(autoJob("a")))
                until { h.scheduler.waitReasons.value["a"] != null }
                h.scheduler.waitReasons.value["a"]!! shouldContainText "no Auto machine online"
                h.fake.calls shouldHaveSize 0
            }

            test("blocked for disk only when no pool machine has room; started once one has") {
                val h = harness(free = 10)
                h.pool = listOf(Machine.Local, REMOTE)
                h.scheduler.start()
                h.scheduler.enqueue(listOf(autoJob("a", inputSize = 100)))
                until { h.state("a") == JobState.BlockedLowDisk }
                h.store.get("a")!!.auto shouldBe true
                h.free = 1_000
                h.scheduler.enqueue(emptyList())
                until { h.fake.calls.size == 1 }
            }

            test("enqueueing an Auto job asks to connect every pool machine") {
                val h = harness()
                h.pool = listOf(Machine.Local, REMOTE)
                h.online[REMOTE] = false
                h.scheduler.start()
                h.scheduler.enqueue(listOf(autoJob("a")))
                h.connectRequests shouldContain REMOTE
            }

            test("retry of a failed Auto job queues an unbound Auto copy") {
                val h = harness()
                h.store.upsert(autoJob("a").copy(worker = REMOTE, state = JobState.Failed))
                h.scheduler.retry("a")
                val copy =
                    h.store.jobs.value
                        .single { it.id != "a" }
                copy.auto shouldBe true
                copy.worker shouldBe Machine.Local
            }

            test("reassign to Auto (null) and back to a machine") {
                val h = harness()
                h.online[Machine.Local] = false
                h.online[REMOTE] = false
                h.scheduler.start()
                h.scheduler.enqueue(listOf(job("a", REMOTE, source = Machine.Local)))
                h.scheduler.reassign("a", null)
                h.store.get("a")!!.let { (it.auto to it.worker) shouldBe (true to Machine.Local) }
                h.scheduler.reassign("a", REMOTE)
                h.store.get("a")!!.let { (it.auto to it.worker) shouldBe (false to REMOTE) }
            }

            test(
                "moving a Staged job cleans up its old worker first, then runs it on the new one",
            ) {
                val h = harness()
                h.online[REMOTE] = false // keeps the Staged job from starting its encode there
                h.store.upsert(
                    job("s", REMOTE, JobState.Staged, source = Machine.Local)
                        .copy(workerJobDir = "/tmp/x/s"),
                )
                h.scheduler.start()
                h.scheduler.reassign("s", Machine.Local)
                until { h.fake.calls.size == 1 }
                h.fake.cleaned shouldContain "s"
                h.fake.calls
                    .single()
                    .let { Triple(it.id, it.worker, it.phase) } shouldBe
                    Triple("s", Machine.Local, Phase.Encode)
                h.store.get("s")!!.pendingWorker shouldBe null
            }

            test(
                "a Staged move whose cleanup can't finish stays Queued on the old worker until a retried cleanup succeeds",
            ) {
                val h = harness(recheckIntervalMs = 100)
                h.fake.cleanup = { j ->
                    h.store.get(j.id)?.let {
                        h.store.upsert(
                            it.copy(cleanupPending = true, error = "cleanup pending: box offline"),
                        )
                    }
                }
                // The old worker is busy (ahead in the queue), so the Staged job waits there.
                h.store.upsert(job("busy", REMOTE))
                h.store.upsert(
                    job("s", REMOTE, JobState.Staged, source = Machine.Local)
                        .copy(workerJobDir = "/tmp/x/s"),
                )
                h.scheduler.start()
                until { h.fake.started() == listOf("busy") }
                h.scheduler.reassign("s", Machine.Local)
                until { h.fake.cleaned.contains("s") }
                delay(50.milliseconds)
                h.store.get("s")!!.let {
                    it.state shouldBe JobState.Queued
                    it.worker shouldBe REMOTE
                    it.pendingWorker shouldBe Machine.Local
                    it.cleanupPending shouldBe true
                }
                h.fake.started() shouldContainExactly listOf("busy")

                h.fake.cleanup = { j ->
                    h.store.get(j.id)?.let {
                        h.store.upsert(it.copy(cleanupPending = false, error = null))
                    }
                }
                until { h.fake.started().contains("s") }
                h.fake.calls
                    .last()
                    .worker shouldBe Machine.Local
            }
        }

        test("move reorders the queue") {
            val h = harness()
            h.scheduler.enqueue(listOf(job("a"), job("b"), job("c")))
            h.scheduler.move("c", -2)
            h.store.jobs.value
                .map { it.id } shouldBe listOf("c", "a", "b")
        }
    })
