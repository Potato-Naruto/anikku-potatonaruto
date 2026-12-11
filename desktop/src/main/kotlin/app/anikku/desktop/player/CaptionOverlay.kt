package app.anikku.desktop.player

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.win32.StdCallLibrary
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Component
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.font.LineBreakMeasurer
import java.awt.font.TextAttribute
import java.awt.font.TextLayout
import java.awt.geom.AffineTransform
import java.awt.geom.Rectangle2D
import java.text.AttributedString
import javax.swing.JPanel
import javax.swing.JWindow
import javax.swing.SwingUtilities

/**
 * Caption styling carried with a cast, mirroring the phone's player settings.
 *
 * The names follow the mpv options the phone writes, so the same values mean the same thing here.
 */
data class CaptionStyle(
    /** mpv's `sub-font-size`: pixels at a 720p picture, scaled with the window. */
    val fontSize: Int = DEFAULT_FONT_SIZE,
    /** mpv's `sub-scale`, multiplying [fontSize]. */
    val fontScale: Float = 1f,
    val textColor: Int = DEFAULT_TEXT_COLOR,
    val backgroundColor: Int = 0,
    val outlineColor: Int = DEFAULT_OUTLINE_COLOR,
    val outlineSize: Int = DEFAULT_OUTLINE_SIZE,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val fontFamily: String = DEFAULT_FONT_FAMILY,
    /** mpv's `sub-pos`: 100 sits at the bottom edge, 0 at the top. */
    val position: Int = 100,
    val shadowOffset: Int = 0,
) {
    companion object {
        const val DEFAULT_FONT_SIZE = 55
        const val DEFAULT_TEXT_COLOR: Int = -1
        const val DEFAULT_OUTLINE_COLOR: Int = -0x1000000
        const val DEFAULT_OUTLINE_SIZE = 3
        const val DEFAULT_FONT_FAMILY = "Sans Serif"
    }
}

/**
 * How this machine draws captions, set in the desktop app's own settings.
 *
 * The phone's cast carries its caption look, and an ASS file carries the author's; these decide
 * which of the two is followed and how large the result is drawn here.
 */
data class CaptionSettings(
    /** Whether captions are painted at all; the track stays selected either way. */
    val enabled: Boolean = true,
    /** Draw ASS/SSA lines with the file's own fonts, colours, borders and margins. */
    val fileStyling: Boolean = true,
    /** Extra multiplier over the phone's (or the file's) caption size. */
    val scale: Float = 1f,
    /** Sideways nudge, in percent of the picture width; 0 keeps the file's and the phone's. */
    val offsetXPercent: Float = 0f,
    /** Lifts captions off the bottom, in percent of the picture height; negative pushes them down. */
    val offsetYPercent: Float = 0f,
    /** Colour forced on every line here; null keeps the file's and the phone's colours. */
    val textColor: Int? = null,
)

/**
 * Draws the caption lines over the video.
 *
 * Compose cannot paint there: the canvas libvlc renders into is a heavyweight AWT component, so a
 * Compose `Text` in the same area ends up behind the picture. A borderless window owned by the
 * player window sits above it instead, and on Windows it is made click-through so the video keeps
 * its own mouse handling.
 */
class CaptionOverlay {
    private val panel = CaptionPanel()
    private var window: JWindow? = null
    private var canvas: Component? = null
    private var style = CaptionStyle()
    private var settings = CaptionSettings()
    private var cues: List<CaptionCue> = emptyList()
    private var followListener: ComponentAdapter? = null
    private var canvasListener: ComponentAdapter? = null
    private var followTimer: javax.swing.Timer? = null
    private var clickThroughApplied = false

    /** Creates the window once the canvas is part of a visible window; safe to call repeatedly. */
    fun attach(canvas: Component) = onEdt {
        if (this.canvas === canvas && window != null) return@onEdt
        this.canvas = canvas
        if (window != null) return@onEdt
        val owner = SwingUtilities.getWindowAncestor(canvas) ?: return@onEdt
        val created = JWindow(owner)
        created.background = Color(0, 0, 0, 0)
        // The picture fills the whole screen in fullscreen and libvlc's output window is topmost
        // there, so the captions have to be topmost too or they end up behind the video.
        created.isAlwaysOnTop = true
        created.contentPane.add(panel)
        created.isVisible = false
        window = created
        val listener = object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) = syncBounds()
            override fun componentMoved(e: ComponentEvent) = syncBounds()
            override fun componentShown(e: ComponentEvent) = syncBounds()
            override fun componentHidden(e: ComponentEvent) = syncBounds()
        }
        owner.addComponentListener(listener)
        followListener = listener
        // The video surface can be resized by the player itself, and a paused stream sends no
        // position events, so the overlay polls its own geometry instead of waiting to be told.
        canvas.addComponentListener(listener)
        canvasListener = listener
        followTimer = javax.swing.Timer(FOLLOW_INTERVAL_MS) { syncBounds() }.apply { start() }
        applyCues()
    }

    fun setStyle(style: CaptionStyle) = onEdt {
        if (style == this.style) return@onEdt
        this.style = style
        panel.style = style
        window?.repaint()
    }

    fun setSettings(settings: CaptionSettings) = onEdt {
        if (settings == this.settings) return@onEdt
        this.settings = settings
        panel.settings = settings
        syncBounds()
        window?.repaint()
    }

    /**
     * Aspect ratio of the picture itself, so captions are measured against the video instead of
     * the window: letterbox bars are not part of the frame, and the text has to scale with the
     * picture when the window resizes.
     */
    fun setVideoAspect(aspect: Double?) = onEdt {
        if (aspect == panel.videoAspect) return@onEdt
        panel.videoAspect = aspect
        window?.repaint()
    }

    /** Shows [cues] over the picture, or clears the captions when the list is empty. */
    fun setCues(cues: List<CaptionCue>) {
        if (cues == this.cues) return
        this.cues = cues
        onEdt {
            applyCues()
            syncBounds()
        }
    }

    /** Keeps the window on the video while the app is moved, resized or taken off screen. */
    fun syncBounds() = onEdt {
        val canvas = canvas ?: return@onEdt
        val window = window ?: return@onEdt
        if (!canvas.isShowing || !canvas.isVisible) {
            window.isVisible = false
            return@onEdt
        }
        val location = runCatching { canvas.locationOnScreen }.getOrNull() ?: return@onEdt
        val bounds = Rectangle(location.x, location.y, canvas.width, canvas.height)
        if (bounds.width <= 0 || bounds.height <= 0) {
            window.isVisible = false
            return@onEdt
        }
        if (window.bounds != bounds) {
            window.bounds = bounds
            // libvlc's own output window is a sibling created after this one, so the caption
            // window is raised again whenever it moves or resizes to stay above the picture.
            window.toFront()
            // A resized JWindow does not lay out its content by itself: without this the panel
            // keeps the old size, so captions are measured against the previous window and a
            // smaller window clips the bottom line away while top signs drift off centre.
            window.validate()
        }
        val wanted = settings.enabled && cues.any { it.text.isNotBlank() }
        if (window.isVisible != wanted) {
            window.isVisible = wanted
            if (wanted) window.toFront()
        }
        // The window has no native peer until it is shown, which is why the click-through style
        // is only reachable now; until it applies the overlay would swallow the video's clicks.
        if (window.isVisible && !clickThroughApplied) makeClickThrough(window)
    }

    fun dispose() = onEdt {
        followListener?.let { listener -> window?.owner?.removeComponentListener(listener) }
        followListener = null
        canvasListener?.let { listener -> canvas?.removeComponentListener(listener) }
        canvasListener = null
        followTimer?.stop()
        followTimer = null
        clickThroughApplied = false
        window?.isVisible = false
        window?.dispose()
        window = null
        canvas = null
        cues = emptyList()
    }

    private fun applyCues() {
        panel.cues = cues
        panel.repaint()
    }

    private fun onEdt(block: () -> Unit) {
        if (SwingUtilities.isEventDispatchThread()) block() else SwingUtilities.invokeLater(block)
    }

    /**
     * Lets the mouse through to the video below. Without this the overlay would swallow clicks and
     * double clicks on the middle of the picture.
     */
    private fun makeClickThrough(window: JWindow) {
        if (!System.getProperty("os.name").orEmpty().contains("win", ignoreCase = true)) return
        runCatching {
            val hwnd = Native.getComponentPointer(window) ?: return@runCatching
            val user32 = Native.load("user32", User32Style::class.java)
            val current = user32.GetWindowLongW(hwnd, GWL_EXSTYLE)
            user32.SetWindowLongW(
                hwnd,
                GWL_EXSTYLE,
                current or WS_EX_LAYERED or WS_EX_TRANSPARENT or WS_EX_NOACTIVATE or WS_EX_TOOLWINDOW,
            )
            clickThroughApplied = true
        }.onFailure { println("[vlc] caption overlay styling pending: ${it.message}") }
    }

    // The names have to match the exported user32 symbols, so they keep their capital letters.
    @Suppress("ktlint:standard:function-naming")
    // The W-suffixed exports are spelled out because JNA does not map plain names to their
    // Unicode variant on its own, and the plain name is not exported by user32.
    private interface User32Style : StdCallLibrary {
        fun GetWindowLongW(hwnd: Pointer, index: Int): Int
        fun SetWindowLongW(hwnd: Pointer, index: Int, value: Int): Int
    }

    private companion object {
        /** How often the overlay checks the video surface's position, in milliseconds. */
        const val FOLLOW_INTERVAL_MS = 250

        const val GWL_EXSTYLE = -20
        const val WS_EX_TRANSPARENT = 0x00000020
        const val WS_EX_TOOLWINDOW = 0x00000080
        const val WS_EX_LAYERED = 0x00080000
        const val WS_EX_NOACTIVATE = 0x08000000
    }
}

/** Everything needed to paint one line, resolved from the file's style and the phone's. */
private data class LinePaint(
    val color: Color,
    val outlineColor: Color,
    val background: Color,
    val outlineWidth: Float,
    val shadow: Double,
    val underline: Boolean,
)

/**
 * Paints the captions the way a subtitle renderer does: every line in the font, colour and size
 * its style asks for, at the alignment and margin the file gives it — bottom-centre dialogue,
 * typeset signs wherever the script pinned them, flat files where the phone puts them.
 *
 * Everything is measured against the picture rectangle, not the panel: a 16:9 stream in a taller
 * window leaves black bars, and captions belong on the picture, scaled with it.
 */
internal class CaptionPanel : JPanel() {
    var style: CaptionStyle = CaptionStyle()
    var settings: CaptionSettings = CaptionSettings()
    var cues: List<CaptionCue> = emptyList()

    /** Width / height of the stream, or null when the player has not reported one yet. */
    var videoAspect: Double? = null

    /** Rectangle the picture occupies inside the panel, letterbox bars excluded. */
    private var picture = Rectangle2D.Double()

    init {
        isOpaque = false
    }

    /** Font families installed on this machine, so a missing script font falls back cleanly. */
    private val availableFamilies: Set<String> by lazy {
        runCatching {
            GraphicsEnvironment.getLocalGraphicsEnvironment()
                .availableFontFamilyNames
                .map(String::lowercase)
                .toSet()
        }.getOrDefault(emptySet())
    }

    override fun paintComponent(graphics: Graphics) {
        if (!settings.enabled || cues.isEmpty()) return
        picture = pictureRect()
        if (picture.width <= 0.0 || picture.height <= 0.0) return
        val g = graphics.create() as Graphics2D
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            cues.forEach { cue -> paintCue(g, cue) }
        } finally {
            g.dispose()
        }
    }

    /**
     * Where the video itself is drawn: centred and fitted, with the window's spare space left as
     * bars. Without a reported aspect the whole panel is treated as the picture.
     */
    private fun pictureRect(): Rectangle2D.Double {
        val full = Rectangle2D.Double(0.0, 0.0, width.toDouble(), height.toDouble())
        val aspect = videoAspect?.takeIf { it > 0.0 } ?: return full
        if (width <= 0 || height <= 0) return full
        val windowAspect = width.toDouble() / height.toDouble()
        return if (windowAspect > aspect) {
            val pictureWidth = height * aspect
            Rectangle2D.Double((width - pictureWidth) / 2, 0.0, pictureWidth, height.toDouble())
        } else {
            val pictureHeight = width / aspect
            Rectangle2D.Double(0.0, (height - pictureHeight) / 2, width.toDouble(), pictureHeight)
        }
    }

    private fun paintCue(g: Graphics2D, cue: CaptionCue) {
        if (cue.text.isBlank()) return
        val ass = cue.style?.takeIf { settings.fileStyling }
        val scriptHeight = (ass?.playResY?.takeIf { it > 0f } ?: REFERENCE_HEIGHT).toDouble()
        // Caption size follows the picture, so a small window or a letterboxed stream both look right.
        val size = if (ass != null) {
            ass.fontSize * (picture.height / scriptHeight) * style.fontScale * settings.scale
        } else {
            style.fontSize * style.fontScale * (picture.height / REFERENCE_HEIGHT) * settings.scale
        }.coerceIn(8.0, picture.height * 0.4).toFloat()

        val font = Font(captionFontFamily(ass), fontStyle(ass), size.toInt().coerceAtLeast(8))
        val alignment = cue.alignment.takeIf { it in 1..9 } ?: ass?.alignment ?: 0
        val blockWidth = (picture.width - marginLeft(ass) - marginRight(ass))
            .coerceAtLeast(picture.width * 0.2)
        val layouts = wrap(g, cue.text, font, blockWidth.toFloat())
        if (layouts.isEmpty()) return

        val lineHeights = layouts.map { (it.ascent + it.descent + it.leading).toDouble() }
        val blockHeight = lineHeights.sum()
        val paint = paintOf(ass)
        val anchorX = cue.x?.let { picture.x + picture.width * (it / 100.0) }
        // The desktop's own nudge: captions can be lifted clear of the bottom bar or moved off a
        // face without touching the phone's settings. Zero keeps the file's and the phone's place.
        val offsetX = picture.width * settings.offsetXPercent / 100.0
        val offsetY = -picture.height * settings.offsetYPercent / 100.0
        val lowest = (picture.y + picture.height - blockHeight).coerceAtLeast(picture.y)
        val blockTop = (blockTop(cue, ass, alignment, blockHeight) + offsetY)
            .coerceIn(picture.y, lowest)

        var top = blockTop
        layouts.forEachIndexed { index, layout ->
            val baseline = top + layout.ascent
            val x = lineX(ass, alignment, layout, anchorX) + offsetX
            drawLine(g, layout, x, baseline, paint, size)
            top += lineHeights[index]
        }
    }

    /** Top of the caption block, from the file's margins or the phone's `sub-pos`. */
    private fun blockTop(cue: CaptionCue, ass: AssStyle?, alignment: Int, blockHeight: Double): Double {
        val marginV = marginVertical(ass)
        val bottomEdge = if (ass != null) {
            picture.y + picture.height - marginV
        } else {
            picture.y + picture.height * (style.position.coerceIn(0, 100) / 100.0) -
                picture.height * BOTTOM_MARGIN
        }
        val top = if (cue.y != null) {
            val anchor = picture.y + picture.height * (cue.y / 100.0)
            when {
                alignment in 7..9 -> anchor
                alignment in 4..6 -> anchor - blockHeight / 2
                else -> anchor - blockHeight
            }
        } else {
            when {
                alignment in 7..9 -> picture.y + marginV
                alignment in 4..6 -> picture.y + (picture.height - blockHeight) / 2
                else -> bottomEdge - blockHeight
            }
        }
        val lowest = (picture.y + picture.height - blockHeight).coerceAtLeast(picture.y)
        return top.coerceIn(picture.y, lowest)
    }

    /** Left edge of one drawn row: pinned by `\pos`, or by the alignment and the side margins. */
    private fun lineX(ass: AssStyle?, alignment: Int, layout: TextLayout, anchorX: Double?): Double {
        val lineWidth = layout.bounds.width
        if (anchorX != null) {
            return when {
                alignment % 3 == 1 -> anchorX
                alignment != 0 && alignment % 3 == 0 -> anchorX - lineWidth
                else -> anchorX - lineWidth / 2
            }
        }
        return when {
            alignment % 3 == 1 -> picture.x + marginLeft(ass)
            alignment != 0 && alignment % 3 == 0 ->
                picture.x + picture.width - marginRight(ass) - lineWidth
            else -> picture.x + picture.width / 2 - lineWidth / 2
        }
    }

    /** Colours, outline and background for one line, following the file unless the phone overrode it. */
    private fun paintOf(ass: AssStyle?): LinePaint {
        val phoneText = style.textColor
        val phoneOutline = style.outlineColor
        val phoneBackground = Color(style.backgroundColor, true)
        val chosen = settings.textColor
        return LinePaint(
            color = when {
                // A colour picked on this machine wins over both the file and the phone.
                chosen != null -> Color(chosen, true)
                phoneText != CaptionStyle.DEFAULT_TEXT_COLOR -> Color(phoneText, true)
                ass != null -> Color(ass.primaryColor, true)
                else -> Color(phoneText, true)
            },
            outlineColor = when {
                phoneOutline != CaptionStyle.DEFAULT_OUTLINE_COLOR -> Color(phoneOutline, true)
                ass != null -> Color(ass.outlineColor, true)
                else -> Color(phoneOutline, true)
            },
            background = when {
                phoneBackground.alpha > 0 -> phoneBackground
                ass != null && ass.borderStyle == 3 -> Color(ass.backColor, true)
                else -> Color(0, 0, 0, 0)
            },
            outlineWidth = outlineWidth(ass),
            shadow = shadowOffset(ass),
            underline = ass?.underline == true,
        )
    }

    private fun drawLine(
        g: Graphics2D,
        layout: TextLayout,
        x: Double,
        baseline: Double,
        paint: LinePaint,
        size: Float,
    ) {
        val outline = layout.getOutline(AffineTransform.getTranslateInstance(x, baseline))
        val pad = size * 0.12

        if (paint.background.alpha > 0) {
            val bounds = outline.bounds2D
            g.color = paint.background
            g.fill(
                Rectangle2D.Double(
                    bounds.x - pad,
                    bounds.y - pad * 0.4,
                    bounds.width + pad * 2,
                    bounds.height + pad * 0.8,
                ),
            )
        }
        if (paint.shadow > 0.0) {
            g.color = Color(0, 0, 0, 160)
            g.fill(
                layout.getOutline(AffineTransform.getTranslateInstance(x + paint.shadow, baseline + paint.shadow)),
            )
        }
        if (paint.outlineWidth > 0f) {
            g.color = paint.outlineColor
            g.stroke = BasicStroke(
                paint.outlineWidth.coerceAtLeast(1f),
                BasicStroke.CAP_ROUND,
                BasicStroke.JOIN_ROUND,
            )
            g.draw(outline)
        }
        g.color = paint.color
        g.fill(outline)
        if (paint.underline) {
            val bounds = outline.bounds2D
            g.fill(
                Rectangle2D.Double(
                    bounds.x,
                    bounds.y + bounds.height + size * 0.08,
                    bounds.width,
                    (size * 0.06).toDouble().coerceAtLeast(1.0),
                ),
            )
        }
    }

    /**
     * Font family for a line: the phone's own when the user picked one, otherwise the file's,
     * falling back to the phone's default when that font is not installed here.
     */
    private fun captionFontFamily(ass: AssStyle?): String {
        val phoneFamily = style.fontFamily.takeIf {
            it.isNotBlank() && !it.equals(CaptionStyle.DEFAULT_FONT_FAMILY, ignoreCase = true)
        }
        val scriptFamily = ass?.fontName?.takeIf(String::isNotBlank)
        val wanted = phoneFamily ?: scriptFamily
        if (wanted != null && availableFamilies.contains(wanted.lowercase())) return wanted
        return style.fontFamily.ifBlank { CaptionStyle.DEFAULT_FONT_FAMILY }
    }

    private fun fontStyle(ass: AssStyle?): Int {
        var bits = Font.PLAIN
        if (style.bold || ass?.bold == true) bits = bits or Font.BOLD
        if (style.italic || ass?.italic == true) bits = bits or Font.ITALIC
        return bits
    }

    private fun marginLeft(ass: AssStyle?): Double =
        if (ass == null) picture.width * SIDE_MARGIN else (ass.marginLeft * picture.width / ass.playResX).toDouble()

    private fun marginRight(ass: AssStyle?): Double =
        if (ass == null) picture.width * SIDE_MARGIN else (ass.marginRight * picture.width / ass.playResX).toDouble()

    private fun marginVertical(ass: AssStyle?): Double =
        if (ass == null) picture.height * BOTTOM_MARGIN else (ass.marginVertical * picture.height / ass.playResY).toDouble()

    /**
     * Outline thickness: the file's own, unless the user set one on the phone, which then wins.
     */
    private fun outlineWidth(ass: AssStyle?): Float {
        val base = when {
            style.outlineSize != CaptionStyle.DEFAULT_OUTLINE_SIZE ->
                style.outlineSize * picture.height / REFERENCE_HEIGHT
            ass != null -> (ass.outline * picture.height / ass.playResY).toDouble()
            else -> style.outlineSize * picture.height / REFERENCE_HEIGHT
        }
        return (base * settings.scale).toFloat().coerceAtLeast(0f)
    }

    private fun shadowOffset(ass: AssStyle?): Double {
        val base = when {
            style.shadowOffset != 0 -> style.shadowOffset * picture.height / REFERENCE_HEIGHT
            ass != null -> (ass.shadow * picture.height / ass.playResY).toDouble()
            else -> 0.0
        }
        return base * settings.scale
    }

    /** Breaks every line the file gave into as many rows as the picture width allows. */
    private fun wrap(g: Graphics2D, caption: String, font: Font, maxWidth: Float): List<TextLayout> {
        val layouts = mutableListOf<TextLayout>()
        val renderContext = g.fontRenderContext
        caption.split('\n').forEach { paragraph ->
            if (paragraph.isBlank()) return@forEach
            val attributed = AttributedString(paragraph, mapOf(TextAttribute.FONT to font))
            val measurer = LineBreakMeasurer(attributed.iterator, renderContext)
            while (measurer.position < paragraph.length) {
                val layout = measurer.nextLayout(maxWidth.coerceAtLeast(font.size * 3f)) ?: break
                layouts += layout
            }
        }
        return layouts
    }

    private companion object {
        /** mpv sizes captions against a 720p picture, so the same reference is used here. */
        const val REFERENCE_HEIGHT = 720.0

        /** Inset from the picture edges, matching mpv's default margins. */
        const val SIDE_MARGIN = 0.04

        /** Keeps a bottom line clear of the picture edge instead of touching it. */
        const val BOTTOM_MARGIN = 0.04
    }
}
