package zip.sadan.transcode.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import zip.sadan.transcode.AppModel
import zip.sadan.transcode.job.PlannedOutput
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.MachineStatus
import zip.sadan.transcode.probe.ProbeResult
import zip.sadan.transcode.store.Settings

/** How many selected files are probed for the "What to expect" notes. */
private const val PROBE_SAMPLE = 8

@Composable
fun TranscodeDialog(model: AppModel, form: TranscodeForm, onDismiss: () -> Unit) {
    val machines by model.machineService.machines.collectAsState()
    val statuses by model.machineService.status.collectAsState()
    val settings by model.settings.settings.collectAsState()
    val queued by model.jobStore.jobs.collectAsState()

    // null until the existence check for the current output paths has finished.
    var existing by remember { mutableStateOf<Set<String>?>(null) }
    var checkError by remember { mutableStateOf<String?>(null) }
    val outputs = form.plan(emptySet(), emptySet()).map { it.output }
    LaunchedEffect(outputs) {
        existing = null
        checkError = null
        delay(250)
        try {
            existing = model.existingPaths(form.source, outputs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            checkError = "Could not check existing files: ${e.message}"
        }
    }
    val plan: List<PlannedOutput> = form.plan(existing.orEmpty(), remember(queued) { model.queuedOutputs() })
    // Probed inputs by path, filled in as each probe finishes; failures are left out.
    var probes by remember { mutableStateOf<Map<String, ProbeResult>>(emptyMap()) }
    var probing by remember { mutableStateOf(true) }
    val sample = remember(form) { form.inputs.take(PROBE_SAMPLE) }
    LaunchedEffect(form) {
        sample.forEach { e ->
            model.ffprobe.probe(Location(form.source, e.path), e.size, e.mtimeMs).onSuccess { probes = probes + (e.path to it) }
        }
        probing = false
    }
    LaunchedEffect(form) {
        // A remote default worker is only connected on demand; start it so it can become eligible.
        form.preferredWorker?.let { m ->
            if (statuses[m.id].let { it == null || it is MachineStatus.Offline }) model.machineService.connect(m)
        }
    }
    val eligibility = { m: zip.sadan.transcode.machine.Machine -> form.workerEligibility(m, statuses[m.id], model.machineService.capabilities(m)) }
    LaunchedEffect(statuses, machines, form.preset) { form.ensureEligibleWorker(machines, eligibility) }
    val workerReason = eligibility(form.worker)
    val canEnqueue = existing != null && plan.none { it.conflict != null } && workerReason == null && plan.isNotEmpty()

    var outputField by remember(form) { mutableStateOf(TextFieldValue(form.outputRoot, TextRange(form.outputRoot.length))) }
    // Null when the source machine cannot be listed (a remote that went offline); the field then suggests nothing.
    val completer = remember(form) { runCatching { FolderCompleter(model.lister(form.source), form.home) }.getOrNull() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Transcode ${form.inputs.size} file${if (form.inputs.size == 1) "" else "s"}") },
        text = {
            Column(Modifier.width(720.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Picker("Worker", form.worker.label(), machines, { it.label() }, eligibility) { form.pickWorker(it) }
                    Picker("Preset", form.preset.name, settings.presets.ifEmpty { Settings().presets }, { it.name }, { null }) { form.preset = it }
                }
                if (workerReason != null) Text("${form.worker.label()}: $workerReason", color = MaterialTheme.colorScheme.error)
                Expectations(form.expectations(probes), probes.size, form.inputs.size, probing)
                PathField(
                    value = outputField,
                    onValueChange = {
                        outputField = it
                        form.outputRoot = it.text
                    },
                    complete = { completer?.complete(it, showHidden = false) },
                    label = { Text("Output folder (on ${form.source.label()})") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(form.forceMkv, { form.forceMkv = it })
                    Text("Force .mkv")
                }
                when {
                    checkError != null -> Text(checkError!!, color = MaterialTheme.colorScheme.error)
                    existing == null -> Text("Checking existing files…", style = MaterialTheme.typography.bodySmall)
                }
                LazyColumn(Modifier.heightIn(max = 280.dp).fillMaxWidth()) {
                    items(plan, key = { it.input }) { p ->
                        val bad = p.conflict != null
                        Column(Modifier.fillMaxWidth()) {
                            Text(
                                "${p.input.substringAfterLast('/')}  →  ${p.output}",
                                color = if (bad) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            if (bad) Text("  ${p.conflict}", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(enabled = canEnqueue, onClick = {
                model.scheduler.enqueue(form.toJobs(System.currentTimeMillis()))
                onDismiss()
            }) { Text("Enqueue") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun Expectations(notes: List<zip.sadan.transcode.preset.Note>, probed: Int, total: Int, probing: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val basis = when {
            probing -> "reading files ($probed of ${minOf(total, PROBE_SAMPLE)})…"
            probed == 0 -> "no file could be read"
            probed == total -> "based on ${if (total == 1) "the selected file" else "all $total files"}"
            else -> "based on $probed of $total files"
        }
        Text("What to expect: $basis", style = MaterialTheme.typography.labelLarge)
        if (!probing && notes.isEmpty() && probed > 0) {
            Text("Nothing to flag for this preset.", style = MaterialTheme.typography.bodySmall)
        }
        Column(Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            notes.forEach { NoteLine(it.severity, it.text) }
        }
    }
}

@Composable
internal fun <T> Picker(label: String, current: String, options: List<T>, text: (T) -> String, disabledReason: (T) -> String?, onPick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }) { Text("$label: $current  ▾") }
        DropdownMenu(open, { open = false }) {
            options.forEach { o ->
                val reason = disabledReason(o)
                DropdownMenuItem(
                    text = { Text(if (reason == null) text(o) else "${text(o)} ($reason)") },
                    enabled = reason == null,
                    onClick = { onPick(o); open = false },
                )
            }
        }
    }
}
