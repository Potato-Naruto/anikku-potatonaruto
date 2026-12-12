package eu.kanade.tachiyomi.data.desktopsync

import kotlinx.coroutines.flow.MutableStateFlow
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The newest screen capture, ready for the desktop app to fetch from the local HTTP server.
 *
 * The capture service writes here and the server reads it, so nothing is encoded twice. Frames are
 * JPEG so the desktop can draw them without decoding video.
 *
 * A viewer either takes [frame] one picture at a time or keeps [stream] open, which carries every
 * frame over a single connection instead of a new request per picture.
 */
object ScreenMirror {
    @Volatile
    var frame: ByteArray? = null
        private set

    /** True while a capture session is running, so the server can answer before the first frame. */
    @Volatile
    var active: Boolean = false

    /**
     * True from the moment the system picker opens until the capture stops.
     *
     * A window marked secure can never be captured, and some system pickers leave such an app out
     * of the single-app list, so Anikku must not mark its own windows secure while mirroring.
     */
    val mirroring = MutableStateFlow(false)

    @Volatile
    var width: Int = 0
        private set

    @Volatile
    var height: Int = 0
        private set

    /** Changes every time a new frame arrives, so a viewer can tell stale frames apart. */
    @Volatile
    var frameSeq: Long = 0L
        private set

    private val lock = ReentrantLock()
    private val frameArrived = lock.newCondition()

    /** Bytes in front of each frame on [stream], holding its length as a big-endian int. */
    private const val HEADER_BYTES = 4

    /** How long [stream] waits for a new frame before it sends an empty keep-alive instead. */
    private const val KEEP_ALIVE_MS = 1_000L

    private const val WAIT_SLICE_MS = 250L

    fun update(bytes: ByteArray, frameWidth: Int, frameHeight: Int) {
        lock.withLock {
            frame = bytes
            width = frameWidth
            height = frameHeight
            frameSeq++
            frameArrived.signalAll()
        }
    }

    fun start() {
        lock.withLock {
            active = true
            mirroring.value = true
            frameArrived.signalAll()
        }
    }

    fun reset() {
        lock.withLock {
            active = false
            mirroring.value = false
            frame = null
            width = 0
            height = 0
            frameArrived.signalAll()
        }
    }

    /**
     * Every frame as one long-lived byte stream, for a viewer that keeps a connection open.
     *
     * Each frame is a four-byte big-endian length followed by that many JPEG bytes. A zero length
     * is a keep-alive, sent while nothing on the phone changes, so the viewer can tell a paused
     * screen from a phone that went away. The stream ends when the capture stops.
     */
    fun stream(): InputStream = object : InputStream() {
        private var pending: ByteArray? = null
        private var offset = 0
        private var lastSentSeq = -1L
        private var lastSentAt = 0L

        override fun read(): Int {
            val one = ByteArray(1)
            val count = read(one, 0, 1)
            return if (count <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val chunk = lock.withLock {
                while (active) {
                    val queued = pending
                    if (queued != null && offset < queued.size) return@withLock queued

                    val sequence = frameSeq
                    val now = System.currentTimeMillis()
                    val payload = when {
                        // A slow viewer simply misses frames: only the newest one is worth sending.
                        sequence != lastSentSeq -> frame
                        now - lastSentAt >= KEEP_ALIVE_MS -> ByteArray(0)
                        else -> null
                    }
                    if (payload != null) {
                        lastSentSeq = sequence
                        lastSentAt = now
                        pending = frameMessage(payload)
                        offset = 0
                        continue
                    }
                    runCatching { frameArrived.await(WAIT_SLICE_MS, TimeUnit.MILLISECONDS) }
                }
                null
            } ?: return -1
            val count = minOf(len, chunk.size - offset)
            System.arraycopy(chunk, offset, buffer, off, count)
            offset += count
            return count
        }
    }

    /** One length-prefixed frame, ready to be written to [stream]. */
    private fun frameMessage(payload: ByteArray): ByteArray {
        val length = payload.size
        val message = ByteArray(HEADER_BYTES + length)
        message[0] = (length ushr 24).toByte()
        message[1] = (length ushr 16).toByte()
        message[2] = (length ushr 8).toByte()
        message[3] = length.toByte()
        System.arraycopy(payload, 0, message, HEADER_BYTES, length)
        return message
    }
}
