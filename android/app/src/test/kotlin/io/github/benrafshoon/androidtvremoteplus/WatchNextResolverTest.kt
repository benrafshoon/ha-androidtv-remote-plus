package io.github.benrafshoon.androidtvremoteplus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WatchNextResolverTest {
    private val rows = listOf(
        WatchNextResolver.Row(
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

    @Test
    fun doesNotDurationMatchPreviewRecommendationRows() {
        val previewRows = listOf(
            WatchNextResolver.Row(
                title = "ARIA VEGA, Beéle - COMPA COLETO",
                episodeTitle = null,
                season = null,
                episode = null,
                posterUri = "https://example.com/aria.jpg",
                durationMs = 240_000L,
                lastEngagementMs = 0L,
                intentUri = "intent://youtube/1",
                isWatchNext = false
            )
        )
        assertNull(WatchNextResolver.matchRow(previewRows, null, 242_000L))
        assertNull(WatchNextResolver.matchRow(previewRows, "Monty Python Philosophy Football", 242_000L))
        assertEquals(
            "ARIA VEGA, Beéle - COMPA COLETO",
            WatchNextResolver.matchRow(previewRows, "aria vega, beéle - compa coleto", 242_000L)?.title
        )
    }
}
