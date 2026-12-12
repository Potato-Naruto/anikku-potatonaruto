package eu.kanade.tachiyomi.data.desktopsync

import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The sound of the mirrored screen, ready for the desktop app to fetch.
 *
 * [android.media.projection.MediaProjection] carries a picture but no audio, so the phone's own
 * playback is captured separately and kept here as raw PCM. Raw samples need no decoder on the
 * desktop, where they go straight into the sound card.
 *
 * The capture service writes and the local HTTP server reads, so nothing is copied twice.
 */
object MirrorAudio {
    /** Format published with the stream; the capture replaces it with what the record reports. */
    const val DEFAULT_SAMPLE_RATE = 44_100
    const val DEFAULT_CHANNELS = 2
    const val BITS_PER_SAMPLE = 16

    @Volatile
    var sampleRate: Int = DEFAULT_SAMPLE_RATE
        private set

    @Volatile
    var channels: Int = DEFAULT_CHANNELS
        private set

    /** True while the phone is recording, so the server can refuse a stream that has no sound. */
    @Volatile
    var active: Boolean = false
        private set

    private val lock = ReentrantLock()
    private val hasAudio = lock.newCondition()
    private val chunks = ArrayDeque<ByteArray>()
    private var queued = 0

    /**
     * Roughly 1.5 seconds of audio: enough to ride out a stall in the Wi-Fi, short enough that the
     * sound never drifts far behind the picture.
     */
    private const val MAX_SECONDS = 1.5

    /**
     * The cap on queued bytes, worked out for the format the device actually reported.
     *
     * [start] replaces [sampleRate] and [channels] with the record's own values, so a cap derived
     * from the defaults would be wrong for any device that records at another rate or in mono.
     */
    private var maxBytes =
        (MAX_SECONDS * DEFAULT_SAMPLE_RATE * DEFAULT_CHANNELS * (BITS_PER_SAMPLE / 8)).toInt()

    fun start(recordSampleRate: Int, recordChannels: Int) {
        sampleRate = if (recordSampleRate > 0) recordSampleRate else DEFAULT_SAMPLE_RATE
        channels = if (recordChannels > 0) recordChannels else DEFAULT_CHANNELS
        maxBytes = (MAX_SECONDS * sampleRate * channels * (BITS_PER_SAMPLE / 8)).toInt()
        lock.withLock {
            chunks.clear()
            queued = 0
        }
        active = true
    }

    fun stop() {
        active = false
        lock.withLock {
            chunks.clear()
            queued = 0
            hasAudio.signalAll()
        }
    }

    /** Queues the newest samples; the oldest are dropped so the sound stays with the picture. */
    fun push(bytes: ByteArray, length: Int) {
        if (length <= 0) return
        lock.withLock {
            while (queued + length > maxBytes && chunks.isNotEmpty()) {
                queued -= chunks.removeFirst().size
            }
            chunks.addLast(bytes.copyOf(length))
            queued += length
            hasAudio.signalAll()
        }
    }

    /**
     * The queued audio as a blocking stream.
     *
     * A read waits for the next samples and returns -1 only once the capture stopped, which ends
     * the HTTP response instead of leaving a silent stream open.
     */
    fun stream(): InputStream = object : InputStream() {
        private var current: ByteArray? = null
        private var offset = 0

        override fun read(): Int {
            val one = ByteArray(1)
            val count = read(one, 0, 1)
            return if (count <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val chunk = lock.withLock {
                while (active) {
                    val pending = current
                    if (pending != null && offset < pending.size) return@withLock pending
                    if (chunks.isEmpty()) {
                        current = null
                        offset = 0
                        runCatching { hasAudio.await(WAIT_SLICE_MS, TimeUnit.MILLISECONDS) }
                    } else {
                        val next = chunks.removeFirst()
                        queued -= next.size
                        current = next
                        offset = 0
                    }
                }
                null
            } ?: return -1
            val count = minOf(len, chunk.size - offset)
            System.arraycopy(chunk, offset, buffer, off, count)
            offset += count
            return count
        }

        override fun available(): Int = lock.withLock {
            (queued + ((current?.size ?: 0) - offset)).coerceAtLeast(0)
        }
    }

    private const val WAIT_SLICE_MS = 250L
}
