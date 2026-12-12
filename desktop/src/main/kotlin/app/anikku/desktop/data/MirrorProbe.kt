package app.anikku.desktop.data

import java.net.HttpURLConnection
import java.net.URL

/**
 * Asks the phone whether the mirror this machine remembers is still running.
 *
 * The phone announces a mirror while it captures and serves `/mirror/status` next to the frames,
 * so this is the only way to tell a mirror left over by the last run from one that is still live.
 * The question is asked once: a phone that does not answer is not retried.
 */
internal object MirrorProbe {
    /** True when [frameUrl]'s phone answers that it is still capturing its screen. */
    fun isLive(frameUrl: String): Boolean {
        val statusUrl = statusUrl(frameUrl)
        if (statusUrl.isBlank()) return false
        return runCatching { ask(statusUrl) }.getOrDefault(false)
    }

    /** The status address beside a frame address, or blank when this is not a mirror address. */
    fun statusUrl(frameUrl: String): String {
        val trimmed = frameUrl.trim()
        if (!trimmed.contains(FRAME_PATH, ignoreCase = true)) return ""
        return trimmed.replace(FRAME_PATH, STATUS_PATH, ignoreCase = true)
    }

    private fun ask(statusUrl: String): Boolean {
        val connection = URL(statusUrl).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.useCaches = false
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return false
            val body = connection.inputStream.use { it.readBytes() }.decodeToString()
            // The phone's answer is {"active":true,...}; anything else means the capture is gone.
            return body.contains(ACTIVE_TRUE)
        } finally {
            connection.disconnect()
        }
    }

    private const val TIMEOUT_MS = 2_000
    private const val FRAME_PATH = "/mirror/frame"
    private const val STATUS_PATH = "/mirror/status"
    private const val ACTIVE_TRUE = "\"active\":true"
}
