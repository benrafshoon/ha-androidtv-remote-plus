"""Shared entity behavior for Android TV Remote Plus."""

from __future__ import annotations

import asyncio
import logging
from typing import Any

from homeassistant.const import STATE_OFF, STATE_ON, STATE_UNAVAILABLE, STATE_UNKNOWN
from homeassistant.core import Event, callback
from homeassistant.helpers.device_registry import DeviceInfo
from homeassistant.helpers.event import async_track_state_change_event

from . import AndroidTVRemotePlusConfigEntry
from .client import BridgeClient
from .const import (
    ACTIVITY_HOME,
    CONF_REMOTE_ENTITY,
    CONF_REMOTE_MEDIA_PLAYER,
    DEFAULT_SCREENSAVER_PACKAGES,
    DOMAIN,
    LAUNCHER_PACKAGES,
)

_LOGGER = logging.getLogger(__name__)

DISCONNECT_GRACE_SECONDS = 15.0


class BridgeEntityMixin:
    """Common device metadata, push subscriptions, and native androidtv_remote helpers."""

    _attr_has_entity_name = True
    _attr_should_poll = False

    def __init__(
        self,
        client: BridgeClient,
        entry: AndroidTVRemotePlusConfigEntry,
        unique_suffix: str,
    ) -> None:
        self._client = client
        self._entry = entry
        self._disconnect_task: asyncio.Task[None] | None = None
        self._disconnect_grace_expired = False
        self._attr_unique_id = f"{client.device_id}_{unique_suffix}"
        self._attr_device_info = DeviceInfo(
            identifiers={(DOMAIN, client.device_id)},
            name=client.device_name,
        )

    @property
    def _remote_entity(self) -> str:
        return str(self._entry.options[CONF_REMOTE_ENTITY])

    def _native_remote_state(self) -> Any:
        if self.hass is None:
            return None
        return self.hass.states.get(self._remote_entity)

    def _paired_power_state(self) -> str | None:
        st = self._native_remote_state()
        return st.state if st is not None else None

    def _is_paired_power_off(self) -> bool:
        return self._paired_power_state() == STATE_OFF

    def _is_paired_power_on(self) -> bool:
        return self._paired_power_state() == STATE_ON

    @property
    def _native_activity_package(self) -> str | None:
        st = self._native_remote_state()
        if st is None or st.state != STATE_ON:
            return None
        attrs = getattr(st, "attributes", None) or {}
        pkg = attrs.get("current_activity")
        return str(pkg) if isinstance(pkg, str) and pkg else None

    @property
    def _is_screensaver_active(self) -> bool:
        if not self._is_paired_power_on():
            return False
        return bool(self._client.state.get("dreaming")) or (
            self._native_activity_package in DEFAULT_SCREENSAVER_PACKAGES
        )

    def _resolve_package_to_name(self, package_name: str | None) -> str | None:
        if not package_name:
            return None
        for app in self._client.apps:
            if app.get("package") == package_name and app.get("name"):
                return app["name"]
        if package_name in LAUNCHER_PACKAGES:
            return ACTIVITY_HOME
        return package_name

    def _resolve_name_to_package(self, name: str) -> str:
        for app in self._client.apps:
            if app.get("name") == name and app.get("package"):
                return app["package"]
        return name

    @property
    def available(self) -> bool:
        """Stay available during standby and the post-disconnect grace window."""
        if self._client.connected or self._is_paired_power_off():
            return True
        return self._is_paired_power_on() and not self._disconnect_grace_expired

    def _guard_not_self(self, target_entity_id: str) -> bool:
        if not target_entity_id or target_entity_id == getattr(self, "entity_id", None):
            _LOGGER.error(
                "Refusing self-referential service call from %s to %s",
                getattr(self, "entity_id", None),
                target_entity_id,
            )
            return False
        return True

    async def _async_call_power(self, service: str) -> None:
        target = self._remote_entity
        if not self._guard_not_self(target):
            return
        await self.hass.services.async_call(
            "remote", service, {"entity_id": target}, blocking=True
        )

    async def _async_send_remote_command(
        self, command: str | list[str], **kwargs: Any
    ) -> None:
        target = self._remote_entity
        if not self._guard_not_self(target):
            return
        data: dict[str, Any] = {"entity_id": target, "command": command}
        for key in ("num_repeats", "delay_secs", "hold_secs"):
            if key in kwargs and kwargs[key] is not None:
                data[key] = kwargs[key]
        await self.hass.services.async_call(
            "remote", "send_command", data, blocking=True
        )

    async def _async_launch_package(self, package_name: str) -> None:
        """Launch installed apps on-device first when connected; fall back to androidtv_remote."""
        dismiss_after = self._is_screensaver_active
        launched = False
        if self._client.connected:
            launched = await self._client.async_send_command(
                {"action": "launch_app", "package": package_name},
                await_ack=dismiss_after,
            )
        if not launched:
            target = str(self._entry.options[CONF_REMOTE_MEDIA_PLAYER])
            if not self._guard_not_self(target):
                return
            st = self.hass.states.get(target)
            if st is not None and st.state not in (STATE_UNAVAILABLE, STATE_UNKNOWN):
                await self.hass.services.async_call(
                    "media_player",
                    "play_media",
                    {
                        "entity_id": target,
                        "media_content_type": "app",
                        "media_content_id": package_name,
                    },
                    blocking=True,
                )
                launched = True
        if launched and dismiss_after and self._is_screensaver_active:
            await self._async_send_remote_command(["BACK"])

    async def async_added_to_hass(self) -> None:
        self.async_on_remove(self._client.add_listener(self._handle_state_update))
        self.async_on_remove(
            async_track_state_change_event(
                self.hass, [self._remote_entity], self._handle_remote_state_change
            )
        )
        self._sync_disconnect_monitor()

    async def async_will_remove_from_hass(self) -> None:
        self._cancel_disconnect_monitor()

    def _cancel_disconnect_monitor(self) -> None:
        if self._disconnect_task is not None and not self._disconnect_task.done():
            self._disconnect_task.cancel()
        self._disconnect_task = None

    def _on_disconnect_grace_expired(self) -> None:
        """Hook invoked when the disconnect grace window expires while TV is on."""

    def _on_bridge_reconnected(self) -> None:
        """Hook invoked when the bridge reconnects."""

    def _sync_disconnect_monitor(self) -> None:
        if self.hass is None:
            return
        if self._client.connected:
            self._cancel_disconnect_monitor()
            self._disconnect_grace_expired = False
            self._on_bridge_reconnected()
            return
        if self._is_paired_power_on():
            if not self._disconnect_grace_expired and (
                self._disconnect_task is None or self._disconnect_task.done()
            ):
                self._disconnect_task = asyncio.create_task(
                    self._async_disconnect_grace_timeout()
                )
        else:
            self._cancel_disconnect_monitor()
            self._disconnect_grace_expired = False

    async def _async_disconnect_grace_timeout(self) -> None:
        try:
            await asyncio.sleep(DISCONNECT_GRACE_SECONDS)
        except asyncio.CancelledError:
            return
        if self._client.connected or not self._is_paired_power_on() or self.hass is None:
            return
        self._disconnect_grace_expired = True
        self._on_disconnect_grace_expired()
        self.async_write_ha_state()

    @callback
    def _handle_state_update(self) -> None:
        self._sync_disconnect_monitor()
        self.async_write_ha_state()

    @callback
    def _handle_remote_state_change(self, event: Event) -> None:
        self._sync_disconnect_monitor()
        self.async_write_ha_state()
        new_state = event.data.get("new_state") if hasattr(event, "data") else None
        if (
            new_state is not None
            and new_state.state == STATE_ON
            and not self._client.connected
        ):
            self._client.trigger_reconnect()
