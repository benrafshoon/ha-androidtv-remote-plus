"""Unit tests for Android TV Remote Plus entities and coordinator."""

from __future__ import annotations

import asyncio
from types import SimpleNamespace
from typing import Any
from unittest.mock import AsyncMock

from homeassistant.components.media_player import (
    MediaPlayerEntityFeature,
    MediaPlayerState,
)
from homeassistant.components.remote import RemoteEntityFeature

from custom_components.androidtv_remote_plus.const import (
    ACTIVITY_HOME,
    ACTIVITY_SCREENSAVER,
    ANDROID_ACTION_SEEK_TO,
)
from custom_components.androidtv_remote_plus.entity import BridgeCoordinator
from custom_components.androidtv_remote_plus.media_player import (
    AndroidTVRemotePlusMediaPlayer,
)
from custom_components.androidtv_remote_plus.remote import AndroidTVRemotePlusRemote


def _make_client(connected: bool = True, state: dict | None = None, apps: list | None = None):
    ev = asyncio.Event()
    if connected:
        ev.set()
    return SimpleNamespace(
        device_id="tv-1",
        device_name="Living Room TV",
        host="192.168.1.95",
        port=8099,
        connected=connected,
        connected_event=ev,
        state=state or {},
        apps=apps or [],
        app_names={},
        start=lambda: None,
        async_stop=AsyncMock(),
        add_listener=lambda cb: (lambda: None),
        trigger_reconnect=lambda: None,
        request_state_refresh=lambda: None,
        ensure_app_name=lambda pkg: None,
        async_send_command=AsyncMock(return_value=True),
        async_fetch_artwork=AsyncMock(return_value=(b"PNG", "image/png")),
    )


def _make_hass(states: dict[str, str | tuple[str, dict]]):
    def _get(eid: str):
        if eid not in states:
            return None
        val = states[eid]
        if isinstance(val, tuple):
            return SimpleNamespace(state=val[0], attributes=val[1])
        return SimpleNamespace(state=val, attributes={})

    return SimpleNamespace(
        states=SimpleNamespace(get=_get),
        services=SimpleNamespace(async_call=AsyncMock()),
    )


def _make_coordinator(
    hass: Any,
    client: Any,
    remote_entity: str = "remote.living_room_tv_native",
    excluded_sources: list[str] | None = None,
) -> BridgeCoordinator:
    return BridgeCoordinator(hass, client, remote_entity, excluded_sources)


def test_standby_keeps_entities_available():
    client = _make_client(connected=False)
    hass = _make_hass({"remote.living_room_tv_native": "off"})
    coord = _make_coordinator(hass, client)
    mp = AndroidTVRemotePlusMediaPlayer(coord)
    rem = AndroidTVRemotePlusRemote(coord)

    assert mp.available is True
    assert mp.state == MediaPlayerState.OFF
    assert mp.app_id is None
    assert mp.app_name is None
    assert rem.available is True
    assert rem.is_on is False
    assert rem.current_activity is None


def test_metadata_timing_volume_seek_and_screensaver_detection():
    apps = [
        {"package": "com.netflix.ninja", "name": "Netflix"},
        {"package": "com.peacocktv.peacockandroid", "name": "Peacock TV"},
    ]
    client = _make_client(
        connected=True,
        state={
            "state": "playing",
            "dreaming": False,
            "app": {"package": "com.peacocktv.peacockandroid", "name": "Peacock TV"},
            "now_playing": {
                "title": "Fez Dates Donna",
                "series_title": "That '70s Show",
                "duration_ms": 1_338_000,
                "position_ms": 701_806,
                "position_updated_at": "2026-12-25T10:00:00Z",
                "supported_actions": ANDROID_ACTION_SEEK_TO,
                "art_hash": "deadbeef",
            },
            "volume": {"level": 0.35, "muted": False},
        },
        apps=apps,
    )
    hass = _make_hass(
        {
            "remote.living_room_tv_native": (
                "on",
                {"current_activity": "com.peacocktv.peacockandroid"},
            )
        }
    )
    coord = _make_coordinator(hass, client)
    mp = AndroidTVRemotePlusMediaPlayer(coord)

    assert mp.state == MediaPlayerState.PLAYING
    assert mp.app_name == "Peacock TV"
    assert mp.media_title == "Fez Dates Donna"
    assert mp.media_series_title == "That '70s Show"
    assert mp.media_duration == 1338
    assert mp.media_position == 701
    assert mp.volume_level == 0.35
    assert mp.is_volume_muted is False
    assert mp.source_list == [ACTIVITY_HOME, ACTIVITY_SCREENSAVER, "Netflix", "Peacock TV"]
    assert MediaPlayerEntityFeature.SEEK in mp.supported_features
    assert MediaPlayerEntityFeature.TURN_ON in mp.supported_features

    asyncio.run(mp.async_media_seek(120.5))
    client.async_send_command.assert_awaited_with({"action": "seek_to", "position_ms": 120500})

    # Primary: dreaming=True from ACTION_DREAMING_STARTED (works for any custom dream)
    client.state = {"state": "idle", "dreaming": True}
    coord.hass = _make_hass(
        {
            "remote.living_room_tv_native": (
                "on",
                {"current_activity": "com.example.aerialviews"},
            )
        }
    )
    assert mp.app_name == ACTIVITY_SCREENSAVER

    # Fallback: dreaming=False (e.g. TV app restarted while dreaming), Backdrop package matches
    client.state = {"state": "idle", "dreaming": False}
    coord.hass = _make_hass(
        {
            "remote.living_room_tv_native": (
                "on",
                {"current_activity": "com.google.android.apps.tv.dreamx"},
            )
        }
    )
    assert mp.app_id == "com.google.android.apps.tv.dreamx"
    assert mp.app_name == ACTIVITY_SCREENSAVER


def test_select_source_launches_via_bridge():
    apps = [{"package": "com.netflix.ninja", "name": "Netflix"}]
    client = _make_client(connected=True, apps=apps)
    hass = _make_hass({"remote.living_room_tv_native": "on"})
    coord = _make_coordinator(hass, client)
    mp = AndroidTVRemotePlusMediaPlayer(coord)

    asyncio.run(mp.async_select_source("Netflix"))
    client.async_send_command.assert_awaited_once_with(
        {"action": "launch_app", "package": "com.netflix.ninja"},
        await_ack=False,
    )
    hass.services.async_call.assert_not_awaited()


def test_select_source_home_and_screensaver():
    async def _run():
        apps = [
            {"package": "com.example.home", "name": ACTIVITY_HOME},
            {"package": "com.netflix.ninja", "name": "Netflix"},
        ]
        client = _make_client(connected=True, state={"dreaming": False}, apps=apps)
        tv_state = {"state": "on", "attrs": {"current_activity": "com.netflix.ninja"}}

        async def _fake_service(domain, service, data, blocking=False):
            if domain == "remote" and service == "turn_on":
                tv_state["state"] = "on"
                coord._handle_remote_state_change(
                    SimpleNamespace(data={"new_state": SimpleNamespace(state="on")})
                )

        hass = SimpleNamespace(
            states=SimpleNamespace(
                get=lambda eid: SimpleNamespace(
                    state=tv_state["state"], attributes=tv_state["attrs"]
                )
            ),
            services=SimpleNamespace(async_call=AsyncMock(side_effect=_fake_service)),
        )
        coord = _make_coordinator(hass, client)
        mp = AndroidTVRemotePlusMediaPlayer(coord)

        assert mp.source_list == [ACTIVITY_HOME, ACTIVITY_SCREENSAVER, "Netflix"]

        await mp.async_select_source(ACTIVITY_HOME)
        hass.services.async_call.assert_awaited_once_with(
            "remote",
            "send_command",
            {"entity_id": "remote.living_room_tv_native", "command": ["HOME"]},
            blocking=True,
        )

        async def _start_dream(cmd):
            client.state = {"dreaming": True}
            coord._handle_bridge_update()
            return True

        client.async_send_command = AsyncMock(side_effect=_start_dream)
        await mp.async_select_source(ACTIVITY_SCREENSAVER)
        client.async_send_command.assert_awaited_once_with({"action": "start_screensaver"})

        hass.services.async_call.reset_mock()
        tv_state["state"] = "off"
        await mp.async_select_source(ACTIVITY_HOME)
        assert [c.args[:3] for c in hass.services.async_call.await_args_list] == [
            ("remote", "turn_on", {"entity_id": "remote.living_room_tv_native"}),
            (
                "remote",
                "send_command",
                {"entity_id": "remote.living_room_tv_native", "command": ["HOME"]},
            ),
        ]

    asyncio.run(_run())


def test_remote_activities_passthrough_and_reverse_order_dismiss():
    async def _run():
        apps = [
            {"package": "com.netflix.ninja", "name": "Netflix"},
            {"package": "com.google.android.youtube.tv", "name": "YouTube"},
        ]
        client = _make_client(
            connected=True,
            state={"dreaming": True},
            apps=apps,
        )
        tv_state = {"state": "on", "attrs": {"current_activity": "com.example.aerialviews"}}
        call_order = []

        async def _fake_bridge_cmd(payload, *, await_ack=False):
            call_order.append(("bridge", payload, await_ack))
            return True

        async def _fake_service(domain, service, data, blocking=False):
            call_order.append(("service", domain, service, data))
            if domain == "remote" and service == "send_command" and data.get("command") == ["BACK"]:
                client.state = {"dreaming": False}
                tv_state["attrs"] = {"current_activity": "com.google.android.youtube.tv"}
                coord._handle_bridge_update()

        client.async_send_command = AsyncMock(side_effect=_fake_bridge_cmd)
        hass = SimpleNamespace(
            states=SimpleNamespace(
                get=lambda eid: SimpleNamespace(
                    state=tv_state["state"], attributes=tv_state["attrs"]
                )
            ),
            services=SimpleNamespace(async_call=AsyncMock(side_effect=_fake_service)),
        )
        coord = _make_coordinator(hass, client)
        rem = AndroidTVRemotePlusRemote(coord)
        rem.entity_id = "remote.living_room_tv"

        assert RemoteEntityFeature.ACTIVITY in rem.supported_features
        assert rem.is_on is True
        assert rem.activity_list == [ACTIVITY_HOME, ACTIVITY_SCREENSAVER, "Netflix", "YouTube"]
        assert rem.current_activity == ACTIVITY_SCREENSAVER

        # Launching YouTube while dreaming sends launch_app (await_ack=True) first, then BACK
        await rem.async_turn_on(activity="YouTube")
        assert call_order == [
            ("bridge", {"action": "launch_app", "package": "com.google.android.youtube.tv"}, True),
            (
                "service",
                "remote",
                "send_command",
                {"entity_id": "remote.living_room_tv_native", "command": ["BACK"]},
            ),
        ]
        assert rem.current_activity == "YouTube"

        # Launcher maps to Home
        tv_state["attrs"] = {"current_activity": "com.google.android.apps.tv.launcherx"}
        assert rem.current_activity == ACTIVITY_HOME

        # send_command passes through command list and kwargs
        hass.services.async_call.reset_mock()
        await rem.async_send_command(
            ["DPAD_DOWN"], num_repeats=2, delay_secs=0.4, hold_secs=0.5
        )
        hass.services.async_call.assert_awaited_once_with(
            "remote",
            "send_command",
            {
                "entity_id": "remote.living_room_tv_native",
                "command": ["DPAD_DOWN"],
                "num_repeats": 2,
                "delay_secs": 0.4,
                "hold_secs": 0.5,
            },
            blocking=True,
        )

    asyncio.run(_run())


def test_remote_turn_on_screensaver_event_driven_and_retry(monkeypatch):
    from custom_components.androidtv_remote_plus import entity as entity_mod

    monkeypatch.setattr(entity_mod, "WAKE_CONNECT_TIMEOUT", 0.1)
    monkeypatch.setattr(entity_mod, "WAKE_SCREENSAVER_SETTLE_SECONDS", 0.005)
    monkeypatch.setattr(entity_mod, "SCREENSAVER_VERIFY_TIMEOUT", 0.03)

    async def _run():
        client = _make_client(connected=False)
        tv_state = {"state": "off", "attrs": {}}

        async def _fake_service(domain, service, data, blocking=False):
            if domain == "remote" and service == "turn_on":
                async def _finish_wake():
                    await asyncio.sleep(0.01)
                    tv_state["state"] = "on"
                    coord._handle_remote_state_change(
                        SimpleNamespace(data={"new_state": SimpleNamespace(state="on")})
                    )
                    client.connected = True
                    client.connected_event.set()

                asyncio.create_task(_finish_wake())

        hass = SimpleNamespace(
            states=SimpleNamespace(
                get=lambda eid: SimpleNamespace(
                    state=tv_state["state"], attributes=tv_state["attrs"]
                )
            ),
            services=SimpleNamespace(async_call=AsyncMock(side_effect=_fake_service)),
        )
        coord = _make_coordinator(hass, client)
        rem = AndroidTVRemotePlusRemote(coord)
        rem.entity_id = "remote.living_room_tv"

        # Case 1: ACTION_DREAMING_STARTED arrives -> event resolves immediately, no retry
        async def _first_ok(cmd):
            client.state = {"dreaming": True}
            coord._handle_bridge_update()
            return True

        client.async_send_command = AsyncMock(side_effect=_first_ok)
        await rem.async_turn_on(activity=ACTIVITY_SCREENSAVER)
        hass.services.async_call.assert_awaited_once_with(
            "remote", "turn_on", {"entity_id": "remote.living_room_tv_native"}, blocking=True
        )
        assert client.async_send_command.await_count == 1

        # Already dreaming -> no-op
        await rem.async_turn_on(activity=ACTIVITY_SCREENSAVER)
        assert client.async_send_command.await_count == 1

        # Case 2: Cold-start dream timeout on Home -> retries once
        client.state = {"dreaming": False}
        tv_state["attrs"] = {"current_activity": "com.google.android.apps.tv.launcherx"}
        client.async_send_command = AsyncMock(return_value=True)
        await rem.async_turn_on(activity=ACTIVITY_SCREENSAVER)
        assert client.async_send_command.await_count == 2

        # Case 3: User launched YouTube during verification wait -> does NOT retry screensaver
        tv_state["attrs"] = {"current_activity": "com.google.android.youtube.tv"}
        client.async_send_command = AsyncMock(return_value=True)
        await rem.async_turn_on(activity=ACTIVITY_SCREENSAVER)
        assert client.async_send_command.await_count == 1

    asyncio.run(_run())


def test_remote_guards_against_self_reference():
    client = _make_client(connected=True)
    hass = _make_hass({"remote.living_room_tv": "on"})
    coord = _make_coordinator(hass, client, remote_entity="remote.living_room_tv")
    rem = AndroidTVRemotePlusRemote(coord)
    rem.entity_id = "remote.living_room_tv"

    asyncio.run(rem.async_send_command(["HOME"]))
    hass.services.async_call.assert_not_awaited()


def test_transport_controls_delegate_to_native_remote():
    client = _make_client(connected=True)
    hass = _make_hass({"remote.living_room_tv_native": "on"})
    coord = _make_coordinator(hass, client)
    mp = AndroidTVRemotePlusMediaPlayer(coord)

    calls = [
        (mp.async_media_play, "MEDIA_PLAY"),
        (mp.async_media_pause, "MEDIA_PAUSE"),
        (mp.async_media_play_pause, "MEDIA_PLAY_PAUSE"),
        (mp.async_media_stop, "MEDIA_STOP"),
        (mp.async_media_next_track, "MEDIA_NEXT"),
        (mp.async_media_previous_track, "MEDIA_PREVIOUS"),
        (mp.async_media_fast_forward, "MEDIA_FAST_FORWARD"),
        (mp.async_media_rewind, "MEDIA_REWIND"),
    ]
    for method, _ in calls:
        asyncio.run(method())

    assert [c.args[:3] for c in hass.services.async_call.await_args_list] == [
        (
            "remote",
            "send_command",
            {"entity_id": "remote.living_room_tv_native", "command": keycode},
        )
        for _, keycode in calls
    ]
    client.async_send_command.assert_not_awaited()


def test_disconnect_grace_availability_and_repair_issue(monkeypatch):
    from custom_components.androidtv_remote_plus import entity as entity_mod

    created = []
    deleted = []
    reconnects = []
    monkeypatch.setattr(entity_mod, "DISCONNECT_GRACE_SECONDS", 0.02)
    monkeypatch.setattr(
        entity_mod.ir,
        "async_create_issue",
        lambda hass, domain, issue_id, **kwargs: created.append((domain, issue_id, kwargs)),
    )
    monkeypatch.setattr(
        entity_mod.ir,
        "async_delete_issue",
        lambda hass, domain, issue_id: deleted.append((domain, issue_id)),
    )

    async def _run():
        client = _make_client(connected=False)
        client.trigger_reconnect = lambda: reconnects.append(1)

        hass_off = _make_hass({"remote.living_room_tv_native": "off"})
        coord = _make_coordinator(hass_off, client)
        mp = AndroidTVRemotePlusMediaPlayer(coord)
        rem = AndroidTVRemotePlusRemote(coord)

        coord._handle_bridge_update()
        await asyncio.sleep(0.04)
        assert mp.available is True
        assert rem.available is True
        assert created == []

        coord.hass = _make_hass({"remote.living_room_tv_native": "on"})
        coord._handle_remote_state_change(
            SimpleNamespace(data={"new_state": SimpleNamespace(state="on")})
        )
        assert reconnects == [1]
        assert mp.available is True
        assert rem.available is True

        await asyncio.sleep(0.04)
        assert mp.available is False
        assert rem.available is False
        assert len(created) == 1
        assert created[0][1] == "bridge_disconnected_tv-1"

        client.connected = True
        client.connected_event.set()
        client.state = {
            "state": "playing",
            "now_playing": {"title": "Episode 1"},
            "volume": {"level": 0.25, "muted": True},
        }
        coord._handle_bridge_update()
        assert mp.available is True
        assert rem.available is True
        assert deleted == [("androidtv_remote_plus", "bridge_disconnected_tv-1")]

        # Disconnect while TV is on: preserve state through grace, then clear on power-off
        client.connected = False
        client.connected_event.clear()
        coord._handle_bridge_update()
        assert mp.available is True
        assert rem.available is True
        assert mp.state == MediaPlayerState.PLAYING
        assert mp.is_volume_muted is True
        assert mp.volume_level == 0.25
        assert mp.media_title == "Episode 1"
        coord.hass = hass_off
        coord._handle_remote_state_change(
            SimpleNamespace(data={"new_state": SimpleNamespace(state="off")})
        )
        assert client.state == {}
        assert mp.state == MediaPlayerState.OFF
        assert mp.is_volume_muted is None
        assert mp.volume_level is None
        assert mp.media_title is None
        await asyncio.sleep(0.04)
        assert mp.available is True
        assert rem.available is True
        assert len(created) == 1

        # Disconnect while TV stays on: clear cached state when grace expires
        client.connected = True
        client.connected_event.set()
        client.state = {"state": "playing", "volume": {"level": 0.25, "muted": True}}
        coord.hass = _make_hass({"remote.living_room_tv_native": "on"})
        coord._handle_bridge_update()
        client.connected = False
        client.connected_event.clear()
        coord._handle_bridge_update()
        assert mp.is_volume_muted is True
        await asyncio.sleep(0.04)
        assert mp.available is False
        assert client.state == {}
        assert mp.is_volume_muted is None

    asyncio.run(_run())


def test_non_launchable_app_name_resolution_for_cast_and_system_apps():
    apps = [{"package": "com.netflix.ninja", "name": "Netflix"}]

    # 1. Fallback to KNOWN_APP_NAMES before bridge resolution or when disconnected
    client = _make_client(connected=True, state={"state": "idle"}, apps=apps)
    hass = _make_hass(
        {
            "remote.living_room_tv_native": (
                "on",
                {"current_activity": "com.google.android.apps.mediashell"},
            )
        }
    )
    coord = _make_coordinator(hass, client)
    mp = AndroidTVRemotePlusMediaPlayer(coord)
    rem = AndroidTVRemotePlusRemote(coord)

    assert mp.app_id == "com.google.android.apps.mediashell"
    assert mp.app_name == "Google Cast"
    assert mp.source == "Google Cast"
    assert rem.current_activity == "Google Cast"

    # 2. Bridge active MediaSession name overrides fallback for both media_player and remote
    client.state = {
        "state": "playing",
        "app": {"package": "com.google.android.apps.mediashell", "name": "Chromecast built-in"},
        "now_playing": {"title": "The Boy Who Lived"},
    }
    assert mp.state == MediaPlayerState.PLAYING
    assert mp.app_name == "Chromecast built-in"
    assert rem.current_activity == "Chromecast built-in"

    # 3. Cached /api/app_name lookup resolves other non-launchable system apps
    client.state = {"state": "idle"}
    client.app_names = {"com.example.systemapp": "System App"}
    coord.hass = _make_hass(
        {
            "remote.living_room_tv_native": (
                "on",
                {"current_activity": "com.example.systemapp"},
            )
        }
    )
    assert mp.app_name == "System App"
    assert rem.current_activity == "System App"


class _FakeHttpResp:
    def __init__(self, status: int, body: Any) -> None:
        self.status = status
        self._body = body

    async def __aenter__(self):
        return self

    async def __aexit__(self, *args):
        return False

    def raise_for_status(self) -> None:
        if self.status >= 400:
            raise RuntimeError(f"HTTP {self.status}")

    async def json(self) -> Any:
        return self._body


def test_client_ensure_app_name_fetches_caches_and_deduplicates():
    from custom_components.androidtv_remote_plus.client import BridgeClient

    calls: list[str] = []

    class _FakeSession:
        def get(self, url: str, **kwargs: Any) -> _FakeHttpResp:
            calls.append(url)
            if "com.vt.tv.input" in url:
                return _FakeHttpResp(200, {"name": "Inputs"})
            return _FakeHttpResp(404, {"error": "not_found"})

    async def _run():
        client = BridgeClient(
            session=_FakeSession(),
            host="192.168.1.95",
            port=8099,
            token="tok",
            fingerprint="00" * 32,
            device_id="tv-1",
            device_name="Living Room TV",
        )
        client.connected = True
        notified: list[int] = []
        client.add_listener(lambda: notified.append(1))

        # Trigger duplicate lookups while in-flight -> single HTTP call
        client.ensure_app_name("com.vt.tv.input")
        client.ensure_app_name("com.vt.tv.input")
        await asyncio.gather(*tuple(client._pending_app_name_tasks.values()))

        assert client.app_names["com.vt.tv.input"] == "Inputs"
        assert len(calls) == 1
        assert len(notified) == 1

        # Subsequent call hits cache -> no HTTP call
        client.ensure_app_name("com.vt.tv.input")
        assert len(calls) == 1

        # 404 package is recorded as unresolved -> no repeated HTTP calls
        client.ensure_app_name("com.example.missing")
        await asyncio.gather(*tuple(client._pending_app_name_tasks.values()))
        assert len(calls) == 2
        assert len(notified) == 1

        client.ensure_app_name("com.example.missing")
        assert len(calls) == 2

    asyncio.run(_run())


def test_client_ws_apps_push_updates_sources_and_clears_name_caches():
    import aiohttp

    from custom_components.androidtv_remote_plus.client import BridgeClient

    class _FakeWs:
        def __init__(self, payloads: list[dict[str, Any]]) -> None:
            self._payloads = payloads

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return False

        def __aiter__(self):
            return self

        async def __anext__(self):
            if not self._payloads:
                raise StopAsyncIteration
            payload = self._payloads.pop(0)
            return SimpleNamespace(type=aiohttp.WSMsgType.TEXT, json=lambda: payload)

    ws_frames = [
        {
            "state": "playing",
            "app": {"package": "com.hulu.livingroomplus", "name": "Hulu"},
        },
        {"apps": [{"package": "com.google.android.youtube.tv", "name": "YouTube"}]},
        {
            "state": "paused",
            "app": {"package": "com.example.newapp", "name": "New App"},
        },
    ]

    class _FakeSession:
        def get(self, url: str, **kwargs: Any) -> _FakeHttpResp:
            return _FakeHttpResp(
                200,
                [
                    {"package": "com.netflix.ninja", "name": "Netflix"},
                    {"package": "com.hulu.livingroomplus", "name": "Hulu"},
                ],
            )

        def ws_connect(self, url: str, **kwargs: Any) -> _FakeWs:
            return _FakeWs(list(ws_frames))

    async def _run():
        client = BridgeClient(
            session=_FakeSession(),
            host="192.168.1.95",
            port=8099,
            token="tok",
            fingerprint="00" * 32,
            device_id="tv-1",
            device_name="Living Room TV",
        )
        client.app_names["com.example.stale"] = "Stale"
        client._unresolved_app_names.add("com.example.missing")

        hass = _make_hass({"remote.living_room_tv_native": "on"})
        coord = _make_coordinator(hass, client)
        mp = AndroidTVRemotePlusMediaPlayer(coord)
        rem = AndroidTVRemotePlusRemote(coord)

        snapshots: list[tuple[list[str], list[str], dict[str, str], set[str], str | None]] = []

        def _capture():
            snapshots.append(
                (
                    list(mp.source_list),
                    list(rem.activity_list),
                    dict(client.app_names),
                    set(client._unresolved_app_names),
                    client.state.get("state"),
                )
            )
            if len(snapshots) == 2:
                client._unresolved_app_names.add("com.example.later")

        client.add_listener(_capture)
        await client._connect_once()

        assert snapshots[0] == (
            [ACTIVITY_HOME, ACTIVITY_SCREENSAVER, "Netflix", "Hulu"],
            [ACTIVITY_HOME, ACTIVITY_SCREENSAVER, "Netflix", "Hulu"],
            {},
            set(),
            None,
        )
        assert snapshots[1][2] == {"com.hulu.livingroomplus": "Hulu"}
        assert snapshots[1][4] == "playing"
        assert snapshots[2] == (
            [ACTIVITY_HOME, ACTIVITY_SCREENSAVER, "YouTube"],
            [ACTIVITY_HOME, ACTIVITY_SCREENSAVER, "YouTube"],
            {},
            set(),
            "playing",
        )
        assert snapshots[3][2] == {"com.example.newapp": "New App"}
        assert snapshots[3][4] == "paused"

    asyncio.run(_run())


def test_stale_background_paused_session_suppressed_by_foreground_activity():
    apps = [
        {"package": "com.tubitv", "name": "Tubi"},
        {"package": "com.peacocktv.peacockandroid", "name": "Peacock TV"},
    ]
    client = _make_client(
        connected=True,
        state={
            "state": "paused",
            "app": {"package": "com.tubitv", "name": "Tubi"},
            "now_playing": {
                "title": "Step Brothers",
                "duration_ms": 5_873_000,
                "position_ms": 2_474_000,
                "supported_actions": ANDROID_ACTION_SEEK_TO,
                "art_hash": "tubiart",
            },
            "volume": {"level": 0.15, "muted": False},
        },
        apps=apps,
    )
    hass = _make_hass(
        {
            "remote.living_room_tv_native": (
                "on",
                {"current_activity": "com.google.android.apps.tv.launcherx"},
            )
        }
    )
    coord = _make_coordinator(hass, client)
    mp = AndroidTVRemotePlusMediaPlayer(coord)

    # On Home screen: stale paused Tubi session is suppressed
    assert mp.state == MediaPlayerState.IDLE
    assert mp.app_id == "com.google.android.apps.tv.launcherx"
    assert mp.app_name == ACTIVITY_HOME
    assert mp.source == ACTIVITY_HOME
    assert mp.media_title is None
    assert mp.media_duration is None
    assert mp.media_position is None
    assert mp.media_image_hash is None
    assert MediaPlayerEntityFeature.SEEK not in mp.supported_features
    assert mp.volume_level == 0.15

    # Ghost background PLAYING without a MediaStyle notification stays suppressed
    client.state["state"] = "playing"
    client.state["has_notification"] = False
    assert mp.state == MediaPlayerState.IDLE
    assert mp.app_name == ACTIVITY_HOME
    assert mp.media_title is None

    # Browsing another app (Peacock): shows Peacock TV idle instead of Tubi
    client.state["state"] = "paused"
    coord.hass = _make_hass(
        {
            "remote.living_room_tv_native": (
                "on",
                {"current_activity": "com.peacocktv.peacockandroid"},
            )
        }
    )
    assert mp.state == MediaPlayerState.IDLE
    assert mp.app_id == "com.peacocktv.peacockandroid"
    assert mp.app_name == "Peacock TV"
    assert mp.media_title is None

    # Returning to Tubi restores paused session and metadata
    coord.hass = _make_hass(
        {
            "remote.living_room_tv_native": (
                "on",
                {"current_activity": "com.tubitv"},
            )
        }
    )
    assert mp.state == MediaPlayerState.PAUSED
    assert mp.app_name == "Tubi"
    assert mp.media_title == "Step Brothers"
    assert mp.media_image_hash == "tubiart"
    assert MediaPlayerEntityFeature.SEEK in mp.supported_features

    # Native remote unavailable -> do not suppress paused session
    coord.hass = _make_hass({"remote.living_room_tv_native": "unavailable"})
    assert mp.state == MediaPlayerState.PAUSED
    assert mp.media_title == "Step Brothers"

    # Background PLAYING or PAUSED with MediaStyle notification (e.g. Spotify on Home) is NOT suppressed
    client.state = {
        "state": "playing",
        "has_notification": True,
        "app": {"package": "com.google.android.apps.mediashell", "name": "Google Cast"},
        "now_playing": {"title": "Linus And Lucy"},
    }
    coord.hass = _make_hass(
        {
            "remote.living_room_tv_native": (
                "on",
                {"current_activity": "com.google.android.apps.tv.launcherx"},
            )
        }
    )
    assert mp.state == MediaPlayerState.PLAYING
    assert mp.app_id == "com.google.android.apps.mediashell"
    assert mp.app_name == "Google Cast"
    assert mp.media_title == "Linus And Lucy"

    client.state["state"] = "paused"
    assert mp.state == MediaPlayerState.PAUSED
    assert mp.media_title == "Linus And Lucy"

    # Translucent overlay (e.g. Quick Settings) keeps visible paused app shown
    refreshes: list[int] = []
    client.request_state_refresh = lambda: refreshes.append(1)
    client.state = {
        "state": "paused",
        "has_notification": False,
        "app_visible": True,
        "app": {"package": "com.tubitv", "name": "Tubi"},
        "now_playing": {"title": "Step Brothers"},
    }
    coord.hass = _make_hass(
        {
            "remote.living_room_tv_native": (
                "on",
                {"current_activity": "com.google.android.apps.tv.launcherx"},
            )
        }
    )
    assert mp.state == MediaPlayerState.PAUSED
    assert mp.app_name == "Tubi"
    assert mp.media_title == "Step Brothers"

    # Screensaver over paused app still shows idle even if app_visible was not yet cleared
    coord.hass = _make_hass(
        {
            "remote.living_room_tv_native": (
                "on",
                {"current_activity": "com.google.android.apps.tv.dreamx"},
            )
        }
    )
    assert mp.state == MediaPlayerState.IDLE
    assert mp.app_name == ACTIVITY_SCREENSAVER
    assert mp.media_title is None

    # Activity change triggers bridge refresh_state when app_visible is supported
    coord._handle_remote_state_change(
        SimpleNamespace(
            data={
                "old_state": SimpleNamespace(
                    state="on", attributes={"current_activity": "com.tubitv"}
                ),
                "new_state": SimpleNamespace(
                    state="on",
                    attributes={"current_activity": "com.google.android.apps.tv.launcherx"},
                ),
            }
        )
    )
    assert refreshes == [1]


def test_excluded_sources_filters_dropdown_without_breaking_state_or_launch():
    apps = [
        {"package": "com.netflix.ninja", "name": "Netflix"},
        {"package": "com.android.tv.settings", "name": "Settings"},
        {"package": "com.android.vending", "name": "Play Store"},
        {"package": "com.google.android.youtube.tv", "name": "YouTube"},
    ]
    client = _make_client(connected=True, state={"state": "idle"}, apps=apps)
    hass = _make_hass(
        {
            "remote.living_room_tv_native": (
                "on",
                {"current_activity": "com.android.tv.settings"},
            )
        }
    )
    coord = _make_coordinator(
        hass,
        client,
        excluded_sources=["  settings ", "PLAY STORE", ACTIVITY_SCREENSAVER],
    )
    mp = AndroidTVRemotePlusMediaPlayer(coord)
    rem = AndroidTVRemotePlusRemote(coord)

    assert coord.all_activities == [
        ACTIVITY_HOME,
        ACTIVITY_SCREENSAVER,
        "Netflix",
        "Settings",
        "Play Store",
        "YouTube",
    ]
    assert mp.source_list == [ACTIVITY_HOME, "Netflix", "YouTube"]
    assert rem.activity_list == [ACTIVITY_HOME, "Netflix", "YouTube"]

    # Active state and direct launch still work for excluded apps
    assert mp.app_name == "Settings"
    assert mp.source == "Settings"
    assert rem.current_activity == "Settings"
    asyncio.run(mp.async_select_source("Settings"))
    client.async_send_command.assert_awaited_once_with(
        {"action": "launch_app", "package": "com.android.tv.settings"},
        await_ack=False,
    )

    # Updating exclusions in place notifies listeners and refreshes lists immediately
    notified: list[int] = []
    coord.add_listener(lambda: notified.append(1))
    coord.set_excluded_sources([ACTIVITY_HOME, "YouTube"])
    assert notified == [1]
    assert mp.source_list == [ACTIVITY_SCREENSAVER, "Netflix", "Settings", "Play Store"]
    assert rem.activity_list == [ACTIVITY_SCREENSAVER, "Netflix", "Settings", "Play Store"]


def test_update_listener_applies_excluded_sources_in_place_and_reloads_on_remote_change():
    from custom_components.androidtv_remote_plus import _async_update_listener
    from custom_components.androidtv_remote_plus.const import (
        CONF_EXCLUDED_SOURCES,
        CONF_REMOTE_ENTITY,
    )

    apps = [
        {"package": "com.netflix.ninja", "name": "Netflix"},
        {"package": "com.android.tv.settings", "name": "Settings"},
    ]
    client = _make_client(connected=True, apps=apps)
    hass = _make_hass({"remote.living_room_tv_native": "on"})
    hass.config_entries = SimpleNamespace(async_reload=AsyncMock())
    coord = _make_coordinator(hass, client)
    mp = AndroidTVRemotePlusMediaPlayer(coord)

    entry = SimpleNamespace(
        entry_id="entry-1",
        options={
            CONF_REMOTE_ENTITY: "remote.living_room_tv_native",
            CONF_EXCLUDED_SOURCES: ["Settings"],
        },
        runtime_data=coord,
    )
    asyncio.run(_async_update_listener(hass, entry))
    hass.config_entries.async_reload.assert_not_awaited()
    assert mp.source_list == [ACTIVITY_HOME, ACTIVITY_SCREENSAVER, "Netflix"]

    entry.options = {
        CONF_REMOTE_ENTITY: "remote.other_tv_native",
        CONF_EXCLUDED_SOURCES: ["Settings"],
    }
    asyncio.run(_async_update_listener(hass, entry))
    hass.config_entries.async_reload.assert_awaited_once_with("entry-1")


def test_options_flow_lists_available_and_saved_excluded_sources():
    from custom_components.androidtv_remote_plus.config_flow import (
        AndroidTVRemotePlusOptionsFlow,
    )
    from custom_components.androidtv_remote_plus.const import (
        CONF_EXCLUDED_SOURCES,
        CONF_REMOTE_ENTITY,
    )

    apps = [
        {"package": "com.netflix.ninja", "name": "Netflix"},
        {"package": "com.android.tv.settings", "name": "Settings"},
    ]
    client = _make_client(connected=True, apps=apps)
    hass = _make_hass({"remote.living_room_tv_native": "on"})
    coord = _make_coordinator(hass, client, excluded_sources=["Settings", "Old App"])

    flow = AndroidTVRemotePlusOptionsFlow()
    flow.config_entry = SimpleNamespace(
        options={
            CONF_REMOTE_ENTITY: "remote.living_room_tv_native",
            CONF_EXCLUDED_SOURCES: ["Settings", "Old App"],
        },
        runtime_data=coord,
    )

    form = asyncio.run(flow.async_step_init())
    assert form["type"] == "form"
    assert form["step_id"] == "init"
    schema = form["data_schema"].schema
    by_key = {marker.schema: (marker, selector) for marker, selector in schema.items()}
    assert by_key[CONF_REMOTE_ENTITY][0].description == {
        "suggested_value": "remote.living_room_tv_native"
    }
    excl_marker, excl_selector = by_key[CONF_EXCLUDED_SOURCES]
    assert excl_marker.description == {"suggested_value": ["Settings", "Old App"]}
    assert excl_selector.config["multiple"] is True
    assert excl_selector.config["custom_value"] is True
    assert excl_selector.config["options"] == [
        ACTIVITY_HOME,
        ACTIVITY_SCREENSAVER,
        "Netflix",
        "Settings",
        "Old App",
    ]

    # Submitting cleans whitespace and deduplicates
    created = asyncio.run(
        flow.async_step_init(
            {
                CONF_REMOTE_ENTITY: "remote.living_room_tv_native",
                CONF_EXCLUDED_SOURCES: [" Settings ", "", "Netflix", "Settings"],
            }
        )
    )
    assert created["type"] == "create_entry"
    assert created["data"] == {
        CONF_REMOTE_ENTITY: "remote.living_room_tv_native",
        CONF_EXCLUDED_SOURCES: ["Settings", "Netflix"],
    }

    # Submitting without excluded_sources clears the exclusion list
    cleared = asyncio.run(
        flow.async_step_init({CONF_REMOTE_ENTITY: "remote.living_room_tv_native"})
    )
    assert cleared["data"] == {
        CONF_REMOTE_ENTITY: "remote.living_room_tv_native",
        CONF_EXCLUDED_SOURCES: [],
    }

    # Unloaded entry (no runtime_data) falls back to Home, Screensaver, and saved exclusions
    flow_unloaded = AndroidTVRemotePlusOptionsFlow()
    flow_unloaded.config_entry = SimpleNamespace(
        options={
            CONF_REMOTE_ENTITY: "remote.living_room_tv_native",
            CONF_EXCLUDED_SOURCES: ["Settings"],
        }
    )
    unloaded_form = asyncio.run(flow_unloaded.async_step_init())
    unloaded_by_key = {
        marker.schema: selector
        for marker, selector in unloaded_form["data_schema"].schema.items()
    }
    assert unloaded_by_key[CONF_EXCLUDED_SOURCES].config["options"] == [
        ACTIVITY_HOME,
        ACTIVITY_SCREENSAVER,
        "Settings",
    ]


def test_client_run_loop_preserves_state_on_disconnect_and_clears_on_stop(monkeypatch):
    import aiohttp

    from custom_components.androidtv_remote_plus import client as client_mod
    from custom_components.androidtv_remote_plus.client import BridgeClient

    monkeypatch.setattr(client_mod, "RECONNECT_BASE_DELAY", 60.0)
    snapshot = {"state": "playing", "volume": {"level": 0.25, "muted": True}}

    class _FakeWs:
        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return False

        def __aiter__(self):
            return self._gen()

        async def _gen(self):
            yield SimpleNamespace(type=aiohttp.WSMsgType.TEXT, json=lambda: dict(snapshot))
            yield SimpleNamespace(type=aiohttp.WSMsgType.CLOSE)

    class _FakeSession:
        def get(self, url: str, **kwargs: Any) -> _FakeHttpResp:
            return _FakeHttpResp(200, [])

        def ws_connect(self, url: str, **kwargs: Any) -> _FakeWs:
            return _FakeWs()

    async def _run():
        client = BridgeClient(
            session=_FakeSession(),
            host="192.168.1.95",
            port=8099,
            token="tok",
            fingerprint="00" * 32,
            device_id="tv-1",
            device_name="Living Room TV",
        )
        disconnected = asyncio.Event()
        client.add_listener(lambda: disconnected.set() if not client.connected else None)
        client.start()
        try:
            await asyncio.wait_for(disconnected.wait(), timeout=1.0)
            assert client.connected is False
            assert client.state == snapshot
        finally:
            await client.async_stop()
        assert client.state == {}

    asyncio.run(_run())
