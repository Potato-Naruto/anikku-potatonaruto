package eu.kanade.tachiyomi.data.desktopsync

import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.UpdateChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.manga.interactor.GetFavorites
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Writes progress reported by another device into the phone's library.
 *
 * Both the LAN sync and the Google account sync feed it, so an episode resumed on the computer
 * shows up here with its position. Only entries that move an episode forward are written.
 *
 * Devices exchange milliseconds, while Android stores [Chapter.lastPageRead] in seconds, so the
 * conversion happens in one place, here.
 */
class ProgressApplier(
    private val getFavorites: GetFavorites = Injekt.get(),
    private val getChaptersByMangaId: GetChaptersByMangaId = Injekt.get(),
    private val updateChapter: UpdateChapter = Injekt.get(),
) {
    /** @return how many episodes were updated. */
    suspend fun apply(remote: List<DesktopSync.RemoteProgress>): Int {
        val entries = remote.filter { it.series.isNotBlank() }
        if (entries.isEmpty()) return 0

        val library = getFavorites.await()
        if (library.isEmpty()) return 0

        val showsByTitle = library.groupBy { normalizeTitle(it.title) }
        var applied = 0

        entries.groupBy { normalizeTitle(it.series) }.forEach { (title, titleEntries) ->
            showsByTitle[title].orEmpty().forEach { show ->
                val episodes = getChaptersByMangaId.await(show.id)
                val updates = titleEntries.mapNotNull { entry ->
                    episodes.firstOrNull { it.matches(entry) }?.mergeUpdate(entry)
                }
                if (updates.isNotEmpty()) {
                    updateChapter.awaitAll(updates)
                    applied += updates.size
                }
            }
        }

        return applied
    }

    private fun Chapter.matches(entry: DesktopSync.RemoteProgress): Boolean {
        val number = entry.episodeNumber
        if (number != null && chapterNumber >= 0 && chapterNumber.toInt() == number) return true
        return entry.episodeTitle.isNotBlank() &&
            normalizeTitle(name) == normalizeTitle(entry.episodeTitle)
    }

    private fun Chapter.mergeUpdate(entry: DesktopSync.RemoteProgress): ChapterUpdate? {
        if (read) return null
        val positionSeconds = entry.positionMs / MILLIS_PER_SECOND
        val durationSeconds = entry.durationMs / MILLIS_PER_SECOND
        val advanced = positionSeconds > lastPageRead
        if (!entry.watched && !advanced) return null

        return ChapterUpdate(
            id = id,
            read = if (entry.watched) true else null,
            lastPageRead = if (entry.watched) {
                durationSeconds.coerceAtLeast(positionSeconds).coerceAtLeast(lastPageRead)
            } else {
                positionSeconds
            },
            totalPages = durationSeconds.takeIf { it > 0 },
        )
    }

    private fun normalizeTitle(value: String): String =
        value.trim().lowercase().replace(WHITESPACE, " ")

    private companion object {
        const val MILLIS_PER_SECOND = 1_000L
        val WHITESPACE = Regex("""\s+""")
    }
}
