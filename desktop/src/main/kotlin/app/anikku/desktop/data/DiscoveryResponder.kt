package app.anikku.desktop.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * Answers the phone's LAN probe, so the cast sheet lists this app without an address being typed.
 *
 * The listener lives on [DISCOVERY_PORT] and only reports the port the HTTP server is on; the
 * phone uses the address the reply arrived from.
 */
class DiscoveryResponder(
    private val port: Int,
    private val discoveryPort: Int = DISCOVERY_PORT,
) {
    private var socket: DatagramSocket? = null
    private var thread: Thread? = null

    val running: Boolean
        get() = socket != null

    fun start() {
        if (socket != null) return
        val created = runCatching {
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(discoveryPort))
                soTimeout = LISTEN_TIMEOUT_MS
            }
        }.getOrElse {
            println("[discovery] cannot listen on $discoveryPort: ${it.message}")
            return
        }
        socket = created
        thread = Thread({ listen(created) }, "anikku-discovery").apply {
            isDaemon = true
            start()
        }
        println("[discovery] answering probes on $discoveryPort for port $port")
    }

    fun stop() {
        val current = socket ?: return
        socket = null
        runCatching { current.close() }
        thread?.interrupt()
        thread = null
    }

    private fun listen(current: DatagramSocket) {
        val buffer = ByteArray(256)
        while (socket === current && !current.isClosed) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                current.receive(packet)
            } catch (e: SocketTimeoutException) {
                continue
            } catch (e: Exception) {
                if (current.isClosed) break
                continue
            }

            if (packet.data.decodeToString(0, packet.length).trim() != PROBE) continue
            println("[discovery] probe from ${packet.address.hostAddress}")
            runCatching {
                val reply = json
                    .encodeToString(DiscoveryReply(app = APP_NAME, version = SyncServer.VERSION, port = port))
                    .encodeToByteArray()
                current.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
            }.onFailure { println("[discovery] reply failed: ${it.message}") }
        }
    }

    companion object {
        const val DISCOVERY_PORT = 8586
        const val PROBE = "ANIKKU_DISCOVER/1"
        const val APP_NAME = "anikku-desktop"
        private const val LISTEN_TIMEOUT_MS = 1_000
        private val json = Json { encodeDefaults = true }
    }
}

@Serializable
data class DiscoveryReply(
    val app: String = "",
    val version: String = "",
    val port: Int = 0,
)
