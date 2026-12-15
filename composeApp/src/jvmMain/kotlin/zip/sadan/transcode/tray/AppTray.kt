package zip.sadan.transcode.tray

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.Tray
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import java.awt.EventQueue
import java.awt.SystemTray

private val logger = KotlinLogging.logger {}

enum class TrayBackend {
    /** StatusNotifierItem over D-Bus: Linux panels, including Wayland ones. */
    Sni,

    /** AWT's tray: Windows, macOS and X11 panels with an XEmbed tray. */
    Awt,
    None,
}

object TraySupport {
    /** Which tray this desktop has. Blocks on the session bus the first time. */
    val backend: TrayBackend by lazy {
        val linux = System.getProperty("os.name").orEmpty().startsWith("Linux")
        val backend =
            when {
                linux && SniTray.hostPresent() -> TrayBackend.Sni
                SystemTray.isSupported() -> TrayBackend.Awt
                else -> TrayBackend.None
            }
        logger.info { "tray: $backend" }
        backend
    }
}

@Composable
fun rememberTrayBackend(): TrayBackend? {
    val backend by produceState<TrayBackend?>(null) {
        value = withContext(Dispatchers.IO) { TraySupport.backend }
    }
    return backend
}

fun trayTooltip(running: Int): String =
    when (running) {
        0 -> "Idle"
        1 -> "1 job running"
        else -> "$running jobs running"
    }

private fun windowItemLabel(shown: Boolean) = if (shown) "Hide window" else "Show window"

/**
 * The app's tray icon, shown while this is composed. [onAvailableChange] reports whether a panel
 * shows it, so the window is never hidden with no icon to bring it back.
 */
@Composable
fun ApplicationScope.AppTray(
    icon: Painter,
    content: TrayContent,
    onToggleWindow: () -> Unit,
    onQuit: () -> Unit,
    onAvailableChange: (Boolean) -> Unit,
) {
    when (rememberTrayBackend()) {
        TrayBackend.Sni -> {
            SniTrayIcon(icon, content, onToggleWindow, onQuit, onAvailableChange)
        }

        TrayBackend.Awt -> {
            Tray(
                icon = icon,
                tooltip = content.tooltip,
                onAction = onToggleWindow,
                menu = {
                    Item(windowItemLabel(content.windowShown), onClick = onToggleWindow)
                    Separator()
                    Item("Quit", onClick = onQuit)
                },
            )
            val available by rememberUpdatedState(onAvailableChange)
            DisposableEffect(Unit) {
                available(true)
                onDispose { available(false) }
            }
        }

        TrayBackend.None, null -> {}
    }
}

@Composable
private fun SniTrayIcon(
    icon: Painter,
    content: TrayContent,
    onToggleWindow: () -> Unit,
    onQuit: () -> Unit,
    onAvailableChange: (Boolean) -> Unit,
) {
    val toggle by rememberUpdatedState(onToggleWindow)
    val quit by rememberUpdatedState(onQuit)
    val available by rememberUpdatedState(onAvailableChange)
    val currentContent by rememberUpdatedState(content)
    val pixmaps = remember(icon) { trayPixmaps(icon) }
    var tray by remember { mutableStateOf<SniTray?>(null) }

    LaunchedEffect(pixmaps) {
        val opened =
            withContext(Dispatchers.IO) {
                try {
                    SniTray.open(
                        icons = pixmaps,
                        content = currentContent,
                        // D-Bus calls arrive on its own threads.
                        onToggleWindow = { EventQueue.invokeLater { toggle() } },
                        onQuit = { EventQueue.invokeLater { quit() } },
                        onHostChange = { present -> EventQueue.invokeLater { available(present) } },
                    )
                } catch (e: Exception) {
                    logger.warn(e) { "tray: cannot publish the icon" }
                    null
                }
            }
        if (opened == null) {
            available(false)
            return@LaunchedEffect
        }
        tray = opened.tray
        available(opened.registered)
        try {
            awaitCancellation()
        } finally {
            tray = null
            available(false)
            withContext(NonCancellable + Dispatchers.IO) { opened.tray.close() }
        }
    }
    LaunchedEffect(tray, content) {
        val t = tray ?: return@LaunchedEffect
        withContext(Dispatchers.IO) { t.update(content) }
    }
}
