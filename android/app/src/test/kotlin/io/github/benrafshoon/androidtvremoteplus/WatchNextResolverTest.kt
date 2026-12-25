package io.github.benrafshoon.androidtvremoteplus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WatchNextResolverTest {
    private val rows = listOf(
        WatchNextResolver.Row(
            packageName = "com.peacocktv.peacockandroid",
            title = "That '70s Show",
            episodeTitle = "Fez Dates Donna",
            season = "2",
            episode = "17",
            posterUri = "https://example.com/70s.jpg",
            durationMs = 1_338_000L,
            lastEngagementMs = 2000L,
            intentUri = "intent://peacock/1"
        ),
        WatchNextResolver.Row(
            packageName = "com.peacocktv.peacockandroid",
            title = "The Office",
            episodeTitle = "Dinner Party",
            season = "4",
            episode = "13",
            posterUri = "https://example.com/office.jpg",
            durationMs = 1_800_000L,
            lastEngagementMs = 1000L,
            intentUri = "intent://peacock/2"
        )
    )

    @Test
    fun matchesEpisodeTitleCaseInsensitively() {
        val match = WatchNextResolver.matchRow(rows, "  dinner party ", 1_800_000L)
        assertEquals("The Office", match?.title)
        assertEquals("https://example.com/office.jpg", match?.posterUri)
    }

    @Test
    fun fallsBackToDurationWithinThreePercent() {
        val match = WatchNextResolver.matchRow(rows, "Unlisted Title", 1_350_000L)
        assertEquals("That '70s Show", match?.title)
    }

    @Test
    fun rejectsStaleRowsWhenNeitherTitleNorDurationMatches() {
        val match = WatchNextResolver.matchRow(rows, "Brand New Movie", 5_400_000L)
        assertNull(match)
    }
}
