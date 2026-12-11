package app.anikku.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.anikku.desktop.AppState
import app.anikku.desktop.data.ContinueWatching
import app.anikku.desktop.data.Series

@Composable
fun LibraryScreen(
    state: AppState,
    onOpenSeries: (String) -> Unit,
    onResume: (ContinueWatching) -> Unit,
    onAddFolder: () -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 24.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Library", style = MaterialTheme.typography.headlineMedium)
                Text(
                    text = "${state.series.size} series • ${state.series.sumOf { it.episodes.size }} episodes",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedTextField(
                value = state.searchQuery,
                onValueChange = { state.searchQuery = it },
                placeholder = { Text("Search") },
                singleLine = true,
                shape = RoundedCornerShape(28.dp),
                modifier = Modifier.width(260.dp),
            )
            Spacer(Modifier.width(12.dp))
            Button(onClick = onAddFolder) { Text("Add folder") }
        }

        if (state.scanning) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().padding(top = 16.dp).height(3.dp),
            )
        } else {
            Spacer(Modifier.height(16.dp))
        }

        Spacer(Modifier.height(16.dp))

        val continueWatching = state.continueWatching
        if (state.searchQuery.isBlank() && continueWatching.isNotEmpty()) {
            Text(
                text = "Continue watching",
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(10.dp))
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                items(continueWatching, key = { it.key }) { item ->
                    ContinueWatchingCard(
                        item = item,
                        onClick = { onResume(item) },
                    )
                }
            }
            Spacer(Modifier.height(22.dp))
        }

        when {
            state.settings.libraryFolders.isEmpty() -> LibraryEmptyState(
                title = "Your library is empty",
                message = "Add a folder with anime episodes. Each sub-folder becomes a series.",
                actionLabel = "Add library folder",
                onAction = onAddFolder,
            )

            state.visibleSeries.isEmpty() -> LibraryEmptyState(
                title = if (state.series.isEmpty()) "No videos found" else "No matches",
                message = if (state.series.isEmpty()) {
                    "The folders you added contain no supported video files yet."
                } else {
                    "Nothing matches \"${state.searchQuery}\"."
                },
                actionLabel = null,
                onAction = null,
            )

            else -> LazyVerticalGrid(
                columns = GridCells.Adaptive(190.dp),
                horizontalArrangement = Arrangement.spacedBy(18.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(state.visibleSeries, key = { it.id }) { series ->
                    SeriesCard(series = series, onClick = { onOpenSeries(series.id) })
                }
            }
        }
    }
}

@Composable
private fun ContinueWatchingCard(item: ContinueWatching, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .width(330.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .clickable(onClick = onClick)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(
                    Brush.linearGradient(
                        listOf(
                            posterColor(item.seriesTitle).copy(alpha = 0.9f),
                            posterColor(item.seriesTitle).copy(alpha = 0.35f),
                        ),
                    ),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = item.seriesTitle.take(1).uppercase(),
                style = MaterialTheme.typography.headlineSmall,
                color = Color.White.copy(alpha = 0.92f),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = item.seriesTitle,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = item.episodeTitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(6.dp))
            LinearProgressIndicator(
                progress = { item.fraction },
                modifier = Modifier.fillMaxWidth().height(3.dp),
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = if (item.fromPhone) {
                    "Resume ${formatTime(item.positionMs)} • from phone"
                } else {
                    "Resume ${formatTime(item.positionMs)}"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun SeriesCard(series: Series, onClick: () -> Unit) {
    Column(Modifier.width(190.dp).clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(14.dp))
                .background(
                    Brush.linearGradient(
                        listOf(
                            posterColor(series.title).copy(alpha = 0.9f),
                            posterColor(series.title).copy(alpha = 0.35f),
                        ),
                    ),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = series.title.take(1).uppercase(),
                style = MaterialTheme.typography.displayLarge,
                color = Color.White.copy(alpha = 0.92f),
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(
            text = series.title,
            style = MaterialTheme.typography.titleSmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = "${series.episodes.size} episodes • ${series.watchedCount} watched",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (series.watchedCount > 0) {
            LinearProgressIndicator(
                progress = { series.progress },
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp).height(4.dp),
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            )
        }
    }
}

@Composable
private fun LibraryEmptyState(
    title: String,
    message: String,
    actionLabel: String?,
    onAction: (() -> Unit)?,
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(title, style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(8.dp))
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.height(20.dp))
            Button(onClick = onAction) { Text(actionLabel) }
        }
    }
}
