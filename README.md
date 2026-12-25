# Android TV Remote Plus

Local push media state, metadata, artwork, volume, seeking, and screensaver control for Android TV / Google TV in Home Assistant—paired with Home Assistant's built-in `androidtv_remote` integration for standby power/wake and D-pad navigation.

## Components

- **`android/`** — Lightweight Android TV companion app (`io.github.benrafshoon.androidtvremoteplus`), hidden from the Leanback launcher (opened via **Settings → Apps** or `am start`). Runs a local pinned-TLS HTTPS + WebSocket server (`port 8099`) advertised over mDNS (`_atvremoteplus._tcp.`).
- **`custom_components/androidtv_remote_plus/`** — HACS-compatible Home Assistant integration exposing:
  - A unified `media_player` entity (push `playing`/`paused`/`idle`/`off`, `app_name`, `media_title`, Watch Next series/season/episode/poster enrichment, `PackageManager` app-icon PNG fallback, `media_duration`, `media_position`, `media_position_updated_at`, `volume_level`, `is_volume_muted`, `media_seek`, and automatic `source_list`).
  - A pass-through `remote` entity forwarding D-pad/power commands to `androidtv_remote` with friendly `activity_list` (`Home`, `Screensaver`, and installed apps) and `remote.turn_on(activity="Screensaver")` to launch Android TV Ambient Mode (`com.android.systemui/.Somnambulator`) without ADB.

## TV Permissions

- **Notification Access (`BIND_NOTIFICATION_LISTENER_SERVICE`)** — Read active `MediaSession` state and call `MediaController.transportControls`.
- **`QUERY_ALL_PACKAGES`** — Resolve friendly app names, app icons, and launchable app list.
- **`READ_TV_LISTINGS`** — Read Android TV's local *Watch Next* rows for series/episode/poster enrichment.
- **`SYSTEM_ALERT_WINDOW`** — Launch Ambient Mode (`Somnambulator`) and activities from the background on Android 10+.

Grant over ADB after sideloading:
```bash
adb install -r app-release.apk
adb shell cmd notification allow_listener io.github.benrafshoon.androidtvremoteplus/io.github.benrafshoon.androidtvremoteplus.MediaBridgeService
adb shell pm grant io.github.benrafshoon.androidtvremoteplus android.permission.READ_TV_LISTINGS
adb shell appops set io.github.benrafshoon.androidtvremoteplus SYSTEM_ALERT_WINDOW allow
adb shell dumpsys deviceidle whitelist +io.github.benrafshoon.androidtvremoteplus
adb shell am start -n io.github.benrafshoon.androidtvremoteplus/.SettingsActivity
```

On OEM TVs with aggressive standby killers (for example, Hisense Google TV / Android TV), also allow **Android TV Remote Plus** in the TV's auto-launch settings (**Device Assistant → App Manager → Launch Management / Self-launched applications**) and reboot the TV once so the whitelist takes effect.

## Home Assistant Installation (HACS)

1. Add `https://github.com/benrafshoon/ha-androidtv-remote-plus` as a **Custom Repository** (category: **Integration**) in HACS and install.
2. Restart Home Assistant.
3. Add **Android TV Remote Plus** via **Settings → Devices & Services** (or accept mDNS discovery), enter the 6-digit pairing code shown on the TV, and link your existing `androidtv_remote` media player and remote entities.
