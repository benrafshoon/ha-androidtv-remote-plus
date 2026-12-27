# Android TV Remote Plus

Local push media state, metadata, artwork, volume, seeking, and screensaver control for Android TV / Google TV in Home Assistant—paired with Home Assistant's built-in `androidtv_remote` integration for standby power/wake and D-pad navigation.

## Components

- **`android/`** — Lightweight Android TV companion app (`io.github.benrafshoon.androidtvremoteplus`), hidden from the Leanback launcher (opened via **Settings → Apps** or `am start`). Runs a local pinned-TLS HTTPS + WebSocket server (`port 8099`) advertised over mDNS (`_atvremoteplus._tcp.`).
- **`custom_components/androidtv_remote_plus/`** — Home Assistant custom integration exposing:
  - A unified `media_player` entity (push `playing`/`paused`/`idle`/`off`, `app_name`, `media_title`, `media_artist`, Watch Next series/season/episode/poster enrichment, `PackageManager` app-icon WebP fallback, `media_duration`, `media_position`, `media_position_updated_at`, `volume_level`, `is_volume_muted`, `media_seek`, `fast_forward`/`rewind` services, and automatic `source_list` with `Home`, `Screensaver`, and installed apps—with UI-configurable excluded sources).
  - A pass-through `remote` entity forwarding D-pad/power commands to `androidtv_remote` with friendly `activity_list` (`Home`, `Screensaver`, and installed apps) and `remote.turn_on(activity="Screensaver")` to launch Android TV Ambient Mode (`com.android.systemui/.Somnambulator`) without ADB.

## TV Permissions

- **Notification Access (`BIND_NOTIFICATION_LISTENER_SERVICE`)** — Read active `MediaSession` state and call `MediaController.transportControls`.
- **`QUERY_ALL_PACKAGES`** — Resolve friendly app names, app icons, and launchable app list.
- **`READ_TV_LISTINGS`** — Read Android TV's local *Watch Next* rows for series/episode/poster enrichment.
- **`SYSTEM_ALERT_WINDOW`** — Launch Ambient Mode (`Somnambulator`) and activities from the background on Android 10+.
- **`PACKAGE_USAGE_STATS`** *(optional)* — Distinguish translucent overlays (such as Google TV Quick Settings) from opaque screens (Home, Full Settings, Screensaver) so visible media stays shown behind overlays while stale background `MediaSession`s stay suppressed.

Download `androidtv-remote-plus-<version>.apk` from [GitHub Releases](https://github.com/benrafshoon/ha-androidtv-remote-plus/releases), then sideload and grant permissions over ADB:
```bash
adb install -r androidtv-remote-plus-<version>.apk
adb shell cmd notification allow_listener io.github.benrafshoon.androidtvremoteplus/io.github.benrafshoon.androidtvremoteplus.MediaBridgeService
adb shell pm grant io.github.benrafshoon.androidtvremoteplus android.permission.READ_TV_LISTINGS
adb shell appops set io.github.benrafshoon.androidtvremoteplus SYSTEM_ALERT_WINDOW allow
adb shell appops set io.github.benrafshoon.androidtvremoteplus GET_USAGE_STATS allow
adb shell dumpsys deviceidle whitelist +io.github.benrafshoon.androidtvremoteplus
adb shell am start -n io.github.benrafshoon.androidtvremoteplus/.SettingsActivity
```

On OEM TVs with aggressive standby killers (for example, Hisense Google TV / Android TV), also allow **Android TV Remote Plus** in the TV's auto-launch settings (**Device Assistant → App Manager → Launch Management / Self-launched applications**) and reboot the TV once so the whitelist takes effect.

## Home Assistant Installation

1. Open **Settings → Marketplace**, add `https://github.com/benrafshoon/ha-androidtv-remote-plus` as a **Custom Repository** (category: **Integration**), and install.
2. Restart Home Assistant.
3. Add **Android TV Remote Plus** via **Settings → Devices & Services** (or accept mDNS discovery), enter the 6-digit pairing code shown on the TV, and link your existing `androidtv_remote` remote entity.

## Building & Releasing

- **Local signed builds:** Place `KEYSTORE_FILE`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, and `KEY_PASSWORD` in gitignored `android/keystore.properties` (or export them as environment variables) and run `./gradlew test assembleRelease` in `android/`.
- **Reproducible APKs:** `android/app/build.gradle.kts` disables AGP's encrypted `dependenciesInfo` block (`includeInApk = false`, `includeInBundle = false`), so clean local and CI builds signed with the same RSA keystore produce byte-for-byte identical APKs.
- **GitHub Actions CI & Releases:** [.github/workflows/ci.yml](.github/workflows/ci.yml) runs `pytest` and `./gradlew test assembleRelease` on pushes and PRs to `main` (using repository secrets `SIGNING_KEYSTORE_BASE64`, `SIGNING_KEYSTORE_PASSWORD`, `SIGNING_KEY_ALIAS`, and `SIGNING_KEY_PASSWORD`). Pushing a `v*` tag automatically publishes or updates the GitHub Release with the signed `androidtv-remote-plus-<version>.apk`.

## Technical Notes & Platform Findings

### Transport & Keystore Compatibility
- **EC P-256 TLS certificates:** MediaTek / Android 11 `MstarKeymaster` hardware keystores throw `KeyStoreException: Incompatible padding mode` during TLS handshakes with RSA keys. `TlsManager` generates an EC P-256 (`secp256r1`) keypair instead and pins its SHA-256 certificate fingerprint during pairing.
- **No Accessibility Service or ADB required at runtime:** Power/wake, D-pad, and key commands are delegated to Home Assistant's built-in `androidtv_remote` integration (which talks to Google's privileged on-TV Android TV Remote Service), while the companion app handles local push media state, artwork, volume, seeking, app launching, and screensaver invocation.

### Metadata & Artwork Pipeline
- **Layered metadata:** Active `MediaSession` fields are enriched from Android TV's local *Watch Next* content provider (`READ_TV_LISTINGS`) for series/season/episode/poster metadata when apps omit them (such as Peacock). URI artwork passes through its original bytes and MIME type after header validation; embedded bitmaps are encoded as WebP at native size; fallback app icons fetch and disk-cache `512×512` Play Store icons (`cacheDir/play_icons`, 30-day TTL) and fall back to on-device `xxxhdpi` `PackageManager` icons (native size up to `512×512` for raster icons, `512×512` for vector/adaptive icons) when offline or unavailable.
- **Google Cast session tracking:** `com.google.android.apps.mediashell` (`CastMediaSession`) deactivates its `MediaSession` (`active=false`) shortly after creation while continuing to update `PlaybackState` and `MediaMetadata`, causing `MediaSessionManager.getActiveSessions()` to omit it. `MediaBridgeService` supplements active sessions with `MediaController` instances built from `Notification.EXTRA_MEDIA_SESSION` tokens on active `Notification.MediaStyle` notifications (`cast_media_notification`), prioritizes actively transitioning playback states (such as `STATE_BUFFERING` during Cast track changes) ahead of paused background sessions, and keeps the active controller sticky unless another session plays or updates a paused state more recently.
- **Stale background session suppression & overlay visibility:** Some video apps (such as Tubi) leave an active `MediaSession` (`active=true`) after being backgrounded—and can even toggle into a ghost `STATE_PLAYING` with no audio output when `KEYCODE_MEDIA_PLAY_PAUSE` hits Android's `Media button session`. `MediaBridgeService` publishes `"has_notification"` (whether the session token is backed by an active `MediaStyle` notification, as required for genuine Android 8+ background audio players like Spotify TV and Cast) and, when optional `PACKAGE_USAGE_STATS` is granted, `"app_visible"` (computed on demand from `UsageStatsManager.queryEvents()` `ACTIVITY_RESUMED`/`ACTIVITY_PAUSED`/`ACTIVITY_STOPPED` transitions and `className`, with a single `2.5 s` re-check when paused behind a non-opaque activity). Home Assistant suppresses mismatched-package background sessions (`idle` with foreground `app_id`/`app_name` and cleared media metadata) unless the session has an active `MediaStyle` notification (`playing`/`paused`) or remains visible behind a translucent overlay such as Google TV Quick Settings (`DashboardActivity`), while treating Home (`HomeActivity`), Full Settings (`MainSettings`), and Screensaver (`DreamActivity`) as opaque.
- **Non-launchable app names:** `/api/apps` returns only launchable apps for `source_list` and `activity_list`. For non-launchable system packages (such as `com.google.android.apps.mediashell` and `com.vt.tv.input`), the integration resolves labels from active `state.app`, on-demand `GET /api/app_name?package=<pkg>` lookups backed by `PackageManager.getApplicationLabel()`, and `KNOWN_APP_NAMES` defaults.
- **Seek artwork stability:** `MediaMetadata.getBitmap()` allocates a new `Bitmap` instance on each playback position update. The TV app keys embedded-bitmap resolution by `metadataVersion` (incremented on `onMetadataChanged()`, with cache reset on session switch) and retains `art_hash` while resolving on `Dispatchers.IO`, avoiding work during seeks while still picking up asynchronous thumbnail updates (such as YouTube/Cobalt's `ArtworkLoader`) and suppressing duplicate broadcasts when the artwork SHA-256 is unchanged.

### App Launching (`PackageManager` vs. `androidtv_remote`)
- **Play Store v52.6+ `market://launch` breakage:** Google Play Store v52.6+ broke `market://launch?id=<package>` app launches in `androidtv_remote` / `androidtvremote2` (tracked in [home-assistant/core#179685](https://github.com/home-assistant/core/issues/179685) and [home-assistant/core#180130](https://github.com/home-assistant/core/issues/180130)), leaving manually mapped deep-link URLs as the only working `androidtv_remote` launch path.
- **On-device launch:** `androidtv_remote_plus` launches apps directly on the TV via `PackageManager.getLeanbackLaunchIntentForPackage()` (falling back to `getLaunchIntentForPackage()`) using `SYSTEM_ALERT_WINDOW`. This automatically supports every installed app by package ID with no URL mapping table, falling back to `androidtv_remote` only when the local bridge is disconnected.

### Screensaver (Ambient Mode / Dream) Behavior
- **Starting the screensaver:** Android provides no public SDK API for third-party apps to start the system dream (`WRITE_DREAM_STATE` is privileged), and `com.google.android.apps.tv.dreamx` does not export `Backdrop` as a launchable activity. The TV app launches SystemUI's `com.android.systemui/.Somnambulator` using `SYSTEM_ALERT_WINDOW`.
- **Detecting active screensaver:** `MediaBridgeService` dynamically registers public `Intent.ACTION_DREAMING_STARTED` and `Intent.ACTION_DREAMING_STOPPED` broadcasts (no permissions required) and publishes `"dreaming": true/false` in the WebSocket state. Because these broadcasts are non-sticky, Home Assistant also checks `remote` `current_activity` against `com.google.android.apps.tv.dreamx` and `com.google.android.backdrop` as a fallback if the TV app restarts while Backdrop is already visible.
- **Cold wake & cold-start bind timeout:** When `remote.turn_on(activity="Screensaver")` runs from standby (`off`), it wakes via `androidtv_remote`, awaits power-on and `BridgeClient.connected_event`, settles `0.75 s` for Android's wake transition (on Android TV, `current_activity` is already populated on STR wake before display resume completes), launches `Somnambulator`, and awaits `ACTION_DREAMING_STARTED` (`6 s` timeout). On slower MediaTek TVs under load, cold-starting `dreamx` can occasionally exceed Android's 5 s `DreamController` bind timeout and drop back to Home; the integration retries `start_screensaver` once if the TV is still on Home after 6 s (skipping retry if the TV turned off or another app was launched).
- **Launching apps while screensaver is active:** On Android TV, neither on-device `startActivity()`, `PowerManager.WakeLock` (`ACQUIRE_CAUSES_WAKEUP`), `KEYCODE_WAKEUP`, nor `androidtv_remote` deep links dismiss Google Backdrop—Android places the launched app's task directly underneath `DreamActivity` (above the previous app). When launching an app during screensaver, `_async_launch_package` sends `launch_app` via `POST /api/command` (awaiting `startActivity()`'s synchronous Binder completion so the target app is stacked directly under `DreamActivity`) and then sends `BACK` via `androidtv_remote` to dismiss `DreamActivity` straight into the target app without flashing the previous app.

### Volume Control over HDMI-ARC CEC
- **CEC 1.4 single-step limitation:** HDMI-CEC 1.4 has no absolute-volume opcode (only relative `<User Control Pressed>` Volume Up/Down), while CEC 2.0 `<Set Audio Volume Level>` requires Android 13+ TV firmware and receiver support. On CEC 1.4 ARC soundbars, calling `AudioManager.setStreamVolume(STREAM_MUSIC, target, 0)` optimistically writes `target` to Android's local stream index, transmits only a single CEC step, and ~`300–450 ms` later `HdmiControlService` overwrites the stream index back to `start ± 1` on `<Report Audio Status>`.
- **Pre-detection & open-loop stepping:** `MediaBridgeService` checks `Settings.Global` (`hdmi_control_enabled=1`, `hdmi_system_audio_control_enabled=1`) together with `AudioDeviceInfo.TYPE_HDMI_ARC` / `TYPE_HDMI_EARC` (via `getAudioDevicesForAttributes` on Android 13+ and `getDevices(GET_DEVICES_OUTPUTS)` on Android 8–12). Non-CEC outputs use a single `setStreamVolume(target, 0)` call; HDMI-ARC CEC outputs run an open-loop `repeat(abs(target - start))` of `adjustStreamVolume` paced at `325 ms` (just above AOSP `HdmiConfig.IRT_MS = 300 ms`, avoiding both `< 300 ms` `VolumeControlAction` coalescing and rollback-induced overshoot) with a `4 s` wall-clock cap (`VOLUME_STEP_MAX_DURATION_MS`). Any new volume/mute command cancels an in-progress sweep immediately.
- **Stream broadcast filtering:** OEMs such as Hisense link all 11 Android audio streams (`mSystemMusic: true`), firing 22 `VOLUME_CHANGED_ACTION` broadcasts per volume step. `MediaBridgeService` filters volume/mute broadcasts to `AudioManager.STREAM_MUSIC` and updates only `volume` in `currentSnapshot` (skipping `WatchNext` `ContentResolver` queries) to avoid saturating the Main `Looper`.

### Transport Controls
- **Fast-forward / rewind compatibility:** Streaming apps such as Peacock ignore `MEDIA_SKIP_FORWARD` / `MEDIA_SKIP_BACKWARD` (keycodes 272/273) and `MediaController.transportControls.fastForward()` / `rewind()`. The `androidtv_remote_plus.fast_forward` and `androidtv_remote_plus.rewind` services dispatch `MEDIA_FAST_FORWARD` / `MEDIA_REWIND` via the linked `androidtv_remote` entity instead.

### OEM Standby Killers & Disconnect Grace
- **Hisense standby behavior:** On Hisense Android TV / Google TV, `PowerVtImp` kills third-party processes `before wakeUp`, and `BootInterface` blocks `ActivityManager` from restarting them unless the app is whitelisted under **Self-launched applications** (`settings global allowed_self_launch_3rd_packages`) followed by a reboot. Rapid back-to-back standby cycles (<60 s uptime between kills) can still trigger Android's exponential service restart backoff (`1 s` → `4 s` → `16 s` → `64 s` → `256 s`).
- **Availability & Repairs monitoring:** Entities remain `available` during standby (`off`) and for a `15 s` disconnect grace window when `on`, preventing `unavailable` flashes during normal `off` → `on` wake reconnects (~1.5–2 s) and `on` → `off` races. If the bridge stays disconnected for more than `15 s` while the TV is `on`, both entities become `unavailable`, a `WARNING` is logged, and an auto-clearing Home Assistant Repairs issue (`bridge_disconnected`) is raised.
