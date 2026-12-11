package app.anikku.desktop.player

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CaptionFileTest {
    @Test
    fun `reads subrip cues`() {
        val cues = CaptionFile.parseText(
            """
            1
            00:00:01,000 --> 00:00:03,500
            Here's something to consider.

            2
            00:00:04,000 --> 00:00:06,000
            <i>Second line</i>
            """.trimIndent(),
        )

        assertEquals(2, cues.size)
        assertEquals(CaptionCue(1_000, 3_500, "Here's something to consider."), cues[0])
        assertEquals("Second line", cues[1].text)
        assertEquals("Second line", CaptionFile.textAt(cues, 5_000))
        assertNull(CaptionFile.textAt(cues, 3_800))
    }

    @Test
    fun `reads webvtt times`() {
        val cues = CaptionFile.parseText(
            """
            WEBVTT

            00:00:00.500 --> 00:00:02.000 align:start
            Caption text
            """.trimIndent(),
        )

        assertEquals(1, cues.size)
        assertEquals(500, cues[0].startMs)
        assertEquals(2_000, cues[0].endMs)
    }

    @Test
    fun `reads ass dialogue and skips drawings`() {
        val cues = CaptionFile.parseText(
            """
            [Script Info]
            PlayResX: 1920

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:10.00,0:00:12.00,Sign,,0,0,0,,{\p1}m 12 10 l 226 10{\p0}
            Dialogue: 53,0:00:10.26,0:00:12.14,Default,,0,0,0,,{\i1}Communication disorders.
            """.trimIndent(),
        )

        assertEquals(1, cues.size)
        assertEquals(10_260, cues[0].startMs)
        assertEquals("Communication disorders.", cues[0].text)
    }

    @Test
    fun `keeps ass placement and alignment`() {
        val cues = CaptionFile.parseText(
            """
            [Script Info]
            PlayResX: 1920
            PlayResY: 1080

            [V4+ Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
            Style: Default,Arial,60,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,3,0,2,10,10,10,1
            Style: Note,Arial,60,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,3,0,8,10,10,10,1

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,Bottom line
            Dialogue: 0,0:00:01.00,0:00:03.00,Note,,0,0,0,,Top note
            Dialogue: 0,0:00:04.00,0:00:06.00,Default,,0,0,0,,{\an7\pos(192,540)}Pinned line
            """.trimIndent(),
        )

        assertEquals(3, cues.size)
        // Dialogue keeps the style's bottom-centre alignment.
        assertEquals(2, cues[0].alignment)
        assertNull(cues[0].x)
        // A sign keeps its own top-left alignment.
        assertEquals(8, cues[1].alignment)
        // A pinned line carries its position in percent of the script's canvas.
        val pinned = cues[2]
        assertEquals(7, pinned.alignment)
        assertEquals(10.0, pinned.x!!.toDouble(), 0.01)
        assertEquals(50.0, pinned.y!!.toDouble(), 0.01)
    }

    @Test
    fun `reads the whole ass style and its inline overrides`() {
        val cues = CaptionFile.parseText(
            """
            [Script Info]
            PlayResX: 1920
            PlayResY: 1080

            [V4+ Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
            Style: Default,Arial,64,&H0000FFFF,&H000000FF,&H00202020,&H80000000,-1,0,0,0,100,100,0,0,3,4,2,2,20,30,40,1

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,Plain line
            Dialogue: 1,0:00:01.00,0:00:03.00,Default,,10,10,0,,{\fs72\c&H0000FF&\b1}Shouted line
            """.trimIndent(),
        )

        val style = cues.first { it.text == "Plain line" }.style!!
        // ASS colours are &HAABBGGRR, written yellow here and packed back as ARGB.
        assertEquals(0xFFFFFF00.toInt(), style.primaryColor)
        assertEquals(0xFF202020.toInt(), style.outlineColor)
        assertEquals(0x7F000000, style.backColor)
        assertEquals("Arial", style.fontName)
        assertEquals(64f, style.fontSize)
        assertEquals(true, style.bold)
        assertEquals(3, style.borderStyle)
        assertEquals(4f, style.outline)
        assertEquals(2f, style.shadow)
        assertEquals(40f, style.marginVertical)
        assertEquals(30f, style.marginRight)

        // Tags at the start of a line change that line only.
        val shouted = cues.first { it.text == "Shouted line" }
        assertEquals(72f, shouted.style!!.fontSize)
        assertEquals(0xFFFF0000.toInt(), shouted.style!!.primaryColor)
        assertEquals(1, shouted.layer)
    }

    @Test
    fun `keeps every line of a typeset frame`() {
        val cues = listOf(
            CaptionCue(0, 3_000, "dialogue", alignment = 2),
            CaptionCue(0, 3_000, "sign", alignment = 8, layer = 1),
            CaptionCue(5_000, 6_000, "later", alignment = 2),
        )

        assertEquals(listOf("dialogue", "sign"), CaptionFile.cuesAt(cues, 1_500).map { it.text })
        assertEquals(listOf("later"), CaptionFile.cuesAt(cues, 5_500).map { it.text })
        assertEquals(0, CaptionFile.cuesAt(cues, 4_000).size)
    }

    @Test
    fun `keeps overlapping lines readable`() {
        val cues = listOf(
            CaptionCue(0, 2_000, "first"),
            CaptionCue(1_000, 3_000, "second"),
        )

        assertEquals("first", CaptionFile.textAt(cues, 900))
        assertEquals("second", CaptionFile.textAt(cues, 1_500))
        assertNull(CaptionFile.textAt(cues, 3_100))
    }
}
