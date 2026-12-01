package eu.kanade.tachiyomi.data.track.simkl.dto

import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.simkl.SimklApi
import eu.kanade.tachiyomi.data.track.simkl.toTrackStatus
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * `GET /sync/all-items/{type}/{status}` response.
 *
 * The API keys the payload by `shows`, `anime` and `movies` (not `tv`), and only includes the
 * keys that actually have items — an empty result is `{}`. Every field therefore needs a default.
 */
@Serializable
data class SimklSyncResult(
    val shows: List<SimklSyncItem> = emptyList(),
    val anime: List<SimklSyncItem> = emptyList(),
    val movies: List<SimklSyncItem> = emptyList(),
) {
    fun getFromType(type: String): List<SimklSyncItem> {
        return when (type) {
            "shows", "tv" -> shows
            "anime" -> anime
            "movies" -> movies
            else -> emptyList()
        }
    }
}

/**
 * One library entry. `show` and `movie` are mutually exclusive, so both must be optional.
 */
@Serializable
data class SimklSyncItem(
    val show: SimklSyncResultItem? = null,
    val movie: SimklSyncResultItem? = null,
    @SerialName("total_episodes_count")
    val totalEpisodesCount: Long? = null,
    @SerialName("watched_episodes_count")
    val watchedEpisodesCount: Double? = null,
    @SerialName("user_rating")
    val userRating: Int? = null,
) {
    fun toTrack(typeName: String, type: String, statusString: String): Track? {
        val resultData = getFromType(typeName) ?: return null

        return Track.create(TrackerManager.SIMKL).apply {
            title = resultData.title
            remote_id = resultData.ids.simkl
            if (typeName != "movie") {
                total_episodes = totalEpisodesCount ?: 0L
                last_episode_seen = watchedEpisodesCount ?: 0.0
            } else {
                total_episodes = 1
                last_episode_seen = if (statusString == "completed") 1.0 else 0.0
            }
            score = userRating?.toDouble() ?: 0.0
            status = toTrackStatus(statusString)
            tracking_url = SimklApi.trackUrl(type, resultData.ids.simkl)
        }
    }

    fun getFromType(typeName: String): SimklSyncResultItem? {
        return when (typeName) {
            "show" -> show
            "movie" -> movie
            else -> null
        }
    }
}

@Serializable
data class SimklSyncResultItem(
    val title: String,
    val ids: SimklSyncResultIds,
)

@Serializable
data class SimklSyncResultIds(
    val simkl: Long,
)

@Serializable
data class SimklAnimeResponse(
    val id: Long? = null,
    val title: String,
    val poster: String? = null,
    val overview: String? = null,
    val network: String? = null,
    val director: String? = null,
    val studios: List<SimklStudio>? = null,
)

@Serializable
class SimklStudio(
    val name: String,
)
