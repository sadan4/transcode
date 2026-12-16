package zip.sadan.transcode.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import zip.sadan.transcode.fixup.FixupPlan
import zip.sadan.transcode.fixup.StatsFixup
import zip.sadan.transcode.fs.PosixPath

private fun files(n: Int) = if (n == 1) "1 file" else "$n files"

/**
 * Confirms a size-metadata fixup. [plan] is null while the files are still being listed;
 * [unavailable] is why it can't run on [machineLabel] now.
 */
@Composable
fun FixupDialog(
    machineLabel: String,
    plan: FixupPlan?,
    listingError: String?,
    unavailable: String?,
    onFix: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Fix size metadata") },
        text = {
            Column(Modifier.width(520.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    listingError != null -> {
                        Text(listingError, color = MaterialTheme.colorScheme.error)
                    }

                    plan == null -> {
                        Text("Finding videos…")
                    }

                    plan.toFix.isEmpty() -> {
                        Text("Nothing to fix: no .mkv files.")
                    }

                    else -> {
                        val n = plan.toFix.size
                        Text(
                            "Fix size metadata in $n .mkv ${if (n == 1) "file" else "files"} on $machineLabel? " +
                                "They are edited in place with mkvpropedit.",
                        )
                    }
                }
                if (plan != null) {
                    if (plan.notMkv > 0) {
                        Text(
                            "${files(plan.notMkv)} skipped: not .mkv",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (plan.inUse.isNotEmpty()) {
                        Text(
                            "${files(plan.inUse.size)} skipped: queued or encoding",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Column(Modifier.heightIn(max = 120.dp).verticalScroll(rememberScrollState())) {
                            plan.inUse.forEach {
                                Text(it.name, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                if (unavailable != null) {
                    Text("$machineLabel: $unavailable", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onFix,
                enabled = unavailable == null && plan != null && plan.toFix.isNotEmpty(),
            ) { Text("Fix") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Progress of [fixup] while it runs, then its summary until [onDismiss]. */
@Composable
fun FixupBar(
    fixup: StatsFixup,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val p by fixup.progress.collectAsState()
    var showDetails by remember(fixup) { mutableStateOf(false) }
    Row(
        modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val text =
            if (!p.finished) {
                "Fixing metadata ${p.done}/${p.total}…" + (p.current?.let { " ${PosixPath.name(it)}" } ?: "")
            } else {
                "Fixed ${p.done - p.failures.size - p.skipped.size} of ${p.total}" +
                    (if (p.failures.isNotEmpty()) ", ${p.failures.size} failed" else "") +
                    (if (p.skipped.isNotEmpty()) ", ${p.skipped.size} skipped (queued meanwhile)" else "") +
                    (if (p.cancelled) " (cancelled)" else "")
            }
        Text(text, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (!p.finished) {
            TextButton(onClick = fixup::cancel) { Text("Cancel") }
        } else {
            if (p.failures.isNotEmpty()) TextButton(onClick = { showDetails = true }) { Text("Details") }
            TextButton(onClick = onDismiss) { Text("✕") }
        }
    }
    if (showDetails) {
        AlertDialog(
            onDismissRequest = { showDetails = false },
            title = { Text("Size metadata failures") },
            text = {
                Column(
                    Modifier.width(560.dp).heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    p.failures.forEach { Text("${PosixPath.name(it.path)}: ${it.reason}") }
                }
            },
            confirmButton = { TextButton(onClick = { showDetails = false }) { Text("Close") } },
        )
    }
}
