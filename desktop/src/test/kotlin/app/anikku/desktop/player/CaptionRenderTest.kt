package app.anikku.desktop.player

import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import kotlin.test.assertTrue

/**
 * Renders caption frames the way the player does and checks where the text lands.
 *
 * The overlay is measured against the video's own rectangle, so a 16:9 stream in a taller window
 * is letterboxed and the line has to sit on the picture, not on the black bars.
 */
class CaptionRenderTest {
    private data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
        val centreX: Double get() = (left + right) / 2.0
        val centreY: Double get() = (top + bottom) / 2.0
        fun empty() = right < left || bottom < top
    }

    private fun render(
        cues: List<CaptionCue>,
        style: CaptionStyle = CaptionStyle(),
        settings: CaptionSettings = CaptionSettings(),
        aspect: Double? = 16.0 / 9.0,
        width: Int = 1280,
        height: Int = 800,
    ): Box {
        val panel = CaptionPanel()
        panel.style = style
        panel.settings = settings
        panel.videoAspect = aspect
        panel.cues = cues
        panel.setSize(width, height)
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        try {
            panel.paint(graphics)
        } finally {
            graphics.dispose()
        }
        var left = width
        var top = height
        var right = -1
        var bottom = -1
        for (y in 0 until height) {
            for (x in 0 until width) {
                val alpha = (image.getRGB(x, y) ushr 24) and 0xFF
                if (alpha > 32) {
                    if (x < left) left = x
                    if (y < top) top = y
                    if (x > right) right = x
                    if (y > bottom) bottom = y
                }
            }
        }
        return Box(left, top, right, bottom)
    }

    /** Paints one frame and hands back the image, so a test can look at the pixels themselves. */
    private fun paint(
        cues: List<CaptionCue>,
        settings: CaptionSettings = CaptionSettings(),
        width: Int = 1280,
        height: Int = 800,
    ): BufferedImage {
        val panel = CaptionPanel()
        panel.style = CaptionStyle()
        panel.settings = settings
        panel.videoAspect = 16.0 / 9.0
        panel.cues = cues
        panel.setSize(width, height)
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        try {
            panel.paint(graphics)
        } finally {
            graphics.dispose()
        }
        return image
    }

    private fun assStyle(alignment: Int = 2) = AssStyle(
        fontName = "Arial",
        fontSize = 60f,
        alignment = alignment,
        marginLeft = 110f,
        marginRight = 110f,
        marginVertical = 65f,
        playResX = 1920f,
        playResY = 1080f,
    )

    @Test
    fun `bottom dialogue stays on the letterboxed picture`() {
        val cue = CaptionCue(0, 1_000, "That look on your face", alignment = 2, style = assStyle())
        val box = render(listOf(cue))

        assertTrue(!box.empty(), "the line was painted")
        // 16:9 in a 1280x800 window: the picture is 1280x720 starting at y = 40.
        assertTrue(box.top >= 40, "nothing is painted on the top bar (top=${box.top})")
        assertTrue(box.bottom <= 760, "nothing is painted on the bottom bar (bottom=${box.bottom})")
        // MarginV 65 of a 1080 canvas over a 720 picture, sitting above the bottom edge.
        assertTrue(box.bottom > 700, "the line sits near the bottom (bottom=${box.bottom})")
        assertTrue(box.centreX in 560.0..720.0, "the line is centred (x=${box.centreX})")
    }

    @Test
    fun `caption size follows the picture, not the window`() {
        val cue = CaptionCue(0, 1_000, "Sized", alignment = 2, style = assStyle())
        val small = render(listOf(cue), width = 640, height = 400)
        val large = render(listOf(cue), width = 1280, height = 800)

        assertTrue(large.height > small.height * 1.7, "text doubles with the picture")
        // The picture is the same shape in both windows, so the line sits at the same height.
        val smallBottom = small.bottom / 400.0
        val largeBottom = large.bottom / 800.0
        assertTrue(kotlin.math.abs(smallBottom - largeBottom) < 0.02, "same relative placement")
    }

    @Test
    fun `pinned and top aligned lines are drawn where the script says`() {
        val pinned = CaptionCue(
            startMs = 0,
            endMs = 1_000,
            text = "Sign",
            alignment = 5,
            x = 50f,
            y = 50f,
            style = assStyle(alignment = 5),
        )
        val box = render(listOf(pinned))

        assertTrue(!box.empty(), "the pinned line was painted")
        assertTrue(kotlin.math.abs(box.centreX - 640.0) < 40.0, "centred on \\pos (x=${box.centreX})")
        assertTrue(kotlin.math.abs(box.centreY - 400.0) < 40.0, "centred on \\pos (y=${box.centreY})")

        val top = CaptionCue(0, 1_000, "Top note", alignment = 8, style = assStyle(alignment = 8))
        val topBox = render(listOf(top))
        assertTrue(topBox.top < 120, "a top-aligned line stays near the top (top=${topBox.top})")
    }

    @Test
    fun `the desktop settings lift and shift every line`() {
        val cue = CaptionCue(0, 1_000, "Moved line", alignment = 2, style = assStyle())
        val base = render(listOf(cue))

        val lifted = render(listOf(cue), settings = CaptionSettings(offsetYPercent = 20f))
        assertTrue(!lifted.empty(), "the lifted line was painted")
        assertTrue(lifted.bottom < base.bottom - 40, "the line moved up (base=${base.bottom} lifted=${lifted.bottom})")
        assertTrue(kotlin.math.abs(lifted.centreX - base.centreX) < 5.0, "it moved straight up")

        val shifted = render(listOf(cue), settings = CaptionSettings(offsetXPercent = 20f))
        assertTrue(shifted.left > base.left + 100, "the line moved right (base=${base.left} shifted=${shifted.left})")
        assertTrue(kotlin.math.abs(shifted.bottom - base.bottom) < 3, "it stayed on its own row")
    }

    @Test
    fun `the colour picked on the desktop replaces the file's`() {
        val cue = CaptionCue(0, 1_000, "Recoloured", alignment = 2, style = assStyle())
        val image = paint(listOf(cue), CaptionSettings(textColor = 0xFF00FFFF.toInt()))

        var cyan = 0
        for (y in 0 until image.height) {
            for (x in 0 until image.width) {
                val pixel = image.getRGB(x, y)
                if ((pixel ushr 24) > 200 && (pixel and 0xFFFFFF) == 0x00FFFF) cyan++
            }
        }
        assertTrue(cyan > 100, "the line is painted in the chosen colour (pixels=$cyan)")
    }

    /** Pixels painted over the preview's plain backdrop, between two rows. */
    private fun painted(image: BufferedImage, fromRow: Int, toRow: Int): Int {
        var count = 0
        for (y in fromRow until toRow) {
            val backdrop = image.getRGB(1, y)
            for (x in 0 until image.width) {
                if (image.getRGB(x, y) != backdrop) count++
            }
        }
        return count
    }

    @Test
    fun `the preview draws a sign at the top and dialogue at the bottom`() {
        val image = CaptionPreview.render(CaptionSettings())

        assertTrue(painted(image, 0, image.height / 5) > 50, "the sign is near the top")
        assertTrue(painted(image, image.height * 4 / 5, image.height) > 100, "dialogue is at the bottom")
        assertTrue(painted(image, image.height * 2 / 5, image.height * 3 / 5) < 20, "the middle stays clear")
    }

    @Test
    fun `the preview follows the size, position and colour chosen here`() {
        val base = CaptionPreview.render(CaptionSettings())
        val recoloured = CaptionPreview.render(CaptionSettings(textColor = 0xFF00FFFF.toInt()))

        fun cyanPixels(image: BufferedImage): Int {
            var count = 0
            for (y in 0 until image.height) {
                for (x in 0 until image.width) {
                    if ((image.getRGB(x, y) and 0xFFFFFF) == 0x00FFFF) count++
                }
            }
            return count
        }

        assertTrue(cyanPixels(recoloured) > cyanPixels(base) + 100, "the chosen colour is used")

        val lifted = CaptionPreview.render(CaptionSettings(offsetYPercent = 15f))
        val baseBottom = (base.height - 1 downTo 0).first { y -> painted(base, y, y + 1) > 0 }
        val liftedBottom = (lifted.height - 1 downTo 0).first { y -> painted(lifted, y, y + 1) > 0 }
        assertTrue(liftedBottom < baseBottom - 20, "lifted dialogue ends higher (base=$baseBottom lifted=$liftedBottom)")

        val bigger = CaptionPreview.render(CaptionSettings(scale = 1.6f))
        assertTrue(
            painted(bigger, bigger.height * 4 / 5, bigger.height) >
                painted(base, base.height * 4 / 5, base.height) * 1.3,
            "a larger scale paints more pixels",
        )
    }

    @Test
    fun `flat captions follow the phone position and style`() {
        val cue = CaptionCue(0, 1_000, "SubRip line")
        val phone = CaptionStyle(fontSize = 48, textColor = 0xFFFFFF00.toInt(), outlineSize = 0)
        val box = render(listOf(cue), style = phone, aspect = null)

        assertTrue(!box.empty(), "the line was painted")
        assertTrue(box.bottom > 720, "a flat line sits at the bottom (bottom=${box.bottom})")
        assertTrue(box.centreX in 560.0..720.0, "flat lines are centred (x=${box.centreX})")
    }
}
