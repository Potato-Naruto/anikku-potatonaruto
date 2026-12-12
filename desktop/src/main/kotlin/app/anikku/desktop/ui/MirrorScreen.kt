package app.anikku.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.anikku.desktop.AppState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image
import java.net.HttpURLConnection
import java.net.URL

private const val FRAME_INTERVAL_MS = 100L
private const val TIMEOUT_MS = 3_000

/** Longest pause between two attempts while the phone is not answering. */
private const val MAX_RETRY_DELAY_MS = 2_000L

/** Failed fetches in a row before the mirror is called dead instead of merely slow. */
private const val DEAD_AFTER = 15

/**
 * The phone's screen, mirrored over the Wi-Fi.
 *
 * This is the fallback for when casting an episode does not work: whatever the phone shows (or just
 * the app picked in the system dialog on Android 14+) appears here.
 */
@Composable
fun MirrorScreen(state: AppState) {
    val url = state.mirror.url.takeIf { state.mirror.active && it.isNotBlank() }
    var frame by remember(url) { mutableStateOf<ImageBitmap?>(null) }
    var problem by remember(url) { mutableStateOf<String?>(null) }

    LaunchedEffect(url) {
        frame = null
        problem = null
        if (url == null) return@LaunchedEffect
        var failures = 0
        while (isActive) {
            val bytes = withContext(Dispatchers.IO) { fetchFrame(url) }
            if (bytes == null) {
                failures++
                problem = if (failures >= DEAD_AFTER) {
                    "The phone stopped sending its screen. Stop the cast there and start it again."
                } else {
                    "Waiting for the phone's screen…"
                }
                // A phone that went away or slept is not asked ten times a second; the pause
                // grows until it comes back, so the mirror does not hammer a dead address.
                delay(minOf(FRAME_INTERVAL_MS * failures, MAX_RETRY_DELAY_MS))
                continue
            }
            failures = 0
            val decoded = runCatching { Image.makeFromEncoded(bytes).toComposeImageBitmap() }.getOrNull()
            if (decoded != null) {
                frame = decoded
                problem = null
            } else {
                problem = "The phone sent a frame this app could not read"
            }
            delay(FRAME_INTERVAL_MS)
        }
    }

    Column(Modifier.fillMaxSize().padding(24.dp)) {
        Text("Phone screen", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(4.dp))
        Text(
            text = if (url == null) {
                "Nothing is being mirrored right now."
            } else {
                "Mirroring from $url"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))

        if (url == null) {
            Column(
                modifier = Modifier.fillMaxSize().padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "Start the mirror on your phone",
                    style = MaterialTheme.typography.titleMedium,
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "On the phone open More → Settings → Data and storage → Desktop app and " +
                        "tap \"Cast phone screen to desktop\". On Android 14 and newer the system " +
                        "dialog lets you share only Anikku instead of the whole screen. The phone " +
                        "must be on the same Wi-Fi as this computer, and it offers its sound when " +
                        "it is allowed to record audio.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.width(620.dp),
                )
            }
        } else {
            PhoneFrame(frame = frame, problem = problem, modifier = Modifier.weight(1f))
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Sound",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(12.dp))
                Slider(
                    value = state.settings.mirrorVolume.toFloat(),
                    onValueChange = { state.setMirrorVolume(it.toInt()) },
                    valueRange = 0f..100f,
                    modifier = Modifier.width(220.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "${state.settings.mirrorVolume}%",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.weight(1f))
            }
            Text(
                text = "The phone is sharing its screen and its sound. Stop it from the phone's " +
                    "notification, or from the tray menu on this computer.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * The mirrored picture, fitted to the space the window gives it.
 *
 * Measuring the image freely drew it at its own pixel size and pushed it out of the window, and a
 * fixed cap shrank a landscape capture to a postage stamp, so the image is laid out with
 * [ContentScale.Fit] inside the box that is actually available.
 */
@Composable
private fun PhoneFrame(frame: ImageBitmap?, problem: String?, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.fillMaxWidth().background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        if (frame != null) {
            Image(
                bitmap = frame,
                contentDescription = "Phone screen",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().padding(8.dp),
            )
        }
        problem?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White.copy(alpha = 0.75f),
                modifier = Modifier.padding(16.dp),
            )
        }
    }
}

/** One JPEG frame, or null when the phone does not answer. */
private fun fetchFrame(url: String): ByteArray? = runCatching {
    val connection = URL(url).openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = TIMEOUT_MS
        connection.readTimeout = TIMEOUT_MS
        connection.useCaches = false
        if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
        connection.inputStream.use { it.readBytes() }.takeIf { it.isNotEmpty() }
    } finally {
        connection.disconnect()
    }
}.getOrNull()
