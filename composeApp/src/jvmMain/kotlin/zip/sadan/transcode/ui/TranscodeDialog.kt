package zip.sadan.transcode.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import zip.sadan.transcode.AppModel
import zip.sadan.transcode.job.OutputPlanner
import zip.sadan.transcode.job.PlannedOutput
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.MachineStatus
import zip.sadan.transcode.preset.Note
import zip.sadan.transcode.probe.ProbeResult
import zip.sadan.transcode.store.Settings
import kotlin.time.Duration.Companion.milliseconds

private val logger = KotlinLogging.logger {}

/** How many selected files are probed for the "What to expect" notes. */
private const val PROBE_SAMPLE = 8

@Composable
fun TranscodeDialog(
    model: AppModel,
    form: TranscodeForm,
    onDismiss: () -> Unit,
) {
    val machines by model.machineService.machines.collectAsState()
    val statuses by model.machineService.status.collectAsState()
    val settings by model.settings.settings.collectAsState()
    val queued by model.jobStore.jobs.collectAsState()

    // null until the existence check for the current output paths has finished.
    var existing by remember { mutableStateOf<Set<String>?>(null) }
    var checkError by remember { mutableStateOf<String?>(null) }
    val outputs = form.pathsToCheck()
    LaunchedEffect(outputs) {
        existing = null
        checkError = null
        delay(250.milliseconds)
        try {
            existing = model.existingPaths(form.source, outputs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "existence check on ${form.source.id} failed for $outputs" }
            checkError = "Could not check existing files: ${e.message}"
        }
    }
    val queuedOutputs = remember(queued) { model.queuedOutputs() }
    val plan: List<PlannedOutput> = form.plan(existing.orEmpty(), queuedOutputs)
    val conflicts = plan.filter { it.conflict != null }
    LaunchedEffect(existing, conflicts) {
        // Until the check is done every path counts as missing, so a conflict then is not final.
        val found = existing ?: return@LaunchedEffect
        conflicts.forEach { p ->
            logger.info {
                "transcode plan conflict \"${p.conflict}\" on ${form.source.id}:" +
                    "\n  input:  ${p.input}" +
                    "\n  output: ${p.output} (exists=${p.output in found}, " +
                    "queued=${p.output in queuedOutputs})" +
                    "\n  target: ${p.target} (exists=${p.target in found})"
            }
        }
    }
    // Probed inputs by path, filled in as each probe finishes; failures are left out.
    var probes by remember { mutableStateOf<Map<String, ProbeResult>>(emptyMap()) }
    var probing by remember { mutableStateOf(true) }
    val sample = remember(form) { form.inputs.take(PROBE_SAMPLE) }
    LaunchedEffect(form) {
        sample.forEach { e ->
            model.ffprobe.probe(Location(form.source, e.path), e.size, e.mtimeMs).onSuccess {
                probes = probes + (e.path to it)
            }
        }
        probing = false
    }
    LaunchedEffect(form) {
        // A remote default worker is only connected on demand; start it so it can become eligible.
        form.preferredWorker?.let { m ->
            if (statuses[m.id].let { it == null || it is MachineStatus.Offline }) {
                model.machineService.connect(m)
            }
        }
    }
    val eligibility = { m: Machine ->
        form.workerEligibility(m, statuses[m.id], model.machineService.capabilities(m))
    }
    val pool = remember(settings, machines) { model.autoPool().filter { it in machines } }
    LaunchedEffect(form.auto, pool) {
        // Auto can only use connected machines: start connecting the pool when Auto is (or may
        // become) selected.
        if (form.auto || form.preferAuto) {
            pool.forEach { m ->
                if (statuses[m.id].let { it == null || it is MachineStatus.Offline }) {
                    model.machineService.connect(m)
                }
            }
        }
    }
    val autoReason = form.autoEligibility(pool, eligibility)
    LaunchedEffect(statuses, machines, form.preset, pool) {
        form.ensureEligibleWorker(machines, form.autoEligibility(pool, eligibility), eligibility)
    }
    val workerReason = if (form.auto) autoReason else eligibility(form.worker)
    val workerLabel = if (form.auto) "Auto" else form.worker.label()
    val canEnqueue =
        existing != null &&
            plan.none { it.conflict != null } &&
            workerReason == null &&
            plan.isNotEmpty()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            val n = form.removedAudio.size
            Text(
                if (n > 0) {
                    "Remove $n audio track${if (n == 1) "" else "s"}"
                } else {
                    "Transcode ${form.inputs.size} file${if (form.inputs.size == 1) "" else "s"}"
                },
            )
        },
        text = {
            Column(Modifier.width(720.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Picker(
                        "Worker",
                        workerLabel,
                        listOf<Machine?>(null) + machines,
                        {
                            it?.label()
                                ?: "Auto (${pool.size} machine${if (pool.size == 1) "" else "s"})"
                        },
                        { if (it == null) autoReason else eligibility(it) },
                    ) {
                        if (it == null) form.pickAuto() else form.pickWorker(it)
                    }
                    if (form.removedAudio.isEmpty()) {
                        Picker(
                            "Preset",
                            form.preset.name,
                            settings.presets.ifEmpty { Settings().presets },
                            { it.name },
                            { null },
                        ) {
                            form.preset = it
                        }
                    }
                }
                if (form.removedAudio.isNotEmpty()) {
                    Text(
                        "${form.preset.name}. Everything else is copied as is, nothing is re-encoded.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (workerReason != null) {
                    Text("$workerLabel: $workerReason", color = MaterialTheme.colorScheme.error)
                }
                if (form.auto && workerReason == null) {
                    Text(
                        "Each job goes to the machine expected to finish it first, from measured encode and copy speeds.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (form.removedAudio.isEmpty()) {
                    Expectations(form.expectations(probes), probes.size, form.inputs.size, probing)
                }
                Text(
                    "Each encode is written to a hidden ${OutputPlanner.TEMP_DIR} folder next to its original. Review then replaces the original or deletes the encode.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(form.forceMkv, { form.forceMkv = it })
                    Text("Force .mkv")
                }
                when {
                    checkError != null -> {
                        Text(checkError!!, color = MaterialTheme.colorScheme.error)
                    }

                    existing == null -> {
                        Text("Checking existing files…", style = MaterialTheme.typography.bodySmall)
                    }
                }
                LazyColumn(Modifier.heightIn(max = 280.dp).fillMaxWidth()) {
                    items(plan, key = { it.input }) { p ->
                        val bad = p.conflict != null
                        Column(Modifier.fillMaxWidth()) {
                            Text(
                                "${p.input.substringAfterLast('/')}  →  ${p.target.substringAfterLast('/')}",
                                color =
                                    if (bad) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                style = MaterialTheme.typography.bodySmall,
                            )
                            if (bad) {
                                Text(
                                    "  ${p.conflict}",
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = canEnqueue,
                onClick = {
                    model.scheduler.enqueue(form.toJobs(System.currentTimeMillis()))
                    onDismiss()
                },
            ) {
                Text("Enqueue")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun Expectations(
    notes: List<Note>,
    probed: Int,
    total: Int,
    probing: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val basis =
            when {
                probing -> {
                    "reading files ($probed of ${minOf(total, PROBE_SAMPLE)})…"
                }

                probed == 0 -> {
                    "no file could be read"
                }

                probed == total -> {
                    "based on ${if (total == 1) "the selected file" else "all $total files"}"
                }

                else -> {
                    "based on $probed of $total files"
                }
            }
        Text("What to expect: $basis", style = MaterialTheme.typography.labelLarge)
        if (!probing && notes.isEmpty() && probed > 0) {
            Text("Nothing to flag for this preset.", style = MaterialTheme.typography.bodySmall)
        }
        Column(
            Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            notes.forEach { NoteLine(it.severity, it.text) }
        }
    }
}

@Composable
internal fun <T> Picker(
    label: String,
    current: String,
    options: List<T>,
    text: (T) -> String,
    disabledReason: (T) -> String?,
    onPick: (T) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }) { Text("$label: $current  ▾") }
        DropdownMenu(open, { open = false }) {
            options.forEach { o ->
                val reason = disabledReason(o)
                DropdownMenuItem(
                    text = { Text(if (reason == null) text(o) else "${text(o)} ($reason)") },
                    enabled = reason == null,
                    onClick = {
                        onPick(o)
                        open = false
                    },
                )
            }
        }
    }
}
