package app.anikku.desktop.data

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LibraryScannerTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `groups each sub folder into a series and sorts episodes`() {
        val show = Files.createDirectories(root.resolve("Frieren"))
        Files.createFile(show.resolve("Frieren - 03.mkv"))
        Files.createFile(show.resolve("Frieren - 01.mkv"))
        Files.createFile(show.resolve("Frieren - 02.mkv"))
        Files.writeString(show.resolve("notes.txt"), "not an episode")

        val series = LibraryScanner.scan(listOf(root), emptySet())

        assertEquals(1, series.size)
        assertEquals("Frieren", series.single().title)
        assertEquals(
            listOf("Frieren - 01", "Frieren - 02", "Frieren - 03"),
            series.single().episodes.map { it.title },
        )
    }

    @Test
    fun `videos at the library root become a series named after the folder`() {
        Files.createFile(root.resolve("Movie.mp4"))

        val series = LibraryScanner.scan(listOf(root), emptySet())

        assertEquals(listOf(root.fileName.toString()), series.map { it.title })
        assertEquals(1, series.single().episodes.size)
    }

    @Test
    fun `watched episodes are restored from settings keys`() {
        val show = Files.createDirectories(root.resolve("Dandadan"))
        val first = Files.createFile(show.resolve("Dandadan - 01.mkv"))
        val second = Files.createFile(show.resolve("Dandadan - 02.mkv"))

        val series = LibraryScanner.scan(listOf(root), setOf(first.toString())).single()

        assertTrue(series.episodes.first { it.path == first }.watched)
        assertEquals("Dandadan - 02", series.nextEpisode?.title)
        assertEquals(0.5f, series.progress)
        assertEquals(second, series.episodes.last().path)
    }

    @Test
    fun `episode numbers are parsed from common naming styles`() {
        assertEquals(12, episodeNumber("Show E12"))
        assertEquals(7, episodeNumber("Show - 07 [1080p]"))
        assertEquals(3, episodeNumber("03 - Title"))
        assertEquals(null, episodeNumber("Special"))
    }
}
