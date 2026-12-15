package zip.sadan.transcode.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import zip.sadan.transcode.Preset
import zip.sadan.transcode.fs.FileEntry
import zip.sadan.transcode.job.Job
import zip.sadan.transcode.job.OutputPlanner
import zip.sadan.transcode.job.PlannedOutput
import zip.sadan.transcode.machine.Capabilities
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.MachineStatus
import zip.sadan.transcode.preset.CodecGuide
import zip.sadan.transcode.preset.Note
import zip.sadan.transcode.preset.Severity
import zip.sadan.transcode.preset.SourceFacts
import zip.sadan.transcode.preset.Target
import zip.sadan.transcode.probe.ProbeResult
import java.util.UUID

class TranscodeForm(
    val source: Machine,
    val inputs: List<FileEntry>,
    val presets: List<Preset>,
    /**
     * Worker to use whenever it can run the preset, unless the user picked another; null means
     * [source].
     */
    val preferredWorker: Machine? = null,
    /**
     * Preselect Auto whenever it is usable, unless the user picked a worker (overrides
     * [preferredWorker]).
     */
    val preferAuto: Boolean = false,
    /**
     * Non-empty for a remux that drops these audio tracks (`a:N`) of a single input; [presets] is
     * then the matching [Preset.removeAudio].
     */
    val removedAudio: List<Int> = emptyList(),
) {
    var worker: Machine by mutableStateOf(preferredWorker ?: source)

    /** The scheduler picks each job's worker ([worker] is then ignored). */
    var auto: Boolean by mutableStateOf(false)

    /** Set once the user picks a worker; [preferredWorker] then stops overriding the choice. */
    private var workerPicked = false
    var preset: Preset by mutableStateOf(presets.first())
    var forceMkv: Boolean by mutableStateOf(false)

    private var lastExisting: Set<String> = emptySet()
    private var lastQueued: Set<String> = emptySet()

    /**
     * Null when [m] can run the selected preset; otherwise the reason it can't. [cachedCaps] lets
     * Local count as eligible while it has capabilities but no status entry.
     */
    fun workerEligibility(
        m: Machine,
        status: MachineStatus?,
        cachedCaps: Capabilities? = null,
    ): String? {
        val caps =
            when (status) {
                is MachineStatus.Online -> {
                    status.caps
                }

                MachineStatus.Connecting -> {
                    return "connecting"
                }

                is MachineStatus.Offline -> {
                    return "offline"
                }

                null,
                MachineStatus.Unknown,
                -> {
                    cachedCaps.takeIf { m == Machine.Local } ?: return "not connected"
                }
            }
        return preset
            .requiredEncoders()
            .firstOrNull { it !in caps.encoders }
            ?.let { "missing encoder: $it" }
    }

    fun pickWorker(m: Machine) {
        worker = m
        auto = false
        workerPicked = true
    }

    fun pickAuto() {
        auto = true
        workerPicked = true
    }

    /** Null when Auto can run the selected preset: some machine of [pool] can. */
    fun autoEligibility(
        pool: List<Machine>,
        eligibility: (Machine) -> String?,
    ): String? {
        if (pool.isEmpty()) return "no machine has Use for Auto on"
        val reasons = pool.map(eligibility)
        return when {
            reasons.any { it == null } -> null
            reasons.any { it == "connecting" } -> "connecting"
            else -> "no Auto machine online can run this preset"
        }
    }

    /**
     * Auto: selected while [autoReason] is null if [preferAuto] (until the user picks), and dropped
     * when it becomes ineligible. Otherwise switches to [preferredWorker] once it is eligible,
     * unless the user picked a worker. Otherwise, if the current worker is ineligible, switches to
     * the first eligible one: preferred, source, Local, then the rest.
     */
    fun ensureEligibleWorker(
        machines: List<Machine>,
        autoReason: String? = "unavailable",
        eligibility: (Machine) -> String?,
    ) {
        if (!workerPicked && preferAuto) auto = autoReason == null
        if (auto) {
            if (autoReason == null) return
            auto = false
        }
        val preferred = preferredWorker?.takeIf { it in machines }
        if (!workerPicked && preferred != null && eligibility(preferred) == null) {
            worker = preferred
            return
        }
        if (eligibility(worker) == null) return
        val order =
            (listOfNotNull(preferred, source, Machine.Local) + machines).distinct().filter {
                it in machines
            }
        order.firstOrNull { eligibility(it) == null }?.let { worker = it }
    }

    /** Outputs and replace targets whose existence [plan] needs. */
    fun pathsToCheck(): List<String> = OutputPlanner.pathsToCheck(inputs.map { it.path }, forceMkv)

    fun plan(
        existing: Set<String>,
        queuedOutputs: Set<String>,
    ): List<PlannedOutput> {
        lastExisting = existing
        lastQueued = queuedOutputs
        return OutputPlanner.plan(inputs.map { it.path }, forceMkv, existing, queuedOutputs)
    }

    /**
     * "What to expect" notes for the selected preset, judging each probed input (keyed by path)
     * against the container of its own planned output, warnings first. Uses the sets from the last
     * [plan] call.
     */
    fun expectations(probes: Map<String, ProbeResult>): List<Note> {
        val target = Target.of(preset)
        val outputs = plan(lastExisting, lastQueued).associate { it.input to it.output }
        return probes
            .flatMap { [input, probe] ->
                val ext =
                    outputs[input]
                        ?.substringAfterLast('/')
                        ?.substringAfterLast('.', "")
                        ?.lowercase()
                CodecGuide.notes(
                    SourceFacts.from(listOf(probe)),
                    target,
                    setOfNotNull(ext?.takeIf { it.isNotEmpty() }),
                )
            }.distinct()
            .sortedBy { it.severity != Severity.WARN }
    }

    /** Uses the sets from the last [plan] call. */
    fun toJobs(now: Long): List<Job> {
        val planned = plan(lastExisting, lastQueued)
        check(planned.none { it.conflict != null }) { "plan has conflicts" }
        val byPath = inputs.associateBy { it.path }
        return planned.map { p ->
            Job(
                id = UUID.randomUUID().toString(),
                source = Location(source, p.input),
                worker = if (auto) source else worker,
                preset = preset,
                output = Location(source, p.output),
                inputSize = byPath.getValue(p.input).size,
                createdAt = now,
                auto = auto,
                removedAudio = removedAudio,
            )
        }
    }
}
