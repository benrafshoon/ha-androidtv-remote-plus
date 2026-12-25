"""Config flow for AndroidTV Remote Plus."""

from __future__ import annotations

from typing import Any

import voluptuous as vol

from homeassistant.config_entries import (
    ConfigEntry,
    ConfigFlow,
    ConfigFlowResult,
    OptionsFlow,
)
from homeassistant.core import callback
from homeassistant.helpers.aiohttp_client import async_get_clientsession
from homeassistant.helpers.selector import EntitySelector, EntitySelectorConfig

from .client import BridgeAuthError, async_get_info, async_pair
from .const import (
    CONF_DEVICE_ID,
    CONF_FINGERPRINT,
    CONF_HOST,
    CONF_PAIRING_CODE,
    CONF_PORT,
    CONF_REMOTE_ENTITY,
    CONF_REMOTE_MEDIA_PLAYER,
    CONF_TOKEN,
    DEFAULT_PORT,
    DOMAIN,
)


def _link_schema(current: dict[str, Any] | None = None) -> vol.Schema:
    cur = current or {}

    def _req(key: str) -> vol.Required:
        if key in cur:
            return vol.Required(key, description={"suggested_value": cur[key]})
        return vol.Required(key)

    return vol.Schema(
        {
            _req(CONF_REMOTE_MEDIA_PLAYER): EntitySelector(
                EntitySelectorConfig(
                    domain="media_player", integration="androidtv_remote"
                )
            ),
            _req(CONF_REMOTE_ENTITY): EntitySelector(
                EntitySelectorConfig(domain="remote", integration="androidtv_remote")
            ),
        }
    )


class AndroidTVRemotePlusConfigFlow(ConfigFlow, domain=DOMAIN):
    """Handle config flow for AndroidTV Remote Plus."""

    VERSION = 1

    def __init__(self) -> None:
        self._host: str = ""
        self._port: int = DEFAULT_PORT
        self._fingerprint: str = ""
        self._device_id: str = ""
        self._device_name: str = ""
        self._token: str = ""

    async def async_step_zeroconf(self, discovery_info: Any) -> ConfigFlowResult:
        """Handle mDNS/zeroconf discovery."""
        self._host = str(discovery_info.host)
        self._port = int(discovery_info.port or DEFAULT_PORT)
        props = discovery_info.properties or {}
        self._device_id = str(props.get("id", ""))
        self._device_name = str(props.get("name", self._host))
        self._fingerprint = str(props.get("fp", ""))

        if self._device_id:
            await self.async_set_unique_id(self._device_id)
            self._abort_if_unique_id_configured(
                updates={CONF_HOST: self._host, CONF_PORT: self._port}
            )

        self.context["title_placeholders"] = {"name": self._device_name}
        return await self.async_step_pair()

    async def async_step_user(
        self, user_input: dict[str, Any] | None = None
    ) -> ConfigFlowResult:
        """Handle manual host/port setup."""
        errors: dict[str, str] = {}
        if user_input is not None:
            host = user_input[CONF_HOST].strip()
            port = int(user_input[CONF_PORT])
            try:
                info = await async_get_info(async_get_clientsession(self.hass), host, port)
            except Exception:
                errors["base"] = "cannot_connect"
            else:
                self._host = host
                self._port = port
                self._device_id = str(info["id"])
                self._device_name = str(info.get("name") or host)
                self._fingerprint = str(info["fingerprint"])
                await self.async_set_unique_id(self._device_id)
                self._abort_if_unique_id_configured()
                return await self.async_step_pair()

        return self.async_show_form(
            step_id="user",
            data_schema=vol.Schema(
                {
                    vol.Required(CONF_HOST): str,
                    vol.Required(CONF_PORT, default=DEFAULT_PORT): int,
                }
            ),
            errors=errors,
        )

    async def async_step_pair(
        self, user_input: dict[str, Any] | None = None
    ) -> ConfigFlowResult:
        """Verify 6-digit pairing code shown on the TV."""
        errors: dict[str, str] = {}
        if user_input is not None:
            try:
                if not self._fingerprint:
                    info = await async_get_info(
                        async_get_clientsession(self.hass), self._host, self._port
                    )
                    self._fingerprint = str(info["fingerprint"])
                    self._device_id = self._device_id or str(info["id"])
                result = await async_pair(
                    async_get_clientsession(self.hass),
                    self._host,
                    self._port,
                    self._fingerprint,
                    user_input[CONF_PAIRING_CODE],
                )
            except BridgeAuthError:
                errors["base"] = "invalid_auth"
            except Exception:
                errors["base"] = "cannot_connect"
            else:
                self._token = str(result["token"])
                self._device_id = str(result.get("id") or self._device_id)
                await self.async_set_unique_id(self._device_id)
                self._abort_if_unique_id_configured()
                return await self.async_step_link()

        return self.async_show_form(
            step_id="pair",
            data_schema=vol.Schema({vol.Required(CONF_PAIRING_CODE): str}),
            description_placeholders={
                "name": self._device_name,
                "fingerprint": self._fingerprint[:16] if self._fingerprint else "pending",
            },
            errors=errors,
        )

    async def async_step_link(
        self, user_input: dict[str, Any] | None = None
    ) -> ConfigFlowResult:
        """Link the native androidtv_remote media_player and remote entities."""
        if user_input is not None:
            return self.async_create_entry(
                title=self._device_name,
                data={
                    CONF_HOST: self._host,
                    CONF_PORT: self._port,
                    CONF_TOKEN: self._token,
                    CONF_FINGERPRINT: self._fingerprint,
                    CONF_DEVICE_ID: self._device_id,
                },
                options={
                    CONF_REMOTE_MEDIA_PLAYER: user_input[CONF_REMOTE_MEDIA_PLAYER],
                    CONF_REMOTE_ENTITY: user_input[CONF_REMOTE_ENTITY],
                },
            )

        return self.async_show_form(step_id="link", data_schema=_link_schema())

    @staticmethod
    @callback
    def async_get_options_flow(config_entry: ConfigEntry) -> OptionsFlow:
        return AndroidTVRemotePlusOptionsFlow()


class AndroidTVRemotePlusOptionsFlow(OptionsFlow):
    """Options flow for updating linked androidtv_remote entities."""

    async def async_step_init(
        self, user_input: dict[str, Any] | None = None
    ) -> ConfigFlowResult:
        if user_input is not None:
            return self.async_create_entry(
                title="",
                data={
                    CONF_REMOTE_MEDIA_PLAYER: user_input[CONF_REMOTE_MEDIA_PLAYER],
                    CONF_REMOTE_ENTITY: user_input[CONF_REMOTE_ENTITY],
                },
            )

        return self.async_show_form(
            step_id="init",
            data_schema=_link_schema(dict(self.config_entry.options)),
        )
