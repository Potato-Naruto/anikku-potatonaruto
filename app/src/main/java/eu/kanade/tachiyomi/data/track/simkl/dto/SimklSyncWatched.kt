package eu.kanade.tachiyomi.data.track.simkl.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * One entry of the `POST /sync/watched` response.
 *
 * `result` is documented as `true`, `false` **or the string `"not_found"`**, so it cannot be
 * modelled as a `Boolean`. Only `result` is returned for `"not_found"`, which is why every other
 * field needs a default.
 */
@Serializable
data class SimklSyncWatched(
    val result: JsonElement? = null,
    @SerialName("last_watched_at")
    val lastWatchedAt: String? = null,
    val list: String? = null,
    @SerialName("episodes_total")
    val episodesTotal: Long? = null,
    @SerialName("episodes_watched")
    val episodesWatched: Long? = null,
) {
    /** True only when Simkl resolved the ID and the item is in the user's library. */
    val isFound: Boolean
        get() = result?.jsonPrimitive?.booleanOrNull == true
}
