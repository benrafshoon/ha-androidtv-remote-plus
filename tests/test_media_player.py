"""Unit tests for Android TV Remote Plus entities."""

from __future__ import annotations

import asyncio
from types import SimpleNamespace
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
    CONF_REMOTE_ENTITY,
    CONF_REMOTE_MEDIA_PLAYER,
)
from custom_components.androidtv_remote_plus.media_player import (
    AndroidTVRemotePlusMediaPlayer,
)
from custom_components.androidtv_remote_plus.remote import AndroidTVRemotePlusRemote

DEFAULT_OPTIONS = {
    CONF_REMOTE_MEDIA_PLAYER: "media_player.living_room_tv_native",
    CONF_REMOTE_ENTITY: "remote.living_room_tv_native",
}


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
        add_listener=lambda cb: (lambda: None),
        trigger_reconnect=lambda: None,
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


def _make_entry():
    return SimpleNamespace(options=dict(DEFAULT_OPTIONS))


def test_standby_keeps_entities_available():
    client = _make_client(connected=False)
    entry = _make_entry()
    mp = AndroidTVRemotePlusMediaPlayer(client, entry)
    rem = AndroidTVRemotePlusRemote(client, entry)
    hass = _make_hass(
        {
            "remote.living_room_tv_native": "off",
            "media_player.living_room_tv_native": "off",
        }
    )
    mp.hass = hass
    rem.hass = hass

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
                "season": "2",
                "episode": "17",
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
    mp = AndroidTVRemotePlusMediaPlayer(client, _make_entry())
    mp.hass = _make_hass(
        {
            "remote.living_room_tv_native": (
                "on",
                {"current_activity": "com.peacocktv.peacockandroid"},
            )
        }
    )

    assert mp.state == MediaPlayerState.PLAYING
    assert mp.app_name == "Peacock TV"
    assert mp.media_title == "Fez Dates Donna"
    assert mp.media_series_title == "That '70s Show"
    assert mp.media_duration == 1338
    assert mp.media_position == 701
    assert mp.volume_level == 0.35
    assert mp.is_volume_muted is False
    assert mp.source_list == ["Netflix", "Peacock TV"]
    assert MediaPlayerEntityFeature.SEEK in mp.supported_features
    assert MediaPlayerEntityFeature.TURN_ON in mp.supported_features

    asyncio.run(mp.async_media_seek(120.5))
    client.async_send_command.assert_awaited_with({"action": "seek_to", "position_ms": 120500})

    # Primary: dreaming=True from ACTION_DREAMING_STARTED (works for any custom dream)
    client.state = {"state": "idle", "dreaming": True}
    mp.hass = _make_hass(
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
    mp.hass = _make_hass(
        {
            "remote.living_room_tv_native": (
                "on",
                {"current_activity": "com.google.android.apps.tv.dreamx"},
            )
        }
    )
    assert mp.app_id == "com.google.android.apps.tv.dreamx"
    assert mp.app_name == ACTIVITY_SCREENSAVER


def test_select_source_prefers_bridge_then_falls_back_to_native():
    apps = [{"package": "com.netflix.ninja", "name": "Netflix"}]
    client = _make_client(connected=True, apps=apps)
    mp = AndroidTVRemotePlusMediaPlayer(client, _make_entry())
    mp.hass = _make_hass(
        {
            "remote.living_room_tv_native": "on",
            "media_player.living_room_tv_native": "on",
        }
    )

    asyncio.run(mp.async_select_source("Netflix"))
    client.async_send_command.assert_awaited_once_with(
        {"action": "launch_app", "package": "com.netflix.ninja"},
        await_ack=False,
    )
    mp.hass.services.async_call.assert_not_awaited()

    client.connected = False
    client.connected_event.clear()
    asyncio.run(mp.async_select_source("Netflix"))
    mp.hass.services.async_call.assert_awaited_once_with(
        "media_player",
        "play_media",
        {
            "entity_id": "media_player.living_room_tv_native",
            "media_content_type": "app",
            "media_content_id": "com.netflix.ninja",
        },
        blocking=True,
    )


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
        rem = AndroidTVRemotePlusRemote(client, _make_entry())
        rem.entity_id = "remote.living_room_tv"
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
                rem._handle_state_update()

        client.async_send_command = AsyncMock(side_effect=_fake_bridge_cmd)
        rem.hass = SimpleNamespace(
            states=SimpleNamespace(
                get=lambda eid: SimpleNamespace(
                    state=tv_state["state"], attributes=tv_state["attrs"]
                )
            ),
            services=SimpleNamespace(async_call=AsyncMock(side_effect=_fake_service)),
        )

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
        rem.hass.services.async_call.reset_mock()
        await rem.async_send_command(
            ["DPAD_DOWN"], num_repeats=2, delay_secs=0.4, hold_secs=0.5
        )
        rem.hass.services.async_call.assert_awaited_once_with(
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
    from custom_components.androidtv_remote_plus import remote as remote_mod

    monkeypatch.setattr(remote_mod, "WAKE_CONNECT_TIMEOUT", 0.1)
    monkeypatch.setattr(remote_mod, "WAKE_SCREENSAVER_SETTLE_SECONDS", 0.005)
    monkeypatch.setattr(remote_mod, "SCREENSAVER_VERIFY_TIMEOUT", 0.03)

    async def _run():
        client = _make_client(connected=False)
        rem = AndroidTVRemotePlusRemote(client, _make_entry())
        rem.entity_id = "remote.living_room_tv"
        tv_state = {"state": "off", "attrs": {}}

        async def _fake_service(domain, service, data, blocking=False):
            if domain == "remote" and service == "turn_on":
                async def _finish_wake():
                    await asyncio.sleep(0.01)
                    tv_state["state"] = "on"
                    rem._handle_remote_state_change(
                        SimpleNamespace(data={"new_state": SimpleNamespace(state="on")})
                    )
                    client.connected = True
                    client.connected_event.set()

                asyncio.create_task(_finish_wake())

        rem.hass = SimpleNamespace(
            states=SimpleNamespace(
                get=lambda eid: SimpleNamespace(
                    state=tv_state["state"], attributes=tv_state["attrs"]
                )
            ),
            services=SimpleNamespace(async_call=AsyncMock(side_effect=_fake_service)),
        )

        # Case 1: ACTION_DREAMING_STARTED arrives -> event resolves immediately, no retry
        async def _first_ok(cmd):
            client.state = {"dreaming": True}
            rem._handle_state_update()
            return True

        client.async_send_command = AsyncMock(side_effect=_first_ok)
        await rem.async_turn_on(activity=ACTIVITY_SCREENSAVER)
        rem.hass.services.async_call.assert_awaited_once_with(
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
    entry = SimpleNamespace(
        options={
            CONF_REMOTE_MEDIA_PLAYER: "media_player.living_room_tv_native",
            CONF_REMOTE_ENTITY: "remote.living_room_tv",
        }
    )
    rem = AndroidTVRemotePlusRemote(client, entry)
    rem.entity_id = "remote.living_room_tv"
    rem.hass = _make_hass({"remote.living_room_tv": "on"})

    asyncio.run(rem.async_send_command(["HOME"]))
    rem.hass.services.async_call.assert_not_awaited()


def test_fast_forward_and_rewind_delegate_to_native_remote():
    client = _make_client(connected=True)
    mp = AndroidTVRemotePlusMediaPlayer(client, _make_entry())
    mp.hass = _make_hass({"remote.living_room_tv_native": "on"})

    asyncio.run(mp.async_media_fast_forward())
    asyncio.run(mp.async_media_rewind())
    assert mp.hass.services.async_call.await_count == 2
    mp.hass.services.async_call.assert_any_await(
        "remote",
        "send_command",
        {"entity_id": "remote.living_room_tv_native", "command": "MEDIA_FAST_FORWARD"},
        blocking=True,
    )
    mp.hass.services.async_call.assert_any_await(
        "remote",
        "send_command",
        {"entity_id": "remote.living_room_tv_native", "command": "MEDIA_REWIND"},
        blocking=True,
    )


def test_disconnect_grace_availability_and_repair_issue(monkeypatch):
    from custom_components.androidtv_remote_plus import (
        entity as entity_mod,
        media_player as mp_mod,
    )

    created = []
    deleted = []
    monkeypatch.setattr(entity_mod, "DISCONNECT_GRACE_SECONDS", 0.02)
    monkeypatch.setattr(
        mp_mod.ir,
        "async_create_issue",
        lambda hass, domain, issue_id, **kwargs: created.append((domain, issue_id, kwargs)),
    )
    monkeypatch.setattr(
        mp_mod.ir,
        "async_delete_issue",
        lambda hass, domain, issue_id: deleted.append((domain, issue_id)),
    )

    async def _run():
        client = _make_client(connected=False)
        entry = _make_entry()
        mp = AndroidTVRemotePlusMediaPlayer(client, entry)
        rem = AndroidTVRemotePlusRemote(client, entry)

        hass_off = _make_hass({"remote.living_room_tv_native": "off"})
        mp.hass = hass_off
        rem.hass = hass_off
        mp._handle_state_update()
        rem._handle_state_update()
        await asyncio.sleep(0.04)
        assert mp.available is True
        assert rem.available is True
        assert created == []

        hass_on = _make_hass({"remote.living_room_tv_native": "on"})
        mp.hass = hass_on
        rem.hass = hass_on
        mp._handle_remote_state_change(SimpleNamespace(data={"new_state": SimpleNamespace(state="on")}))
        rem._handle_remote_state_change(SimpleNamespace(data={"new_state": SimpleNamespace(state="on")}))
        assert mp.available is True
        assert rem.available is True

        await asyncio.sleep(0.04)
        assert mp.available is False
        assert rem.available is False
        assert len(created) == 1
        assert created[0][1] == "bridge_disconnected_tv-1"

        client.connected = True
        client.connected_event.set()
        mp._handle_state_update()
        rem._handle_state_update()
        assert mp.available is True
        assert rem.available is True
        assert deleted == [("androidtv_remote_plus", "bridge_disconnected_tv-1")]

        client.connected = False
        client.connected_event.clear()
        mp._handle_state_update()
        rem._handle_state_update()
        assert mp.available is True
        assert rem.available is True
        mp.hass = hass_off
        rem.hass = hass_off
        mp._handle_remote_state_change(SimpleNamespace(data={"new_state": SimpleNamespace(state="off")}))
        rem._handle_remote_state_change(SimpleNamespace(data={"new_state": SimpleNamespace(state="off")}))
        await asyncio.sleep(0.04)
        assert mp.available is True
        assert rem.available is True
        assert len(created) == 1

    asyncio.run(_run())
