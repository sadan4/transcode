package zip.sadan.transcode.job

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import zip.sadan.transcode.Preset
import zip.sadan.transcode.job.perf.Estimator
import zip.sadan.transcode.job.perf.PerfData
import zip.sadan.transcode.job.perf.Work
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.store.JobStore
import zip.sadan.transcode.store.SettingsStore
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Job as Coroutine

private val logger = KotlinLogging.logger {}

/**
 * Starts each job's next [Phase] on its worker, in queue order. Per worker, encodes hold one of
 * `maxConcurrent` encode slots, and copies between machines (stage-in, stage-out) hold one of
 * `maxTransfers` transfer slots, so downloads and uploads run alongside encodes. Downloads run
 * ahead by at most `maxConcurrent` jobs (StagingIn + Staged) per worker, which bounds the disk the
 * staged inputs use. A job leaving Queued also needs its worker online and twice the input size
 * free there; a transfer also needs its source online.
 *
 * One dispatcher coroutine makes every start decision; it wakes on [enqueue], on a job stopping, on
 * a settings change, at a kept stage-out's retry time, and every [recheckIntervalMs]. It also
 * retries pending cleanups (doubling backoff) while their worker is online, and publishes why a
 * waiting job isn't starting.
 *
 * The executor persists its own state transitions; this class persists only queue-level ones
 * (blocking, cancelling a job that isn't executing, retry copies, reassign, remove).
 *
 * An Auto job ([Job.auto]) has no worker until it leaves the queue: each tick the [Balancer] plans
 * every waiting Auto job over the online [pool] machines that can run its preset, and a job whose
 * best machine can start it now is bound to that machine and started. Its next phases then stay on
 * that machine.
 *
 * Exceptions from callbacks, the store and the executor are caught and logged to stderr so they
 * never reach [scope]; [scope] should still be a SupervisorJob scope.
 */
class Scheduler(
    private val store: JobStore,
    private val executor: JobExecutor,
    private val settings: SettingsStore,
    private val isOnline: (Machine) -> Boolean,
    /**
     * Resolves the worker temp dir itself; null = unknown and a throw = check failed, so nothing
     * starts there this tick (either way a wait reason says so).
     */
    private val freeBytes: suspend (Machine) -> Long?,
    private val scope: CoroutineScope,
    /** Called when a job reaches AwaitingReview. */
    private val onJobFinished: suspend (Job) -> Unit = {},
    private val recheckIntervalMs: Long = 30_000,
    /**
     * Asks for a machine to be connected: called for the worker and source of every unfinished job
     * at [start], and for those of jobs added by [enqueue] or moved by [reassign]. Should do
     * nothing for a machine already online.
     */
    private val connect: (Machine) -> Unit = {},
    /**
     * Why a machine that isn't online isn't, e.g. "offline" or "not connected"; shown in wait
     * reasons.
     */
    private val notOnlineReason: (Machine) -> String = { "offline" },
    /**
     * Machines the Auto worker may use (enabled, in the pool); asked to connect while Auto jobs
     * wait.
     */
    private val pool: () -> List<Machine> = { emptyList() },
    /** Whether an online machine has the encoders [Preset] needs. */
    private val canRun: (Machine, Preset) -> Boolean = { _, _ -> true },
    /**
     * An Auto job's source work, from a probe; null when it can't be probed (estimates then go by
     * bytes). Called once per job while its source is online, outside the lock.
     */
    private val workOf: suspend (Job) -> Work? = { null },
    /** Speed estimates for the [Balancer], fresh each tick. */
    private val estimator: () -> Estimator = { Estimator(PerfData()) },
) {
    /**
     * An executing phase; [transfer] = it holds a transfer slot (else an encode slot, unless
     * [phase] is a same-machine stage-out, which holds neither).
     */
    private class Running(
        val worker: Machine,
        val phase: Phase,
        val transfer: Boolean,
    ) {
        @Volatile var userCancelled = false
        lateinit var coroutine: Coroutine
    }

    private val lock = Any()
    private val running = HashMap<String, Running>()
    private val cleanups = HashMap<String, Coroutine>()
    private val removing = HashSet<String>()

    /**
     * Encoded jobs kept for a stage-out retry: when (monotonic ms) they may run again, and the wait
     * after the next keep.
     */
    private val retryAt = HashMap<String, Long>()
    private val retryBackoff = HashMap<String, Long>()

    /**
     * cleanupPending jobs: when (monotonic ms) their cleanup is retried next, and the wait used
     * last.
     */
    private val cleanupRetryAt = HashMap<String, Long>()
    private val cleanupBackoff = HashMap<String, Long>()

    private var started = false
    private var stopped = false
    private var loop: Coroutine? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)

    private val _progress = MutableStateFlow<Map<String, JobProgress>>(emptyMap())
    val progress: StateFlow<Map<String, JobProgress>> = _progress

    private val _runningCount = MutableStateFlow(0)
    val runningCount: StateFlow<Int> = _runningCount

    private val _waitReasons = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Probed work of waiting Auto jobs, by id. */
    private val work = HashMap<String, Work>()

    private val _autoPicks = MutableStateFlow<Map<String, AutoPick>>(emptyMap())

    /**
     * Job id -> the machine a waiting Auto job would run on now, and its estimated finish (seconds
     * from the tick).
     */
    val autoPicks: StateFlow<Map<String, AutoPick>> = _autoPicks

    /**
     * Job id -> why that waiting job is not starting (worker or source not online, disk check
     * failed).
     */
    val waitReasons: StateFlow<Map<String, String>> = _waitReasons

    private val _queueEta = MutableStateFlow<QueueEta?>(null)

    /** When the unfinished jobs should all be back on their sources; null when none are left. */
    val queueEta: StateFlow<QueueEta?> = _queueEta

    /**
     * Cleans up Interrupted and cleanupPending jobs, then dispatches; the first tick re-attaches
     * every encode.
     */
    fun start() {
        synchronized(lock) {
            if (started || stopped) return
            started = true
            val jobs = store.jobs.value
            jobs
                .filter { it.state == JobState.Interrupted || it.cleanupPending }
                .forEach { launchCleanup(it) }
            requestConnections(jobs.filter { !it.state.terminal || it.cleanupPending })
            loop =
                scope.launch {
                    launch { settings.settings.collect { signal() } }
                    // Running jobs' progress moves the ETA between ticks; at most once a second.
                    launch {
                        _progress.collect {
                            _queueEta.value = guarded("queue eta") { estimateQueue(store.jobs.value) }
                            delay(ETA_REFRESH_MS.milliseconds)
                        }
                    }
                    while (true) {
                        guard("dispatch") { dispatch() }
                        withTimeoutOrNull(nextWaitMs().milliseconds) { wake.receive() }
                    }
                }
        }
    }

    fun enqueue(jobs: List<Job>) {
        jobs.forEach(store::upsert)
        requestConnections(jobs)
        signal()
    }

    /**
     * User cancel: an executing job is cancelled with `userCancelled() == true`; a waiting one
     * becomes Cancelled (a Staged or Encoded one, or an encode not yet re-attached, then has its
     * worker side cleaned up).
     */
    fun cancel(id: String) {
        synchronized(lock) {
            running[id]?.let {
                it.userCancelled = true
                it.coroutine.cancel()
                return
            }
            val job = store.get(id) ?: return
            when {
                job.state == JobState.Queued || job.state == JobState.BlockedLowDisk -> {
                    store.upsert(
                        job.copy(
                            state = JobState.Cancelled,
                            finishedAt = System.currentTimeMillis(),
                        ),
                    )
                }

                job.isResting() || job.isReattach() -> {
                    cancelRest(job)
                }
            }
        }
        signal()
    }

    /**
     * Failed/Cancelled/Interrupted/Rejected: appends a fresh Queued copy under a new id; the old
     * job stays.
     */
    fun retry(id: String) {
        synchronized(lock) {
            val job = store.get(id) ?: return
            // The old job's pending cleanup removes the partial at the output path the copy would
            // share.
            if (
                job.state !in RETRYABLE ||
                job.cleanupPending ||
                id in running ||
                id in cleanups ||
                id in removing
            ) {
                return
            }
            store.upsert(
                Job(
                    id = UUID.randomUUID().toString(),
                    source = job.source,
                    worker = if (job.auto) job.source.machine else job.worker,
                    preset = job.preset,
                    output = job.output,
                    inputSize = job.inputSize,
                    createdAt = System.currentTimeMillis(),
                    auto = job.auto,
                ),
            )
        }
        signal()
    }

    /**
     * Moves a job to [worker], or to Auto when null. Queued/BlockedLowDisk/Interrupted/Failed move
     * at once (their old worker paths were cleaned up already and are dropped). A Staged job
     * becomes Queued with its old worker's job dir cleaned up first ([Job.pendingWorker] until
     * then; a cleanup that can't finish now is retried like any other). Not while the job runs or
     * its cleanup is pending or running (the cleanup targets the old worker).
     */
    fun reassign(
        id: String,
        worker: Machine?,
    ) {
        synchronized(lock) {
            val job = store.get(id) ?: return
            if (job.cleanupPending || id in running || id in cleanups || id in removing) return
            val auto = worker == null
            val target = worker ?: job.source.machine
            when (job.state) {
                in REASSIGNABLE -> {
                    if (job.worker == target && job.auto == auto) return
                    val state =
                        if (job.state == JobState.BlockedLowDisk) JobState.Queued else job.state
                    store.upsert(
                        job.copy(
                            worker = target,
                            auto = auto,
                            state = state,
                            workerJobDir = null,
                            hopDir = null,
                        ),
                    )
                }

                JobState.Staged -> {
                    if (!auto && job.worker == target) return
                    val moving =
                        job.copy(
                            state = JobState.Queued,
                            cleanupPending = true,
                            pendingWorker = target,
                            auto = auto,
                            error = null,
                        )
                    store.upsert(moving)
                    launchCleanup(moving) { signal() }
                }

                else -> {
                    return
                }
            }
        }
        store.get(id)?.let { requestConnections(listOf(it)) }
        signal()
    }

    fun move(
        id: String,
        delta: Int,
    ) {
        store.move(id, delta)
        signal()
    }

    /**
     * Non-active jobs only. An Interrupted, Staged, Encoded or cleanupPending job, or one holding a
     * review copy, is cleaned up first and removed only if that cleanup finished and left nothing
     * pending; otherwise it stays (with an error saying why, if the worker was unreachable).
     */
    fun remove(id: String) {
        synchronized(lock) {
            val job = store.get(id) ?: return
            if (job.state.active || id in running || id in removing) return
            if (
                job.state == JobState.Interrupted ||
                job.isResting() ||
                job.cleanupPending ||
                job.reviewCopy != null
            ) {
                removing += id
                // Cancelled first: a cleanup that can't finish now leaves it pending, and a
                // Staged/Encoded job whose
                // files a later retry deletes must never run its next phase.
                val target =
                    if (job.isResting()) {
                        retryAt.remove(id)
                        retryBackoff.remove(id)
                        job
                            .copy(
                                state = JobState.Cancelled,
                                finishedAt = System.currentTimeMillis(),
                                cleanupPending = true,
                                error = null,
                            ).also(store::upsert)
                    } else {
                        job
                    }
                launchCleanup(target) { completed ->
                    removing -= id
                    val current = store.get(id) ?: return@launchCleanup
                    when {
                        !completed -> {
                            Unit
                        }

                        current.cleanupPending -> {
                            store.upsert(
                                current.copy(
                                    error =
                                        (current.error ?: "cleanup pending: unknown problem") +
                                            "; $NOT_REMOVED",
                                ),
                            )
                        }

                        else -> {
                            store.remove(id)
                        }
                    }
                }
            } else {
                store.remove(id)
            }
        }
    }

    /**
     * Stops dispatching, cancels every executing job with `userCancelled() == cancelEncodes`, and
     * joins them for up to [timeoutMs]. With [cancelEncodes], a job whose cancel hasn't finished by
     * then is persisted Cancelled + cleanupPending, so the next launch's cleanup kills and removes
     * it instead of re-attaching it.
     */
    suspend fun shutdown(
        cancelEncodes: Boolean,
        timeoutMs: Long = Long.MAX_VALUE,
    ) {
        val [dispatcher, jobs] =
            synchronized(lock) {
                stopped = true
                val l = loop
                loop = null
                l?.cancel()
                // Snapshot first: a cancelled job may resume inline and leave `running` (the lock
                // is reentrant).
                val entries = running.entries.map { it.key to it.value }
                entries.forEach { [_, it] ->
                    // A user cancel already in flight stays a user cancel.
                    it.userCancelled = it.userCancelled || cancelEncodes
                    it.coroutine.cancel()
                }
                l to entries
            }
        val joined =
            withTimeoutOrNull(timeoutMs.milliseconds) {
                dispatcher?.join()
                jobs.map { it.second.coroutine }.joinAll()
            } != null
        if (!joined && cancelEncodes) markCancelUnfinished(jobs)
    }

    /** The user's cancel of these jobs didn't finish: record it, so they are never re-attached. */
    private fun markCancelUnfinished(jobs: List<Pair<String, Running>>) =
        synchronized(lock) {
            for ([id, entry] in jobs) {
                if (running[id] !== entry) continue
                guard("mark cancelled $id") {
                    val current = store.get(id)
                    if (current != null && current.state.active) {
                        store.upsert(
                            current.copy(
                                state = JobState.Cancelled,
                                cleanupPending = true,
                                finishedAt = System.currentTimeMillis(),
                                error = "cleanup pending: cancel did not finish before exit",
                            ),
                        )
                    }
                }
            }
        }

    private fun requestConnections(jobs: List<Job>) {
        val auto =
            if (jobs.any { it.awaitsBinding() }) {
                guarded("pool") { pool() }.orEmpty()
            } else {
                emptyList()
            }
        (jobs.flatMap { listOfNotNull(it.worker, it.source.machine, it.pendingWorker) } + auto)
            .distinct()
            .forEach { m -> guard("connect $m") { connect(m) } }
    }

    private fun signal() {
        wake.trySend(Unit)
    }

    private suspend fun dispatch() {
        // Read under the lock: a job leaves `running` (in [execute]'s finally) only after the
        // executor persisted
        // its final state, so a job not in `running` here shows that state.
        val jobs =
            synchronized(lock) {
                if (stopped) return
                val jobs = store.jobs.value
                val waiting =
                    jobs
                        .filter { it.state == JobState.Encoded && it.id !in running }
                        .map { it.id }
                        .toSet()
                retryAt.keys.retainAll(waiting)
                retryBackoff.keys.retainAll(waiting + running.keys)
                // Re-attach: regardless of slots and isOnline (the runner's poll loop waits for the
                // worker); it still
                // holds an encode slot.
                for (job in jobs) {
                    if (job.isReattach() && job.id !in running) launchExecute(job)
                }
                retryCleanups(jobs, monotonicMs())
                rebindMoved(jobs)
                store.jobs.value
            }
        val reasons = HashMap<String, String>()
        val picks = HashMap<String, AutoPick>()
        try {
            startQueued(jobs, reasons, picks)
        } finally {
            _waitReasons.value = reasons
            _autoPicks.value = picks
            _queueEta.value = guarded("queue eta") { estimateQueue(store.jobs.value) }
        }
    }

    /**
     * Simulates every unfinished job over its worker's encode slots (Auto jobs over the online pool
     * machines that can run them, ignoring disk space) and returns when the last output is back.
     * Copies are not limited to their transfer slots, so this leans optimistic.
     */
    private fun estimateQueue(jobs: List<Job>): QueueEta? {
        val pending = jobs.filter { it.state in QUEUED_FOR_ETA && !it.cleanupPending }
        if (pending.isEmpty()) return null
        val nowMs = System.currentTimeMillis()
        val est = guarded("estimator") { estimator() } ?: Estimator(PerfData())
        val progress = _progress.value
        val s = settings.settings.value
        val unbound = pending.filter { it.awaitsBinding() }
        val autoNodes =
            if (unbound.isEmpty()) {
                emptyList()
            } else {
                guarded("pool") { pool() }.orEmpty().distinct().filter { online(it) }
            }
        val nodes =
            (pending.filter { !it.awaitsBinding() }.map { it.worker } + autoNodes).distinct().map {
                Balancer.Node(it, s.machineSettings(it).maxConcurrent, Long.MAX_VALUE)
            }
        val canRunCache = HashMap<Pair<Machine, String>, Boolean>()
        // Copies out of finished encodes hold no encode slot.
        val tails = HashMap<String, Double>()
        val items = ArrayList<Balancer.Item>()
        for (job in pending) {
            val p = progress[job.id]
            val left = p?.fraction?.let { (1 - it).coerceIn(0.0, 1.0) } ?: 1.0
            when {
                job.state == JobState.Encoded -> {
                    tails[job.id] = est.copyOutSec(job, job.worker)
                }

                job.state == JobState.StagingOut -> {
                    tails[job.id] = est.copyOutSec(job, job.worker) * left
                }

                job.awaitsBinding() -> {
                    val w = synchronized(lock) { work[job.id] } ?: Work(null, job.inputSize)
                    val candidates =
                        autoNodes
                            .filter { m ->
                                canRunCache.getOrPut(m to job.preset.name) {
                                    guarded("canRun $m") { canRun(m, job.preset) } == true
                                }
                            }.toSet()
                    items += Balancer.Item.Auto(job, w, candidates)
                }

                job.state == JobState.Encoding -> {
                    val remaining =
                        p?.etaSeconds?.toDouble()
                            ?: job.encodeStartedAt?.let { started ->
                                val full =
                                    est.encodeSec(job.knownWork(), job.worker, job.preset.name)
                                (full - (nowMs - started) / 1000.0).coerceAtLeast(0.0)
                            }
                    items += Balancer.Item.Pinned(job, job.knownWork(), remaining, running = true)
                }

                job.state == JobState.StagingIn -> {
                    val copy =
                        est.transferSec(job.inputSize.toDouble(), job.source.machine, job.worker)
                    items += Balancer.Item.Pinned(job, job.knownWork(), readySec = copy * left)
                }

                else -> {
                    items += Balancer.Item.Pinned(job, job.knownWork())
                }
            }
        }
        // Running encodes hold their slots first, then the rest in queue order (as planAuto).
        val ordered =
            items.filter { it is Balancer.Item.Pinned && it.running } +
                items.filter { !(it is Balancer.Item.Pinned && it.running) }
        val finish = Balancer.simulate(nodes, ordered, est).finishSec + tails
        return QueueEta(
            atMs = nowMs,
            finishSec = finish.values.maxOrNull(),
            jobs = pending.size,
            unestimated = pending.count { it.id !in finish },
        )
    }

    /** Holding [lock]. A moved Staged job whose old worker is cleaned up goes to its new worker. */
    private fun rebindMoved(jobs: List<Job>) {
        for (job in jobs) {
            val target = job.pendingWorker ?: continue
            if (job.cleanupPending || busy(job.id)) continue
            if (job.state != JobState.Queued) {
                store.upsert(job.copy(pendingWorker = null))
                continue
            }
            store.upsert(
                job.copy(worker = target, pendingWorker = null, workerJobDir = null, hopDir = null),
            )
        }
    }

    /**
     * Holding [lock]. Relaunches pending cleanups that are due and whose worker is online; the
     * first retry comes [recheckIntervalMs] after the job is first seen pending, then the wait
     * doubles up to [MAX_RETRY_BACKOFF_MS].
     */
    private fun retryCleanups(
        jobs: List<Job>,
        now: Long,
    ) {
        val pending = jobs.filter { it.cleanupPending }.map { it.id }.toSet()
        cleanupRetryAt.keys.retainAll(pending)
        cleanupBackoff.keys.retainAll(pending)
        for (job in jobs) {
            val id = job.id
            if (id !in pending || id in running || id in cleanups || id in removing) continue
            val at = cleanupRetryAt[id]
            if (at == null) {
                cleanupRetryAt[id] = now + recheckIntervalMs
                cleanupBackoff[id] = recheckIntervalMs
            } else if (at <= now && isOnline(job.worker)) {
                val wait =
                    ((cleanupBackoff[id] ?: recheckIntervalMs) * 2).coerceAtMost(
                        MAX_RETRY_BACKOFF_MS,
                    )
                cleanupBackoff[id] = wait
                cleanupRetryAt[id] = now + wait
                launchCleanup(job)
            }
        }
    }

    /**
     * Starts the next phase of every waiting job (Queued, BlockedLowDisk, Staged, Encoded) whose
     * slot is free.
     */
    private suspend fun startQueued(
        jobs: List<Job>,
        reasons: MutableMap<String, String>,
        picks: MutableMap<String, AutoPick>,
    ) {
        val free = HashMap<Machine, Result<Long?>>()
        val now = monotonicMs()
        val decisions = planAuto(jobs, free, reasons)
        for (job in jobs) {
            if (job.isReattach() || job.cleanupPending) continue
            if (job.awaitsBinding()) {
                if (job.pendingWorker == null) {
                    startAuto(job, decisions[job.id], free, reasons, picks, now)
                }
                continue
            }
            val phase = job.nextPhase() ?: continue
            val worker = job.worker
            if (!synchronized(lock) { !busy(job.id) && canStart(job, phase, now) }) continue
            val needed =
                if (phase == Phase.Encode) {
                    listOf(worker)
                } else {
                    listOf(worker, job.source.machine).distinct()
                }
            val offline = needed.firstOrNull { !isOnline(it) }
            if (offline != null) {
                reasons[job.id] = "waiting: ${label(offline)} ${notOnlineReason(offline)}"
                continue
            }
            // Only a job leaving the queue claims new disk on the worker.
            val leavesQueue = job.state == JobState.Queued || job.state == JobState.BlockedLowDisk
            val bytes =
                if (!leavesQueue) {
                    null
                } else {
                    val result = free.getOrPut(worker) { freeBytesResult(worker) }
                    result.getOrElse { e ->
                        reasons[job.id] = "disk check failed: ${e.message ?: e}"
                        continue
                    }
                        ?: run {
                            reasons[job.id] = "disk check failed: free space unknown"
                            continue
                        }
                }
            synchronized(lock) {
                if (stopped) return
                // Re-read: the job may have been cancelled, reassigned or removed while freeBytes
                // ran.
                val current = store.get(job.id)
                if (
                    current != null &&
                    current.worker == worker &&
                    !current.isReattach() &&
                    current.nextPhase() == phase &&
                    !current.cleanupPending &&
                    !busy(current.id)
                ) {
                    if (bytes != null && bytes < current.inputSize * 2) {
                        if (current.state != JobState.BlockedLowDisk) {
                            store.upsert(current.copy(state = JobState.BlockedLowDisk))
                        }
                    } else if (canStart(current, phase, now)) {
                        launchExecute(current)
                    }
                }
            }
        }
    }

    /**
     * Plans the waiting Auto jobs (up to a lookahead) over the online pool machines; jobs whose
     * source is offline get a wait reason instead. Every executing encode and waiting pinned job on
     * a pool machine counts toward its backlog. Fills [free] for every pool machine when an Auto
     * job waits.
     */
    private suspend fun planAuto(
        jobs: List<Job>,
        free: MutableMap<Machine, Result<Long?>>,
        reasons: MutableMap<String, String>,
    ): Map<String, Balancer.Decision> {
        val waiting =
            synchronized(lock) {
                jobs
                    .filter {
                        it.awaitsBinding() &&
                            !it.cleanupPending &&
                            it.pendingWorker == null &&
                            !busy(it.id)
                    }.also { w -> work.keys.retainAll(w.map { it.id }.toSet()) }
            }
        if (waiting.isEmpty()) return emptyMap()
        val s = settings.settings.value
        val nodes =
            guarded("pool") { pool() }
                .orEmpty()
                .distinct()
                .filter { online(it) }
                .map { m ->
                    val bytes = free.getOrPut(m) { freeBytesResult(m) }.getOrNull()
                    Balancer.Node(m, s.machineSettings(m).maxConcurrent, bytes)
                }
        val lookahead = maxOf(MIN_LOOKAHEAD, 2 * nodes.sumOf { it.slots })
        val considered = waiting.take(lookahead)
        val auto = ArrayList<Balancer.Item>()
        for (job in considered) {
            val src = job.source.machine
            if (!online(src)) {
                reasons[job.id] = "auto: waiting: ${label(src)} ${notOnlineReason(src)}"
                continue
            }
            val w =
                synchronized(lock) { work[job.id] }
                    ?: run {
                        val probed =
                            try {
                                workOf(job)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                logger.debug(e) { "job ${job.id}: work estimate failed" }
                                null
                            }
                        (probed ?: Work(null, job.inputSize)).also {
                            synchronized(lock) { work[job.id] = it }
                        }
                    }
            val candidates =
                nodes
                    .map { it.machine }
                    .filter { m -> guarded("canRun $m") { canRun(m, job.preset) } == true }
                    .toSet()
            auto += Balancer.Item.Auto(job, w, candidates)
        }
        val progress = _progress.value
        val pinned =
            synchronized(lock) {
                val onNodes = nodes.map { it.machine }.toSet()
                val runningEncodes =
                    jobs
                        .filter { it.worker in onNodes && it.state == JobState.Encoding }
                        .map {
                            Balancer.Item.Pinned(
                                it,
                                it.knownWork(),
                                progress[it.id]?.etaSeconds?.toDouble(),
                                running = true,
                            )
                        }
                val waitingPinned =
                    jobs
                        .filter {
                            it.worker in onNodes &&
                                !it.awaitsBinding() &&
                                it.state in
                                setOf(
                                    JobState.Queued,
                                    JobState.BlockedLowDisk,
                                    JobState.StagingIn,
                                    JobState.Staged,
                                )
                        }.map { Balancer.Item.Pinned(it, it.knownWork()) }
                runningEncodes + waitingPinned
            }
        // Queue order between pinned and Auto jobs: running encodes first, then everything waiting
        // as queued.
        val order = jobs.withIndex().associate { [i, j] -> j.id to i }
        val items =
            pinned.filter { it.running } +
                (pinned.filter { !it.running } + auto).sortedBy {
                    order[it.job.id] ?: Int.MAX_VALUE
                }
        return Balancer.plan(
            nodes,
            items,
            guarded("estimator") { estimator() } ?: Estimator(PerfData()),
        )
    }

    /**
     * Binds an Auto job to its picked machine and starts it there, if that machine can start it
     * now.
     */
    private fun startAuto(
        job: Job,
        decision: Balancer.Decision?,
        free: MutableMap<Machine, Result<Long?>>,
        reasons: MutableMap<String, String>,
        picks: MutableMap<String, AutoPick>,
        now: Long,
    ) {
        when (decision) {
            null -> {
                reasons.putIfAbsent(job.id, "auto: waiting for earlier Auto jobs to be placed")
            }

            is Balancer.Decision.None -> {
                reasons[job.id] = "auto: ${decision.reason}"
            }

            Balancer.Decision.LowDisk -> {
                reasons[job.id] = "auto: no machine has twice the source size free"
                synchronized(lock) {
                    if (stopped) return
                    val current = store.get(job.id) ?: return
                    if (
                        current.awaitsBinding() &&
                        current.state == JobState.Queued &&
                        !current.cleanupPending &&
                        !busy(current.id)
                    ) {
                        store.upsert(current.copy(state = JobState.BlockedLowDisk))
                    }
                }
            }

            is Balancer.Decision.Pick -> {
                val m = decision.machine
                val others =
                    decision.runnerUp?.let { "; ${label(it)} ~${duration(decision.runnerUpSec!!)}" }
                        ?: ""
                val estimate = "done in ~${duration(decision.finishSec)}$others"
                synchronized(lock) {
                    if (stopped) return
                    val current = store.get(job.id) ?: return
                    if (
                        !current.awaitsBinding() ||
                        current.cleanupPending ||
                        current.pendingWorker != null ||
                        busy(current.id)
                    ) {
                        return
                    }
                    val bound = current.copy(worker = m, state = JobState.Queued)
                    val phase = bound.nextPhase() ?: return
                    val bytes = free[m]?.getOrNull()
                    when {
                        !canStart(bound, phase, now) -> {
                            reasons[job.id] = "auto: waiting for ${label(m)} ($estimate)"
                        }

                        bytes == null || bytes < bound.inputSize * 2 -> {
                            reasons[job.id] = "auto: waiting for disk space on ${label(m)}"
                        }

                        else -> {
                            store.upsert(bound)
                            launchExecute(bound)
                            free[m] = Result.success(bytes - bound.inputSize * 2)
                            return
                        }
                    }
                    // Room exists somewhere now: no longer blocked, just waiting.
                    if (current.state == JobState.BlockedLowDisk) {
                        store.upsert(current.copy(state = JobState.Queued))
                    }
                    picks[job.id] = AutoPick(m, decision.finishSec)
                }
            }
        }
    }

    private fun online(m: Machine): Boolean = guarded("isOnline $m") { isOnline(m) } == true

    /**
     * Holding [lock]. A job that is executing, being removed, or being cleaned up starts nothing.
     */
    private fun busy(id: String) = id in running || id in removing || id in cleanups

    /**
     * Holding [lock]. Whether [job]'s [phase] has its slot (and run-ahead room, or retry time) now.
     */
    private fun canStart(
        job: Job,
        phase: Phase,
        now: Long,
    ): Boolean {
        val worker = job.worker
        val ms = settings.settings.value.machineSettings(worker)
        val here = running.values.filter { it.worker == worker }
        val transferFree = here.count { it.transfer } < ms.maxTransfers
        return when (phase) {
            Phase.Encode -> {
                here.count { it.phase == Phase.Encode } < ms.maxConcurrent
            }

            Phase.StageIn -> {
                // Read the store, not the tick's snapshot: jobs launched this tick changed state
                // since.
                val staged =
                    store.jobs.value.count {
                        it.worker == worker && it.state == JobState.Staged && it.id !in running
                    }
                transferFree && here.count { it.phase == Phase.StageIn } + staged < ms.maxConcurrent
            }

            Phase.StageOut -> {
                (retryAt[job.id] ?: 0) <= now && (!job.usesTransferSlot(phase) || transferFree)
            }
        }
    }

    /**
     * Holding [lock]. UNDISPATCHED so the body (and its `finally`) always runs, even if a cancel
     * arrives before the coroutine would have been dispatched; the executor then persists the
     * cancel itself.
     */
    private fun launchExecute(job: Job) {
        val phase = requireNotNull(job.nextPhase()) { "job ${job.id} in ${job.state} has no phase" }
        val entry = Running(job.worker, phase, job.usesTransferSlot(phase))
        running[job.id] = entry
        _runningCount.value = running.size
        entry.coroutine = scope.launch(start = CoroutineStart.UNDISPATCHED) { execute(job, entry) }
    }

    private suspend fun execute(
        job: Job,
        entry: Running,
    ) {
        var result: Job? = null
        try {
            result =
                executor.execute(
                    job,
                    { p -> _progress.update { it + (job.id to p) } },
                    { entry.userCancelled },
                )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The executor handles its own failures; this only keeps a bug in it from killing the
            // scope.
            report("execute ${job.id}", e)
            result =
                (store.get(job.id) ?: job).copy(
                    state = JobState.Failed,
                    error = e.message ?: e.toString(),
                    finishedAt = System.currentTimeMillis(),
                )
            guard("persist failed ${job.id}") { store.upsert(result) }
        } finally {
            synchronized(lock) {
                if (running[job.id] === entry) running.remove(job.id)
                _runningCount.value = running.size
                _progress.update { it - job.id }
                result?.let { guard("settle ${job.id}") { settle(it, entry) } }
            }
            signal()
        }
        if (result.state == JobState.AwaitingReview) {
            guard("onJobFinished ${job.id}") { onJobFinished(result) }
        }
    }

    /**
     * Holding [lock]. A user cancel that arrived as the phase finished cancels the job now. A kept
     * stage-out (Encoded with an error) waits (doubling backoff) and runs again; anything else
     * resets the backoff.
     */
    private fun settle(
        result: Job,
        entry: Running,
    ) {
        val id = result.id
        if (entry.userCancelled && result.isResting()) {
            cancelRest(result)
            return
        }
        if (result.state == JobState.Encoded && result.error != null) {
            val wait = retryBackoff[id] ?: recheckIntervalMs
            retryAt[id] = monotonicMs() + wait
            retryBackoff[id] = (wait * 2).coerceAtMost(MAX_RETRY_BACKOFF_MS)
        } else {
            retryAt.remove(id)
            retryBackoff.remove(id)
        }
    }

    /**
     * Holding [lock]. A job resting between phases (or an encode not yet re-attached): Cancelled,
     * then the worker side is cleaned up.
     */
    private fun cancelRest(job: Job) {
        retryAt.remove(job.id)
        retryBackoff.remove(job.id)
        val cancelled =
            job.copy(
                state = JobState.Cancelled,
                finishedAt = System.currentTimeMillis(),
                cleanupPending = true,
                error = null,
            )
        store.upsert(cancelled)
        launchCleanup(cancelled)
    }

    /**
     * Holding [lock]. Runs after any cleanup already in flight for the job. [then] runs (holding
     * [lock]) when done, with `completed = false` if the cleanup threw or was cancelled.
     */
    private fun launchCleanup(
        job: Job,
        then: (completed: Boolean) -> Unit = {},
    ) {
        val prior = cleanups[job.id]
        var completed = false
        val c =
            scope.launch {
                prior?.join()
                guard("cleanup ${job.id}") {
                    executor.cleanupInterrupted(store.get(job.id) ?: job)
                    completed = true
                }
            }
        cleanups[job.id] = c
        c.invokeOnCompletion { cause ->
            synchronized(lock) {
                if (cleanups[job.id] === c) cleanups.remove(job.id)
                guard("after cleanup ${job.id}") { then(cause == null && completed) }
            }
        }
    }

    /** Runs [block]; any exception but cancellation is logged and swallowed (null). */
    private inline fun <T> guarded(
        what: String,
        block: () -> T,
    ): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            report(what, e)
            null
        }

    /** Runs [block]; any exception but cancellation is logged and swallowed. */
    private inline fun guard(
        what: String,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            report(what, e)
        }
    }

    private fun report(
        what: String,
        e: Exception,
    ) {
        logger.error(e) { "$what failed" }
    }

    private suspend fun freeBytesResult(worker: Machine): Result<Long?> =
        try {
            Result.success(freeBytes(worker))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    private fun nextWaitMs(): Long {
        val next =
            synchronized(lock) { (retryAt.values + cleanupRetryAt.values).minOrNull() }
                ?: return recheckIntervalMs
        return (next - monotonicMs()).coerceIn(1, recheckIntervalMs)
    }

    /** Resting between phases, with files on the worker. */
    private fun Job.isResting() = state == JobState.Staged || state == JobState.Encoded

    /** An Auto job not yet bound to a worker. */
    private fun Job.awaitsBinding() = auto && (state == JobState.Queued || state == JobState.BlockedLowDisk)

    /** Work from what stage-in recorded, else by size. */
    private fun Job.knownWork(): Work {
        val w = inputWidth
        val h = inputHeight
        val d = inputDurationSec
        return Work(
            if (w != null && h != null && d != null) w.toDouble() * h * d else null,
            inputSize,
        )
    }

    /**
     * An encode that runs detached on the worker with nothing polling it (restored, or left by a
     * shutdown).
     */
    private fun Job.isReattach() = state == JobState.Encoding && encodePid != null

    private companion object {
        const val MAX_RETRY_BACKOFF_MS = 10 * 60 * 1000L
        const val NOT_REMOVED = "not removed until cleanup succeeds"

        /** Fewest waiting Auto jobs planned per tick (else twice the pool's encode slots). */
        const val MIN_LOOKAHEAD = 4
        const val ETA_REFRESH_MS = 1_000L
        val RETRYABLE =
            setOf(JobState.Failed, JobState.Cancelled, JobState.Interrupted, JobState.Rejected)

        /** Jobs still on their way to review. */
        val QUEUED_FOR_ETA =
            setOf(
                JobState.Queued,
                JobState.BlockedLowDisk,
                JobState.StagingIn,
                JobState.Staged,
                JobState.Encoding,
                JobState.Encoded,
                JobState.StagingOut,
            )
        val REASSIGNABLE =
            setOf(JobState.Queued, JobState.BlockedLowDisk, JobState.Interrupted, JobState.Failed)

        fun monotonicMs() = System.nanoTime() / 1_000_000

        fun label(m: Machine): String = Balancer.label(m)

        /** "45s", "12m", "1h05m". */
        fun duration(sec: Double): String {
            val s = sec.coerceAtLeast(0.0).toLong()
            return when {
                s < 60 -> "${s}s"
                s < 3600 -> "${(s + 30) / 60}m"
                else -> "%dh%02dm".format(s / 3600, (s % 3600) / 60)
            }
        }
    }
}
