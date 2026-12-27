"""Pass-through RemoteEntity with friendly activities and Screensaver support."""

from __future__ import annotations

from collections.abc import Iterable
from typing import Any

from homeassistant.components.remote import RemoteEntity, RemoteEntityFeature
from homeassistant.core import HomeAssistant
from homeassistant.helpers.entity_platform import AddEntitiesCallback

from . import AndroidTVRemotePlusConfigEntry
from .const import ACTIVITY_SCREENSAVER
from .entity import BridgeCoordinator, BridgeEntityMixin


async def async_setup_entry(
    hass: HomeAssistant,
    entry: AndroidTVRemotePlusConfigEntry,
    async_add_entities: AddEntitiesCallback,
) -> None:
    """Set up the Android TV Remote Plus remote entity."""
    async_add_entities([AndroidTVRemotePlusRemote(entry.runtime_data)])


class AndroidTVRemotePlusRemote(BridgeEntityMixin, RemoteEntity):
    """Remote passing commands to androidtv_remote with friendly activities and Screensaver."""

    _attr_name = None
    _attr_supported_features = RemoteEntityFeature.ACTIVITY

    def __init__(self, coordinator: BridgeCoordinator) -> None:
        super().__init__(coordinator, "remote")

    @property
    def is_on(self) -> bool:
        return self._coordinator.is_paired_power_on

    @property
    def activity_list(self) -> list[str]:
        return self._activity_list

    @property
    def current_activity(self) -> str | None:
        if not self.is_on:
            return None
        if self._is_screensaver_active:
            return ACTIVITY_SCREENSAVER
        resolved = self._resolve_package_to_name(self._native_activity_package)
        if resolved is not None:
            return resolved
        app = self._client.state.get("app") or {}
        return app.get("name")

    async def async_turn_on(
        self, activity: str | None = None, **kwargs: Any
    ) -> None:
        if not activity:
            await self._async_call_power("turn_on")
            return
        await self._async_select_activity(activity)

    async def async_turn_off(self, **kwargs: Any) -> None:
        await self._async_call_power("turn_off")

    async def async_send_command(
        self, command: Iterable[str], **kwargs: Any
    ) -> None:
        await self._async_send_remote_command(list(command), **kwargs)
