package zip.sadan.transcode.ui

import androidx.compose.foundation.ContextMenuArea
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import zip.sadan.transcode.fs.FileEntry
import zip.sadan.transcode.probe.Ffprobe
import zip.sadan.transcode.machine.Location

@Composable
fun BrowserScreen(state: BrowserState, ffprobe: Ffprobe, modifier: Modifier = Modifier, onTranscode: (BrowserState) -> Unit = {}) {
    val focused by state.focused.collectAsState()
    var probe by remember(state) { mutableStateOf<ProbeState>(ProbeState.Idle) }

    // LaunchedEffect cancels the previous probe when focus changes.
    LaunchedEffect(state, focused) {
        val f = focused
        if (f == null || f.isDir) {
            probe = ProbeState.Idle
            return@LaunchedEffect
        }
        probe = ProbeState.Loading(f.name)
        ffprobe.probe(Location(state.machine, f.path), f.size, f.mtimeMs)
            .onSuccess { probe = ProbeState.Loaded(it) }
            .onFailure { probe = ProbeState.Failed(f.name, it.message ?: it.toString()) }
    }

    Row(modifier.fillMaxSize()) {
        Column(Modifier.weight(1f).fillMaxSize()) {
            PathBar(state)
            FileList(state, Modifier.weight(1f))
            HorizontalDivider()
            BottomBar(state, onTranscode)
        }
        VerticalDivider()
        InfoPanel(probe, Modifier.width(380.dp).fillMaxSize())
    }
}

@Composable
private fun PathBar(state: BrowserState) {
    val dir by state.dir.collectAsState()
    val showAll by state.showAllFlow.collectAsState()
    val showHidden by state.showHiddenFlow.collectAsState()
    var field by remember(dir) { mutableStateOf(TextFieldValue(dir, TextRange(dir.length))) }
    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = state::up) { Text("↑ Up") }
        TextButton(onClick = state::refresh) { Text("↻ Refresh") }
        PathField(
            value = field,
            onValueChange = { field = it },
            complete = state::completion,
            completionKey = showHidden,
            onEnter = { state.open(field.text) },
            modifier = Modifier.weight(1f),
        )
        Checkbox(showAll, { state.showAll = it })
        Text("All files")
        Checkbox(showHidden, { state.showHidden = it })
        Text("Hidden files")
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileList(state: BrowserState, modifier: Modifier) {
    val entries by state.entries.collectAsState()
    val selected by state.selected.collectAsState()
    val focused by state.focused.collectAsState()
    val loading by state.loading.collectAsState()
    val error by state.error.collectAsState()
    val sort by state.sort.collectAsState()
    val dirSizes by state.dirSizes.collectAsState()
    val scope = rememberCoroutineScope()
    val windowInfo = LocalWindowInfo.current
    val shift = { windowInfo.keyboardModifiers.isShiftPressed }

    Column(modifier.fillMaxWidth()) {
        when {
            error != null -> Text(error!!, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(12.dp))
            loading && entries.isEmpty() -> Text("Loading…", modifier = Modifier.padding(12.dp))
            entries.isEmpty() -> Text("Empty", modifier = Modifier.padding(12.dp))
        }
        val listed = remember(entries, selected) { state.listedSelection() }
        SortHeader(sort, state::sortBy, listed, enabled = entries.any { !it.isDir }, onToggleAll = state::toggleAllListed)
        HorizontalDivider()
        val listState = rememberLazyListState()
        Row(Modifier.fillMaxSize()) {
            LazyColumn(Modifier.weight(1f).fillMaxHeight(), state = listState) {
                items(entries, key = { it.path }) { e ->
                    val row = @Composable {
                        FileRow(
                            e,
                            sizeText = sizeText(e, dirSizes, sort.key == BrowserState.SortKey.Size),
                            isSelected = e.path in selected,
                            isFocused = focused?.path == e.path,
                            onToggle = { if (shift()) state.toggleRange(e.path) else state.toggle(e.path) },
                            modifier = Modifier.combinedClickable(
                                onDoubleClick = { if (e.isDir) state.open(e.path) },
                                onClick = {
                                    if (shift()) state.toggleRange(e.path)
                                    state.focus(e)
                                },
                            ),
                        )
                    }
                    if (e.isDir) {
                        ContextMenuArea(items = {
                            listOf(ContextMenuItem("Select all videos recursively") { scope.launch { state.selectRecursive(e.path) } })
                        }) { row() }
                    } else {
                        row()
                    }
                }
            }
            // The track is painted so the bar stays visible even when the list fits and there is no thumb.
            VerticalScrollbar(
                rememberScrollbarAdapter(listState),
                Modifier.fillMaxHeight().background(MaterialTheme.colorScheme.surfaceVariant),
                style = scrollbarStyle(),
            )
        }
    }
}

private val ScrollbarWidth = 10.dp

@Composable
private fun scrollbarStyle() = ScrollbarStyle(
    minimalHeight = 24.dp,
    thickness = ScrollbarWidth,
    shape = RoundedCornerShape(4.dp),
    hoverDurationMillis = 150,
    unhoverColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f),
    hoverColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
)

@Composable
private fun FileRow(e: FileEntry, sizeText: String, isSelected: Boolean, isFocused: Boolean, onToggle: () -> Unit, modifier: Modifier) {
    val bg = if (isFocused) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent
    Row(
        modifier.fillMaxWidth().background(bg).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (e.isDir) {
            Spacer(Modifier.width(48.dp))
        } else {
            Checkbox(isSelected, { onToggle() })
        }
        Text(if (e.isDir) "📁 ${e.name}" else e.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(sizeText, Modifier.width(80.dp), style = MaterialTheme.typography.bodySmall)
        Text(formatMtime(e.mtimeMs), Modifier.width(120.dp), style = MaterialTheme.typography.bodySmall)
    }
}

/** A folder shows its computed size, "…" while it is being computed for a size sort, and "?" if computing failed. */
private fun sizeText(e: FileEntry, dirSizes: Map<String, Long?>, sizing: Boolean): String = when {
    !e.isDir -> formatBytes(e.size)
    e.path in dirSizes -> dirSizes[e.path]?.let(::formatBytes) ?: "?"
    sizing -> "…"
    else -> ""
}

@Composable
private fun SortHeader(
    sort: BrowserState.Sort,
    onSort: (BrowserState.SortKey) -> Unit,
    listed: ToggleableState,
    enabled: Boolean,
    onToggleAll: () -> Unit,
) {
    @Composable
    fun Header(label: String, key: BrowserState.SortKey, modifier: Modifier) {
        val arrow = if (sort.key != key) "" else if (sort.descending) " ▼" else " ▲"
        Text(
            label + arrow,
            modifier.clickable { onSort(key) }.padding(vertical = 4.dp),
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
        )
    }
    // The end padding includes the scrollbar so the columns line up with the rows below.
    Row(
        Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp + ScrollbarWidth),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TriStateCheckbox(listed, onToggleAll, enabled = enabled)
        Header("Name", BrowserState.SortKey.Name, Modifier.weight(1f))
        Header("Size", BrowserState.SortKey.Size, Modifier.width(80.dp))
        Header("Modified", BrowserState.SortKey.Modified, Modifier.width(120.dp))
    }
}

@Composable
private fun BottomBar(state: BrowserState, onTranscode: (BrowserState) -> Unit) {
    val selected by state.selected.collectAsState()
    val busy by state.busy.collectAsState()
    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("${selected.size} selected", Modifier.weight(1f))
        if (busy) Text("Scanning\u2026")
        TextButton(onClick = state::selectAllVideos) { Text("Select all videos") }
        TextButton(onClick = state::clearSelection, enabled = selected.isNotEmpty()) { Text("Clear") }
        Button(onClick = { onTranscode(state) }, enabled = selected.isNotEmpty() && !busy) { Text("Transcode…") }
    }
}
