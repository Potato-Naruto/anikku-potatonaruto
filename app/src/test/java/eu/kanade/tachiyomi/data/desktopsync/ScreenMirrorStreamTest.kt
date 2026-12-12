package eu.kanade.tachiyomi.data.desktopsync

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.InputStream

/**
 * The wire format the desktop reads: a four-byte length in front of each JPEG, and an empty
 * message while the phone's screen is not changing.
 */
class ScreenMirrorStreamTest {

    @AfterEach
    fun tearDown() {
        ScreenMirror.reset()
    }

    @Test
    @Timeout(10)
    fun `the newest frame is sent behind its length`() {
        ScreenMirror.start()
        ScreenMirror.update(byteArrayOf(1, 2, 3, 4), 2, 2)
        val newest = ByteArray(300) { it.toByte() }
        ScreenMirror.update(newest, 10, 15)

        val stream = ScreenMirror.stream()

        // Only the newest frame is worth sending, so the replaced one never reaches the viewer.
        assertArrayEquals(newest, readFrame(stream))
    }

    @Test
    @Timeout(10)
    fun `a still screen sends a keep-alive instead of silence`() {
        ScreenMirror.start()
        ScreenMirror.update(byteArrayOf(9, 8, 7), 3, 1)

        val stream = ScreenMirror.stream()

        assertArrayEquals(byteArrayOf(9, 8, 7), readFrame(stream))
        // Nothing on the phone changed, so the viewer is told the phone is still there.
        assertEquals(0, readFrame(stream).size)
    }

    @Test
    @Timeout(10)
    fun `the stream ends when the capture stops`() {
        ScreenMirror.start()
        ScreenMirror.update(byteArrayOf(5, 5), 2, 1)

        val stream = ScreenMirror.stream()
        assertArrayEquals(byteArrayOf(5, 5), readFrame(stream))

        ScreenMirror.reset()

        assertEquals(-1, stream.read())
    }

    /** One framed message: its length, then that many bytes. */
    private fun readFrame(stream: InputStream): ByteArray {
        val header = ByteArray(HEADER_BYTES)
        stream.readFully(header)
        val length = ((header[0].toInt() and 0xFF) shl 24) or
            ((header[1].toInt() and 0xFF) shl 16) or
            ((header[2].toInt() and 0xFF) shl 8) or
            (header[3].toInt() and 0xFF)
        if (length == 0) return ByteArray(0)
        return ByteArray(length).also { stream.readFully(it) }
    }

    private fun InputStream.readFully(buffer: ByteArray) {
        var read = 0
        while (read < buffer.size) {
            val count = read(buffer, read, buffer.size - read)
            if (count <= 0) throw AssertionError("the stream ended after $read of ${buffer.size} bytes")
            read += count
        }
    }

    private companion object {
        const val HEADER_BYTES = 4
    }
}
