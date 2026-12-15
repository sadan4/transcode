package zip.sadan.transcode.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import zip.sadan.transcode.AppModel
import zip.sadan.transcode.Preset
import zip.sadan.transcode.job.QueueGroup
import zip.sadan.transcode.job.perf.Estimator
import zip.sadan.transcode.job.perf.PerfData
import zip.sadan.transcode.machine.Capabilities
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.MachineStatus
import zip.sadan.transcode.machine.RemoteOs
import zip.sadan.transcode.preset.PresetBuilder
import zip.sadan.transcode.store.MachineSettings
import zip.sadan.transcode.store.OsOverride
import zip.sadan.transcode.tray.TrayBackend
import zip.sadan.transcode.tray.rememberTrayBackend

@Composable
fun SettingsScreen(
    model: AppModel,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val focus = LocalFocusManager.current
    Column(modifier.fillMaxSize()) {
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TextButton(
                onClick = {
                    focus.clearFocus()
                    onClose()
                },
            ) {
                Text("← Back")
            }
            Text("Settings", style = MaterialTheme.typography.titleLarge)
        }
        HorizontalDivider()
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            MachinesSection(model)
            HorizontalDivider()
            PresetsSection(model)
            HorizontalDivider()
            GeneralSection(model)
        }
    }
}

/** Text field that writes back on focus loss or Enter, not on every keystroke. */
@Composable
internal fun CommitField(
    value: String,
    label: String,
    onCommit: (String) -> Unit,
    modifier: Modifier = Modifier,
    error: (String) -> String? = { null },
) {
    var text by remember(value) { mutableStateOf(value) }
    var focused by remember { mutableStateOf(false) }
    val message = error(text)

    fun commit() {
        val t = text.trim()
        if (t != value && message == null) onCommit(t)
    }
    val pendingCommit by rememberUpdatedState(::commit)
    DisposableEffect(Unit) { onDispose { pendingCommit() } }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { Text(label) },
        singleLine = true,
        isError = message != null,
        supportingText = message?.let { { Text(it, color = MaterialTheme.colorScheme.error) } },
        modifier =
            modifier
                .onFocusChanged {
                    if (focused && !it.isFocused) commit()
                    focused = it.isFocused
                }.onPreviewKeyEvent {
                    if (
                        it.type == KeyEventType.KeyDown &&
                        (it.key == Key.Enter || it.key == Key.NumPadEnter)
                    ) {
                        commit()
                        true
                    } else {
                        false
                    }
                },
    )
}

@Composable
private fun SectionTitle(text: String) = Text(text, style = MaterialTheme.typography.titleMedium)

@Composable
private fun ColumnScope.MachinesSection(model: AppModel) {
    val focus = LocalFocusManager.current
    val machines by model.machineService.allMachines.collectAsState()
    val settings by model.settings.settings.collectAsState()
    val statuses by model.machineService.status.collectAsState()
    val perf by model.perfStats.data.collectAsState()
    var newHost by remember { mutableStateOf("") }

    SectionTitle("Machines")
    machines.forEach { m ->
        key(m.id) {
            val ms = settings.machineSettings(m)
            // Set by "Remove": the fields' blur/dispose commits must not re-add settings for (or
            // connect) the host.
            val removed = remember { mutableStateOf(false) }

            fun edit(
                recheck: Boolean = false,
                transform: (MachineSettings) -> MachineSettings,
            ) {
                if (removed.value) return
                model.settings.update { s ->
                    val next = transform(s.machineSettings(m))
                    s.copy(
                        machines =
                            if (s.machines.any { it.machine == m }) {
                                s.machines.map { if (it.machine == m) next else it }
                            } else {
                                s.machines + next
                            },
                    )
                }
                if (recheck) model.machineService.connect(m)
            }
            Surface(tonalElevation = 2.dp, shape = MaterialTheme.shapes.medium) {
                Column(
                    Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            m.label(),
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.width(160.dp),
                        )
                        Switch(
                            checked = ms.enabled,
                            onCheckedChange = { c -> edit { it.copy(enabled = c) } },
                        )
                        Text("Max concurrent")
                        OutlinedButton(
                            onClick = {
                                focus.clearFocus()
                                edit {
                                    it.copy(maxConcurrent = (it.maxConcurrent - 1).coerceIn(1, 16))
                                }
                            },
                            enabled = ms.maxConcurrent > 1,
                        ) {
                            Text("−")
                        }
                        Text(ms.maxConcurrent.toString())
                        OutlinedButton(
                            onClick = {
                                focus.clearFocus()
                                edit {
                                    it.copy(maxConcurrent = (it.maxConcurrent + 1).coerceIn(1, 16))
                                }
                            },
                            enabled = ms.maxConcurrent < 16,
                        ) {
                            Text("+")
                        }
                        val cpus = (statuses[m.id] as? MachineStatus.Online)?.caps?.cpus
                        OutlinedButton(
                            onClick = {
                                focus.clearFocus()
                                edit { it.copy(maxConcurrent = cpus!!) }
                            },
                            enabled = cpus != null && ms.maxConcurrent != cpus,
                        ) {
                            Text("nproc")
                        }
                        if (m is Machine.Remote && m.alias in settings.manualHosts) {
                            TextButton(
                                onClick = {
                                    removed.value = true
                                    focus.clearFocus()
                                    model.settings.update { s ->
                                        s.copy(
                                            manualHosts = s.manualHosts - m.alias,
                                            defaultWorker = s.defaultWorker.takeIf { it != m },
                                            startupMachine = s.startupMachine.takeIf { it != m },
                                        )
                                    }
                                },
                            ) {
                                Text("✕ Remove")
                            }
                        }
                    }
                    // Own row: the first one is already full at the default window width.
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Spacer(Modifier.width(160.dp))
                        Text("Max transfers")
                        OutlinedButton(
                            onClick = {
                                focus.clearFocus()
                                edit {
                                    it.copy(maxTransfers = (it.maxTransfers - 1).coerceIn(1, 16))
                                }
                            },
                            enabled = ms.maxTransfers > 1,
                        ) {
                            Text("−")
                        }
                        Text(ms.maxTransfers.toString())
                        OutlinedButton(
                            onClick = {
                                focus.clearFocus()
                                edit {
                                    it.copy(maxTransfers = (it.maxTransfers + 1).coerceIn(1, 16))
                                }
                            },
                            enabled = ms.maxTransfers < 16,
                        ) {
                            Text("+")
                        }
                        Text(
                            "copies to or from this machine at once",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Spacer(Modifier.width(160.dp))
                        Switch(
                            checked = ms.autoPool,
                            onCheckedChange = { c -> edit { it.copy(autoPool = c) } },
                        )
                        Text("Use for Auto")
                        Text(
                            learnedText(m, perf),
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (
                            perf.encode.any { it.machine == m.id } ||
                            perf.links.any { it.from == m.id || it.to == m.id }
                        ) {
                            TextButton(onClick = { model.perfStats.reset(m) }) {
                                Text("Forget speeds")
                            }
                        }
                    }
                    if (m is Machine.Remote) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text("System", Modifier.width(160.dp))
                            val choices =
                                listOf(
                                    OsOverride.Auto to "Detect",
                                    OsOverride.Posix to "Linux / macOS",
                                    OsOverride.Windows to "Windows",
                                )
                            SingleChoiceSegmentedButtonRow(Modifier.width(420.dp)) {
                                choices.forEachIndexed { i, [os, label] ->
                                    SegmentedButton(
                                        selected = ms.os == os,
                                        onClick = {
                                            if (ms.os != os) {
                                                edit(recheck = true) { it.copy(os = os) }
                                            }
                                        },
                                        shape = SegmentedButtonDefaults.itemShape(i, choices.size),
                                    ) {
                                        Text(label, maxLines = 1, softWrap = false)
                                    }
                                }
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CommitField(
                            ms.tempDir,
                            "Temp dir",
                            modifier = Modifier.weight(1f),
                            error = { if (it.isBlank()) "required" else null },
                            onCommit = { v ->
                                edit { it.copy(tempDir = v) }
                            },
                        )
                        CommitField(
                            ms.ffmpeg,
                            "ffmpeg",
                            modifier = Modifier.weight(1f),
                            error = { if (it.isBlank()) "required" else null },
                            onCommit = { v ->
                                edit(recheck = true) { it.copy(ffmpeg = v) }
                            },
                        )
                        CommitField(
                            ms.ffprobe,
                            "ffprobe",
                            modifier = Modifier.weight(1f),
                            error = { if (it.isBlank()) "required" else null },
                            onCommit = { v ->
                                edit(recheck = true) { it.copy(ffprobe = v) }
                            },
                        )
                    }
                    CapabilityRow(m, statuses[m.id]) { model.machineService.connect(m) }
                }
            }
        }
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            newHost,
            { newHost = it },
            label = { Text("Add host (ssh alias)") },
            singleLine = true,
            modifier = Modifier.width(320.dp),
        )
        Button(
            enabled = newHost.isNotBlank(),
            onClick = {
                val alias = newHost.trim()
                model.settings.update { s ->
                    if (alias in s.manualHosts) s else s.copy(manualHosts = s.manualHosts + alias)
                }
                newHost = ""
            },
        ) {
            Text("Add host")
        }
    }
    val disabled = { m: Machine -> if (settings.machineSettings(m).enabled) null else "disabled" }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // (auto, machine): (true, null) = Auto, (false, null) = the source machine.
        val workerText = { c: Pair<Boolean, Machine?> ->
            if (c.first) "Auto" else c.second?.label() ?: "Source machine"
        }
        Picker(
            "Default worker",
            workerText(settings.defaultAuto to settings.defaultWorker),
            listOf<Pair<Boolean, Machine?>>(true to null, false to null) +
                machines.map { false to it },
            workerText,
            { it.second?.let(disabled) },
        ) { [auto, m] ->
            model.settings.update { it.copy(defaultAuto = auto, defaultWorker = m) }
        }
        Picker(
            "Startup tab",
            (settings.startupMachine ?: Machine.Local).label(),
            machines,
            { it.label() },
            disabled,
        ) { m ->
            model.settings.update { settings ->
                settings.copy(startupMachine = m.takeIf { it != Machine.Local })
            }
        }
    }
}

/**
 * What Auto has measured for [m]: encode speed per preset as realtime at 1080p, and copy rates to
 * and from it.
 */
private fun learnedText(
    m: Machine,
    perf: PerfData,
): String {
    val encodes =
        perf.encode
            .filter { it.machine == m.id }
            .mapNotNull { e ->
                e.pixelRate?.let {
                    "${e.preset} %.1f× at 1080p".format(it / Estimator.DEFAULT_PIXEL_RATE)
                }
            }

    fun mbps(b: Double) = "%.0f MB/s".format(b / 1_000_000)

    fun name(id: String) = if (id == Machine.Local.id) "local" else id.removePrefix("ssh:")
    val links =
        perf.links.filter { it.from == m.id }.map { "→ ${name(it.to)} ${mbps(it.bytesPerSec)}" } +
            perf.links.filter { it.to == m.id }.map { "← ${name(it.from)} ${mbps(it.bytesPerSec)}" }
    val all = encodes + links
    return if (all.isEmpty()) "no speeds measured yet" else all.joinToString(" · ")
}

@Composable
private fun CapabilityRow(
    machine: Machine,
    status: MachineStatus?,
    onRecheck: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.weight(1f)) {
            when (status) {
                is MachineStatus.Online if status.caps.os == RemoteOs.Windows -> {
                    val c = status.caps
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Chip("Windows", true, tip = "commands run in Windows PowerShell")
                        Chip("ffmpeg", c.ffmpeg)
                        Chip("ffprobe", c.ffprobe)
                        Chip("svtav1", "libsvtav1" in c.encoders)
                        Chip(
                            "rsync",
                            false,
                            optional = true,
                            tip = "not used with Windows: transfers use scp",
                        )
                    }
                }

                is MachineStatus.Online -> {
                    val c = status.caps
                    val named = Capabilities.LOCAL_TOOLS + Capabilities.OPTIONAL_TOOLS
                    val shell = c.tools.keys.filter { it !in named }
                    val missingShell = c.missingTools.filter { it in shell }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Chip("ffmpeg", c.ffmpeg)
                        Chip("ffprobe", c.ffprobe)
                        Chip("svtav1", "libsvtav1" in c.encoders)
                        val rsyncTip =
                            "missing or older than 3.1 (no --info=progress2): transfers use scp"
                        Chip(
                            "rsync",
                            c.rsync,
                            optional = true,
                            tip = rsyncTip.takeUnless { c.rsync },
                        )
                        if (machine is Machine.Remote) {
                            val findTip =
                                "listing uses POSIX find; recursive listing skips symlinks"
                            Chip(
                                "GNU find",
                                c.gnuFind,
                                optional = true,
                                tip = findTip.takeUnless { c.gnuFind },
                            )
                        }
                        Capabilities.LOCAL_TOOLS
                            .filter { it in c.tools }
                            .forEach { Chip(it, c.tools.getValue(it)) }
                        c.tools["setsid"]?.let { ok ->
                            Chip(
                                "setsid",
                                ok,
                                optional = true,
                                tip = "encodes start under nohup alone".takeUnless { ok },
                            )
                        }
                        Chip(
                            "nproc",
                            c.cpus != null,
                            optional = true,
                            tip = "CPU count unknown".takeIf { c.cpus == null },
                        )
                        if (missingShell.isEmpty()) {
                            Chip("shell tools", true, tip = shell.sorted().joinToString(", "))
                        } else {
                            missingShell.forEach { Chip(it, false) }
                        }
                    }
                }

                MachineStatus.Connecting -> {
                    Text("Checking…")
                }

                is MachineStatus.Offline -> {
                    Text(
                        status.error,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                else -> {
                    Text("Not checked")
                }
            }
        }
        OutlinedButton(onClick = onRecheck, enabled = status != MachineStatus.Connecting) {
            Text("Re-check")
        }
    }
}

/**
 * [optional]: a missing tool has a fallback, so it shows muted rather than as an error. [tip] shows
 * on hover.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Chip(
    label: String,
    ok: Boolean,
    optional: Boolean = false,
    tip: String? = null,
) {
    val chip =
        @Composable {
            Surface(
                shape = MaterialTheme.shapes.small,
                color =
                    when {
                        ok -> MaterialTheme.colorScheme.secondaryContainer
                        optional -> MaterialTheme.colorScheme.surfaceVariant
                        else -> MaterialTheme.colorScheme.errorContainer
                    },
            ) {
                Text(
                    "$label ${if (ok) {
                        "✓"
                    } else if (optional) {
                        "–"
                    } else {
                        "✗"
                    }}",
                    Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                )
            }
        }
    if (tip == null) {
        chip()
    } else {
        TooltipArea(
            tooltip = {
                Surface(shape = MaterialTheme.shapes.small, tonalElevation = 4.dp) {
                    Text(tip, Modifier.padding(8.dp))
                }
            },
        ) {
            chip()
        }
    }
}

@Composable
private fun PresetsSection(model: AppModel) {
    val focus = LocalFocusManager.current
    val settings by model.settings.settings.collectAsState()
    val machines by model.machineService.allMachines.collectAsState()
    val statuses by model.machineService.status.collectAsState()
    val presets = settings.presets
    val encoders =
        machines.mapNotNull { m ->
            val caps =
                (statuses[m.id] as? MachineStatus.Online)?.caps ?: model.machineService.capabilities(m)
            caps?.let { m.label() to it.encoders }
        }

    // Indices of expanded cards, shifted along when presets are inserted or removed. A lone preset
    // starts open.
    var expanded by remember { mutableStateOf(if (presets.size == 1) setOf(0) else emptySet()) }

    SectionTitle("Presets")
    presets.forEachIndexed { index, preset ->
        key(index) {
            PresetCard(
                preset = preset,
                machineEncoders = encoders,
                canDelete = presets.size > 1,
                expanded = index in expanded,
                onToggle = {
                    expanded = if (index in expanded) expanded - index else expanded + index
                },
                onChange = { next ->
                    model.settings.update { s ->
                        s.copy(
                            presets = s.presets.mapIndexed { i, p -> if (i == index) next else p },
                        )
                    }
                },
                onDuplicate = {
                    focus.clearFocus()
                    model.settings.update { s ->
                        s.copy(
                            presets =
                                s.presets.toMutableList().apply {
                                    add(index + 1, preset.copy(name = "${preset.name} copy"))
                                },
                        )
                    }
                    expanded = expanded.map { if (it > index) it + 1 else it }.toSet() + (index + 1)
                },
                onDelete = {
                    focus.clearFocus()
                    model.settings.update { s ->
                        s.copy(presets = s.presets.filterIndexed { i, _ -> i != index })
                    }
                    expanded =
                        expanded
                            .filter { it != index }
                            .map { if (it > index) it - 1 else it }
                            .toSet()
                },
            )
        }
    }
    OutlinedButton(
        onClick = {
            focus.clearFocus()
            expanded = expanded + presets.size
            model.settings.update { s ->
                s.copy(presets = s.presets + Preset.fromBuilder("New preset", PresetBuilder()))
            }
        },
    ) {
        Text("Add preset")
    }
}

@Composable
private fun ColumnScope.GeneralSection(model: AppModel) {
    val settings by model.settings.settings.collectAsState()
    SectionTitle("General")
    CommitField(
        value = settings.videoExtensions.joinToString(", "),
        label = "Video extensions (comma separated)",
        modifier = Modifier.fillMaxWidth(),
        error = {
            if (PresetForm.parseExtensions(it).isEmpty()) "at least one extension" else null
        },
        onCommit = { v ->
            model.settings.update { it.copy(videoExtensions = PresetForm.parseExtensions(v)) }
        },
    )
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Switch(
            checked = settings.autoAccept,
            onCheckedChange = { c -> model.settings.update { it.copy(autoAccept = c) } },
        )
        Column {
            Text("Auto-replace")
            Text(
                "Replaces the original with the encode automatically when all checks pass",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Switch(
            checked = settings.verifyAudio,
            onCheckedChange = { c -> model.settings.update { it.copy(verifyAudio = c) } },
        )
        Column {
            Text("Verify audio levels")
            Text(
                "Checks also compare the audio level of every track over time; both files are decoded in full, so checks take longer",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Switch(
            checked = settings.removeReplaced,
            onCheckedChange = { c -> model.settings.update { it.copy(removeReplaced = c) } },
        )
        Column {
            Text("Remove replaced jobs")
            Text(
                "Drops a job from the queue once its original is replaced",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    val trayBackend = rememberTrayBackend()
    val noTray = trayBackend == TrayBackend.None
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Switch(
            checked = settings.minimizeToTray,
            // Off stays reachable, so a setting saved on another desktop can be cleared.
            enabled = trayBackend != null && (!noTray || settings.minimizeToTray),
            onCheckedChange = { c -> model.settings.update { it.copy(minimizeToTray = c) } },
        )
        Column {
            Text("Minimize to tray")
            Text(
                if (noTray) {
                    "No system tray found on this desktop"
                } else {
                    "Shows a tray icon; minimizing hides the window, and clicking the icon brings it back"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    QueueOrderEditor(settings.queueOrder) { next ->
        model.settings.update { it.copy(queueOrder = next) }
    }
}

@Composable
private fun QueueOrderEditor(
    order: List<QueueGroup>,
    onChange: (List<QueueGroup>) -> Unit,
) {
    val groups = QueueGroup.normalize(order)

    fun swap(
        i: Int,
        j: Int,
    ) = onChange(groups.toMutableList().apply { add(j, removeAt(i)) })
    Column {
        Text("Queue order")
        Text(
            "Jobs are listed group by group, top group first",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        groups.forEachIndexed { i, g ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(enabled = i > 0, onClick = { swap(i, i - 1) }) { Text("↑") }
                TextButton(enabled = i < groups.lastIndex, onClick = { swap(i, i + 1) }) {
                    Text("↓")
                }
                Text(g.label)
            }
        }
        TextButton(
            enabled = groups != QueueGroup.DEFAULT_ORDER,
            onClick = { onChange(QueueGroup.DEFAULT_ORDER) },
        ) {
            Text("Reset to default")
        }
    }
}
