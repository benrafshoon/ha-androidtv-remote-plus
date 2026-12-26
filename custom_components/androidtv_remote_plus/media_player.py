"""Unified MediaPlayerEntity for Android TV Remote Plus."""

from __future__ import annotations

from datetime import datetime
from typing import Any

from homeassistant.components.media_player import (
    MediaPlayerDeviceClass,
    MediaPlayerEntity,
    MediaPlayerEntityFeature,
    MediaPlayerState,
    MediaType,
)
from homeassistant.core import HomeAssistant
from homeassistant.helpers import entity_platform
from homeassistant.helpers.entity_platform import AddEntitiesCallback
from homeassistant.util import dt as dt_util

from . import AndroidTVRemotePlusConfigEntry
from .const import ACTIVITY_SCREENSAVER, ANDROID_ACTION_SEEK_TO
from .entity import BridgeCoordinator, BridgeEntityMixin

STATE_MAP = {
    "playing": MediaPlayerState.PLAYING,
    "paused": MediaPlayerState.PAUSED,
    "idle": MediaPlayerState.IDLE,
}

BASE_FEATURES = (
    MediaPlayerEntityFeature.PLAY
    | MediaPlayerEntityFeature.PAUSE
    | MediaPlayerEntityFeature.STOP
    | MediaPlayerEntityFeature.NEXT_TRACK
    | MediaPlayerEntityFeature.PREVIOUS_TRACK
    | MediaPlayerEntityFeature.VOLUME_SET
    | MediaPlayerEntityFeature.VOLUME_STEP
    | MediaPlayerEntityFeature.VOLUME_MUTE
    | MediaPlayerEntityFeature.SELECT_SOURCE
    | MediaPlayerEntityFeature.PLAY_MEDIA
    | MediaPlayerEntityFeature.TURN_ON
    | MediaPlayerEntityFeature.TURN_OFF
)


async def async_setup_entry(
    hass: HomeAssistant,
    entry: AndroidTVRemotePlusConfigEntry,
    async_add_entities: AddEntitiesCallback,
) -> None:
    """Set up the Android TV Remote Plus media player entity."""
    async_add_entities([AndroidTVRemotePlusMediaPlayer(entry.runtime_data)])
    platform = entity_platform.async_get_current_platform()
    platform.async_register_entity_service("fast_forward", {}, "async_media_fast_forward")
    platform.async_register_entity_service("rewind", {}, "async_media_rewind")


class AndroidTVRemotePlusMediaPlayer(BridgeEntityMixin, MediaPlayerEntity):
    """Unified media player combining local TV bridge push state with androidtv_remote."""

    _attr_name = None
    _attr_device_class = MediaPlayerDeviceClass.TV
    _attr_media_content_type = MediaType.VIDEO

    def __init__(self, coordinator: BridgeCoordinator) -> None:
        super().__init__(coordinator, "media_player")

    @property
    def _is_stale_background_session(self) -> bool:
        """True when the bridge MediaSession is a background app without a MediaStyle notification."""
        bridge_pkg = (self._client.state.get("app") or {}).get("package")
        native_pkg = self._native_activity_package
        if not bridge_pkg or not native_pkg or bridge_pkg == native_pkg:
            return False
        if (
            self._client.state.get("state") in ("playing", "paused")
            and self._client.state.get("has_notification")
        ):
            return False
        if self._is_screensaver_active:
            return True
        return self._client.state.get("app_visible") is not True

    @property
    def _np(self) -> dict[str, Any]:
        if self._coordinator.is_paired_power_off or self._is_stale_background_session:
            return {}
        return self._client.state.get("now_playing") or {}

    @property
    def _app(self) -> dict[str, Any]:
        if self._is_stale_background_session:
            return {}
        return self._client.state.get("app") or {}

    @property
    def _volume(self) -> dict[str, Any]:
        return self._client.state.get("volume") or {}

    @property
    def state(self) -> MediaPlayerState:
        if self._coordinator.is_paired_power_off:
            return MediaPlayerState.OFF
        if self._is_stale_background_session:
            return MediaPlayerState.IDLE
        return STATE_MAP.get(self._client.state.get("state", ""), MediaPlayerState.IDLE)

    @property
    def supported_features(self) -> MediaPlayerEntityFeature:
        features = BASE_FEATURES
        if int(self._np.get("supported_actions") or 0) & ANDROID_ACTION_SEEK_TO:
            features |= MediaPlayerEntityFeature.SEEK
        return features

    @property
    def app_id(self) -> str | None:
        if self._coordinator.is_paired_power_off:
            return None
        return self._app.get("package") or self._native_activity_package

    @property
    def app_name(self) -> str | None:
        if self._coordinator.is_paired_power_off:
            return None
        if self._is_screensaver_active:
            return ACTIVITY_SCREENSAVER
        return self._app.get("name") or self._resolve_package_to_name(
            self._native_activity_package
        )

    @property
    def source(self) -> str | None:
        return self.app_name

    @property
    def source_list(self) -> list[str]:
        return [app["name"] for app in self._client.apps if app.get("name")]

    @property
    def media_title(self) -> str | None:
        return self._np.get("title")

    @property
    def media_artist(self) -> str | None:
        return self._np.get("artist")

    @property
    def media_series_title(self) -> str | None:
        return self._np.get("series_title")

    @property
    def media_season(self) -> str | None:
        return self._np.get("season")

    @property
    def media_episode(self) -> str | None:
        return self._np.get("episode")

    @property
    def media_duration(self) -> int | None:
        dur_ms = self._np.get("duration_ms")
        return int(dur_ms // 1000) if isinstance(dur_ms, (int, float)) and dur_ms > 0 else None

    @property
    def media_position(self) -> int | None:
        pos_ms = self._np.get("position_ms")
        return int(pos_ms // 1000) if isinstance(pos_ms, (int, float)) and pos_ms >= 0 else None

    @property
    def media_position_updated_at(self) -> datetime | None:
        raw = self._np.get("position_updated_at")
        return dt_util.parse_datetime(raw) if isinstance(raw, str) else None

    @property
    def volume_level(self) -> float | None:
        lvl = self._volume.get("level")
        return float(lvl) if isinstance(lvl, (int, float)) else None

    @property
    def is_volume_muted(self) -> bool | None:
        muted = self._volume.get("muted")
        return bool(muted) if isinstance(muted, bool) else None

    @property
    def media_image_hash(self) -> str | None:
        return self._np.get("art_hash")

    @property
    def extra_state_attributes(self) -> dict[str, Any]:
        if self._coordinator.is_paired_power_off or self._is_stale_background_session:
            return {}
        up_next = self._client.state.get("up_next")
        return {"up_next": up_next} if up_next else {}

    async def async_get_media_image(self) -> tuple[bytes | None, str | None]:
        art_hash = self.media_image_hash
        if not art_hash:
            return None, None
        return await self._client.async_fetch_artwork(art_hash)

    async def async_turn_on(self) -> None:
        await self._async_call_power("turn_on")

    async def async_turn_off(self) -> None:
        await self._async_call_power("turn_off")

    async def async_media_play(self) -> None:
        await self._client.async_send_command({"action": "play"})

    async def async_media_pause(self) -> None:
        await self._client.async_send_command({"action": "pause"})

    async def async_media_play_pause(self) -> None:
        await self._client.async_send_command({"action": "play_pause"})

    async def async_media_stop(self) -> None:
        await self._client.async_send_command({"action": "stop"})

    async def async_media_next_track(self) -> None:
        await self._client.async_send_command({"action": "next"})

    async def async_media_previous_track(self) -> None:
        await self._client.async_send_command({"action": "previous"})

    async def async_media_fast_forward(self) -> None:
        await self._async_send_remote_command("MEDIA_FAST_FORWARD")

    async def async_media_rewind(self) -> None:
        await self._async_send_remote_command("MEDIA_REWIND")

    async def async_media_seek(self, position: float) -> None:
        await self._client.async_send_command(
            {"action": "seek_to", "position_ms": max(0, int(position * 1000))}
        )

    async def async_set_volume_level(self, volume: float) -> None:
        await self._client.async_send_command(
            {"action": "volume_set", "level": max(0.0, min(1.0, float(volume)))}
        )

    async def async_volume_up(self) -> None:
        await self._client.async_send_command({"action": "volume_up"})

    async def async_volume_down(self) -> None:
        await self._client.async_send_command({"action": "volume_down"})

    async def async_mute_volume(self, mute: bool) -> None:
        await self._client.async_send_command({"action": "volume_mute", "muted": mute})

    async def async_select_source(self, source: str) -> None:
        await self._async_launch_package(self._resolve_name_to_package(source))

    async def async_play_media(
        self, media_type: MediaType | str, media_id: str, **kwargs: Any
    ) -> None:
        if media_type == "intent_uri":
            await self._client.async_send_command(
                {"action": "launch_intent_uri", "intent_uri": media_id}
            )
            return
        if media_type == "activity" and "/" in media_id:
            pkg, cls = media_id.split("/", 1)
            if cls.startswith("."):
                cls = f"{pkg}{cls}"
            await self._client.async_send_command(
                {"action": "launch_activity", "package": pkg, "class": cls}
            )
            return
        await self._async_launch_package(media_id)
