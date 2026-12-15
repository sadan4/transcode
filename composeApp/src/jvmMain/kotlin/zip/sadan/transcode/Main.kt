package zip.sadan.transcode

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.res.loadSvgPainter
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import zip.sadan.transcode.log.Logging
import zip.sadan.transcode.machine.AppPaths
import zip.sadan.transcode.tray.AppTray
import zip.sadan.transcode.tray.TrayContent
import zip.sadan.transcode.tray.trayTooltip
import zip.sadan.transcode.ui.App
import zip.sadan.transcode.ui.WindowFrame
import java.awt.Dimension

private val logger = KotlinLogging.logger {}

private const val SHUTDOWN_TIMEOUT_MS = 15_000L

fun main() {
    Logging.installUncaughtHandler()
    logger.info {
        "transcode starting (java ${System.getProperty("java.version")}, " +
            "${System.getProperty("os.name")}); log folder ${AppPaths.logDir}"
    }
    app()
}

private fun app() =
    application {
        val model =
            remember {
                AppModel(CoroutineScope(SupervisorJob() + Dispatchers.Default + Logging.coroutineHandler))
            }
        val uiScope = rememberCoroutineScope()
        var confirmClose by remember { mutableStateOf(false) }
        var closing by remember { mutableStateOf(false) }

        fun shutdownAndExit(cancelEncodes: Boolean) {
            if (closing) return
            closing = true
            uiScope.launch {
                model.scheduler.shutdown(cancelEncodes, SHUTDOWN_TIMEOUT_MS)
                model.close()
                exitApplication()
            }
        }

        val windowState = rememberWindowState(size = DpSize(1200.dp, 800.dp))
        val settings by model.settings.settings.collectAsState()
        val running by model.scheduler.runningCount.collectAsState()
        var windowShown by remember { mutableStateOf(true) }
        // A panel shows the tray icon, so the window can hide behind it.
        var trayShown by remember { mutableStateOf(false) }
        val requestClose = {
            if (closing) {
                // shutdown already in progress
            } else if (model.scheduler.runningCount.value > 0) {
                confirmClose = true
            } else {
                shutdownAndExit(cancelEncodes = false)
            }
        }

        val icon =
            remember {
                AppModel::class.java.getResourceAsStream("/transcode.svg")!!.use {
                    loadSvgPainter(it, Density(1f))
                }
            }

        if (settings.minimizeToTray) {
            AppTray(
                icon = icon,
                content = TrayContent(trayTooltip(running), windowShown),
                onToggleWindow = { windowShown = !windowShown },
                onQuit = {
                    windowShown = true
                    requestClose()
                },
                onAvailableChange = { available ->
                    trayShown = available
                    if (!available) windowShown = true
                },
            )
        }
        val minimize = {
            if (trayShown) windowShown = false else windowState.isMinimized = true
        }
        // Minimizing through the window manager (taskbar, shortcut) goes to the tray too.
        LaunchedEffect(trayShown) {
            if (!trayShown) return@LaunchedEffect
            snapshotFlow { windowState.isMinimized }.collect { minimized ->
                if (minimized) {
                    windowShown = false
                    windowState.isMinimized = false
                }
            }
        }

        Window(
            title = "Transcode",
            icon = icon,
            state = windowState,
            visible = windowShown,
            undecorated = true,
            onCloseRequest = requestClose,
        ) {
            LaunchedEffect(Unit) { window.minimumSize = Dimension(640, 400) }
            LaunchedEffect(windowShown) {
                if (windowShown) {
                    window.toFront()
                    window.requestFocus()
                }
            }
            MaterialTheme(colorScheme = darkColorScheme()) {
                WindowFrame(
                    windowState,
                    title = "Transcode",
                    onMinimize = minimize,
                    onCloseRequest = requestClose,
                ) {
                    App(model)
                    // Nothing left to protect: close without asking.
                    LaunchedEffect(running, confirmClose, closing) {
                        if (confirmClose && !closing && running == 0) {
                            shutdownAndExit(cancelEncodes = false)
                        }
                    }
                    if (confirmClose) {
                        val n = running
                        AlertDialog(
                            onDismissRequest = { if (!closing) confirmClose = false },
                            title = { Text("$n ${if (n == 1) "job" else "jobs"} running") },
                            text = {
                                Text(
                                    if (closing) {
                                        "Shutting down…"
                                    } else {
                                        "Encodes can keep running on their workers and be re-attached next launch. Jobs mid-transfer restart next launch."
                                    },
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            },
                            confirmButton = {
                                Button(
                                    enabled = !closing,
                                    onClick = { shutdownAndExit(cancelEncodes = false) },
                                ) {
                                    Text("Keep encodes running")
                                }
                            },
                            dismissButton = {
                                Row {
                                    TextButton(
                                        enabled = !closing,
                                        onClick = { shutdownAndExit(cancelEncodes = true) },
                                    ) {
                                        Text("Cancel all")
                                    }
                                    TextButton(enabled = !closing, onClick = { confirmClose = false }) {
                                        Text("Back")
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
