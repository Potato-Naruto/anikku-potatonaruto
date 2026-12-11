package app.anikku.desktop.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.factory.discovery.NativeDiscovery
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter
import uk.co.caprica.vlcj.player.embedded.EmbeddedMediaPlayer
import java.awt.Canvas
import java.awt.Color
import java.awt.Component
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** VLC has to be installed on the machine; the app never ships libvlc itself. */
object VlcRuntime {
    val available: Boolean by lazy {
        runCatching { NativeDiscovery().discover() }.getOrDefault(false)
    }
}

/**
 * Embedded libvlc playback surface.
 *
 * The AWT [Canvas] VLC renders into is handed to Compose through `SwingPanel`, so the video and
 * the Compose controls share one window instead of opening the system player.
 */
class VlcDesktopPlayer private constructor() : DesktopPlayer {
    private val canvas = Canvas().apply { background = Color.BLACK }
    private var factory: MediaPlayerFactory? = null
    private var mediaPlayer: EmbeddedMediaPlayer? = null

    /** Background thread waiting for the canvas to be displayable before playback starts. */
    private var playWaiter: Thread? = null

    override var positionMs by mutableStateOf(0L)
        private set

    override var durationMs by mutableStateOf(0L)
        private set

    override var playing by mutableStateOf(false)
        private set

    override var finished by mutableStateOf(false)
        private set

    override var errorMessage by mutableStateOf<String?>(null)
        private set

    /** URL and reason behind [errorMessage], so a failed cast can be diagnosed at a glance. */
    override var errorDetail by mutableStateOf<String?>(null)
        private set

    /** True when the last playback failed and can be attempted again. */
    override val canRetry: Boolean
        get() = lastMrl != null

    private var lastMrl: String? = null
    private var lastOptions: List<String> = emptyList()
    private var attempt = 0
    private var watchdog: Thread? = null

    /** Caption track the phone had turned on for this cast; applied once the stream is parsed. */
    private var wantedSubtitle: PlayerSubtitle? = null

    /** Every caption file the cast offered, so the selector can switch between them. */
    private var castSubtitles: List<PlayerSubtitle> = emptyList()

    /** Audio tracks libvlc currently knows about, for the desktop's audio selector. */
    override var audioTracks by mutableStateOf<List<AudioTrack>>(emptyList())
        private set

    /** Id of the audio track on screen, or [AUDIO_TRACK_AUTO] while libvlc picks one itself. */
    override var selectedAudioId by mutableStateOf(AUDIO_TRACK_AUTO)
        private set

    /**
     * The cast's audio files, in the order libvlc was given them.
     *
     * Every dub is attached as an input slave so the selector can switch between them without a
     * reload; a source that serves the audio inside the video leaves this empty.
     */
    @Volatile
    private var castAudio: List<PlayerAudio> = emptyList()

    /** Throttles reading libvlc's audio track list, which is only needed for the selector. */
    @Volatile
    private var lastAudioRefresh = 0L

    /** Dub this series was last watched in, looked for once libvlc lists its audio tracks. */
    @Volatile
    private var wantedAudioLang: String? = null

    /** Set once that dub has been looked for, so a slower player event cannot undo a pick. */
    @Volatile
    private var preferredAudioApplied = false

    /** Caption tracks libvlc currently knows about, for the desktop's caption selector. */
    override var captionTracks by mutableStateOf<List<CaptionTrack>>(emptyList())
        private set

    /** Id of the caption track on screen, or [NO_SUBTITLE_TRACK] when captions are off. */
    override var selectedCaptionId by mutableStateOf(NO_SUBTITLE_TRACK)
        private set

    /** Caption lines per libvlc track id, parsed from the files the cast sent. */
    @Volatile
    private var cuesByTrack: Map<Int, List<CaptionCue>> = emptyMap()

    /** Lines of the caption file being attached, before its track id is known. */
    @Volatile
    private var pendingCues: List<CaptionCue> = emptyList()

    /**
     * Draws the caption over the video, styled the way the phone's player draws it. libvlc lists an
     * attached caption file as a selected track but does not paint it into the embedded surface.
     */
    private val captionOverlay = CaptionOverlay()

    /** Caption styling the cast carried, used when a file is attached. */
    @Volatile
    private var captionStyle = CaptionStyle()

    /** How this machine draws captions, from the desktop app's settings. */
    @Volatile
    private var captionSettings = CaptionSettings()

    /** Aspect ratio of the stream, so captions scale with the picture and not the window. */
    @Volatile
    private var videoAspect: Double? = null

    /** The cast's other caption files are added once the phone's track is settled. */
    @Volatile
    private var extraCaptionsAttached = false

    /** Caption track the phone or the user picked, restored after other files are added. */
    @Volatile
    private var captionChoice = NO_SUBTITLE_TRACK

    /** Language names for the files added here, so the selector reads better than "Track 2". */
    @Volatile
    private var captionLabels: Map<Int, String> = emptyMap()

    /** Throttles reading libvlc's track list, which is only needed for the selector. */
    @Volatile
    private var lastCaptionRefresh = 0L

    /** Volume in percent, kept here because libvlc resets it for every new media. */
    private var volumePercent = 100

    /**
     * Where playback has to jump to once the stream is running.
     *
     * libvlc's `:start-time` option starts the audio output at zero while the stream is already at
     * the resume position, so every buffer is dropped as "buffer too late" and a resumed cast plays
     * silently. Seeking after playback starts keeps the audio clock in step with the video.
     */
    @Volatile
    private var pendingSeekMs = 0L

    /** Set once the resume seek has been sent, so it is never repeated on every position event. */
    @Volatile
    private var seekSent = false

    /** Set once the resume seek has been measured and corrected, so it is corrected only once. */
    @Volatile
    private var seekCorrected = false

    /** When the resume seek was sent, so a correction is measured after the stream settled. */
    @Volatile
    private var seekSentAt = 0L

    /** Last position seen, so a correction only goes out once playback is moving again. */
    @Volatile
    private var seekLastPosition = -1L

    /** Set once the audio state has been reported, so it is logged once per media. */
    @Volatile
    private var audioLogged = false

    /** Set once a failing player tick has been reported, so it is not logged on every tick. */
    @Volatile
    private var tickFailureLogged = false

    /**
     * Reads the position on a timer instead of trusting libvlc's position events alone.
     *
     * Those events stop arriving for some casts (the picture keeps playing but the progress bar,
     * the resume seek and the caption sync all go quiet), so this is what keeps the player live.
     */
    private var positionTicker: java.util.Timer? = null

    /** Serialises libvlc calls made from the timer and from libvlc's own event thread. */
    private val vlcLock = Any()

    /** Headers the phone plays this cast with, reused for its caption file. */
    private var lastHeaders: Map<String, String> = emptyMap()

    /** The caption file is handed to libvlc once, then its track is kept selected. */
    @Volatile
    private var subtitleAttached = false

    /** Set once the phone's caption track has been found and reported, so it is logged once. */
    @Volatile
    private var subtitleTrackFound = false

    /** Bounded so a caption file libvlc cannot open does not retry on every position tick. */
    @Volatile
    private var subtitleAttempts = 0

    /** Set once the caption track list has been reported, so a missing file is diagnosable. */
    @Volatile
    private var subtitleTracksLogged = false

    /**
     * Name libvlc gives the attached caption track. A downloaded file is named after its temporary
     * file, not after the source URL, so the track is looked up by the name actually handed over.
     */
    @Volatile
    private var captionHint: String? = null

    /** Set once the phone's caption state is settled: its track is on, or captions are off. */
    @Volatile
    private var subtitlesSettled = false

    /** True while a retry is already scheduled, so the watchdog and VLC cannot both retry. */
    @Volatile
    private var retrying = false

    override val surface: Component
        get() = canvas

    private fun initPlayer() {
        val createdFactory = MediaPlayerFactory()
        val createdPlayer = createdFactory.mediaPlayers().newEmbeddedMediaPlayer()
        createdPlayer.videoSurface().set(createdFactory.videoSurfaces().newVideoSurface(canvas))
        createdPlayer.events().addMediaPlayerEventListener(
            object : MediaPlayerEventAdapter() {
                override fun timeChanged(mediaPlayer: MediaPlayer, newTime: Long) {
                    positionMs = newTime
                    // The caption, audio and seek bookkeeping must never take the position events
                    // down with it: vlcj swallows a throw here, which used to freeze the progress
                    // bar at the resume position while the picture kept playing.
                    runCatching {
                        if (!audioLogged) {
                            audioLogged = true
                            logAudioState(mediaPlayer)
                        }
                        applyPendingSeek(mediaPlayer)
                        onPlayerTick()
                    }.onFailure { logTickFailure(it) }
                }

                override fun lengthChanged(mediaPlayer: MediaPlayer, newLength: Long) {
                    durationMs = newLength
                    runCatching { onPlayerTick() }.onFailure { logTickFailure(it) }
                }

                override fun playing(mediaPlayer: MediaPlayer) {
                    playing = true
                    finished = false
                    runCatching {
                        mediaPlayer.audio().setVolume(volumePercent)
                        onPlayerTick()
                    }.onFailure { logTickFailure(it) }
                }

                override fun paused(mediaPlayer: MediaPlayer) {
                    playing = false
                    runCatching { onPlayerTick() }.onFailure { logTickFailure(it) }
                }

                override fun stopped(mediaPlayer: MediaPlayer) {
                    playing = false
                    runCatching { onPlayerTick() }.onFailure { logTickFailure(it) }
                }

                override fun finished(mediaPlayer: MediaPlayer) {
                    playing = false
                    finished = true
                    positionMs = durationMs
                }

                override fun error(mediaPlayer: MediaPlayer) {
                    playing = false
                    println("[vlc] error event for $lastMrl, attempt ${attempt + 1}")
                    retryOrFail("vlc reported an error")
                }
            },
        )
        factory = createdFactory
        mediaPlayer = createdPlayer
        // A listener that throws would silently kill libvlc's event thread; report it instead.
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            println("[vlc] uncaught in ${thread.name}: ${error.stackTraceToString()}")
        }
    }

    override fun open(
        mrl: String,
        startPositionMs: Long,
        headers: Map<String, String>,
        subtitles: List<PlayerSubtitle>,
        style: CaptionStyle,
        settings: CaptionSettings,
        audio: List<PlayerAudio>,
        preferredAudio: String?,
    ) {
        if (mediaPlayer == null) return
        captionStyle = style
        captionOverlay.setStyle(style)
        applyCaptionSettings(settings)
        captionOverlay.setCues(emptyList())
        val selectedSubtitle = subtitles.firstOrNull { it.selected }
        // Sources that keep the audio in its own file (common for anime) play silent unless
        // libvlc is handed that file as an input slave, the same way the phone adds it. Every dub
        // is handed over, '#'-separated, so the selector can switch tracks without a reload; the
        // phone's track goes first, which is the one libvlc selects by itself.
        val audioFiles = audio.filter { it.url.isNotBlank() }
            .distinctBy { it.url }
            .let { tracks -> tracks.filter { it.selected } + tracks.filterNot { it.selected } }
        val options = buildList {
            header(headers, "Referer")?.let { add(":http-referrer=$it") }
            header(headers, "User-Agent")?.let { add(":http-user-agent=$it") }
            // A '#' inside a URL would split it into two slaves, so such a cast keeps one track.
            val urls = if (audioFiles.any { it.url.contains('#') }) {
                audioFiles.take(1).map { it.url }
            } else {
                audioFiles.map { it.url }
            }
            if (urls.isNotEmpty()) add(":input-slave=${urls.joinToString("#")}")
        }
        // The caption file is attached after playback starts, not as a `:sub-file` option: libvlc
        // ignores a remote file there, and the track can only be chosen once it has been parsed.
        durationMs = 0
        positionMs = startPositionMs
        pendingSeekMs = startPositionMs
        seekSent = false
        seekCorrected = false
        seekSentAt = 0L
        audioLogged = false
        tickFailureLogged = false
        castAudio = audioFiles
        audioTracks = emptyList()
        selectedAudioId = AUDIO_TRACK_AUTO
        lastAudioRefresh = 0L
        wantedAudioLang = preferredAudio?.takeIf { it.isNotBlank() }
        preferredAudioApplied = false
        finished = false
        errorMessage = null
        errorDetail = null
        lastMrl = mrl
        lastOptions = options
        lastHeaders = headers
        attempt = 0
        retrying = false
        wantedSubtitle = selectedSubtitle
        castSubtitles = subtitles.distinctBy { it.url }
        captionTracks = emptyList()
        selectedCaptionId = NO_SUBTITLE_TRACK
        captionChoice = NO_SUBTITLE_TRACK
        captionLabels = emptyMap()
        extraCaptionsAttached = false
        lastCaptionRefresh = 0L
        subtitleAttached = false
        subtitleTrackFound = false
        subtitleAttempts = 0
        subtitleTracksLogged = false
        subtitlesSettled = false
        cuesByTrack = emptyMap()
        pendingCues = emptyList()
        println(
            "[vlc] open $mrl displayable=${canvas.isDisplayable} " +
                "subtitles=${subtitles.size} selected=${selectedSubtitle?.lang?.ifBlank { "?" } ?: "none"}",
        )
        playWhenDisplayable(mrl, options)
    }

    /** Polls the player on its own timer, so progress and captions do not depend on events. */
    private fun startPositionTicker() {
        positionTicker?.cancel()
        positionTicker = java.util.Timer("anikku-position", true).apply {
            scheduleAtFixedRate(
                object : java.util.TimerTask() {
                    override fun run() = pollPlayer()
                },
                0L,
                POSITION_POLL_MS,
            )
        }
    }

    private fun pollPlayer() {
        val mediaPlayer = mediaPlayer ?: return
        synchronized(vlcLock) {
            runCatching {
                val time = mediaPlayer.status().time()
                if (time >= 0 && time != positionMs) positionMs = time
                val length = mediaPlayer.status().length()
                if (length > 0 && length != durationMs) durationMs = length
                applyPendingSeek(mediaPlayer)
                onPlayerTick()
            }.onFailure { logTickFailure(it) }
        }
    }

    /** Reports a failing player tick once, with its stack, so playback keeps updating. */
    private fun logTickFailure(error: Throwable) {
        if (tickFailureLogged) return
        tickFailureLogged = true
        println("[vlc] player tick failed: ${error.stackTraceToString()}")
    }

    /** Refreshes the selector's track list, then keeps the phone's caption track selected. */
    private fun onPlayerTick() {
        // On every player event, not only on the selector's once-a-second refresh: libvlc selects
        // a caption track by itself while a stream is parsed or a file is attached, and whatever it
        // draws doubles the overlay's line until the selection is cleared again.
        synchronized(vlcLock) {
            forceLibVlcSubtitlesOff()
            refreshCaptionTracks()
            refreshAudioTracks()
            syncSubtitleTrack()
        }
        updateCaptionText()
    }

    /**
     * Picks every caption line covering the current position.
     *
     * Typeset frames hold more than one at a time — dialogue plus a sign — so the whole set is
     * handed over and the overlay draws each with the styling its line carries.
     */
    private fun updateCaptionText() {
        val cues = cuesByTrack[selectedCaptionId]
        // The overlay follows the picture, so it is re-aligned on the same ticks.
        captionOverlay.attach(canvas)
        captionOverlay.setStyle(captionStyle)
        captionOverlay.setSettings(captionSettings)
        updateVideoAspect()
        captionOverlay.setCues(cues?.let { CaptionFile.cuesAt(it, positionMs) }.orEmpty())
        captionOverlay.syncBounds()
    }

    /**
     * Tells the overlay how wide the picture is, so captions are laid out on the video itself:
     * a letterboxed stream has bars top and bottom that the text must not sit on.
     */
    private fun updateVideoAspect() {
        val dimension = runCatching { mediaPlayer?.video()?.videoDimension() }.getOrNull()
        val aspect = dimension
            ?.takeIf { it.width > 0 && it.height > 0 }
            ?.let { it.width.toDouble() / it.height.toDouble() }
        if (aspect == videoAspect) return
        videoAspect = aspect
        captionOverlay.setVideoAspect(aspect)
        println("[vlc] video aspect ${aspect ?: "unknown"}")
    }

    /** Applies the desktop's caption settings, including to a cast that is already playing. */
    override fun applyCaptionSettings(settings: CaptionSettings) {
        captionSettings = settings
        captionOverlay.setSettings(settings)
        updateCaptionText()
    }

    /**
     * Reads libvlc's caption tracks so the desktop can offer a selector.
     *
     * Throttled because it runs on every player event, and the list only changes when a file is
     * attached or the stream is parsed.
     */
    private fun refreshCaptionTracks(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastCaptionRefresh < CAPTION_REFRESH_MS) return
        lastCaptionRefresh = now
        val subpictures = mediaPlayer?.subpictures() ?: return
        val tracks = runCatching { subpictures.trackDescriptions() }
            .getOrDefault(emptyList())
            .filter { it.id() >= 0 }
            .map {
                CaptionTrack(
                    it.id(),
                    captionLabels[it.id()] ?: it.description().ifBlank { "Track ${it.id()}" },
                )
            }
        if (tracks != captionTracks) captionTracks = tracks
        // The overlay is the only thing drawing captions; a selected libvlc track would paint the
        // same lines into the video a second time.
        forceLibVlcSubtitlesOff()
        if (captionChoice != selectedCaptionId) selectedCaptionId = captionChoice
    }

    /**
     * Keeps libvlc from drawing subtitles itself.
     *
     * The cast's caption files are attached so libvlc lists them as tracks — that is how the
     * selector and the cue map learn their ids — but a selected file is also rendered into the
     * video by libvlc. Since the overlay paints the lines (with the phone's styling and the
     * file's placement), a selected track shows every line twice, so it is pushed back to "none"
     * whenever a newly added file or the stream's own captions select themselves.
     */
    private fun forceLibVlcSubtitlesOff() {
        val subpictures = mediaPlayer?.subpictures() ?: return
        val current = runCatching { subpictures.track() }.getOrDefault(NO_SUBTITLE_TRACK)
        if (current != NO_SUBTITLE_TRACK) runCatching { subpictures.setTrack(NO_SUBTITLE_TRACK) }
    }

    /**
     * Lets the caption selector pick up tracks while playback is paused, when libvlc reports no
     * position changes of its own. Cheap: the track list is only read once a second.
     */
    override fun refreshCaptions() = refreshCaptionTracks()

    /**
     * Reads libvlc's audio tracks so the player can offer an audio selector.
     *
     * Two casts end up here: a stream that carries the dubs itself lists one track per language,
     * and a cast that sent one audio file per dub lists a track per attached slave.
     */
    private fun refreshAudioTracks(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastAudioRefresh < AUDIO_REFRESH_MS) return
        lastAudioRefresh = now
        val audio = mediaPlayer?.audio() ?: return
        val descriptions = runCatching { audio.trackDescriptions() }
            .getOrDefault(emptyList())
            .filter { it.id() >= 0 }
        if (descriptions.isEmpty()) {
            if (audioTracks.isNotEmpty()) audioTracks = emptyList()
            return
        }
        // Slaves are listed after the stream's own tracks, in the order they were handed over, so
        // the cast's languages line up with the tail of the list.
        val ids = descriptions.map { it.id() }.sorted()
        val embedded = (ids.size - castAudio.size).coerceAtLeast(0)
        val tracks = descriptions.map { description ->
            val position = ids.indexOf(description.id())
            val slaveLang = if (position >= embedded) {
                castAudio.getOrNull(position - embedded)?.lang?.takeIf { it.isNotBlank() }
            } else {
                null
            }
            val raw = description.description().trim()
            val label = when {
                // libvlc calls a slave "Track 2" when its file carries no language, and the
                // language the phone sent names the dub far better.
                slaveLang != null && isGenericTrackLabel(raw) -> slaveLang
                raw.isNotBlank() -> raw
                slaveLang != null -> slaveLang
                else -> "Track ${description.id()}"
            }
            val lang = slaveLang ?: languageOf(raw).ifBlank { label }
            AudioTrack(description.id(), label, lang)
        }
        if (tracks != audioTracks) audioTracks = tracks
        applyPreferredDub(tracks)
        val current = runCatching { audio.track() }.getOrDefault(AUDIO_TRACK_AUTO)
        if (current != selectedAudioId) selectedAudioId = current
    }

    /**
     * Switches to the dub this series was last watched in.
     *
     * Applied once, on the first track list libvlc reports: the phone's own choice is only a
     * fallback, and a pick the user makes here has to stay put for the rest of the episode.
     */
    private fun applyPreferredDub(tracks: List<AudioTrack>) {
        val wanted = wantedAudioLang ?: return
        if (preferredAudioApplied || tracks.isEmpty()) return
        preferredAudioApplied = true
        val match = tracks.firstOrNull {
            dubMatches(it.lang, wanted) || dubMatches(it.label, wanted)
        }
        if (match == null) {
            println("[vlc] no audio track matches the remembered dub \"$wanted\"")
            return
        }
        selectAudio(match.id)
        println("[vlc] remembered dub \"$wanted\" applied (${match.label})")
    }

    /** The bare language of a libvlc track name, e.g. "English" for "Track 1 - [English]". */
    private fun languageOf(description: String): String {
        val bracket = description.indexOf('[')
        return if (bracket >= 0) description.substring(bracket + 1).substringBefore(']').trim() else description
    }

    /** True for a name libvlc invents for a track without a language, such as "Track 2". */
    private fun isGenericTrackLabel(label: String): Boolean =
        label.startsWith("Track ") && label.removePrefix("Track ").all(Char::isDigit)

    /** Lets the audio selector read the track list while playback is paused. */
    override fun refreshAudio() = refreshAudioTracks(force = true)

    /** Switches the audio track, so a dub and the original can be swapped mid-episode. */
    override fun selectAudio(id: Int) {
        val audio = mediaPlayer?.audio() ?: return
        runCatching { audio.setTrack(id) }
        selectedAudioId = id
        val label = audioTracks.firstOrNull { it.id == id }?.label ?: "track $id"
        println("[vlc] audio track selected: $id ($label)")
    }

    /**
     * Keeps the desktop on the caption track the phone had selected.
     *
     * Three libvlc behaviours shape this: `:sub-file` ignores a remote file, tracks only exist once
     * the stream has been parsed, and a stream with its own embedded captions selects them after
     * parsing. So the file is attached through the API and the phone's track is re-asserted on the
     * player's events, which is also why this cannot run from [open].
     */
    private fun syncSubtitleTrack() {
        if (subtitlesSettled) return
        val subpictures = mediaPlayer?.subpictures() ?: return
        val wanted = wantedSubtitle

        if (wanted == null) {
            // Held off for a while rather than once, because a stream's own captions appear only
            // after it is parsed; after that the desktop is left free to change them.
            if (runCatching { subpictures.track() }.getOrDefault(NO_SUBTITLE_TRACK) != NO_SUBTITLE_TRACK) {
                runCatching { subpictures.setTrack(NO_SUBTITLE_TRACK) }
            }
            if (!subtitleTrackFound) {
                subtitleTrackFound = true
                println("[vlc] subtitles off, the phone has no caption track selected")
            }
            if (++subtitleAttempts > MAX_SUBTITLE_ATTEMPTS) settleCaptions()
            return
        }

        if (!subtitleAttached) {
            if (wanted.url.isBlank()) {
                subtitlesSettled = true
                return
            }
            subtitleAttached = true
            // Fetched off the player's thread: sources often need the player's headers before they
            // serve a caption file, and libvlc cannot send them for a subtitle URL.
            attachCaptionFile(wanted)
            return
        }

        // libvlc names an attached file after its URL ("Track 1 - [1:8799\Dialogue]"), and the ids
        // are only settled once the stream's own tracks are parsed, so the phone's track is looked
        // up by name every time instead of caching an id: an id cached too early ends up pointing
        // at the stream's embedded captions.
        val tracks = runCatching { subpictures.trackDescriptions() }
            .getOrDefault(emptyList())
            .filter { it.id() >= 0 }
        val name = captionHint ?: captionName(wanted.url)
        val match = tracks.firstOrNull { name.isNotBlank() && it.description().contains(name, true) }
            // A stream without captions of its own has exactly one track: the file just added.
            ?: tracks.singleOrNull()
        if (match == null) {
            if (!subtitleTracksLogged) {
                subtitleTracksLogged = true
                println(
                    "[vlc] caption track not listed yet, tracks=[" +
                        tracks.joinToString { "${it.id()}=${it.description()}" } + "] looking for \"$name\"",
                )
            }
            if (++subtitleAttempts <= MAX_SUBTITLE_ATTEMPTS) return
            settleWithoutCaptions(wanted, "libvlc never listed its track")
            return
        }

        if (!subtitleTrackFound) {
            subtitleTrackFound = true
            println(
                "[vlc] captions=[${tracks.joinToString { "${it.id()}=${it.description()}" }}] " +
                    "showing=${match.description()} phone=\"${wanted.lang}\"",
            )
        }
        captionChoice = match.id()
        if (pendingCues.isNotEmpty()) cuesByTrack = cuesByTrack + (match.id() to pendingCues)
        if (wanted.lang.isNotBlank()) captionLabels = captionLabels + (match.id() to wanted.lang)
        // Drawn by the overlay from here on, so libvlc's own rendering of the file stays off.
        forceLibVlcSubtitlesOff()
        println(
            "[vlc] drawing caption track ${match.id()} itself, " +
                "vlc track=${runCatching { subpictures.track() }.getOrDefault(NO_SUBTITLE_TRACK)}",
        )
        settleCaptions()
    }

    /**
     * Ends the phone's caption selection and adds its other caption files.
     *
     * Once settled, the desktop's own caption selector owns the choice: re-asserting the phone's
     * track on every player event would undo whatever the user picks.
     */
    private fun settleCaptions() {
        if (subtitlesSettled) return
        subtitlesSettled = true
        attachRemainingCaptions()
    }

    /**
     * Adds the cast's other caption files, so the selector can switch to them.
     *
     * Only files that download are attached: a caption URL that answers 404 would otherwise show
     * up as a track that renders nothing.
     */
    private fun attachRemainingCaptions() {
        if (extraCaptionsAttached) return
        extraCaptionsAttached = true
        val remaining = castSubtitles.filterNot { it.selected }.filter { it.url.isNotBlank() }
        if (remaining.isEmpty()) return
        val headers = lastHeaders
        val thread = Thread {
            remaining.forEach { subtitle ->
                val local = downloadCaptionFile(subtitle.url, headers) ?: return@forEach
                val subpictures = mediaPlayer?.subpictures() ?: return@Thread
                val before = captionIds()
                val added = runCatching { subpictures.setSubTitleFile(File(local)) }.getOrDefault(false)
                println("[vlc] extra caption \"${subtitle.lang}\" added=$added")
                val newTrack = if (added) waitForNewCaptionTrack(before) else null
                if (newTrack != null) {
                    // The track libvlc just listed is this file, so it can be named after the
                    // language the cast gave it instead of libvlc's "Track 2", and its lines
                    // are kept so the selector can draw them too.
                    if (subtitle.lang.isNotBlank()) captionLabels = captionLabels + (newTrack to subtitle.lang)
                    cuesByTrack = cuesByTrack + (newTrack to CaptionFile.parse(File(local)))
                }
                refreshCaptionTracks(force = true)
                // Adding a file makes libvlc select and draw it, which would double every line.
                forceLibVlcSubtitlesOff()
                // libvlc lists a new track on a later player event, so give it a moment before the
                // next file is added and the selector refreshes.
                runCatching { Thread.sleep(EXTRA_CAPTION_DELAY_MS) }
            }
            // The phone's choice is held in [captionChoice], which adding files does not change;
            // only libvlc's own rendering has to be switched off again at the end.
        }
        thread.isDaemon = true
        thread.name = "anikku-subtitle-extra"
        thread.start()
    }

    /** Ids of the caption tracks libvlc currently lists. */
    private fun captionIds(): Set<Int> = runCatching {
        mediaPlayer?.subpictures()?.trackDescriptions()?.map { it.id() }?.toSet()
    }.getOrNull() ?: emptySet()

    /** Waits for a caption track that was not listed before a file was added. */
    private fun waitForNewCaptionTrack(before: Set<Int>): Int? {
        val deadline = System.currentTimeMillis() + CAPTION_TRACK_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            captionIds().firstOrNull { it !in before }?.let { return it }
            runCatching { Thread.sleep(CAPTION_TRACK_POLL_MS) }
        }
        return null
    }

    /** Switches the caption track, or turns captions off with [NO_SUBTITLE_TRACK]. */
    override fun selectCaption(id: Int) {
        subtitlesSettled = true
        captionChoice = id
        selectedCaptionId = id
        // Only the overlay draws: libvlc's own subtitle track stays off for every choice.
        forceLibVlcSubtitlesOff()
        updateCaptionText()
        println("[vlc] caption track selected: $id")
        // A pick made before the phone's track settled still gets the other files added.
        attachRemainingCaptions()
    }

    override fun turnCaptionsOff() = selectCaption(NO_SUBTITLE_TRACK)

    private fun attachCaptionFile(wanted: PlayerSubtitle) {
        val headers = lastHeaders
        val thread = Thread {
            val local = downloadCaptionFile(wanted.url, headers)
            val subpictures = mediaPlayer?.subpictures() ?: return@Thread
            captionHint = if (local != null) File(local).name.substringBeforeLast('.') else captionName(wanted.url)
            // Parsed before the file is handed over: libvlc lists the new track within a frame
            // or two, and the lines have to be ready by the time it is matched to this track.
            pendingCues = local?.let { CaptionFile.parse(File(it)) }.orEmpty()
            // The track only appears on a later player event, so the wait restarts from here.
            subtitleAttempts = 0
            // A downloaded file goes in as a file: libvlc does not register a slave for a bare
            // Windows path, and only a file it can open shows up as a track.
            val added = if (local != null) {
                runCatching { subpictures.setSubTitleFile(File(local)) }.getOrDefault(false)
            } else {
                runCatching { subpictures.setSubTitleUri(wanted.url) }.getOrDefault(false)
            }
            println(
                "[vlc] caption file added=$added for \"${wanted.lang}\" " +
                    "lines=${pendingCues.size} from ${local ?: wanted.url}",
            )
            // Listed right away so the selector offers it even if playback is paused.
            refreshCaptionTracks(force = true)
            if (!added) settleWithoutCaptions(wanted, "libvlc rejected the file")
        }
        thread.isDaemon = true
        thread.name = "anikku-subtitle"
        thread.start()
    }

    /** @return a local copy of the caption file, or null to let libvlc fetch the URL itself. */
    private fun downloadCaptionFile(url: String, headers: Map<String, String>): String? {
        if (!url.startsWith("http")) return null
        return runCatching {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = CAPTION_TIMEOUT_MS
            connection.readTimeout = CAPTION_TIMEOUT_MS
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (connection.responseCode !in 200..299) {
                println("[vlc] caption file answered ${connection.responseCode}, using its URL")
                return@runCatching null
            }
            val extension = url.substringAfterLast('.').substringBefore('?').take(4).ifBlank { "ass" }
            val file = File.createTempFile("anikku-caption-", ".$extension")
            file.deleteOnExit()
            connection.inputStream.use { input -> file.outputStream().use { input.copyTo(it) } }
            if (file.length() == 0L) return@runCatching null
            println("[vlc] caption file saved locally (${file.length()} bytes)")
            file.absolutePath
        }.getOrElse {
            println("[vlc] caption file could not be fetched: ${it.message}")
            null
        }
    }

    /** Turns captions off rather than showing a different track than the phone's. */
    private fun settleWithoutCaptions(wanted: PlayerSubtitle, reason: String) {
        captionChoice = NO_SUBTITLE_TRACK
        selectedCaptionId = NO_SUBTITLE_TRACK
        runCatching { mediaPlayer?.subpictures()?.setTrack(NO_SUBTITLE_TRACK) }
        println("[vlc] captions off, \"${wanted.lang}\" could not be shown: $reason")
        settleCaptions()
    }

    /** The part of a caption URL that libvlc keeps in its track description. */
    private fun captionName(url: String): String =
        url.substringAfterLast('/').substringBefore('?').substringBeforeLast('.')

    /** Re-attempts the last failed playback without waiting for another cast from the phone. */
    override fun retry() {
        val mrl = lastMrl ?: return
        attempt = 0
        retrying = false
        errorMessage = null
        errorDetail = null
        println("[vlc] manual retry of $mrl")
        playWhenDisplayable(mrl, lastOptions)
    }

    /**
     * Retries a network stream once before giving up: a cast often lands while the phone's local
     * HTTP server is still starting, and the first request then fails before any media arrives.
     */
    private fun retryOrFail(reason: String) {
        val mrl = lastMrl ?: return
        if (retrying) return
        if (mrl.startsWith("http") && attempt < MAX_ATTEMPTS - 1) {
            attempt++
            retrying = true
            println("[vlc] $reason — retrying $mrl (attempt ${attempt + 1}/$MAX_ATTEMPTS)")
            startRetry(mrl)
        } else {
            fail("This video could not be played.", mrl, IllegalStateException(reason))
        }
    }

    /**
     * VLC does not always report an error for a stream that never answers (an unreachable phone
     * just leaves the player blank), so playback that never starts is treated as a failure.
     */
    private fun startWatchdog(mrl: String) {
        watchdog?.interrupt()
        val thread = Thread {
            try {
                Thread.sleep(START_TIMEOUT_MS)
            } catch (e: InterruptedException) {
                return@Thread
            }
            if (playing || durationMs > 0 || errorMessage != null || lastMrl != mrl) return@Thread
            println("[vlc] nothing played within ${START_TIMEOUT_MS}ms for $mrl")
            retryOrFail("no playback after ${START_TIMEOUT_MS / 1000}s")
        }
        watchdog = thread
        thread.isDaemon = true
        thread.name = "anikku-vlc-watchdog"
        thread.start()
    }

    private fun startRetry(mrl: String) {
        val options = lastOptions
        val retry = Thread {
            try {
                Thread.sleep(RETRY_DELAY_MS)
            } catch (e: InterruptedException) {
                return@Thread
            }
            println("[vlc] retrying $mrl")
            // The retry starts the stream from the beginning, so the position is re-applied.
            pendingSeekMs = positionMs
            seekSent = false
            seekCorrected = false
            seekSentAt = 0L
            runCatching { mediaPlayer?.media()?.play(mrl, *options.toTypedArray()) }
                .onSuccess { startWatchdog(mrl) }
                .onFailure { fail("This video could not be played.", mrl, it) }
            retrying = false
        }
        retry.isDaemon = true
        retry.name = "anikku-vlc-retry"
        retry.start()
    }

    private fun fail(message: String, mrl: String?, cause: Throwable? = null) {
        // Keep the first reason: the watchdog and a late VLC error can both report the same failure.
        if (errorMessage != null) return
        println("[vlc] playback failed: mrl=$mrl cause=${cause?.message}")
        errorMessage = message
        errorDetail = listOfNotNull(mrl, cause?.message).joinToString(" — ").ifBlank { null }
    }

    /**
     * Starts playback once the video canvas is part of a visible window.
     *
     * Casts can arrive while the app is still switching to the player, and vlcj refuses to attach
     * its video surface to a component that is not displayable yet ("The video surface component
     * must be displayable"), which used to abort the playback instead of retrying.
     */
    private fun playWhenDisplayable(mrl: String, options: List<String>) {
        playWaiter?.interrupt()
        if (canvas.isDisplayable) {
            playWaiter = null
            runCatching { mediaPlayer?.media()?.play(mrl, *options.toTypedArray()) }
                .onSuccess {
                    startWatchdog(mrl)
                    startPositionTicker()
                }
                .onFailure { fail("This video could not be played.", mrl, it) }
            return
        }

        val waiter = Thread {
            val deadline = System.currentTimeMillis() + DISPLAYABLE_TIMEOUT_MS
            while (!canvas.isDisplayable && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(DISPLAYABLE_POLL_MS)
                } catch (e: InterruptedException) {
                    return@Thread
                }
            }
            if (!canvas.isDisplayable) {
                fail("The video window did not become ready.", mrl)
                return@Thread
            }
            runCatching { mediaPlayer?.media()?.play(mrl, *options.toTypedArray()) }
                .onSuccess {
                    startWatchdog(mrl)
                    startPositionTicker()
                }
                .onFailure { fail("This video could not be played.", mrl, it) }
        }
        playWaiter = waiter
        waiter.isDaemon = true
        waiter.name = "anikku-vlc-start"
        waiter.start()
    }

    override fun togglePlayPause() {
        val player = mediaPlayer ?: return
        player.controls().setPause(player.status().isPlaying)
    }

    override fun seekTo(positionMs: Long) {
        val target = positionMs.coerceAtLeast(0L)
        // libvlc does not report a position change while paused, so it is applied here too.
        this.positionMs = target
        mediaPlayer?.controls()?.setTime(target)
        // The caption line follows the position even when the player is paused and silent.
        updateCaptionText()
    }

    /**
     * Jumps to the position the cast asked for, once the stream is actually running.
     *
     * Called from the player's own position events, which only arrive after the demuxer is ready;
     * a seek issued before that is dropped by libvlc, so the duration has to be known first.
     *
     * An audio dub sent as an input slave shifts libvlc's clock: a seek to 30 s lands around 21 s.
     * The error is measured once playback has settled and one corrective seek is sent, which puts
     * the picture on the resume position (measured: 30 s → 31.3 s). Repeating the seek on every
     * position event instead re-seeks the same early spot forever and the picture stalls.
     */
    private fun applyPendingSeek(mediaPlayer: MediaPlayer) {
        val target = pendingSeekMs
        if (target <= 0 || durationMs <= 0) return

        if (!seekSent) {
            seekSent = true
            seekSentAt = System.currentTimeMillis()
            seekLastPosition = -1L
            runCatching { mediaPlayer.controls().setTime(target) }
            println("[vlc] resuming at ${target}ms")
            return
        }

        if (seekCorrected) {
            pendingSeekMs = 0
            return
        }

        // The correction waits for the first seek to land and playback to move again: a seek sent
        // while the input is still seeking stalls the demuxer, and the picture then freezes at that
        // position for good.
        val moving = positionMs > 0 && positionMs > seekLastPosition
        seekLastPosition = positionMs
        if (!moving || System.currentTimeMillis() - seekSentAt < SEEK_SETTLE_MS) return

        seekCorrected = true
        val offset = target - positionMs
        if (offset <= SEEK_TOLERANCE_MS) {
            pendingSeekMs = 0
            return
        }
        val corrected = target + offset
        runCatching { mediaPlayer.controls().setTime(corrected) }
        println("[vlc] seek landed at ${positionMs}ms, corrected to ${corrected}ms")
    }

    /**
     * Reports the audio libvlc actually got, so a silent cast can be told apart from a stream that
     * carries no audio track, a muted player, or a machine without an audio output.
     */
    private fun logAudioState(mediaPlayer: MediaPlayer) {
        val audio = mediaPlayer.audio()
        val tracks = runCatching { audio.trackCount() }.getOrDefault(-1)
        val volume = runCatching { audio.volume() }.getOrDefault(-1)
        val muted = runCatching { audio.isMute() }.getOrDefault(false)
        println("[vlc] audio tracks=$tracks volume=$volume muted=$muted")
    }

    /** Volume in percent, so the phone's cast volume slider drives this player. */
    override fun setVolume(percent: Int) {
        volumePercent = percent.coerceIn(0, 100)
        runCatching { mediaPlayer?.audio()?.setVolume(volumePercent) }
    }

    override fun release() {
        positionTicker?.cancel()
        positionTicker = null
        playWaiter?.interrupt()
        playWaiter = null
        watchdog?.interrupt()
        watchdog = null
        retrying = false
        lastMrl = null
        wantedSubtitle = null
        castAudio = emptyList()
        audioTracks = emptyList()
        selectedAudioId = AUDIO_TRACK_AUTO
        lastAudioRefresh = 0L
        wantedAudioLang = null
        preferredAudioApplied = false
        castSubtitles = emptyList()
        captionTracks = emptyList()
        selectedCaptionId = NO_SUBTITLE_TRACK
        captionChoice = NO_SUBTITLE_TRACK
        captionLabels = emptyMap()
        extraCaptionsAttached = false
        subtitleAttached = false
        subtitleTrackFound = false
        subtitleAttempts = 0
        subtitleTracksLogged = false
        subtitlesSettled = false
        captionHint = null
        cuesByTrack = emptyMap()
        pendingCues = emptyList()
        captionOverlay.dispose()
        runCatching { mediaPlayer?.release() }
        runCatching { factory?.release() }
        mediaPlayer = null
        factory = null
    }

    private fun header(headers: Map<String, String>, name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    companion object {
        /** libvlc's id for "no subtitle track", used when the phone has captions turned off. */
        private const val NO_SUBTITLE_TRACK = -1

        /** libvlc's audio track id before it has picked one, and the "disable audio" id. */
        private const val AUDIO_TRACK_AUTO = -1

        /** How often libvlc's audio tracks are read for the selector. */
        private const val AUDIO_REFRESH_MS = 1_000L

        /** Player events to wait for a just-added caption file to become a track. */
        private const val MAX_SUBTITLE_ATTEMPTS = 40

        /** How often libvlc's caption tracks are read for the selector. */
        private const val CAPTION_REFRESH_MS = 1_000L

        /** Pause between adding caption files, so each one is listed before the next arrives. */
        private const val EXTRA_CAPTION_DELAY_MS = 400L

        /** How long to wait for libvlc to list a caption file that was just added. */
        private const val CAPTION_TRACK_WAIT_MS = 2_000L
        private const val CAPTION_TRACK_POLL_MS = 100L

        /** How long a caption file may take to download before its URL is handed over instead. */
        private const val CAPTION_TIMEOUT_MS = 10_000

        /** How close the stream has to get to the requested position for the seek to count. */
        private const val SEEK_TOLERANCE_MS = 2_000L

        /** How often the player's position, duration and caption state are read. */
        private const val POSITION_POLL_MS = 250L

        /** How long the stream is given to settle after a seek before it is measured. */
        private const val SEEK_SETTLE_MS = 1_200L

        /** How long to wait for the video canvas to become displayable before giving up. */
        private const val DISPLAYABLE_TIMEOUT_MS = 5_000L
        private const val DISPLAYABLE_POLL_MS = 100L

        /** Attempts per stream before the failure is reported. */
        private const val MAX_ATTEMPTS = 2
        private const val RETRY_DELAY_MS = 1_500L

        /** How long a stream may stay silent before it counts as failed. */
        private const val START_TIMEOUT_MS = 8_000L

        /** Returns null when VLC is not installed, so the UI can fall back to the system player. */
        fun createOrNull(): VlcDesktopPlayer? {
            if (!VlcRuntime.available) return null
            return runCatching { VlcDesktopPlayer().apply { initPlayer() } }.getOrNull()
        }
    }
}
