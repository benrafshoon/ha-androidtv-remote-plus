package io.github.benrafshoon.androidtvremoteplus

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import kotlin.math.abs

object WatchNextResolver {
    val WATCH_NEXT_URI: Uri by lazy { Uri.parse("content://android.media.tv/watch_next_program") }
    val PREVIEW_URI: Uri by lazy { Uri.parse("content://android.media.tv/preview_program") }

    data class Row(
        val title: String?,
        val episodeTitle: String?,
        val season: String?,
        val episode: String?,
        val posterUri: String?,
        val durationMs: Long,
        val lastEngagementMs: Long,
        val intentUri: String?,
        val isWatchNext: Boolean = true
    )

    fun queryForPackage(contentResolver: ContentResolver, packageName: String): List<Row> {
        if (packageName.isEmpty()) return emptyList()
        val watchNext = queryUri(contentResolver, WATCH_NEXT_URI, packageName, isWatchNext = true)
        return watchNext.ifEmpty { queryUri(contentResolver, PREVIEW_URI, packageName, isWatchNext = false) }
    }

    private fun queryUri(
        contentResolver: ContentResolver,
        uri: Uri,
        packageName: String,
        isWatchNext: Boolean
    ): List<Row> {
        val projection = arrayOf(
            "package_name",
            "title",
            "episode_title",
            "season_display_number",
            "episode_display_number",
            "poster_art_uri",
            "duration_millis",
            "last_engagement_time_utc_millis",
            "intent_uri"
        )
        return try {
            contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                val iPkg = cursor.getColumnIndex("package_name")
                val iTitle = cursor.getColumnIndex("title")
                val iEpTitle = cursor.getColumnIndex("episode_title")
                val iSeason = cursor.getColumnIndex("season_display_number")
                val iEp = cursor.getColumnIndex("episode_display_number")
                val iPoster = cursor.getColumnIndex("poster_art_uri")
                val iDur = cursor.getColumnIndex("duration_millis")
                val iEng = cursor.getColumnIndex("last_engagement_time_utc_millis")
                val iIntent = cursor.getColumnIndex("intent_uri")

                val rows = mutableListOf<Row>()
                while (cursor.moveToNext()) {
                    val pkg = cursor.str(iPkg) ?: continue
                    if (pkg != packageName) continue
                    rows += Row(
                        title = cursor.str(iTitle),
                        episodeTitle = cursor.str(iEpTitle),
                        season = cursor.str(iSeason),
                        episode = cursor.str(iEp),
                        posterUri = cursor.str(iPoster),
                        durationMs = if (iDur >= 0 && !cursor.isNull(iDur)) cursor.getLong(iDur) else 0L,
                        lastEngagementMs = if (iEng >= 0 && !cursor.isNull(iEng)) cursor.getLong(iEng) else 0L,
                        intentUri = cursor.str(iIntent),
                        isWatchNext = isWatchNext
                    )
                }
                rows.sortedByDescending { it.lastEngagementMs }
            }.orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Matches the active MediaSession against Watch Next rows for the same package.
     * Prefers an exact normalized title/episode match; falls back to a +/-3% duration match
     * so stale Watch Next rows are never misattributed to a newly started show.
     */
    fun matchRow(rows: List<Row>, sessionTitle: String?, durationMs: Long?): Row? {
        if (rows.isEmpty()) return null

        val normalizedTitle = sessionTitle?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (normalizedTitle != null) {
            rows.firstOrNull { row ->
                row.episodeTitle?.trim()?.lowercase() == normalizedTitle ||
                    row.title?.trim()?.lowercase() == normalizedTitle
            }?.let { return it }
        }

        if (durationMs != null && durationMs > 0L) {
            val tolerance = durationMs * 0.03
            rows.firstOrNull { row ->
                row.isWatchNext && row.durationMs > 0L && abs(row.durationMs - durationMs) <= tolerance
            }?.let { return it }
        }

        return null
    }

    private fun Cursor.str(index: Int): String? =
        if (index >= 0 && !isNull(index)) getString(index)?.takeIf { it.isNotBlank() } else null
}
