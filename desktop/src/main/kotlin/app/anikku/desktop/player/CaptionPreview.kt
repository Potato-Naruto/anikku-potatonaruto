package app.anikku.desktop.player

import java.awt.Color
import java.awt.GradientPaint
import java.awt.image.BufferedImage

/**
 * Draws a still of the captions for the settings screen.
 *
 * Nothing is approximated: the same [CaptionPanel] that paints over the video paints a sample
 * dialogue line and a sample typeset sign into an image, so the preview shows exactly what a cast
 * will look like with the current size, position and colour.
 */
object CaptionPreview {
    /** Preview canvas; 16:9 so it maps onto the settings box without cropping. */
    const val WIDTH = 800
    const val HEIGHT = 450

    const val SAMPLE_DIALOGUE = "We leave before the first train."
    const val SAMPLE_SIGN = "Episode 3 · Departure"

    /**
     * The lines shown in the preview: a bottom-centred dialogue line and a top-centred sign, the
     * two placements an anime script uses, both with a normal ASS style.
     */
    fun sampleCues(): List<CaptionCue> = listOf(
        CaptionCue(
            startMs = 0,
            endMs = PREVIEW_MS,
            text = SAMPLE_SIGN,
            alignment = 8,
            style = signStyle(),
        ),
        CaptionCue(
            startMs = 0,
            endMs = PREVIEW_MS,
            text = SAMPLE_DIALOGUE,
            alignment = 2,
            style = dialogueStyle(),
        ),
    )

    /**
     * Paints the sample frame at [width] × [height].
     *
     * [style] is the caption look the phone last sent, so the preview keeps the phone's own
     * colours while [settings] adds this machine's size, position and colour on top.
     */
    fun render(
        settings: CaptionSettings,
        style: CaptionStyle = CaptionStyle(),
        width: Int = WIDTH,
        height: Int = HEIGHT,
    ): BufferedImage {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        try {
            // A plain dark picture instead of a video frame: the cast may not be playing while the
            // settings are open, and flat contrast is the honest way to judge a colour.
            graphics.paint = GradientPaint(
                0f,
                0f,
                Color(0x1F2A38),
                0f,
                height.toFloat(),
                Color(0x0A0F15),
            )
            graphics.fillRect(0, 0, width, height)
            val panel = CaptionPanel()
            panel.style = style
            panel.settings = settings
            panel.videoAspect = width.toDouble() / height.toDouble()
            panel.cues = sampleCues()
            panel.setSize(width, height)
            panel.paint(graphics)
        } finally {
            graphics.dispose()
        }
        return image
    }

    /** Dialogue: white, outlined, sitting above the bottom edge like a normal subtitle. */
    private fun dialogueStyle() = AssStyle(
        fontName = "Sans Serif",
        fontSize = 58f,
        primaryColor = 0xFFFFFFFF.toInt(),
        outlineColor = 0xFF000000.toInt(),
        outline = 3f,
        alignment = 2,
        marginLeft = 110f,
        marginRight = 110f,
        marginVertical = 66f,
        playResX = 1920f,
        playResY = 1080f,
    )

    /** Sign: amber and bold at the top, the way a title card is typeset. */
    private fun signStyle() = AssStyle(
        fontName = "Sans Serif",
        fontSize = 52f,
        primaryColor = 0xFFFFC94A.toInt(),
        outlineColor = 0xFF000000.toInt(),
        bold = true,
        outline = 3f,
        alignment = 8,
        marginLeft = 110f,
        marginRight = 110f,
        marginVertical = 64f,
        playResX = 1920f,
        playResY = 1080f,
    )

    private const val PREVIEW_MS = 10_000L
}
