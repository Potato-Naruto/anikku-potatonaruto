package app.anikku.desktop.player

import java.awt.Component

/**
 * Which playback engine the desktop player uses.
 *
 * [BuiltIn] decodes with FFmpeg inside the app, so nothing has to be installed and the audio of a
 * cast is kept in step with the picture. [Vlc] is the older libvlc surface, kept because it is the
 * one that has been running on machines where FFmpeg misbehaves.
 */
enum class PlayerEngine(val key: String, val title: String) {
    BuiltIn("ffmpeg", "Built-in (FFmpeg)"),
    Vlc("vlc", "VLC (libvlc)"),
    ;

    companion object {
        fun from(key: String?): PlayerEngine = entries.firstOrNull { it.key == key } ?: BuiltIn
    }
}

/**
 * One in-app player, whichever engine is behind it.
 *
 * The player screen, the cast controls the phone drives and the caption overlay only ever talk to
 * this interface, so an engine can be swapped without the rest of the app knowing.
 */
interface DesktopPlayer {
    /** AWT component the engine paints into; handed to Compose through a `SwingPanel`. */
    val surface: Component

    val positionMs: Long
    val durationMs: Long
    val playing: Boolean
    val finished: Boolean

    /** Message shown in the control bar when playback failed. */
    val errorMessage: String?
    val errorDetail: String?
    val canRetry: Boolean

    val audioTracks: List<AudioTrack>
    val selectedAudioId: Int
    val captionTracks: List<CaptionTrack>
    val selectedCaptionId: Int

    fun open(
        mrl: String,
        startPositionMs: Long,
        headers: Map<String, String>,
        subtitles: List<PlayerSubtitle>,
        style: CaptionStyle,
        settings: CaptionSettings,
        audio: List<PlayerAudio>,
        preferredAudio: String?,
    )

    fun togglePlayPause()
    fun seekTo(positionMs: Long)
    fun setVolume(percent: Int)
    fun selectAudio(id: Int)
    fun selectCaption(id: Int)
    fun turnCaptionsOff()
    fun refreshAudio()
    fun refreshCaptions()
    fun applyCaptionSettings(settings: CaptionSettings)
    fun retry()
    fun release()
}

/** Creates the player for the engine in the settings, falling back to the other one. */
object DesktopPlayers {
    fun create(engine: PlayerEngine): DesktopPlayer? = when (engine) {
        PlayerEngine.BuiltIn -> FfmpegDesktopPlayer.createOrNull() ?: VlcDesktopPlayer.createOrNull()
        PlayerEngine.Vlc -> VlcDesktopPlayer.createOrNull() ?: FfmpegDesktopPlayer.createOrNull()
    }
}
