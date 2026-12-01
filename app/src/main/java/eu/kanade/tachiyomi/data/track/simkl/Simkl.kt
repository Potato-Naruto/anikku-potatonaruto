package eu.kanade.tachiyomi.data.track.simkl

import android.net.Uri
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.model.TrackMangaMetadata
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.Flow
import logcat.LogPriority
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.injectLazy
import tachiyomi.domain.track.model.Track as DomainTrack

class Simkl(id: Long) : BaseTracker(id, "Simkl") {

    companion object {
        const val WATCHING = 1L
        const val COMPLETED = 2L
        const val ON_HOLD = 3L
        const val NOT_INTERESTING = 4L
        const val PLAN_TO_WATCH = 5L

        /** Non-secret placeholder: the real grant lives in the encrypted token store. */
        private const val CREDENTIAL_MARKER = "oauth2"

        private val SCORE_LIST = IntRange(0, 10)
            .map(Int::toString)
            .toImmutableList()
    }

    private val tokenStore: SimklTokenStore by injectLazy()

    private val api by lazy { SimklApi(client) }

    // The grant, not the credentials row, decides whether Simkl is connected.
    override val isLoggedIn: Boolean
        get() = tokenStore.hasUsableGrant()

    override val isLoggedInFlow: Flow<Boolean>
        get() = tokenStore.loggedIn

    override fun getScoreList(): ImmutableList<String> = SCORE_LIST

    override fun displayScore(track: DomainTrack): String {
        return track.score.toInt().toString()
    }

    fun beginAuth(): Uri = api.beginAuth()

    private suspend fun add(track: Track): Track {
        return api.addLibAnime(track)
    }

    override suspend fun update(track: Track, didReadChapter: Boolean): Track {
        if (track.status != COMPLETED) {
            if (didReadChapter) {
                if (track.last_episode_seen.toLong() == track.total_episodes && track.total_episodes > 0) {
                    track.status = COMPLETED
                } else {
                    track.status = WATCHING
                }
            }
        }

        return api.updateLibAnime(track)
    }

    override suspend fun bind(track: Track, hasReadChapters: Boolean): Track {
        val remoteTrack = api.findLibAnime(track)
        return if (remoteTrack != null) {
            track.copyPersonalFrom(remoteTrack)
            track.library_id = remoteTrack.library_id

            if (track.status != COMPLETED) {
                track.status = if (hasReadChapters) WATCHING else track.status
            }

            // Guard against stale blank URLs even when we have a remote match
            if (track.tracking_url.isBlank()) {
                val type = SimklApi.mediaTypeOf(remoteTrack.tracking_url).takeIf { it.isNotBlank() } ?: "anime"
                track.tracking_url = SimklApi.trackUrl(type, track.remote_id)
            }

            update(track)
        } else {
            // Set default fields if it's not found in the list
            track.status = if (hasReadChapters) WATCHING else PLAN_TO_WATCH
            track.score = 0.0

            // Always generate a valid tracking URL for new entries
            if (track.tracking_url.isBlank()) {
                track.tracking_url = SimklApi.trackUrl("anime", track.remote_id)
            }

            add(track)
        }
    }

    override suspend fun search(query: String): List<TrackSearch> {
        return api.search(query, "anime") +
            api.search(query, "tv") +
            api.search(query, "movie")
    }

    override suspend fun refresh(track: Track): Track {
        api.findLibAnime(track)?.let { remoteTrack ->
            track.copyPersonalFrom(remoteTrack)
            track.total_episodes = remoteTrack.total_episodes
        }
        return track
    }

    override fun getLogo() = R.drawable.brand_simkl

    override fun getStatusList(): List<Long> {
        return listOf(WATCHING, COMPLETED, ON_HOLD, NOT_INTERESTING, PLAN_TO_WATCH)
    }

    override fun getStatus(status: Long): StringResource? = when (status) {
        WATCHING -> AYMR.strings.watching
        PLAN_TO_WATCH -> AYMR.strings.plan_to_watch
        COMPLETED -> MR.strings.completed
        ON_HOLD -> MR.strings.on_hold
        NOT_INTERESTING -> AYMR.strings.not_interesting
        else -> null
    }

    override fun getReadingStatus(): Long = WATCHING

    override fun getRereadingStatus(): Long = 0

    override fun getCompletionStatus(): Long = COMPLETED

    /** Simkl only supports the browser flow; there is no username/password sign-in. */
    override suspend fun login(username: String, password: String) = Unit

    suspend fun loginWithCode(code: String, state: String) {
        try {
            api.accessToken(code, state)
            val user = api.getCurrentUser()
            saveCredentials(user.toString(), CREDENTIAL_MARKER)
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Simkl login failed" }
            logout()
        }
    }

    override suspend fun getMangaMetadata(track: DomainTrack): TrackMangaMetadata {
        return api.getSimklAnimeMetadata(track)
    }

    override fun logout() {
        val refreshToken = tokenStore.load()?.refreshToken
        super.logout()
        tokenStore.clear()
        if (refreshToken != null) {
            // Revoking either half ends the whole grant; best effort, nothing to report back.
            launchIO { api.revokeToken(refreshToken) }
        }
    }

    // KMK -->
    override fun hasNotStartedReading(status: Long): Boolean = status == PLAN_TO_WATCH
    // KMK <--
}
