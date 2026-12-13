package zip.sadan.transcode.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.UUID
import zip.sadan.transcode.Preset
import zip.sadan.transcode.fs.FileEntry
import zip.sadan.transcode.fs.PosixPath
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

class TranscodeForm(
    val source: Machine,
    val selectionRoot: String,
    val inputs: List<FileEntry>,
    val presets: List<Preset>,
    /** Home directory on [source]; a leading `~` in [outputRoot] expands to it. Null when unknown. */
    val home: String? = null,
    /** Worker to use whenever it can run the preset, unless the user picked another; null means [source]. */
    val preferredWorker: Machine? = null,
) {
    var worker: Machine by mutableStateOf(preferredWorker ?: source)
    /** Set once the user picks a worker; [preferredWorker] then stops overriding the choice. */
    private var workerPicked = false
    var preset: Preset by mutableStateOf(presets.first())
    var outputRoot: String by mutableStateOf(OutputPlanner.defaultRoot(selectionRoot))
    var forceMkv: Boolean by mutableStateOf(false)

    private var lastExisting: Set<String> = emptySet()
    private var lastQueued: Set<String> = emptySet()

    /**
     * Null when [m] can run the selected preset; otherwise the reason it can't. [cachedCaps] lets Local count as
     * eligible while it has capabilities but no status entry.
     */
    fun workerEligibility(m: Machine, status: MachineStatus?, cachedCaps: Capabilities? = null): String? {
        val caps = when (status) {
            is MachineStatus.Online -> status.caps
            MachineStatus.Connecting -> return "connecting"
            is MachineStatus.Offline -> return "offline"
            null, MachineStatus.Unknown -> cachedCaps.takeIf { m == Machine.Local } ?: return "not connected"
        }
        return preset.requiredEncoders().firstOrNull { it !in caps.encoders }?.let { "missing encoder: $it" }
    }

    fun pickWorker(m: Machine) {
        worker = m
        workerPicked = true
    }

    /**
     * Switches to [preferredWorker] once it is eligible, unless the user picked a worker. Otherwise, if the current
     * worker is ineligible, switches to the first eligible one: preferred, source, Local, then the rest.
     */
    fun ensureEligibleWorker(machines: List<Machine>, eligibility: (Machine) -> String?) {
        val preferred = preferredWorker?.takeIf { it in machines }
        if (!workerPicked && preferred != null && eligibility(preferred) == null) {
            worker = preferred
            return
        }
        if (eligibility(worker) == null) return
        val order = (listOfNotNull(preferred, source, Machine.Local) + machines).distinct().filter { it in machines }
        order.firstOrNull { eligibility(it) == null }?.let { worker = it }
    }

    fun plan(existing: Set<String>, queuedOutputs: Set<String>): List<PlannedOutput> {
        lastExisting = existing
        lastQueued = queuedOutputs
        val root = home?.let { PosixPath.expandHome(outputRoot, it) } ?: outputRoot
        return OutputPlanner.plan(selectionRoot, inputs.map { it.path }, root, forceMkv, existing, queuedOutputs)
    }

    /**
     * "What to expect" notes for the selected preset, judging each probed input (keyed by path) against the
     * container of its own planned output, warnings first. Uses the sets from the last [plan] call.
     */
    fun expectations(probes: Map<String, ProbeResult>): List<Note> {
        val target = Target.of(preset)
        val outputs = plan(lastExisting, lastQueued).associate { it.input to it.output }
        return probes.flatMap { (input, probe) ->
            val ext = outputs[input]?.substringAfterLast('/')?.substringAfterLast('.', "")?.lowercase()
            CodecGuide.notes(SourceFacts.from(listOf(probe)), target, setOfNotNull(ext?.takeIf { it.isNotEmpty() }))
        }.distinct().sortedBy { it.severity != Severity.WARN }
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
                worker = worker,
                preset = preset,
                output = Location(source, p.output),
                inputSize = byPath.getValue(p.input).size,
                createdAt = now,
            )
        }
    }
}
