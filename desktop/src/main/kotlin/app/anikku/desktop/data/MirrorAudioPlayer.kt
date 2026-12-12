package app.anikku.desktop.data

import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.FloatControl
import javax.sound.sampled.SourceDataLine
import kotlin.concurrent.thread
import kotlin.math.log10

/**
 * Plays the sound of a mirrored phone screen.
 *
 * The phone's screen capture carries no audio, so the phone records its playback separately and
 * serves it as raw PCM. This reads that stream and writes it to the sound card as it arrives,
 * reconnecting for as long as the mirror lasts.
 */
class MirrorAudioPlayer {
    @Volatile
    private var running = false

    @Volatile
    private var url: String? = null

    private var worker: Thread? = null

    @Volatile
    private var connection: HttpURLConnection? = null

    @Volatile
    private var line: SourceDataLine? = null

    /** Volume in percent for the mirror's sound, kept here so it survives a reconnect. */
    @Volatile
    private var volumePercent = 100

    /** Follows [frameUrl]'s phone on the audio path; stops whatever played before. */
    fun play(frameUrl: String) {
        val target = audioUrl(frameUrl)
        if (target.isBlank()) return stop()
        if (running && target == url) return
        stop()
        url = target
        running = true
        worker = thread(isDaemon = true, name = "anikku-mirror-audio") { loop(target) }
    }

    /**
     * Sets the volume of the mirrored sound.
     *
     * The phone records at whatever level the app being mirrored plays at, which is often quieter
     * than anything else on this machine, so this drives the sound card's own gain.
     */
    fun setVolume(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        if (clamped == volumePercent) return
        volumePercent = clamped
        line?.let { applyVolume(it) }
    }

    fun stop() {
        running = false
        url = null
        // Closing these unblocks a read or a write that is waiting on the phone's stream.
        runCatching { connection?.disconnect() }
        connection = null
        runCatching { line?.stop() }
        runCatching { line?.flush() }
        line = null
        worker?.interrupt()
        worker = null
    }

    private fun loop(target: String) {
        while (running) {
            try {
                streamOnce(target)
            } catch (e: Exception) {
                if (!running) return
                println("[mirror] audio: ${e.message}")
            }
            if (!running) return
            // The phone restarted its capture, or the network hiccupped.
            runCatching { Thread.sleep(RETRY_DELAY_MS) }
        }
    }

    private fun streamOnce(target: String) {
        val opened = URL(target).openConnection() as HttpURLConnection
        connection = opened
        opened.connectTimeout = TIMEOUT_MS
        opened.readTimeout = READ_TIMEOUT_MS
        opened.useCaches = false

        val sampleRate = opened.getHeaderField(HEADER_SAMPLE_RATE)?.toIntOrNull() ?: 44_100
        val channels = opened.getHeaderField(HEADER_CHANNELS)?.toIntOrNull() ?: 2
        if (opened.responseCode != HttpURLConnection.HTTP_OK) {
            println("[mirror] audio: the phone answered ${opened.responseCode}")
            opened.disconnect()
            connection = null
            return
        }

        val format = AudioFormat(sampleRate.toFloat(), 16, channels, true, false)
        val info = DataLine.Info(SourceDataLine::class.java, format)
        if (!AudioSystem.isLineSupported(info)) {
            println("[mirror] audio: this computer has no line for $format")
            opened.disconnect()
            connection = null
            runCatching { Thread.sleep(RETRY_DELAY_MS) }
            return
        }

        val output = AudioSystem.getLine(info) as SourceDataLine
        // A short buffer keeps the sound in step with the picture instead of trailing it.
        output.open(format, format.frameSize * sampleRate / 10)
        line = output
        applyVolume(output)
        output.start()
        println("[mirror] audio: playing ${sampleRate}Hz ${channels}ch from $target")
        try {
            opened.inputStream.use { input -> pump(input, output) }
        } finally {
            runCatching { output.stop() }
            runCatching { output.close() }
            if (line === output) line = null
            runCatching { opened.disconnect() }
            if (connection === opened) connection = null
        }
    }

    /** Moves the line's gain to the volume picked here, in dB where 100% is no change. */
    private fun applyVolume(output: SourceDataLine) {
        val control = runCatching {
            output.getControl(FloatControl.Type.MASTER_GAIN) as FloatControl
        }.getOrNull() ?: return
        val percent = volumePercent
        val gain = if (percent <= 0) control.minimum else 20f * log10(percent / 100f)
        runCatching { control.value = gain.coerceIn(control.minimum, control.maximum) }
    }

    /**
     * Moves the phone's samples to the sound card.
     *
     * The HTTP stream arrives in whatever pieces the network hands over, and a sound line refuses
     * anything that is not a whole number of frames, so a partial frame is carried into the next
     * read instead of being written on its own.
     */
    private fun pump(input: InputStream, output: SourceDataLine) {
        val frameSize = output.format.frameSize
        val bytesPerSecond = frameSize * output.format.sampleRate.toInt()
        val buffer = ByteArray(bytesPerSecond / 20)
        // Half a second of lead is already audible as a delay, so anything past that is stale.
        val maxLead = bytesPerSecond / 2
        val discarded = ByteArray(frameSize * 64)
        var carried = 0
        while (running) {
            // The picture always shows the newest frame, so a backlog this large would leave the
            // sound behind it: drop the stale samples and catch up with the phone's clock.
            val backlog = runCatching { input.available() }.getOrDefault(0)
            if (backlog > maxLead) {
                var dropped = 0
                val target = backlog - bytesPerSecond / 4
                while (dropped < target) {
                    val read = input.read(discarded, 0, minOf(discarded.size, target - dropped))
                    if (read <= 0) return
                    dropped += read
                }
                continue
            }
            val read = input.read(buffer, carried, buffer.size - carried)
            if (read <= 0) return
            val total = carried + read
            val wholeFrames = total - total % frameSize
            if (wholeFrames > 0) output.write(buffer, 0, wholeFrames)
            carried = total - wholeFrames
            if (carried > 0) System.arraycopy(buffer, wholeFrames, buffer, 0, carried)
        }
    }

    companion object {
        /** Where the phone serves the mirror's sound, next to the frames. */
        fun audioUrl(frameUrl: String): String =
            frameUrl.trim().replace("/mirror/frame", "/mirror/audio", ignoreCase = true)

        private const val HEADER_SAMPLE_RATE = "X-Sample-Rate"
        private const val HEADER_CHANNELS = "X-Channels"
        private const val TIMEOUT_MS = 3_000
        // A phone whose screen went to sleep stops sending for a while, and reconnecting would
        // reopen the sound line for nothing, so give a paused phone time to come back.
        private const val READ_TIMEOUT_MS = 15_000
        private const val RETRY_DELAY_MS = 500L
    }
}
