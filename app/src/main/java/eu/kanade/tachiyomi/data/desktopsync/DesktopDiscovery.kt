package eu.kanade.tachiyomi.data.desktopsync

import exh.log.xLogD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * Finds the Anikku desktop app on the local network, so an address never has to be typed in.
 *
 * A UDP probe is broadcast on [DISCOVERY_PORT]; the desktop app answers with the port its HTTP
 * server listens on, and the packet's own source address is the machine to talk to. Networks that
 * drop broadcasts (guest Wi-Fi, some hotspots) are covered by asking every host on the same subnet
 * whether it is the desktop app.
 */
object DesktopDiscovery {
    const val DISCOVERY_PORT = 8586
    const val DEFAULT_PORT = 8585

    private const val PROBE = "ANIKKU_DISCOVER/1"
    private const val APP_NAME = "anikku-desktop"
    private const val CACHE_TTL_MS = 5 * 60_000L
    private const val PROBE_TIMEOUT_MS = 2_000L
    private const val SCAN_BUDGET_MS = 4_000L
    private const val PROBE_SOCKET_TIMEOUT_MS = 250
    private const val SCAN_CONNECT_TIMEOUT_MS = 200
    private const val SCAN_READ_TIMEOUT_MS = 400

    @Volatile
    private var cachedUrl: String? = null

    @Volatile
    private var cachedAt = 0L

    private val json = Json { ignoreUnknownKeys = true }

    /** The desktop found last, while that answer is still fresh. */
    fun cached(): String? = cachedUrl?.takeIf { System.currentTimeMillis() - cachedAt < CACHE_TTL_MS }

    /**
     * @param force probe again even when a recent answer is cached, e.g. after a cast failed.
     * @param port the desktop's HTTP port, used by the subnet scan.
     * @return `http://host:port` of the desktop app, or `null` when none answered.
     */
    suspend fun discover(force: Boolean = false, port: Int = DEFAULT_PORT): String? {
        if (!force) cached()?.let { return it }
        val url = withContext(Dispatchers.IO) {
            runCatching { broadcastProbe(PROBE_TIMEOUT_MS) }
                .onFailure { xLogD("Desktop discovery probe failed: %s", it.message) }
                .getOrNull()
        } ?: withTimeoutOrNull(SCAN_BUDGET_MS) { scanSubnet(port) }
        url?.let(::remember)
        return url
    }

    fun remember(url: String) {
        cachedUrl = url
        cachedAt = System.currentTimeMillis()
    }

    fun forget() {
        cachedUrl = null
        cachedAt = 0L
    }

    private fun broadcastProbe(timeoutMs: Long): String? {
        DatagramSocket().use { socket ->
            socket.broadcast = true
            socket.soTimeout = PROBE_SOCKET_TIMEOUT_MS
            val probe = PROBE.toByteArray()
            broadcastAddresses().forEach { address ->
                runCatching {
                    socket.send(DatagramPacket(probe, probe.size, address, DISCOVERY_PORT))
                }
            }

            val buffer = ByteArray(512)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (e: SocketTimeoutException) {
                    continue
                }
                parseProbeReply(packet)?.let { return it }
            }
        }
        return null
    }

    /** Asks every address on this phone's subnet whether it is the desktop app. */
    private suspend fun scanSubnet(port: Int): String? = coroutineScope {
        val candidates = localPrefixes().flatMap { prefix -> (1..254).map { "$prefix.$it" } }
        if (candidates.isEmpty()) return@coroutineScope null
        xLogD("Desktop discovery: scanning %s addresses for port %s", candidates.size, port)
        candidates
            .map { host -> async(Dispatchers.IO) { if (isDesktop(host, port)) host else null } }
            .firstNotNullOfOrNull { it.await() }
            ?.let { "http://$it:$port" }
    }

    private fun isDesktop(host: String, port: Int): Boolean = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), SCAN_CONNECT_TIMEOUT_MS)
            socket.soTimeout = SCAN_READ_TIMEOUT_MS
            val request = "GET /api/status HTTP/1.0\r\nHost: $host:$port\r\n\r\n"
            socket.getOutputStream().apply {
                write(request.toByteArray())
                flush()
            }
            val buffer = ByteArray(256)
            val read = socket.getInputStream().read(buffer)
            read > 0 && buffer.decodeToString(0, read).contains(APP_NAME)
        }
    }.getOrDefault(false)

    /** Every broadcast address this phone can reach, plus the limited broadcast as a fallback. */
    private fun broadcastAddresses(): List<InetAddress> {
        val addresses = mutableListOf<InetAddress>()
        runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.interfaceAddresses.toList() }
                .mapNotNull { it.broadcast }
                .forEach(addresses::add)
        }
        runCatching { addresses.add(InetAddress.getByName("255.255.255.255")) }
        return addresses.distinct()
    }

    /** `192.168.1` for every local IPv4 address, so each subnet gets scanned. */
    private fun localPrefixes(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .filter { it.isSiteLocalAddress }
            .mapNotNull { it.hostAddress?.substringBeforeLast('.') }
            .filter { prefix -> prefix.count { it == '.' } == 2 }
            .distinct()
    }.getOrDefault(emptyList())

    private fun parseProbeReply(packet: DatagramPacket): String? {
        val reply = runCatching {
            json.decodeFromString<DiscoveryReply>(packet.data.decodeToString(0, packet.length))
        }.getOrNull() ?: return null
        if (reply.app != APP_NAME) return null
        val host = packet.address?.hostAddress ?: return null
        val port = reply.port.takeIf { it in 1..65535 } ?: DEFAULT_PORT
        return "http://$host:$port"
    }

    @Serializable
    private data class DiscoveryReply(
        val app: String = "",
        val version: String = "",
        val port: Int = 0,
    )
}
