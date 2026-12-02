package eu.kanade.domain.manga.interactor

import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.repository.MangaRepository

/**
 * ANK: adds an anime to the library when the user watches an episode, without requiring an
 * explicit "add to library" tap. No-op if the anime is already in the library.
 */
class EnsureAnimeInLibrary(
    private val mangaRepository: MangaRepository,
    private val updateManga: UpdateManga,
    private val libraryPreferences: LibraryPreferences,
) {

    suspend fun await(animeId: Long) {
        val anime = mangaRepository.getMangaById(animeId)
        if (anime.favorite) return

        updateManga.awaitUpdateFavorite(animeId, true)

        val defaultCategory = libraryPreferences.defaultCategory().get()
        if (defaultCategory > 0) {
            mangaRepository.setMangaCategories(animeId, listOf(defaultCategory.toLong()))
        }
    }
}
