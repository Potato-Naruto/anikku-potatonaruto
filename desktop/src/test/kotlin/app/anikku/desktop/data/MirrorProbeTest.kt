package app.anikku.desktop.data

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.net.InetSocketAddress

/**
 * A mirror saved by the last run is only resumed when the phone still captures, so these tests
 * serve the phone's status answer over a real socket.
 */
class MirrorProbeTest {
    private var server: HttpServer? = null

    @AfterEach
    fun tearDown() {
        server?.stop(0)
    }

    @Test
    @Timeout(10)
    fun `a phone that still captures is live`() {
        assertTrue(MirrorProbe.isLive(frameUrl(200, MIRRORING)))
    }

    @Test
    @Timeout(10)
    fun `a capture that has stopped is not live`() {
        assertFalse(MirrorProbe.isLive(frameUrl(200, STOPPED)))
    }

    @Test
    @Timeout(10)
    fun `a phone without the status answer is not live`() {
        assertFalse(MirrorProbe.isLive(frameUrl(404, "Not found")))
    }

    @Test
    @Timeout(10)
    fun `a phone that cannot be reached is not live`() {
        assertFalse(MirrorProbe.isLive("http://127.0.0.1:1/mirror/frame"))
    }

    @Test
    @Timeout(10)
    fun `the status address sits beside the frame address`() {
        assertEquals(
            "http://10.0.0.5:8181/mirror/status",
            MirrorProbe.statusUrl("http://10.0.0.5:8181/mirror/frame"),
        )
        // Anything that is not a mirror address is not asked about at all.
        assertEquals("", MirrorProbe.statusUrl("http://10.0.0.5:8181/proxy?url=x"))
    }

    /** Serves the status answer for a frame address, the way the phone lays it out. */
    private fun frameUrl(status: Int, body: String): String {
        val bytes = body.toByteArray()
        val created = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        created.createContext("/mirror/status") { exchange ->
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        created.start()
        server = created
        return "http://127.0.0.1:${created.address.port}/mirror/frame"
    }

    private companion object {
        const val MIRRORING = """{"active":true,"width":720,"height":1600,"frame":12,"audio":true}"""
        const val STOPPED = """{"active":false,"width":0,"height":0,"frame":12,"audio":false}"""
    }
}
