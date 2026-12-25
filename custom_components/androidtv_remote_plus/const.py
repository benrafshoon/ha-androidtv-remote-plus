"""Constants for AndroidTV Remote Plus."""

DOMAIN = "androidtv_remote_plus"

DEFAULT_PORT = 8099

CONF_HOST = "host"
CONF_PORT = "port"
CONF_TOKEN = "token"
CONF_FINGERPRINT = "fingerprint"
CONF_DEVICE_ID = "device_id"
CONF_PAIRING_CODE = "code"
CONF_REMOTE_MEDIA_PLAYER = "remote_media_player"
CONF_REMOTE_ENTITY = "remote_entity"

PLATFORMS = ["media_player", "remote"]

ACTIVITY_SCREENSAVER = "Screensaver"
ACTIVITY_HOME = "Home"
DEFAULT_SCREENSAVER_PACKAGES = frozenset(
    {
        "com.google.android.apps.tv.dreamx",
        "com.google.android.backdrop",
    }
)
LAUNCHER_PACKAGES = frozenset(
    {
        "com.google.android.apps.tv.launcherx",
        "com.google.android.tvlauncher",
    }
)

# Android PlaybackState.ACTION_SEEK_TO bitmask
ANDROID_ACTION_SEEK_TO = 256
