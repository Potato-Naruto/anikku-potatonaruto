package app.anikku.desktop.player

import java.io.File

/**
 * One timed caption line, in milliseconds from the start of the episode.
 *
 * [alignment], [x] and [y] carry what an ASS/SSA file says about where its line belongs: the
 * author's alignment (1–9, keypad order) and, for pinned lines, a position in percent of the
 * picture. Flat formats such as SRT leave them at zero, so the player falls back to the phone's
 * caption position for those. [style] is the file's own styling for the line, which is what makes
 * a typeset sign look different from dialogue.
 */
data class CaptionCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val alignment: Int = 0,
    val x: Float? = null,
    val y: Float? = null,
    val style: AssStyle? = null,
    /** Draw order inside a frame: a sign written on a higher layer covers dialogue below it. */
    val layer: Int = 0,
)

/**
 * One ASS/SSA style, as written in the file's `[V4+ Styles]` section.
 *
 * Sizes and margins stay in script pixels, measured against the canvas the author wrote for
 * ([playResX] × [playResY]), so the player scales them with the picture instead of the window.
 * Colours are packed ARGB with ASS's inverted alpha already converted.
 */
data class AssStyle(
    val fontName: String = "",
    val fontSize: Float = 60f,
    val primaryColor: Int = 0xFFFFFFFF.toInt(),
    val outlineColor: Int = 0xFF000000.toInt(),
    val backColor: Int = 0xFF000000.toInt(),
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    /** 1 = outline and shadow behind the glyphs, 3 = an opaque box behind the whole line. */
    val borderStyle: Int = 1,
    val outline: Float = 2f,
    val shadow: Float = 0f,
    val alignment: Int = 2,
    val marginLeft: Float = 10f,
    val marginRight: Float = 10f,
    val marginVertical: Float = 10f,
    val scaleX: Float = 100f,
    val scaleY: Float = 100f,
    val playResX: Float = 1920f,
    val playResY: Float = 1080f,
)

/**
 * Reads the caption file a cast sent, so the player can draw its lines over the video.
 *
 * libvlc lists an attached caption file as a selected track but does not paint it into the
 * embedded video surface on Windows, so the lines are parsed here instead of relying on it.
 * SRT, WebVTT and ASS/SSA are understood; anything else yields no lines rather than failing.
 */
object CaptionFile {
    /** How much of one line is kept: typeset ASS lines can carry a whole screen of text. */
    private const val MAX_LINE_LENGTH = 220

    private val OVERRIDE_BLOCK = Regex("""\{[^}]*}""")
    private val ALIGNMENT_TAG = Regex("""\\an(\d)""")
    private val POSITION_TAG = Regex("""\\pos\(\s*(-?[\d.]+)\s*,\s*(-?[\d.]+)\s*\)""")

    /** `\move(x1,y1,x2,y2,...)`: where a moving sign starts, which is all a static frame needs. */
    private val MOVE_TAG = Regex("""\\move\(\s*(-?[\d.]+)\s*,\s*(-?[\d.]+)""")
    private val FONT_SIZE_TAG = Regex("""\\fs(\d+(?:\.\d+)?)""")
    private val FONT_NAME_TAG = Regex("""\\fn([^\\}]*)""")
    private val PRIMARY_TAG = Regex("""\\1?c&H([0-9A-Fa-f]+)&?""")
    private val BOLD_TAG = Regex("""\\b(\d)""")
    private val ITALIC_TAG = Regex("""\\i(\d)""")
    private val UNDERLINE_TAG = Regex("""\\u(\d)""")
    private val OUTLINE_TAG = Regex("""\\bord(\d+(?:\.\d+)?)""")
    private val SHADOW_TAG = Regex("""\\shad(\d+(?:\.\d+)?)""")

    fun parse(file: File): List<CaptionCue> = runCatching {
        parseText(file.readText(Charsets.UTF_8).removePrefix("\uFEFF"))
    }.getOrDefault(emptyList())

    fun parseText(text: String): List<CaptionCue> {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val cues = if (normalized.contains("[Events]") || normalized.contains("Dialogue:")) {
            parseAss(normalized)
        } else {
            parseSubRip(normalized)
        }
        return cues.sortedBy { it.startMs }
    }

    /** The line to show at [positionMs], or null when no cue covers it. */
    fun textAt(cues: List<CaptionCue>, positionMs: Long): String? = cueAt(cues, positionMs)?.text

    /** The whole cue at [positionMs], including where an ASS file wants it drawn. */
    fun cueAt(cues: List<CaptionCue>, positionMs: Long): CaptionCue? = cuesAt(cues, positionMs).lastOrNull()

    /**
     * Every cue covering [positionMs], in the order a subtitle renderer draws them.
     *
     * ASS files show several lines at once — dialogue plus a sign, or two speakers — so the player
     * draws them all rather than only the newest one.
     */
    fun cuesAt(cues: List<CaptionCue>, positionMs: Long): List<CaptionCue> {
        if (cues.isEmpty()) return emptyList()
        // Binary search on the start time, then walk back over overlapping typeset lines.
        var low = 0
        var high = cues.lastIndex
        var found = -1
        while (low <= high) {
            val middle = (low + high) / 2
            if (cues[middle].startMs <= positionMs) {
                found = middle
                low = middle + 1
            } else {
                high = middle - 1
            }
        }
        if (found < 0) return emptyList()
        val active = mutableListOf<CaptionCue>()
        var index = found
        var steps = 0
        // Bounded by time and by steps: a single dialogue line can run longer than the window.
        while (index >= 0 && steps < OVERLAP_STEPS && positionMs - cues[index].startMs <= OVERLAP_WINDOW_MS) {
            val cue = cues[index]
            if (positionMs < cue.endMs) active += cue
            index--
            steps++
        }
        return active.sortedWith(compareBy({ it.layer }, { it.startMs }))
    }

    /**
     * SRT and WebVTT: blocks separated by blank lines, the timing line marked by `-->`.
     * VTT also allows cue identifiers and `HH:MM:SS.mmm` times, both handled here.
     */
    private fun parseSubRip(text: String): List<CaptionCue> = text
        .split(Regex("\n{2,}"))
        .mapNotNull { block ->
            val lines = block.trim().lines()
            val timing = lines.indexOfFirst { it.contains("-->") }
            if (timing < 0) return@mapNotNull null
            val times = lines[timing].split("-->")
            if (times.size != 2) return@mapNotNull null
            val start = parseTime(times[0]) ?: return@mapNotNull null
            val end = parseTime(times[1]) ?: return@mapNotNull null
            val body = lines.drop(timing + 1)
                .joinToString("\n") { line -> line.replace(Regex("<[^>]*>"), "") }
                .trim()
                .take(MAX_LINE_LENGTH)
            if (body.isEmpty() || end <= start) null else CaptionCue(start, end, body)
        }

    /**
     * ASS/SSA: `Dialogue: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text`.
     *
     * The line keeps its own alignment, pinned position and style, because an ASS file places its
     * dialogue along the bottom and its signs anywhere on the picture. Drawing lines (`{\p1}`
     * shapes) are skipped because their payload is vector commands, not text.
     */
    private fun parseAss(text: String): List<CaptionCue> {
        val (playResX, playResY) = assResolution(text)
        val styles = assStyles(text, playResX, playResY)
        return text.lineSequence()
            .filter { it.startsWith("Dialogue:") }
            .mapNotNull { line ->
                val fields = line.removePrefix("Dialogue:").split(',', limit = 10)
                if (fields.size < 10) return@mapNotNull null
                val raw = fields[9]
                if (raw.contains("{\\p")) return@mapNotNull null
                val start = parseAssTime(fields[1]) ?: return@mapNotNull null
                val end = parseAssTime(fields[2]) ?: return@mapNotNull null
                val styled = styles[fields[3].trim()]?.let { style -> applyOverrideTags(style, raw) }
                // A style's margin can be overridden per line, in script pixels; zero means "use it".
                val styledWithMargins = styled?.let { style ->
                    style.copy(
                        marginLeft = assMargin(fields[5], style.marginLeft),
                        marginRight = assMargin(fields[6], style.marginRight),
                        marginVertical = assMargin(fields[7], style.marginVertical),
                    )
                }
                val alignment = ALIGNMENT_TAG.find(raw)?.groupValues?.get(1)?.toIntOrNull()
                    ?: styledWithMargins?.alignment
                    ?: 0
                val position = POSITION_TAG.find(raw) ?: MOVE_TAG.find(raw)
                val x = position?.groupValues?.get(1)?.toFloatOrNull()
                    ?.let { percentOf(it, playResX) }
                val y = position?.groupValues?.get(2)?.toFloatOrNull()
                    ?.let { percentOf(it, playResY) }
                val body = raw
                    .replace(OVERRIDE_BLOCK, "")
                    .replace("\\N", "\n")
                    .replace("\\n", "\n")
                    .replace("\\h", " ")
                    .trim()
                    .take(MAX_LINE_LENGTH)
                if (body.isEmpty() || end <= start) {
                    null
                } else {
                    CaptionCue(
                        startMs = start,
                        endMs = end,
                        text = body,
                        alignment = alignment,
                        x = x,
                        y = y,
                        style = styledWithMargins,
                        layer = fields[0].trim().toIntOrNull() ?: 0,
                    )
                }
            }
            .toList()
    }

    /** Per-line margin override from a dialogue's `MarginL`/`MarginR`/`MarginV` column. */
    private fun assMargin(value: String, fallback: Float): Float =
        value.trim().toFloatOrNull()?.takeIf { it > 0f } ?: fallback

    /**
     * Applies the styling tags written at the start of a line — `\fs`, `\fn`, `\c`, `\b`, `\i`,
     * `\u`, `\bord`, `\shad` — so a line that changes colour or font is drawn that way instead of
     * being flattened into its style's defaults.
     */
    private fun applyOverrideTags(style: AssStyle, raw: String): AssStyle {
        val override = raw.substringBefore('}').takeIf { it.startsWith("{") } ?: return style
        return style.copy(
            fontSize = FONT_SIZE_TAG.find(override)?.groupValues?.get(1)?.toFloatOrNull() ?: style.fontSize,
            fontName = FONT_NAME_TAG.find(override)?.groupValues?.get(1)?.trim()
                ?.takeIf(String::isNotEmpty) ?: style.fontName,
            primaryColor = PRIMARY_TAG.find(override)?.groupValues?.get(1)?.let(::assColor)
                ?: style.primaryColor,
            bold = BOLD_TAG.find(override)?.groupValues?.get(1)?.let { it == "1" } ?: style.bold,
            italic = ITALIC_TAG.find(override)?.groupValues?.get(1)?.let { it == "1" } ?: style.italic,
            underline = UNDERLINE_TAG.find(override)?.groupValues?.get(1)?.let { it == "1" }
                ?: style.underline,
            outline = OUTLINE_TAG.find(override)?.groupValues?.get(1)?.toFloatOrNull() ?: style.outline,
            shadow = SHADOW_TAG.find(override)?.groupValues?.get(1)?.toFloatOrNull() ?: style.shadow,
        )
    }

    /**
     * Every named style in the file's `[V4+ Styles]` (or `[V4 Styles]`) section.
     *
     * The column order is read from the section's own `Format:` line, because encoder versions
     * differ — this way an extra or missing column cannot shift the values that matter.
     */
    private fun assStyles(text: String, playResX: Float, playResY: Float): Map<String, AssStyle> {
        val styles = mutableMapOf<String, AssStyle>()
        var inStyles = false
        var format = emptyList<String>()
        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            when {
                line.startsWith("[") -> {
                    inStyles = line.contains("Styles]", ignoreCase = true)
                    format = emptyList()
                }

                inStyles && line.startsWith("Format:") ->
                    format = line.removePrefix("Format:").split(',').map(String::trim)

                inStyles && line.startsWith("Style:") && format.isNotEmpty() -> {
                    val values = line.removePrefix("Style:").split(',')
                    fun field(name: String): String? {
                        val index = format.indexOfFirst { it.equals(name, ignoreCase = true) }
                        return values.getOrNull(index)?.trim()
                    }
                    val name = field("Name") ?: return@forEach
                    styles[name] = AssStyle(
                        fontName = field("Fontname").orEmpty(),
                        fontSize = field("Fontsize")?.toFloatOrNull() ?: 60f,
                        primaryColor = field("PrimaryColour")?.let(::assColor) ?: 0xFFFFFFFF.toInt(),
                        outlineColor = field("OutlineColour")?.let(::assColor) ?: 0xFF000000.toInt(),
                        backColor = field("BackColour")?.let(::assColor) ?: 0xFF000000.toInt(),
                        bold = field("Bold")?.let { it.toIntOrNull() == -1 || it == "1" } ?: false,
                        italic = field("Italic")?.let { it.toIntOrNull() == -1 || it == "1" } ?: false,
                        underline = field("Underline")?.let { it.toIntOrNull() == -1 || it == "1" }
                            ?: false,
                        borderStyle = field("BorderStyle")?.toIntOrNull() ?: 1,
                        outline = field("Outline")?.toFloatOrNull() ?: 2f,
                        shadow = field("Shadow")?.toFloatOrNull() ?: 0f,
                        alignment = field("Alignment")?.toIntOrNull() ?: 2,
                        marginLeft = field("MarginL")?.toFloatOrNull() ?: 10f,
                        marginRight = field("MarginR")?.toFloatOrNull() ?: 10f,
                        marginVertical = field("MarginV")?.toFloatOrNull() ?: 10f,
                        scaleX = field("ScaleX")?.toFloatOrNull() ?: 100f,
                        scaleY = field("ScaleY")?.toFloatOrNull() ?: 100f,
                        playResX = playResX,
                        playResY = playResY,
                    )
                }
            }
        }
        return styles
    }

    /**
     * `&HAABBGGRR` or `&HBBGGRR`, the colour syntax ASS uses, packed into ARGB.
     *
     * ASS measures alpha the other way round (00 is fully opaque), and some files write the value
     * as a signed decimal instead of hex, so both are handled.
     */
    private fun assColor(raw: String): Int? {
        val trimmed = raw.trim()
        val hex = trimmed.removePrefix("&H").removePrefix("&h").trimEnd('&')
        val value = hex.toLongOrNull(16) ?: return null
        val packed = value.toInt()
        val alpha = (packed ushr 24) and 0xFF
        val blue = (packed ushr 16) and 0xFF
        val green = (packed ushr 8) and 0xFF
        val red = packed and 0xFF
        return ((0xFF - alpha) shl 24) or (red shl 16) or (green shl 8) or blue
    }

    /** `PlayResX`/`PlayResY`, the coordinate space the file's sizes and `\pos` values use. */
    private fun assResolution(text: String): Pair<Float, Float> {
        var width = DEFAULT_PLAY_RES_X
        var height = DEFAULT_PLAY_RES_Y
        text.lineSequence().forEach { line ->
            val trimmed = line.trim()
            when {
                trimmed.startsWith("PlayResX:") ->
                    width = trimmed.substringAfter(':').trim().toFloatOrNull() ?: width

                trimmed.startsWith("PlayResY:") ->
                    height = trimmed.substringAfter(':').trim().toFloatOrNull() ?: height
            }
        }
        return width to height
    }

    private fun percentOf(value: Float, extent: Float): Float =
        (value / extent * 100f).coerceIn(0f, 100f)

    /** `HH:MM:SS,mmm`, `HH:MM:SS.mmm` and the optional trailing VTT cue settings. */
    private fun parseTime(value: String): Long? {
        val cleaned = value.trim().substringBefore(' ').replace(',', '.')
        val parts = cleaned.split(':')
        if (parts.size < 3) return null
        val hours = parts[0].toDoubleOrNull() ?: return null
        val minutes = parts[1].toDoubleOrNull() ?: return null
        val seconds = parts[2].toDoubleOrNull() ?: return null
        return ((hours * 3600 + minutes * 60 + seconds) * 1000).toLong().takeIf { it >= 0 }
    }

    /** ASS times are `H:MM:SS.cc`, with centiseconds instead of milliseconds. */
    private fun parseAssTime(value: String): Long? {
        val cleaned = value.trim()
        val parts = cleaned.split(':')
        if (parts.size < 3) return null
        val hours = parts[0].toLongOrNull() ?: return null
        val minutes = parts[1].toLongOrNull() ?: return null
        val seconds = parts[2].toDoubleOrNull() ?: return null
        return ((hours * 3600 + minutes * 60 + seconds) * 1000).toLong().takeIf { it >= 0 }
    }

    /** Typeset cues can overlap a spoken line by many seconds; both are looked back over. */
    private const val OVERLAP_WINDOW_MS = 10_000L

    /** Enough lines to walk back over a busy typeset frame without scanning a whole file. */
    private const val OVERLAP_STEPS = 400

    /** Most anime scripts are written against a 1080p canvas; used when a file omits `PlayRes`. */
    private const val DEFAULT_PLAY_RES_X = 1920f
    private const val DEFAULT_PLAY_RES_Y = 1080f
}
