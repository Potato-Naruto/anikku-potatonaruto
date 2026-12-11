package app.anikku.desktop.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.bytedeco.ffmpeg.global.avutil.AV_SAMPLE_FMT_S16
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.bytedeco.javacv.Frame
import org.bytedeco.javacv.Java2DFrameConverter
import java.awt.Color
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.ShortBuffer
import java.nio.file.Paths
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.FloatControl
import javax.sound.sampled.SourceDataLine
import javax.swing.JPanel

/**
 * In-app playback decoded by FFmpeg itself, so no media player has to be installed.
 *
 * Two things make this the engine casts default to:
 *  - A source that keeps its audio in a separate file (common for anime) is decoded from both
 *    inputs at once, and the picture is paced by the sound card, so the two never drift apart.
 *    libvlc needs the audio as an `input-slave`, which is what made casts play out of sync.
 *  - There is no heavyweight native window: frames are painted into a plain Swing panel, which
 *    the Compose player embeds the same way.
 *
 * Captions are drawn by [CaptionOverlay] from the caption files the cast sent, exactly as the VLC
 * engine does, so the CC button and the settings behave the same on both engines.
 */
class FfmpegDesktopPlayer private constructor() : DesktopPlayer {
    private val panel = VideoPanel()
    private val captionOverlay = CaptionOverlay()

    @Volatile
    private var captionStyle = CaptionStyle()

    @Volatile
    private var captionSettings = CaptionSettings()

    /** Caption files the cast offered, in the order the selector lists them. */
    @Volatile
    private var captionFiles: List<PlayerSubtitle> = emptyList()

    /** Parsed caption lines per track id, filled as each file is fetched. */
    private val cuesByTrack = java.util.concurrent.ConcurrentHashMap<Int, List<CaptionCue>>()

    /** Audio files the cast offered; the phone's own choice is first. */
    @Volatile
    private var castAudio: List<PlayerAudio> = emptyList()

    @Volatile
    private var lastCaptionPaint = 0L

    private var session: Session? = null

    /** Last request, so the Retry button can start it again without another cast. */
    @Volatile
    private var lastRequest: Request? = null

    /** Volume in percent, kept here because it is re-applied to every new audio line. */
    @Volatile
    private var volumePercent = 100

    override val surface: Component
        get() = panel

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

    override var errorDetail by mutableStateOf<String?>(null)
        private set

    override val canRetry: Boolean
        get() = lastRequest != null

    override var audioTracks by mutableStateOf<List<AudioTrack>>(emptyList())
        private set

    override var selectedAudioId by mutableStateOf(-1)
        private set

    override var captionTracks by mutableStateOf<List<CaptionTrack>>(emptyList())
        private set

    override var selectedCaptionId by mutableStateOf(NO_TRACK)
        private set

    private data class Request(
        val mrl: String,
        val startPositionMs: Long,
        val headers: Map<String, String>,
        val subtitles: List<PlayerSubtitle>,
        val style: CaptionStyle,
        val settings: CaptionSettings,
        val audio: List<PlayerAudio>,
        val preferredAudio: String?,
    )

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
        println("[ffmpeg] open $mrl start=$startPositionMs audio=${audio.size} subtitles=${subtitles.size}")
        lastRequest = Request(mrl, startPositionMs, headers, subtitles, style, settings, audio, preferredAudio)
        captionStyle = style
        captionSettings = settings
        captionOverlay.setStyle(style)
        captionOverlay.setSettings(settings)

        captionFiles = subtitles.filter { it.url.isNotBlank() }.distinctBy { it.url }
        cuesByTrack.clear()
        captionTracks = captionFiles.mapIndexed { index, subtitle ->
            CaptionTrack(index, subtitle.lang.ifBlank { "Track ${index + 1}" })
        }
        selectedCaptionId = captionFiles.indexOfFirst { it.selected }
        if (selectedCaptionId >= 0) {
            loadCaptionFiles(headers, only = selectedCaptionId)
        } else {
            captionOverlay.setCues(emptyList())
        }

        // The phone's track first, then the remembered dub, so a cast opens on the language this
        // series was last watched in here.
        val tracks = audio.filter { it.url.isNotBlank() }
            .distinctBy { it.url }
            .let { list -> list.distinctBy { it.lang.lowercase().ifBlank { it.url } } }
        castAudio = tracks
        audioTracks = tracks.mapIndexed { index, track ->
            AudioTrack(index, track.lang.ifBlank { "Audio ${index + 1}" }, track.lang)
        } + if (tracks.isEmpty()) {
            emptyList()
        } else {
            // The stream's own audio stays offered last, so a cast whose phone was playing the
            // video's audio can be switched back to it from the selector.
            listOf(AudioTrack(tracks.size, "In the video"))
        }
        selectedAudioId = preferredAudioIndex(tracks, preferredAudio)

        finished = false
        errorMessage = null
        errorDetail = null
        positionMs = startPositionMs
        durationMs = 0
        playing = false
        start(restart = false)
    }

    /**
     * Entry of the audio selector to open on: the remembered dub, else the phone's track, else the
     * stream's own audio (the selector's last entry) when the phone was playing that.
     */
    private fun preferredAudioIndex(tracks: List<PlayerAudio>, preferred: String?): Int {
        if (tracks.isEmpty()) return NO_TRACK
        if (!preferred.isNullOrBlank()) {
            val match = tracks.indexOfFirst { dubMatches(it.lang, preferred) }
            if (match >= 0) return match
        }
        val selected = tracks.indexOfFirst { it.selected }
        return if (selected >= 0) selected else tracks.size
    }

    private fun start(restart: Boolean) {
        val request = lastRequest ?: return
        session?.stop()
        if (restart) {
            finished = false
            errorMessage = null
            errorDetail = null
        }
        val created = Session(
            videoUrl = request.mrl,
            audioUrl = castAudio.getOrNull(selectedAudioId)?.url,
            headers = request.headers,
            startMs = positionMs,
        )
        session = created
        created.start()
    }

    override fun retry() {
        val request = lastRequest ?: return
        println("[ffmpeg] retry ${request.mrl}")
        positionMs = request.startPositionMs
        start(restart = true)
    }

    override fun togglePlayPause() {
        val current = session ?: return
        current.togglePause()
        playing = !current.paused
        if (!current.paused) finished = false
    }

    override fun seekTo(positionMs: Long) {
        val target = positionMs.coerceAtLeast(0L)
        this.positionMs = target
        if (durationMs > 0) this.positionMs = target.coerceIn(0L, durationMs)
        session?.seekTo(target)
        paintCaptions(force = true)
    }

    override fun setVolume(percent: Int) {
        volumePercent = percent.coerceIn(0, 100)
        session?.setVolume(volumePercent)
    }

    /** Switching dub re-opens the stream from here with the other audio file, keeping the spot. */
    override fun selectAudio(id: Int) {
        // [id] == castAudio.size is the stream's own audio, which has no file of its own.
        if (id !in 0..castAudio.size || id == selectedAudioId) return
        selectedAudioId = id
        val label = audioTracks.firstOrNull { it.id == id }?.label ?: "track $id"
        println("[ffmpeg] audio track selected: $id ($label)")
        start(restart = true)
    }

    override fun refreshAudio() = Unit

    override fun refreshCaptions() = paintCaptions(force = true)

    override fun selectCaption(id: Int) {
        selectedCaptionId = id
        if (id >= 0) loadCaptionFiles(lastRequest?.headers.orEmpty(), only = id)
        paintCaptions(force = true)
    }

    override fun turnCaptionsOff() = selectCaption(NO_TRACK)

    override fun applyCaptionSettings(settings: CaptionSettings) {
        captionSettings = settings
        captionOverlay.setSettings(settings)
        paintCaptions(force = true)
    }

    override fun release() {
        session?.stop()
        session = null
        lastRequest = null
        castAudio = emptyList()
        captionFiles = emptyList()
        captionTracks = emptyList()
        selectedCaptionId = NO_TRACK
        cuesByTrack.clear()
        playing = false
        captionOverlay.dispose()
    }

    /** Fetches and parses the cast's caption files, so the overlay can draw any of them. */
    private fun loadCaptionFiles(headers: Map<String, String>, only: Int? = null) {
        val targets = captionFiles.withIndex().filter { only == null || it.index == only }
        if (targets.isEmpty()) return
        val thread = Thread {
            targets.forEach { (index, subtitle) ->
                if (cuesByTrack.containsKey(index)) return@forEach
                val local = downloadCaption(subtitle.url, headers) ?: return@forEach
                val cues = runCatching { CaptionFile.parse(File(local)) }.getOrDefault(emptyList())
                cuesByTrack[index] = cues
                println("[ffmpeg] captions \"${subtitle.lang}\" loaded, lines=${cues.size}")
            }
            paintCaptions(force = true)
        }
        thread.isDaemon = true
        thread.name = "anikku-ffmpeg-captions"
        thread.start()
    }

    /** @return a local copy of the caption file, or null when the host will not serve it. */
    private fun downloadCaption(url: String, headers: Map<String, String>): String? {
        if (!url.startsWith("http")) return url.takeIf { File(it).isFile }
        return runCatching {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = CAPTION_TIMEOUT_MS
            connection.readTimeout = CAPTION_TIMEOUT_MS
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (connection.responseCode !in 200..299) {
                println("[ffmpeg] caption file answered ${connection.responseCode}")
                return@runCatching null
            }
            val extension = url.substringAfterLast('.').substringBefore('?').take(4).ifBlank { "ass" }
            val file = File.createTempFile("anikku-caption-", ".$extension")
            file.deleteOnExit()
            connection.inputStream.use { input -> file.outputStream().use { input.copyTo(it) } }
            file.takeIf { it.length() > 0 }?.absolutePath
        }.getOrElse {
            println("[ffmpeg] caption file could not be fetched: ${it.message}")
            null
        }
    }

    /** Draws the caption lines covering the current position over the picture. */
    private fun paintCaptions(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastCaptionPaint < CAPTION_PAINT_MS) return
        lastCaptionPaint = now
        val cues = cuesByTrack[selectedCaptionId].orEmpty()
        captionOverlay.attach(panel)
        captionOverlay.setStyle(captionStyle)
        captionOverlay.setSettings(captionSettings)
        captionOverlay.setVideoAspect(panel.aspect)
        captionOverlay.setCues(CaptionFile.cuesAt(cues, positionMs))
        captionOverlay.syncBounds()
    }

    /**
     * One opened stream: the picture, the audio line and the thread reading them.
     *
     * When the cast carries its audio as a separate file, both inputs are decoded together and the
     * picture waits for the sound card, which is what keeps the two in step.
     */
    private inner class Session(
        private val videoUrl: String,
        private val audioUrl: String?,
        private val headers: Map<String, String>,
        startMs: Long,
    ) {
        @Volatile
        private var alive = true

        @Volatile
        var paused = false
            private set

        private val lock = Object()
        private val converter = Java2DFrameConverter()

        @Volatile
        private var seekTarget = startMs

        @Volatile
        private var seekGeneration = 0

        /** Media position the sound card has reached, used as the playback clock. */
        @Volatile
        private var audioReachedMs = startMs.toDouble()

        /** Set once the first audio frame reaches the sound card, so it is logged once. */
        @Volatile
        private var audioFlowing = false

        private var videoGrabber: FFmpegFrameGrabber? = null
        private var audioGrabber: FFmpegFrameGrabber? = null
        private var line: SourceDataLine? = null
        private var videoThread: Thread? = null
        private var audioThread: Thread? = null

        fun start() {
            val readAudioApart = audioUrl != null
            val video = Thread({ run(readAudioApart) }, "anikku-ffmpeg-video").apply { isDaemon = true }
            videoThread = video
            video.start()
        }

        fun stop() {
            alive = false
            synchronized(lock) { lock.notifyAll() }
            videoThread?.interrupt()
            audioThread?.interrupt()
            closeMedia()
        }

        fun togglePause() {
            paused = !paused
            synchronized(lock) { lock.notifyAll() }
            val current = line ?: return
            if (paused) {
                runCatching { current.stop() }
            } else {
                runCatching { current.start() }
            }
        }

        fun seekTo(ms: Long) {
            seekTarget = ms
            seekGeneration++
            synchronized(lock) { lock.notifyAll() }
        }

        fun setVolume(percent: Int) {
            val current = line ?: return
            runCatching {
                val control = current.getControl(FloatControl.Type.MASTER_GAIN) as FloatControl
                control.value = gainFor(percent)
            }
        }

        private fun run(readAudioApart: Boolean) {
            try {
                val video = openGrabber(videoUrl)
                videoGrabber = video
                // javacv reports the length in microseconds; the player works in milliseconds.
                if (durationMs <= 0) durationMs = (video.lengthInTime / 1000).coerceAtLeast(0L)
                playing = true
                if (!readAudioApart) {
                    if (video.audioChannels > 0 && video.sampleRate > 0) {
                        openLine(video.sampleRate, video.audioChannels)
                    }
                    readTogether(video)
                } else {
                    val audio = openGrabber(audioUrl!!).apply { setSampleFormat(AV_SAMPLE_FMT_S16) }
                    audioGrabber = audio
                    openLine(audio.sampleRate, audio.audioChannels)
                    startAudioReader(audio)
                    readVideoWithAudio(audio)
                }
            } catch (e: Exception) {
                if (alive) fail(e)
            } finally {
                playing = false
                closeMedia()
            }
        }

        private fun openGrabber(url: String): FFmpegFrameGrabber {
            val grabber = FFmpegFrameGrabber(localPath(url))
            val headerLines = buildString {
                header(headers, "Referer")?.let { append("Referer: ").append(it).append("\r\n") }
                header(headers, "User-Agent")?.let { append("User-Agent: ").append(it).append("\r\n") }
            }
            if (headerLines.isNotEmpty()) grabber.setOption("headers", headerLines)
            header(headers, "User-Agent")?.let { grabber.setOption("user_agent", it) }
            grabber.setOption("rw_timeout", "$NETWORK_TIMEOUT_US")
            grabber.setOption("reconnect", "1")
            grabber.setOption("reconnect_streamed", "1")
            // A known output format for the sound card: FFmpeg resamples into it, so every frame
            // arrives as interleaved signed 16-bit whatever the source carried.
            grabber.setSampleRate(AUDIO_SAMPLE_RATE)
            grabber.setAudioChannels(AUDIO_CHANNELS)
            grabber.setSampleFormat(AV_SAMPLE_FMT_S16)
            grabber.start()
            // Seeking is only honoured once the demuxer is open, so the resume position is asked
            // for here: the next grab jumps there instead of starting at the beginning.
            if (seekTarget > 0) grabber.setTimestamp(seekTarget * 1000)
            return grabber
        }

        /**
         * Turns a `file:` address into a plain path.
         *
         * An episode from the library is handed over as `file:///C:/…`, which FFmpeg's own file
         * protocol refuses on Windows (it reads the drive as a host name), so the engine passes
         * the path it means instead.
         */
        private fun localPath(url: String): String {
            if (!url.startsWith("file:")) return url
            return runCatching { Paths.get(URI(url)).toString() }.getOrDefault(url)
        }

        /** Opens the sound card, so [line] paces playback and [setVolume] has something to drive. */
        private fun openLine(sampleRate: Int, channels: Int) {
            if (sampleRate <= 0 || channels <= 0) return
            runCatching {
                val format = AudioFormat(sampleRate.toFloat(), 16, channels, true, false)
                val created = AudioSystem.getSourceDataLine(format)
                created.open(format, sampleRate * channels * 2 / 2)
                created.start()
                line = created
                setVolume(volumePercent)
                println("[ffmpeg] audio line ${sampleRate}Hz ${channels}ch")
            }.onFailure {
                println("[ffmpeg] no audio output: ${it.message}")
            }
        }

        /** The picture and the sound come from one input, so the demuxer keeps them in step. */
        private fun readTogether(grabber: FFmpegFrameGrabber) {
            var appliedSeek = 0
            var failures = 0
            val frameIntervalMs = 1000.0 / (grabber.frameRate.takeIf { it > 1.0 } ?: DEFAULT_FRAME_RATE)
            var clockStart = 0L
            var clockBaseMs = 0L
            var clockGeneration = 0
            var firstTimestamp = -1L
            var lastTimestamp = -1L
            var framesDrawn = 0L
            while (alive) {
                appliedSeek = applySeek(grabber, appliedSeek)
                if (seekGeneration != clockGeneration) {
                    // The clock restarts at the position just asked for.
                    clockGeneration = seekGeneration
                    clockStart = 0L
                    lastTimestamp = -1L
                }
                awaitUnpaused()
                if (!alive) return
                val frame = try {
                    grabber.grab() ?: break
                } catch (e: Exception) {
                    // A damaged packet must not end the episode: one corrupt frame is skipped, a
                    // run of them is a dead stream and is reported.
                    if (++failures > MAX_FRAME_FAILURES) throw e
                    println("[ffmpeg] skipping a bad frame: ${e.message}")
                    continue
                }
                failures = 0
                val timestamp = grabber.timestamp
                writeSamples(frame)
                if (frame.image == null) continue
                if (clockStart == 0L) {
                    clockStart = System.currentTimeMillis()
                    clockBaseMs = positionMs
                    firstTimestamp = timestamp
                    framesDrawn = 0
                }
                // A stream whose packets carry no timestamps is played on its frame rate instead,
                // so it still runs at normal speed and its progress bar still moves.
                val timed = timestamp > 0 && timestamp != lastTimestamp
                if (timed) lastTimestamp = timestamp
                val elapsedMs = if (timed) {
                    ((timestamp - firstTimestamp) / 1000.0).coerceAtLeast(0.0)
                } else {
                    framesDrawn * frameIntervalMs
                }
                framesDrawn++
                positionMs = if (timed) timestamp / 1000 else clockBaseMs + (System.currentTimeMillis() - clockStart)
                draw(frame)
                awaitClock(clockStart + elapsedMs.toLong())
                paintCaptions()
            }
            onEndOfStream()
        }

        /** Holds the picture until [deadline], so a stream never runs faster than real time. */
        private fun awaitClock(deadline: Long) {
            while (alive && !paused) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) return
                try {
                    Thread.sleep(remaining.coerceAtMost(50))
                } catch (e: InterruptedException) {
                    return
                }
            }
        }

        /** The sound is read on its own thread so the picture can follow the sound card. */
        private fun startAudioReader(grabber: FFmpegFrameGrabber) {
            val reader = Thread({
                var appliedSeek = 0
                var audioFailures = 0
                try {
                    while (alive) {
                        appliedSeek = applySeek(grabber, appliedSeek)
                        awaitUnpaused()
                        if (!alive) return@Thread
                        val frame = try {
                            grabber.grabSamples() ?: break
                        } catch (e: Exception) {
                            if (++audioFailures > MAX_FRAME_FAILURES) throw e
                            println("[ffmpeg] skipping a bad audio frame: ${e.message}")
                            continue
                        }
                        audioFailures = 0
                        writeSamples(frame)
                        val buffered = bufferedMs()
                        audioReachedMs = grabber.timestamp / 1000.0 - buffered
                    }
                } catch (e: Exception) {
                    if (alive) {
                        println("[ffmpeg] audio reader stopped: ${e.message}")
                    }
                }
            }, "anikku-ffmpeg-audio").apply { isDaemon = true }
            audioThread = reader
            reader.start()
        }

        /** Shows each frame when the sound card reaches it; drops frames when the picture lags. */
        private fun readVideoWithAudio(grabber: FFmpegFrameGrabber) {
            var appliedSeek = 0
            var failures = 0
            while (alive) {
                appliedSeek = applySeek(grabber, appliedSeek)
                awaitUnpaused()
                if (!alive) return
                val frame = try {
                    grabber.grabImage() ?: break
                } catch (e: Exception) {
                    if (++failures > MAX_FRAME_FAILURES) throw e
                    println("[ffmpeg] skipping a bad frame: ${e.message}")
                    continue
                }
                failures = 0
                val timeMs = grabber.timestamp / 1000
                if (timeMs > 0) positionMs = timeMs
                awaitAudio(timeMs.toDouble())
                if (audioReachedMs >= 0 && timeMs - audioReachedMs > MAX_LAG_MS) {
                    // The sound has run ahead of this picture; skip frames until they catch up.
                    continue
                }
                draw(frame)
                paintCaptions()
            }
            onEndOfStream()
        }

        /** Waits until the sound card is within [LEAD_MS] of the frame's own position. */
        private fun awaitAudio(frameMs: Double) {
            while (alive && audioReachedMs >= 0 && frameMs > audioReachedMs + LEAD_MS) {
                try {
                    Thread.sleep(5)
                } catch (e: InterruptedException) {
                    return
                }
            }
        }

        private fun applySeek(grabber: FFmpegFrameGrabber, applied: Int): Int {
            val generation = seekGeneration
            if (generation == applied) return applied
            val target = seekTarget
            runCatching { grabber.setTimestamp(target * 1000) }
            runCatching { line?.flush() }
            // The clock restarts from the requested spot, so the picture waits for the sound that
            // is about to resume there instead of racing ahead of it.
            audioReachedMs = target.toDouble()
            positionMs = target
            paintCaptions(force = true)
            return generation
        }

        private fun awaitUnpaused() {
            if (!paused) return
            synchronized(lock) {
                while (alive && paused) {
                    runCatching { lock.wait(250) }
                }
            }
        }

        private fun draw(frame: Frame) {
            val image = runCatching { converter.getBufferedImage(frame) }.getOrNull() ?: return
            panel.show(image)
        }

        /** Writes one decoded audio frame to the sound card, which blocks until it is due. */
        private fun writeSamples(frame: Frame) {
            val current = line ?: return
            val buffers = frame.samples ?: return
            val channels = if (frame.audioChannels > 0) frame.audioChannels else current.format.channels
            val shorts = interleaved(buffers, channels) ?: return
            if (shorts.isEmpty()) return
            if (!audioFlowing) {
                audioFlowing = true
                println("[ffmpeg] audio frames flowing (${current.format.sampleRate}Hz ${channels}ch)")
            }
            val bytes = ByteArray(shorts.size * 2)
            var index = 0
            for (sample in shorts) {
                val value = sample.toInt()
                bytes[index++] = (value and 0xFF).toByte()
                bytes[index++] = ((value shr 8) and 0xFF).toByte()
            }
            runCatching { current.write(bytes, 0, bytes.size) }
        }

        /** FFmpeg hands back one interleaved buffer, or one buffer per channel. */
        private fun interleaved(buffers: Array<java.nio.Buffer>, channels: Int): ShortArray? {
            if (buffers.size == 1) {
                val single = buffers[0].duplicate() as ShortBuffer
                val out = ShortArray(single.remaining())
                single.get(out)
                return out
            }
            if (buffers.size < channels) return null
            val planes = buffers.map { (it.duplicate() as ShortBuffer).also { plane -> plane.rewind() } }
            val frames = planes.first().remaining()
            val out = ShortArray(frames * channels)
            var index = 0
            for (frameIndex in 0 until frames) {
                for (channel in 0 until channels) {
                    out[index++] = planes[channel].get(frameIndex)
                }
            }
            return out
        }

        private fun bufferedMs(): Double {
            val current = line ?: return 0.0
            val bytesPerSecond = current.format.frameRate * current.format.frameSize
            if (bytesPerSecond <= 0) return 0.0
            return current.bufferSize * 1000.0 / bytesPerSecond / 2.0
        }

        private fun onEndOfStream() {
            if (!alive) return
            playing = false
            finished = true
            if (durationMs > 0) positionMs = durationMs
            println("[ffmpeg] end of stream at ${positionMs}ms")
        }

        private fun fail(error: Throwable) {
            if (errorMessage != null) return
            println("[ffmpeg] playback failed: ${error.stackTraceToString()}")
            playing = false
            errorMessage = "This video could not be played."
            errorDetail = listOfNotNull(videoUrl, error.message).joinToString(" — ")
        }

        private fun closeMedia() {
            runCatching { line?.stop() }
            runCatching { line?.close() }
            line = null
            runCatching { videoGrabber?.close() }
            runCatching { audioGrabber?.close() }
            videoGrabber = null
            audioGrabber = null
        }
    }

    /** The panel the decoded picture is painted into. */
    private class VideoPanel : JPanel() {
        @Volatile
        private var picture: BufferedImage? = null

        @Volatile
        var aspect: Double? = null
            private set

        init {
            background = Color.BLACK
            isOpaque = true
        }

        fun show(image: BufferedImage) {
            picture = image
            aspect = if (image.height > 0) image.width.toDouble() / image.height else null
            repaint()
        }

        override fun paintComponent(g: Graphics) {
            g.color = Color.BLACK
            g.fillRect(0, 0, width, height)
            val image = picture ?: return
            if (width <= 0 || height <= 0) return
            val scale = minOf(width.toDouble() / image.width, height.toDouble() / image.height)
            val drawWidth = (image.width * scale).toInt().coerceAtLeast(1)
            val drawHeight = (image.height * scale).toInt().coerceAtLeast(1)
            val graphics = g as Graphics2D
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            graphics.drawImage(
                image,
                (width - drawWidth) / 2,
                (height - drawHeight) / 2,
                drawWidth,
                drawHeight,
                null,
            )
        }
    }

    companion object {
        /** FFmpeg's id for "no caption track", matching the VLC engine's selector. */
        private const val NO_TRACK = -1

        private const val CAPTION_TIMEOUT_MS = 10_000

        /** How often the caption overlay is refreshed while the picture moves. */
        private const val CAPTION_PAINT_MS = 80L

        /** A network read that takes longer than this is treated as a dead stream. */
        private const val NETWORK_TIMEOUT_US = 15_000_000

        /** How far ahead of the sound the next picture may be shown. */
        private const val LEAD_MS = 40.0

        /** A picture further behind the sound than this is dropped instead of shown. */
        private const val MAX_LAG_MS = 400.0

        /** Frame rate assumed for a stream whose packets carry no timestamps. */
        private const val DEFAULT_FRAME_RATE = 24.0

        /** Bad frames tolerated in a row before the stream is treated as broken. */
        private const val MAX_FRAME_FAILURES = 5

        /** Format the sound card is opened in; FFmpeg converts the stream into it. */
        private const val AUDIO_SAMPLE_RATE = 48_000
        private const val AUDIO_CHANNELS = 2

        /** Percent to decibels, for the sound card's master gain. */
        private fun gainFor(percent: Int): Float {
            if (percent <= 0) return -80f
            return (20.0 * kotlin.math.log10(percent / 100.0)).toFloat().coerceIn(-80f, 6f)
        }

        private fun header(headers: Map<String, String>, name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        /** Returns null when the FFmpeg natives cannot be loaded, so VLC can take over. */
        fun createOrNull(): FfmpegDesktopPlayer? = runCatching {
            // Throws when the FFmpeg natives cannot be loaded on this machine.
            FFmpegFrameGrabber.tryLoad()
            FfmpegDesktopPlayer()
        }.getOrElse {
            println("[ffmpeg] engine unavailable: ${it.message}")
            null
        }
    }
}
