package zip.sadan.transcode.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import zip.sadan.transcode.AppModel
import zip.sadan.transcode.job.AutoPick
import zip.sadan.transcode.job.Job
import zip.sadan.transcode.job.JobProgress
import zip.sadan.transcode.job.JobState
import zip.sadan.transcode.job.QueueEta
import zip.sadan.transcode.job.QueueGroup
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.review.VerifyReport
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds

private val logger = KotlinLogging.logger {}

private val AMBER = Color(0xFFFFB300)
private val REORDERABLE =
    setOf(JobState.Queued, JobState.BlockedLowDisk, JobState.Interrupted, JobState.Failed)

/** States a job waits in for its next phase to start; the scheduler may publish why it isn't. */
private val WAITING = setOf(JobState.Queued, JobState.Staged, JobState.Encoded)
private val RETRYABLE =
    setOf(JobState.Failed, JobState.Cancelled, JobState.Interrupted, JobState.Rejected)

@Composable
fun QueueScreen(
    model: AppModel,
    modifier: Modifier = Modifier,
) {
    val jobs by model.jobStore.jobs.collectAsState()
    val progress by model.scheduler.progress.collectAsState()
    val waitReasons by model.scheduler.waitReasons.collectAsState()
    val autoPicks by model.scheduler.autoPicks.collectAsState()
    val machines by model.machineService.machines.collectAsState()
    val settings by model.settings.settings.collectAsState()
    val queueEta by model.scheduler.queueEta.collectAsState()
    var logJob by remember { mutableStateOf<Job?>(null) }
    var reviewJobId by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var confirmBulk by remember { mutableStateOf(false) }
    var bulkErrors by remember { mutableStateOf<List<String>>(emptyList()) }
    var bulkBusy by remember { mutableStateOf(false) }
    val sorted = QueueGroup.sort(jobs, settings.queueOrder)
    val awaiting = sorted.filter { it.state == JobState.AwaitingReview }
    val chosen = awaiting.filter { it.id in selected }

    Column(modifier.fillMaxSize()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Queue", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            queueEta?.let { QueueEtaText(it) }
        }
        HorizontalDivider()
        if (awaiting.isNotEmpty()) {
            Row(
                Modifier.padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    enabled = chosen.isNotEmpty() && !bulkBusy,
                    onClick = { confirmBulk = true },
                ) {
                    Text("Replace selected (${chosen.size})")
                }
                TextButton(
                    onClick = {
                        selected =
                            if (chosen.size == awaiting.size) {
                                emptySet()
                            } else {
                                awaiting.map { it.id }.toSet()
                            }
                    },
                ) {
                    Text(if (chosen.size == awaiting.size) "Select none" else "Select all")
                }
            }
            bulkErrors.forEach {
                Text(
                    it,
                    Modifier.padding(horizontal = 12.dp),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            HorizontalDivider()
        }
        if (jobs.isEmpty()) Text("No jobs", Modifier.padding(12.dp))
        LazyColumn(Modifier.fillMaxSize()) {
            items(sorted, key = { it.id }) { job ->
                QueueRow(
                    model,
                    job,
                    progress[job.id],
                    waitReasons[job.id],
                    autoPicks[job.id],
                    machines,
                    onLog = { logJob = job },
                    selected = job.id in selected,
                    onSelect = { on ->
                        selected = if (on) selected + job.id else selected - job.id
                    },
                    onReview = { reviewJobId = job.id },
                    upDelta = QueueGroup.moveDelta(jobs, sorted, job.id, -1),
                    downDelta = QueueGroup.moveDelta(jobs, sorted, job.id, 1),
                )
                HorizontalDivider()
            }
        }
    }
    reviewJobId?.let { id ->
        val live = jobs.firstOrNull { it.id == id }
        if (live == null || live.state != JobState.AwaitingReview) {
            reviewJobId = null
        } else {
            ReviewPanel(model, live, onClose = { reviewJobId = null })
        }
    }
    if (confirmBulk) {
        BulkAcceptDialog(model, chosen, onDismiss = { confirmBulk = false }) { batch ->
            confirmBulk = false
            bulkBusy = true
            bulkErrors = emptyList()
            model.launch {
                try {
                    val errors = mutableListOf<String>()
                    for (j in batch) {
                        model.reviewActions
                            .replace(j)
                            .onFailure {
                                errors += "${j.source.path.substringAfterLast('/')}: ${it.message}"
                            }.onSuccess { selected = selected - j.id }
                    }
                    bulkErrors = errors
                } finally {
                    bulkBusy = false
                }
            }
        }
    }
    logJob?.let { shown ->
        // Show the live copy, not the one captured when the button was pressed.
        val live = jobs.firstOrNull { it.id == shown.id } ?: shown
        AlertDialog(
            onDismissRequest = { logJob = null },
            title = { Text("Log: ${live.output.path.substringAfterLast('/')}") },
            text = {
                SelectionContainer {
                    Text(
                        live.log.joinToString("\n").ifEmpty { "(empty)" },
                        Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = { TextButton(onClick = { logJob = null }) { Text("Close") } },
        )
    }
}

/**
 * Verifies each chosen job (the same report the review panel shows) and lists its issues. Jobs with
 * issues, or whose verification failed, are left out unless their "include anyway" box is ticked.
 */
@Composable
private fun BulkAcceptDialog(
    model: AppModel,
    chosen: List<Job>,
    onDismiss: () -> Unit,
    onConfirm: (List<Job>) -> Unit,
) {
    // The selection as it was when the dialog opened; it doesn't shift while reports load.
    val jobs = remember { chosen }
    var reports by remember { mutableStateOf<Map<String, Result<VerifyReport>>>(emptyMap()) }
    var includeAnyway by remember { mutableStateOf(emptySet<String>()) }
    // Audio progress of the job being verified; only reported when audio verification is on.
    var current by remember { mutableDoubleStateOf(0.0) }
    LaunchedEffect(Unit) {
        for (j in jobs) {
            current = 0.0
            val r =
                try {
                    model.reviewActions.report(j) { current = it }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.warn(e) { "job ${j.id}: verify report failed" }
                    Result.failure(e)
                }
            reports = reports + (j.id to r)
        }
    }
    val loading = reports.size < jobs.size
    val toAccept = BulkAccept.toAccept(jobs, reports, includeAnyway)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Replace ${jobs.size} original(s)?") },
        text = {
            Column(
                Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    "Each original is permanently replaced by its encode. Jobs with verification issues are left out unless you include them.",
                )
                if (loading) {
                    LinearProgressIndicator(
                        progress = { ((reports.size + current) / jobs.size).toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "Verifying ${reports.size} of ${jobs.size}…",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                jobs.forEach { j ->
                    val report = reports[j.id]
                    val problems = report?.let(BulkAccept::problems).orEmpty()
                    val included = j in toAccept
                    Text(
                        "${j.source.machine.label()}: ${j.source.path}",
                        style = MaterialTheme.typography.bodySmall,
                        color =
                            if (included || report == null) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                    )
                    if (report == null) {
                        Text("  verifying…", style = MaterialTheme.typography.labelSmall)
                    }
                    problems.forEach {
                        Text("  ⚠ $it", color = AMBER, style = MaterialTheme.typography.labelSmall)
                    }
                    if (problems.isNotEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                j.id in includeAnyway,
                                { on ->
                                    includeAnyway =
                                        if (on) includeAnyway + j.id else includeAnyway - j.id
                                },
                            )
                            Text("include anyway", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !loading && toAccept.isNotEmpty(),
                onClick = { onConfirm(toAccept) },
            ) {
                Text("Replace ${toAccept.size} original(s)")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private val JobState.label
    get() =
        when (this) {
            JobState.Queued -> "Queued"
            JobState.BlockedLowDisk -> "Low disk"
            JobState.StagingIn -> "Copying in"
            JobState.Staged -> "Downloaded"
            JobState.Encoding -> "Encoding"
            JobState.Encoded -> "Encoded"
            JobState.StagingOut -> "Copying out"
            JobState.AwaitingReview -> "Awaiting review"
            JobState.Accepted -> "Replaced"
            JobState.Rejected -> "Rejected"
            JobState.Failed -> "Failed"
            JobState.Cancelled -> "Cancelled"
            JobState.Interrupted -> "Interrupted"
        }

private val JobState.description
    get() =
        when (this) {
            JobState.Queued -> {
                "Waiting for a free slot on its worker."
            }

            JobState.BlockedLowDisk -> {
                "Waiting for space: the worker needs twice the source file's size free to start."
            }

            JobState.StagingIn -> {
                "Copying the source file to the worker."
            }

            JobState.Staged -> {
                "Source copied to the worker; waiting for a free encode slot."
            }

            JobState.Encoding -> {
                "ffmpeg is encoding on the worker."
            }

            JobState.Encoded -> {
                "Encode finished; waiting for a free transfer slot to copy it back."
            }

            JobState.StagingOut -> {
                "Copying the encoded file back to the source machine."
            }

            JobState.AwaitingReview -> {
                "Done. Review the output, then replace the original with it or reject (deletes the output)."
            }

            JobState.Accepted -> {
                "Original replaced by the encode."
            }

            JobState.Rejected -> {
                "Output deleted and original kept."
            }

            JobState.Failed -> {
                "Stopped on an error. The original is untouched."
            }

            JobState.Cancelled -> {
                "Cancelled. The original is untouched."
            }

            JobState.Interrupted -> {
                "The app closed mid-job. Temporary files are cleaned up; retry to start over."
            }
        }

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StateLabel(state: JobState) {
    TooltipArea(
        tooltip = {
            Surface(shape = MaterialTheme.shapes.small, tonalElevation = 4.dp) {
                Text(
                    state.description,
                    Modifier.padding(8.dp).widthIn(max = 280.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
    ) {
        Text(state.label, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun QueueRow(
    model: AppModel,
    job: Job,
    progress: JobProgress?,
    waitReason: String?,
    autoPick: AutoPick?,
    machines: List<Machine>,
    onLog: () -> Unit,
    selected: Boolean,
    onSelect: (Boolean) -> Unit,
    onReview: () -> Unit,
    /**
     * [zip.sadan.transcode.job.Scheduler.move] deltas past the row above and below within the job's
     * group; null when there is none.
     */
    upDelta: Int?,
    downDelta: Int?,
) {
    val scheduler = model.scheduler
    var moveMenu by remember { mutableStateOf(false) }
    val kept = job.state == JobState.Encoded && job.error != null
    Column(
        Modifier.fillMaxWidth().padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (job.state == JobState.AwaitingReview) Checkbox(selected, onSelect)
            Text(
                job.source.path.substringAfterLast('/'),
                Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                workerText(job, autoPick),
                Modifier
                    .background(
                        MaterialTheme.colorScheme.secondaryContainer,
                        RoundedCornerShape(8.dp),
                    ).padding(horizontal = 8.dp, vertical = 2.dp),
                style = MaterialTheme.typography.labelSmall,
            )
            StateLabel(job.state)
        }
        EncodeTime(job)
        if (job.state.active) {
            val fraction = progress?.fraction
            if (fraction == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(
                    progress = { fraction.toFloat().coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (progress != null) {
                Text(progressText(progress), style = MaterialTheme.typography.bodySmall)
            }
        }
        job.error?.let {
            Text(
                it,
                color = if (kept) AMBER else MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if ((job.state in WAITING || job.state == JobState.BlockedLowDisk) && waitReason != null) {
            Text(
                waitReason,
                color = AMBER,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(0.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            val st = job.state
            if (st in WAITING || st == JobState.BlockedLowDisk || st.active) {
                TextButton(onClick = { scheduler.cancel(job.id) }) { Text("Cancel") }
            }
            if (st == JobState.AwaitingReview) TextButton(onClick = onReview) { Text("Review") }
            // A pending cleanup would remove the partial at the output path a retry shares; the
            // scheduler retries it.
            if (job.cleanupPending) {
                Text(
                    "cleanup pending",
                    Modifier.align(Alignment.CenterVertically).padding(horizontal = 12.dp),
                    color = AMBER,
                    style = MaterialTheme.typography.labelMedium,
                )
            } else if (st in RETRYABLE) {
                TextButton(onClick = { scheduler.retry(job.id) }) { Text("Retry") }
            }
            if (!st.active) TextButton(onClick = { scheduler.remove(job.id) }) { Text("Remove") }
            if (st in REORDERABLE) {
                TextButton(
                    enabled = upDelta != null,
                    onClick = { upDelta?.let { scheduler.move(job.id, it) } },
                ) {
                    Text("↑")
                }
                TextButton(
                    enabled = downDelta != null,
                    onClick = { downDelta?.let { scheduler.move(job.id, it) } },
                ) {
                    Text("↓")
                }
            }
            if ((st in REORDERABLE || st == JobState.Staged) && !job.cleanupPending) {
                val unbound = job.auto && st != JobState.Staged
                Box {
                    TextButton(onClick = { moveMenu = true }) { Text("Move to…") }
                    DropdownMenu(moveMenu, { moveMenu = false }) {
                        if (!unbound) {
                            DropdownMenuItem(
                                text = { Text("Auto") },
                                onClick = {
                                    scheduler.reassign(job.id, null)
                                    moveMenu = false
                                },
                            )
                        }
                        machines
                            .filter { unbound || it != job.worker }
                            .forEach { m ->
                                DropdownMenuItem(
                                    text = { Text(m.label()) },
                                    onClick = {
                                        scheduler.reassign(job.id, m)
                                        moveMenu = false
                                    },
                                )
                            }
                    }
                }
            }
            TextButton(onClick = onLog) { Text("Log") }
        }
    }
}

/** Wall-clock ms, updated every second while composed. */
@Composable
private fun ticking(): Long {
    val now by
        produceState(System.currentTimeMillis()) {
            while (true) {
                delay(1000.milliseconds)
                value = System.currentTimeMillis()
            }
        }
    return now
}

private val clockFormat = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault())

/** "4 jobs · ETA 1:05:12 (14:32)", counting down between scheduler ticks. */
@Composable
private fun QueueEtaText(eta: QueueEta) {
    val now = ticking()
    val parts = mutableListOf(if (eta.jobs == 1) "1 job" else "${eta.jobs} jobs")
    eta.finishSec?.let { sec ->
        val left = (sec - (now - eta.atMs) / 1000.0).coerceAtLeast(0.0)
        val at = clockFormat.format(Instant.ofEpochMilli(now + (left * 1000).toLong()))
        parts += "ETA ${formatDuration(left)} ($at)"
    }
    if (eta.unestimated > 0) parts += "${eta.unestimated} not estimated"
    Text(
        parts.joinToString(" · "),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** Time since the encode started, live while it runs, then how long it took. */
@Composable
private fun EncodeTime(job: Job) {
    val started = job.encodeStartedAt ?: return
    val text =
        when (job.state) {
            JobState.Encoding -> {
                "Elapsed ${formatDuration((ticking() - started) / 1000.0)}"
            }

            JobState.Encoded,
            JobState.StagingOut,
            JobState.AwaitingReview,
            JobState.Accepted,
            JobState.Rejected,
            -> {
                val ended = job.encodeEndedAt ?: return
                "Encoded in ${formatDuration((ended - started) / 1000.0)}"
            }

            else -> {
                return
            }
        }
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** The worker chip: "Auto → box" while an Auto job waits to be placed, "box (auto)" once placed. */
private fun workerText(
    job: Job,
    pick: AutoPick?,
): String {
    job.pendingWorker?.let {
        return "${job.worker.label()} → ${if (job.auto) "Auto" else it.label()}"
    }
    val unbound = job.auto && (job.state == JobState.Queued || job.state == JobState.BlockedLowDisk)
    return when {
        unbound && pick != null -> "Auto → ${pick.machine.label()}"
        unbound -> "Auto"
        job.auto -> "${job.worker.label()} (auto)"
        else -> job.worker.label()
    }
}

private fun progressText(p: JobProgress): String {
    if (p.reconnecting) return "reconnecting…"
    val parts = mutableListOf<String>()
    p.fraction?.let { parts += String.format(Locale.ROOT, "%.1f%%", it * 100) }
    p.fps?.let { parts += String.format(Locale.ROOT, "%.0f fps", it) }
    p.speed?.let { parts += String.format(Locale.ROOT, "%.2fx", it) }
    p.etaSeconds?.let { parts += "ETA %d:%02d".format(it / 60, it % 60) }
    return parts.joinToString("  ")
}
