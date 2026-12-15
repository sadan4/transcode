package zip.sadan.transcode.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import zip.sadan.transcode.fs.FileEntry
import zip.sadan.transcode.probe.ProbeFormat
import zip.sadan.transcode.probe.ProbeResult
import zip.sadan.transcode.probe.ProbeStream

/** What the info panel shows for the focused browser entry. */
sealed interface ProbeState {
    data object Idle : ProbeState

    data class Loading(
        val name: String,
    ) : ProbeState

    data class Failed(
        val name: String,
        val message: String,
    ) : ProbeState

    data class Loaded(
        val result: ProbeResult,
        /** The browser entry [result] was probed from. */
        val entry: FileEntry,
    ) : ProbeState
}

@Composable
fun InfoPanel(
    state: ProbeState,
    modifier: Modifier = Modifier,
    /** Gets the audio tracks (`a:N`) to drop; null hides the Remove tracks button. */
    onRemoveAudio: ((List<Int>) -> Unit)? = null,
) {
    // Lives here, not in Loaded, so the chosen view survives moving between files.
    var raw by remember { mutableStateOf(false) }
    Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        when (state) {
            ProbeState.Idle -> {
                Placeholder(
                    "No file selected",
                    "Click a video file to see its container, streams and languages.",
                )
            }

            is ProbeState.Loading -> {
                Header(state.name, "Running ffprobe…")
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }

            is ProbeState.Failed -> {
                Header(state.name, null)
                Text(
                    "ffprobe could not read this file",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.error,
                )
                SelectionContainer {
                    Text(
                        state.message,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }

            is ProbeState.Loaded -> {
                Loaded(state.result, raw, { raw = it }, onRemoveAudio, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun ColumnScope.Placeholder(
    title: String,
    body: String,
) {
    Text(title, style = MaterialTheme.typography.titleMedium)
    Text(
        body,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun Header(
    name: String,
    subtitle: String?,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            name,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (subtitle != null) {
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ColumnScope.Loaded(
    probe: ProbeResult,
    raw: Boolean,
    onRaw: (Boolean) -> Unit,
    onRemoveAudio: ((List<Int>) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val name = probe.format.filename?.substringAfterLast('/') ?: "Unnamed file"
    Header(name, ProbeDetails.streamCounts(probe.streams))
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        SegmentedButton(
            selected = !raw,
            onClick = { onRaw(false) },
            shape = SegmentedButtonDefaults.itemShape(0, 2),
        ) {
            Text("Details")
        }
        SegmentedButton(
            selected = raw,
            onClick = { onRaw(true) },
            shape = SegmentedButtonDefaults.itemShape(1, 2),
        ) {
            Text("Raw JSON")
        }
    }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        SelectionContainer {
            if (raw) {
                Text(probe.rawJson, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            } else {
                Details(probe, onRemoveAudio)
            }
        }
    }
}

@Composable
private fun Details(
    probe: ProbeResult,
    onRemoveAudio: ((List<Int>) -> Unit)?,
) {
    // Reset per file: picked indexes only mean something for the file they were picked in.
    var removing by remember(probe) { mutableStateOf(false) }
    var picked by remember(probe) { mutableStateOf(emptySet<Int>()) }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Section("File") {
            Card { FieldList(ProbeDetails.overview(probe)) }
        }
        probe.streams
            .groupBy(ProbeDetails::kindOf)
            .entries
            .sortedBy { it.key.ordinal }
            .forEach { [kind, streams] ->
                if (kind != ProbeDetails.Kind.Audio || onRemoveAudio == null) {
                    Section(kind.heading) {
                        streams.forEach { StreamCard(it, probe.format) }
                    }
                    return@forEach
                }
                Section(
                    kind.heading,
                    action = {
                        if (!removing) {
                            DisableSelection {
                                TextButton(onClick = { removing = true }) { Text("Remove tracks…") }
                            }
                        }
                    },
                ) {
                    // Audio streams keep probe order, so a stream's position here is its a:N.
                    streams.forEachIndexed { i, s ->
                        if (removing) {
                            StreamCard(s, probe.format, i in picked) {
                                picked = if (it) picked + i else picked - i
                            }
                        } else {
                            StreamCard(s, probe.format)
                        }
                    }
                    if (removing) {
                        RemoveBar(
                            picked.size,
                            all = picked.size == streams.size,
                            onRemove = {
                                onRemoveAudio(picked.sorted())
                                removing = false
                                picked = emptySet()
                            },
                            onCancel = {
                                removing = false
                                picked = emptySet()
                            },
                        )
                    }
                }
            }
    }
}

@Composable
private fun Section(
    title: String,
    /** Trailing header content; the header keeps a button's height while it is shown or not. */
    action: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            if (action != null) Modifier.heightIn(min = 48.dp) else Modifier,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                title,
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            action?.invoke()
        }
        content()
    }
}

@Composable
private fun RemoveBar(
    count: Int,
    all: Boolean,
    onRemove: () -> Unit,
    onCancel: () -> Unit,
) {
    DisableSelection {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (all) {
                Text(
                    "The output will have no audio.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onRemove, enabled = count > 0) {
                    Text(if (count == 1) "Remove 1 track" else "Remove $count tracks")
                }
                TextButton(onClick = onCancel) { Text("Cancel") }
            }
        }
    }
}

@Composable
private fun Card(content: @Composable () -> Unit) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            content()
        }
    }
}

@Composable
private fun StreamCard(
    s: ProbeStream,
    file: ProbeFormat,
    checked: Boolean? = null,
    onCheck: (Boolean) -> Unit = {},
) {
    Card {
        Row(
            verticalAlignment = if (checked == null) Alignment.Top else Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (checked != null) {
                DisableSelection { Checkbox(checked, onCheck, Modifier.size(24.dp)) }
            }
            Text(
                ProbeDetails.headline(s),
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                "#${s.index}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        val flags = ProbeDetails.flags(s)
        if (flags.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                flags.forEach { Flag(it) }
            }
        }
        FieldList(ProbeDetails.fields(s, file))
    }
}

@Composable
private fun Flag(label: String) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Text(
            label,
            Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }
}

@Composable
private fun FieldList(fields: List<Field>) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        fields.forEach { f ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    f.label,
                    Modifier.width(84.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(f.value, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
