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
    // ANK: when the item was last watched on Simkl (ISO-8601)
    @SerialName("last_watched_at")
    val lastWatchedAt: String? = null,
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

    // ANK: last-watched timestamp in epoch millis, reading the item or its nested show/movie.
    fun lastWatchedAtMillis(): Long? =
        (lastWatchedAt ?: show?.lastWatchedAt ?: movie?.lastWatchedAt)
            ?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }
}

@Serializable
data class SimklSyncResultItem(
    val title: String,
    val ids: SimklSyncResultIds,
    // ANK: some responses nest the timestamp inside the item
    @SerialName("last_watched_at")
    val lastWatchedAt: String? = null,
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
