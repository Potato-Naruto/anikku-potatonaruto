package eu.kanade.tachiyomi.data.desktopsync

import eu.kanade.domain.sync.SyncPreferences
import exh.log.xLogD
import exh.log.xLogE
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Sends watch progress to the Anikku desktop app on the same network.
 *
 * Casting the stream itself goes through the built-in cast sheet, which lists the desktop as a
 * device (see `CastManager` and [DesktopCastClient]).
 *
 * Everything is best effort: a missing desktop, a wrong address or a slow network must never
 * disturb playback, so failures are only logged.
 */
class DesktopSync(
    private val syncPreferences: SyncPreferences,
) {
    @Serializable
    private data class ProgressPayload(
        val series: String,
        val episodeNumber: Int?,
        val episodeTitle: String,
        val positionMs: Long,
        val durationMs: Long,
        val watched: Boolean,
        val updatedAt: Long,
        /** Stream address the phone is playing, so the desktop can start this episode itself. */
        val url: String = "",
        val headers: Map<String, String> = emptyMap(),
    )

    /** Watch progress made on the desktop, as reported by `GET /api/watchlist`. */
    @Serializable
    data class RemoteProgress(
        val series: String = "",
        val episodeNumber: Int? = null,
        val episodeTitle: String = "",
        val positionMs: Long = 0L,
        val durationMs: Long = 0L,
        val watched: Boolean = false,
        val updatedAt: Long = 0L,
    )

    /** Tells the desktop app that this phone is mirroring its screen, and where to fetch it. */
    @Serializable
    private data class MirrorPayload(
        val active: Boolean,
        val url: String,
    )

    @Serializable
    private data class ProgressResponse(
        val progress: List<RemoteProgress> = emptyList(),
    )

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private val lastProgressAt = AtomicLong(0L)

    fun pushProgress(
        seriesTitle: String,
        episodeNumber: Int?,
        episodeTitle: String,
        positionMs: Long,
        durationMs: Long,
        watched: Boolean,
        url: String = "",
        headers: Map<String, String> = emptyMap(),
    ) {
        if (!syncPreferences.desktopSyncEnabled().get()) return
        if (seriesTitle.isBlank() || episodeTitle.isBlank()) return
        val baseUrl = baseUrl() ?: return

        val now = System.currentTimeMillis()
        if (now - lastProgressAt.get() < PROGRESS_INTERVAL_MS) return
        lastProgressAt.set(now)

        val payload = ProgressPayload(
            series = seriesTitle,
            episodeNumber = episodeNumber,
            episodeTitle = episodeTitle,
            positionMs = positionMs,
            durationMs = durationMs,
            watched = watched,
            updatedAt = now,
            // ANK: the desktop keeps this, so its "Continue watching" can play the episode later.
            url = url,
            headers = headers,
        )
        post("$baseUrl/api/progress", json.encodeToString(listOf(payload)), "progress")
    }

    /**
     * Announces (or withdraws) a screen mirror, so the desktop can show the phone's screen without
     * the user typing an address. Best effort, like every other call here.
     */
    fun announceMirror(active: Boolean, url: String) {
        if (!syncPreferences.desktopSyncEnabled().get()) return
        val baseUrl = baseUrl() ?: return
        post("$baseUrl/api/mirror", json.encodeToString(MirrorPayload(active = active, url = url)), "mirror")
    }

    /**
     * True when sharing is on and a desktop is known, so the phone does not start its file server
     * (and its "casting" notification) for nobody.
     */
    fun hasDesktop(): Boolean = syncPreferences.desktopSyncEnabled().get() && baseUrl() != null

    /**
     * Reads the progress the desktop app stored for the phone to merge. Blocking, so call it from
     * an IO dispatcher. Returns `null` when the desktop cannot be reached.
     */
    fun fetchDesktopProgress(): List<RemoteProgress>? {
        if (!syncPreferences.desktopSyncEnabled().get()) return null
        val baseUrl = baseUrl() ?: return null
        return runCatching {
            val request = Request.Builder()
                .url("$baseUrl/api/watchlist")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    xLogD("Desktop sync (watchlist) responded %s", response.code)
                    return@use null
                }
                val body = response.body?.string() ?: return@use null
                json.decodeFromString<ProgressResponse>(body).progress
            }
        }.onFailure {
            xLogE("Desktop sync (watchlist) failed: ${it.message}")
        }.getOrNull()
    }

    /**
     * `192.168.1.10`, `192.168.1.10:8585` and full `http://host` addresses are all accepted; with
     * nothing configured the desktop found on this network is used.
     */
    private fun baseUrl(): String? {
        // ANK: a desktop found on this network wins over a saved address that may have changed.
        DesktopDiscovery.cached()?.let { return it }
        val host = syncPreferences.desktopSyncHost().get().trim().trimEnd('/')
        if (host.isEmpty()) return null
        val withScheme = if (host.startsWith("http://") || host.startsWith("https://")) {
            host
        } else {
            "http://$host"
        }
        if (HAS_PORT.containsMatchIn(withScheme)) return withScheme
        val port = syncPreferences.desktopSyncPort().get().trim().toIntOrNull() ?: return withScheme
        return "$withScheme:$port"
    }

    private fun post(url: String, body: String, tag: String) {
        scope.launch { send(url, body, tag) }
    }

    private fun send(url: String, body: String, tag: String) {
        runCatching {
            val request = Request.Builder()
                .url(url)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    xLogD("Desktop sync (%s) responded %s", tag, response.code)
                }
            }
        }.onFailure {
            xLogE("Desktop sync ($tag) failed: ${it.message}")
        }
    }

    private companion object {
        const val PROGRESS_INTERVAL_MS = 5_000L
        const val CONNECT_TIMEOUT_SECONDS = 4L
        val JSON_MEDIA_TYPE = "application/json".toMediaType()
        val HAS_PORT = Regex(""":\d+$""")
    }
}
