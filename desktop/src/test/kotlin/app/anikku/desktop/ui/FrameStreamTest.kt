package app.anikku.desktop.ui

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.net.InetSocketAddress

/**
 * The phone frames each picture with a four-byte length and sends an empty one while its screen is
 * still, so these tests serve that format over a real socket and read it back.
 */
class FrameStreamTest {
    private var server: HttpServer? = null

    @AfterEach
    fun tearDown() {
        server?.stop(0)
    }

    @Test
    @Timeout(10)
    fun `frames are read behind their length`() {
        val first = byteArrayOf(1, 2, 3)
        val second = ByteArray(400) { (it % 251).toByte() }
        val stream = open(200, framed(first) + framed(ByteArray(0)) + framed(second))

        assertArrayEquals(first, stream.readFrame())
        // The empty frame is the keep-alive, not a picture.
        assertArrayEquals(ByteArray(0), stream.readFrame())
        assertArrayEquals(second, stream.readFrame())
        assertNull(stream.readFrame())
    }

    @Test
    @Timeout(10)
    fun `a phone without the stream is polled instead`() {
        assertTrue(openLink(404, NOT_MIRRORING) is FrameLink.NoStream)
    }

    @Test
    @Timeout(10)
    fun `a capture that has not started yet is retried`() {
        assertTrue(openLink(503, NOT_AVAILABLE) is FrameLink.NotReady)
    }

    private fun open(status: Int, body: ByteArray): FrameStream {
        val link = openLink(status, body)
        assertTrue(link is FrameLink.Open, "expected the stream to open, got $link")
        return (link as FrameLink.Open).stream
    }

    private fun openLink(status: Int, body: ByteArray): FrameLink {
        val created = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        created.createContext("/mirror/stream") { exchange ->
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
            exchange.close()
        }
        created.start()
        server = created
        return FrameStream.open("http://127.0.0.1:${created.address.port}/mirror/stream")
    }

    /** One framed message, exactly the way the phone writes it. */
    private fun framed(payload: ByteArray): ByteArray {
        val length = payload.size
        val header = byteArrayOf(
            (length ushr 24).toByte(),
            (length ushr 16).toByte(),
            (length ushr 8).toByte(),
            length.toByte(),
        )
        return header + payload
    }

    private companion object {
        val NOT_MIRRORING = "Not mirroring".toByteArray()
        val NOT_AVAILABLE = "Not recording".toByteArray()
    }
}
