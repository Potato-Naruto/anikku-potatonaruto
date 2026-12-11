package app.anikku.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.anikku.desktop.AppState
import app.anikku.desktop.data.Episode
import app.anikku.desktop.data.FolderPicker
import app.anikku.desktop.player.PlayerRequest

sealed interface Route {
    data object Library : Route
    data object Settings : Route
    data object Mirror : Route
    data class SeriesDetail(val id: String) : Route
    data class Player(val request: PlayerRequest) : Route
}

@Composable
fun AnikkuApp(state: AppState) {
    AnikkuTheme(darkTheme = state.settings.darkTheme) {
        var route by remember {
            mutableStateOf<Route>(if (state.mirror.active) Route.Mirror else Route.Library)
        }

        LaunchedEffect(state.settings.libraryFolders) { state.rescan() }

        // A phone that starts mirroring its screen brings this app to the mirror, the same way a
        // cast opens the player. It does not yank the user back once they navigate away.
        LaunchedEffect(state.mirror.active) {
            if (state.mirror.active) route = Route.Mirror
        }

        // The Android app asks us to play something: jump straight into the player.
        LaunchedEffect(state.castSeq) {
            val cast = state.pendingCast ?: return@LaunchedEffect
            println("[cast] opening player for ${cast.url}")
            route = Route.Player(state.castRequest(cast))
            state.consumeCast()
        }

        val play: (String, Episode) -> Unit = { seriesId, episode ->
            val show = state.series.firstOrNull { it.id == seriesId }
            if (show != null) {
                route = Route.Player(state.playerRequest(show, episode))
            }
        }

        when (val current = route) {
            is Route.Player -> PlayerScreen(
                state = state,
                request = current.request,
                onBack = {
                    val seriesId = current.request.seriesId
                    route = if (seriesId != null) Route.SeriesDetail(seriesId) else Route.Library
                },
                onOpen = { route = Route.Player(it) },
            )

            else -> Row(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                AppNavigationRail(route = current, onNavigate = { route = it })
                VerticalDivider()
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    when (current) {
                        Route.Library -> LibraryScreen(
                            state = state,
                            onOpenSeries = { route = Route.SeriesDetail(it) },
                            onResume = { item ->
                                val show = state.series.firstOrNull { it.id == item.seriesId }
                                val episode = show?.episodes?.firstOrNull { it.key == item.episodeKey }
                                val request = if (show != null && episode != null) {
                                    state.playerRequest(show, episode)
                                } else {
                                    state.phoneRequest(item.remoteKey)
                                }
                                if (request != null) route = Route.Player(request)
                            },
                            onAddFolder = { FolderPicker.pick()?.let(state::addFolder) },
                        )

                        Route.Settings -> SettingsScreen(
                            state = state,
                            onAddFolder = { FolderPicker.pick()?.let(state::addFolder) },
                        )

                        Route.Mirror -> MirrorScreen(state = state)

                        is Route.SeriesDetail -> {
                            val show = state.series.firstOrNull { it.id == current.id }
                            if (show == null) {
                                MissingSeries(onBack = { route = Route.Library })
                            } else {
                                SeriesScreen(
                                    series = show,
                                    onBack = { route = Route.Library },
                                    onPlay = { episode -> play(show.id, episode) },
                                    onToggleWatched = { episode, watched ->
                                        state.setWatched(episode.path, watched)
                                    },
                                    onAddFolder = { FolderPicker.pick()?.let(state::addFolder) },
                                )
                            }
                        }

                        is Route.Player -> Unit
                    }
                }
            }
        }
    }
}

@Composable
private fun AppNavigationRail(
    route: Route,
    onNavigate: (Route) -> Unit,
) {
    NavigationRail(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
        Spacer(Modifier.height(16.dp))
        Text(
            text = "▶",
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = "Anikku",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(top = 4.dp, bottom = 20.dp),
        )

        NavigationRailItem(
            selected = route !is Route.Settings && route !is Route.Mirror,
            onClick = { onNavigate(Route.Library) },
            icon = { Text("▤") },
            label = { Text("Library") },
        )
        NavigationRailItem(
            selected = route is Route.Mirror,
            onClick = { onNavigate(Route.Mirror) },
            icon = { Text("▣") },
            label = { Text("Phone screen") },
        )
        NavigationRailItem(
            selected = route is Route.Settings,
            onClick = { onNavigate(Route.Settings) },
            icon = { Text("⚙") },
            label = { Text("Settings") },
        )
    }
}

@Composable
private fun MissingSeries(onBack: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Series not found", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(12.dp))
        Button(onClick = onBack) { Text("Back to library") }
    }
}
