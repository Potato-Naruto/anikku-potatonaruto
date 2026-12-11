package app.anikku.desktop.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.anikku.desktop.data.Episode
import app.anikku.desktop.data.Series

private fun continueLabel(series: Series): String {
    val episode = series.nextEpisode ?: return "Continue watching"
    return if (episode.resumable) "Resume ${formatTime(episode.positionMs)}" else "Continue watching"
}

private fun progressLabel(episode: Episode): String = when {
    episode.durationMs > 0 && episode.positionMs > 0 ->
        " • ${formatTime(episode.positionMs)} / ${formatTime(episode.durationMs)}"
    episode.positionMs > 0 -> " • ${formatTime(episode.positionMs)}"
    else -> ""
}

@Composable
fun SeriesScreen(
    series: Series,
    onBack: () -> Unit,
    onPlay: (Episode) -> Unit,
    onToggleWatched: (Episode, Boolean) -> Unit,
    onAddFolder: () -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 24.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← Library") }
            Spacer(Modifier.weight(1f))
            Button(
                onClick = { series.nextEpisode?.let(onPlay) },
                enabled = series.nextEpisode != null,
            ) {
                Text(continueLabel(series))
            }
        }

        Spacer(Modifier.height(8.dp))
        Text(series.title, style = MaterialTheme.typography.headlineMedium)
        Text(
            text = "${series.episodes.size} episodes • ${series.folder}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )

        Spacer(Modifier.height(18.dp))

        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (series.episodes.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("No episodes found in this folder", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = onAddFolder) { Text("Add another folder") }
                }
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    itemsIndexed(series.episodes) { index, episode ->
                        EpisodeRow(
                            index = index + 1,
                            episode = episode,
                            onPlay = { onPlay(episode) },
                            onToggleWatched = { watched -> onToggleWatched(episode, watched) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EpisodeRow(
    index: Int,
    episode: Episode,
    onPlay: () -> Unit,
    onToggleWatched: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onPlay)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = index.toString().padStart(2, '0'),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.width(40.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(
                text = episode.title,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = episode.path.fileName.toString() + progressLabel(episode),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TextButton(onClick = { onToggleWatched(!episode.watched) }) {
            Text(if (episode.watched) "✓ Watched" else "Mark watched")
        }
        Spacer(Modifier.width(8.dp))
        TextButton(onClick = onPlay) { Text("▶ Play") }
    }
}
