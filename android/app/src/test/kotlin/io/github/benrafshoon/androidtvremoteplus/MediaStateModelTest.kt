package io.github.benrafshoon.androidtvremoteplus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaStateModelTest {
    @Test
    fun mapsAndroidPlaybackStatesAndIgnoresBuffering() {
        assertEquals(PlaybackStatus.IDLE, PlaybackMath.mapPlaybackState(0))
        assertEquals(PlaybackStatus.IDLE, PlaybackMath.mapPlaybackState(1))
        assertEquals(PlaybackStatus.PAUSED, PlaybackMath.mapPlaybackState(2))
        assertEquals(PlaybackStatus.PLAYING, PlaybackMath.mapPlaybackState(3))
        assertNull(PlaybackMath.mapPlaybackState(6)) // STATE_BUFFERING
    }

    @Test
    fun serializesBridgeSnapshotJson() {
        val snapshot = BridgeSnapshot(
            state = PlaybackStatus.PLAYING,
            appId = "com.peacocktv.peacockandroid",
            appName = "Peacock TV",
            dreaming = true,
            hasNotification = true,
            appVisible = true,
            nowPlaying = NowPlaying(
                title = "Fez Dates Donna",
                seriesTitle = "That '70s Show",
                durationMs = 1_338_000L,
                positionMs = 700_000L,
                positionUpdatedAt = "2026-12-25T10:00:00Z",
                supportedActions = 895L,
                artHash = "abcdef0123456789"
            ),
            volume = VolumeState(level = 0.25f, muted = false)
        )
        val json = snapshot.toJson()
        assertEquals("playing", json.getString("state"))
        assertEquals(true, json.getBoolean("dreaming"))
        assertEquals(true, json.getBoolean("has_notification"))
        assertEquals(true, json.getBoolean("app_visible"))
        assertEquals("Peacock TV", json.getJSONObject("app").getString("name"))
        assertEquals("Fez Dates Donna", json.getJSONObject("now_playing").getString("title"))
        assertEquals("abcdef0123456789", json.getJSONObject("now_playing").getString("art_hash"))
        assertEquals(0.25, json.getJSONObject("volume").getDouble("level"), 0.001)
    }

    @Test
    fun selectActiveSessionKeepsBufferingSessionOverPausedBackgroundSession() {
        val candidates = listOf(
            SessionCandidate(id = "tubi", playbackState = 2, lastUpdateTime = 1_000L), // PAUSED
            SessionCandidate(id = "cast", playbackState = 6, lastUpdateTime = 2_000L) // BUFFERING
        )
        assertEquals(1, PlaybackMath.selectActiveSessionIndex(candidates, currentId = "cast"))
        assertEquals(1, PlaybackMath.selectActiveSessionIndex(candidates, currentId = "tubi"))
    }

    @Test
    fun selectActiveSessionKeepsCurrentOverStalePausedSessionDuringTransientStates() {
        val pausedCastAfterTubi = listOf(
            SessionCandidate(id = "tubi", playbackState = 2, lastUpdateTime = 1_000L),
            SessionCandidate(id = "cast", playbackState = 2, lastUpdateTime = 2_000L)
        )
        assertEquals(1, PlaybackMath.selectActiveSessionIndex(pausedCastAfterTubi, currentId = "cast"))
        assertEquals(1, PlaybackMath.selectActiveSessionIndex(pausedCastAfterTubi, currentId = null))

        val stoppedCastAfterTubi = listOf(
            SessionCandidate(id = "tubi", playbackState = 2, lastUpdateTime = 1_000L),
            SessionCandidate(id = "cast", playbackState = 1, lastUpdateTime = 2_000L)
        )
        assertEquals(1, PlaybackMath.selectActiveSessionIndex(stoppedCastAfterTubi, currentId = "cast"))

        val nullStateCast = listOf(
            SessionCandidate(id = "tubi", playbackState = 2, lastUpdateTime = 1_000L),
            SessionCandidate(id = "cast", playbackState = null, lastUpdateTime = 0L)
        )
        assertEquals(1, PlaybackMath.selectActiveSessionIndex(nullStateCast, currentId = "cast"))
    }

    @Test
    fun selectActiveSessionSwitchesWhenAnotherSessionPlaysOrUpdatesMoreRecently() {
        val newlyPausedTubi = listOf(
            SessionCandidate(id = "tubi", playbackState = 2, lastUpdateTime = 3_000L),
            SessionCandidate(id = "cast", playbackState = 2, lastUpdateTime = 2_000L)
        )
        assertEquals(0, PlaybackMath.selectActiveSessionIndex(newlyPausedTubi, currentId = "cast"))

        val playingBeatsBuffering = listOf(
            SessionCandidate(id = "cast", playbackState = 6, lastUpdateTime = 2_000L),
            SessionCandidate(id = "tubi", playbackState = 3, lastUpdateTime = 3_000L)
        )
        assertEquals(1, PlaybackMath.selectActiveSessionIndex(playingBeatsBuffering, currentId = "cast"))

        val newerPlayingWins = listOf(
            SessionCandidate(id = "tubi", playbackState = 3, lastUpdateTime = 1_000L),
            SessionCandidate(id = "cast", playbackState = 3, lastUpdateTime = 3_000L)
        )
        assertEquals(1, PlaybackMath.selectActiveSessionIndex(newerPlayingWins, currentId = "tubi"))
    }

    @Test
    fun selectActiveSessionHandlesEmptyAndFallbackCases() {
        assertEquals(-1, PlaybackMath.selectActiveSessionIndex(emptyList(), currentId = "cast"))

        val stoppedOnly = listOf(
            SessionCandidate(id = "peacock", playbackState = 1, lastUpdateTime = 1_000L),
            SessionCandidate(id = "other", playbackState = 0, lastUpdateTime = 2_000L)
        )
        assertEquals(0, PlaybackMath.selectActiveSessionIndex(stoppedOnly, currentId = null))

        val fallbackToPausedWhenCurrentGone = listOf(
            SessionCandidate(id = "peacock", playbackState = 1, lastUpdateTime = 2_000L),
            SessionCandidate(id = "tubi", playbackState = 2, lastUpdateTime = 1_000L)
        )
        assertEquals(1, PlaybackMath.selectActiveSessionIndex(fallbackToPausedWhenCurrentGone, currentId = "cast"))
    }

    @Test
    fun shouldDeferBlankMetadataOnlyForTransientSameAppActiveClears() {
        val prevWithTitle = NowPlaying(title = "Video A", durationMs = 1_121_000L, artHash = "abc123")
        val prevDurationOnly = NowPlaying(durationMs = 1_121_000L)
        val prevEmpty = NowPlaying()

        // Transient null metadata dropping duration/title while playing same app -> defer
        assertEquals(
            true,
            PlaybackMath.shouldDeferBlankMetadata(
                status = PlaybackStatus.PLAYING,
                sameApp = true,
                incomingTitle = null,
                incomingArtist = null,
                incomingSeriesTitle = null,
                incomingDurationMs = null,
                hasIncomingArt = false,
                previous = prevDurationOnly
            )
        )
        assertEquals(
            true,
            PlaybackMath.shouldDeferBlankMetadata(
                status = PlaybackStatus.PLAYING,
                sameApp = true,
                incomingTitle = null,
                incomingArtist = null,
                incomingSeriesTitle = null,
                incomingDurationMs = 500_000L,
                hasIncomingArt = false,
                previous = prevWithTitle
            )
        )

        // Already blank with unchanged duration -> do not defer
        assertEquals(
            false,
            PlaybackMath.shouldDeferBlankMetadata(
                status = PlaybackStatus.PLAYING,
                sameApp = true,
                incomingTitle = null,
                incomingArtist = null,
                incomingSeriesTitle = null,
                incomingDurationMs = 1_121_000L,
                hasIncomingArt = false,
                previous = prevDurationOnly
            )
        )
        // Idle, different app, incoming title, or nothing previously set -> do not defer
        assertEquals(
            false,
            PlaybackMath.shouldDeferBlankMetadata(
                status = PlaybackStatus.IDLE,
                sameApp = true,
                incomingTitle = null,
                incomingArtist = null,
                incomingSeriesTitle = null,
                incomingDurationMs = null,
                hasIncomingArt = false,
                previous = prevWithTitle
            )
        )
        assertEquals(
            false,
            PlaybackMath.shouldDeferBlankMetadata(
                status = PlaybackStatus.PLAYING,
                sameApp = false,
                incomingTitle = null,
                incomingArtist = null,
                incomingSeriesTitle = null,
                incomingDurationMs = null,
                hasIncomingArt = false,
                previous = prevWithTitle
            )
        )
        assertEquals(
            false,
            PlaybackMath.shouldDeferBlankMetadata(
                status = PlaybackStatus.PLAYING,
                sameApp = true,
                incomingTitle = "Video B",
                incomingArtist = null,
                incomingSeriesTitle = null,
                incomingDurationMs = 1_121_000L,
                hasIncomingArt = false,
                previous = prevWithTitle
            )
        )
        assertEquals(
            false,
            PlaybackMath.shouldDeferBlankMetadata(
                status = PlaybackStatus.PLAYING,
                sameApp = true,
                incomingTitle = null,
                incomingArtist = null,
                incomingSeriesTitle = null,
                incomingDurationMs = null,
                hasIncomingArt = false,
                previous = prevEmpty
            )
        )
    }

    @Test
    fun normalizeStatusHandlesEmptyPausedTeardownAndIdleToPlayingAudioGate() {
        assertEquals(
            PlaybackStatus.IDLE,
            PlaybackMath.normalizeStatus(
                PlaybackStatus.PAUSED,
                hasMetadata = false,
                previousStatus = PlaybackStatus.PLAYING,
                hasMediaAudio = false,
                supportedActions = 895L
            )
        )
        assertEquals(
            PlaybackStatus.PAUSED,
            PlaybackMath.normalizeStatus(
                PlaybackStatus.PAUSED,
                hasMetadata = true,
                previousStatus = PlaybackStatus.PLAYING,
                hasMediaAudio = false,
                supportedActions = 895L
            )
        )
        // PLAYING with empty metadata and no supported actions (ExoPlayer/Media3 teardown) -> IDLE
        assertEquals(
            PlaybackStatus.IDLE,
            PlaybackMath.normalizeStatus(
                PlaybackStatus.PLAYING,
                hasMetadata = false,
                previousStatus = PlaybackStatus.PLAYING,
                hasMediaAudio = true,
                supportedActions = 0L
            )
        )
        // PLAYING with metadata still present stays PLAYING even if actions briefly drop to 0
        assertEquals(
            PlaybackStatus.PLAYING,
            PlaybackMath.normalizeStatus(
                PlaybackStatus.PLAYING,
                hasMetadata = true,
                previousStatus = PlaybackStatus.PLAYING,
                hasMediaAudio = true,
                supportedActions = 0L
            )
        )
        // IDLE -> PLAYING without active media audio stays IDLE (ghost STATE_PLAYING)
        assertEquals(
            PlaybackStatus.IDLE,
            PlaybackMath.normalizeStatus(
                PlaybackStatus.PLAYING,
                hasMetadata = true,
                previousStatus = PlaybackStatus.IDLE,
                hasMediaAudio = false,
                supportedActions = 895L
            )
        )
        // IDLE -> PLAYING with active media audio and actions promotes to PLAYING
        assertEquals(
            PlaybackStatus.PLAYING,
            PlaybackMath.normalizeStatus(
                PlaybackStatus.PLAYING,
                hasMetadata = false,
                previousStatus = PlaybackStatus.IDLE,
                hasMediaAudio = true,
                supportedActions = 895L
            )
        )
        // Already PLAYING or PAUSED -> PLAYING does not drop to IDLE on seek/buffer audio gaps
        assertEquals(
            PlaybackStatus.PLAYING,
            PlaybackMath.normalizeStatus(
                PlaybackStatus.PLAYING,
                hasMetadata = true,
                previousStatus = PlaybackStatus.PLAYING,
                hasMediaAudio = false,
                supportedActions = 895L
            )
        )
        assertEquals(
            PlaybackStatus.PLAYING,
            PlaybackMath.normalizeStatus(
                PlaybackStatus.PLAYING,
                hasMetadata = true,
                previousStatus = PlaybackStatus.PAUSED,
                hasMediaAudio = false,
                supportedActions = 895L
            )
        )
    }

    @Test
    fun shouldReusePositionAnchorFiltersSteadyTicksAndPublishesDriftsAndTransitions() {
        // Steady 1x 500ms tick within 2s drift -> reuse anchor
        assertEquals(
            true,
            PlaybackMath.shouldReusePositionAnchor(
                status = PlaybackStatus.PLAYING,
                previousStatus = PlaybackStatus.PLAYING,
                sameTrack = true,
                incomingPositionMs = 10_520L,
                previousPositionMs = 10_000L,
                elapsedWallMs = 500L
            )
        )
        // Real seek/jump (> 2s drift) -> publish new anchor
        assertEquals(
            false,
            PlaybackMath.shouldReusePositionAnchor(
                status = PlaybackStatus.PLAYING,
                previousStatus = PlaybackStatus.PLAYING,
                sameTrack = true,
                incomingPositionMs = 20_500L,
                previousPositionMs = 10_000L,
                elapsedWallMs = 500L
            )
        )
        // Stall (> 2s behind predicted position) -> publish new anchor
        assertEquals(
            false,
            PlaybackMath.shouldReusePositionAnchor(
                status = PlaybackStatus.PLAYING,
                previousStatus = PlaybackStatus.PLAYING,
                sameTrack = true,
                incomingPositionMs = 10_000L,
                previousPositionMs = 10_000L,
                elapsedWallMs = 2_500L
            )
        )
        // Unchanged paused position -> reuse anchor; seek while paused -> publish
        assertEquals(
            true,
            PlaybackMath.shouldReusePositionAnchor(
                status = PlaybackStatus.PAUSED,
                previousStatus = PlaybackStatus.PAUSED,
                sameTrack = true,
                incomingPositionMs = 10_000L,
                previousPositionMs = 10_000L,
                elapsedWallMs = 5_000L
            )
        )
        assertEquals(
            false,
            PlaybackMath.shouldReusePositionAnchor(
                status = PlaybackStatus.PAUSED,
                previousStatus = PlaybackStatus.PAUSED,
                sameTrack = true,
                incomingPositionMs = 15_000L,
                previousPositionMs = 10_000L,
                elapsedWallMs = 5_000L
            )
        )
        // State transition (PAUSED -> PLAYING) or different track -> publish
        assertEquals(
            false,
            PlaybackMath.shouldReusePositionAnchor(
                status = PlaybackStatus.PLAYING,
                previousStatus = PlaybackStatus.PAUSED,
                sameTrack = true,
                incomingPositionMs = 10_000L,
                previousPositionMs = 10_000L,
                elapsedWallMs = 0L
            )
        )
        assertEquals(
            false,
            PlaybackMath.shouldReusePositionAnchor(
                status = PlaybackStatus.PLAYING,
                previousStatus = PlaybackStatus.PLAYING,
                sameTrack = false,
                incomingPositionMs = 500L,
                previousPositionMs = 0L,
                elapsedWallMs = 500L
            )
        )
    }

    @Test
    fun shouldDeferZeroActionsOnlyForSameAppActiveDropToZero() {
        assertEquals(
            true,
            PlaybackMath.shouldDeferZeroActions(
                status = PlaybackStatus.PLAYING,
                sameApp = true,
                incomingActions = 0L,
                previousActions = 895L
            )
        )
        assertEquals(
            true,
            PlaybackMath.shouldDeferZeroActions(
                status = PlaybackStatus.PAUSED,
                sameApp = true,
                incomingActions = 0L,
                previousActions = 895L
            )
        )
        assertEquals(
            false,
            PlaybackMath.shouldDeferZeroActions(
                status = PlaybackStatus.IDLE,
                sameApp = true,
                incomingActions = 0L,
                previousActions = 895L
            )
        )
        assertEquals(
            false,
            PlaybackMath.shouldDeferZeroActions(
                status = PlaybackStatus.PLAYING,
                sameApp = true,
                incomingActions = 1L,
                previousActions = 895L
            )
        )
        assertEquals(
            false,
            PlaybackMath.shouldDeferZeroActions(
                status = PlaybackStatus.PLAYING,
                sameApp = false,
                incomingActions = 0L,
                previousActions = 895L
            )
        )
    }

    @Test
    fun resolveAppVisibilityDistinguishesTranslucentOverlaysFromOpaqueScreens() {
        val quickSettingsOverTubi = listOf(
            UsageActivityEvent(1, "com.tubitv", "com.tubitv.activities.MainActivity"),
            UsageActivityEvent(2, "com.tubitv", "com.tubitv.activities.MainActivity"),
            UsageActivityEvent(1, "com.google.android.apps.tv.launcherx", "com.google.android.apps.tv.launcherx.dashboard.DashboardActivity")
        )
        assertEquals(
            UsageVisibility(visible = true, pendingStopCheck = true),
            PlaybackMath.resolveAppVisibility(quickSettingsOverTubi, "com.tubitv")
        )

        val homeAfterTubi = listOf(
            UsageActivityEvent(1, "com.tubitv", "com.tubitv.activities.MainActivity"),
            UsageActivityEvent(2, "com.tubitv", "com.tubitv.activities.MainActivity"),
            UsageActivityEvent(1, "com.google.android.apps.tv.launcherx", "com.google.android.apps.tv.launcherx.home.HomeActivity")
        )
        assertEquals(
            UsageVisibility(visible = false, pendingStopCheck = false),
            PlaybackMath.resolveAppVisibility(homeAfterTubi, "com.tubitv")
        )

        val fullSettingsOverTubi = listOf(
            UsageActivityEvent(1, "com.tubitv", "com.tubitv.activities.MainActivity"),
            UsageActivityEvent(2, "com.tubitv", "com.tubitv.activities.MainActivity"),
            UsageActivityEvent(1, "com.android.tv.settings", "com.android.tv.settings.MainSettings")
        )
        assertEquals(
            UsageVisibility(visible = false, pendingStopCheck = false),
            PlaybackMath.resolveAppVisibility(fullSettingsOverTubi, "com.tubitv")
        )

        val screensaverOverTubi = listOf(
            UsageActivityEvent(1, "com.tubitv", "com.tubitv.activities.MainActivity"),
            UsageActivityEvent(2, "com.tubitv", "com.tubitv.activities.MainActivity"),
            UsageActivityEvent(1, "com.google.android.apps.tv.dreamx", "android.service.dreams.DreamActivity")
        )
        assertEquals(
            UsageVisibility(visible = false, pendingStopCheck = false),
            PlaybackMath.resolveAppVisibility(screensaverOverTubi, "com.tubitv")
        )

        val peacockStoppedTubi = listOf(
            UsageActivityEvent(1, "com.tubitv", "com.tubitv.activities.MainActivity"),
            UsageActivityEvent(2, "com.tubitv", "com.tubitv.activities.MainActivity"),
            UsageActivityEvent(1, "com.peacocktv.peacockandroid", "com.peacock.peacocktv.GoogleMainActivity"),
            UsageActivityEvent(23, "com.tubitv", "com.tubitv.activities.MainActivity")
        )
        assertEquals(
            UsageVisibility(visible = false, pendingStopCheck = false),
            PlaybackMath.resolveAppVisibility(peacockStoppedTubi, "com.tubitv")
        )

        val multiActivitySameApp = listOf(
            UsageActivityEvent(1, "com.tubitv", "com.tubitv.MainActivity"),
            UsageActivityEvent(2, "com.tubitv", "com.tubitv.MainActivity"),
            UsageActivityEvent(1, "com.tubitv", "com.tubitv.PlayerActivity"),
            UsageActivityEvent(23, "com.tubitv", "com.tubitv.MainActivity")
        )
        assertEquals(
            UsageVisibility(visible = true, pendingStopCheck = false),
            PlaybackMath.resolveAppVisibility(multiActivitySameApp, "com.tubitv")
        )
    }
}
