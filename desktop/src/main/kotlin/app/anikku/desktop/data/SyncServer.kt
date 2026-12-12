package app.anikku.desktop.data

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.concurrent.Executors

/**
 * Small LAN server the Android app sends watch progress and casts to.
 *
 * Endpoints:
 * - `GET  /api/status`   – app name, version and number of stored entries
 * - `GET  /api/progress` – every progress entry the phone has sent to this machine
 * - `POST /api/progress` – one entry or an array of entries to merge
 * - `GET  /api/watchlist` – progress made on this machine, for the phone to merge
 * - `POST /api/cast`     – start casting a stream from the phone in the in-app player
 * - `POST /api/cast/control` – play, pause, seek, set the volume or stop the cast
 * - `GET  /api/cast/status`  – what the cast is playing right now
 * - `GET  /api/mirror`   – where the phone is mirroring its screen to, if it is
 * - `POST /api/mirror`   – the phone started or stopped mirroring its screen
 */
class SyncServer(
    private val port: Int,
    private val handler: Handler,
) {
    interface Handler {
        fun progress(): List<RemoteProgress>
        fun merge(entries: List<RemoteProgress>): Int

        /** Progress made on this machine, so the phone can continue where the desktop stopped. */
        fun watchlist(): List<RemoteProgress>

        fun cast(request: CastRequest)

        /** A button pressed in the phone's cast controls. */
        fun control(action: String, value: Long)

        /** Playback state for the phone's cast UI. */
        fun castStatus(): CastStatus

        /** Where the phone's screen is being mirrored to, if it is. */
        fun mirror(): MirrorState

        /** The phone started or stopped mirroring its screen. */
        fun setMirror(state: MirrorState)
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private var server: HttpServer? = null
    private var executor: java.util.concurrent.ExecutorService? = null

    var boundPort: Int = port
        private set

    var running: Boolean = false
        private set

    /** @throws java.io.IOException when the port is taken or not allowed. */
    fun start() {
        check(server == null) { "Sync server already running" }
        val created = HttpServer.create(InetSocketAddress(port), 0)
        val pool = Executors.newFixedThreadPool(4)
        created.executor = pool
        created.createContext("/api/status") { exchange -> handle(exchange) { status(it) } }
        created.createContext("/api/progress") { exchange -> handle(exchange) { progress(it) } }
        created.createContext("/api/watchlist") { exchange -> handle(exchange) { watchlist(it) } }
        created.createContext("/api/cast") { exchange -> handle(exchange) { cast(it) } }
        created.createContext("/api/cast/control") { exchange -> handle(exchange) { castControl(it) } }
        created.createContext("/api/cast/status") { exchange -> handle(exchange) { castStatus(it) } }
        created.createContext("/api/mirror") { exchange -> handle(exchange) { mirror(it) } }
        created.start()
        server = created
        executor = pool
        boundPort = created.address.port
        running = true
    }

    fun stop() {
        server?.stop(0)
        executor?.shutdownNow()
        executor = null
        server = null
        running = false
    }

    private inline fun handle(exchange: HttpExchange, block: (HttpExchange) -> Response) {
        val response = try {
            println("[http] ${exchange.requestMethod} ${exchange.requestURI}")
            block(exchange)
        } catch (e: Exception) {
            Response(400, """{"error":${json.encodeToString(escape(e.message ?: "bad request"))}}""")
        }
        try {
            val bytes = response.body.encodeToByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            exchange.sendResponseHeaders(response.status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        } finally {
            exchange.close()
        }
    }

    private fun status(exchange: HttpExchange): Response {
        if (exchange.requestMethod != "GET") return Response(405, """{"error":"method not allowed"}""")
        return Response(
            200,
            json.encodeToString(SyncStatus(app = "anikku-desktop", version = VERSION, entries = handler.progress().size)),
        )
    }

    private fun progress(exchange: HttpExchange): Response = when (exchange.requestMethod) {
        "GET" -> Response(200, json.encodeToString(ProgressResponse(handler.progress())))
        "POST" -> {
            val entries = parseProgress(readBody(exchange))
            if (entries.isEmpty()) return Response(400, """{"error":"no progress entries"}""")
            Response(200, json.encodeToString(MergeResponse(merged = handler.merge(entries))))
        }
        else -> Response(405, """{"error":"method not allowed"}""")
    }

    private fun watchlist(exchange: HttpExchange): Response {
        if (exchange.requestMethod != "GET") return Response(405, """{"error":"method not allowed"}""")
        return Response(200, json.encodeToString(ProgressResponse(handler.watchlist())))
    }

    private fun cast(exchange: HttpExchange): Response {
        if (exchange.requestMethod != "POST") return Response(405, """{"error":"method not allowed"}""")
        val request = runCatching { json.decodeFromString<CastRequest>(readBody(exchange)) }.getOrNull()
        if (request == null || request.url.isBlank()) {
            return Response(400, """{"error":"missing url"}""")
        }
        handler.cast(request)
        return Response(200, """{"ok":true}""")
    }

    private fun castControl(exchange: HttpExchange): Response {
        if (exchange.requestMethod != "POST") return Response(405, """{"error":"method not allowed"}""")
        val control = runCatching { json.decodeFromString<CastControl>(readBody(exchange)) }.getOrNull()
        if (control == null || control.action.isBlank()) {
            return Response(400, """{"error":"missing action"}""")
        }
        handler.control(control.action, control.value)
        return Response(200, """{"ok":true}""")
    }

    private fun castStatus(exchange: HttpExchange): Response {
        if (exchange.requestMethod != "GET") return Response(405, """{"error":"method not allowed"}""")
        return Response(200, json.encodeToString(handler.castStatus()))
    }

    private fun mirror(exchange: HttpExchange): Response = when (exchange.requestMethod) {
        "GET" -> Response(200, json.encodeToString(handler.mirror()))
        "POST" -> {
            val state = runCatching { json.decodeFromString<MirrorState>(readBody(exchange)) }.getOrNull()
                ?: return Response(400, """{"error":"invalid mirror"}""")
            handler.setMirror(state.copy(updatedAt = System.currentTimeMillis()))
            Response(200, """{"ok":true}""")
        }
        else -> Response(405, """{"error":"method not allowed"}""")
    }

    private fun parseProgress(body: String): List<RemoteProgress> = runCatching {
        when (val element = json.parseToJsonElement(body)) {
            is JsonArray -> element.map { json.decodeFromJsonElement(RemoteProgress.serializer(), it) }
            is JsonObject -> listOf(json.decodeFromJsonElement(RemoteProgress.serializer(), element))
            else -> emptyList()
        }
    }.getOrDefault(emptyList())

    private fun readBody(exchange: HttpExchange): String =
        exchange.requestBody.use { it.readBytes().decodeToString() }

    private data class Response(val status: Int, val body: String)

    @kotlinx.serialization.Serializable
    private data class SyncStatus(val app: String, val version: String, val entries: Int)

    @kotlinx.serialization.Serializable
    private data class ProgressResponse(val progress: List<RemoteProgress>)

    @kotlinx.serialization.Serializable
    private data class MergeResponse(val merged: Int)

    companion object {
        const val VERSION = "0.6.9"

        /** IPv4 addresses of this machine on the local network, for the phone to connect to. */
        fun localAddresses(): List<String> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .filter { it.isSiteLocalAddress }
                .mapNotNull { it.hostAddress }
                .distinct()
        }.getOrDefault(emptyList())
    }
}

private fun escape(value: String): String = buildString {
    value.forEach { character ->
        when (character) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            else -> append(character)
        }
    }
}
