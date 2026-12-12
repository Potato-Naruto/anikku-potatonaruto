package eu.kanade.tachiyomi.util

import android.annotation.SuppressLint
import android.content.ContentResolver
import androidx.core.net.toUri
import eu.kanade.tachiyomi.data.desktopsync.DesktopCastSource
import eu.kanade.tachiyomi.data.desktopsync.MirrorAudio
import eu.kanade.tachiyomi.data.desktopsync.ScreenMirror
import fi.iki.elonen.NanoHTTPD
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection
import java.net.URLEncoder

class LocalHttpServer(
    port: String,
    private val contentResolver: ContentResolver,
) : NanoHTTPD(port.toInt()) {

    private val portNumber = port.toInt()

    @SuppressLint("Recycle")
    override fun serve(session: IHTTPSession): Response {
        val params = session.parameters

        // ANK: casting. Some players hand out a URL served by a proxy that only listens on this
        // phone's loopback, which the desktop app cannot reach, so it is forwarded from here.
        val remoteUrl = params[URL_PARAM]?.firstOrNull()
        if (session.uri == PROXY_PATH && remoteUrl != null) {
            return serveProxy(session, remoteUrl)
        }

        // ANK: screen mirroring fallback. The desktop polls the newest JPEG frame from here.
        if (session.uri == MIRROR_FRAME_PATH) {
            val frame = ScreenMirror.frame ?: return newFixedLengthResponse(
                Response.Status.NOT_FOUND,
                TEXT_PLAIN,
                "Not mirroring",
            )
            return newFixedLengthResponse(
                Response.Status.OK,
                "image/jpeg",
                frame.inputStream(),
                frame.size.toLong(),
            )
        }
        // ANK: the mirror's picture as one long-lived stream. The desktop opens this once and
        // reads frames as they arrive, instead of opening a connection for every picture.
        if (session.uri == MIRROR_STREAM_PATH) {
            if (!ScreenMirror.active) {
                return newFixedLengthResponse(
                    Response.Status.SERVICE_UNAVAILABLE,
                    TEXT_PLAIN,
                    "Not mirroring",
                )
            }
            val response = newChunkedResponse(
                Response.Status.OK,
                MIRROR_STREAM_TYPE,
                ScreenMirror.stream(),
            )
            response.addHeader("X-Frame-Format", "length-prefixed-jpeg")
            return response
        }
        if (session.uri == MIRROR_STATUS_PATH) {
            val body = """{"active":${ScreenMirror.active},"width":${ScreenMirror.width},""" +
                """"height":${ScreenMirror.height},"frame":${ScreenMirror.frameSeq},""" +
                """"audio":${MirrorAudio.active}}"""
            return newFixedLengthResponse(Response.Status.OK, "application/json", body)
        }
        // ANK: the mirror's sound. Screen capture has none, so the phone records its playback and
        // the desktop plays these raw samples as they arrive.
        if (session.uri == MIRROR_AUDIO_PATH) {
            if (!MirrorAudio.active) {
                return newFixedLengthResponse(
                    Response.Status.SERVICE_UNAVAILABLE,
                    TEXT_PLAIN,
                    "Not recording audio",
                )
            }
            val response = newChunkedResponse(Response.Status.OK, "audio/L16", MirrorAudio.stream())
            response.addHeader("X-Sample-Rate", MirrorAudio.sampleRate.toString())
            response.addHeader("X-Channels", MirrorAudio.channels.toString())
            response.addHeader("X-Bits-Per-Sample", MirrorAudio.BITS_PER_SAMPLE.toString())
            return response
        }

        val uriParam = params["uri"]?.get(0) ?: return newFixedLengthResponse(
            Response.Status.BAD_REQUEST,
            "text/plain",
            "Missing uri parameter",
        )

        val uri = try {
            uriParam.toUri()
        } catch (e: Exception) {
            return newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain", "Invalid URI")
        }

        val mimeType = URLConnection.guessContentTypeFromName(uri.toString()) ?: "application/octet-stream"

        // Open the file like an inputstream and obtain its size
        val assetFileDescriptor = try {
            contentResolver.openAssetFileDescriptor(uri, "r")
        } catch (e: Exception) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "File not found")
        }

        val fileLength = assetFileDescriptor?.length ?: -1L

        // Video players (Chromecast, VLC, mpv) request byte ranges so they can seek.
        val rangeHeader = session.headers["range"]
        if (rangeHeader != null && fileLength > 0) {
            try {
                // Expect format "bytes=start-end", where either side may be missing
                val range = rangeHeader.removePrefix("bytes=").split("-", limit = 2)
                val start = range.getOrNull(0)?.trim()?.toLongOrNull() ?: 0L
                val end = range.getOrNull(1)?.trim()?.toLongOrNull()?.coerceAtMost(fileLength - 1)
                    ?: (fileLength - 1)

                if (start < 0 || start > end || start >= fileLength) {
                    return newFixedLengthResponse(
                        Response.Status.RANGE_NOT_SATISFIABLE,
                        "text/plain",
                        "Range not satisfiable",
                    ).apply { addHeader("Content-Range", "bytes */$fileLength") }
                }

                val length = end - start + 1
                val inputStream = contentResolver.openInputStream(uri)
                if (inputStream != null) {
                    skipFully(inputStream, start)

                    // Reply with partial content
                    val response = newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, mimeType, inputStream, length)
                    response.addHeader("Content-Range", "bytes $start-$end/$fileLength")
                    response.addHeader("Accept-Ranges", "bytes")
                    return response
                }
            } catch (e: Exception) {
                // In case of error, the full file is sent
                logcat(LogPriority.ERROR, e) { "Error processing Range header" }
            }
        }

        // Without Range Header, send the full file
        val inputStream = contentResolver.openInputStream(uri)
        return if (inputStream != null) {
            val response = newChunkedResponse(Response.Status.OK, mimeType, inputStream)
            response.addHeader("Accept-Ranges", "bytes")
            response
        } else {
            newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "File not found")
        }
    }

    /**
     * ANK: streams a URL from this phone to the device that asked for it.
     *
     * Playlists are rewritten so their segments keep coming back through here (they are usually
     * loopback URLs too); everything else is passed through with byte ranges intact so the remote
     * player can seek.
     */
    private fun serveProxy(session: IHTTPSession, target: String): Response {
        val url = runCatching { URL(target) }.getOrNull()
            ?: return newFixedLengthResponse(Response.Status.BAD_REQUEST, TEXT_PLAIN, "Invalid url")

        val connection = runCatching { url.openConnection() as HttpURLConnection }.getOrNull()
            ?: return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, TEXT_PLAIN, "Unsupported url")

        return try {
            connection.connectTimeout = PROXY_TIMEOUT_MS
            connection.readTimeout = PROXY_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", USER_AGENT)
            session.headers["range"]?.let { connection.setRequestProperty("Range", it) }

            val status = connection.responseCode
            if (status !in 200..299) {
                logcat(LogPriority.ERROR) { "Cast proxy: ${url.host} answered $status" }
                return newFixedLengthResponse(
                    Response.Status.lookup(status) ?: Response.Status.INTERNAL_ERROR,
                    TEXT_PLAIN,
                    "Source answered $status",
                )
            }

            val contentType = connection.contentType?.substringBefore(';')?.trim()
            if (isPlaylist(contentType, url)) {
                val serverBase = lanBase()
                    ?: return newFixedLengthResponse(
                        Response.Status.INTERNAL_ERROR,
                        TEXT_PLAIN,
                        "No local network address",
                    )
                val body = connection.inputStream.use { it.readBytes().decodeToString() }
                val rewritten = rewritePlaylist(body, target, serverBase)
                return newFixedLengthResponse(
                    Response.Status.OK,
                    contentType ?: PLAYLIST_MIME,
                    rewritten,
                )
            }

            val length = connection.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            val response = newFixedLengthResponse(
                if (status == HttpURLConnection.HTTP_PARTIAL) {
                    Response.Status.PARTIAL_CONTENT
                } else {
                    Response.Status.OK
                },
                contentType ?: "application/octet-stream",
                connection.inputStream,
                length,
            )
            connection.getHeaderField("Content-Range")?.let { response.addHeader("Content-Range", it) }
            response.addHeader("Accept-Ranges", "bytes")
            response
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Cast proxy failed for ${url.host}" }
            connection.disconnect()
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, TEXT_PLAIN, "Source not reachable")
        }
    }

    private fun isPlaylist(contentType: String?, url: URL): Boolean =
        contentType?.contains("mpegurl", ignoreCase = true) == true ||
            url.path.orEmpty().endsWith(".m3u8", ignoreCase = true)

    /** `http://<this phone>:<port>` as other devices on the Wi-Fi see it. */
    private fun lanBase(): String? {
        val host = DesktopCastSource.localAddress() ?: return null
        return "http://$host:$portNumber"
    }

    /** Points every URI in a playlist back at this server when it is only reachable from the phone. */
    private fun rewritePlaylist(body: String, playlistUrl: String, serverBase: String): String =
        body.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> line
                trimmed.startsWith("#") -> URI_ATTRIBUTE.replace(line) { match ->
                    "URI=\"${toReachableUri(match.groupValues[1], playlistUrl, serverBase)}\""
                }
                else -> toReachableUri(trimmed, playlistUrl, serverBase)
            }
        }

    private fun toReachableUri(uri: String, playlistUrl: String, serverBase: String): String {
        if (uri.isEmpty() || uri.startsWith("data:")) return uri
        val absolute = if (uri.startsWith("http://") || uri.startsWith("https://")) {
            uri
        } else {
            runCatching { URL(URL(playlistUrl), uri).toString() }.getOrDefault(uri)
        }
        return if (DesktopCastSource.isLoopbackUrl(absolute)) {
            "$serverBase$PROXY_PATH?$URL_PARAM=${URLEncoder.encode(absolute, "UTF-8")}"
        } else {
            absolute
        }
    }

    /** `InputStream.skip` may skip fewer bytes than asked, so keep going until the offset is reached. */
    private fun skipFully(inputStream: InputStream, bytes: Long) {
        var remaining = bytes
        while (remaining > 0) {
            val skipped = inputStream.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
            } else if (inputStream.read() >= 0) {
                remaining--
            } else {
                return
            }
        }
    }

    private companion object {
        const val PROXY_PATH = "/proxy"
        const val URL_PARAM = "url"
        const val MIRROR_FRAME_PATH = "/mirror/frame"
        const val MIRROR_STREAM_PATH = "/mirror/stream"
        const val MIRROR_STATUS_PATH = "/mirror/status"
        const val MIRROR_STREAM_TYPE = "application/x-anikku-mirror"
        const val MIRROR_AUDIO_PATH = "/mirror/audio"
        const val TEXT_PLAIN = "text/plain"
        const val PLAYLIST_MIME = "application/vnd.apple.mpegurl"
        const val USER_AGENT = "Anikku"
        const val PROXY_TIMEOUT_MS = 20_000
        val URI_ATTRIBUTE = Regex("""URI="([^"]*)"""")
    }
}
