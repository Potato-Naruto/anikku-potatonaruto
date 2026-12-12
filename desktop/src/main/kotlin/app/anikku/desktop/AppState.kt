package app.anikku.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.anikku.desktop.data.AccountProgressDocument
import app.anikku.desktop.data.AccountSync
import app.anikku.desktop.data.CastAudio
import app.anikku.desktop.data.CastRequest
import app.anikku.desktop.data.CastResume
import app.anikku.desktop.data.CastStatus
import app.anikku.desktop.data.ContinueWatching
import app.anikku.desktop.data.DesktopSettings
import app.anikku.desktop.data.DiscoveryResponder
import app.anikku.desktop.data.Episode
import app.anikku.desktop.data.EpisodeProgress
import app.anikku.desktop.data.GoogleAccount
import app.anikku.desktop.data.GoogleAccountStore
import app.anikku.desktop.data.GoogleAuth
import app.anikku.desktop.data.LibraryScanner
import app.anikku.desktop.data.MirrorAudioPlayer
import app.anikku.desktop.data.MirrorProbe
import app.anikku.desktop.data.MirrorState
import app.anikku.desktop.data.RemoteProgress
import app.anikku.desktop.data.Series
import app.anikku.desktop.data.SettingsStore
import app.anikku.desktop.data.SyncServer
import app.anikku.desktop.data.continueWatchingRows
import app.anikku.desktop.data.localSyncKeys
import app.anikku.desktop.data.mergeAccountProgress
import app.anikku.desktop.data.mergeRemoteProgress
import app.anikku.desktop.data.pruneUnplayablePhoneProgress
import app.anikku.desktop.data.syncKey
import app.anikku.desktop.player.CaptionSettings
import app.anikku.desktop.player.CaptionStyle
import app.anikku.desktop.player.DesktopPlayer
import app.anikku.desktop.player.PlayerAudio
import app.anikku.desktop.player.PlayerEngine
import app.anikku.desktop.player.PlayerRequest
import app.anikku.desktop.player.PlayerSubtitle
import app.anikku.desktop.player.dubMatches
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.nio.file.Paths

class AppState(
    private val store: SettingsStore = SettingsStore(),
) {
    var settings by mutableStateOf(store.load())
        private set

    var series by mutableStateOf<List<Series>>(emptyList())
        private set

    var scanning by mutableStateOf(false)
        private set

    var searchQuery by mutableStateOf("")

    /** Set by the sync server when the Android app asks this machine to play something. */
    var pendingCast by mutableStateOf<CastRequest?>(null)
        private set

    /** Bumped for every cast, so casting the same stream twice still opens the player. */
    var castSeq by mutableStateOf(0L)
        private set

    /** Bumped when the phone starts mirroring, so the window comes back for it like for a cast. */
    var mirrorSeq by mutableStateOf(0L)
        private set

    var syncRunning by mutableStateOf(false)
        private set

    var syncError by mutableStateOf<String?>(null)
        private set

    private var syncServer: SyncServer? = null
    private var discovery: DiscoveryResponder? = null

    /** Plays the sound the phone records along with the mirrored screen. */
    private val mirrorAudio = MirrorAudioPlayer()

    // The phone's cast is a session: its controls drive [castPlayer] until the cast ends.
    private var activeCast: CastRequest? = null
    private var castPlayer: DesktopPlayer? = null
    private var castPositionMs = 0L
    private var castDurationMs = 0L

    /** Bumped per cast, so an old player's teardown never ends the cast that replaced it. */
    private var castGeneration = 0L
    private var attachedGeneration = -1L

    // ANK: the Google account is what makes progress follow the user instead of the Wi-Fi.
    private val accountStore = GoogleAccountStore()
    private val accountScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mirrorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var accountJob: Job? = null

    var googleAccount by mutableStateOf(accountStore.load())
        private set

    var googleBusy by mutableStateOf(false)
        private set

    var googleError by mutableStateOf<String?>(null)
        private set

    /** False until a Desktop app OAuth client is available for sign-in. */
    var googleClientConfigured by mutableStateOf(accountStore.hasClientSecrets())
        private set

    var lastAccountSyncAt by mutableStateOf(0L)
        private set

    init {
        if (settings.desktopSyncEnabled) startSyncServer()
        if (settings.cloudSyncEnabled && googleAccount.signedIn) startAccountSync()
        resumeMirror(settings.mirror)
    }

    val visibleSeries: List<Series>
        get() {
            val query = searchQuery.trim()
            if (query.isEmpty()) return series
            return series.filter { show ->
                show.title.contains(query, ignoreCase = true) ||
                    show.episodes.any { it.title.contains(query, ignoreCase = true) }
            }
        }

    /**
     * Caption look the phone sent with the last cast, so the settings preview can show the real
     * colours and font instead of this machine's fallback.
     */
    var lastCaptionStyle by mutableStateOf(CaptionStyle())
        private set

    /** Caption look this machine uses, kept next to the other desktop settings. */
    val captionSettings: CaptionSettings
        get() = CaptionSettings(
            enabled = settings.captionsEnabled,
            fileStyling = settings.captionFileStyling,
            scale = settings.captionScale,
            offsetXPercent = settings.captionOffsetX,
            offsetYPercent = settings.captionOffsetY,
            textColor = settings.captionTextColor,
        )

    /**
     * Where the phone's screen is mirrored to, announced over the sync server.
     *
     * A mirror the last run left in the settings is not shown here until the phone confirms it is
     * still capturing, so starting this app never opens a mirror to a phone that is not there.
     */
    var mirror by mutableStateOf(settings.mirror.copy(active = false))
        private set

    /** Window-level fullscreen for the player, switched off when the player closes. */
    var windowFullscreen by mutableStateOf(false)
        private set

    fun applyWindowFullscreen(enabled: Boolean) {
        windowFullscreen = enabled
    }

    val syncUrls: List<String>
        get() = if (syncRunning) {
            SyncServer.localAddresses().map { "http://$it:${settings.desktopSyncPort}" }
        } else {
            emptyList()
        }

    /**
     * Partly watched episodes, most recently played first, for the library's "Continue watching"
     * shelf. The phone's shelf is mirrored here through its progress updates, so an episode left
     * half watched in the Android app shows up on this machine too.
     */
    val continueWatching: List<ContinueWatching>
        get() = continueWatchingRows(series, settings.castResume, settings.androidProgress)

    suspend fun rescan() {
        scanning = true
        try {
            val folders = settings.libraryFolders.map(Paths::get)
            val watched = settings.watchedEpisodes
            val localProgress = settings.episodeProgress
            val remoteProgress = settings.androidProgress
            series = withContext(Dispatchers.IO) {
                LibraryScanner.scan(folders, watched, localProgress, remoteProgress)
            }
            // Phone entries that can neither play here nor describe a local file are dropped, so
            // they stop coming back in the shelf and in what is sent to the phone.
            val pruned = pruneUnplayablePhoneProgress(remoteProgress, localSyncKeys(series))
            if (pruned.size != remoteProgress.size) {
                persist(settings.copy(androidProgress = pruned))
            }
        } finally {
            scanning = false
        }
    }

    fun addFolder(folder: Path) {
        val normalized = folder.toAbsolutePath().normalize().toString()
        val alreadyAdded = settings.libraryFolders.any {
            Paths.get(it).toAbsolutePath().normalize().toString().equals(normalized, ignoreCase = true)
        }
        if (alreadyAdded) return
        persist(settings.copy(libraryFolders = settings.libraryFolders + normalized))
    }

    fun removeFolder(folder: String) {
        persist(settings.copy(libraryFolders = settings.libraryFolders - folder))
    }

    fun setDarkTheme(enabled: Boolean) {
        persist(settings.copy(darkTheme = enabled))
    }

    /** Switches the playback engine; the next player opened uses the new one. */
    fun setPlayerEngine(engine: PlayerEngine) {
        if (PlayerEngine.from(settings.playerEngine) == engine) return
        println("[player] engine -> ${engine.key}")
        persist(settings.copy(playerEngine = engine.key))
    }

    fun setWatched(path: Path, watched: Boolean) {
        val key = path.toAbsolutePath().normalize().toString()
        val watchedEpisodes = if (watched) {
            settings.watchedEpisodes + key
        } else {
            settings.watchedEpisodes - key
        }
        persist(
            settings.copy(
                watchedEpisodes = watchedEpisodes,
                episodeProgress = if (watched) settings.episodeProgress - key else settings.episodeProgress,
            ),
        )

        series = series.map { show ->
            show.copy(
                episodes = show.episodes.map { episode ->
                    if (episode.key == key) {
                        episode.copy(watched = watched, positionMs = if (watched) 0L else episode.positionMs)
                    } else {
                        episode
                    }
                },
            )
        }
    }

    /** Stores where an episode stopped so it can be resumed on a later run. */
    fun saveProgress(episode: Episode, positionMs: Long, durationMs: Long, watched: Boolean) {
        if (durationMs <= 0) return
        val entry = EpisodeProgress(
            positionMs = positionMs.coerceIn(0L, durationMs),
            durationMs = durationMs,
            watched = watched,
            updatedAt = System.currentTimeMillis(),
        )
        persist(
            settings.copy(
                episodeProgress = settings.episodeProgress + (episode.key to entry),
                watchedEpisodes = if (watched) settings.watchedEpisodes + episode.key else settings.watchedEpisodes,
            ),
        )
        series = series.map { show ->
            show.copy(
                episodes = show.episodes.map { current ->
                    if (current.key == episode.key) {
                        current.copy(
                            positionMs = if (watched) 0L else entry.positionMs,
                            durationMs = durationMs,
                            watched = current.watched || watched,
                            lastPlayedAt = entry.updatedAt,
                        )
                    } else {
                        current
                    }
                },
            )
        }
    }

    /**
     * Progress made while playing a cast. It is stored among the phone's entries so
     * `/api/watchlist` hands it back and the episode resumes on the phone.
     */
    fun saveRemoteProgress(
        series: String,
        episodeNumber: Int?,
        episodeTitle: String,
        positionMs: Long,
        durationMs: Long,
        watched: Boolean,
    ) {
        if (series.isBlank() || durationMs <= 0) return
        val entry = RemoteProgress(
            series = series,
            episodeNumber = episodeNumber,
            episodeTitle = episodeTitle,
            positionMs = positionMs.coerceIn(0L, durationMs),
            durationMs = durationMs,
            watched = watched,
            updatedAt = System.currentTimeMillis(),
        )
        // A cast among these entries keeps the same position, so "Continue watching" resumes it.
        val castResume = settings.castResume.toMutableMap()
        settings.castResume[entry.key]?.let { resume ->
            castResume[entry.key] = resume.copy(
                positionMs = entry.positionMs,
                durationMs = durationMs,
                updatedAt = entry.updatedAt,
            )
        }
        persist(
            settings.copy(
                androidProgress = settings.androidProgress + (entry.key to entry),
                castResume = castResume,
            ),
        )
    }

    fun playerRequest(series: Series, episode: Episode): PlayerRequest = PlayerRequest(
        title = episode.title,
        subtitle = series.title,
        mrl = episode.path.toUri().toString(),
        seriesId = series.id,
        episodeKey = episode.key,
        startPositionMs = if (episode.watched) 0L else episode.positionMs,
        preferredAudio = preferredDub(series.title),
    )

    // ANK -->
    /**
     * Dub this series was last watched in, or null when it has never been picked here.
     *
     * Keyed by the lowercased series title, which is the name the phone casts under, so a cast and
     * an episode played from this library start on the same language.
     */
    fun preferredDub(seriesTitle: String?): String? = dubKey(seriesTitle)?.let { settings.preferredDubs[it] }

    /** Remembers the dub picked in the player, so the next episode of this series starts on it. */
    fun rememberDub(seriesTitle: String?, language: String) {
        val key = dubKey(seriesTitle) ?: return
        val value = language.trim()
        if (value.isEmpty() || settings.preferredDubs[key] == value) return
        println("[audio] remembered dub \"$value\" for \"$seriesTitle\"")
        persist(settings.copy(preferredDubs = settings.preferredDubs + (key to value)))
    }

    private fun dubKey(seriesTitle: String?): String? =
        seriesTitle?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    // ANK <--

    fun castRequest(cast: CastRequest): PlayerRequest {
        val phoneStyle = cast.subtitleStyle?.let {
            CaptionStyle(
                fontSize = it.fontSize,
                fontScale = it.fontScale,
                textColor = it.textColor,
                backgroundColor = it.backgroundColor,
                outlineColor = it.outlineColor,
                outlineSize = it.outlineSize,
                bold = it.bold,
                italic = it.italic,
                fontFamily = it.fontFamily,
                position = it.position,
                shadowOffset = it.shadowOffset,
            )
        } ?: CaptionStyle()
        // Kept for the settings preview, which draws captions the way this phone casts them.
        lastCaptionStyle = phoneStyle
        return PlayerRequest(
            title = cast.episodeTitle.ifBlank { cast.series },
            subtitle = cast.series,
            mrl = cast.url,
            startPositionMs = cast.positionMs,
            headers = cast.headers,
            askResume = false,
            remoteSeries = cast.series,
            remoteEpisodeNumber = cast.episodeNumber,
            castToken = System.nanoTime(),
            subtitles = cast.subtitles.map { PlayerSubtitle(it.url, it.lang, it.selected) },
            audio = preferredCastAudio(cast.audio, preferredDub(cast.series)),
            preferredAudio = preferredDub(cast.series),
            captionStyle = phoneStyle,
        )
    }

    // ANK -->
    /**
     * Marks the remembered dub as the track to play, so a cast opens on it even when the phone's
     * own choice was another language.
     */
    private fun preferredCastAudio(audio: List<CastAudio>, preferred: String?): List<PlayerAudio> {
        val tracks = audio.map { PlayerAudio(it.url, it.lang, it.selected) }
        if (preferred.isNullOrBlank() || tracks.isEmpty()) return tracks
        val match = tracks.firstOrNull { dubMatches(it.lang, preferred) } ?: return tracks
        val index = tracks.indexOf(match)
        return tracks.mapIndexed { position, track -> track.copy(selected = position == index) }
    }
    // ANK <--

    fun consumeCast() {
        pendingCast = null
    }

    /**
     * Opens a phone episode from the "Continue watching" shelf, from where the phone stopped.
     * The address comes from the phone's latest progress update, with an earlier cast of the same
     * episode as the fallback.
     */
    fun phoneRequest(remoteKey: String?): PlayerRequest? {
        val key = remoteKey ?: return null
        val progress = settings.androidProgress[key]
        val resume = settings.castResume[key]
        val cast = resume?.cast
        val url = progress?.url?.takeIf { it.isNotBlank() }
            ?: cast?.url?.takeIf { it.isNotBlank() }
            ?: return null
        val headers = progress?.headers?.takeIf { it.isNotEmpty() } ?: cast?.headers.orEmpty()
        return castRequest(
            CastRequest(
                series = cast?.series ?: progress?.series.orEmpty(),
                episodeNumber = cast?.episodeNumber ?: progress?.episodeNumber,
                episodeTitle = cast?.episodeTitle ?: progress?.episodeTitle.orEmpty(),
                url = url,
                positionMs = progress?.positionMs ?: resume?.positionMs ?: 0L,
                durationMs = progress?.durationMs ?: resume?.durationMs ?: 0L,
                headers = headers,
                subtitles = cast?.subtitles.orEmpty(),
                audio = cast?.audio.orEmpty(),
                subtitleStyle = cast?.subtitleStyle,
            ),
        )
    }

    /**
     * Keeps a cast among the resumable streams so the library offers it later, even after the
     * phone has stopped casting. A cast that starts from the beginning does not erase a position
     * this machine already knows.
     */
    private fun rememberCast(request: CastRequest) {
        if (request.series.isBlank() || request.url.isBlank()) return
        val key = syncKey(request.series, request.episodeNumber)
        val previous = settings.castResume[key]
        val entry = CastResume(
            cast = request,
            positionMs = request.positionMs.takeIf { it > 0 } ?: previous?.positionMs ?: 0L,
            durationMs = request.durationMs.takeIf { it > 0 } ?: previous?.durationMs ?: 0L,
            updatedAt = System.currentTimeMillis(),
        )
        persist(settings.copy(castResume = settings.castResume + (key to entry)))
    }

    /** Starts a cast the phone sent through its built-in cast sheet. */
    private fun startCast(request: CastRequest) {
        println("[cast] start ${request.series} E${request.episodeNumber} at ${request.positionMs}ms")
        rememberCast(request)
        activeCast = request
        castGeneration++
        castPositionMs = request.positionMs
        castDurationMs = request.durationMs
        // Both written together: the player screen keys on [castSeq] and reads [pendingCast], so
        // setting them apart let a recomposition see the new sequence with no cast to open.
        pendingCast = request
        castSeq++
    }

    /** Handed over by the player screen so the phone can query and drive the cast. */
    fun attachPlayer(player: DesktopPlayer) {
        println("[cast] attach player")
        castPlayer = player
        attachedGeneration = castGeneration
    }

    fun detachPlayer(player: DesktopPlayer) {
        if (castPlayer !== player) return
        castPlayer = null
        // Leaving the player ends the cast; a cast that replaced this player keeps its session.
        if (attachedGeneration == castGeneration) activeCast = null
    }

    fun castStatus(): CastStatus {
        val cast = activeCast ?: return CastStatus()
        val player = castPlayer
        return CastStatus(
            // Active as soon as the cast is accepted, before the player has finished opening.
            active = true,
            playing = player?.playing == true,
            positionMs = player?.positionMs?.takeIf { it > 0 } ?: castPositionMs,
            durationMs = player?.durationMs?.takeIf { it > 0 } ?: castDurationMs,
            title = cast.series,
            subtitle = cast.episodeTitle,
            error = player?.errorMessage,
        )
    }

    fun castControl(action: String, value: Long) {
        val player = castPlayer
        println("[cast] control $action value=$value")
        when (action) {
            "play" -> if (player?.playing == false) player.togglePlayPause()
            "pause" -> if (player?.playing == true) player.togglePlayPause()
            "seek" -> player?.seekTo(value)
            "volume" -> player?.setVolume(value.toInt())
            "stop" -> {
                if (player?.playing == true) player.togglePlayPause()
                player?.seekTo(0)
                activeCast = null
                castPositionMs = 0
            }
        }
    }

    fun setDesktopSyncEnabled(enabled: Boolean) {
        persist(settings.copy(desktopSyncEnabled = enabled))
        startSyncServer()
    }

    fun setDesktopSyncPort(port: Int) {
        val clamped = port.coerceIn(1024, 65535)
        if (clamped == settings.desktopSyncPort) return
        persist(settings.copy(desktopSyncPort = clamped))
        if (settings.desktopSyncEnabled) startSyncServer()
    }

    fun setMirrorAndroidCasts(enabled: Boolean) {
        persist(settings.copy(mirrorAndroidCasts = enabled))
    }

    /** Volume of the mirrored sound on this machine, in percent. */
    fun setMirrorVolume(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        if (clamped == settings.mirrorVolume) return
        mirrorAudio.setVolume(clamped)
        persist(settings.copy(mirrorVolume = clamped))
    }

    /**
     * Stops showing the mirror on this machine.
     *
     * The phone keeps sharing until it is stopped there; this only ends the picture and the sound
     * here, so a cast left running on a phone in another room can be dismissed.
     */
    fun stopMirrorHere() {
        if (!mirror.active) return
        mirror = mirror.copy(active = false)
        mirrorAudio.stop()
        persist(settings.copy(mirror = mirror))
    }

    fun setCaptionsEnabled(enabled: Boolean) {
        persist(settings.copy(captionsEnabled = enabled))
    }

    fun setCaptionFileStyling(enabled: Boolean) {
        persist(settings.copy(captionFileStyling = enabled))
    }

    fun setCaptionScale(scale: Float) {
        persist(settings.copy(captionScale = scale.coerceIn(0.5f, 2.5f)))
    }

    fun setCaptionOffsetX(percent: Float) {
        persist(settings.copy(captionOffsetX = percent.coerceIn(-40f, 40f)))
    }

    fun setCaptionOffsetY(percent: Float) {
        persist(settings.copy(captionOffsetY = percent.coerceIn(-40f, 40f)))
    }

    fun setCaptionTextColor(color: Int?) {
        persist(settings.copy(captionTextColor = color))
    }

    /**
     * Takes back the mirror the last run saved, but only if the phone still captures for it.
     *
     * The phone announces a mirror while it runs and says nothing when this app is restarted, so
     * the saved mirror is asked about once instead of being retried at an address that is gone.
     */
    private fun resumeMirror(saved: MirrorState) {
        if (!saved.active) return
        if (saved.url.isBlank()) return forgetMirror()
        mirrorScope.launch {
            val live = withContext(Dispatchers.IO) { MirrorProbe.isLive(saved.url) }
            if (!live) {
                forgetMirror()
                return@launch
            }
            // The phone may have announced a mirror of its own while this one was being checked.
            if (mirror.active) return@launch
            mirror = saved
            mirrorSeq++
            mirrorAudio.setVolume(settings.mirrorVolume)
            mirrorAudio.play(saved.url)
        }
    }

    /** Forgets a mirror this app remembered but the phone no longer runs. */
    private fun forgetMirror() {
        mirror = mirror.copy(active = false, url = "")
        if (settings.mirror.active || settings.mirror.url.isNotBlank()) {
            persist(settings.copy(mirror = mirror))
        }
    }

    private fun startSyncServer() {
        stopSyncServer()
        if (!settings.desktopSyncEnabled) return

        val server = SyncServer(
            port = settings.desktopSyncPort,
            handler = object : SyncServer.Handler {
                override fun progress(): List<RemoteProgress> = settings.androidProgress.values.toList()

                override fun merge(entries: List<RemoteProgress>): Int {
                    applyRemoteProgress(entries)
                    return entries.size
                }

                override fun watchlist(): List<RemoteProgress> = desktopWatchlist()

                override fun cast(request: CastRequest) {
                    println("[cast] ${request.series} E${request.episodeNumber} url=${request.url}")
                    if (!settings.mirrorAndroidCasts) {
                        println("[cast] ignored: accepting casts from the phone is off")
                        return
                    }
                    startCast(request)
                }

                override fun control(action: String, value: Long) = castControl(action, value)

                override fun castStatus(): CastStatus = this@AppState.castStatus()

                override fun mirror(): MirrorState = mirror

                override fun setMirror(state: MirrorState) {
                    mirror = state
                    // The mirror is worthless in a hidden or minimised window, so a new one
                    // brings this app to the front the same way a cast does.
                    if (state.active) mirrorSeq++
                    // The phone records the mirror's sound separately, so follow it while it lasts.
                    if (state.active) {
                        mirrorAudio.setVolume(settings.mirrorVolume)
                        mirrorAudio.play(state.url)
                    } else {
                        mirrorAudio.stop()
                    }
                    // Kept in the settings so restarting this app does not forget a live mirror.
                    persist(settings.copy(mirror = state))
                }
            },
        )
        runCatching { server.start() }
            .onSuccess {
                syncServer = server
                syncRunning = true
                syncError = null
                // ANK: answer the phone's LAN probe, so no address has to be typed on either side.
                discovery = DiscoveryResponder(port = settings.desktopSyncPort).also { it.start() }
            }
            .onFailure {
                syncServer = null
                syncRunning = false
                syncError = it.message ?: "Could not listen on port ${settings.desktopSyncPort}"
            }
    }

    private fun stopSyncServer() {
        discovery?.stop()
        discovery = null
        syncServer?.stop()
        syncServer = null
        syncRunning = false
        syncError = null
    }

    /** Progress made here (or while casting the phone's episodes), keyed the way the phone keys its own. */
    private fun desktopWatchlist(): List<RemoteProgress> {
        val playedHere = series.flatMap { show ->
            show.episodes
                .filter { it.positionMs > 0 || it.watched }
                .map { episode ->
                    RemoteProgress(
                        series = show.title,
                        episodeNumber = episode.number,
                        episodeTitle = episode.title,
                        positionMs = episode.positionMs,
                        durationMs = episode.durationMs,
                        watched = episode.watched,
                        updatedAt = episode.lastPlayedAt,
                    )
                }
        }
        // Casts are watched here but belong to the phone's library, so those entries travel too.
        return (playedHere + settings.androidProgress.values)
            .groupBy { it.key }
            .map { (_, entries) -> entries.maxBy { it.updatedAt } }
    }

    private fun applyRemoteProgress(entries: List<RemoteProgress>) {
        val merged = pruneUnplayablePhoneProgress(
            mergeRemoteProgress(settings.androidProgress, entries),
            localSyncKeys(series),
        )
        persist(settings.copy(androidProgress = merged))

        series = series.map { show ->
            show.copy(
                episodes = show.episodes.map { episode ->
                    val remote = merged[syncKey(show.title, episode.number)] ?: return@map episode
                    episode.copy(
                        positionMs = maxOf(episode.positionMs, remote.positionMs),
                        durationMs = if (remote.durationMs > 0) remote.durationMs else episode.durationMs,
                        watched = episode.watched || remote.watched,
                        lastPlayedAt = maxOf(episode.lastPlayedAt, remote.updatedAt),
                    )
                },
            )
        }
    }

    // ANK -->
    /** Stores the OAuth client pasted in Settings, then starts the browser sign-in. */
    fun saveGoogleClient(clientId: String, clientSecret: String) {
        if (clientId.isBlank() || clientSecret.isBlank()) {
            googleError = "Enter both the client ID and the client secret"
            return
        }
        accountStore.saveClientSecrets(clientId.trim(), clientSecret.trim())
        googleClientConfigured = accountStore.hasClientSecrets()
        googleError = null
        signInWithGoogle()
    }

    fun signInWithGoogle() {
        if (googleBusy) return
        googleBusy = true
        googleError = null
        accountScope.launch {
            try {
                val account = GoogleAuth.signIn()
                accountStore.save(account)
                googleAccount = account
                syncAccount()
            } catch (e: Exception) {
                googleError = e.message ?: "Google sign-in failed"
            } finally {
                googleBusy = false
            }
        }
    }

    fun signOutOfGoogle() {
        accountStore.clear()
        googleAccount = GoogleAccount()
        googleError = null
        lastAccountSyncAt = 0L
        stopAccountSync()
    }

    fun setCloudSyncEnabled(enabled: Boolean) {
        persist(settings.copy(cloudSyncEnabled = enabled))
        if (enabled && googleAccount.signedIn) startAccountSync() else stopAccountSync()
    }

    fun syncWithGoogleNow() {
        accountScope.launch { syncAccount() }
    }

    private fun startAccountSync() {
        if (accountJob?.isActive == true) return
        accountJob = accountScope.launch {
            while (isActive) {
                syncAccount()
                delay(ACCOUNT_SYNC_INTERVAL_MS)
            }
        }
    }

    private fun stopAccountSync() {
        accountJob?.cancel()
        accountJob = null
    }

    /**
     * Pulls what the phone watched, merges it with this machine and pushes the union back, so both
     * devices resume at the same place whichever one played last.
     */
    private suspend fun syncAccount() {
        if (!settings.cloudSyncEnabled) return
        val current = googleAccount
        if (!current.signedIn) return

        try {
            val account = GoogleAuth.refresh(current)
            if (account != current) {
                accountStore.save(account)
                googleAccount = account
            }

            val sync = AccountSync(account.accessToken)
            val remote = runCatching { sync.download() }.getOrDefault(AccountProgressDocument())
            val merged = mergeAccountProgress(settings.androidProgress.values.toList(), remote.progress)
            if (merged.isNotEmpty()) applyRemoteProgress(merged)

            sync.upload(
                AccountProgressDocument(
                    accountId = account.accountId,
                    updatedAt = System.currentTimeMillis(),
                    progress = mergeAccountProgress(merged, desktopWatchlist()),
                ),
            )
            lastAccountSyncAt = System.currentTimeMillis()
            googleError = null
        } catch (e: Exception) {
            googleError = e.message ?: "Google sync failed"
        }
    }
    // ANK <--

    private fun persist(updated: DesktopSettings) {
        settings = updated
        store.save(updated)
    }

    private companion object {
        const val ACCOUNT_SYNC_INTERVAL_MS = 60_000L
    }
}
