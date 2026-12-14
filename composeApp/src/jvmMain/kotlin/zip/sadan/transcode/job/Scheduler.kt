package zip.sadan.transcode.job

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.store.JobStore
import zip.sadan.transcode.store.SettingsStore
import java.util.UUID
import kotlinx.coroutines.Job as Coroutine

/**
 * Starts each job's next [Phase] on its worker, in queue order. Per worker, encodes hold one of `maxConcurrent`
 * encode slots, and copies between machines (stage-in, stage-out) hold one of `maxTransfers` transfer slots, so
 * downloads and uploads run alongside encodes. Downloads run ahead by at most `maxConcurrent` jobs (StagingIn +
 * Staged) per worker, which bounds the disk the staged inputs use. A job leaving Queued also needs its worker online
 * and twice the input size free there; a transfer also needs its source online.
 *
 * One dispatcher coroutine makes every start decision; it wakes on [enqueue], on a job stopping, on a settings
 * change, at a kept stage-out's retry time, and every [recheckIntervalMs]. It also retries pending cleanups
 * (doubling backoff) while their worker is online, and publishes why a waiting job isn't starting.
 *
 * The executor persists its own state transitions; this class persists only queue-level ones (blocking, cancelling
 * a job that isn't executing, retry copies, reassign, remove).
 *
 * Exceptions from callbacks, the store and the executor are caught and logged to stderr so they never reach
 * [scope]; [scope] should still be a SupervisorJob scope.
 */
class Scheduler(
    private val store: JobStore,
    private val executor: JobExecutor,
    private val settings: SettingsStore,
    private val isOnline: (Machine) -> Boolean,
    /** Resolves the worker temp dir itself; null = unknown and a throw = check failed, so nothing starts there this
     *  tick (either way a wait reason says so). */
    private val freeBytes: suspend (Machine) -> Long?,
    private val scope: CoroutineScope,
    /** Called when a job reaches AwaitingReview. */
    private val onJobFinished: suspend (Job) -> Unit = {},
    private val recheckIntervalMs: Long = 30_000,
    /** Asks for a machine to be connected: called for the worker and source of every unfinished job at [start], and
     *  for those of jobs added by [enqueue] or moved by [reassign]. Should do nothing for a machine already online. */
    private val connect: (Machine) -> Unit = {},
    /** Why a machine that isn't online isn't, e.g. "offline" or "not connected"; shown in wait reasons. */
    private val notOnlineReason: (Machine) -> String = { "offline" },
) {
    /** An executing phase; [transfer] = it holds a transfer slot (else an encode slot, unless [phase] is a
     *  same-machine stage-out, which holds neither). */
    private class Running(val worker: Machine, val phase: Phase, val transfer: Boolean) {
        @Volatile var userCancelled = false
        lateinit var coroutine: Coroutine
    }

    private val lock = Any()
    private val running = HashMap<String, Running>()
    private val cleanups = HashMap<String, Coroutine>()
    private val removing = HashSet<String>()

    /** Encoded jobs kept for a stage-out retry: when (monotonic ms) they may run again, and the wait after the next
     *  keep. */
    private val retryAt = HashMap<String, Long>()
    private val retryBackoff = HashMap<String, Long>()

    /** cleanupPending jobs: when (monotonic ms) their cleanup is retried next, and the wait used last. */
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

    /** Job id -> why that waiting job is not starting (worker or source not online, disk check failed). */
    val waitReasons: StateFlow<Map<String, String>> = _waitReasons

    /** Cleans up Interrupted and cleanupPending jobs, then dispatches; the first tick re-attaches every encode. */
    fun start() {
        synchronized(lock) {
            if (started || stopped) return
            started = true
            val jobs = store.jobs.value
            jobs.filter { it.state == JobState.Interrupted || it.cleanupPending }.forEach { launchCleanup(it) }
            requestConnections(jobs.filter { !it.state.terminal || it.cleanupPending })
            loop = scope.launch {
                launch { settings.settings.collect { signal() } }
                while (true) {
                    guard("dispatch") { dispatch() }
                    withTimeoutOrNull(nextWaitMs()) { wake.receive() }
                }
            }
        }
    }

    fun enqueue(jobs: List<Job>) {
        jobs.forEach(store::upsert)
        requestConnections(jobs)
        signal()
    }

    /** User cancel: an executing job is cancelled with `userCancelled() == true`; a waiting one becomes Cancelled (a
     *  Staged or Encoded one, or an encode not yet re-attached, then has its worker side cleaned up). */
    fun cancel(id: String) {
        synchronized(lock) {
            running[id]?.let {
                it.userCancelled = true
                it.coroutine.cancel()
                return
            }
            val job = store.get(id) ?: return
            when {
                job.state == JobState.Queued || job.state == JobState.BlockedLowDisk ->
                    store.upsert(job.copy(state = JobState.Cancelled, finishedAt = System.currentTimeMillis()))
                job.isResting() || job.isReattach() -> cancelRest(job)
            }
        }
        signal()
    }

    /** Failed/Cancelled/Interrupted/Rejected: appends a fresh Queued copy under a new id; the old job stays. */
    fun retry(id: String) {
        synchronized(lock) {
            val job = store.get(id) ?: return
            // The old job's pending cleanup removes the partial at the output path the copy would share.
            if (job.state !in RETRYABLE || job.cleanupPending || id in running || id in cleanups || id in removing) return
            store.upsert(
                Job(
                    id = UUID.randomUUID().toString(), source = job.source, worker = job.worker, preset = job.preset,
                    output = job.output, inputSize = job.inputSize, createdAt = System.currentTimeMillis(),
                ),
            )
        }
        signal()
    }

    /** Queued/BlockedLowDisk/Interrupted/Failed only, and not while its cleanup is pending or running (the cleanup
     *  targets the old worker). Its old worker paths were cleaned up already and are dropped. */
    fun reassign(id: String, worker: Machine) {
        synchronized(lock) {
            val job = store.get(id) ?: return
            if (job.state !in REASSIGNABLE || job.worker == worker || job.cleanupPending) return
            if (id in running || id in cleanups || id in removing) return
            val state = if (job.state == JobState.BlockedLowDisk) JobState.Queued else job.state
            store.upsert(job.copy(worker = worker, state = state, workerJobDir = null, hopDir = null))
        }
        store.get(id)?.takeIf { it.worker == worker }?.let { requestConnections(listOf(it)) }
        signal()
    }

    fun move(id: String, delta: Int) {
        store.move(id, delta)
        signal()
    }

    /**
     * Non-active jobs only. An Interrupted, Staged, Encoded or cleanupPending job, or one holding a review copy, is
     * cleaned up first and removed only if that cleanup finished and left nothing pending; otherwise it stays (with an
     * error saying why, if the worker was unreachable).
     */
    fun remove(id: String) {
        synchronized(lock) {
            val job = store.get(id) ?: return
            if (job.state.active || id in running || id in removing) return
            if (job.state == JobState.Interrupted || job.isResting() || job.cleanupPending || job.reviewCopy != null) {
                removing += id
                // Cancelled first: a cleanup that can't finish now leaves it pending, and a Staged/Encoded job whose
                // files a later retry deletes must never run its next phase.
                val target = if (job.isResting()) {
                    retryAt.remove(id)
                    retryBackoff.remove(id)
                    job.copy(state = JobState.Cancelled, finishedAt = System.currentTimeMillis(), cleanupPending = true, error = null)
                        .also(store::upsert)
                } else {
                    job
                }
                launchCleanup(target) { completed ->
                    removing -= id
                    val current = store.get(id) ?: return@launchCleanup
                    when {
                        !completed -> Unit
                        current.cleanupPending -> store.upsert(
                            current.copy(error = (current.error ?: "cleanup pending: unknown problem") + "; $NOT_REMOVED"),
                        )
                        else -> store.remove(id)
                    }
                }
            } else {
                store.remove(id)
            }
        }
    }

    /**
     * Stops dispatching, cancels every executing job with `userCancelled() == cancelEncodes`, and joins them for up to
     * [timeoutMs]. With [cancelEncodes], a job whose cancel hasn't finished by then is persisted Cancelled +
     * cleanupPending, so the next launch's cleanup kills and removes it instead of re-attaching it.
     */
    suspend fun shutdown(cancelEncodes: Boolean, timeoutMs: Long = Long.MAX_VALUE) {
        val (dispatcher, jobs) = synchronized(lock) {
            stopped = true
            val l = loop
            loop = null
            l?.cancel()
            // Snapshot first: a cancelled job may resume inline and leave `running` (the lock is reentrant).
            val entries = running.entries.map { it.key to it.value }
            entries.forEach { (_, it) ->
                // A user cancel already in flight stays a user cancel.
                it.userCancelled = it.userCancelled || cancelEncodes
                it.coroutine.cancel()
            }
            l to entries
        }
        val joined = withTimeoutOrNull(timeoutMs) {
            dispatcher?.join()
            jobs.map { it.second.coroutine }.joinAll()
        } != null
        if (!joined && cancelEncodes) markCancelUnfinished(jobs)
    }

    /** The user's cancel of these jobs didn't finish: record it, so they are never re-attached. */
    private fun markCancelUnfinished(jobs: List<Pair<String, Running>>) = synchronized(lock) {
        for ((id, entry) in jobs) {
            if (running[id] !== entry) continue
            guard("mark cancelled $id") {
                val current = store.get(id)
                if (current != null && current.state.active) {
                    store.upsert(
                        current.copy(
                            state = JobState.Cancelled, cleanupPending = true, finishedAt = System.currentTimeMillis(),
                            error = "cleanup pending: cancel did not finish before exit",
                        ),
                    )
                }
            }
        }
    }

    private fun requestConnections(jobs: List<Job>) {
        jobs.flatMap { listOf(it.worker, it.source.machine) }.distinct().forEach { m -> guard("connect $m") { connect(m) } }
    }

    private fun signal() {
        wake.trySend(Unit)
    }

    private suspend fun dispatch() {
        // Read under the lock: a job leaves `running` (in [execute]'s finally) only after the executor persisted
        // its final state, so a job not in `running` here shows that state.
        val jobs = synchronized(lock) {
            if (stopped) return
            val jobs = store.jobs.value
            val waiting = jobs.filter { it.state == JobState.Encoded && it.id !in running }.map { it.id }.toSet()
            retryAt.keys.retainAll(waiting)
            retryBackoff.keys.retainAll(waiting + running.keys)
            // Re-attach: regardless of slots and isOnline (the runner's poll loop waits for the worker); it still
            // holds an encode slot.
            for (job in jobs) {
                if (job.isReattach() && job.id !in running) launchExecute(job)
            }
            retryCleanups(jobs, monotonicMs())
            jobs
        }
        val reasons = HashMap<String, String>()
        try {
            startQueued(jobs, reasons)
        } finally {
            _waitReasons.value = reasons
        }
    }

    /** Holding [lock]. Relaunches pending cleanups that are due and whose worker is online; the first retry comes
     *  [recheckIntervalMs] after the job is first seen pending, then the wait doubles up to [MAX_RETRY_BACKOFF_MS]. */
    private fun retryCleanups(jobs: List<Job>, now: Long) {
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
                val wait = ((cleanupBackoff[id] ?: recheckIntervalMs) * 2).coerceAtMost(MAX_RETRY_BACKOFF_MS)
                cleanupBackoff[id] = wait
                cleanupRetryAt[id] = now + wait
                launchCleanup(job)
            }
        }
    }

    /** Starts the next phase of every waiting job (Queued, BlockedLowDisk, Staged, Encoded) whose slot is free. */
    private suspend fun startQueued(jobs: List<Job>, reasons: MutableMap<String, String>) {
        val free = HashMap<Machine, Result<Long?>>()
        val now = monotonicMs()
        for (job in jobs) {
            if (job.isReattach() || job.cleanupPending) continue
            val phase = job.nextPhase() ?: continue
            val worker = job.worker
            if (!synchronized(lock) { !busy(job.id) && canStart(job, phase, now) }) continue
            val needed = if (phase == Phase.Encode) listOf(worker) else listOf(worker, job.source.machine).distinct()
            val offline = needed.firstOrNull { !isOnline(it) }
            if (offline != null) {
                reasons[job.id] = "waiting: ${label(offline)} ${notOnlineReason(offline)}"
                continue
            }
            // Only a job leaving the queue claims new disk on the worker.
            val leavesQueue = job.state == JobState.Queued || job.state == JobState.BlockedLowDisk
            val bytes = if (!leavesQueue) null else {
                val result = free.getOrPut(worker) { freeBytesResult(worker) }
                result.getOrElse { e ->
                    reasons[job.id] = "disk check failed: ${e.message ?: e}"
                    continue
                } ?: run {
                    reasons[job.id] = "disk check failed: free space unknown"
                    continue
                }
            }
            synchronized(lock) {
                if (stopped) return
                // Re-read: the job may have been cancelled, reassigned or removed while freeBytes ran.
                val current = store.get(job.id)
                if (current != null && current.worker == worker && !current.isReattach() && current.nextPhase() == phase &&
                    !current.cleanupPending && !busy(current.id)
                ) {
                    if (bytes != null && bytes < current.inputSize * 2) {
                        if (current.state != JobState.BlockedLowDisk) store.upsert(current.copy(state = JobState.BlockedLowDisk))
                    } else if (canStart(current, phase, now)) {
                        launchExecute(current)
                    }
                }
            }
        }
    }

    /** Holding [lock]. A job that is executing, being removed, or being cleaned up starts nothing. */
    private fun busy(id: String) = id in running || id in removing || id in cleanups

    /** Holding [lock]. Whether [job]'s [phase] has its slot (and run-ahead room, or retry time) now. */
    private fun canStart(job: Job, phase: Phase, now: Long): Boolean {
        val worker = job.worker
        val ms = settings.settings.value.machineSettings(worker)
        val here = running.values.filter { it.worker == worker }
        val transferFree = here.count { it.transfer } < ms.maxTransfers
        return when (phase) {
            Phase.Encode -> here.count { it.phase == Phase.Encode } < ms.maxConcurrent
            Phase.StageIn -> {
                // Read the store, not the tick's snapshot: jobs launched this tick changed state since.
                val staged = store.jobs.value.count { it.worker == worker && it.state == JobState.Staged && it.id !in running }
                transferFree && here.count { it.phase == Phase.StageIn } + staged < ms.maxConcurrent
            }
            Phase.StageOut -> (retryAt[job.id] ?: 0) <= now && (!job.usesTransferSlot(phase) || transferFree)
        }
    }

    /**
     * Holding [lock]. UNDISPATCHED so the body (and its `finally`) always runs, even if a cancel arrives before the
     * coroutine would have been dispatched; the executor then persists the cancel itself.
     */
    private fun launchExecute(job: Job) {
        val phase = requireNotNull(job.nextPhase()) { "job ${job.id} in ${job.state} has no phase" }
        val entry = Running(job.worker, phase, job.usesTransferSlot(phase))
        running[job.id] = entry
        _runningCount.value = running.size
        entry.coroutine = scope.launch(start = CoroutineStart.UNDISPATCHED) { execute(job, entry) }
    }

    private suspend fun execute(job: Job, entry: Running) {
        var result: Job? = null
        try {
            result = executor.execute(job, { p -> _progress.update { it + (job.id to p) } }, { entry.userCancelled })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The executor handles its own failures; this only keeps a bug in it from killing the scope.
            report("execute ${job.id}", e)
            result = (store.get(job.id) ?: job)
                .copy(state = JobState.Failed, error = e.message ?: e.toString(), finishedAt = System.currentTimeMillis())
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
        if (result.state == JobState.AwaitingReview) guard("onJobFinished ${job.id}") { onJobFinished(result) }
    }

    /**
     * Holding [lock]. A user cancel that arrived as the phase finished cancels the job now. A kept stage-out (Encoded
     * with an error) waits (doubling backoff) and runs again; anything else resets the backoff.
     */
    private fun settle(result: Job, entry: Running) {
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

    /** Holding [lock]. A job resting between phases (or an encode not yet re-attached): Cancelled, then the worker
     *  side is cleaned up. */
    private fun cancelRest(job: Job) {
        retryAt.remove(job.id)
        retryBackoff.remove(job.id)
        val cancelled = job.copy(
            state = JobState.Cancelled, finishedAt = System.currentTimeMillis(), cleanupPending = true, error = null,
        )
        store.upsert(cancelled)
        launchCleanup(cancelled)
    }

    /**
     * Holding [lock]. Runs after any cleanup already in flight for the job. [then] runs (holding [lock]) when done,
     * with `completed = false` if the cleanup threw or was cancelled.
     */
    private fun launchCleanup(job: Job, then: (completed: Boolean) -> Unit = {}) {
        val prior = cleanups[job.id]
        var completed = false
        val c = scope.launch {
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

    /** Runs [block]; any exception but cancellation is logged and swallowed. */
    private inline fun guard(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            report(what, e)
        }
    }

    private fun report(what: String, e: Exception) {
        System.err.println("Scheduler: $what failed: $e")
        e.printStackTrace()
    }

    private suspend fun freeBytesResult(worker: Machine): Result<Long?> = try {
        Result.success(freeBytes(worker))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    private fun nextWaitMs(): Long {
        val next = synchronized(lock) { (retryAt.values + cleanupRetryAt.values).minOrNull() } ?: return recheckIntervalMs
        return (next - monotonicMs()).coerceIn(1, recheckIntervalMs)
    }

    /** Resting between phases, with files on the worker. */
    private fun Job.isResting() = state == JobState.Staged || state == JobState.Encoded

    /** An encode that runs detached on the worker with nothing polling it (restored, or left by a shutdown). */
    private fun Job.isReattach() = state == JobState.Encoding && encodePid != null

    private companion object {
        const val MAX_RETRY_BACKOFF_MS = 10 * 60 * 1000L
        const val NOT_REMOVED = "not removed until cleanup succeeds"
        val RETRYABLE = setOf(JobState.Failed, JobState.Cancelled, JobState.Interrupted, JobState.Rejected)
        val REASSIGNABLE = setOf(JobState.Queued, JobState.BlockedLowDisk, JobState.Interrupted, JobState.Failed)

        fun monotonicMs() = System.nanoTime() / 1_000_000

        fun label(m: Machine): String = when (m) {
            Machine.Local -> "local"
            is Machine.Remote -> m.alias
        }
    }
}
