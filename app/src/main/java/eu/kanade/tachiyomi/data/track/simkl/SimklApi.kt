package eu.kanade.tachiyomi.data.track.simkl

import android.net.Uri
import androidx.core.net.toUri
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.model.TrackMangaMetadata
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import eu.kanade.tachiyomi.data.track.simkl.dto.SimklAnimeResponse
import eu.kanade.tachiyomi.data.track.simkl.dto.SimklOAuth
import eu.kanade.tachiyomi.data.track.simkl.dto.SimklSearchResult
import eu.kanade.tachiyomi.data.track.simkl.dto.SimklSyncResult
import eu.kanade.tachiyomi.data.track.simkl.dto.SimklSyncWatched
import eu.kanade.tachiyomi.data.track.simkl.dto.SimklUser
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.network.jsonMime
import eu.kanade.tachiyomi.network.parseAs
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import logcat.LogPriority
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.injectLazy
import tachiyomi.domain.track.model.Track as DomainTrack

class SimklApi(private val client: OkHttpClient) {

    private val json: Json by injectLazy()
    private val tokenStore: SimklTokenStore by injectLazy()

    private val authClient = client.newBuilder().addInterceptor(SimklInterceptor()).build()

    /**
     * Simkl allows a single POST per second per user token, and a second write while the previous
     * one is still running is rejected with `400 RATE_LIMIT`. Serialise and pace every write
     * (including `/sync/watched`, which is a POST) so progress updates never trip either limit.
     */
    private val writeMutex = Mutex()
    private var lastWriteAt = 0L

    /** Simkl invalidates the previous access token on refresh, so only one refresh may run. */
    private val refreshMutex = Mutex()

    private suspend fun <T> withWriteSlot(block: suspend () -> T): T = writeMutex.withLock {
        val wait = MIN_WRITE_INTERVAL_MS - (System.currentTimeMillis() - lastWriteAt)
        if (wait > 0) delay(wait)
        try {
            block()
        } finally {
            lastWriteAt = System.currentTimeMillis()
        }
    }

    // <-- AUTH V2

    /** Builds the consent URL and stores the PKCE verifier/state for the callback. */
    fun beginAuth(): Uri {
        if (CLIENT_ID.startsWith("REPLACE")) {
            logcat(LogPriority.ERROR) { "Simkl AUTH V2 client_id is not configured" }
        }
        val verifier = SimklPkce.verifier()
        val state = SimklPkce.state()
        tokenStore.savePkce(verifier, state)

        return LOGIN_URL.toUri().buildUpon()
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("client_id", CLIENT_ID)
            .appendQueryParameter("redirect_uri", REDIRECT_URL)
            .appendQueryParameter("scope", SCOPE)
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", SimklPkce.challenge(verifier))
            .appendQueryParameter("code_challenge_method", "S256")
            .build()
    }

    suspend fun accessToken(code: String, state: String): SimklOAuth {
        return withIOContext {
            val (verifier, expectedState) = tokenStore.consumePkce()
                ?: throw IllegalStateException("Simkl login was interrupted, try again")
            if (state != expectedState) throw IllegalStateException("Simkl login state mismatch")

            val oauth = with(json) {
                client.newCall(
                    formRequest(
                        OAUTH_URL,
                        mapOf(
                            "grant_type" to "authorization_code",
                            "client_id" to CLIENT_ID,
                            "code" to code,
                            "redirect_uri" to REDIRECT_URL,
                            "code_verifier" to verifier,
                        ),
                    ),
                ).awaitSuccess().parseAs<SimklOAuth>()
            }.copy(obtainedAt = System.currentTimeMillis())

            tokenStore.save(oauth)
            oauth
        }
    }

    /**
     * Refreshes under a lock and re-checks first: two coroutines refreshing the same grant would
     * invalidate each other's token, which Simkl documents as the classic intermittent-401 trap.
     */
    private suspend fun refreshTokens(stale: SimklOAuth): SimklOAuth = refreshMutex.withLock {
        val current = tokenStore.load()
            ?: throw IllegalStateException("Not authenticated with Simkl")
        if (current.accessToken != stale.accessToken) return@withLock current

        val refreshToken = current.refreshToken
            ?: throw IllegalStateException("Simkl session expired, reconnect")

        val response = with(json) {
            client.newCall(
                formRequest(
                    OAUTH_URL,
                    mapOf(
                        "grant_type" to "refresh_token",
                        "client_id" to CLIENT_ID,
                        "refresh_token" to refreshToken,
                    ),
                ),
            ).awaitSuccess().parseAs<SimklOAuth>()
        }

        val refreshed = response.copy(
            // Refresh is non-rotating, but keep whatever the server returns.
            refreshToken = response.refreshToken ?: refreshToken,
            obtainedAt = System.currentTimeMillis(),
        )

        tokenStore.save(refreshed)
        refreshed
    }

    /** Runs an authenticated call, refreshing once on 401. */
    private suspend fun <T> authed(block: suspend () -> T): T {
        var oauth = tokenStore.load()
            ?: throw IllegalStateException("Not authenticated with Simkl")
        if (oauth.isExpired) {
            oauth = refreshTokens(oauth)
        }

        return try {
            block()
        } catch (e: HttpException) {
            if (e.code != 401) throw e
            refreshTokens(oauth)
            block()
        }
    }

    suspend fun revokeToken(refreshToken: String) {
        withIOContext {
            runCatching {
                client.newCall(
                    formRequest(REVOKE_URL, mapOf("client_id" to CLIENT_ID, "token" to refreshToken)),
                ).awaitSuccess().close()
            }.onFailure { logcat(LogPriority.WARN, it) { "Simkl token revocation failed" } }
        }
    }

    private fun formRequest(url: String, params: Map<String, String>): Request {
        val body = FormBody.Builder()
            .apply { params.forEach { (name, value) -> add(name, value) } }
            .build()
        return POST(url, body = body)
    }

    // AUTH V2 -->

    private suspend fun postSerialized(url: String, body: RequestBody) {
        authed {
            withWriteSlot {
                var attempt = 0
                while (true) {
                    try {
                        authClient.newCall(POST(url, body = body)).awaitSuccess().close()
                        return@withWriteSlot
                    } catch (e: HttpException) {
                        // A bare 429 is the per-second burst limit; it clears in about a second.
                        if (e.code == 429 && attempt < 2) {
                            attempt++
                            delay(1_000L * attempt)
                        } else {
                            throw e
                        }
                    }
                }
            }
        }
    }

    suspend fun addLibAnime(track: Track): Track {
        return withIOContext {
            addToList(track, mediaTypeFor(track))
            track
        }
    }

    /**
     * Records progress, status and rating in a single `/sync/history` call. The history endpoint
     * already moves the item onto the right watchlist, so a follow-up `/sync/add-to-list` would
     * only overwrite the server's decision (and cost another POST).
     */
    suspend fun updateLibAnime(track: Track): Track {
        return withIOContext {
            val mediaType = mediaTypeFor(track)
            val isMovie = mediaType == "movies"

            var status = track.toSimklStatus()
            // Movies have no "watching" bucket; treat a partial watch as completion.
            if (isMovie && status == "watching") status = "completed"

            val rating = track.score.toInt().takeIf { it in 1..10 }
            if (status == "watching" || status == "completed") {
                postHistory(track, mediaType, status, rating)
            } else {
                addToList(track, mediaType)
                if (rating != null) postRating(track, mediaType, rating)
            }

            track
        }
    }

    private fun mediaTypeFor(track: Track): String =
        if (mediaTypeOf(track.tracking_url) == "movies") "movies" else "shows"

    private suspend fun addToList(track: Track, mediaType: String) {
        val payload = buildJsonObject {
            putJsonArray(mediaType) {
                addJsonObject {
                    putJsonObject("ids") {
                        put("simkl", track.remote_id)
                    }
                    put("to", track.toSimklStatus())
                }
            }
        }.toString().toRequestBody(jsonMime)
        postSerialized("$API_URL/sync/add-to-list", payload)
    }

    private suspend fun postHistory(track: Track, mediaType: String, status: String, rating: Int?) {
        val payload = buildJsonObject {
            putJsonArray(mediaType) {
                addJsonObject {
                    putJsonObject("ids") {
                        put("simkl", track.remote_id)
                    }
                    put("status", status)
                    if (rating != null) put("rating", rating)

                    // A "completed" show is expanded server-side into every episode. Otherwise
                    // send the watched episodes explicitly. Anime use AniDB flat numbering, which
                    // the top-level `episodes[]` shorthand maps to season 1.
                    if (mediaType == "shows" && status != "completed") {
                        val last = track.last_episode_seen.toInt()
                        if (last > 0) {
                            putJsonArray("episodes") {
                                for (number in 1..last) {
                                    addJsonObject { put("number", number) }
                                }
                            }
                        }
                    }
                }
            }
        }.toString().toRequestBody(jsonMime)
        postSerialized("$API_URL/sync/history", payload)
    }

    private suspend fun postRating(track: Track, mediaType: String, rating: Int) {
        val payload = buildJsonObject {
            putJsonArray(mediaType) {
                addJsonObject {
                    putJsonObject("ids") {
                        put("simkl", track.remote_id)
                    }
                    put("rating", rating)
                }
            }
        }.toString().toRequestBody(jsonMime)
        postSerialized("$API_URL/sync/ratings", payload)
    }

    suspend fun search(search: String, type: String): List<TrackSearch> {
        return withIOContext {
            authed {
                val searchUrl = "$API_URL/search/$type".toUri().buildUpon()
                    .appendQueryParameter("q", search)
                    .appendQueryParameter("extended", "full")
                    .appendQueryParameter("client_id", CLIENT_ID)
                    .appendQueryParameter("app-name", APP_NAME)
                    .appendQueryParameter("app-version", APP_VERSION)
                    .build()
                with(json) {
                    authClient.newCall(GET(searchUrl.toString()))
                        .awaitSuccess()
                        .parseAs<List<SimklSearchResult>>()
                        .map { it.toTrackSearch(type) }
                }
            }
        }
    }

    /**
     * Checks if the given [track] exists in the user's list and
     * returns all info about it or null if it isn't found.
     */
    suspend fun findLibAnime(track: Track): Track? {
        return withIOContext {
            authed { findLibAnimeAuthed(track) }
        }
    }

    private suspend fun findLibAnimeAuthed(track: Track): Track? {
        val payload = buildJsonArray {
            addJsonObject {
                putJsonObject("ids") {
                    put("simkl", track.remote_id)
                }
            }
        }.toString().toRequestBody(jsonMime)

        val found = withWriteSlot {
            authClient.newCall(POST("$API_URL/sync/watched", body = payload))
                .awaitSuccess()
                .use { response -> with(json) { response.parseAs<List<SimklSyncWatched>>() } }
        }.firstOrNull() ?: return null

        if (!found.isFound) return null
        // An item can be in the library (e.g. plan to watch) without ever being watched.
        val status = found.list ?: return null

        val type = mediaTypeOf(track.tracking_url)
        val queryType = if (type == "tv") "shows" else type
        val typeName = if (type == "movies") "movie" else "show"

        // No `date_from`: it filters to entries changed *strictly after* the timestamp, which
        // would exclude the very item we are looking up.
        val url = "$API_URL/sync/all-items/$queryType/$status".toUri().buildUpon()
            .appendQueryParameter("client_id", CLIENT_ID)
            .appendQueryParameter("app-name", APP_NAME)
            .appendQueryParameter("app-version", APP_VERSION)
            .build()

        val item = with(json) {
            authClient.newCall(GET(url.toString()))
                .awaitSuccess()
                .parseAs<SimklSyncResult>()
                .getFromType(queryType)
                .firstOrNull { it.getFromType(typeName)?.ids?.simkl == track.remote_id }
        } ?: return null

        return item.toTrack(typeName, type, status)
    }

    suspend fun getCurrentUser(): Int {
        return withIOContext {
            authed {
                with(json) {
                    authClient.newCall(GET("$API_URL/users/settings"))
                        .awaitSuccess()
                        .parseAs<SimklUser>()
                        .account.id
                }
            }
        }
    }

    /**
     * ANK: anime whose Simkl record changed since [dateFrom] (ISO-8601). Used by Simkl auto-add.
     * When [dateFrom] is null the server returns the full watchlist.
     */
    suspend fun getRecentAnimeChanges(dateFrom: String?): SimklSyncResult {
        return withIOContext {
            authed {
                val url = "$API_URL/sync/all-items/anime/all".toUri().buildUpon()
                    .apply { if (dateFrom != null) appendQueryParameter("date_from", dateFrom) }
                    .appendQueryParameter("client_id", CLIENT_ID)
                    .appendQueryParameter("app-name", APP_NAME)
                    .appendQueryParameter("app-version", APP_VERSION)
                    .build()
                with(json) {
                    authClient.newCall(GET(url.toString()))
                        .awaitSuccess()
                        .parseAs<SimklSyncResult>()
                }
            }
        }
    }

    suspend fun getSimklAnimeMetadata(track: DomainTrack): TrackMangaMetadata {
        return withIOContext {
            val type = mediaTypeOf(track.remoteUrl)
            // These catalog endpoints are edge-cached; sending Authorization bypasses the cache.
            val url = "$API_URL/$type/${track.remoteId}?extended=full" +
                "&client_id=$CLIENT_ID&app-name=$APP_NAME&app-version=$APP_VERSION"
            with(json) {
                client.newCall(GET(url))
                    .awaitSuccess()
                    .parseAs<SimklAnimeResponse>()
                    .let { anime ->
                        TrackMangaMetadata(
                            remoteId = anime.id,
                            title = anime.title,
                            thumbnailUrl = anime.poster?.let { "$POSTERS_URL${it}_m.webp" },
                            description = anime.overview,
                            authors = when (type) {
                                "anime" -> anime.studios?.joinToString { it.name }
                                "movies" -> anime.director
                                else -> anime.network
                            },
                            artists = anime.network,
                        )
                    }
            }
        }
    }

    companion object {
        /**
         * AUTH V2 client_id. Register the app as "Mobile, desktop & browser apps" at
         * https://simkl.com/settings/developer/ with the redirect URI below; no secret is minted.
         */
        const val CLIENT_ID = "2d2dd49dbc7c4a4997a113f4ec8d1068858ce1a712d2439b4bc0362824ebcd08"

        const val BASE_URL = "https://www.simkl.com"
        private const val API_URL = "https://api.simkl.com"
        private const val OAUTH_URL = "$API_URL/oauth2/token"
        private const val REVOKE_URL = "$API_URL/oauth2/revoke"
        private const val LOGIN_URL = "$BASE_URL/oauth2/authorize"
        const val POSTERS_URL = "https://simkl.in/posters/"

        private const val APP_NAME = "anikku"
        private const val APP_VERSION = "1.0"
        private const val SCOPE = "media:read media:write"

        /** Simkl caps writes at 1 POST/sec; a small margin keeps us safely under it. */
        private const val MIN_WRITE_INTERVAL_MS = 1_100L

        private const val REDIRECT_URL = "anikku://simkl-auth"

        private val MEDIA_TYPES = setOf("anime", "tv", "movies", "movie")

        fun trackUrl(type: String, remoteId: Long): String = "$BASE_URL/$type/$remoteId"

        /**
         * Extracts the media type (`anime`, `tv` or `movies`) from a Simkl URL.
         *
         * Accepts absolute URLs (`https://www.simkl.com/anime/123`), legacy relative values
         * (`/anime/123`) and scheme-less values (`www.simkl.com/anime/123`). Instead of trusting
         * the first path segment — which is the host for a scheme-less URL — it picks the first
         * segment that is a known media type.
         */
        fun mediaTypeOf(url: String): String {
            val trimmed = url.trim()
            val segments = when {
                trimmed.startsWith("http://", ignoreCase = true) ||
                    trimmed.startsWith("https://", ignoreCase = true) -> trimmed.toUri().pathSegments
                else -> trimmed.split('/')
            }

            val type = segments
                .asSequence()
                .map { it.substringBefore('?').substringBefore('#').lowercase() }
                .firstOrNull { it in MEDIA_TYPES }

            return when (type) {
                "anime" -> "anime"
                "tv" -> "tv"
                "movies", "movie" -> "movies"
                else -> {
                    logcat(LogPriority.WARN) { "Unexpected Simkl URL, falling back to anime: $url" }
                    "anime"
                }
            }
        }
    }
}
