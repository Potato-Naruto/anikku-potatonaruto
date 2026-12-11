package eu.kanade.tachiyomi.data.desktopsync

import eu.kanade.domain.sync.SyncPreferences
import exh.log.xLogD
import exh.log.xLogE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/** A caption file offered with a cast; [selected] mirrors the track switched on in the player. */
@Serializable
data class DesktopCastSubtitle(
    val url: String = "",
    val lang: String = "",
    val selected: Boolean = false,
)

/**
 * An audio file offered with a cast; [selected] mirrors the track switched on in the player.
 *
 * Anime sources often ship the audio as its own file next to a silent video, so a cast without
 * these plays with no sound at all.
 */
@Serializable
data class DesktopCastAudio(
    val url: String = "",
    val lang: String = "",
    val selected: Boolean = false,
)

/**
 * How this phone draws captions, taken from the player's subtitle settings.
 *
 * The names follow the mpv options the player writes, so the desktop player can draw the same
 * looking captions instead of its own defaults.
 */
@Serializable
data class DesktopCastSubtitleStyle(
    val fontSize: Int = 55,
    val fontScale: Float = 1f,
    val textColor: Int = 0xFFFFFFFF.toInt(),
    val backgroundColor: Int = 0,
    val outlineColor: Int = 0xFF000000.toInt(),
    val outlineSize: Int = 3,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val fontFamily: String = "Sans Serif",
    /** mpv's `sub-pos`: 100 sits at the bottom edge, 0 at the top. */
    val position: Int = 100,
    val shadowOffset: Int = 0,
)

/** Everything the desktop needs to start playing what the phone is playing. */
@Serializable
data class DesktopCastRequest(
    val series: String = "",
    val episodeNumber: Int? = null,
    val episodeTitle: String = "",
    val url: String = "",
    val contentType: String = "video/mp4",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val headers: Map<String, String> = emptyMap(),
    val subtitles: List<DesktopCastSubtitle> = emptyList(),
    val audio: List<DesktopCastAudio> = emptyList(),
    val subtitleStyle: DesktopCastSubtitleStyle? = null,
)

/** What the desktop player is doing, so the phone's cast UI follows it. */
@Serializable
data class DesktopCastStatus(
    val active: Boolean = false,
    val playing: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val title: String = "",
    val subtitle: String = "",
    val error: String? = null,
)

@Serializable
private data class ControlPayload(val action: String, val value: Long = 0L)

/**
 * Talks to the Anikku desktop app's cast endpoints.
 *
 * The desktop is listed in the built-in cast sheet (see `CastManager`) and driven like a
 * Chromecast: the same media the phone would send one, the same captions, the same controls.
 */
class DesktopCastClient(
    private val syncPreferences: SyncPreferences,
) {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Base address of the desktop app. An address found on this network wins over the one typed in
     * Settings, because a live answer is more accurate than a saved one after a router change.
     */
    fun baseUrl(): String? = DesktopDiscovery.cached() ?: configuredUrl()

    /** Looks for the desktop on the local network, skipping a cached answer. */
    suspend fun discover(): String? = DesktopDiscovery.discover(port = configuredPort())

    /** Probes the network again, for a desktop that was closed or changed address. */
    suspend fun rediscover(): String? = DesktopDiscovery.discover(force = true, port = configuredPort())

    private fun configuredPort(): Int =
        syncPreferences.desktopSyncPort().get().trim().toIntOrNull() ?: DesktopDiscovery.DEFAULT_PORT

    private fun configuredUrl(): String? {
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

    suspend fun cast(request: DesktopCastRequest): Boolean {
        val url = baseUrl() ?: return false
        return send("$url/api/cast", json.encodeToString(request), "cast")
    }

    suspend fun control(action: String, value: Long = 0L): Boolean {
        val url = baseUrl() ?: return false
        return send("$url/api/cast/control", json.encodeToString(ControlPayload(action, value)), "control $action")
    }

    suspend fun status(): DesktopCastStatus? = withContext(Dispatchers.IO) {
        val url = "${baseUrl() ?: return@withContext null}/api/cast/status"
        runCatching {
            client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) return@use null
                json.decodeFromString<DesktopCastStatus>(response.body?.string() ?: return@use null)
            }
        }.onFailure {
            xLogD("Desktop cast (status) failed: ${it.message}")
        }.getOrNull()
    }

    private suspend fun send(url: String, body: String, tag: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            client.newCall(
                Request.Builder()
                    .url(url)
                    .post(body.toRequestBody(JSON_MEDIA_TYPE))
                    .build(),
            ).execute().use { it.isSuccessful }
        }.onFailure {
            xLogE("Desktop cast ($tag) failed: ${it.message}")
        }.getOrDefault(false)
    }

    private companion object {
        const val TIMEOUT_SECONDS = 5L
        val JSON_MEDIA_TYPE = "application/json".toMediaType()
        val HAS_PORT = Regex(""":\d+$""")
    }
}
