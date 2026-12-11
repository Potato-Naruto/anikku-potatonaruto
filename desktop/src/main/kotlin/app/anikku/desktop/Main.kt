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
        LaunchedEffect(visible, state.castSeq) {
            if (visible) raise()
        }
        // ANK: fullscreen has to look like a browser's video fullscreen — picture edge to edge, no
        // title bar, no taskbar. Compose's WindowPlacement.Fullscreen only maximises inside the
        // work area, and a frame cannot become undecorated once it is on screen, so the frame is
        // placed so that its *client* area covers the monitor exactly: the caption bar ends up
        // above the top of the screen and the frame border below the bottom, leaving the picture
        // and the control bar on screen. Topmost keeps the taskbar underneath.
        LaunchedEffect(state.windowFullscreen) {
            if (state.windowFullscreen) {
                savedBounds = window.bounds
                savedAlwaysOnTop = window.isAlwaysOnTop
                window.extendedState = Frame.NORMAL
                // Read after un-maximising: the frame insets change with the window state.
                val insets = window.insets
                val screen = GraphicsEnvironment.getLocalGraphicsEnvironment()
                    .defaultScreenDevice.defaultConfiguration.bounds
                window.isAlwaysOnTop = true
                window.setBounds(
                    screen.x - insets.left,
                    screen.y - insets.top,
                    screen.width + insets.left + insets.right,
                    screen.height + insets.top + insets.bottom,
                )
                raise()
            } else {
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
