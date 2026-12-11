package app.anikku.desktop.data

import app.anikku.desktop.ui.formatTime
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncLibraryTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `android progress is applied to matching series and episode number`() {
        val show = Files.createDirectories(root.resolve("Frieren"))
        Files.createFile(show.resolve("Frieren - 01.mkv"))
        Files.createFile(show.resolve("Frieren - 02.mkv"))

        val remote = mapOf(
            syncKey("Frieren", 2) to RemoteProgress(
                series = "Frieren",
                episodeNumber = 2,
                positionMs = 600_000,
                durationMs = 1_440_000,
            ),
        )

        val series = LibraryScanner.scan(listOf(root), emptySet(), emptyMap(), remote).single()
        val resumed = series.episodes.single { it.number == 2 }

        assertEquals(600_000, resumed.positionMs)
        assertTrue(resumed.resumable)
        assertEquals(resumed, series.nextEpisode)
        assertNull(series.episodes.single { it.number == 1 }.let { it.positionMs.takeIf { p -> p > 0 } })
    }

    @Test
    fun `local progress wins over android progress for the same file`() {
        val show = Files.createDirectories(root.resolve("Dandadan"))
        val file = Files.createFile(show.resolve("Dandadan - 03.mkv"))
        val key = file.toAbsolutePath().normalize().toString()

        val local = mapOf(key to EpisodeProgress(positionMs = 90_000, durationMs = 1_200_000))
        val remote = mapOf(
            syncKey("Dandadan", 3) to RemoteProgress(series = "Dandadan", episodeNumber = 3, positionMs = 10_000, durationMs = 1_200_000),
        )

        val episode = LibraryScanner.scan(listOf(root), emptySet(), local, remote).single().episodes.single()

        assertEquals(90_000, episode.positionMs)
    }

    @Test
    fun `watched android episodes are marked watched here`() {
        val show = Files.createDirectories(root.resolve("Frieren"))
        Files.createFile(show.resolve("Frieren - 01.mkv"))
        val remote = mapOf(
            syncKey("Frieren", 1) to RemoteProgress(series = "Frieren", episodeNumber = 1, watched = true),
        )

        val episodes = LibraryScanner.scan(listOf(root), emptySet(), emptyMap(), remote).single().episodes

        assertTrue(episodes.single().watched)
    }

    @Test
    fun `continue watching lists the most recently played episode of each series`() {
        val frieren = Files.createDirectories(root.resolve("Frieren"))
        val ep1 = Files.createFile(frieren.resolve("Frieren - 01.mkv"))
        val ep2 = Files.createFile(frieren.resolve("Frieren - 02.mkv"))
        val dandadan = Files.createDirectories(root.resolve("Dandadan"))
        val ep5 = Files.createFile(dandadan.resolve("Dandadan - 05.mkv"))

        val local = mapOf(
            ep1.toAbsolutePath().normalize().toString() to
                EpisodeProgress(positionMs = 300_000, durationMs = 1_440_000, updatedAt = 10),
            ep2.toAbsolutePath().normalize().toString() to
                EpisodeProgress(positionMs = 600_000, durationMs = 1_440_000, updatedAt = 20),
            ep5.toAbsolutePath().normalize().toString() to
                EpisodeProgress(positionMs = 60_000, durationMs = 1_440_000, updatedAt = 5),
        )

        val rows = continueWatchingRows(LibraryScanner.scan(listOf(root), emptySet(), local))

        assertEquals(listOf("Frieren", "Dandadan"), rows.map { it.seriesTitle })
        assertEquals("Frieren - 02", rows.first().episodeTitle)
        assertEquals(600_000, rows.first().positionMs)
        assertTrue(rows.none { it.fromPhone })
    }

    @Test
    fun `casts played here stay resumable from the library`() {
        val resume = CastResume(
            cast = CastRequest(
                series = "Frieren",
                episodeNumber = 4,
                episodeTitle = "The Journey",
                url = "http://192.168.1.20:8585/episode-4",
            ),
            positionMs = 640_000,
            durationMs = 1_440_000,
            updatedAt = 30,
        )

        val rows = continueWatchingRows(emptyList(), mapOf(resume.key to resume))

        assertEquals(1, rows.size)
        assertEquals("Frieren", rows.single().seriesTitle)
        assertEquals("The Journey", rows.single().episodeTitle)
        assertEquals(640_000, rows.single().positionMs)
        assertTrue(rows.single().fromPhone)
        assertEquals(resume.key, rows.single().remoteKey)
    }

    @Test
    fun `a cast is left out when the same episode is in the library`() {
        val show = Files.createDirectories(root.resolve("Frieren"))
        val file = Files.createFile(show.resolve("Frieren - 04.mkv"))
        val local = mapOf(
            file.toAbsolutePath().normalize().toString() to
                EpisodeProgress(positionMs = 300_000, durationMs = 1_440_000, updatedAt = 10),
        )
        val resume = CastResume(
            cast = CastRequest(
                series = "Frieren",
                episodeNumber = 4,
                episodeTitle = "The Journey",
                url = "http://192.168.1.20:8585/episode-4",
            ),
            positionMs = 640_000,
            durationMs = 1_440_000,
            updatedAt = 30,
        )

        val rows = continueWatchingRows(
            LibraryScanner.scan(listOf(root), emptySet(), local),
            mapOf(resume.key to resume),
        )

        assertEquals(1, rows.size)
        assertTrue(!rows.single().fromPhone)
        assertEquals(300_000, rows.single().positionMs)
    }

    @Test
    fun `phone progress with a stream address is offered here`() {
        val entry = RemoteProgress(
            series = "Dandadan",
            episodeNumber = 5,
            episodeTitle = "Like, Where Are Your Balls?",
            positionMs = 300_000,
            durationMs = 1_440_000,
            updatedAt = 40,
            url = "http://192.168.1.20:8585/proxy?url=http%3A%2F%2Fcdn%2Fep5.m3u8",
            headers = mapOf("Referer" to "http://source.example"),
        )

        val rows = continueWatchingRows(emptyList(), phone = mapOf(entry.key to entry))

        assertEquals(1, rows.size)
        assertEquals("Dandadan", rows.single().seriesTitle)
        assertTrue(rows.single().fromPhone)
        assertEquals(entry.url, rows.single().phoneUrl)
        assertEquals(entry.key, rows.single().remoteKey)
    }

    @Test
    fun `phone progress without a stream address is not offered`() {
        val entry = RemoteProgress(
            series = "Dandadan",
            episodeNumber = 5,
            positionMs = 300_000,
            durationMs = 1_440_000,
            updatedAt = 40,
        )

        assertTrue(continueWatchingRows(emptyList(), phone = mapOf(entry.key to entry)).isEmpty())
    }

    @Test
    fun `a watched phone episode is not offered`() {
        val entry = RemoteProgress(
            series = "Dandadan",
            episodeNumber = 5,
            positionMs = 300_000,
            durationMs = 1_440_000,
            watched = true,
            updatedAt = 40,
            url = "http://192.168.1.20:8585/file?uri=content%3A%2F%2Fep5",
        )

        assertTrue(continueWatchingRows(emptyList(), phone = mapOf(entry.key to entry)).isEmpty())
    }

    @Test
    fun `a cast watched to the end is no longer offered`() {
        val resume = CastResume(
            cast = CastRequest(series = "Dandadan", episodeNumber = 2, url = "http://phone:8585/ep2"),
            positionMs = 1_400_000,
            durationMs = 1_440_000,
            updatedAt = 30,
        )

        assertTrue(continueWatchingRows(emptyList(), mapOf(resume.key to resume)).isEmpty())
    }

    @Test
    fun `phone entries without a stream address are pruned`() {
        val stale = RemoteProgress(
            series = "Dandadan",
            episodeNumber = 9,
            positionMs = 300_000,
            durationMs = 1_440_000,
            updatedAt = 50,
        )
        val playable = RemoteProgress(
            series = "Dandadan",
            episodeNumber = 10,
            positionMs = 300_000,
            durationMs = 1_440_000,
            updatedAt = 60,
            url = "http://phone:8585/ep10",
        )

        val pruned = pruneUnplayablePhoneProgress(mapOf(stale.key to stale, playable.key to playable), emptySet())

        assertEquals(setOf(playable.key), pruned.keys)
    }

    @Test
    fun `a phone entry without an address is kept when the episode is in the library`() {
        val show = Files.createDirectories(root.resolve("Frieren"))
        Files.createFile(show.resolve("Frieren - 01.mkv"))
        val series = LibraryScanner.scan(listOf(root), emptySet())
        val entry = RemoteProgress(
            series = "Frieren",
            episodeNumber = 1,
            positionMs = 400_000,
            durationMs = 1_440_000,
            updatedAt = 70,
        )

        val pruned = pruneUnplayablePhoneProgress(mapOf(entry.key to entry), localSyncKeys(series))

        assertEquals(1, pruned.size)
    }

    @Test
    fun `positions are formatted as clocks`() {
        assertEquals("0:00", formatTime(0))
        assertEquals("0:07", formatTime(7_000))
        assertEquals("12:34", formatTime(754_000))
        assertEquals("1:00:00", formatTime(3_600_000))
        assertEquals("2:05:09", formatTime(7_509_000))
    }
}
