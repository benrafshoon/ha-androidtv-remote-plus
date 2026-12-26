package io.github.benrafshoon.androidtvremoteplus

import org.json.JSONArray
import org.json.JSONObject

enum class PlaybackStatus(val wireName: String) {
    IDLE("idle"),
    PLAYING("playing"),
    PAUSED("paused")
}

data class NowPlaying(
    val title: String? = null,
    val artist: String? = null,
    val seriesTitle: String? = null,
    val season: String? = null,
    val episode: String? = null,
    val durationMs: Long? = null,
    val positionMs: Long? = null,
    val positionUpdatedAt: String? = null,
    val playbackSpeed: Float = 1.0f,
    val supportedActions: Long = 0L,
    val artHash: String? = null
)

data class VolumeState(
    val level: Float = 0f,
    val muted: Boolean = false
)

data class AppEntry(
    val packageName: String,
    val name: String
)

data class UpNextItem(
    val title: String?,
    val episodeTitle: String?,
    val season: String?,
    val episode: String?,
    val intentUri: String?
)

data class BridgeSnapshot(
    val state: PlaybackStatus = PlaybackStatus.IDLE,
    val appId: String? = null,
    val appName: String? = null,
    val dreaming: Boolean = false,
    val nowPlaying: NowPlaying = NowPlaying(),
    val volume: VolumeState = VolumeState(),
    val upNext: List<UpNextItem> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("state", state.wireName)
        put("dreaming", dreaming)
        put("app", JSONObject().apply {
            put("package", appId ?: JSONObject.NULL)
            put("name", appName ?: JSONObject.NULL)
        })
        put("now_playing", JSONObject().apply {
            put("title", nowPlaying.title ?: JSONObject.NULL)
            put("artist", nowPlaying.artist ?: JSONObject.NULL)
            put("series_title", nowPlaying.seriesTitle ?: JSONObject.NULL)
            put("season", nowPlaying.season ?: JSONObject.NULL)
            put("episode", nowPlaying.episode ?: JSONObject.NULL)
            put("duration_ms", nowPlaying.durationMs ?: JSONObject.NULL)
            put("position_ms", nowPlaying.positionMs ?: JSONObject.NULL)
            put("position_updated_at", nowPlaying.positionUpdatedAt ?: JSONObject.NULL)
            put("playback_speed", nowPlaying.playbackSpeed.toDouble())
            put("supported_actions", nowPlaying.supportedActions)
            put("art_hash", nowPlaying.artHash ?: JSONObject.NULL)
        })
        put("volume", JSONObject().apply {
            put("level", volume.level.toDouble())
            put("muted", volume.muted)
        })
        put("up_next", JSONArray().apply {
            for (item in upNext) {
                put(JSONObject().apply {
                    put("title", item.title ?: JSONObject.NULL)
                    put("episode_title", item.episodeTitle ?: JSONObject.NULL)
                    put("season", item.season ?: JSONObject.NULL)
                    put("episode", item.episode ?: JSONObject.NULL)
                    put("intent_uri", item.intentUri ?: JSONObject.NULL)
                })
            }
        })
    }
}

data class SessionCandidate(
    val id: Any,
    val playbackState: Int?,
    val lastUpdateTime: Long
)

object PlaybackMath {
    private const val STATE_PAUSED = 2
    private const val STATE_PLAYING = 3

    private fun isTransitioningPlaybackState(androidState: Int?): Boolean = when (androidState) {
        4, 5, 6, 8, 9, 10, 11 -> true // FF, RW, BUFFERING, CONNECTING, SKIPPING_*
        else -> false
    }

    /**
     * Maps Android PlaybackState integer constants to simplified statuses.
     * Transient buffering (state=6) returns null so the caller retains the previous status.
     */
    fun mapPlaybackState(androidState: Int): PlaybackStatus? = when (androidState) {
        0, 1, 7 -> PlaybackStatus.IDLE // STATE_NONE, STATE_STOPPED, STATE_ERROR
        STATE_PLAYING -> PlaybackStatus.PLAYING
        STATE_PAUSED -> PlaybackStatus.PAUSED
        else -> null
    }

    /**
     * Selects the best MediaSession index without falling back to stale paused background apps
     * when the current session (e.g., Google Cast) transiently buffers or pauses during track switches.
     */
    fun selectActiveSessionIndex(
        candidates: List<SessionCandidate>,
        currentId: Any?
    ): Int {
        if (candidates.isEmpty()) return -1

        val byRecency = compareBy<Int> { candidates[it].lastUpdateTime }
            .thenBy { if (candidates[it].id == currentId) 1 else 0 }
            .thenBy { -it }
        fun bestMatching(predicate: (Int?) -> Boolean): Int? =
            candidates.indices.filter { predicate(candidates[it].playbackState) }.maxWithOrNull(byRecency)

        bestMatching { it == STATE_PLAYING }?.let { return it }
        bestMatching(::isTransitioningPlaybackState)?.let { return it }

        val bestPausedIndex = bestMatching { it == STATE_PAUSED }
        val currentIndex = currentId?.let { id -> candidates.indexOfFirst { it.id == id } } ?: -1
        if (currentIndex >= 0) {
            val current = candidates[currentIndex]
            if (bestPausedIndex != null &&
                current.lastUpdateTime > 0L &&
                candidates[bestPausedIndex].lastUpdateTime > current.lastUpdateTime
            ) {
                return bestPausedIndex
            }
            return currentIndex
        }

        return bestPausedIndex ?: 0
    }
}
