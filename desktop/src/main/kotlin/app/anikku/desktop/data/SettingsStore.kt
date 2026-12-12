package app.anikku.desktop.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption

const val DEFAULT_SYNC_PORT = 8585

/** Where playback of one episode stopped, keyed by the episode file path. */
@Serializable
data class EpisodeProgress(
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val watched: Boolean = false,
    val updatedAt: Long = 0L,
) {
    val fraction: Float
        get() = if (durationMs <= 0) 0f else (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)
}

@Serializable
data class DesktopSettings(
    val libraryFolders: List<String> = emptyList(),
    val watchedEpisodes: Set<String> = emptySet(),
    val darkTheme: Boolean = true,
    val episodeProgress: Map<String, EpisodeProgress> = emptyMap(),
    /** Watch progress pushed by the Android app, keyed with [syncKey]. */
    val androidProgress: Map<String, RemoteProgress> = emptyMap(),
    /** Casts played here, kept so "Continue watching" can resume the stream later. */
    val castResume: Map<String, CastResume> = emptyMap(),
    /**
     * Dub each series was last watched in, keyed by the lowercased series title, so a cast starts
     * on the language the user picked last time instead of whatever the phone happened to choose.
     */
    val preferredDubs: Map<String, String> = emptyMap(),
    /** Where the phone last announced a screen mirror, so a restart keeps showing it. */
    val mirror: MirrorState = MirrorState(),
    // On by default: the phone finds this app on the network and casts to it without setup.
    val desktopSyncEnabled: Boolean = true,
    val desktopSyncPort: Int = DEFAULT_SYNC_PORT,
    val mirrorAndroidCasts: Boolean = true,
    /** Volume of the mirrored sound on this machine, in percent. */
    val mirrorVolume: Int = 100,
    /**
     * Playback engine: "ffmpeg" decodes in the app itself, "vlc" drives an installed libvlc.
     * The built-in one is the default because a cast's separate audio file stays in sync there.
     */
    val playerEngine: String = "ffmpeg",
    /** Sync watch progress through the signed-in Google account, on any network. */
    val cloudSyncEnabled: Boolean = true,
    // ANK: captions are drawn by this app over the video, so how they look is set here too.
    /** Show the cast's captions as soon as the phone's track arrives. */
    val captionsEnabled: Boolean = true,
    /** Draw ASS/SSA lines with the file's own fonts, colours and placement. */
    val captionFileStyling: Boolean = true,
    /** Size multiplier over the phone's (or the file's) caption size. */
    val captionScale: Float = 1f,
    /** Sideways nudge for every caption line, in percent of the picture width. */
    val captionOffsetX: Float = 0f,
    /** How far captions are lifted off the bottom, in percent of the picture height. */
    val captionOffsetY: Float = 0f,
    /** Colour forced on every caption line, or null to keep the file's and the phone's. */
    val captionTextColor: Int? = null,
)

class SettingsStore(
    private val file: Path = defaultSettingsFile(),
) {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    fun load(): DesktopSettings = runCatching {
        json.decodeFromString<DesktopSettings>(Files.readString(file))
    }.getOrDefault(DesktopSettings())

    fun save(settings: DesktopSettings) {
        runCatching {
            file.parent?.let(Files::createDirectories)
            val temporary = file.resolveSibling("${file.fileName}.tmp")
            Files.writeString(temporary, json.encodeToString(settings))
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        fun defaultSettingsFile(): Path = Paths.get(
            System.getProperty("user.home"),
            ".anikku",
            "desktop",
            "settings.json",
        )
    }
}
