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
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

private const val FRAME_INTERVAL_MS = 100L
private const val TIMEOUT_MS = 3_000

/** Longer than the phone's keep-alive, so a quiet screen is not mistaken for a dead phone. */
private const val STREAM_TIMEOUT_MS = 15_000

/** Longest pause between two attempts while the phone is not answering. */
private const val MAX_RETRY_DELAY_MS = 2_000L

/** Failed fetches in a row before the mirror is called dead instead of merely slow. */
private const val DEAD_AFTER = 15

/** A picture bigger than this on the wire means the stream lost its place, so start over. */
private const val MAX_FRAME_BYTES = 8 * 1024 * 1024

private const val WAITING_MESSAGE = "Waiting for the phone's screen…"
private const val DEAD_MESSAGE = "The phone stopped sending its screen. Stop the cast there and start it again."

/**
 * The phone's screen, mirrored over the Wi-Fi.
 *
 * This is the fallback for when casting an episode does not work: whatever the phone shows (or just
 * the app picked in the system dialog on Android 14+) appears here.
 *
 * The phone serves its frames on one long-lived connection; a phone whose app predates that is
 * polled for one picture at a time instead.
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

        var stream: FrameStream? = null
        var failures = 0
        var pollOnly = false

        try {
            while (isActive) {
                if (!pollOnly && stream == null) {
                    val link = try {
                        withContext(Dispatchers.IO) { FrameStream.open(streamUrl(url)) }
                    } catch (e: IOException) {
                        null
                    }
                    when (link) {
                        null -> {
                            // Not asking ten times a second: the pause grows until the phone answers.
                            failures++
                            problem = if (failures >= DEAD_AFTER) DEAD_MESSAGE else WAITING_MESSAGE
                            delay(minOf(FRAME_INTERVAL_MS * failures, MAX_RETRY_DELAY_MS))
                            continue
                        }
                        FrameLink.NotReady -> {
                            delay(FRAME_INTERVAL_MS)
                            continue
                        }
                        FrameLink.NoStream -> {
                            pollOnly = true
                            continue
                        }
                        is FrameLink.Open -> stream = link.stream
                    }
                }

                val bytes = if (pollOnly) {
                    withContext(Dispatchers.IO) { fetchFrame(url) }
                } else {
                    val current = stream ?: continue
                    val read = withContext(Dispatchers.IO) { current.readFrame() }
                    if (read == null) {
                        current.close()
                        stream = null
                        null
                    } else {
                        read
                    }
                }

                if (bytes == null) {
                    failures++
                    problem = if (failures >= DEAD_AFTER) DEAD_MESSAGE else WAITING_MESSAGE
                    // A phone that went away or slept is not asked ten times a second; the pause
                    // grows until it comes back, so the mirror does not hammer a dead address.
                    delay(minOf(FRAME_INTERVAL_MS * failures, MAX_RETRY_DELAY_MS))
                    continue
                }
                failures = 0
                if (bytes.isEmpty()) {
                    // A keep-alive: the phone is there, nothing on it has changed.
                    problem = null
                    continue
                }
                val decoded = runCatching { Image.makeFromEncoded(bytes).toComposeImageBitmap() }.getOrNull()
                if (decoded != null) {
                    frame = decoded
                    problem = null
                } else {
                    problem = "The phone sent a frame this app could not read"
                }
                // The stream paces itself; a polled phone is asked again at the frame rate.
                if (pollOnly) delay(FRAME_INTERVAL_MS)
            }
        } finally {
            stream?.close()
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

/** Where the phone serves its frames as one stream, next to the single-frame address. */
private fun streamUrl(frameUrl: String): String =
    frameUrl.trim().replace("/mirror/frame", "/mirror/stream", ignoreCase = true)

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

/** What came of asking the phone for its frame stream. */
internal sealed interface FrameLink {
    data class Open(val stream: FrameStream) : FrameLink

    /** The phone answered, but its capture has not started yet. */
    data object NotReady : FrameLink

    /** This phone's app predates the stream, so its frames are fetched one at a time. */
    data object NoStream : FrameLink
}

/**
 * The one connection to the phone's mirror.
 *
 * The phone frames each picture with a four-byte length, so the whole mirror travels over a single
 * connection and the desktop never opens one per picture.
 */
internal class FrameStream private constructor(
    private val connection: HttpURLConnection,
    private val input: InputStream,
) {
    /** The next picture, an empty array for a keep-alive, or null once the phone stopped. */
    fun readFrame(): ByteArray? {
        val header = ByteArray(HEADER_BYTES)
        if (!readFully(header)) return null
        val length = ((header[0].toInt() and 0xFF) shl 24) or
            ((header[1].toInt() and 0xFF) shl 16) or
            ((header[2].toInt() and 0xFF) shl 8) or
            (header[3].toInt() and 0xFF)
        if (length == 0) return ByteArray(0)
        if (length < 0 || length > MAX_FRAME_BYTES) return null
        val payload = ByteArray(length)
        return if (readFully(payload)) payload else null
    }

    fun close() {
        runCatching { input.close() }
        runCatching { connection.disconnect() }
    }

    private fun readFully(buffer: ByteArray): Boolean {
        var read = 0
        while (read < buffer.size) {
            val count = try {
                input.read(buffer, read, buffer.size - read)
            } catch (e: IOException) {
                return false
            }
            if (count <= 0) return false
            read += count
        }
        return true
    }

    companion object {
        const val HEADER_BYTES = 4

        /** Throws [IOException] when the phone cannot be reached at all. */
        fun open(url: String): FrameLink {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = STREAM_TIMEOUT_MS
            connection.useCaches = false
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                runCatching { connection.disconnect() }
                return if (code == HttpURLConnection.HTTP_NOT_FOUND) FrameLink.NoStream else FrameLink.NotReady
            }
            return FrameLink.Open(FrameStream(connection, connection.inputStream.buffered()))
        }
    }
}
