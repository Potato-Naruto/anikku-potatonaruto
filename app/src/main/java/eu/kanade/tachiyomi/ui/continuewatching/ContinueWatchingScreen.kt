package eu.kanade.tachiyomi.ui.continuewatching

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.manga.components.MangaCover
import eu.kanade.presentation.util.Screen
import eu.kanade.presentation.util.formatChapterNumber
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.util.lang.toTimestampString
import kotlinx.coroutines.launch
import tachiyomi.domain.history.model.HistoryWithRelations
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.i18n.ank.AMR
import tachiyomi.presentation.core.components.FastScrollLazyColumn
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.LoadingScreen
import uy.kohesive.injekt.injectLazy

// ANK
object ContinueWatchingScreen : Screen() {
    @Suppress("unused")
    private fun readResolve(): Any = ContinueWatchingScreen

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val screenModel = rememberScreenModel { ContinueWatchingScreenModel() }
        val state by screenModel.state.collectAsState()
        val playerPreferences: PlayerPreferences by injectLazy()

        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(AMR.strings.continue_watching),
                    navigateUp = navigator::pop,
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { contentPadding ->
            when {
                state.isLoading -> {
                    LoadingScreen(Modifier.padding(contentPadding))
                }
                state.entries.isEmpty() -> {
                    EmptyScreen(
                        stringRes = AMR.strings.continue_watching_empty,
                        modifier = Modifier.padding(contentPadding),
                    )
                }
                else -> {
                    FastScrollLazyColumn(
                        contentPadding = contentPadding,
                    ) {
                        items(
                            items = state.entries,
                            key = { "continue-${it.id}" },
                        ) { entry ->
                            ContinueWatchingItem(
                                entry = entry,
                                onClick = {
                                    scope.launch {
                                        MainActivity.startPlayerActivity(
                                            context,
                                            entry.mangaId,
                                            entry.chapterId,
                                            playerPreferences.alwaysUseExternalPlayer().get(),
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ContinueWatchingItem(
    entry: HistoryWithRelations,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .height(96.dp)
            .padding(horizontal = MaterialTheme.padding.medium, vertical = MaterialTheme.padding.small),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MangaCover.Book(
            data = entry.coverData,
            modifier = Modifier.fillMaxHeight(),
            size = MangaCover.Size.Medium,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = MaterialTheme.padding.medium, end = MaterialTheme.padding.small),
        ) {
            Text(
                text = entry.title,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = if (entry.chapterNumber > -1) {
                    stringResource(
                        AYMR.strings.recent_anime_time,
                        formatChapterNumber(entry.chapterNumber),
                        entry.readAt?.toTimestampString().orEmpty(),
                    )
                } else {
                    entry.readAt?.toTimestampString().orEmpty()
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = stringResource(
                    AMR.strings.episode_progress_short,
                    formatSeconds(entry.lastPageRead),
                    formatSeconds(entry.totalPages),
                ),
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
            )
            if (entry.totalPages > 0L) {
                LinearProgressIndicator(
                    progress = { (entry.lastPageRead.toFloat() / entry.totalPages).coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                )
            }
        }
    }
}

// ANK: episode progress is stored in seconds
private fun formatSeconds(seconds: Long): String {
    val safe = seconds.coerceAtLeast(0L)
    val hours = safe / 3600
    val minutes = (safe % 3600) / 60
    val remainingSeconds = safe % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, remainingSeconds)
    } else {
        "%d:%02d".format(minutes, remainingSeconds)
    }
}
