package eu.kanade.tachiyomi.data.track.simkl

import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.simkl.dto.SimklSyncResult
import eu.kanade.tachiyomi.data.track.simkl.dto.SimklSyncWatched
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Regression tests for the Simkl response shapes documented at api.simkl.org.
 *
 * The tracker used to crash while decoding these payloads, which silently aborted every
 * progress refresh.
 */
class SimklDtoTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Test
    fun `watched lookup accepts not_found result`() {
        val watched = json.decodeFromString<List<SimklSyncWatched>>(
            """[{"ids":{"simkl":99999991},"result":"not_found"}]""",
        ).single()

        assertFalse(watched.isFound)
        assertNull(watched.list)
        assertNull(watched.lastWatchedAt)
    }

    @Test
    fun `watched lookup accepts boolean results`() {
        val notInLibrary = json.decodeFromString<List<SimklSyncWatched>>(
            """[{"ids":{"simkl":53536},"result":false,"simkl":53536,"list":null,"last_watched_at":null}]""",
        ).single()
        assertFalse(notInLibrary.isFound)

        val completed = json.decodeFromString<List<SimklSyncWatched>>(
            """[{"ids":{"simkl":2090},"result":true,"simkl":2090,"list":"completed","last_watched_at":"2026-05-15T00:35:15Z"}]""",
        ).single()
        assertTrue(completed.isFound)
        assertEquals("completed", completed.list)
        assertEquals("2026-05-15T00:35:15Z", completed.lastWatchedAt)
    }

    @Test
    fun `watched lookup accepts plan to watch without a watch timestamp`() {
        val watched = json.decodeFromString<List<SimklSyncWatched>>(
            """[{"ids":{"simkl":297},"result":true,"simkl":297,"list":"plantowatch","last_watched_at":null}]""",
        ).single()

        assertTrue(watched.isFound)
        assertEquals("plantowatch", watched.list)
        assertNull(watched.lastWatchedAt)
    }

    @Test
    fun `all items accepts a payload with only the anime key`() {
        val result = json.decodeFromString<SimklSyncResult>(
            """
            {
              "anime": [
                {
                  "total_episodes_count": 26,
                  "watched_episodes_count": 12,
                  "user_rating": 8,
                  "status": "watching",
                  "show": { "title": "Cowboy Bebop", "ids": { "simkl": 37089 } }
                }
              ]
            }
            """.trimIndent(),
        )

        val item = result.getFromType("anime").single()
        val track = item.toTrack("show", "anime", "watching")!!

        assertEquals(37089L, track.remote_id)
        assertEquals(26L, track.total_episodes)
        assertEquals(12.0, track.last_episode_seen)
        assertEquals(8.0, track.score)
        assertEquals(Simkl.WATCHING, track.status)
        assertEquals("https://www.simkl.com/anime/37089", track.tracking_url)
    }

    @Test
    fun `all items accepts the shows key and a movie entry`() {
        val result = json.decodeFromString<SimklSyncResult>(
            """
            {
              "shows": [
                {
                  "total_episodes_count": 178,
                  "watched_episodes_count": 0,
                  "status": "plantowatch",
                  "show": { "title": "Charmed", "ids": { "simkl": 297 } }
                }
              ],
              "movies": [
                {
                  "status": "completed",
                  "movie": { "title": "Inception", "ids": { "simkl": 472214 } }
                }
              ]
            }
            """.trimIndent(),
        )

        assertEquals(297L, result.getFromType("shows").single().getFromType("show")?.ids?.simkl)
        assertEquals(472214L, result.getFromType("movies").single().getFromType("movie")?.ids?.simkl)
        assertTrue(result.getFromType("anime").isEmpty())
    }

    @Test
    fun `all items accepts an empty object`() {
        val result = json.decodeFromString<SimklSyncResult>("{}")

        assertTrue(result.getFromType("shows").isEmpty())
        assertTrue(result.getFromType("anime").isEmpty())
        assertTrue(result.getFromType("movies").isEmpty())
    }

    @Test
    fun `not interesting maps to the current dropped status`() {
        val track = Track.create(Simkl.WATCHING)
        track.status = Simkl.NOT_INTERESTING

        assertEquals("dropped", track.toSimklStatus())
        assertEquals(Simkl.NOT_INTERESTING, toTrackStatus("dropped"))
        assertEquals(Simkl.NOT_INTERESTING, toTrackStatus("notinteresting"))
    }
}
