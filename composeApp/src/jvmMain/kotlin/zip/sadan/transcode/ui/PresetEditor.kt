package zip.sadan.transcode.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import zip.sadan.transcode.Preset
import zip.sadan.transcode.machine.ShellQuote
import zip.sadan.transcode.preset.AudioCodec
import zip.sadan.transcode.preset.AudioSource
import zip.sadan.transcode.preset.BitDepth
import zip.sadan.transcode.preset.CodecGuide
import zip.sadan.transcode.preset.CodecInfo
import zip.sadan.transcode.preset.Field
import zip.sadan.transcode.preset.PresetBuilder
import zip.sadan.transcode.preset.Severity
import zip.sadan.transcode.preset.SourceFamily
import zip.sadan.transcode.preset.SubtitleMode
import zip.sadan.transcode.preset.Target
import zip.sadan.transcode.preset.VideoCodec
import kotlin.math.roundToInt

private val HEIGHTS: List<Int?> = listOf(null, 2160, 1440, 1080, 720, 480)
private val AUDIO_BITRATES: List<Int?> = listOf(null, 96, 128, 160, 192, 256, 320, 384, 448, 640)

/**
 * One preset in Settings. Collapsed, it shows only the name and a one-line summary.
 * [machineEncoders] lists known machines (label to encoder names) for the availability chips. Every
 * change is passed whole to [onChange].
 */
@Composable
internal fun PresetCard(
    preset: Preset,
    machineEncoders: List<Pair<String, Set<String>>>,
    canDelete: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
    onChange: (Preset) -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
) {
    val focus = LocalFocusManager.current
    var confirmBuilder by remember { mutableStateOf(false) }

    Surface(tonalElevation = 2.dp, shape = MaterialTheme.shapes.medium) {
        Column(
            Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = if (expanded) Modifier else Modifier.clickable(onClick = onToggle),
            ) {
                TextButton(
                    onClick = {
                        focus.clearFocus()
                        onToggle()
                    },
                ) {
                    Text(if (expanded) "▾" else "▸")
                }
                if (expanded) {
                    CommitField(
                        preset.name,
                        "Name",
                        modifier = Modifier.weight(1f),
                        error = { if (it.isBlank()) "required" else null },
                        onCommit = { v ->
                            onChange(preset.copy(name = v.trim()))
                        },
                    )
                } else {
                    Column(Modifier.weight(1f)) {
                        Text(
                            preset.name,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            PresetForm.summary(preset),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                OutlinedButton(onClick = onDuplicate) { Text("Duplicate") }
                OutlinedButton(enabled = canDelete, onClick = onDelete) { Text("Delete") }
            }
            if (!expanded) return@Column
            Choice(
                options = listOf(true, false),
                selected = preset.builder != null,
                label = { if (it) "Builder" else "Custom" },
            ) { useBuilder ->
                focus.clearFocus()
                when {
                    useBuilder == (preset.builder != null) -> Unit

                    useBuilder -> confirmBuilder = true

                    // The generated args stay as the starting point for hand editing.
                    else -> onChange(preset.copy(builder = null))
                }
            }

            val builder = preset.builder
            if (builder != null) {
                BuilderFields(builder, machineEncoders) {
                    onChange(Preset.fromBuilder(preset.name, it))
                }
            } else {
                CustomFields(preset, onChange)
            }
        }
    }

    if (confirmBuilder) {
        AlertDialog(
            onDismissRequest = { confirmBuilder = false },
            title = { Text("Switch “${preset.name}” to the builder?") },
            text = {
                Text(
                    "The builder replaces these custom args. It keeps the codecs it recognises; any other flags are dropped. You can add them back under Extra args.",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmBuilder = false
                        onChange(Preset.fromBuilder(preset.name, builderFrom(preset)))
                    },
                ) {
                    Text("Replace args")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmBuilder = false }) { Text("Keep custom args") }
            },
        )
    }
}

/** Starts a builder from what [Target] can read out of a custom preset's args. */
private fun builderFrom(preset: Preset): PresetBuilder {
    val t = Target.of(preset)
    val base = PresetBuilder().withVideo(t.video ?: VideoCodec.AV1_SVT)
    return base.copy(
        bitDepth = if (t.bitDepth != BitDepth.SOURCE) t.bitDepth else base.bitDepth,
        audio = t.audio ?: AudioCodec.COPY,
        stereoDownmix = t.downmix,
        subtitles = t.subtitles ?: SubtitleMode.COPY,
    )
}

@Composable
private fun CustomFields(
    preset: Preset,
    onChange: (Preset) -> Unit,
) {
    CommitField(
        value = ShellQuote.joinForDisplay(preset.args),
        label = "ffmpeg args",
        modifier = Modifier.fillMaxWidth(),
        error = {
            PresetForm
                .parseArgs(it)
                .exceptionOrNull()
                ?.message
                ?.let { m -> "Invalid args: $m" }
        },
        onCommit = { v ->
            PresetForm.parseArgs(v).onSuccess { args -> onChange(preset.copy(args = args)) }
        },
    )
    Hint("Passed to ffmpeg as written, between the input and the output file.")
}

@Composable
private fun ColumnScope.BuilderFields(
    b: PresetBuilder,
    machineEncoders: List<Pair<String, Set<String>>>,
    onChange: (PresetBuilder) -> Unit,
) {
    Heading("Video")
    Dropdown("Codec", b.video.label, VideoCodec.entries, { it.label }) { onChange(b.withVideo(it)) }
    CodecSummary(CodecGuide.video.getValue(b.video))
    b.video.encoder?.let { Availability(it, machineEncoders) }

    if (b.video != VideoCodec.COPY) {
        val range = b.video.crfRange!!
        val quality = b.quality ?: b.video.defaultQuality!!
        LabeledSlider(
            title = { "Quality: CRF $it" },
            hint = { CodecGuide.qualityHint(b.video, it) },
            value = quality,
            range = range,
        ) {
            onChange(b.copy(quality = it))
        }

        val speeds = b.video.speeds
        val speedIndex = speeds.indexOf(b.speed ?: b.video.defaultSpeed).coerceAtLeast(0)
        LabeledSlider(
            title = { "Speed: ${speeds[it]}" },
            hint = { CodecGuide.speedHint(b.video, speeds[it]) },
            value = speedIndex,
            range = speeds.indices,
        ) {
            onChange(b.copy(speed = speeds[it]))
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Bit depth", Modifier.width(96.dp))
            Choice(BitDepth.entries, b.bitDepth, { it.label }) { onChange(b.copy(bitDepth = it)) }
        }
        Hint(CodecGuide.bitDepthHint(b.video))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Max height", Modifier.width(96.dp))
            Choice(HEIGHTS, b.maxHeight, { it?.let { h -> "${h}p" } ?: "Source" }) {
                onChange(b.copy(maxHeight = it))
            }
        }
        Hint(
            "Scales down taller video, keeping the aspect ratio. Smaller video is never scaled up.",
        )

        if (b.video == VideoCodec.AV1_SVT) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Switch(
                    checked = b.filmGrain != null,
                    onCheckedChange = { on -> onChange(b.copy(filmGrain = if (on) 8 else null)) },
                )
                Text("Film grain synthesis")
            }
            b.filmGrain?.let { grain ->
                LabeledSlider(
                    title = { "Grain strength: $it" },
                    hint = { "" },
                    value = grain,
                    range = 1..50,
                ) {
                    onChange(b.copy(filmGrain = it))
                }
            }
            Hint(CodecGuide.FILM_GRAIN_HINT)
        }
        ConvertingFrom(b.video)
    }

    HorizontalDivider()
    Heading("Audio")
    Dropdown("Codec", b.audio.label, AudioCodec.entries, { it.label }) {
        onChange(b.copy(audio = it))
    }
    CodecSummary(CodecGuide.audio.getValue(b.audio))
    if (b.audio != AudioCodec.COPY) {
        Availability(b.audio.encoder, machineEncoders)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Dropdown(
                "Bitrate per track",
                b.audioBitrateK?.let { "$it kb/s" } ?: "Encoder default",
                AUDIO_BITRATES,
                { it?.let { k -> "$k kb/s" } ?: "Encoder default" },
            ) {
                onChange(b.copy(audioBitrateK = it))
            }
            Switch(
                checked = b.stereoDownmix,
                onCheckedChange = { onChange(b.copy(stereoDownmix = it)) },
            )
            Text("Downmix to stereo")
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Switch(
                checked = b.audioFrom != null,
                onCheckedChange = { on ->
                    onChange(b.copy(audioFrom = if (on) setOf(AudioSource.FLAC) else null))
                },
            )
            Text("Only convert some source codecs")
        }
        b.audioFrom?.let { from ->
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AudioSource.entries.forEach { src ->
                    AudioSourceChip(src, src in from) {
                        onChange(b.copy(audioFrom = if (src in from) from - src else from + src))
                    }
                }
            }
            b.validate()[Field.AUDIO_FROM]?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
                ?: Hint(
                    "Tracks in the picked codecs are converted to ${b.audio.label}; every other audio track is copied as is. Each file's tracks are checked when its job starts.",
                )
        }
    }

    HorizontalDivider()
    Heading("Subtitles")
    Choice(SubtitleMode.entries, b.subtitles, { it.label }) { onChange(b.copy(subtitles = it)) }
    Hint(
        if (b.subtitles == SubtitleMode.COPY) {
            "Keeps every subtitle track, plus attached fonts used by styled subtitles."
        } else {
            "Removes all subtitle tracks and attached fonts."
        },
    )

    HorizontalDivider()
    CommitField(
        value = ShellQuote.joinForDisplay(b.extraArgs),
        label = "Extra ffmpeg args (added after the builder's)",
        modifier = Modifier.fillMaxWidth(),
        error = {
            PresetForm
                .parseArgs(it)
                .exceptionOrNull()
                ?.message
                ?.let { m -> "Invalid args: $m" }
        },
        onCommit = { v ->
            PresetForm.parseArgs(v).onSuccess { onChange(b.copy(extraArgs = it)) }
        },
    )

    Text("Resulting ffmpeg args", style = MaterialTheme.typography.labelLarge)
    if (b.audioPerFile) {
        val example =
            buildList {
                add("-c:a:N")
                add(b.audio.encoder)
                b.audioBitrateK?.let { addAll(listOf("-b:a:N", "${it}k")) }
                if (b.stereoDownmix) addAll(listOf("-ac:a:N", "2"))
            }
        Hint("Plus, for each matching audio track N of the file: ${example.joinToString(" ")}")
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth(),
    ) {
        SelectionContainer {
            Text(
                ShellQuote.joinForDisplay(b.toArgs()),
                Modifier.padding(8.dp),
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun ColumnScope.ConvertingFrom(target: VideoCodec) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = !open }) {
        Text(
            if (open) {
                "Hide what to expect from each source codec"
            } else {
                "Show what to expect from each source codec"
            },
        )
    }
    if (open) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SourceFamily.entries
                .mapNotNull { CodecGuide.transition(it, target) }
                .forEach { NoteLine(it.severity, it.text) }
            Hint(
                "Sizes are rough comparisons at similar visual quality. The CRF you pick decides the real size.",
            )
        }
    }
}

@Composable
internal fun NoteLine(
    severity: Severity,
    text: String,
) {
    val warn = severity == Severity.WARN
    Text(
        (if (warn) "Warning: " else "") + text,
        style = MaterialTheme.typography.bodySmall,
        fontWeight = if (warn) FontWeight.Medium else FontWeight.Normal,
        color = if (warn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AudioSourceChip(
    src: AudioSource,
    selected: Boolean,
    onClick: () -> Unit,
) {
    TooltipArea(
        tooltip = {
            Surface(shape = MaterialTheme.shapes.small, tonalElevation = 4.dp) {
                Text(
                    src.description,
                    Modifier.padding(8.dp).widthIn(max = 280.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
    ) {
        FilterChip(selected = selected, onClick = onClick, label = { Text(src.label) })
    }
}

@Composable
private fun CodecSummary(info: CodecInfo) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(info.summary, style = MaterialTheme.typography.bodyMedium)
        info.pros.forEach { Text("+ $it", style = MaterialTheme.typography.bodySmall) }
        info.cons.forEach {
            Text(
                "− $it",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun Availability(
    encoder: String,
    machineEncoders: List<Pair<String, Set<String>>>,
) {
    if (machineEncoders.isEmpty()) {
        Hint("No machine has been checked yet, so encoder support is unknown.")
        return
    }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        machineEncoders.forEach { [label, encoders] -> Chip(label, encoder in encoders) }
    }
}

@Composable
private fun LabeledSlider(
    title: (Int) -> String,
    hint: (Int) -> String,
    value: Int,
    range: IntRange,
    onCommit: (Int) -> Unit,
) {
    var current by remember(value, range) { mutableFloatStateOf(value.toFloat()) }
    val shown = current.roundToInt()
    Column {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(title(shown), Modifier.width(220.dp))
            Text(
                hint(shown),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Slider(
            value = current,
            onValueChange = { current = it },
            onValueChangeFinished = {
                if (current.roundToInt() != value) onCommit(current.roundToInt())
            },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            // Tick marks only where there are few enough to read; wide CRF ranges snap by rounding
            // instead.
            steps =
                if (range.last - range.first <= 20) {
                    (range.last - range.first - 1).coerceAtLeast(0)
                } else {
                    0
                },
            modifier = Modifier.width(480.dp),
        )
    }
}

@Composable
private fun <T> Choice(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onPick: (T) -> Unit,
) {
    SingleChoiceSegmentedButtonRow {
        options.forEachIndexed { i, o ->
            SegmentedButton(
                selected = o == selected,
                onClick = { onPick(o) },
                shape = SegmentedButtonDefaults.itemShape(i, options.size),
            ) {
                Text(label(o), maxLines = 1, softWrap = false)
            }
        }
    }
}

@Composable
private fun <T> Dropdown(
    label: String,
    current: String,
    options: List<T>,
    text: (T) -> String,
    onPick: (T) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }) { Text("$label: $current  ▾") }
        DropdownMenu(open, { open = false }) {
            options.forEach { o ->
                DropdownMenuItem(
                    text = { Text(text(o)) },
                    onClick = {
                        onPick(o)
                        open = false
                    },
                )
            }
        }
    }
}

@Composable
private fun Heading(text: String) = Text(text, style = MaterialTheme.typography.titleSmall)

@Composable
private fun Hint(text: String) =
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
