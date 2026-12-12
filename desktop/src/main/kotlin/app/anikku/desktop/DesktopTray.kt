package app.anikku.desktop

import java.awt.Color
import java.awt.Graphics2D
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.RenderingHints
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.image.BufferedImage
import javax.imageio.ImageIO

/**
 * Keeps Anikku in the notification area, so it can receive casts from the phone with its window
 * closed. Closing the window hides it here; quitting is an explicit menu choice.
 */
class DesktopTray(
    private val onOpen: () -> Unit,
    private val onStopMirror: () -> Unit,
    private val onQuit: () -> Unit,
) {
    val available: Boolean = SystemTray.isSupported()

    private var icon: TrayIcon? = null

    fun install() {
        if (!available || icon != null) return
        val menu = PopupMenu()
        menu.add(MenuItem("Open Anikku").apply { addActionListener { onOpen() } })
        // A mirror outliving its phone keeps the window open and the sound line busy, so it can be
        // dismissed without finding the phone first. The phone keeps sharing until stopped there.
        menu.add(MenuItem("Stop mirroring here").apply { addActionListener { onStopMirror() } })
        menu.addSeparator()
        menu.add(MenuItem("Quit Anikku").apply { addActionListener { onQuit() } })

        val created = TrayIcon(trayImage(), TOOLTIP, menu).apply {
            isImageAutoSize = true
            addActionListener { onOpen() }
        }
        icon = created
        runCatching { SystemTray.getSystemTray().add(created) }
            .onFailure { error ->
                println("[tray] cannot add the icon: ${error.message}")
                icon = null
            }
    }

    /** Shows the cast receiver state in the hover text. */
    fun setStatus(text: String) {
        icon?.toolTip = text.take(MAX_TOOLTIP_LENGTH)
    }

    fun notify(title: String, message: String) {
        icon?.displayMessage(title, message, TrayIcon.MessageType.INFO)
    }

    fun remove() {
        icon?.let { runCatching { SystemTray.getSystemTray().remove(it) } }
        icon = null
    }

    /**
     * The Anikku mark, from the launcher art packaged with the app (the phone's icon). The drawn
     * tile below is only a fallback for a build that is missing the image.
     */
    private fun trayImage(): BufferedImage {
        val loaded = runCatching {
            DesktopTray::class.java.getResourceAsStream("/anikku.png")?.use { ImageIO.read(it) }
        }.getOrNull()
        if (loaded != null) {
            return BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB).also { target ->
                val graphics = target.createGraphics()
                graphics.setRenderingHint(
                    RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BICUBIC,
                )
                graphics.drawImage(loaded, 0, 0, 64, 64, null)
                graphics.dispose()
            }
        }

        val size = 64
        val image = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val graphics: Graphics2D = image.createGraphics()
        graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        graphics.color = Color(0x7C, 0x4D, 0xFF)
        graphics.fillRoundRect(2, 2, size - 4, size - 4, 20, 20)
        graphics.color = Color.WHITE
        graphics.fillPolygon(intArrayOf(24, 24, 50), intArrayOf(16, 48, 32), 3)
        graphics.dispose()
        return image
    }

    private companion object {
        const val TOOLTIP = "Anikku"
        const val MAX_TOOLTIP_LENGTH = 120
    }
}
