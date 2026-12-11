package app.anikku.desktop.data

import kotlinx.serialization.Serializable

/**
 * Watch progress pushed by the Android app.
 *
 * Android does not know about the file paths on this machine, so entries are matched on the
 * series title plus the episode number instead.
 */
@Serializable
data class RemoteProgress(
    val series: String = "",
    val episodeNumber: Int? = null,
    val episodeTitle: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val watched: Boolean = false,
    val updatedAt: Long = 0L,
    /** Stream the phone played this episode from, so this machine can start it by itself. */
    val url: String = "",
    /** Headers that stream needs, such as a `Referer` or `User-Agent`. */
    val headers: Map<String, String> = emptyMap(),
) {
    val key: String
        get() = syncKey(series, episodeNumber)
}

/** A subtitle file the phone is using, so the stream here can show the same captions. */
@Serializable
data class CastSubtitle(
    val url: String = "",
    val lang: String = "",
    /** The track selected in the phone's player. */
    val selected: Boolean = false,
)

/**
 * An audio file the phone plays next to the video; [selected] is the track it has switched on.
 *
 * Anime sources often serve a silent video plus the audio as its own file, so a cast without this
 * plays with no sound.
 */
@Serializable
data class CastAudio(
    val url: String = "",
    val lang: String = "",
    val selected: Boolean = false,
)

/**
 * How the phone draws captions, taken from its player settings.
 *
 * The fields mirror the mpv options the phone writes, so a cast looks the same on this machine.
 */
@Serializable
data class CastSubtitleStyle(
    val fontSize: Int = 55,
    val fontScale: Float = 1f,
    val textColor: Int = 0xFFFFFFFF.toInt(),
    val backgroundColor: Int = 0,
    val outlineColor: Int = 0xFF000000.toInt(),
    val outlineSize: Int = 3,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val fontFamily: String = "Sans Serif",
    val position: Int = 100,
    val shadowOffset: Int = 0,
)

/** A player request sent from the Android app: play this stream here, from [positionMs]. */
@Serializable
data class CastRequest(
    val series: String = "",
    val episodeNumber: Int? = null,
    val episodeTitle: String = "",
    val url: String = "",
    /** The content type the phone's cast built for this stream. */
    val contentType: String = "video/mp4",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val headers: Map<String, String> = emptyMap(),
    val subtitles: List<CastSubtitle> = emptyList(),
    /** Audio files the phone plays next to the video, for sources that keep them apart. */
    val audio: List<CastAudio> = emptyList(),
    val subtitleStyle: CastSubtitleStyle? = null,
)

/**
 * Where the phone is mirroring its screen to, if it is.
 *
 * The phone announces this when it starts or stops sharing, so the desktop can show the mirror
 * without an address being typed on either side.
 */
@Serializable
data class MirrorState(
    val active: Boolean = false,
    val url: String = "",
    val updatedAt: Long = 0L,
)

/** What the phone's cast controls show while this machine is the cast target. */
@Serializable
data class CastStatus(
    val active: Boolean = false,
    val playing: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val title: String = "",
    val subtitle: String = "",
    val error: String? = null,
)

/** A command from the phone's cast controls; [value] carries a seek position or a volume. */
@Serializable
data class CastControl(
    val action: String = "",
    val value: Long = 0L,
)

/**
 * A cast this machine played, kept so the library can offer it again later.
 *
 * [cast] carries the stream the phone sent, including its URL, headers and captions, so resuming
 * does not need the phone to be casting again.
 */
@Serializable
data class CastResume(
    val cast: CastRequest = CastRequest(),
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val updatedAt: Long = 0L,
) {
    /** Same key as [RemoteProgress], so a cast and the phone's entry for it stay in step. */
    val key: String
        get() = syncKey(cast.series, cast.episodeNumber)

    val fraction: Float
        get() = if (durationMs <= 0) 0f else (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)

    /** Below the resume threshold there is nothing to continue; at 90 % and up it is watched. */
    val resumable: Boolean
        get() = cast.url.isNotBlank() && positionMs >= RESUME_THRESHOLD_MS && fraction < 0.9f
}

private val WHITESPACE = Regex("""\s+""")

/** Stable key for an episode across devices: normalised series title plus episode number. */
fun syncKey(series: String, episodeNumber: Int?): String {
    val normalized = series.trim().lowercase().replace(WHITESPACE, " ")
    return "$normalized|${episodeNumber ?: -1}"
}

/** Keeps the newest entry per key, so a late retry never rewinds progress. */
fun mergeRemoteProgress(
    existing: Map<String, RemoteProgress>,
    incoming: List<RemoteProgress>,
): Map<String, RemoteProgress> {
    val merged = existing.toMutableMap()
    incoming
        .filter { it.series.isNotBlank() || it.episodeNumber != null }
        .forEach { entry ->
            val current = merged[entry.key]
            if (current == null || entry.updatedAt >= current.updatedAt) {
                merged[entry.key] = entry
            }
        }
    return merged
}
