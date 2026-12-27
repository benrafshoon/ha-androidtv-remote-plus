"""Lightweight Home Assistant & aiohttp stubs for offline unit testing."""

from __future__ import annotations

from datetime import datetime, timezone
from enum import IntFlag, StrEnum
import sys
import types
from typing import Any


def install_stubs() -> None:
    if "aiohttp" not in sys.modules:
        aiohttp_mod = types.ModuleType("aiohttp")

        class ClientTimeout:
            def __init__(self, total: float | None = None) -> None:
                self.total = total

        class Fingerprint:
            def __init__(self, digest: bytes) -> None:
                self.digest = digest

        class WSMsgType(IntFlag):
            TEXT = 1
            CLOSE = 8
            ERROR = 258

        aiohttp_mod.ClientTimeout = ClientTimeout
        aiohttp_mod.Fingerprint = Fingerprint
        aiohttp_mod.WSMsgType = WSMsgType
        aiohttp_mod.ClientSession = object
        aiohttp_mod.ClientWebSocketResponse = object
        sys.modules["aiohttp"] = aiohttp_mod

    if "voluptuous" not in sys.modules:
        vol_mod = types.ModuleType("voluptuous")

        class _Marker:
            def __init__(
                self,
                schema: Any,
                default: Any = None,
                description: dict[str, Any] | None = None,
            ) -> None:
                self.schema = schema
                self.default = default
                self.description = description

        class Required(_Marker):
            pass

        class Optional(_Marker):
            pass

        class Schema:
            def __init__(self, schema: dict[Any, Any]) -> None:
                self.schema = schema

        vol_mod.Required = Required
        vol_mod.Optional = Optional
        vol_mod.Schema = Schema
        sys.modules["voluptuous"] = vol_mod

    if "homeassistant" in sys.modules:
        return

    def _pkg(name: str) -> types.ModuleType:
        mod = types.ModuleType(name)
        mod.__path__ = []
        sys.modules[name] = mod
        return mod

    _pkg("homeassistant")
    _pkg("homeassistant.components")
    _pkg("homeassistant.helpers")
    _pkg("homeassistant.util")

    const_mod = types.ModuleType("homeassistant.const")
    const_mod.STATE_OFF = "off"
    const_mod.STATE_ON = "on"
    const_mod.STATE_UNAVAILABLE = "unavailable"
    const_mod.STATE_UNKNOWN = "unknown"
    sys.modules["homeassistant.const"] = const_mod

    core_mod = types.ModuleType("homeassistant.core")
    core_mod.HomeAssistant = object
    core_mod.Event = object
    core_mod.callback = lambda fn: fn
    sys.modules["homeassistant.core"] = core_mod

    ce_mod = types.ModuleType("homeassistant.config_entries")
    ce_mod.ConfigEntry = type("ConfigEntry", (), {"__class_getitem__": classmethod(lambda cls, _item: cls)})
    ce_mod.ConfigFlowResult = dict[str, Any]

    class _BaseFlow:
        def async_show_form(self, **kwargs: Any) -> dict[str, Any]:
            return {"type": "form", **kwargs}

        def async_create_entry(self, **kwargs: Any) -> dict[str, Any]:
            return {"type": "create_entry", **kwargs}

    class ConfigFlow(_BaseFlow):
        def __init_subclass__(cls, domain: str | None = None, **kwargs: Any) -> None:
            super().__init_subclass__(**kwargs)
            cls.domain = domain

    class OptionsFlow(_BaseFlow):
        config_entry: Any = None

    ce_mod.ConfigFlow = ConfigFlow
    ce_mod.OptionsFlow = OptionsFlow
    sys.modules["homeassistant.config_entries"] = ce_mod

    sel_mod = types.ModuleType("homeassistant.helpers.selector")

    class SelectSelectorMode(StrEnum):
        LIST = "list"
        DROPDOWN = "dropdown"

    class _Selector:
        def __init__(self, config: Any = None) -> None:
            self.config = config

    sel_mod.EntitySelector = _Selector
    sel_mod.EntitySelectorConfig = dict
    sel_mod.SelectSelector = _Selector
    sel_mod.SelectSelectorConfig = dict
    sel_mod.SelectSelectorMode = SelectSelectorMode
    sys.modules["homeassistant.helpers.selector"] = sel_mod
    sys.modules["homeassistant.helpers"].selector = sel_mod

    aio_helper = types.ModuleType("homeassistant.helpers.aiohttp_client")
    aio_helper.async_get_clientsession = lambda hass: None
    sys.modules["homeassistant.helpers.aiohttp_client"] = aio_helper

    dev_reg = types.ModuleType("homeassistant.helpers.device_registry")
    dev_reg.DeviceInfo = dict
    sys.modules["homeassistant.helpers.device_registry"] = dev_reg

    ent_plat = types.ModuleType("homeassistant.helpers.entity_platform")
    ent_plat.AddEntitiesCallback = Any
    ent_plat.async_get_current_platform = lambda: types.SimpleNamespace(
        async_register_entity_service=lambda *args, **kwargs: None
    )
    sys.modules["homeassistant.helpers.entity_platform"] = ent_plat
    sys.modules["homeassistant.helpers"].entity_platform = ent_plat

    ev_mod = types.ModuleType("homeassistant.helpers.event")
    ev_mod.async_track_state_change_event = lambda hass, entities, cb: (lambda: None)
    sys.modules["homeassistant.helpers.event"] = ev_mod

    ir_mod = types.ModuleType("homeassistant.helpers.issue_registry")

    class IssueSeverity(StrEnum):
        WARNING = "warning"
        ERROR = "error"

    ir_mod.IssueSeverity = IssueSeverity
    ir_mod.async_create_issue = lambda *args, **kwargs: None
    ir_mod.async_delete_issue = lambda *args, **kwargs: None
    sys.modules["homeassistant.helpers.issue_registry"] = ir_mod
    sys.modules["homeassistant.helpers"].issue_registry = ir_mod

    dt_mod = types.ModuleType("homeassistant.util.dt")

    def parse_datetime(val: str) -> datetime | None:
        if not val:
            return None
        return datetime.fromisoformat(val.replace("Z", "+00:00")).astimezone(timezone.utc)

    dt_mod.parse_datetime = parse_datetime
    sys.modules["homeassistant.util.dt"] = dt_mod
    sys.modules["homeassistant.util"].dt = dt_mod

    mp_mod = types.ModuleType("homeassistant.components.media_player")

    class MediaPlayerDeviceClass(StrEnum):
        TV = "tv"

    class MediaPlayerState(StrEnum):
        OFF = "off"
        IDLE = "idle"
        PLAYING = "playing"
        PAUSED = "paused"

    class MediaType(StrEnum):
        VIDEO = "video"

    class MediaPlayerEntityFeature(IntFlag):
        PAUSE = 1
        SEEK = 2
        VOLUME_SET = 4
        VOLUME_MUTE = 8
        PREVIOUS_TRACK = 16
        NEXT_TRACK = 32
        TURN_ON = 128
        TURN_OFF = 256
        PLAY_MEDIA = 512
        VOLUME_STEP = 1024
        SELECT_SOURCE = 2048
        STOP = 4096
        PLAY = 16384

    class MediaPlayerEntity:
        hass: Any = None

        def async_on_remove(self, func: Any) -> None:
            pass

        def async_write_ha_state(self) -> None:
            pass

    mp_mod.MediaPlayerDeviceClass = MediaPlayerDeviceClass
    mp_mod.MediaPlayerState = MediaPlayerState
    mp_mod.MediaType = MediaType
    mp_mod.MediaPlayerEntityFeature = MediaPlayerEntityFeature
    mp_mod.MediaPlayerEntity = MediaPlayerEntity
    sys.modules["homeassistant.components.media_player"] = mp_mod

    rem_mod = types.ModuleType("homeassistant.components.remote")

    class RemoteEntityFeature(IntFlag):
        LEARN_COMMAND = 1
        DELETE_COMMAND = 2
        ACTIVITY = 4

    class RemoteEntity:
        hass: Any = None
        entity_id: str | None = None
        _attr_supported_features: RemoteEntityFeature = RemoteEntityFeature(0)

        @property
        def supported_features(self) -> RemoteEntityFeature:
            return self._attr_supported_features

        def async_on_remove(self, func: Any) -> None:
            pass

        def async_write_ha_state(self) -> None:
            pass

    rem_mod.RemoteEntityFeature = RemoteEntityFeature
    rem_mod.RemoteEntity = RemoteEntity
    sys.modules["homeassistant.components.remote"] = rem_mod


install_stubs()
