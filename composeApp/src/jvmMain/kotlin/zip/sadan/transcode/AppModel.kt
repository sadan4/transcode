package zip.sadan.transcode

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import zip.sadan.transcode.fixup.StatsFixup
import zip.sadan.transcode.fs.FileEntry
import zip.sadan.transcode.fs.FileLister
import zip.sadan.transcode.fs.LocalFileLister
import zip.sadan.transcode.fs.RemoteFileLister
import zip.sadan.transcode.fs.WindowsFileLister
import zip.sadan.transcode.job.Job
import zip.sadan.transcode.job.JobRunner
import zip.sadan.transcode.job.Scheduler
import zip.sadan.transcode.job.Transfer
import zip.sadan.transcode.job.perf.PerfStats
import zip.sadan.transcode.job.perf.Work
import zip.sadan.transcode.machine.AppPaths
import zip.sadan.transcode.machine.Capabilities
import zip.sadan.transcode.machine.DiskFree
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.MachineRegistry
import zip.sadan.transcode.machine.MachineService
import zip.sadan.transcode.machine.MachineStatus
import zip.sadan.transcode.machine.RemoteOs
import zip.sadan.transcode.probe.Ffprobe
import zip.sadan.transcode.review.Player
import zip.sadan.transcode.review.ReviewActions
import zip.sadan.transcode.review.StreamServer
import zip.sadan.transcode.store.JobStore
import zip.sadan.transcode.store.SettingsStore
import zip.sadan.transcode.ui.BrowserState
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.Path

private val logger = KotlinLogging.logger {}

class AppModel(
    private val scope: CoroutineScope,
    configDir: Path = AppPaths.configDir,
    controlDir: Path = AppPaths.controlDir,
    sshConfig: Path = Path(System.getProperty("user.home"), ".ssh/config"),
) {
    val settings = SettingsStore(configDir.resolve("settings.json"))
    val registry = MachineRegistry(controlDir)
    val machineService = MachineService(registry, settings, scope, sshConfig)
    val ffprobe = Ffprobe(registry, settings)

    val jobStore = JobStore(configDir.resolve("jobs.json"))
    val perfStats = PerfStats(configDir.resolve("stats.json"))
    val jobRunner =
        JobRunner(registry, settings, jobStore, machineService::capabilities, perf = perfStats)
    val transfer =
        Transfer(
            registry,
            {
                Capabilities.rsyncUsable(
                    machineService.capabilities(Machine.Local),
                    machineService.capabilities(it),
                )
            },
            {
                AppPaths.localCacheDir
                    .resolve("hop")
                    .resolve(it)
                    .toString()
            },
        )
    private val streamServer = StreamServer(registry)
    val player = Player(registry, transfer, streamServer::url)

    // Through the scheduler: a job with cleanup pending is cleaned up before it leaves the queue.
    val reviewActions: ReviewActions =
        ReviewActions(
            jobStore,
            registry,
            ffprobe,
            player,
            settings,
            removeJob = { scheduler.remove(it) },
        )
    val scheduler: Scheduler =
        Scheduler(
            store = jobStore,
            executor = jobRunner,
            settings = settings,
            isOnline = { machineService.status.value[it.id] is MachineStatus.Online },
            freeBytes = { m -> freeBytes(m) },
            scope = scope,
            onJobFinished = { reviewActions.onFinished(it) },
            connect = { m ->
                val s = machineService.status.value[m.id]
                if (s !is MachineStatus.Online && s != MachineStatus.Connecting) {
                    machineService.connect(m)
                }
            },
            notOnlineReason = { m ->
                when (machineService.status.value[m.id]) {
                    MachineStatus.Connecting -> "connecting"
                    is MachineStatus.Offline -> "offline"
                    else -> "not connected"
                }
            },
            pool = { autoPool() },
            canRun = { m, preset ->
                machineService.capabilities(m)?.let { caps ->
                    preset.requiredEncoders().all { it in caps.encoders }
                } == true
            },
            workOf = { job -> work(job) },
            estimator = perfStats::estimator,
        )

    init {
        // Connects the workers and sources of unfinished jobs, so queued jobs, re-attaches and
        // cleanups can proceed.
        scheduler.start()
    }

    fun close() {
        streamServer.close()
        scope.cancel()
    }

    /** For work that must outlive the composition that started it, such as accept/reject. */
    fun launch(block: suspend () -> Unit) = scope.launch { block() }

    /** Machines the Auto worker may use: enabled, with "Use for Auto" on. */
    fun autoPool(): List<Machine> {
        val s = settings.settings.value
        return machineService.allMachines.value.filter {
            s.machineSettings(it).let { ms -> ms.enabled && ms.autoPool }
        }
    }

    /**
     * Pixel-seconds of the source's first video stream (cover art aside); null when it can't be
     * probed.
     */
    private suspend fun work(job: Job): Work? {
        val probe = ffprobe.probe(job.source).getOrNull() ?: return null
        val video = probe.mainVideo
        val duration = probe.format.durationSec
        val pixels =
            if (video != null && duration != null) {
                video.width!!.toDouble() * video.height!! * duration
            } else {
                null
            }
        return Work(pixels, job.inputSize)
    }

    /**
     * Null when the machine's capabilities are unknown; throws when the check fails (the scheduler
     * reports it).
     */
    private suspend fun freeBytes(m: Machine): Long? {
        val caps = machineService.capabilities(m) ?: return null
        return DiskFree.freeBytes(
            registry.runner(m),
            registry.commands(m),
            caps.resolve(
                settings.settings.value
                    .machineSettings(m)
                    .tempDir,
            ),
        )
    }

    /**
     * Outputs of jobs that are not finished, or whose cleanup (which removes the partial next to
     * the output) is still pending; a new job must not target the same file.
     */
    fun queuedOutputs(): Set<String> =
        jobStore.jobs.value
            .filter { !it.state.terminal || it.cleanupPending }
            .map { it.output.path }
            .toSet()

    /** Which of [paths] exist on [machine]; the paths are passed as argv only. */
    suspend fun existingPaths(
        machine: Machine,
        paths: List<String>,
    ): Set<String> {
        if (paths.isEmpty()) return emptySet()
        val r = registry.runner(machine).run(registry.commands(machine).existingPaths(paths))
        check(r.ok) { r.stderr.trim().ifEmpty { "existence check exited with ${r.exitCode}" } }
        val found =
            r.stdout
                .split('\u0000')
                .filter { it.isNotEmpty() }
                .toSet()
        logger.debug {
            "existence check on ${machine.id}: ${found.size} of ${paths.size} exist" +
                found.joinToString("") { "\n  exists: $it" } +
                (found - paths.toSet()).joinToString("") { "\n  NOT ASKED FOR: $it" }
        }
        return found
    }

    /**
     * Sources of [machine]'s unfinished jobs: a size-metadata fixup must not edit a file a job is
     * still reading.
     */
    fun inUsePaths(machine: Machine): Set<String> =
        jobStore.jobs.value
            .filter { !it.state.terminal && it.source.machine == machine }
            .map { it.source.path }
            .toSet()

    /** Why a size-metadata fixup can't run on [machine] now; null when it can. */
    fun fixupUnavailable(machine: Machine): String? =
        when (val s = machineService.status.value[machine.id]) {
            is MachineStatus.Online -> "mkvpropedit not found".takeUnless { s.caps.mkvpropedit }
            MachineStatus.Connecting -> "connecting"
            is MachineStatus.Offline -> "offline"
            else -> "not connected"
        }

    private val fixupState = MutableStateFlow<Map<String, StatsFixup>>(emptyMap())

    /** The latest size-metadata fixup per machine id, running or finished until dismissed. */
    val fixups: StateFlow<Map<String, StatsFixup>> = fixupState

    /**
     * Runs a size-metadata fixup of [files] on [machine] on the model's scope, so it outlives the
     * browser; [onDone] runs once it finishes. Ignored while one is running there.
     */
    fun startFixup(
        machine: Machine,
        files: List<FileEntry>,
        onDone: () -> Unit,
    ) {
        val fixup = StatsFixup(registry.runner(machine), registry.commands(machine)) { inUsePaths(machine) }
        var started = false
        fixupState.update { m ->
            if (m[machine.id]?.progress?.value?.finished == false) {
                m
            } else {
                started = true
                m + (machine.id to fixup)
            }
        }
        if (!started) return
        scope.launch {
            try {
                fixup.run(files)
            } finally {
                onDone()
            }
        }
    }

    /** Forgets [machine]'s finished fixup. */
    fun dismissFixup(machine: Machine) {
        fixupState.update { m -> if (m[machine.id]?.progress?.value?.finished == true) m - machine.id else m }
    }

    private val browsers = ConcurrentHashMap<String, BrowserState>()

    /** A remote machine must be Online (capabilities known) before its browser is created. */
    fun browser(machine: Machine): BrowserState =
        browsers.computeIfAbsent(machine.id) {
            val initialDir =
                when (machine) {
                    Machine.Local -> {
                        System.getProperty("user.home")
                    }

                    is Machine.Remote -> {
                        checkNotNull(machineService.capabilities(machine)) {
                            "${machine.id} is not online"
                        }.home
                    }
                }
            BrowserState(
                machine,
                lister(machine),
                scope,
                initialDir,
                windows = machineService.capabilities(machine)?.os == RemoteOs.Windows,
            ) {
                settings.settings.value.videoExtensions
                    .map { it.lowercase() }
                    .toSet()
            }
        }

    fun lister(machine: Machine): FileLister =
        when (machine) {
            Machine.Local -> {
                LocalFileLister()
            }

            is Machine.Remote -> {
                val caps =
                    checkNotNull(machineService.capabilities(machine)) {
                        "${machine.id} is not online"
                    }
                if (caps.os == RemoteOs.Windows) {
                    WindowsFileLister(registry.runner(machine))
                } else {
                    RemoteFileLister(registry.runner(machine), caps.gnuFind)
                }
            }
        }
}
