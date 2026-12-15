package zip.sadan.transcode.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import zip.sadan.transcode.AppModel
import zip.sadan.transcode.job.Job
import zip.sadan.transcode.job.JobState
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.probe.ProbeResult
import zip.sadan.transcode.review.AudioTimeline
import zip.sadan.transcode.review.ReviewActions
import zip.sadan.transcode.review.VerifyReport
import java.util.Locale
import kotlinx.coroutines.Job as CoroutineJob

private val logger = KotlinLogging.logger {}

private val WARNING = Color(0xFFFFB300)

private sealed interface AudioState {
    data object Idle : AudioState

    data class Running(
        val progress: Double?,
    ) : AudioState

    data class Done(
        val timeline: AudioTimeline,
    ) : AudioState

    data class Failed(
        val message: String,
    ) : AudioState
}

private class ReviewData(
    val input: ProbeResult?,
    val output: ProbeResult?,
    val report: Result<VerifyReport>,
)

@Composable
fun ReviewPanel(
    model: AppModel,
    job: Job,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var data by remember(job.id) { mutableStateOf<ReviewData?>(null) }
    var error by remember(job.id) { mutableStateOf<String?>(null) }
    var busy by remember(job.id) { mutableStateOf(false) }
    var downloading by remember(job.id) { mutableStateOf<Double?>(null) }
    var downloadActive by remember(job.id) { mutableStateOf(false) }
    var confirmReject by remember(job.id) { mutableStateOf(false) }
    var confirmReplace by remember(job.id) { mutableStateOf(false) }
    var audio by remember(job.id) { mutableStateOf<AudioState>(AudioState.Idle) }
    var audioJob by remember(job.id) { mutableStateOf<CoroutineJob?>(null) }

    /** Runs [block], showing any failure inline. */
    fun act(
        durable: Boolean = false,
        block: suspend () -> Unit,
    ) {
        error = null
        val run: (suspend () -> Unit) -> Unit =
            if (durable) model::launch else { b -> scope.launch { b() } }
        run {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn(e) { "job ${job.id}: review action failed" }
                error = e.message ?: e.toString()
            }
        }
    }

    fun decide(block: suspend () -> Result<Job>) {
        busy = true
        act(durable = true) {
            try {
                val r = block()
                r.exceptionOrNull()?.let { error = it.message ?: it.toString() }
                if (r.isSuccess) onClose()
            } finally {
                busy = false
            }
        }
    }

    fun analyseAudio() {
        audio = AudioState.Running(null)
        audioJob =
            scope.launch {
                val r =
                    model.reviewActions.audioTimeline(job) { p ->
                        if (audio is AudioState.Running) audio = AudioState.Running(p)
                    }
                audio =
                    r.fold(
                        { AudioState.Done(it) },
                        { AudioState.Failed(it.message ?: it.toString()) },
                    )
            }
    }

    LaunchedEffect(job.id) {
        // With audio verification on, the levels are measured in view (with progress and the
        // timeline) rather than holding up the probe report.
        if (model.settings.settings.value.verifyAudio) analyseAudio()
        val input = model.ffprobe.probe(job.source).getOrNull()
        val output = model.ffprobe.probe(job.output).getOrNull()
        data = ReviewData(input, output, model.reviewActions.report(job, includeAudio = false))
    }

    ReviewDialog(
        modifier = modifier,
        wide = audio !is AudioState.Idle,
        onDismissRequest = { if (!busy) onClose() },
        title = { Text("Review: ${job.output.path.substringAfterLast('/')}") },
        text = {
            Column(
                Modifier
                    .widthIn(min = 560.dp)
                    .heightIn(max = if (audio is AudioState.Idle) 520.dp else 720.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val d = data
                if (d == null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Side(
                            "Original (${job.source.machine.label()})",
                            d.input,
                            d.report.getOrNull()?.inputSize,
                            Modifier.weight(1f),
                        )
                        Side(
                            "Output (${job.output.machine.label()})",
                            d.output,
                            d.report.getOrNull()?.outputSize,
                            Modifier.weight(1f),
                        )
                    }
                    d.report.getOrNull()?.let { r ->
                        Text(
                            String.format(Locale.ROOT, "Saved %.1f%%", r.savedPercent),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        if (r.issues.isEmpty()) {
                            // The audio verdict is the timeline's, below.
                            Text(
                                if (audio is AudioState.Idle) "No issues found" else "Duration, streams and size match",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        r.issues.forEach {
                            Text(
                                "⚠ ${it.message}",
                                color = WARNING,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    d.report.exceptionOrNull()?.let {
                        Text(it.message ?: it.toString(), color = MaterialTheme.colorScheme.error)
                    }
                }
                if (downloadActive) {
                    val p = downloading
                    if (p == null) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(
                            progress = { p.toFloat().coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                when (val a = audio) {
                    AudioState.Idle -> {}

                    is AudioState.Running -> {
                        Text("Measuring audio levels…", style = MaterialTheme.typography.bodySmall)
                        val p = a.progress
                        if (p == null) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        } else {
                            LinearProgressIndicator(
                                progress = { p.toFloat().coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    is AudioState.Done -> {
                        AudioTimeline(a.timeline, Modifier.fillMaxWidth())
                    }

                    is AudioState.Failed -> {
                        Text(
                            a.message,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                error?.let {
                    Text(
                        it,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                FlowRow {
                    TextButton(onClick = { act { model.player.playOutput(job) } }) {
                        Text("Play output")
                    }
                    TextButton(onClick = { act { model.player.playOriginal(job) } }) {
                        Text("Play original")
                    }
                    if (job.output.machine is Machine.Remote && job.reviewCopy == null) {
                        TextButton(
                            enabled = !downloadActive,
                            onClick = {
                                downloading = null
                                downloadActive = true
                                act {
                                    try {
                                        model.player.downloadAndPlay(job.id, job.output) {
                                            downloading = it
                                        }
                                    } finally {
                                        downloadActive = false
                                    }
                                }
                            },
                        ) {
                            Text("Download & play output")
                        }
                    }
                    when (audio) {
                        is AudioState.Running -> {
                            TextButton(onClick = {
                                audioJob?.cancel()
                                audio = AudioState.Idle
                            }) { Text("Cancel audio timeline") }
                        }

                        is AudioState.Done -> {}

                        else -> {
                            TextButton(onClick = ::analyseAudio) { Text("Audio timeline") }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row {
                TextButton(enabled = !busy, onClick = { confirmReject = true }) {
                    Text("Reject", color = MaterialTheme.colorScheme.error)
                }
                TextButton(
                    enabled =
                        !busy &&
                            job.state == JobState.AwaitingReview &&
                            job.source.machine == job.output.machine,
                    onClick = { confirmReplace = true },
                ) {
                    Text("Replace original")
                }
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onClose) { Text("Close") } },
    )
    if (confirmReject) {
        AlertDialog(
            onDismissRequest = { confirmReject = false },
            title = { Text("Reject this encode?") },
            text = {
                Text(
                    "Delete the encoded output ${job.output.machine.label()}: ${job.output.path}? The original is kept.",
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        confirmReject = false
                        decide { model.reviewActions.reject(job) }
                    },
                ) {
                    Text("Delete output", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmReject = false }) { Text("Cancel") } },
        )
    }
    if (confirmReplace) {
        val target = ReviewActions.replaceTarget(job)
        AlertDialog(
            onDismissRequest = { confirmReplace = false },
            title = { Text("Replace the original?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "The original is permanently deleted and the encoded output takes its place.",
                    )
                    Text(
                        "Delete ${job.source.machine.label()}: ${job.source.path}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        "Move ${job.output.path}\nto ${target.path}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        confirmReplace = false
                        decide { model.reviewActions.replace(job) }
                    },
                ) {
                    Text("Replace original", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmReplace = false }) { Text("Cancel") } },
        )
    }
}

/**
 * [AlertDialog]'s look without its 560 dp width cap, so the audio timeline can use the window's
 * width when [wide].
 */
@Composable
private fun ReviewDialog(
    wide: Boolean,
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    Dialog(onDismissRequest, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier =
                modifier
                    .padding(24.dp)
                    .widthIn(min = 280.dp, max = if (wide) 1100.dp else 560.dp + 48.dp),
            shape = AlertDialogDefaults.shape,
            color = AlertDialogDefaults.containerColor,
            tonalElevation = AlertDialogDefaults.TonalElevation,
        ) {
            Column(Modifier.padding(24.dp)) {
                ProvideTextStyle(MaterialTheme.typography.headlineSmall) {
                    Box(Modifier.padding(bottom = 16.dp)) { title() }
                }
                ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                    Box(Modifier.weight(1f, fill = false).padding(bottom = 24.dp)) { text() }
                }
                Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    dismissButton()
                    confirmButton()
                }
            }
        }
    }
}

@Composable
private fun Side(
    title: String,
    probe: ProbeResult?,
    size: Long?,
    modifier: Modifier = Modifier,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        if (probe == null) {
            Text("probe failed", color = WARNING, style = MaterialTheme.typography.bodySmall)
            return
        }
        Text(
            "Size: ${(size ?: probe.format.sizeBytes)?.takeIf { it > 0 }?.let(::formatBytes) ?: "unknown"}",
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            "Duration: ${probe.format.durationSec
                ?.takeIf { it.isFinite() }
                ?.let(::formatDuration) ?: "unknown"}",
            style = MaterialTheme.typography.bodySmall,
        )
        probe.streams.forEach { Text(it.summary(), style = MaterialTheme.typography.bodySmall) }
    }
}
