package io.github.benrafshoon.androidtvremoteplus

import org.json.JSONObject
import kotlin.math.abs

enum class PlaybackStatus(val wireName: String) {
    IDLE("idle"),
    PLAYING("playing"),
    PAUSED("paused")
}

data class NowPlaying(
    val title: String? = null,
    val artist: String? = null,
    val seriesTitle: String? = null,
    val durationMs: Long? = null,
    val positionMs: Long? = null,
    val positionUpdatedAt: String? = null,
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

data class BridgeSnapshot(
    val state: PlaybackStatus = PlaybackStatus.IDLE,
    val appId: String? = null,
    val appName: String? = null,
    val dreaming: Boolean = false,
    val hasNotification: Boolean = false,
    val appVisible: Boolean? = null,
    val nowPlaying: NowPlaying = NowPlaying(),
    val volume: VolumeState = VolumeState()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("state", state.wireName)
        put("dreaming", dreaming)
        put("has_notification", hasNotification)
        put("app_visible", appVisible ?: JSONObject.NULL)
        put("app", JSONObject().apply {
            put("package", appId ?: JSONObject.NULL)
            put("name", appName ?: JSONObject.NULL)
        })
        put("now_playing", JSONObject().apply {
            put("title", nowPlaying.title ?: JSONObject.NULL)
            put("artist", nowPlaying.artist ?: JSONObject.NULL)
            put("series_title", nowPlaying.seriesTitle ?: JSONObject.NULL)
            put("duration_ms", nowPlaying.durationMs ?: JSONObject.NULL)
            put("position_ms", nowPlaying.positionMs ?: JSONObject.NULL)
            put("position_updated_at", nowPlaying.positionUpdatedAt ?: JSONObject.NULL)
            put("supported_actions", nowPlaying.supportedActions)
            put("art_hash", nowPlaying.artHash ?: JSONObject.NULL)
        })
        put("volume", JSONObject().apply {
            put("level", volume.level.toDouble())
            put("muted", volume.muted)
        })
    }
}

data class SessionCandidate(
    val id: Any,
    val playbackState: Int?,
    val lastUpdateTime: Long
)

data class UsageActivityEvent(
    val type: Int,
    val packageName: String,
    val className: String? = null
)

data class UsageVisibility(
    val visible: Boolean,
    val pendingStopCheck: Boolean
)

object PlaybackMath {
    private const val STATE_PAUSED = 2
    private const val STATE_PLAYING = 3
    private const val POSITION_DRIFT_THRESHOLD_MS = 2_000L
    private const val EVENT_ACTIVITY_RESUMED = 1
    private const val EVENT_ACTIVITY_PAUSED = 2
    private const val EVENT_ACTIVITY_STOPPED = 23

    private val OPAQUE_PACKAGES = setOf(
        "com.android.tv.settings",
        "com.google.android.apps.tv.dreamx",
        "com.google.android.backdrop"
    )

    private val OPAQUE_CLASSES = setOf(
        "android.service.dreams.DreamActivity",
        "com.google.android.apps.tv.launcherx.home.HomeActivity",
        "com.google.android.tvlauncher.MainActivity"
    )

    fun isTrackedUsageEvent(eventType: Int): Boolean =
        eventType == EVENT_ACTIVITY_RESUMED ||
            eventType == EVENT_ACTIVITY_PAUSED ||
            eventType == EVENT_ACTIVITY_STOPPED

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
     * Treats a paused session with no populated MediaMetadata (such as Apple TV's home screen
     * or a player teardown) as IDLE, treats PLAYING with empty metadata and no supported actions
     * (Media3/ExoPlayer teardown before STATE_STOPPED) as IDLE, and holds IDLE -> PLAYING until
     * media audio is active so ghost STATE_PLAYING sessions without audio cannot enter PLAYING.
     */
    fun normalizeStatus(
        status: PlaybackStatus,
        hasMetadata: Boolean,
        previousStatus: PlaybackStatus,
        hasMediaAudio: Boolean,
        supportedActions: Long
    ): PlaybackStatus = when {
        status == PlaybackStatus.PAUSED && !hasMetadata -> PlaybackStatus.IDLE
        status == PlaybackStatus.PLAYING && !hasMetadata && supportedActions == 0L -> PlaybackStatus.IDLE
        status == PlaybackStatus.PLAYING && previousStatus == PlaybackStatus.IDLE && !hasMediaAudio ->
            PlaybackStatus.IDLE
        else -> status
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

    fun shouldReusePositionAnchor(
        status: PlaybackStatus,
        previousStatus: PlaybackStatus,
        sameTrack: Boolean,
        incomingPositionMs: Long?,
        previousPositionMs: Long?,
        elapsedWallMs: Long?
    ): Boolean {
        if (!sameTrack || status != previousStatus || incomingPositionMs == null || previousPositionMs == null) {
            return false
        }
        return when (status) {
            PlaybackStatus.PAUSED -> incomingPositionMs == previousPositionMs
            PlaybackStatus.PLAYING -> elapsedWallMs != null &&
                elapsedWallMs >= 0L &&
                abs(incomingPositionMs - (previousPositionMs + elapsedWallMs)) <= POSITION_DRIFT_THRESHOLD_MS
            PlaybackStatus.IDLE -> false
        }
    }

    fun shouldDeferZeroActions(
        status: PlaybackStatus,
        sameApp: Boolean,
        incomingActions: Long,
        previousActions: Long
    ): Boolean = status != PlaybackStatus.IDLE && sameApp && incomingActions == 0L && previousActions != 0L

    fun shouldDeferBlankMetadata(
        status: PlaybackStatus,
        sameApp: Boolean,
        incomingTitle: String?,
        incomingArtist: String?,
        incomingSeriesTitle: String?,
        incomingDurationMs: Long?,
        hasIncomingArt: Boolean,
        previous: NowPlaying
    ): Boolean {
        if (status == PlaybackStatus.IDLE || !sameApp) return false
        if (incomingTitle != null || incomingArtist != null || incomingSeriesTitle != null || hasIncomingArt) {
            return false
        }
        return previous.title != null ||
            previous.artist != null ||
            previous.seriesTitle != null ||
            previous.artHash != null ||
            (incomingDurationMs == null && previous.durationMs != null)
    }

    /**
     * Determines whether [targetPackage] is currently visible on screen from chronological
     * UsageEvents (staying visible behind translucent overlays such as Quick Settings, while
     * treating Home, Full Settings, Screensaver, and stopped activities as not visible).
     */
    fun resolveAppVisibility(
        events: List<UsageActivityEvent>,
        targetPackage: String
    ): UsageVisibility {
        if (targetPackage.isEmpty() || events.isEmpty()) {
            return UsageVisibility(visible = false, pendingStopCheck = false)
        }

        var topPackage: String? = null
        var topClass: String? = null
        val visibleTargetClasses = HashSet<String>()

        for (event in events) {
            when (event.type) {
                EVENT_ACTIVITY_RESUMED -> {
                    topPackage = event.packageName
                    topClass = event.className
                    if (event.packageName == targetPackage) {
                        visibleTargetClasses.add(event.className.orEmpty())
                    }
                }
                EVENT_ACTIVITY_PAUSED -> {
                    if (event.packageName == targetPackage) {
                        visibleTargetClasses.add(event.className.orEmpty())
                    }
                }
                EVENT_ACTIVITY_STOPPED -> {
                    if (event.packageName == targetPackage) {
                        visibleTargetClasses.remove(event.className.orEmpty())
                    }
                }
            }
        }

        if (topPackage == targetPackage && visibleTargetClasses.isNotEmpty()) {
            return UsageVisibility(visible = true, pendingStopCheck = false)
        }
        if (topPackage != null && (topPackage in OPAQUE_PACKAGES || topClass in OPAQUE_CLASSES)) {
            return UsageVisibility(visible = false, pendingStopCheck = false)
        }
        return UsageVisibility(
            visible = visibleTargetClasses.isNotEmpty(),
            pendingStopCheck = visibleTargetClasses.isNotEmpty()
        )
    }
}
