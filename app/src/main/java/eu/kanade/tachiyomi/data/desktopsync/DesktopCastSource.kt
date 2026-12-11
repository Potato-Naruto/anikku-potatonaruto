package eu.kanade.tachiyomi.data.desktopsync

import android.app.Application
import android.content.Intent
import android.net.Uri
import eu.kanade.tachiyomi.util.LocalHttpServerHolder
import eu.kanade.tachiyomi.util.LocalHttpServerService
import exh.log.xLogE
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.net.URLEncoder

/**
 * Turns the video the phone is playing into an address the desktop app can fetch over the Wi-Fi.
 *
 * Remote streams are cast as they are. Downloaded episodes live in app-private storage, so they are
 * served by the same small local HTTP server used for Chromecast, which supports byte ranges so the
 * desktop player can seek.
 */
object DesktopCastSource {
    private val context: Application by lazy { Injekt.get() }
    private val serverHolder: LocalHttpServerHolder by lazy { Injekt.get() }

    /**
     * @return a URL the desktop app can play, or `null` when this video cannot be shared
     * (torrents and other non-file, non-http sources).
     */
    fun toLanUrl(videoUrl: String?): String? {
        val url = videoUrl?.trim().orEmpty()
        if (url.isEmpty()) return null
        if (url.startsWith("http://") || url.startsWith("https://")) {
            // A loopback URL belongs to a proxy running on this phone (extensions do this to add
            // headers or clear Cloudflare), so it is forwarded through the local server instead of
            // being handed to the desktop as-is, which would point at the desktop itself.
            return if (isLoopbackUrl(url)) lanProxyUrl(url) else url
        }
        if (url.startsWith("magnet:") || url.endsWith(".torrent")) return null

        val uri = when {
            url.startsWith("content://") -> url
            url.startsWith("file://") -> url
            File(url).isAbsolute -> Uri.fromFile(File(url)).toString()
            else -> return null
        }

        val host = localAddress() ?: run {
            xLogE("Desktop cast: no local network address")
            return null
        }

        return runCatching {
            context.startService(Intent(context, LocalHttpServerService::class.java))
            val port = serverHolder.port().get()
            "http://$host:$port/file?uri=${URLEncoder.encode(uri, "UTF-8")}"
        }.onFailure {
            xLogE("Desktop cast: could not start the local server: ${it.message}")
        }.getOrNull()
    }

    /** Wraps a phone-only URL so the local server fetches it on behalf of the desktop player. */
    private fun lanProxyUrl(url: String): String? {
        val host = localAddress() ?: run {
            xLogE("Desktop cast: no local network address")
            return null
        }

        return runCatching {
            context.startService(Intent(context, LocalHttpServerService::class.java))
            val port = serverHolder.port().get()
            "http://$host:$port/proxy?url=${URLEncoder.encode(url, "UTF-8")}"
        }.onFailure {
            xLogE("Desktop cast: could not start the local server: ${it.message}")
        }.getOrNull()
    }

    /** True for addresses that only mean something on the phone that is casting. */
    fun isLoopbackUrl(url: String): Boolean {
        val host = runCatching { URL(url).host }.getOrNull()?.lowercase() ?: return false
        return host == "localhost" || host == "::1" || host == "[::1]" ||
            host == "0.0.0.0" || host.startsWith("127.")
    }

    /** First site-local IPv4 address, i.e. the one another device on the Wi-Fi can reach. */
    fun localAddress(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull()
}
