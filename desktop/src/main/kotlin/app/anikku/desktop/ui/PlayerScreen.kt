package app.anikku.desktop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.anikku.desktop.AppState
import app.anikku.desktop.data.Playback
import app.anikku.desktop.data.RESUME_THRESHOLD_MS
import app.anikku.desktop.player.AudioTrack
import app.anikku.desktop.player.DesktopPlayer
import app.anikku.desktop.player.DesktopPlayers
import app.anikku.desktop.player.PlayerEngine
import app.anikku.desktop.player.PlayerRequest
import kotlinx.coroutines.delay
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.net.URI
import java.nio.file.Path
import java.nio.file.Paths
import androidx.compose.ui.graphics.Path as DrawPath

private const val SEEK_STEP_MS = 10_000L
private const val PROGRESS_SAVE_INTERVAL_MS = 5_000L
private const val WATCHED_FRACTION = 0.9f

@Composable
fun PlayerScreen(
    state: AppState,
    request: PlayerRequest,
    onBack: () -> Unit,
    onOpen: (PlayerRequest) -> Unit,
) {
    val engine = PlayerEngine.from(state.settings.playerEngine)
    val player = remember(request.mrl, engine) {
        DesktopPlayers.create(engine).also {
            println("[player] create ${request.mrl} -> ${it?.let { _ -> engine.key } ?: "none"}")
        }
    }
    val series = request.seriesId?.let { id -> state.series.firstOrNull { it.id == id } }
    val episode = series?.episodes?.firstOrNull { it.key == request.episodeKey }
    val nextEpisode = if (series != null && episode != null) {
        series.episodes.getOrNull(series.episodes.indexOf(episode) + 1)
    } else {
        null
    }
    val localPath = remember(request.mrl) {
        runCatching { Paths.get(URI(request.mrl)) }.getOrNull()?.takeIf { it.toFile().exists() }
    }
    // The name the remembered dub is stored under: the phone's series title for a cast, the
    // library's series title for a local episode.
    val seriesTitle = request.remoteSeries?.takeIf { it.isNotBlank() } ?: request.subtitle

    var chosenStart by remember(request.mrl) {
        mutableStateOf(
            if (request.askResume && request.startPositionMs >= RESUME_THRESHOLD_MS) {
                null
            } else {
                request.startPositionMs
            },
        )
    }
    var seekPreview by remember(request.mrl) { mutableStateOf<Long?>(null) }
    // Fullscreen hides the control bar and lets the window cover the screen. Esc or F leaves it.
    // The window is the source of truth, so the window and this screen can never disagree.
    val fullscreen = state.windowFullscreen
    val focusRequester = remember { FocusRequester() }

    DisposableEffect(Unit) {
        // VLC draws into a heavyweight canvas that takes keyboard focus, so Compose never sees the
        // keys while it is focused; catching them before dispatch keeps Esc and F working.
        val dispatcher = KeyEventDispatcher { event ->
            if (event.id != KeyEvent.KEY_PRESSED) {
                false
            } else {
                when (event.keyCode) {
                    KeyEvent.VK_ESCAPE -> if (state.windowFullscreen) {
                        state.applyWindowFullscreen(false)
                        true
                    } else {
                        false
                    }
                    KeyEvent.VK_F -> {
                        state.applyWindowFullscreen(!state.windowFullscreen)
                        true
                    }
                    else -> false
                }
            }
        }
        val focusManager = KeyboardFocusManager.getCurrentKeyboardFocusManager()
        focusManager.addKeyEventDispatcher(dispatcher)
        onDispose {
            focusManager.removeKeyEventDispatcher(dispatcher)
            state.applyWindowFullscreen(false)
        }
    }

    /**
     * Local episodes are keyed by file path; casts are keyed by the phone's series and episode
     * number, so the position travels back to the phone's library.
     */
    fun saveProgress(positionMs: Long, durationMs: Long, watched: Boolean) {
        if (durationMs <= 0) return
        if (episode != null) {
            state.saveProgress(episode, positionMs, durationMs, watched)
        } else if (!request.remoteSeries.isNullOrBlank()) {
            state.saveRemoteProgress(
                series = request.remoteSeries,
                episodeNumber = request.remoteEpisodeNumber,
                episodeTitle = request.title,
                positionMs = positionMs,
                durationMs = durationMs,
                watched = watched,
            )
        }
    }

    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    // VLC's canvas is below the Compose content, so a double click on the picture is the only
    // pointer route out of fullscreen once the control bar is hidden.
    DisposableEffect(player) {
        val surface = player?.surface
        val mouse = object : MouseAdapter() {
            override fun mouseClicked(event: MouseEvent) {
                if (event.clickCount == 2) state.applyWindowFullscreen(!state.windowFullscreen)
            }
        }
        surface?.addMouseListener(mouse)
        onDispose { surface?.removeMouseListener(mouse) }
    }

    val captionSettings = state.captionSettings

    LaunchedEffect(player, captionSettings) {
        // Applied separately from [open], so changing them in Settings updates a running cast.
        player?.applyCaptionSettings(captionSettings)
    }

    LaunchedEffect(player, chosenStart, request.castToken) {
        val start = chosenStart ?: return@LaunchedEffect
        println("[player] open ${request.mrl} start=$start")
        player?.open(
            request.mrl,
            start,
            request.headers,
            request.subtitles,
            request.captionStyle,
            captionSettings,
            request.audio,
            request.preferredAudio,
        )
    }

    DisposableEffect(player) {
        // Handed to the app state so the phone's cast controls can drive this player.
        if (player != null) state.attachPlayer(player)
        onDispose {
            val current = player
            if (current != null && current.durationMs > 0) {
                saveProgress(
                    positionMs = current.positionMs,
                    durationMs = current.durationMs,
                    watched = current.positionMs >= current.durationMs * WATCHED_FRACTION,
                )
            }
            current?.release()
            if (current != null) state.detachPlayer(current)
        }
    }

    if (player != null && (episode != null || !request.remoteSeries.isNullOrBlank())) {
        LaunchedEffect(player, episode?.key, request.mrl) {
            while (true) {
                delay(PROGRESS_SAVE_INTERVAL_MS)
                if (player.durationMs > 0 && player.positionMs > 0) {
                    saveProgress(
                        positionMs = player.positionMs,
                        durationMs = player.durationMs,
                        watched = player.positionMs >= player.durationMs * WATCHED_FRACTION,
                    )
                }
            }
        }
    }

    val finished = player?.finished == true
    LaunchedEffect(finished) {
        if (finished && player != null) {
            saveProgress(player.durationMs, player.durationMs, watched = true)
        }
    }

    if (chosenStart == null) {
        AlertDialog(
            onDismissRequest = { chosenStart = 0L },
            title = { Text("Resume playback?") },
            text = {
                Text("This episode stopped at ${formatTime(request.startPositionMs)}.")
            },
            confirmButton = {
                TextButton(onClick = { chosenStart = request.startPositionMs }) { Text("Resume") }
            },
            dismissButton = {
                TextButton(onClick = { chosenStart = 0L }) { Text("Start over") }
            },
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown || player == null) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.Spacebar -> {
                        player.togglePlayPause()
                        true
                    }
                    Key.DirectionLeft -> {
                        player.seekTo(player.positionMs - SEEK_STEP_MS)
                        true
                    }
                    Key.DirectionRight -> {
                        player.seekTo(player.positionMs + SEEK_STEP_MS)
                        true
                    }
                    Key.Escape -> {
                        if (fullscreen) state.applyWindowFullscreen(false) else onBack()
                        true
                    }
                    Key.F -> {
                        state.applyWindowFullscreen(!fullscreen)
                        true
                    }
                    else -> false
                }
            },
    ) {
        Column(Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                if (player != null) {
                    // Keyed on the player: Compose keeps the first SwingPanel component for the
                    // slot, so without this a second cast would hand VLC a canvas that is no
                    // longer on screen and playback would fail with "surface not displayable".
                    key(player) {
                        SwingPanel(
                            factory = { player.surface },
                            background = Color.Black,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                } else {
                    PlayerFallback(
                        localPath = localPath,
                        onOpenExternally = { localPath?.let(Playback::open) },
                        onMarkWatched = { episode?.let { state.setWatched(it.path, true) } },
                    )
                }
            }

            if (player != null && !fullscreen) {
                PlayerControls(
                    request = request,
                    player = player,
                    seekPreview = seekPreview,
                    onSeekPreview = { seekPreview = it },
                    onBack = onBack,
                    onNext = nextEpisode?.let { next -> { onOpen(state.playerRequest(series!!, next)) } },
                    onOpenExternally = localPath?.let { path -> { Playback.open(path) } },
                    onFullscreen = { state.applyWindowFullscreen(true) },
                    onRememberDub = { language -> state.rememberDub(seriesTitle, language) },
                )
            }
        }
    }
}

@Composable
private fun PlayerControls(
    request: PlayerRequest,
    player: DesktopPlayer,
    seekPreview: Long?,
    onSeekPreview: (Long?) -> Unit,
    onBack: () -> Unit,
    onNext: (() -> Unit)?,
    onOpenExternally: (() -> Unit)?,
    onFullscreen: () -> Unit,
    onRememberDub: (String) -> Unit,
) {
    val duration = player.durationMs.coerceAtLeast(0L)
    val position = (seekPreview ?: player.positionMs).coerceIn(0L, maxOf(duration, 0L))
    // The track lists open inside the control bar: a popup would be drawn underneath the video
    // surface, which is a heavyweight AWT canvas that always paints on top of Compose popups.
    var captionsOpen by remember { mutableStateOf(false) }
    var audioOpen by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xF21B1B1F))
            .padding(horizontal = 20.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← Back") }
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = request.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (request.subtitle.isNotBlank()) {
                    Text(
                        text = request.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            AudioSelector(player, audioOpen) {
                audioOpen = !audioOpen
                if (audioOpen) captionsOpen = false
            }
            Spacer(Modifier.width(4.dp))
            CaptionSelector(player, captionsOpen) {
                captionsOpen = !captionsOpen
                if (captionsOpen) audioOpen = false
            }
            Spacer(Modifier.width(4.dp))
            SeekGlyphButton(backward = true) { player.seekTo(player.positionMs - SEEK_STEP_MS) }
            PlayPauseButton(player)
            SeekGlyphButton(backward = false) { player.seekTo(player.positionMs + SEEK_STEP_MS) }
            FullscreenButton(onFullscreen)
            if (onNext != null) {
                TextButton(onClick = onNext) { Text("Next episode") }
            }
            if (onOpenExternally != null) {
                TextButton(onClick = onOpenExternally) { Text("System player") }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(formatTime(position), style = MaterialTheme.typography.bodySmall, color = Color.White)
            Slider(
                value = if (duration > 0) position.toFloat() / duration else 0f,
                onValueChange = { fraction -> onSeekPreview((fraction * duration).toLong()) },
                onValueChangeFinished = {
                    seekPreview?.let(player::seekTo)
                    onSeekPreview(null)
                },
                enabled = duration > 0,
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
            )
            Text(formatTime(duration), style = MaterialTheme.typography.bodySmall, color = Color.White)
        }

        player.errorMessage?.let {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                if (player.canRetry) {
                    TextButton(onClick = player::retry) { Text("Retry") }
                }
            }
        }

        player.errorDetail?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (audioOpen) {
            AudioTrackList(
                player = player,
                onPick = { track ->
                    player.selectAudio(track.id)
                    // Remembered per series, so the next episode starts on this dub.
                    onRememberDub(track.lang.ifBlank { track.label })
                },
                onClose = { audioOpen = false },
            )
        }

        if (captionsOpen) {
            CaptionTrackList(player) { captionsOpen = false }
        }
    }
}

/**
 * Audio picker: every dub of this cast, whether the stream carries them or the cast sent one file
 * per track. The phone's track is applied on arrival, so this starts on the dub it was playing.
 */
@Composable
private fun AudioSelector(player: DesktopPlayer, open: Boolean, onToggle: () -> Unit) {
    // Casts arrive paused sometimes, and libvlc only lists the tracks once the stream is parsed,
    // so the list is re-read here instead of waiting for playback.
    LaunchedEffect(player) {
        while (true) {
            player.refreshAudio()
            delay(1_000)
        }
    }
    val tracks = player.audioTracks
    val on = tracks.any { it.id == player.selectedAudioId }

    TextButton(
        onClick = onToggle,
        modifier = Modifier.width(74.dp).height(40.dp),
        contentPadding = PaddingValues(0.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "Audio",
                style = MaterialTheme.typography.titleSmall,
                color = if (on || open) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            Spacer(Modifier.width(3.dp))
            Canvas(Modifier.size(6.dp)) {
                drawCircle(
                    color = if (on) Color(0xFF6CD97A) else Color.White.copy(alpha = 0.3f),
                )
            }
        }
    }
}

/**
 * The audio tracks of this cast, listed in the control bar itself.
 *
 * Same reason as the caption list: the video is a heavyweight AWT canvas that paints over Compose
 * popups, so the tracks take room in the bar and the picture shrinks by that much.
 */
@Composable
private fun AudioTrackList(
    player: DesktopPlayer,
    onPick: (AudioTrack) -> Unit,
    onClose: () -> Unit,
) {
    val tracks = player.audioTracks
    Surface(
        color = Color(0xFF26262C),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Audio tracks for this cast",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onClose) { Text("Close") }
            }

            if (tracks.isEmpty()) {
                Text(
                    text = "No audio tracks yet — they appear once the stream is parsed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 6.dp),
                )
            }
            tracks.forEach { track ->
                SelectorRow(
                    label = track.label,
                    selected = track.id == player.selectedAudioId,
                    onClick = {
                        onPick(track)
                        onClose()
                    },
                )
            }
        }
    }
}

/**
 * Caption picker: the files the cast sent, plus any captions the stream carries itself.
 *
 * The phone's selection is applied on arrival, so this starts on the track the phone was showing.
 *
 * The button keeps a fixed shape ("CC" plus a dot when captions are on) instead of printing the
 * track name: a long label like "English (Signs & Songs@EMBER)" used to widen the control bar and
 * push the play button and the picker itself out of the window. The full names are in the list.
 */
@Composable
private fun CaptionSelector(player: DesktopPlayer, open: Boolean, onToggle: () -> Unit) {
    // Casts arrive paused sometimes, and libvlc only announces the caption file's track on its
    // next position tick, so the list is re-read here instead of waiting for playback.
    LaunchedEffect(player) {
        while (true) {
            player.refreshCaptions()
            delay(1_000)
        }
    }
    val tracks = player.captionTracks
    val on = tracks.any { it.id == player.selectedCaptionId }

    TextButton(
        onClick = onToggle,
        modifier = Modifier.width(66.dp).height(40.dp),
        contentPadding = PaddingValues(0.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "CC",
                style = MaterialTheme.typography.titleSmall,
                color = if (on || open) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            Spacer(Modifier.width(3.dp))
            Canvas(Modifier.size(6.dp)) {
                drawCircle(
                    color = if (on) Color(0xFF6CD97A) else Color.White.copy(alpha = 0.3f),
                )
            }
        }
    }
}

/**
 * The caption tracks of this cast, listed in the control bar itself.
 *
 * No popup: the video is a heavyweight AWT canvas that paints over Compose popups, so a dropdown
 * near the picture was hidden behind it. The list takes room in the bar instead, and the picture
 * shrinks by that much.
 */
@Composable
private fun CaptionTrackList(player: DesktopPlayer, onClose: () -> Unit) {
    val tracks = player.captionTracks
    Surface(
        color = Color(0xFF26262C),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Captions for this cast",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onClose) { Text("Close") }
            }

            SelectorRow(
                label = "Off",
                selected = tracks.none { it.id == player.selectedCaptionId },
                onClick = {
                    player.turnCaptionsOff()
                    onClose()
                },
            )
            if (tracks.isEmpty()) {
                Text(
                    text = "No caption tracks yet — they appear as soon as the cast's caption files arrive.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 6.dp),
                )
            }
            tracks.forEach { track ->
                SelectorRow(
                    label = track.label,
                    selected = track.id == player.selectedCaptionId,
                    onClick = {
                        player.selectCaption(track.id)
                        onClose()
                    },
                )
            }
        }
    }
}

/** One row of a track list: a tick for the selected track, then its name. */
@Composable
private fun SelectorRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 4.dp),
    ) {
        Text(
            text = if (selected) "\u2713" else " ",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.width(18.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 620.dp),
        )
    }
}

/**
 * Fullscreen toggle. The screen fills with the picture and the control bar is hidden, which is the
 * point of it; Esc or F brings the controls back. Drawn here rather than as an icon font glyph so
 * the button keeps the same shape on every machine.
 */
@Composable
private fun FullscreenButton(onClick: () -> Unit) {
    TextButton(onClick = onClick) {
        val color = LocalContentColor.current
        Row(verticalAlignment = Alignment.CenterVertically) {
            Canvas(Modifier.size(16.dp)) {
                val stroke = size.width * 0.16f
                val len = size.width * 0.34f
                listOf(
                    Offset(0f, 0f) to Offset(len, 0f),
                    Offset(0f, 0f) to Offset(0f, len),
                    Offset(size.width, 0f) to Offset(size.width - len, 0f),
                    Offset(size.width, 0f) to Offset(size.width, len),
                    Offset(0f, size.height) to Offset(len, size.height),
                    Offset(0f, size.height) to Offset(0f, size.height - len),
                    Offset(size.width, size.height) to Offset(size.width - len, size.height),
                    Offset(size.width, size.height) to Offset(size.width, size.height - len),
                ).forEach { (start, end) ->
                    drawLine(color, start, end, strokeWidth = stroke)
                }
            }
            Spacer(Modifier.width(6.dp))
            Text("Fullscreen", style = MaterialTheme.typography.labelLarge)
        }
    }
}

/** Play/pause drawn as a triangle and two bars, so the controls stay icon-only. */
@Composable
private fun PlayPauseButton(player: DesktopPlayer) {
    IconButton(onClick = player::togglePlayPause) {
        val color = LocalContentColor.current
        Canvas(Modifier.size(26.dp)) {
            if (player.playing) {
                val bar = size.width * 0.28f
                val gap = size.width * 0.16f
                val radius = CornerRadius(bar * 0.2f)
                drawRoundRect(color, Offset(0f, 0f), Size(bar, size.height), radius)
                drawRoundRect(color, Offset(bar + gap, 0f), Size(bar, size.height), radius)
            } else {
                val triangle = DrawPath().apply {
                    moveTo(size.width * 0.1f, 0f)
                    lineTo(size.width, size.height / 2f)
                    lineTo(size.width * 0.1f, size.height)
                    close()
                }
                drawPath(triangle, color)
            }
        }
    }
}

/** Rewind/forward ten seconds as a pair of arrows pointing the way it seeks. */
@Composable
private fun SeekGlyphButton(backward: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        val color = LocalContentColor.current
        Canvas(Modifier.size(22.dp)) {
            val arrow = size.width * 0.44f
            val near = if (backward) size.width - arrow else 0f
            val far = if (backward) 0f else size.width - arrow
            listOf(near, far).forEach { x ->
                val path = DrawPath().apply {
                    if (backward) {
                        moveTo(x + arrow, 0f)
                        lineTo(x, size.height / 2f)
                        lineTo(x + arrow, size.height)
                    } else {
                        moveTo(x, 0f)
                        lineTo(x + arrow, size.height / 2f)
                        lineTo(x, size.height)
                    }
                    close()
                }
                drawPath(path, color)
            }
        }
    }
}

@Composable
private fun PlayerFallback(
    localPath: Path?,
    onOpenExternally: () -> Unit,
    onMarkWatched: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("In-app player unavailable", style = MaterialTheme.typography.headlineSmall, color = Color.White)
        Spacer(Modifier.height(10.dp))
        Text(
            text = "Install VLC (64-bit) so episodes can play inside Anikku, with resume positions " +
                "and casts from the Android app. Without VLC, episodes open in your system player.",
            style = MaterialTheme.typography.bodyMedium,
            color = Color.White.copy(alpha = 0.75f),
            textAlign = TextAlign.Center,
            modifier = Modifier.width(560.dp),
        )
        Spacer(Modifier.height(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (localPath != null) {
                Button(onClick = onOpenExternally) { Text("Open in system player") }
            }
            TextButton(onClick = onMarkWatched) { Text("Mark as watched") }
        }
    }
}
