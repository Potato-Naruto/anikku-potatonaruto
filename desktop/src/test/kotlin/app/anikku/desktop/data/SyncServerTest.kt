package app.anikku.desktop.data

import org.junit.jupiter.api.Test
import java.net.HttpURLConnection
import java.net.URL
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SyncServerTest {
    private class RecordingHandler : SyncServer.Handler {
        var received: List<RemoteProgress> = emptyList()
        var watchlist: List<RemoteProgress> = emptyList()
        val casts = mutableListOf<CastRequest>()
        val controls = mutableListOf<Pair<String, Long>>()
        var status = CastStatus()
        var mirrorState = MirrorState()

        override fun progress(): List<RemoteProgress> = received

        override fun merge(entries: List<RemoteProgress>): Int {
            received = entries
            return entries.size
        }

        override fun watchlist(): List<RemoteProgress> = watchlist

        override fun cast(request: CastRequest) {
            casts += request
        }

        override fun control(action: String, value: Long) {
            controls += action to value
        }

        override fun castStatus(): CastStatus = status

        override fun mirror(): MirrorState = mirrorState

        override fun setMirror(state: MirrorState) {
            mirrorState = state
        }
    }

    @Test
    fun `accepts progress, casts and status requests`() {
        val handler = RecordingHandler()
        val server = SyncServer(port = 0, handler = handler)
        server.start()
        try {
            val base = "http://127.0.0.1:${server.boundPort}"

            val progressStatus = post(
                "$base/api/progress",
                """{"series":"Frieren","episodeNumber":1,"episodeTitle":"Ep 1",""" +
                    """"positionMs":60000,"durationMs":1440000,"watched":false,"updatedAt":1}""",
            )
            assertEquals(200, progressStatus)
            assertEquals("Frieren", handler.received.single().series)
            assertEquals(1, handler.received.single().episodeNumber)

            val castStatus = post(
                "$base/api/cast",
                """{"series":"Frieren","episodeTitle":"Ep 1","url":"https://example.com/a.m3u8","positionMs":5000}""",
            )
            assertEquals(200, castStatus)
            assertEquals("https://example.com/a.m3u8", handler.casts.single().url)
            assertEquals(5000, handler.casts.single().positionMs)

            assertEquals(
                200,
                post("$base/api/cast/control", """{"action":"seek","value":63000}"""),
            )
            assertEquals("seek" to 63000L, handler.controls.single())

            handler.status = CastStatus(active = true, playing = true, title = "Frieren")
            assertTrue(get("$base/api/cast/status").contains("\"active\":true"))

            assertEquals(
                200,
                post(
                    "$base/api/mirror",
                    """{"active":true,"url":"http://192.168.1.9:8181/mirror/frame"}""",
                ),
            )
            assertTrue(get("$base/api/mirror").contains("mirror/frame"))

            assertTrue(get("$base/api/status").contains("anikku-desktop"))
            assertTrue(get("$base/api/progress").contains("Frieren"))

            handler.watchlist = listOf(
                RemoteProgress(series = "Dandadan", episodeNumber = 5, positionMs = 120_000, updatedAt = 3),
            )
            val watchlist = get("$base/api/watchlist")
            assertTrue(watchlist.contains("Dandadan"))
            assertTrue(watchlist.contains("120000"))
            assertEquals(405, post("$base/api/watchlist", ""))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `rejects a cast without url`() {
        val handler = RecordingHandler()
        val server = SyncServer(port = 0, handler = handler)
        server.start()
        try {
            val status = post("http://127.0.0.1:${server.boundPort}/api/cast", """{"series":"Frieren"}""")
            assertEquals(400, status)
            assertTrue(handler.casts.isEmpty())
        } finally {
            server.stop()
        }
    }

    @Test
    fun `newest progress entry wins per series and episode`() {
        val existing = mapOf(
            syncKey("Frieren", 1) to RemoteProgress(series = "Frieren", episodeNumber = 1, positionMs = 100, updatedAt = 5),
        )

        val merged = mergeRemoteProgress(
            existing,
            listOf(
                RemoteProgress(series = " frieren ", episodeNumber = 1, positionMs = 900, updatedAt = 9),
                RemoteProgress(series = "Frieren", episodeNumber = 1, positionMs = 50, updatedAt = 1),
                RemoteProgress(series = "Dandadan", episodeNumber = 2, positionMs = 300, updatedAt = 3),
            ),
        )

        assertEquals(900, merged.getValue(syncKey("Frieren", 1)).positionMs)
        assertEquals(300, merged.getValue(syncKey("Dandadan", 2)).positionMs)
        assertEquals(2, merged.size)
    }

    private fun post(url: String, body: String): Int {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/json")
        connection.outputStream.use { it.write(body.toByteArray()) }
        val code = connection.responseCode
        connection.disconnect()
        return code
    }

    private fun get(url: String): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        return connection.inputStream.use { it.readBytes().decodeToString() }
            .also { connection.disconnect() }
    }
}
