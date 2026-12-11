package app.anikku.desktop.player

/** A subtitle file to load with the stream; [selected] is the one the phone had turned on. */
data class PlayerSubtitle(
    val url: String,
    val lang: String = "",
    val selected: Boolean = false,
)

/** An audio file to load with the stream; [selected] is the one the phone was playing. */
data class PlayerAudio(
    val url: String,
    val lang: String = "",
    val selected: Boolean = false,
)

/** A caption track libvlc knows about, listed by the desktop's caption selector. */
data class CaptionTrack(
    val id: Int,
    val label: String,
)

/**
 * An audio track libvlc knows about, listed by the desktop's audio selector.
 *
 * [lang] is the bare language when one can be told ("English", "eng"), so the choice can be
 * remembered per series and matched against another episode's tracks.
 */
data class AudioTrack(
    val id: Int,
    val label: String,
    val lang: String = "",
)

/**
 * Whether an audio track is the dub [wanted], remembered from an earlier episode of the series.
 *
 * Neither side is canonical: libvlc says "English" where a source says "eng", and a track is
 * labelled "Track 1 - [English]". A substring in either direction covers all of them.
 */
internal fun dubMatches(candidate: String, wanted: String): Boolean {
    val a = candidate.trim().lowercase()
    val b = wanted.trim().lowercase()
    if (a.isEmpty() || b.isEmpty()) return false
    return a == b || a.contains(b) || b.contains(a)
}

/** What the player screen should open, either a local episode or a stream cast from the phone. */
data class PlayerRequest(
    val title: String,
    val subtitle: String,
    val mrl: String,
    val seriesId: String? = null,
    val episodeKey: String? = null,
    val startPositionMs: Long = 0L,
    val headers: Map<String, String> = emptyMap(),
    /** Captions to load with the stream, mirroring the phone's selection. */
    val subtitles: List<PlayerSubtitle> = emptyList(),
    /** Audio files to load with the stream, for sources that keep the audio apart. */
    val audio: List<PlayerAudio> = emptyList(),
    /**
     * Dub this series was last watched in, selected once libvlc lists the stream's own audio
     * tracks. Sources that keep the audio apart carry the choice on [audio] instead.
     */
    val preferredAudio: String? = null,
    /** How the phone draws its captions, so the cast looks the same here. */
    val captionStyle: CaptionStyle = CaptionStyle(),
    /** Casts jump straight to the mirrored position instead of asking. */
    val askResume: Boolean = true,
    /** For casts: the phone's library entry, so progress made here goes back to it. */
    val remoteSeries: String? = null,
    val remoteEpisodeNumber: Int? = null,
    /**
     * Unique per cast, so casting the same episode twice restarts playback instead of being
     * treated as the request that is already open.
     */
    val castToken: Long = 0L,
)
