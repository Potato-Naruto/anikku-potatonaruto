package eu.kanade.tachiyomi.ui.continuewatching

import androidx.compose.runtime.Immutable
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.history.model.HistoryWithRelations
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

// ANK: episodes with a saved playback position that have not been fully watched
class ContinueWatchingScreenModel(
    private val getHistory: GetHistory = Injekt.get(),
) : StateScreenModel<ContinueWatchingScreenModel.State>(State()) {

    init {
        screenModelScope.launch {
            getHistory.subscribe(
                query = "",
                unfinishedManga = null,
                unfinishedChapter = true,
                nonLibraryEntries = null,
            )
                .map { entries ->
                    entries
                        .filter { !it.read && it.lastPageRead > 0L }
                        .take(MAX_ENTRIES)
                        .toImmutableList()
                }
                .distinctUntilChanged()
                .collect { entries ->
                    mutableState.update { it.copy(isLoading = false, entries = entries) }
                }
        }
    }

    @Immutable
    data class State(
        val isLoading: Boolean = true,
        val entries: ImmutableList<HistoryWithRelations> = persistentListOf(),
    )

    private companion object {
        const val MAX_ENTRIES = 50
    }
}
