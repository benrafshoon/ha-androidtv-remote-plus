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
        assertEquals("Peacock TV", json.getJSONObject("app").getString("name"))
        assertEquals("Fez Dates Donna", json.getJSONObject("now_playing").getString("title"))
        assertEquals("abcdef0123456789", json.getJSONObject("now_playing").getString("art_hash"))
        assertEquals(0.25, json.getJSONObject("volume").getDouble("level"), 0.001)
    }
}
