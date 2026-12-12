package app.anikku.desktop

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import app.anikku.desktop.ui.AnikkuApp
import java.awt.Dimension
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import kotlin.math.min

fun main() = application {
    val state = remember { AppState() }
    val windowState = rememberWindowState()
    var visible by remember { mutableStateOf(true) }
    var savedBounds by remember { mutableStateOf<Rectangle?>(null) }
    var savedAlwaysOnTop by remember { mutableStateOf(false) }

    val tray = remember {
        DesktopTray(
            onOpen = { visible = true },
            onStopMirror = { state.stopMirrorHere() },
            onQuit = { exitApplication() },
        )
    }

    DisposableEffect(Unit) {
        tray.install()
        onDispose { tray.remove() }
    }

    // A cast from the phone comes to the front even when the app was left in the tray.
    LaunchedEffect(state.castSeq) {
        if (state.castSeq > 0) visible = true
    }

    // A mirror needs the picture on screen, so it comes to the front too instead of showing a
    // mirror nobody can see.
    LaunchedEffect(state.mirrorSeq) {
        if (state.mirrorSeq > 0) visible = true
    }

    LaunchedEffect(state.syncRunning, state.settings.desktopSyncPort) {
        tray.setStatus(
            if (state.syncRunning) {
                "Anikku — ready to cast on port ${state.settings.desktopSyncPort}"
            } else {
                "Anikku — cast receiver is off"
            },
        )
    }

    Window(
        onCloseRequest = {
            // Closing hides the window instead of quitting: the app stays castable from the tray.
            if (tray.available) visible = false else exitApplication()
        },
        visible = visible,
        state = windowState,
        title = "Anikku",
    ) {
        /**
         * Brings the window above whatever is on screen.
         *
         * Windows ignores `toFront()` from a process the user is not typing in, which left a cast
         * playing behind the editor, but it does honour a window that is briefly topmost.
         */
        fun raise() {
            val wasOnTop = window.isAlwaysOnTop
            window.isAlwaysOnTop = true
            window.toFront()
            window.requestFocus()
            window.isAlwaysOnTop = wasOnTop
        }
        // Sized in real pixels from the usable screen area: a dp size is multiplied by the display
        // scale factor, which pushed the player controls off the bottom of scaled screens.
        LaunchedEffect(Unit) {
            // The same launcher art the phone uses, so taskbar and title bar show one mark.
            windowIcon()?.let { window.iconImage = it }
            val bounds = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
            window.minimumSize = Dimension(720, 480)
            window.setSize(min(1180, bounds.width - 60), min(760, bounds.height - 60))
            window.setLocationRelativeTo(null)
        }
        LaunchedEffect(visible, state.castSeq, state.mirrorSeq) {
            if (visible) {
                // toFront() does not bring a minimised window back on Windows, so restore it first.
                if (window.extendedState and Frame.ICONIFIED != 0) window.extendedState = Frame.NORMAL
                raise()
            }
        }
        // ANK: fullscreen has to look like a browser's video fullscreen — picture edge to edge, no
        // title bar, no taskbar, no strip of desktop showing along any edge. Compose's
        // WindowPlacement.Fullscreen only maximises inside the work area, and a frame cannot
        // become undecorated once it is on screen, so the window is handed to the display itself:
        // AWT's fullscreen window drops the decorations and covers the monitor exactly, which is
        // what removes the gap the old bounds workaround left at the bottom. Machines that refuse
        // exclusive fullscreen fall back to that workaround, which still hides the taskbar.
        LaunchedEffect(state.windowFullscreen) {
            val device = window.graphicsConfiguration?.device
            if (state.windowFullscreen) {
                savedBounds = window.bounds
                savedAlwaysOnTop = window.isAlwaysOnTop
                window.extendedState = Frame.NORMAL
                val exclusive = device != null &&
                    runCatching { device.isFullScreenSupported }.getOrDefault(false) &&
                    runCatching { device.fullScreenWindow = window }.isSuccess
                if (!exclusive) {
                    // Read after un-maximising: the frame insets change with the window state.
                    val insets = window.insets
                    val screen = GraphicsEnvironment.getLocalGraphicsEnvironment()
                        .defaultScreenDevice.defaultConfiguration.bounds
                    window.setBounds(
                        screen.x - insets.left,
                        screen.y - insets.top,
                        screen.width + insets.left + insets.right,
                        screen.height + insets.top + insets.bottom,
                    )
                }
                window.isAlwaysOnTop = true
                raise()
            } else {
                runCatching { device?.fullScreenWindow = null }
                window.isAlwaysOnTop = savedAlwaysOnTop
                savedBounds?.let { window.bounds = it }
                savedBounds = null
                raise()
            }
        }
        AnikkuApp(state)
    }
}

/** The packaged launcher art (the phone's icon), or null when the build carries no image. */
private fun windowIcon(): java.awt.Image? = runCatching {
    object {}.javaClass.getResourceAsStream("/anikku.png")?.use { javax.imageio.ImageIO.read(it) }
}.getOrNull()
