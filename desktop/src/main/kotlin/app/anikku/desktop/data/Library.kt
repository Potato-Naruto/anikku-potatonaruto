package app.anikku.desktop.data

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension

/** Below this many milliseconds a position is treated as "not started" rather than "resume". */
const val RESUME_THRESHOLD_MS = 15_000L

private val VIDEO_EXTENSIONS = setOf(
    "mp4",
    "mkv",
    "webm",
    "avi",
    "mov",
    "m4v",
    "ts",
    "m2ts",
    "flv",
    "wmv",
    "mpg",
    "mpeg",
    "ogv",
)

data class Episode(
    val path: Path,
    val title: String,
    val number: Int?,
    val watched: Boolean,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    /** When this episode was last played on either device, for "Continue watching" ordering. */
    val lastPlayedAt: Long = 0L,
) {
    val key: String
        get() = path.toAbsolutePath().normalize().toString()

    val fraction: Float
        get() = if (durationMs <= 0) 0f else (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)

    val resumable: Boolean
        get() = !watched && positionMs >= RESUME_THRESHOLD_MS
}

data class Series(
    val id: String,
    val title: String,
    val folder: Path,
    val episodes: List<Episode>,
) {
    val watchedCount: Int
        get() = episodes.count { it.watched }

    val progress: Float
        get() = if (episodes.isEmpty()) 0f else watchedCount.toFloat() / episodes.size

    /** The episode "Continue watching" should open: partly watched first, then the next unseen one. */
    val nextEpisode: Episode?
        get() = episodes.firstOrNull { it.resumable }
            ?: episodes.firstOrNull { !it.watched }
            ?: episodes.firstOrNull()

    /** Partly watched episodes, most recently played first. */
    val inProgress: List<Episode>
        get() = episodes
            .filter { it.resumable }
            .sortedByDescending { it.lastPlayedAt }
}

/**
 * One row of the "Continue watching" shelf: a local episode, or a stream a phone cast to this
 * machine that can be resumed from here.
 */
data class ContinueWatching(
    /** Stable identity: the episode's file path, or the phone's series and episode number. */
    val key: String,
    val seriesTitle: String,
    val episodeTitle: String,
    val positionMs: Long,
    val durationMs: Long,
    val lastPlayedAt: Long,
    /** Set when the episode is part of a library folder on this machine. */
    val seriesId: String? = null,
    val episodeKey: String? = null,
    /** Set when the row resumes a stream the phone sent here. */
    val remoteKey: String? = null,
    /** Stream address the phone shared for this episode; blank for local files. */
    val phoneUrl: String = "",
) {
    val fraction: Float
        get() = if (durationMs <= 0) 0f else (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)

    /** True for streams remembered from a phone cast rather than local files. */
    val fromPhone: Boolean
        get() = seriesId == null

    /** Partly watched: below the threshold there is nothing to continue, near the end it counts as
     * watched. */
    val resumable: Boolean
        get() = positionMs >= RESUME_THRESHOLD_MS && fraction < 0.9f
}

/**
 * Builds the "Continue watching" shelf: partly watched local episodes plus the episodes the phone
 * is partway through, newest first. The phone's entries can start here because each progress
 * update carries the stream address. An entry is left out when the same episode is in the library
 * or when the phone did not share an address, because it could not play.
 */
fun continueWatchingRows(
    series: List<Series>,
    casts: Map<String, CastResume> = emptyMap(),
    phone: Map<String, RemoteProgress> = emptyMap(),
): List<ContinueWatching> {
    val local = series.mapNotNull { show ->
        show.inProgress.firstOrNull()?.let { episode ->
            ContinueWatching(
                key = episode.key,
                seriesTitle = show.title,
                episodeTitle = episode.title,
                positionMs = episode.positionMs,
                durationMs = episode.durationMs,
                lastPlayedAt = episode.lastPlayedAt,
                seriesId = show.id,
                episodeKey = episode.key,
            )
        }
    }
    val localKeys = series
        .flatMap { show -> show.episodes.map { syncKey(show.title, it.number) } }
        .toSet()

    // The same episode can arrive as a cast played here and as the phone's own progress: keep the
    // newest position, and the stream address from whichever side has one.
    val phoneRows = LinkedHashMap<String, ContinueWatching>()
    fun addPhoneRow(row: ContinueWatching) {
        val current = phoneRows[row.key]
        phoneRows[row.key] = if (current == null || row.lastPlayedAt >= current.lastPlayedAt) {
            row.copy(phoneUrl = row.phoneUrl.ifBlank { current?.phoneUrl.orEmpty() })
        } else {
            current.copy(phoneUrl = current.phoneUrl.ifBlank { row.phoneUrl })
        }
    }
    casts.values.forEach { resume ->
        addPhoneRow(
            ContinueWatching(
                key = resume.key,
                seriesTitle = resume.cast.series.ifBlank { "Unknown series" },
                episodeTitle = fallbackEpisodeTitle(resume.cast.episodeTitle, resume.cast.episodeNumber),
                positionMs = resume.positionMs,
                durationMs = resume.durationMs,
                lastPlayedAt = resume.updatedAt,
                remoteKey = resume.key,
                phoneUrl = resume.cast.url,
            ),
        )
    }
    phone.values.filterNot { it.watched }.forEach { entry ->
        addPhoneRow(
            ContinueWatching(
                key = entry.key,
                seriesTitle = entry.series.ifBlank { "Unknown series" },
                episodeTitle = fallbackEpisodeTitle(entry.episodeTitle, entry.episodeNumber),
                positionMs = entry.positionMs,
                durationMs = entry.durationMs,
                lastPlayedAt = entry.updatedAt,
                remoteKey = entry.key,
                phoneUrl = entry.url,
            ),
        )
    }
    val played = phoneRows.values.filter {
        it.resumable && it.phoneUrl.isNotBlank() && it.key !in localKeys
    }
    return (local + played).sortedByDescending { it.lastPlayedAt }
}

private fun fallbackEpisodeTitle(title: String, number: Int?): String =
    title.ifBlank { number?.let { "Episode $it" } ?: "Episode" }

/** The keys of every episode this machine has a file for, keyed the way the phone keys its own. */
fun localSyncKeys(series: List<Series>): Set<String> = series
    .flatMap { show -> show.episodes.map { syncKey(show.title, it.number) } }
    .toSet()

/**
 * Drops phone entries that can no longer be continued here.
 *
 * The phone used to send progress without a stream address, and entries can also lose their
 * address when a stream expires. Such an entry cannot start playback and no longer says anything
 * about a file on this machine, so it is pruned instead of lingering in the settings and travelling
 * back to the phone. Entries matching a local episode are kept: they still mark it watched and
 * resume it here.
 */
fun pruneUnplayablePhoneProgress(
    progress: Map<String, RemoteProgress>,
    localKeys: Set<String>,
): Map<String, RemoteProgress> = progress.filterValues { entry ->
    entry.url.isNotBlank() || entry.key in localKeys
}

/**
 * Turns library folders into series.
 *
 * Each immediate sub-folder containing video files is one series; video files directly inside a
 * library folder are grouped into a series named after that folder.
 */
object LibraryScanner {
    fun scan(
        roots: List<Path>,
        watched: Set<String>,
        localProgress: Map<String, EpisodeProgress> = emptyMap(),
        remoteProgress: Map<String, RemoteProgress> = emptyMap(),
    ): List<Series> = roots
        .flatMap { scanRoot(it, watched, localProgress, remoteProgress) }
        .sortedBy { it.title.lowercase() }

    private fun scanRoot(
        root: Path,
        watched: Set<String>,
        localProgress: Map<String, EpisodeProgress>,
        remoteProgress: Map<String, RemoteProgress>,
    ): List<Series> {
        if (!root.isDirectory()) return emptyList()

        val looseVideos = videosIn(root, recursive = false)
        val rootSeries = if (looseVideos.isEmpty()) {
            emptyList()
        } else {
            listOf(buildSeries(root.name, root, looseVideos, watched, localProgress, remoteProgress))
        }

        val subFolders = runCatching {
            root.listDirectoryEntries()
                .filter { it.isDirectory() && !it.name.startsWith(".") }
                .sortedBy { it.name.lowercase() }
        }.getOrDefault(emptyList())

        val childSeries = subFolders.mapNotNull { folder ->
            val videos = videosIn(folder, recursive = true)
            if (videos.isEmpty()) {
                null
            } else {
                buildSeries(folder.name, folder, videos, watched, localProgress, remoteProgress)
            }
        }

        return rootSeries + childSeries
    }

    private fun videosIn(folder: Path, recursive: Boolean): List<Path> {
        val depth = if (recursive) Int.MAX_VALUE else 1
        return runCatching {
            Files.walk(folder, depth).use { stream ->
                stream
                    .filter { it.isRegularFile() && it.extension.lowercase() in VIDEO_EXTENSIONS }
                    .toList()
            }
        }.getOrDefault(emptyList())
    }

    private fun buildSeries(
        title: String,
        folder: Path,
        videos: List<Path>,
        watched: Set<String>,
        localProgress: Map<String, EpisodeProgress>,
        remoteProgress: Map<String, RemoteProgress>,
    ): Series {
        val episodes = videos
            .mapNotNull { path ->
                val name = path.nameWithoutExtension
                if (name.isBlank()) return@mapNotNull null
                val number = episodeNumber(name)
                val key = path.toAbsolutePath().normalize().toString()
                val local = localProgress[key]
                val remote = if (local == null) remoteProgress[syncKey(title, number)] else null
                Episode(
                    path = path,
                    title = name,
                    number = number,
                    watched = key in watched || local?.watched == true || remote?.watched == true,
                    positionMs = local?.positionMs ?: remote?.positionMs ?: 0L,
                    durationMs = local?.durationMs ?: remote?.durationMs ?: 0L,
                    lastPlayedAt = local?.updatedAt ?: remote?.updatedAt ?: 0L,
                )
            }
            .sortedWith(compareBy({ it.number ?: Int.MAX_VALUE }, { it.title.lowercase() }))

        return Series(
            id = folder.toAbsolutePath().normalize().toString(),
            title = title,
            folder = folder.toAbsolutePath().normalize(),
            episodes = episodes,
        )
    }
}

private val EPISODE_PATTERNS = listOf(
    Regex("""(?i)(?:e|ep|episode)[\s._-]*(\d{1,4})"""),
    Regex("""[\s._-](\d{1,4})(?:[\s._-]|$)"""),
    Regex("""^(\d{1,4})"""),
)

internal fun episodeNumber(name: String): Int? = EPISODE_PATTERNS.firstNotNullOfOrNull { pattern ->
    pattern.find(name)?.groupValues?.getOrNull(1)?.toIntOrNull()
}
