package app.anikku.desktop.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AccountProgressTest {
    private fun entry(
        series: String = "Frieren",
        number: Int? = 4,
        position: Long = 1_000L,
        updatedAt: Long = 1L,
    ) = RemoteProgress(
        series = series,
        episodeNumber = number,
        positionMs = position,
        updatedAt = updatedAt,
    )

    @Test
    fun `newer entry wins per episode`() {
        val merged = mergeAccountProgress(
            listOf(entry(position = 1_000L, updatedAt = 1L)),
            listOf(entry(position = 5_000L, updatedAt = 2L)),
        )

        assertEquals(1, merged.size)
        assertEquals(5_000L, merged.single().positionMs)
    }

    @Test
    fun `older entry never rewinds progress`() {
        val merged = mergeAccountProgress(
            listOf(entry(position = 5_000L, updatedAt = 2L)),
            listOf(entry(position = 1_000L, updatedAt = 1L)),
        )

        assertEquals(5_000L, merged.single().positionMs)
    }

    @Test
    fun `series titles are matched case and whitespace insensitively`() {
        val merged = mergeAccountProgress(
            listOf(entry(series = " Frieren ", position = 1_000L, updatedAt = 1L)),
            listOf(entry(series = "frieren", position = 9_000L, updatedAt = 2L)),
        )

        assertEquals(1, merged.size)
        assertEquals(9_000L, merged.single().positionMs)
    }

    @Test
    fun `episodes without a number are kept apart from numbered ones`() {
        val merged = mergeAccountProgress(
            listOf(entry(number = null), entry(number = 1)),
            emptyList(),
        )

        assertEquals(2, merged.size)
    }

    @Test
    fun `blank series are ignored`() {
        val merged = mergeAccountProgress(emptyList(), listOf(entry(series = "")))

        assertEquals(0, merged.size)
    }
}
