package zip.sadan.transcode.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import zip.sadan.transcode.AppModel
import zip.sadan.transcode.Preset
import zip.sadan.transcode.fixup.FixupPlan
import zip.sadan.transcode.fs.FileEntry
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.MachineStatus
import zip.sadan.transcode.probe.ProbeResult

internal fun Machine.label() =
    when (this) {
        Machine.Local -> "Local"
        is Machine.Remote -> alias
    }

@Composable
fun App(
    model: AppModel,
    modifier: Modifier = Modifier,
) {
    Surface(modifier.fillMaxSize()) {
        val machines by model.machineService.machines.collectAsState()
        val statuses by model.machineService.status.collectAsState()
        var selectedId by remember {
            mutableStateOf((model.settings.settings.value.startupMachine ?: Machine.Local).id)
        }
        val selected =
            machines.firstOrNull { it.id == selectedId } ?: machines.firstOrNull() ?: return@Surface

        fun needsConnect(m: Machine) = statuses[m.id].let { it == null || it is MachineStatus.Offline }
        LaunchedEffect(selected.id) {
            if (needsConnect(selected)) model.machineService.connect(selected)
        }

        val runningCount by model.scheduler.runningCount.collectAsState()
        var showQueue by remember { mutableStateOf(false) }
        var showSettings by remember { mutableStateOf(false) }
        var form by remember { mutableStateOf<TranscodeForm?>(null) }
        val openForm = { state: BrowserState ->
            val root = state.selectionRoot.value
            val files = state.selectedEntries()
            if (root != null && files.isNotEmpty()) {
                form =
                    TranscodeForm(
                        state.machine,
                        files,
                        model.settings.settings.value.presets
                            .ifEmpty { listOf(Preset.DEFAULT) },
                        preferredWorker = model.settings.settings.value.defaultWorker,
                        preferAuto = model.settings.settings.value.defaultAuto,
                    )
            }
        }

        val openRemoveAudio = { state: BrowserState, entry: FileEntry, probe: ProbeResult, picked: List<Int> ->
            form =
                TranscodeForm(
                    state.machine,
                    listOf(entry),
                    listOf(Preset.removeAudio(ProbeDetails.removeAudioName(probe, picked), picked)),
                    // A stream copy is cheap: run it where the file is rather than copying it around.
                    preferredWorker = state.machine,
                    removedAudio = picked,
                )
        }

        var fixupRequest by remember { mutableStateOf<Pair<BrowserState, FileEntry>?>(null) }
        val openFixup = { state: BrowserState, entry: FileEntry -> fixupRequest = state to entry }

        if (showSettings) {
            SettingsScreen(model, onClose = { showSettings = false })
            return@Surface
        }

        Column(Modifier.fillMaxSize()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                PrimaryScrollableTabRow(
                    modifier = Modifier.weight(1f),
                    selectedTabIndex = machines.indexOf(selected).coerceAtLeast(0),
                ) {
                    machines.forEach { m ->
                        Tab(
                            selected = m == selected,
                            onClick = {
                                selectedId = m.id
                                if (m != selected && needsConnect(m)) {
                                    model.machineService.connect(m)
                                }
                            },
                        ) {
                            Row(
                                Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                StatusDot(statuses[m.id])
                                Text(m.label())
                            }
                        }
                    }
                }
                Button(
                    onClick = { showQueue = !showQueue },
                    modifier = Modifier.padding(horizontal = 8.dp),
                ) {
                    Text("Queue ($runningCount running)")
                }
                TextButton(onClick = { showSettings = true }) { Text("⚙") }
            }
            BoxWithConstraints(Modifier.fillMaxSize()) {
                // A fixed-width queue would leave the browser almost no room in a small window.
                val queueWidth = (maxWidth * 0.4f).coerceIn(260.dp, 480.dp)
                Row(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        MachineTab(
                            model,
                            selected,
                            statuses[selected.id],
                            openForm,
                            openRemoveAudio,
                            openFixup,
                        )
                    }
                    if (showQueue) {
                        VerticalDivider()
                        QueueScreen(model, Modifier.width(queueWidth))
                    }
                }
            }
        }
        form?.let { TranscodeDialog(model, it, onDismiss = { form = null }) }
        fixupRequest?.let { [state, entry] -> FixupHost(model, state, entry) { fixupRequest = null } }
    }
}

/** Lists what a size-metadata fixup of [entry] would touch, confirms, and starts it. */
@Composable
private fun FixupHost(
    model: AppModel,
    state: BrowserState,
    entry: FileEntry,
    onClose: () -> Unit,
) {
    var plan by remember(entry) { mutableStateOf<FixupPlan?>(null) }
    var listingError by remember(entry) { mutableStateOf<String?>(null) }
    LaunchedEffect(entry) {
        try {
            val files = if (entry.isDir) state.videosUnder(entry.path) else listOf(entry)
            plan = FixupPlan.of(files, model.inUsePaths(state.machine))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            listingError = "Cannot list ${entry.name}: ${e.message ?: e}"
        }
    }
    val statuses by model.machineService.status.collectAsState()
    val running =
        model.fixups
            .collectAsState()
            .value[state.machine.id]
            ?.progress
            ?.collectAsState()
            ?.value
            ?.finished == false
    val unavailable =
        statuses.let { model.fixupUnavailable(state.machine) }
            ?: "a fixup is already running".takeIf { running }
    FixupDialog(
        state.machine.label(),
        plan,
        listingError,
        unavailable,
        onFix = {
            plan?.let { p -> model.startFixup(state.machine, p.toFix) { state.refresh() } }
            onClose()
        },
        onDismiss = onClose,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StatusDot(status: MachineStatus?) {
    val color =
        when (status) {
            null,
            MachineStatus.Unknown,
            -> Color.Gray

            MachineStatus.Connecting -> Color(0xFFFFB300)

            is MachineStatus.Online -> Color(0xFF43A047)

            is MachineStatus.Offline -> Color(0xFFE53935)
        }
    val dot = @Composable { Box(Modifier.size(10.dp).background(color, CircleShape)) }
    if (status is MachineStatus.Offline) {
        TooltipArea(
            tooltip = {
                Surface(shape = MaterialTheme.shapes.small, tonalElevation = 4.dp) {
                    Text(
                        status.error,
                        Modifier.padding(8.dp),
                    )
                }
            },
        ) {
            dot()
        }
    } else {
        dot()
    }
}

@Composable
private fun MachineTab(
    model: AppModel,
    machine: Machine,
    status: MachineStatus?,
    onTranscode: (BrowserState) -> Unit,
    onRemoveAudio: (BrowserState, FileEntry, ProbeResult, List<Int>) -> Unit,
    onFixMetadata: (BrowserState, FileEntry) -> Unit,
) {
    val fixups by model.fixups.collectAsState()
    when {
        machine == Machine.Local -> {
            BrowserScreen(
                model.browser(machine),
                model.ffprobe,
                onTranscode = onTranscode,
                onRemoveAudio = onRemoveAudio,
                onFixMetadata = onFixMetadata,
                fixup = fixups[machine.id],
                onDismissFixup = { model.dismissFixup(machine) },
            )
        }

        status is MachineStatus.Online -> {
            BrowserScreen(
                model.browser(machine),
                model.ffprobe,
                onTranscode = onTranscode,
                onRemoveAudio = onRemoveAudio,
                onFixMetadata = onFixMetadata,
                fixup = fixups[machine.id],
                onDismissFixup = { model.dismissFixup(machine) },
            )
        }

        status is MachineStatus.Offline -> {
            Column(
                Modifier.fillMaxSize().padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("${machine.label()} is offline", style = MaterialTheme.typography.titleMedium)
                Text(status.error, color = MaterialTheme.colorScheme.error)
                Button(onClick = { model.machineService.connect(machine) }) { Text("Retry") }
            }
        }

        else -> {
            Text("Connecting to ${machine.label()}…", Modifier.padding(24.dp))
        }
    }
}
