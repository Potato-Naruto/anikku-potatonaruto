package eu.kanade.tachiyomi.data.track.simkl

import eu.kanade.domain.manga.interactor.EnsureAnimeInLibrary
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.network.NetworkHelper
import logcat.LogPriority
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.track.repository.TrackRepository
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * ANK: adds anime that were recently watched on Simkl to the local library.
 *
 * The window is [yesterday 00:00 local, now]. Only items that already have a local Simkl track are
 * added; extension title matching is intentionally conservative to avoid adding wrong series.
 * The `simkl_last_watched` cache is updated for every seen id so the library can sort by it.
 */
class SimklAutoAddInteractor(
    networkHelper: NetworkHelper,
    private val trackRepository: TrackRepository,
    private val ensureAnimeInLibrary: EnsureAnimeInLibrary,
    private val libraryPreferences: LibraryPreferences,
) {

    private val simklApi = SimklApi(networkHelper.client)

    suspend fun await() {
        if (!libraryPreferences.autoAddSimkl().get()) return
        withIOContext {
            runCatching { run() }
                .onFailure { logcat(LogPriority.ERROR, it) { "Simkl auto-add failed" } }
        }
    }

    private suspend fun run() {
        val now = System.currentTimeMillis()
        val windowStart = LocalDate.now()
            .minusDays(1)
            .atStartOfDay(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()

        val dateFrom = libraryPreferences.simklActivitiesSnapshot().get()
            .ifBlank { Instant.ofEpochMilli(now - TWO_DAYS_MS).toString() }

        val result = simklApi.getRecentAnimeChanges(dateFrom)

        val seen = libraryPreferences.simklAutoAddSeen().get().toMutableSet()
        val cache = parseCache(libraryPreferences.simklLastWatchedCache().get()).toMutableMap()
        val localTracks = trackRepository.getTracks()
            .filter { it.trackerId == TrackerManager.SIMKL }
            .associateBy { it.remoteId }

        for (item in result.anime + result.shows) {
            val remoteId = item.show?.ids?.simkl ?: item.movie?.ids?.simkl ?: continue
            val time = item.lastWatchedAtMillis() ?: continue
            cache[remoteId] = maxOf(cache[remoteId] ?: 0L, time)

            if (time < windowStart || time > now) continue
            if (!seen.add("$remoteId@$time")) continue

            val track = localTracks[remoteId] ?: continue
            ensureAnimeInLibrary.await(track.mangaId)
        }

        libraryPreferences.simklAutoAddSeen().set(seen)
        libraryPreferences.simklLastWatchedCache().set(serializeCache(cache))
        libraryPreferences.simklActivitiesSnapshot().set(Instant.ofEpochMilli(now).toString())
    }

    private fun parseCache(raw: String): Map<Long, Long> {
        if (raw.isBlank()) return emptyMap()
        return raw.lineSequence()
            .mapNotNull { line ->
                val index = line.indexOf(':')
                if (index <= 0) return@mapNotNull null
                val id = line.substring(0, index).toLongOrNull() ?: return@mapNotNull null
                val time = line.substring(index + 1).toLongOrNull() ?: return@mapNotNull null
                id to time
            }
            .toMap()
    }

    private fun serializeCache(cache: Map<Long, Long>): String =
        cache.entries.joinToString("\n") { "${it.key}:${it.value}" }

    private companion object {
        const val TWO_DAYS_MS = 2L * 24 * 60 * 60 * 1000
    }
}
