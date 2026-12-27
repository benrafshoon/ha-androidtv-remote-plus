"""Pinned-TLS HTTPS and WebSocket client for the AndroidTV Remote Plus TV app."""

from __future__ import annotations

import asyncio
from collections.abc import Callable
import hashlib
import logging
import ssl
from typing import Any
from urllib.parse import quote

import aiohttp

_LOGGER = logging.getLogger(__name__)

RECONNECT_BASE_DELAY = 2.0
RECONNECT_MAX_DELAY = 30.0
REQUEST_TIMEOUT = aiohttp.ClientTimeout(total=10)


class BridgeError(Exception):
    """Base error for AndroidTV Remote Plus bridge communication."""


class BridgeAuthError(BridgeError):
    """Authentication or pairing error."""


def _fingerprint_ssl(fingerprint: str) -> aiohttp.Fingerprint:
    return aiohttp.Fingerprint(bytes.fromhex(fingerprint))


async def async_fetch_peer_fingerprint(host: str, port: int) -> str:
    """Connect over TLS and return the peer certificate SHA-256 hex fingerprint."""
    ctx = ssl.create_default_context()
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    reader, writer = await asyncio.wait_for(
        asyncio.open_connection(host, port, ssl=ctx), timeout=10
    )
    try:
        ssl_obj = writer.get_extra_info("ssl_object")
        der = ssl_obj.getpeercert(binary_form=True) if ssl_obj else None
        if not der:
            raise BridgeError("Peer did not present a TLS certificate")
        return hashlib.sha256(der).hexdigest()
    finally:
        writer.close()
        try:
            await writer.wait_closed()
        except Exception:
            pass


async def async_get_info(
    session: aiohttp.ClientSession,
    host: str,
    port: int,
) -> dict[str, Any]:
    """Fetch /api/info from the TV app."""
    fp = await async_fetch_peer_fingerprint(host, port)
    url = f"https://{host}:{port}/api/info"
    async with session.get(
        url, ssl=_fingerprint_ssl(fp), timeout=REQUEST_TIMEOUT
    ) as resp:
        resp.raise_for_status()
        data = await resp.json()
        data.setdefault("fingerprint", fp)
        return data


async def async_pair(
    session: aiohttp.ClientSession,
    host: str,
    port: int,
    fingerprint: str,
    code: str,
) -> dict[str, Any]:
    """Exchange the 6-digit pairing code for a bearer token."""
    url = f"https://{host}:{port}/api/pair"
    async with session.post(
        url,
        json={"code": code.strip()},
        ssl=_fingerprint_ssl(fingerprint),
        timeout=REQUEST_TIMEOUT,
    ) as resp:
        if resp.status == 403:
            raise BridgeAuthError("Invalid pairing code")
        resp.raise_for_status()
        return await resp.json()


class BridgeClient:
    """Maintains a persistent pinned-TLS WebSocket connection to the TV app."""

    def __init__(
        self,
        session: aiohttp.ClientSession,
        host: str,
        port: int,
        token: str,
        fingerprint: str,
        device_id: str,
        device_name: str,
    ) -> None:
        self._session = session
        self.host = host
        self.port = port
        self._token = token
        self._fingerprint = fingerprint
        self.device_id = device_id
        self.device_name = device_name

        self.state: dict[str, Any] = {}
        self.apps: list[dict[str, str]] = []
        self.app_names: dict[str, str] = {}
        self.connected: bool = False
        self.connected_event = asyncio.Event()

        self._listeners: set[Callable[[], None]] = set()
        self._ws: aiohttp.ClientWebSocketResponse | None = None
        self._task: asyncio.Task[None] | None = None
        self._unresolved_app_names: set[str] = set()
        self._pending_app_name_tasks: dict[str, asyncio.Task[None]] = {}
        self._refresh_task: asyncio.Task[None] | None = None
        self._wake_event = asyncio.Event()
        self._stopped = False

    @property
    def _ssl_param(self) -> aiohttp.Fingerprint:
        return _fingerprint_ssl(self._fingerprint)

    @property
    def _auth_headers(self) -> dict[str, str]:
        return {"Authorization": f"Bearer {self._token}"}

    def add_listener(self, callback: Callable[[], None]) -> Callable[[], None]:
        """Register a callback invoked on state or connection changes."""
        self._listeners.add(callback)
        return lambda: self._listeners.discard(callback)

    def _notify(self) -> None:
        for listener in tuple(self._listeners):
            listener()

    def start(self) -> None:
        """Start the background WebSocket loop."""
        if self._task is not None:
            return
        self._stopped = False
        self._task = asyncio.create_task(self._run_loop())

    async def async_stop(self) -> None:
        """Stop the WebSocket loop and close active sockets."""
        self._stopped = True
        if self._ws is not None and not self._ws.closed:
            await self._ws.close()
        if self._task is not None:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass
            self._task = None
        for task in tuple(self._pending_app_name_tasks.values()):
            task.cancel()
        self._pending_app_name_tasks.clear()
        if self._refresh_task is not None:
            self._refresh_task.cancel()
            self._refresh_task = None
        self.connected = False
        self.connected_event.clear()

    def trigger_reconnect(self) -> None:
        """Interrupt reconnect backoff sleep so the client retries immediately."""
        self._wake_event.set()

    def request_state_refresh(self) -> None:
        """Ask the TV bridge to re-evaluate and broadcast current state."""
        if not self.connected or self._refresh_task is not None:
            return

        async def _refresh() -> None:
            try:
                await self.async_send_command({"action": "refresh_state"})
            except Exception as err:
                _LOGGER.debug("Failed requesting bridge state refresh: %s", err)
            finally:
                self._refresh_task = None

        self._refresh_task = asyncio.create_task(_refresh())

    async def _run_loop(self) -> None:
        delay = RECONNECT_BASE_DELAY
        while not self._stopped:
            self._wake_event.clear()
            try:
                await self._connect_once()
                delay = RECONNECT_BASE_DELAY
            except asyncio.CancelledError:
                raise
            except Exception as err:
                _LOGGER.debug(
                    "Bridge WebSocket error (%s:%s): %s", self.host, self.port, err
                )
            if self.connected:
                self.connected = False
                self.connected_event.clear()
                self.state = {}
                self._notify()
            if self._stopped:
                break
            try:
                await asyncio.wait_for(self._wake_event.wait(), timeout=delay)
                delay = RECONNECT_BASE_DELAY
            except TimeoutError:
                delay = min(delay * 2, RECONNECT_MAX_DELAY)

    async def _connect_once(self) -> None:
        url = f"wss://{self.host}:{self.port}/ws"
        async with self._session.ws_connect(
            url,
            headers=self._auth_headers,
            ssl=self._ssl_param,
            heartbeat=30.0,
            timeout=10.0,
        ) as ws:
            self._ws = ws
            self.connected = True
            self.app_names.clear()
            self._unresolved_app_names.clear()
            await self._async_refresh_apps()
            self.connected_event.set()
            self._notify()
            try:
                async for msg in ws:
                    if msg.type == aiohttp.WSMsgType.TEXT:
                        data = msg.json()
                        if isinstance(data.get("apps"), list):
                            self.apps = data["apps"]
                            self.app_names.clear()
                            self._unresolved_app_names.clear()
                        else:
                            self.state = data
                            app = self.state.get("app") or {}
                            pkg = app.get("package")
                            name = app.get("name")
                            if (
                                isinstance(pkg, str)
                                and pkg
                                and isinstance(name, str)
                                and name
                                and name != pkg
                            ):
                                self.app_names[pkg] = name
                                self._unresolved_app_names.discard(pkg)
                        self._notify()
                    elif msg.type in (
                        aiohttp.WSMsgType.CLOSE,
                        aiohttp.WSMsgType.ERROR,
                    ):
                        break
            finally:
                self._ws = None

    async def _async_refresh_apps(self) -> None:
        url = f"https://{self.host}:{self.port}/api/apps"
        try:
            async with self._session.get(
                url,
                headers=self._auth_headers,
                ssl=self._ssl_param,
                timeout=REQUEST_TIMEOUT,
            ) as resp:
                resp.raise_for_status()
                self.apps = await resp.json()
        except Exception as err:
            _LOGGER.debug("Failed fetching installed apps: %s", err)

    def ensure_app_name(self, package_name: str) -> None:
        """Schedule a one-shot background label lookup for an unknown package."""
        if (
            not package_name
            or not self.connected
            or package_name in self.app_names
            or package_name in self._unresolved_app_names
            or package_name in self._pending_app_name_tasks
            or any(app.get("package") == package_name for app in self.apps)
        ):
            return

        async def _lookup() -> None:
            url = (
                f"https://{self.host}:{self.port}"
                f"/api/app_name?package={quote(package_name, safe='')}"
            )
            try:
                async with self._session.get(
                    url,
                    headers=self._auth_headers,
                    ssl=self._ssl_param,
                    timeout=REQUEST_TIMEOUT,
                ) as resp:
                    if resp.status == 404:
                        self._unresolved_app_names.add(package_name)
                        return
                    resp.raise_for_status()
                    data = await resp.json()
                    name = data.get("name")
                    if isinstance(name, str) and name:
                        self.app_names[package_name] = name
                        self._notify()
                    else:
                        self._unresolved_app_names.add(package_name)
            except Exception as err:
                _LOGGER.debug("Failed resolving app name for %s: %s", package_name, err)
            finally:
                self._pending_app_name_tasks.pop(package_name, None)

        self._pending_app_name_tasks[package_name] = asyncio.create_task(_lookup())

    async def async_fetch_artwork(self, art_hash: str) -> tuple[bytes | None, str | None]:
        """Fetch current artwork bytes and content type from /api/art."""
        url = f"https://{self.host}:{self.port}/api/art?v={art_hash}"
        try:
            async with self._session.get(
                url,
                headers=self._auth_headers,
                ssl=self._ssl_param,
                timeout=REQUEST_TIMEOUT,
            ) as resp:
                if resp.status != 200:
                    return None, None
                return await resp.read(), resp.content_type or "image/png"
        except Exception as err:
            _LOGGER.debug("Failed fetching artwork: %s", err)
            return None, None

    async def async_send_command(
        self, payload: dict[str, Any], *, await_ack: bool = False
    ) -> bool:
        """Send a command over WebSocket, or HTTP POST when awaiting completion ack."""
        if not await_ack and self._ws is not None and not self._ws.closed:
            try:
                await self._ws.send_json(payload)
                return True
            except Exception:
                pass

        url = f"https://{self.host}:{self.port}/api/command"
        async with self._session.post(
            url,
            json=payload,
            headers=self._auth_headers,
            ssl=self._ssl_param,
            timeout=REQUEST_TIMEOUT,
        ) as resp:
            if resp.status != 200:
                return False
            data = await resp.json()
            return bool(data.get("ok"))
