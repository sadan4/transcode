package zip.sadan.transcode.job

import io.kotest.core.spec.style.FunSpec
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import zip.sadan.transcode.Preset
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.store.JobStore
import zip.sadan.transcode.store.MachineSettings
import zip.sadan.transcode.store.SettingsStore
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

private val REMOTE = Machine.Remote("box")

/**
 * Stands in for [JobRunner]: each execute suspends until the test calls [finish] for that job, and persists state
 * the way the real executor does (StagingIn on start, the result on return, Cancelled/Queued on cancellation).
 */
private class FakeExecutor(private val store: JobStore) : JobExecutor {
    data class Call(val id: String, val worker: Machine, val atMs: Long)

    val calls = CopyOnWriteArrayList<Call>()
    val cleaned = CopyOnWriteArrayList<String>()
    val cleanedAt = CopyOnWriteArrayList<Long>()
    /** When set, a cancelled execute waits (uncancellably) for it before persisting, like a slow cancel cleanup. */
    @Volatile var cancelGate: CompletableDeferred<Unit>? = null
    val cancelSeen = ConcurrentHashMap<String, Boolean>()
    private val gates = ConcurrentHashMap<String, CompletableDeferred<Job>>()
    private val active = HashMap<Machine, Int>()
    private val maxActive = HashMap<Machine, Int>()

    fun maxConcurrent(m: Machine): Int = synchronized(this) { maxActive[m] ?: 0 }

    fun started(): List<String> = calls.map { it.id }

    /** Waits until [id] is executing, then makes its execute return the job in [state] (plus [edit]). */
    suspend fun finish(id: String, state: JobState, edit: (Job) -> Job = { it }) {
        until { gates[id] != null }
        gates.remove(id)!!.complete(edit(store.get(id)!!.copy(state = state)))
    }

    override suspend fun execute(job: Job, onProgress: (JobProgress) -> Unit, userCancelled: () -> Boolean): Job {
        val gate = CompletableDeferred<Job>()
        synchronized(this) {
            val n = (active[job.worker] ?: 0) + 1
            active[job.worker] = n
            maxActive[job.worker] = maxOf(maxActive[job.worker] ?: 0, n)
        }
        calls += Call(job.id, job.worker, System.currentTimeMillis())
        if (!(job.state == JobState.Encoding && job.encodePid != null)) store.upsert(job.copy(state = JobState.StagingIn))
        onProgress(JobProgress(JobState.StagingIn, null, null, null, null))
        gates[job.id] = gate
        try {
            return gate.await().also(store::upsert)
        } catch (e: CancellationException) {
            val user = userCancelled()
            cancelSeen[job.id] = user
            cancelGate?.let { g -> withContext(NonCancellable) { g.await() } }
            store.upsert(store.get(job.id)!!.copy(state = if (user) JobState.Cancelled else JobState.Queued))
            throw e
        } finally {
            gates.remove(job.id, gate)
            synchronized(this) { active[job.worker] = active[job.worker]!! - 1 }
        }
    }

    /** Default mirrors a successful [JobRunner.cleanupInterrupted]: clears cleanupPending on the stored job. */
    @Volatile var cleanup: suspend (Job) -> Unit = { j -> store.get(j.id)?.let { store.upsert(it.copy(cleanupPending = false)) } }

    override suspend fun cleanupInterrupted(job: Job) {
        cleaned += job.id
        cleanedAt += System.currentTimeMillis()
        cleanup(job)
    }
}

private suspend fun until(timeoutMs: Long = 5_000, cond: () -> Boolean) {
    withTimeout(timeoutMs) { while (!cond()) delay(10) }
}

private fun job(id: String, worker: Machine = Machine.Local, state: JobState = JobState.Queued, inputSize: Long = 0) = Job(
    id = id,
    source = Location(Machine.Local, "/media/$id.mkv"),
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
    val online: MutableMap<Machine, Boolean> = ConcurrentHashMap(mapOf(Machine.Local to true, REMOTE to true)),
    @Volatile var free: Long? = Long.MAX_VALUE,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    /** isOnline throws this many more times before answering. */
    @Volatile var onlineThrows = 0
    /** When set, freeBytes throws with this message. */
    @Volatile var freeError: String? = null
    val connectRequests = CopyOnWriteArrayList<Machine>()
    private val dir = Files.createTempDirectory("scheduler-spec")
    val store = JobStore(dir.resolve("jobs.json"))
    val settings = SettingsStore(dir.resolve("settings.json")).apply {
        update { it.copy(machines = listOf(MachineSettings(Machine.Local, maxConcurrent = localMax), MachineSettings(REMOTE, maxConcurrent = remoteMax))) }
    }
    val fake = FakeExecutor(store)
    val finished = CopyOnWriteArrayList<Job>()
    val scope = CoroutineScope(SupervisorJob() + dispatcher)
    val scheduler = Scheduler(
        store, fake, settings,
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
    )

    fun state(id: String) = store.get(id)?.state
}

class SchedulerSpec : FunSpec({
    val harnesses = mutableListOf<Harness>()
    fun harness(
        localMax: Int = 1,
        remoteMax: Int = 1,
        recheckIntervalMs: Long = 30_000,
        free: Long? = Long.MAX_VALUE,
    ) = Harness(localMax, remoteMax, recheckIntervalMs, free = free).also(harnesses::add)

    afterEach {
        harnesses.forEach { it.scope.cancel() }
        harnesses.clear()
    }

    test("one slot per machine: L1 and R1 run, L2/L3 wait; finishing L1 starts L2") {
        val h = harness()
        h.scheduler.start()
        h.scheduler.enqueue(listOf(job("L1"), job("L2"), job("L3"), job("R1", REMOTE)))
        until { h.fake.calls.size == 2 }
        delay(200)
        h.fake.started() shouldContainExactlyInAnyOrder listOf("L1", "R1")
        h.state("L2") shouldBe JobState.Queued
        h.state("L3") shouldBe JobState.Queued
        h.scheduler.runningCount.value shouldBe 2

        h.fake.finish("L1", JobState.AwaitingReview)
        until { h.fake.calls.size == 3 }
        h.fake.started().last() shouldBe "L2"
        delay(200)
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
        delay(200)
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
        h.scheduler.progress.value["a"]!!.phase shouldBe JobState.StagingIn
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
        delay(200)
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
        delay(200)
        h.fake.calls shouldHaveSize 0
    }

    test("low disk blocks the job; enough space again starts it on the recheck tick") {
        val h = harness(recheckIntervalMs = 100, free = 100)
        h.scheduler.start()
        h.scheduler.enqueue(listOf(job("a", inputSize = 100)))
        until { h.state("a") == JobState.BlockedLowDisk }
        delay(250)
        h.fake.calls shouldHaveSize 0
        h.free = 1000
        until { h.fake.calls.size == 1 }
        h.fake.started() shouldContainExactly listOf("a")
    }

    test("unknown free space skips the job without blocking it") {
        val h = harness(recheckIntervalMs = 50, free = null)
        h.scheduler.start()
        h.scheduler.enqueue(listOf(job("a", inputSize = 100)))
        delay(250)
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
        delay(250)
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
        h.fake.calls.last() shouldBe h.fake.calls.last().copy(id = "L2", worker = REMOTE)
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
        val failed = job("f", state = JobState.Failed, inputSize = 1234).copy(
            error = "ffmpeg exited 1", log = listOf("boom"), workerJobDir = "/w/f", encodePid = 7, finishedAt = 2000,
        )
        h.store.upsert(failed)
        h.scheduler.retry("f")
        val copy = h.store.jobs.value.single { it.id != "f" }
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
        h.store.jobs.value.map { it.id } shouldBe listOf("q")
    }

    test("start(): cleans up Interrupted and cleanupPending jobs once each, re-attaches Encoding jobs even when offline") {
        val h = harness()
        h.online[REMOTE] = false
        h.store.upsert(job("i1", state = JobState.Interrupted))
        h.store.upsert(job("i2", state = JobState.Interrupted).copy(cleanupPending = true))
        h.store.upsert(job("c1", state = JobState.Cancelled).copy(cleanupPending = true))
        h.store.upsert(job("ok", state = JobState.AwaitingReview))
        h.store.upsert(job("e1", REMOTE, JobState.Encoding).copy(encodePid = 42, workerJobDir = "/w/e1"))
        h.store.upsert(job("q1", REMOTE))
        h.scheduler.start()
        until { h.fake.calls.size == 1 && h.fake.cleaned.size == 3 }
        delay(200)
        h.fake.cleaned shouldContainExactlyInAnyOrder listOf("i1", "i2", "c1")
        h.fake.started() shouldContainExactly listOf("e1")
        h.scheduler.runningCount.value shouldBe 1
    }

    test("a re-attached job counts toward its worker's limit") {
        val h = harness()
        h.store.upsert(job("e1", state = JobState.Encoding).copy(encodePid = 42, workerJobDir = "/w/e1"))
        h.store.upsert(job("q1"))
        h.scheduler.start()
        until { h.fake.calls.size == 1 }
        delay(200)
        h.fake.started() shouldContainExactly listOf("e1")
        h.fake.finish("e1", JobState.AwaitingReview) { it.copy(encodePid = null) }
        until { h.fake.calls.size == 2 }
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
        delay(100)
        h.finished.map { it.id to it.state } shouldBe listOf("a" to JobState.AwaitingReview)
    }

    test("a job kept for retry (Encoding with pid) is re-executed after the recheck interval and finishes once") {
        val recheck = 300L
        val h = harness(recheckIntervalMs = recheck)
        h.scheduler.start()
        h.scheduler.enqueue(listOf(job("a")))
        h.fake.finish("a", JobState.Encoding) { it.copy(encodePid = 99, workerJobDir = "/w/a", error = "stage out failed") }
        val keptAt = System.currentTimeMillis()
        until { h.scheduler.runningCount.value == 0 }
        h.finished shouldHaveSize 0

        until { h.fake.calls.size == 2 }
        val second = h.fake.calls[1]
        second.id shouldBe "a"
        (second.atMs - keptAt) shouldBeGreaterThanOrEqual recheck - 20
        h.scheduler.runningCount.value shouldBe 1

        h.fake.finish("a", JobState.AwaitingReview) { it.copy(encodePid = null, error = null) }
        until { h.finished.isNotEmpty() }
        delay(recheck * 2)
        h.finished.map { it.id } shouldBe listOf("a")
        h.fake.calls shouldHaveSize 2
    }

    test("keep-for-retry backoff doubles per consecutive kept result") {
        val recheck = 150L
        val h = harness(recheckIntervalMs = recheck)
        h.scheduler.start()
        h.scheduler.enqueue(listOf(job("a")))
        val kept: (Job) -> Job = { it.copy(encodePid = 99, workerJobDir = "/w/a", error = "stage out failed") }
        h.fake.finish("a", JobState.Encoding, kept)
        until { h.fake.calls.size == 2 }
        val firstKept = System.currentTimeMillis()
        h.fake.finish("a", JobState.Encoding, kept)
        until(timeoutMs = 5_000) { h.fake.calls.size == 3 }
        (h.fake.calls[2].atMs - firstKept) shouldBeGreaterThanOrEqual 2 * recheck - 20
    }

    test("cancel of a job waiting for a stage-out retry marks it Cancelled and cleans it up") {
        val h = harness(recheckIntervalMs = 10_000)
        h.scheduler.start()
        h.scheduler.enqueue(listOf(job("a")))
        h.fake.finish("a", JobState.Encoding) { it.copy(encodePid = 99, workerJobDir = "/w/a", error = "x") }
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
        delay(200)
        h.store.get("i").shouldNotBeNull()
        h.scheduler.remove("i")
        until { h.fake.cleaned.size == 2 }
        delay(200)
        h.store.get("i").shouldNotBeNull()
    }

    test("remove keeps the job with an error when cleanup leaves it cleanupPending") {
        val h = harness()
        h.fake.cleanup = { j -> h.store.upsert(j.copy(cleanupPending = true, error = "cleanup pending: box offline")) }
        h.store.upsert(job("c", REMOTE, JobState.Cancelled).copy(cleanupPending = true))
        h.scheduler.remove("c")
        until { h.store.get("c")?.error?.contains("not removed") == true }
        h.store.get("c")!!.error shouldBe "cleanup pending: box offline; not removed until cleanup succeeds"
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
        h.store.upsert(job("r", state = JobState.AwaitingReview).copy(workerJobDir = "/w/r", reviewCopy = "/w/r/out.mkv"))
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
        h.store.jobs.value.map { it.id } shouldBe listOf("p", "i")

        gate.complete(Unit)
        until { h.store.get("p")?.cleanupPending == false }
        delay(100)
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

    test("shutdown(cancelEncodes = true) timing out marks unfinished jobs Cancelled + cleanupPending") {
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

    test("shutdown(cancelEncodes = false) timing out leaves unfinished jobs to be re-attached") {
        val h = harness()
        val gate = CompletableDeferred<Unit>()
        h.fake.cancelGate = gate
        h.scheduler.start()
        h.scheduler.enqueue(listOf(job("a")))
        until { h.fake.calls.size == 1 }
        h.scheduler.shutdown(cancelEncodes = false, timeoutMs = 200)
        h.store.get("a")!!.let {
            it.state shouldBe JobState.StagingIn
            it.cleanupPending shouldBe false
        }
        gate.complete(Unit)
    }

    test("wait reasons: offline worker, failed disk check, unknown free space; cleared when the job starts") {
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

    test("start, enqueue and reassign ask to connect the workers and sources of unfinished jobs") {
        val h = harness()
        h.online[REMOTE] = false
        val src = Machine.Remote("src")
        fun on(id: String, worker: Machine, state: JobState, pending: Boolean = false) =
            job(id, worker, state).copy(source = Location(src, "/m/$id.mkv"), output = Location(src, "/av1/$id.mkv"), cleanupPending = pending)
        h.store.upsert(on("q", REMOTE, JobState.Queued))
        h.store.upsert(on("done", Machine.Remote("old"), JobState.Accepted).copy(source = Location(Machine.Remote("oldsrc"), "/m/d.mkv")))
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

    test("a pending cleanup is retried while its worker is online, with doubling backoff, until it succeeds") {
        val recheck = 150L
        val h = harness(recheckIntervalMs = recheck)
        val failing: suspend (Job) -> Unit = { j ->
            h.store.get(j.id)?.let { h.store.upsert(it.copy(cleanupPending = true, error = "cleanup pending: box offline")) }
        }
        h.fake.cleanup = failing
        h.online[REMOTE] = false
        h.store.upsert(job("c", REMOTE, JobState.Cancelled).copy(cleanupPending = true))
        h.scheduler.start()
        until { h.fake.cleaned.size == 1 }
        delay(recheck * 4)
        h.fake.cleaned shouldHaveSize 1

        h.online[REMOTE] = true
        until { h.fake.cleaned.size == 3 }
        (h.fake.cleanedAt[2] - h.fake.cleanedAt[1]) shouldBeGreaterThanOrEqual 2 * recheck - 20
        h.fake.cleanup = { j -> h.store.get(j.id)?.let { h.store.upsert(it.copy(cleanupPending = false, error = null)) } }
        until(timeoutMs = 10_000) { h.store.get("c")!!.cleanupPending == false }
        val n = h.fake.cleaned.size
        delay(recheck * 6)
        h.fake.cleaned shouldHaveSize n
    }

    test("move reorders the queue") {
        val h = harness()
        h.scheduler.enqueue(listOf(job("a"), job("b"), job("c")))
        h.scheduler.move("c", -2)
        h.store.jobs.value.map { it.id } shouldBe listOf("c", "a", "b")
    }
})
