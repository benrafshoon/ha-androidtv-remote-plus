"""Shared coordinator and entity behavior for Android TV Remote Plus."""

from __future__ import annotations

import asyncio
from collections.abc import Callable, Iterable
import logging
from typing import Any

from homeassistant.const import STATE_OFF, STATE_ON, STATE_UNAVAILABLE, STATE_UNKNOWN
from homeassistant.core import Event, HomeAssistant, callback
from homeassistant.helpers import issue_registry as ir
from homeassistant.helpers.device_registry import DeviceInfo
from homeassistant.helpers.event import async_track_state_change_event

from .client import BridgeClient
from .const import (
    ACTIVITY_HOME,
    ACTIVITY_SCREENSAVER,
    DEFAULT_SCREENSAVER_PACKAGES,
    DOMAIN,
    KNOWN_APP_NAMES,
    LAUNCHER_PACKAGES,
)

_LOGGER = logging.getLogger(__name__)

DISCONNECT_GRACE_SECONDS = 15.0
WAKE_CONNECT_TIMEOUT = 10.0
WAKE_SCREENSAVER_SETTLE_SECONDS = 0.75
SCREENSAVER_VERIFY_TIMEOUT = 6.0


def _normalize_excluded_sources(sources: Iterable[str] | None) -> frozenset[str]:
    return frozenset(
        s.strip().casefold()
        for s in (sources or ())
        if isinstance(s, str) and s.strip()
    )


class BridgeCoordinator:
    """Entry-scoped coordinator for bridge state, native remote tracking, and disconnect grace."""

    def __init__(
        self,
        hass: HomeAssistant,
        client: BridgeClient,
        remote_entity: str,
        excluded_sources: Iterable[str] | None = None,
    ) -> None:
        self.hass = hass
        self.client = client
        self.remote_entity = remote_entity
        self.excluded_sources: frozenset[str] = _normalize_excluded_sources(
            excluded_sources
        )
        self.state_changed_event = asyncio.Event()

        self._listeners: set[Callable[[], None]] = set()
        self._unsub_client: Callable[[], None] | None = None
        self._unsub_remote: Callable[[], None] | None = None
        self._disconnect_task: asyncio.Task[None] | None = None
        self._disconnect_grace_expired = False
        self._issue_raised = False

    @property
    def _disconnect_issue_id(self) -> str:
        return f"bridge_disconnected_{self.client.device_id}"

    def start(self) -> None:
        """Start the bridge WebSocket client and shared native-remote tracking."""
        self.client.start()
        self._unsub_client = self.client.add_listener(self._handle_bridge_update)
        self._unsub_remote = async_track_state_change_event(
            self.hass, [self.remote_entity], self._handle_remote_state_change
        )
        self._sync_disconnect_monitor()

    async def async_stop(self) -> None:
        """Stop monitoring, clear active repairs issue, and close the bridge client."""
        self._cancel_disconnect_monitor()
        if self._unsub_client is not None:
            self._unsub_client()
            self._unsub_client = None
        if self._unsub_remote is not None:
            self._unsub_remote()
            self._unsub_remote = None
        ir.async_delete_issue(self.hass, DOMAIN, self._disconnect_issue_id)
        self._issue_raised = False
        await self.client.async_stop()

    def add_listener(self, cb: Callable[[], None]) -> Callable[[], None]:
        """Register an entity listener notified on bridge or native remote changes."""
        self._listeners.add(cb)
        return lambda: self._listeners.discard(cb)

    def set_excluded_sources(self, excluded_sources: Iterable[str] | None) -> None:
        """Update excluded source names and notify entities."""
        self.excluded_sources = _normalize_excluded_sources(excluded_sources)
        self._notify()

    @property
    def all_activities(self) -> list[str]:
        """Return all available activities/sources before exclusion filtering."""
        apps = [
            app["name"]
            for app in self.client.apps
            if app.get("name") and app["name"] not in (ACTIVITY_HOME, ACTIVITY_SCREENSAVER)
        ]
        return [ACTIVITY_HOME, ACTIVITY_SCREENSAVER, *apps]

    def _notify(self) -> None:
        self.state_changed_event.set()
        self.state_changed_event = asyncio.Event()
        for listener in tuple(self._listeners):
            listener()

    def native_remote_state(self) -> Any:
        return self.hass.states.get(self.remote_entity)

    @property
    def native_activity_package(self) -> str | None:
        st = self.native_remote_state()
        if st is None or st.state != STATE_ON:
            return None
        attrs = getattr(st, "attributes", None) or {}
        pkg = attrs.get("current_activity")
        return pkg if isinstance(pkg, str) and pkg else None

    def _ensure_native_app_name(self) -> None:
        pkg = self.native_activity_package
        if (
            pkg
            and pkg not in LAUNCHER_PACKAGES
            and pkg not in DEFAULT_SCREENSAVER_PACKAGES
        ):
            self.client.ensure_app_name(pkg)

    @property
    def is_paired_power_off(self) -> bool:
        st = self.native_remote_state()
        return st is not None and st.state == STATE_OFF

    @property
    def is_paired_power_on(self) -> bool:
        st = self.native_remote_state()
        return st is not None and st.state == STATE_ON

    @property
    def available(self) -> bool:
        """Stay available during standby and the post-disconnect grace window."""
        if self.client.connected or self.is_paired_power_off:
            return True
        return self.is_paired_power_on and not self._disconnect_grace_expired

    def _cancel_disconnect_monitor(self) -> None:
        if self._disconnect_task is not None and not self._disconnect_task.done():
            self._disconnect_task.cancel()
        self._disconnect_task = None

    def _sync_disconnect_monitor(self) -> None:
        if self.client.connected:
            self._cancel_disconnect_monitor()
            self._disconnect_grace_expired = False
            if self._issue_raised:
                ir.async_delete_issue(self.hass, DOMAIN, self._disconnect_issue_id)
                self._issue_raised = False
            return
        if self.is_paired_power_on:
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
        if self.client.connected or not self.is_paired_power_on:
            return
        self._disconnect_grace_expired = True
        _LOGGER.warning(
            "%s is on but Android TV Remote Plus bridge at %s:%s is disconnected",
            self.client.device_name,
            self.client.host,
            self.client.port,
        )
        ir.async_create_issue(
            self.hass,
            DOMAIN,
            self._disconnect_issue_id,
            is_fixable=False,
            severity=ir.IssueSeverity.WARNING,
            translation_key="bridge_disconnected",
            translation_placeholders={
                "name": self.client.device_name,
                "host": self.client.host,
                "port": str(self.client.port),
            },
        )
        self._issue_raised = True
        self._notify()

    @callback
    def _handle_bridge_update(self) -> None:
        self._sync_disconnect_monitor()
        self._ensure_native_app_name()
        self._notify()

    @callback
    def _handle_remote_state_change(self, event: Event) -> None:
        self._sync_disconnect_monitor()
        self._ensure_native_app_name()
        self._notify()
        data = event.data if hasattr(event, "data") else {}
        new_state = data.get("new_state")
        if (
            new_state is not None
            and new_state.state == STATE_ON
            and not self.client.connected
        ):
            self.client.trigger_reconnect()
            return
        if (
            self.client.connected
            and self.client.state.get("app_visible") is not None
        ):
            old_state = data.get("old_state")
            old_pkg = (getattr(old_state, "attributes", None) or {}).get("current_activity")
            new_pkg = (getattr(new_state, "attributes", None) or {}).get("current_activity")
            if old_pkg != new_pkg:
                self.client.request_state_refresh()


class BridgeEntityMixin:
    """Common device metadata, state helpers, and native androidtv_remote delegation."""

    _attr_has_entity_name = True
    _attr_should_poll = False

    def __init__(self, coordinator: BridgeCoordinator, unique_suffix: str) -> None:
        self._coordinator = coordinator
        self._client = coordinator.client
        self._attr_unique_id = f"{coordinator.client.device_id}_{unique_suffix}"
        self._attr_device_info = DeviceInfo(
            identifiers={(DOMAIN, coordinator.client.device_id)},
            name=coordinator.client.device_name,
        )

    @property
    def available(self) -> bool:
        return self._coordinator.available

    @property
    def _native_activity_package(self) -> str | None:
        return self._coordinator.native_activity_package

    @property
    def _is_screensaver_active(self) -> bool:
        if not self._coordinator.is_paired_power_on:
            return False
        return bool(self._client.state.get("dreaming")) or (
            self._native_activity_package in DEFAULT_SCREENSAVER_PACKAGES
        )

    @property
    def _activity_list(self) -> list[str]:
        activities = self._coordinator.all_activities
        excluded = self._coordinator.excluded_sources
        if not excluded:
            return activities
        return [
            name
            for name in activities
            if name.strip().casefold() not in excluded
        ]

    def _resolve_package_to_name(self, package_name: str | None) -> str | None:
        if not package_name:
            return None
        for app in self._client.apps:
            if app.get("package") == package_name and app.get("name"):
                return app["name"]
        if package_name in LAUNCHER_PACKAGES:
            return ACTIVITY_HOME
        bridge_app = self._client.state.get("app") or {}
        if bridge_app.get("package") == package_name and bridge_app.get("name"):
            return bridge_app["name"]
        if package_name in self._client.app_names:
            return self._client.app_names[package_name]
        return KNOWN_APP_NAMES.get(package_name, package_name)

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
        target = self._coordinator.remote_entity
        if not self._guard_not_self(target):
            return
        await self._coordinator.hass.services.async_call(
            "remote", service, {"entity_id": target}, blocking=True
        )

    async def _async_send_remote_command(
        self, command: str | list[str], **kwargs: Any
    ) -> None:
        target = self._coordinator.remote_entity
        if not self._guard_not_self(target):
            return
        data: dict[str, Any] = {"entity_id": target, "command": command}
        for key in ("num_repeats", "delay_secs", "hold_secs"):
            if key in kwargs and kwargs[key] is not None:
                data[key] = kwargs[key]
        await self._coordinator.hass.services.async_call(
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
            target = self._coordinator.remote_entity
            if not self._guard_not_self(target):
                return
            st = self._coordinator.native_remote_state()
            if st is not None and st.state not in (STATE_UNAVAILABLE, STATE_UNKNOWN):
                await self._coordinator.hass.services.async_call(
                    "remote",
                    "turn_on",
                    {"entity_id": target, "activity": package_name},
                    blocking=True,
                )
                launched = True
        if launched and dismiss_after and self._is_screensaver_active:
            await self._async_send_remote_command(["BACK"])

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
            event = self._coordinator.state_changed_event
            try:
                await asyncio.wait_for(event.wait(), timeout=remaining)
            except TimeoutError:
                return predicate()
        return True

    async def _async_wake_tv(self) -> bool:
        """Wake TV if off and await power-on. Returns True if woken."""
        if not self._coordinator.is_paired_power_off:
            return False
        await self._async_call_power("turn_on")
        await self._async_wait_for(
            lambda: self._coordinator.is_paired_power_on, WAKE_CONNECT_TIMEOUT
        )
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

    async def _async_select_activity(self, activity: str) -> None:
        """Switch to Home, Screensaver, or an installed app."""
        if activity == ACTIVITY_SCREENSAVER:
            woke = await self._async_wake_and_wait_for_bridge(
                settle_seconds=WAKE_SCREENSAVER_SETTLE_SECONDS
            )
            if not woke and self._is_screensaver_active:
                return
            await self._client.async_send_command({"action": "start_screensaver"})
            await self._async_wait_for(
                lambda: self._is_screensaver_active or self._coordinator.is_paired_power_off,
                SCREENSAVER_VERIFY_TIMEOUT,
            )
            if (
                not self._is_screensaver_active
                and self._client.connected
                and self._coordinator.is_paired_power_on
                and self._native_activity_package in (None, *LAUNCHER_PACKAGES)
            ):
                await self._client.async_send_command({"action": "start_screensaver"})
            return
        if activity == ACTIVITY_HOME:
            await self._async_wake_tv()
            await self._async_send_remote_command(["HOME"])
            return
        if self._coordinator.is_paired_power_off:
            await self._async_wake_and_wait_for_bridge()
        package = next(
            (
                app["package"]
                for app in self._client.apps
                if app.get("name") == activity and app.get("package")
            ),
            activity,
        )
        await self._async_launch_package(package)

    async def async_added_to_hass(self) -> None:
        self.async_on_remove(self._coordinator.add_listener(self.async_write_ha_state))
