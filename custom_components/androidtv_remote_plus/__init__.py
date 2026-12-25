"""AndroidTV Remote Plus Home Assistant integration."""

from __future__ import annotations

from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant
from homeassistant.helpers.aiohttp_client import async_get_clientsession

from .client import BridgeClient
from .const import (
    CONF_DEVICE_ID,
    CONF_FINGERPRINT,
    CONF_HOST,
    CONF_PORT,
    CONF_TOKEN,
    DEFAULT_PORT,
    PLATFORMS,
)

type AndroidTVRemotePlusConfigEntry = ConfigEntry[BridgeClient]


async def async_setup_entry(
    hass: HomeAssistant, entry: AndroidTVRemotePlusConfigEntry
) -> bool:
    """Set up AndroidTV Remote Plus from a config entry."""
    client = BridgeClient(
        session=async_get_clientsession(hass),
        host=entry.data[CONF_HOST],
        port=entry.data.get(CONF_PORT, DEFAULT_PORT),
        token=entry.data[CONF_TOKEN],
        fingerprint=entry.data[CONF_FINGERPRINT],
        device_id=entry.data[CONF_DEVICE_ID],
        device_name=entry.title,
    )
    entry.runtime_data = client
    client.start()

    await hass.config_entries.async_forward_entry_setups(entry, PLATFORMS)
    entry.async_on_unload(entry.add_update_listener(_async_update_listener))
    return True


async def async_unload_entry(
    hass: HomeAssistant, entry: AndroidTVRemotePlusConfigEntry
) -> bool:
    """Unload a config entry."""
    unload_ok = await hass.config_entries.async_unload_platforms(entry, PLATFORMS)
    await entry.runtime_data.async_stop()
    return unload_ok


async def _async_update_listener(
    hass: HomeAssistant, entry: AndroidTVRemotePlusConfigEntry
) -> None:
    """Reload entry when options change."""
    await hass.config_entries.async_reload(entry.entry_id)
