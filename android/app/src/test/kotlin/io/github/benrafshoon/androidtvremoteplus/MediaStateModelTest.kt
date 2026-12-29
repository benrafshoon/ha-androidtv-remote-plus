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
                season = "2",
                episode = "17",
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
    fun normalizeStatusHandlesEmptyPausedAndIdleToPlayingAudioGate() {
        assertEquals(
            PlaybackStatus.IDLE,
            PlaybackMath.normalizeStatus(
                PlaybackStatus.PAUSED,
                hasMetadata = false,
                previousStatus = PlaybackStatus.PLAYING,
                hasMediaAudio = false
            )
        )
        assertEquals(
            PlaybackStatus.PAUSED,
            PlaybackMath.normalizeStatus(
                PlaybackStatus.PAUSED,
                hasMetadata = true,
                previousStatus = PlaybackStatus.PLAYING,
                hasMediaAudio = false
            )
        )
        // IDLE -> PLAYING without active media audio stays IDLE (ghost STATE_PLAYING)
        assertEquals(
            PlaybackStatus.IDLE,
            PlaybackMath.normalizeStatus(
                PlaybackStatus.PLAYING,
                hasMetadata = true,
                previousStatus = PlaybackStatus.IDLE,
                hasMediaAudio = false
            )
        )
        // IDLE -> PLAYING with active media audio promotes to PLAYING
        assertEquals(
            PlaybackStatus.PLAYING,
            PlaybackMath.normalizeStatus(
                PlaybackStatus.PLAYING,
                hasMetadata = false,
                previousStatus = PlaybackStatus.IDLE,
                hasMediaAudio = true
            )
        )
        // Already PLAYING or PAUSED -> PLAYING does not drop to IDLE on seek/buffer audio gaps
        assertEquals(
            PlaybackStatus.PLAYING,
            PlaybackMath.normalizeStatus(
                PlaybackStatus.PLAYING,
                hasMetadata = true,
                previousStatus = PlaybackStatus.PLAYING,
                hasMediaAudio = false
            )
        )
        assertEquals(
            PlaybackStatus.PLAYING,
            PlaybackMath.normalizeStatus(
                PlaybackStatus.PLAYING,
                hasMetadata = true,
                previousStatus = PlaybackStatus.PAUSED,
                hasMediaAudio = false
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
