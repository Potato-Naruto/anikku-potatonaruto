package app.anikku.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.anikku.desktop.AppState
import app.anikku.desktop.data.SettingsStore
import app.anikku.desktop.player.CaptionPreview
import app.anikku.desktop.player.PlayerEngine
import app.anikku.desktop.player.VlcRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private const val APP_VERSION = "0.6.9"

@Composable
fun SettingsScreen(
    state: AppState,
    onAddFolder: () -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Column {
                Text("Settings", style = MaterialTheme.typography.headlineMedium)
                Text(
                    text = "Anikku for desktop $APP_VERSION",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item { SectionTitle("Appearance") }
        item {
            SettingsCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Dark theme", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            text = "Use the dark Anikku palette",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = state.settings.darkTheme,
                        onCheckedChange = state::setDarkTheme,
                    )
                }
            }
        }

        item { SectionTitle("Playback") }
        item {
            SettingsCard {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Player engine", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = "The built-in engine decodes with FFmpeg, needs nothing installed, and " +
                            "keeps a cast's separate audio file in step with the picture. VLC (libvlc) " +
                            "is the older engine, and is used when VLC is installed on this machine.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val current = PlayerEngine.from(state.settings.playerEngine)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        PlayerEngine.entries.forEach { engine ->
                            TextButton(
                                onClick = { state.setPlayerEngine(engine) },
                                modifier = Modifier.border(
                                    width = if (engine == current) 2.dp else 1.dp,
                                    color = if (engine == current) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.outlineVariant
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                ),
                            ) {
                                Text(
                                    text = engine.title,
                                    fontWeight = if (engine == current) FontWeight.SemiBold else FontWeight.Normal,
                                )
                            }
                        }
                    }
                    Text(
                        text = if (VlcRuntime.available) {
                            "VLC found on this machine. Episodes play inside Anikku and remember where you stopped."
                        } else {
                            "VLC is not installed; the built-in engine is the only in-app player here."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        item { SectionTitle("Captions") }
        item { CaptionPreviewCard(state) }
        item {
            SettingsCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Show captions from casts", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                text = "The caption track selected on your phone is drawn over the " +
                                    "video as soon as a cast arrives. The player's CC button switches " +
                                    "tracks and turns them off.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = state.settings.captionsEnabled,
                            onCheckedChange = state::setCaptionsEnabled,
                        )
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Use the subtitle file's styling", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                text = "ASS/SSA files carry their own fonts, colours, borders and " +
                                    "placement, so dialogue sits at the bottom and signs stay where " +
                                    "the script puts them. Turn this off to draw every line with " +
                                    "your phone's caption style instead.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = state.settings.captionFileStyling,
                            onCheckedChange = state::setCaptionFileStyling,
                        )
                    }

                    Text(
                        text = "Caption size: ${(state.settings.captionScale * 100).roundToInt()}%",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Slider(
                        value = state.settings.captionScale,
                        onValueChange = state::setCaptionScale,
                        valueRange = 0.5f..2.5f,
                        steps = 7,
                    )

                    val offsetY = state.settings.captionOffsetY
                    Text(
                        text = when {
                            offsetY > 0.5f -> "Caption height: ${offsetY.roundToInt()}% above the file's"
                            offsetY < -0.5f -> "Caption height: ${(-offsetY).roundToInt()}% below the file's"
                            else -> "Caption height: where the file puts them"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Slider(
                        value = offsetY,
                        onValueChange = state::setCaptionOffsetY,
                        valueRange = -40f..40f,
                        steps = 15,
                    )

                    val offsetX = state.settings.captionOffsetX
                    Text(
                        text = when {
                            offsetX > 0.5f -> "Caption side: ${offsetX.roundToInt()}% to the right"
                            offsetX < -0.5f -> "Caption side: ${(-offsetX).roundToInt()}% to the left"
                            else -> "Caption side: centred where the file puts them"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Slider(
                        value = offsetX,
                        onValueChange = state::setCaptionOffsetX,
                        valueRange = -40f..40f,
                        steps = 15,
                    )

                    Text("Caption colour", style = MaterialTheme.typography.bodyMedium)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CAPTION_COLORS.forEach { (name, color) ->
                            CaptionSwatch(
                                color = color,
                                selected = state.settings.captionTextColor == color.value.toInt(),
                                onClick = { state.setCaptionTextColor(color.value.toInt()) },
                                label = name,
                            )
                        }
                        TextButton(onClick = { state.setCaptionTextColor(null) }) {
                            Text(
                                text = "File and phone colours",
                                fontWeight = if (state.settings.captionTextColor == null) {
                                    FontWeight.SemiBold
                                } else {
                                    FontWeight.Normal
                                },
                            )
                        }
                    }

                    Text(
                        text = "Colour, position and size set here apply to every caption line on " +
                            "top of the file. The colours, font and outline you changed on the " +
                            "phone still win where the file does not say; everything you left at " +
                            "its default comes from the file.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        item { SectionTitle("Google account") }
        item {
            SettingsCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val account = state.googleAccount
                    if (!account.signedIn) {
                        Text(
                            text = "Sign in with the same Google account you use on your phone. Watch " +
                                "progress then follows you between the two, on any network.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        var showClientFields by remember { mutableStateOf(!state.googleClientConfigured) }

                        if (showClientFields) {
                            Text(
                                text = "OAuth client for this app: paste the client ID and secret of " +
                                    "an OAuth client of type Desktop app from the same Google Cloud " +
                                    "project as the phone (Google Drive API enabled). The client secret " +
                                    "can stay empty for Android-type clients.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )

                            var clientId by remember { mutableStateOf("") }
                            var clientSecret by remember { mutableStateOf("") }

                            OutlinedTextField(
                                value = clientId,
                                onValueChange = { clientId = it },
                                label = { Text("Client ID") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = clientSecret,
                                onValueChange = { clientSecret = it },
                                label = { Text("Client secret") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Button(
                                onClick = { state.saveGoogleClient(clientId, clientSecret) },
                                enabled = !state.googleBusy && clientId.isNotBlank(),
                            ) {
                                Text(if (state.googleBusy) "Waiting for the browser…" else "Save and sign in")
                            }
                            if (state.googleClientConfigured) {
                                TextButton(onClick = { showClientFields = false }) { Text("Cancel") }
                            }
                        } else {
                            Button(
                                onClick = state::signInWithGoogle,
                                enabled = !state.googleBusy,
                            ) {
                                Text(if (state.googleBusy) "Waiting for the browser…" else "Sign in with Google")
                            }
                            TextButton(onClick = { showClientFields = true }) {
                                Text("Use a different OAuth client")
                            }
                        }
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = account.email.ifBlank { "Google account" },
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                                Text(
                                    text = if (state.lastAccountSyncAt > 0) {
                                        "Progress is synced through this account"
                                    } else {
                                        "Not synced yet"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = state.settings.cloudSyncEnabled,
                                onCheckedChange = state::setCloudSyncEnabled,
                            )
                        }
                        Row {
                            TextButton(onClick = state::syncWithGoogleNow) { Text("Sync now") }
                            Spacer(Modifier.width(8.dp))
                            TextButton(onClick = state::signOutOfGoogle) { Text("Sign out") }
                        }
                    }

                    state.googleError?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }

        item { SectionTitle("Anikku on Android") }
        item {
            SettingsCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Share progress with the Android app", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            text = "Progress travels both ways: episodes started here stay resumable " +
                                "on your phone, and the other way around.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = state.settings.desktopSyncEnabled,
                        onCheckedChange = state::setDesktopSyncEnabled,
                    )
                }
            }
        }

        if (state.settings.desktopSyncEnabled) {
            item {
                SettingsCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Enter one of these addresses in Anikku on your phone",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        val urls = state.syncUrls
                        if (urls.isEmpty()) {
                            Text(
                                text = "No local network address found. Connect this computer to Wi-Fi.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        } else {
                            urls.forEach { url ->
                                Text(
                                    text = url,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }

                        state.syncError?.let { message ->
                            Text(
                                text = message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }

                        Spacer(Modifier.height(2.dp))

                        var portText by remember(state.settings.desktopSyncPort) {
                            mutableStateOf(state.settings.desktopSyncPort.toString())
                        }
                        val parsedPort = portText.toIntOrNull()
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = portText,
                                onValueChange = { portText = it.filter(Char::isDigit).take(5) },
                                label = { Text("Port") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.width(150.dp),
                            )
                            Spacer(Modifier.width(10.dp))
                            Button(
                                onClick = { parsedPort?.let(state::setDesktopSyncPort) },
                                enabled = parsedPort != null && parsedPort != state.settings.desktopSyncPort,
                            ) {
                                Text("Apply")
                            }
                            Spacer(Modifier.weight(1f))
                            Text(
                                text = if (state.syncRunning) "Listening" else "Stopped",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            item {
                SettingsCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Accept casts from the phone", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                text = "In the phone's player, tap the cast button and pick this computer. " +
                                    "The same stream plays here at the same position, with the subtitle " +
                                    "track chosen on the phone. Downloads are served from the phone.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = state.settings.mirrorAndroidCasts,
                            onCheckedChange = state::setMirrorAndroidCasts,
                        )
                    }
                }
            }
        }

        item { SectionTitle("Library folders") }
        if (state.settings.libraryFolders.isEmpty()) {
            item {
                SettingsCard {
                    Text(
                        text = "No folders added yet.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            items(state.settings.libraryFolders, key = { it }) { folder ->
                SettingsCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = folder,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(12.dp))
                        TextButton(onClick = { state.removeFolder(folder) }) { Text("Remove") }
                    }
                }
            }
        }
        item {
            Button(onClick = onAddFolder) { Text("Add folder") }
        }

        item { SectionTitle("About") }
        item {
            SettingsCard {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Local library player", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = "Episodes play in the built-in player. Watch progress is stored on this " +
                            "machine and exchanged with Anikku on your phone over the local network, in " +
                            "both directions.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Settings file: ${SettingsStore.defaultSettingsFile()}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/**
 * Live still of the captions, drawn by the player's own renderer.
 *
 * It re-paints whenever a caption setting changes, so the sliders, the colour swatches and the
 * two switches are judged on the result instead of on a description.
 */
@Composable
private fun CaptionPreviewCard(state: AppState) {
    val settings = state.captionSettings
    val phoneStyle = state.lastCaptionStyle
    var frame by remember { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(settings, phoneStyle) {
        // Coalesced: dragging a slider emits a value per pixel, and only the last one matters.
        delay(40)
        frame = withContext(Dispatchers.Default) {
            CaptionPreview.render(settings, phoneStyle).toComposeImageBitmap()
        }
    }

    SettingsCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Preview", style = MaterialTheme.typography.bodyLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Box(
                    modifier = Modifier
                        .width(360.dp)
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF0A0F15))
                        .border(
                            width = 1.dp,
                            color = MaterialTheme.colorScheme.outlineVariant,
                            shape = RoundedCornerShape(10.dp),
                        ),
                ) {
                    frame?.let { bitmap ->
                        Image(
                            bitmap = bitmap,
                            contentDescription = "Caption preview",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    if (!settings.enabled) {
                        Text(
                            text = "Captions are turned off",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.Center),
                        )
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "A dialogue line and a typeset sign, drawn exactly as they are over " +
                            "a cast.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "This still follows the size, height, side and colour below as you " +
                            "change them; the sample text is not from the episode.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 12.dp),
    )
}

/** Colours offered for captions, as name to ARGB. */
private val CAPTION_COLORS = listOf(
    "White" to Color(0xFFFFFFFF),
    "Yellow" to Color(0xFFFFFF00),
    "Cyan" to Color(0xFF00FFFF),
    "Green" to Color(0xFF7CFF7C),
    "Black" to Color(0xFF000000),
)

@Composable
private fun CaptionSwatch(
    color: Color,
    selected: Boolean,
    onClick: () -> Unit,
    label: String,
) {
    Box(
        modifier = Modifier
            .size(28.dp)
            .clip(CircleShape)
            .background(color)
            .border(
                width = if (selected) 3.dp else 1.dp,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                shape = CircleShape,
            )
            .clickable(onClick = onClick)
            .semantics { contentDescription = "$label caption colour" },
    )
}

@Composable
private fun SettingsCard(content: @Composable () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            content()
        }
    }
}
