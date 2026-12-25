"""Pass-through RemoteEntity with friendly activities and Screensaver support."""

from __future__ import annotations

import asyncio
from collections.abc import Callable, Iterable
from typing import Any

from homeassistant.components.remote import RemoteEntity, RemoteEntityFeature
from homeassistant.core import Event, HomeAssistant, callback
from homeassistant.helpers.entity_platform import AddEntitiesCallback

from . import AndroidTVRemotePlusConfigEntry
from .client import BridgeClient
from .const import ACTIVITY_HOME, ACTIVITY_SCREENSAVER, LAUNCHER_PACKAGES
from .entity import BridgeEntityMixin

WAKE_CONNECT_TIMEOUT = 10.0
WAKE_SCREENSAVER_SETTLE_SECONDS = 0.75
SCREENSAVER_VERIFY_TIMEOUT = 6.0


async def async_setup_entry(
    hass: HomeAssistant,
    entry: AndroidTVRemotePlusConfigEntry,
    async_add_entities: AddEntitiesCallback,
) -> None:
    """Set up the Android TV Remote Plus remote entity."""
    async_add_entities([AndroidTVRemotePlusRemote(entry.runtime_data, entry)])


class AndroidTVRemotePlusRemote(BridgeEntityMixin, RemoteEntity):
    """Remote passing commands to androidtv_remote with friendly activities and Screensaver."""

    _attr_name = None
    _attr_supported_features = RemoteEntityFeature.ACTIVITY

    def __init__(
        self, client: BridgeClient, entry: AndroidTVRemotePlusConfigEntry
    ) -> None:
        super().__init__(client, entry, "remote")
        self._state_changed_event = asyncio.Event()

    def _notify_state_changed(self) -> None:
        self._state_changed_event.set()
        self._state_changed_event = asyncio.Event()

    @callback
    def _handle_state_update(self) -> None:
        self._notify_state_changed()
        super()._handle_state_update()

    @callback
    def _handle_remote_state_change(self, event: Event) -> None:
        self._notify_state_changed()
        super()._handle_remote_state_change(event)

    async def _async_wait_for(
        self, predicate: Callable[[], bool], timeout: float
    ) -> bool:
        """Wait event-driven until predicate() returns True or timeout expires."""
        if predicate():
            return True
        loop = asyncio.get_running_loop()
        deadline = loop.time() + timeout
        while not predicate():
            remaining = deadline - loop.time()
            if remaining <= 0:
                return predicate()
            event = self._state_changed_event
            try:
                await asyncio.wait_for(event.wait(), timeout=remaining)
            except TimeoutError:
                return predicate()
        return True

    async def _async_wake_tv(self) -> bool:
        """Wake TV if off and await power-on. Returns True if woken."""
        if not self._is_paired_power_off():
            return False
        await self._async_call_power("turn_on")
        await self._async_wait_for(self._is_paired_power_on, WAKE_CONNECT_TIMEOUT)
        return True

    async def _async_wake_and_wait_for_bridge(
        self, settle_seconds: float = 0.0
    ) -> bool:
        """Wake TV if off and await bridge reconnect. Returns True if woken."""
        woke = await self._async_wake_tv()
        if not self._client.connected:
            self._client.trigger_reconnect()
            try:
                await asyncio.wait_for(
                    self._client.connected_event.wait(), timeout=WAKE_CONNECT_TIMEOUT
                )
            except TimeoutError:
                pass
        if woke and self._client.connected and settle_seconds > 0:
            await asyncio.sleep(settle_seconds)
        return woke

    @property
    def is_on(self) -> bool:
        return self._is_paired_power_on()

    @property
    def activity_list(self) -> list[str]:
        apps = [
            app["name"]
            for app in self._client.apps
            if app.get("name") and app["name"] not in (ACTIVITY_HOME, ACTIVITY_SCREENSAVER)
        ]
        return [ACTIVITY_HOME, ACTIVITY_SCREENSAVER, *apps]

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
        if activity == ACTIVITY_SCREENSAVER:
            woke = await self._async_wake_and_wait_for_bridge(
                settle_seconds=WAKE_SCREENSAVER_SETTLE_SECONDS
            )
            if not woke and self._is_screensaver_active:
                return
            await self._client.async_send_command({"action": "start_screensaver"})
            await self._async_wait_for(
                lambda: self._is_screensaver_active or self._is_paired_power_off(),
                SCREENSAVER_VERIFY_TIMEOUT,
            )
            if (
                not self._is_screensaver_active
                and self._client.connected
                and self._is_paired_power_on()
                and self._native_activity_package in (None, *LAUNCHER_PACKAGES)
            ):
                await self._client.async_send_command({"action": "start_screensaver"})
            return
        if activity == ACTIVITY_HOME:
            await self._async_wake_tv()
            await self._async_send_remote_command(["HOME"])
            return
        await self._async_wake_and_wait_for_bridge()
        await self._async_launch_package(self._resolve_name_to_package(activity))

    async def async_turn_off(self, **kwargs: Any) -> None:
        await self._async_call_power("turn_off")

    async def async_send_command(
        self, command: Iterable[str], **kwargs: Any
    ) -> None:
        await self._async_send_remote_command(list(command), **kwargs)
