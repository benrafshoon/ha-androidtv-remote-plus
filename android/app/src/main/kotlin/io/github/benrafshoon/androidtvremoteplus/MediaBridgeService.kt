package io.github.benrafshoon.androidtvremoteplus

import android.app.AppOpsManager
import android.app.Notification
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.time.Instant
import kotlin.math.abs
import kotlin.math.roundToInt

class MediaBridgeService : NotificationListenerService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var config: BridgeConfig
    private lateinit var tlsManager: TlsManager
    private lateinit var mdnsAdvertiser: MdnsAdvertiser
    private lateinit var audioManager: AudioManager
    private var usageStatsManager: UsageStatsManager? = null
    private var server: BridgeServer? = null
    private var sessionManager: MediaSessionManager? = null
    private var activeController: MediaController? = null
    private var artworkJob: Job? = null
    private var metadataClearJob: Job? = null
    private var visibilityRecheckJob: Job? = null
    private var appsBroadcastJob: Job? = null
    @Volatile
    private var volumeJob: Job? = null
    private var lastArtworkKey: String? = null
    private var metadataVersion: Long = 0L
    private var cachedWatchNextPackage: String? = null
    private var cachedWatchNextRows: List<WatchNextResolver.Row> = emptyList()
    private var watchNextRegistered: Boolean = false
    private var isDreaming: Boolean = false

    @Volatile
    private var currentSnapshot: BridgeSnapshot = BridgeSnapshot()

    @Volatile
    private var currentArtwork: ResolvedArtwork = ResolvedArtwork()

    private val sessionsListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            updateActiveController(mergeNotificationControllers(controllers.orEmpty()))
        }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) = refreshState()
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            metadataVersion++
            refreshState()
        }
        override fun onSessionDestroyed() = refreshActiveSessions(excludeToken = activeController?.sessionToken)
    }

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_DREAMING_STARTED -> isDreaming = true
                Intent.ACTION_DREAMING_STOPPED -> isDreaming = false
                "android.media.VOLUME_CHANGED_ACTION", "android.media.STREAM_MUTE_CHANGED_ACTION" -> {
                    val stream = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1)
                    if (stream != AudioManager.STREAM_MUSIC) return
                    publishVolumeOnly()
                    return
                }
            }
            refreshState()
        }
    }

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = scheduleAppsBroadcast()
    }

    private val watchNextObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            cachedWatchNextPackage = null
            refreshState()
        }
    }

    private val audioPlaybackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            if (activeController != null && currentSnapshot.state == PlaybackStatus.IDLE) {
                refreshState()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        config = BridgeConfig(this)
        tlsManager = TlsManager()
        mdnsAdvertiser = MdnsAdvertiser(this)
        audioManager = getSystemService(AudioManager::class.java)
        usageStatsManager = getSystemService(UsageStatsManager::class.java)
        sessionManager = getSystemService(MediaSessionManager::class.java)

        val bridgeServer = BridgeServer(
            sslContext = tlsManager.sslContext,
            config = config,
            deviceNameProvider = ::resolveDeviceName,
            snapshotProvider = { currentSnapshot },
            artworkProvider = { currentArtwork },
            appsProvider = ::queryLaunchableApps,
            appNameProvider = ::resolveInstalledAppName,
            onCommand = ::handleCommand
        )
        bridgeServer.start()
        server = bridgeServer
        advertiseMdns()

        val systemFilter = IntentFilter().apply {
            addAction("android.media.VOLUME_CHANGED_ACTION")
            addAction("android.media.STREAM_MUTE_CHANGED_ACTION")
            addAction(Intent.ACTION_DREAMING_STARTED)
            addAction(Intent.ACTION_DREAMING_STOPPED)
        }
        registerExportedReceiver(systemReceiver, systemFilter)

        val packageFilter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        registerExportedReceiver(packageReceiver, packageFilter)

        registerWatchNextObservers()
        audioManager.registerAudioPlaybackCallback(
            audioPlaybackCallback,
            Handler(Looper.getMainLooper())
        )

        activeInstance = this
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        val component = ComponentName(this, MediaBridgeService::class.java)
        try {
            sessionManager?.addOnActiveSessionsChangedListener(sessionsListener, component)
            refreshActiveSessions()
        } catch (_: SecurityException) {
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        try {
            sessionManager?.removeOnActiveSessionsChangedListener(sessionsListener)
        } catch (_: Exception) {
        }
        detachController()
        requestRebind(ComponentName(this, MediaBridgeService::class.java))
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (extractMediaSessionToken(sbn) != null) {
            refreshActiveSessions()
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (extractMediaSessionToken(sbn) != null || sbn?.packageName == activeController?.packageName) {
            refreshActiveSessions()
        }
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        try {
            sessionManager?.removeOnActiveSessionsChangedListener(sessionsListener)
        } catch (_: Exception) {
        }
        try {
            unregisterReceiver(systemReceiver)
        } catch (_: Exception) {
        }
        try {
            unregisterReceiver(packageReceiver)
        } catch (_: Exception) {
        }
        try {
            contentResolver.unregisterContentObserver(watchNextObserver)
        } catch (_: Exception) {
        }
        try {
            audioManager.unregisterAudioPlaybackCallback(audioPlaybackCallback)
        } catch (_: Exception) {
        }
        detachController()
        mdnsAdvertiser.stop()
        server?.stop()
        scope.cancel()
        super.onDestroy()
    }

    fun getStatusSummary(): ServiceStatus = ServiceStatus(
        port = server?.boundPort ?: -1,
        fingerprint = tlsManager.fingerprint,
        pairingCode = config.pairingCode,
        isPaired = config.isPaired,
        connectedClients = server?.connectedClientCount ?: 0
    )

    fun resetPairing() {
        config.resetPairing()
    }

    fun ensureWatchNextObserver() {
        if (registerWatchNextObservers()) {
            cachedWatchNextPackage = null
            refreshState()
        }
    }

    private fun registerExportedReceiver(receiver: BroadcastReceiver, filter: IntentFilter) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
    }

    private fun registerWatchNextObservers(): Boolean {
        if (watchNextRegistered) return false
        if (checkSelfPermission(PERMISSION_READ_TV_LISTINGS) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        var registered = false
        for (uri in listOf(WatchNextResolver.WATCH_NEXT_URI, WatchNextResolver.PREVIEW_URI)) {
            try {
                contentResolver.registerContentObserver(uri, true, watchNextObserver)
                registered = true
            } catch (_: Exception) {
            }
        }
        watchNextRegistered = registered
        return registered
    }

    private fun scheduleAppsBroadcast() {
        appsBroadcastJob?.cancel()
        appsBroadcastJob = scope.launch {
            delay(APPS_BROADCAST_DEBOUNCE_MS)
            val apps = withContext(Dispatchers.IO) { queryLaunchableApps() }
            server?.broadcastApps(apps)
        }
    }

    private fun advertiseMdns() {
        val port = server?.boundPort ?: return
        if (port <= 0) return
        mdnsAdvertiser.start(
            port = port,
            deviceId = config.deviceId,
            deviceName = resolveDeviceName(),
            fingerprint = tlsManager.fingerprint
        )
    }

    private fun refreshActiveSessions(excludeToken: MediaSession.Token? = null) {
        val component = ComponentName(this, MediaBridgeService::class.java)
        val controllers = try {
            sessionManager?.getActiveSessions(component).orEmpty()
        } catch (_: SecurityException) {
            emptyList()
        }
        updateActiveController(mergeNotificationControllers(controllers, excludeToken))
    }

    private fun extractMediaSessionToken(sbn: StatusBarNotification?): MediaSession.Token? {
        val extras = sbn?.notification?.extras ?: return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelable(Notification.EXTRA_MEDIA_SESSION, MediaSession.Token::class.java)
        } else {
            @Suppress("DEPRECATION")
            extras.getParcelable(Notification.EXTRA_MEDIA_SESSION)
        }
    }

    private fun safeActiveNotifications(): List<StatusBarNotification> = try {
        activeNotifications?.asList().orEmpty()
    } catch (_: Exception) {
        emptyList()
    }

    private fun hasActiveMediaNotification(token: MediaSession.Token): Boolean =
        safeActiveNotifications().any { extractMediaSessionToken(it) == token }

    private fun mergeNotificationControllers(
        active: List<MediaController>,
        excludeToken: MediaSession.Token? = null
    ): List<MediaController> {
        val merged = active.filter { it.sessionToken != excludeToken }.toMutableList()
        val seenTokens = merged.map { it.sessionToken }.toMutableSet()
        if (excludeToken != null) {
            seenTokens.add(excludeToken)
        }

        // Some system players (notably Google Cast / com.google.android.apps.mediashell)
        // call setActive(false) shortly after creating their MediaSession while continuing
        // to update PlaybackState and MediaMetadata via an ongoing MediaStyle notification.
        for (sbn in safeActiveNotifications()) {
            val token = extractMediaSessionToken(sbn) ?: continue
            if (!seenTokens.add(token)) continue
            val controller = if (activeController?.sessionToken == token) {
                activeController
            } else {
                try {
                    MediaController(this, token)
                } catch (_: Exception) {
                    null
                }
            }
            if (controller != null) {
                merged.add(controller)
            }
        }
        return merged
    }

    private fun updateActiveController(controllers: List<MediaController>) {
        val candidates = controllers.map { controller ->
            val pb = controller.playbackState
            SessionCandidate(
                id = controller.sessionToken,
                playbackState = pb?.state,
                lastUpdateTime = pb?.lastPositionUpdateTime ?: 0L
            )
        }
        val chosen = controllers.getOrNull(
            PlaybackMath.selectActiveSessionIndex(candidates, activeController?.sessionToken)
        )

        if (chosen?.sessionToken != activeController?.sessionToken) {
            detachController()
            activeController = chosen
            chosen?.registerCallback(controllerCallback)
        }
        refreshState()
    }

    private fun detachController() {
        artworkJob?.cancel()
        artworkJob = null
        metadataClearJob?.cancel()
        metadataClearJob = null
        visibilityRecheckJob?.cancel()
        visibilityRecheckJob = null
        lastArtworkKey = null
        try {
            activeController?.unregisterCallback(controllerCallback)
        } catch (_: Exception) {
        }
        activeController = null
    }

    private fun resolvePackageVisibility(targetPackage: String): UsageVisibility? {
        if (targetPackage.isEmpty() || !hasUsageStatsPermission(this)) return null
        val mgr = usageStatsManager ?: return null
        val now = System.currentTimeMillis()
        val usageEvents = try {
            mgr.queryEvents(now - USAGE_EVENTS_LOOKBACK_MS, now)
        } catch (_: Exception) {
            return null
        } ?: return null
        val events = ArrayList<UsageActivityEvent>()
        val event = UsageEvents.Event()
        while (usageEvents.hasNextEvent()) {
            usageEvents.getNextEvent(event)
            if (PlaybackMath.isTrackedUsageEvent(event.eventType)) {
                val pkg = event.packageName ?: continue
                events.add(UsageActivityEvent(event.eventType, pkg, event.className))
            }
        }
        return PlaybackMath.resolveAppVisibility(events, targetPackage)
    }

    private fun refreshState(
        scheduleVisibilityRecheck: Boolean = true,
        allowMetadataGrace: Boolean = true
    ) {
        val controller = activeController
        val volume = readVolumeState()

        if (controller == null) {
            metadataClearJob?.cancel()
            metadataClearJob = null
            visibilityRecheckJob?.cancel()
            visibilityRecheckJob = null
            cachedWatchNextPackage = null
            cachedWatchNextRows = emptyList()
            currentArtwork = ResolvedArtwork()
            publishSnapshot(
                BridgeSnapshot(
                    state = PlaybackStatus.IDLE,
                    dreaming = isDreaming,
                    volume = volume
                )
            )
            return
        }

        val packageName = controller.packageName.orEmpty()
        val appName = resolveInstalledAppName(packageName) ?: packageName.takeIf { it.isNotEmpty() }
        val pb = controller.playbackState
        val metadata = controller.metadata
        val positionMs = pb?.position?.takeIf { it != PlaybackState.PLAYBACK_POSITION_UNKNOWN && it >= 0L }
        val positionUpdatedAt = if (positionMs != null) Instant.now().toString() else null
        val previousAppStatus = if (packageName == currentSnapshot.appId) {
            currentSnapshot.state
        } else {
            PlaybackStatus.IDLE
        }
        val rawStatus = pb?.let { PlaybackMath.mapPlaybackState(it.state) }
            ?: previousAppStatus
        val hasMediaAudio = if (
            rawStatus == PlaybackStatus.PLAYING && previousAppStatus == PlaybackStatus.IDLE
        ) {
            hasActiveMediaAudio()
        } else {
            true
        }
        val status = PlaybackMath.normalizeStatus(
            status = rawStatus,
            hasMetadata = metadata != null,
            previousStatus = previousAppStatus,
            hasMediaAudio = hasMediaAudio
        )

        val rawTitle = extractTitle(metadata)
        val artist = extractArtist(metadata)
        val durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > 0L }

        val watchNextRows = if (packageName == cachedWatchNextPackage) {
            cachedWatchNextRows
        } else {
            WatchNextResolver.queryForPackage(contentResolver, packageName).also {
                cachedWatchNextPackage = packageName
                cachedWatchNextRows = it
            }
        }
        val matchedRow = WatchNextResolver.matchRow(watchNextRows, rawTitle, durationMs)

        val title = rawTitle ?: matchedRow?.episodeTitle ?: matchedRow?.title
        val seriesTitle = metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
            ?.takeIf { it.isNotBlank() && !it.equals(title, ignoreCase = true) }
            ?: matchedRow?.title?.takeIf {
                !it.equals(title, ignoreCase = true) &&
                    !title.orEmpty().contains(it, ignoreCase = true)
            }

        val upNext = watchNextRows
            .filter { it !== matchedRow }
            .take(5)
            .map {
                UpNextItem(
                    title = it.title,
                    episodeTitle = it.episodeTitle,
                    season = it.season,
                    episode = it.episode,
                    intentUri = it.intentUri
                )
            }

        val artSource = if (status == PlaybackStatus.IDLE) {
            ArtworkResolver.Source.None
        } else {
            ArtworkResolver.selectSource(
                metadata = metadata,
                watchNextPosterUri = matchedRow?.posterUri,
                packageName = packageName
            )
        }
        val artKey = when (artSource) {
            ArtworkResolver.Source.None -> "none"
            is ArtworkResolver.Source.UriSource -> "uri:${artSource.uri}"
            is ArtworkResolver.Source.AppIcon -> "icon:${artSource.packageName}"
            is ArtworkResolver.Source.EmbeddedBitmap -> "bmp:$metadataVersion"
        }
        val deferBlankMetadata = allowMetadataGrace && PlaybackMath.shouldDeferBlankMetadata(
            status = status,
            sameApp = packageName == currentSnapshot.appId,
            incomingTitle = title,
            incomingArtist = artist,
            incomingSeriesTitle = seriesTitle,
            incomingDurationMs = durationMs,
            hasIncomingArt = artSource != ArtworkResolver.Source.None,
            previous = currentSnapshot.nowPlaying
        )
        if (deferBlankMetadata) {
            if (metadataClearJob == null) {
                metadataClearJob = scope.launch {
                    delay(TRANSIENT_BLANK_METADATA_DELAY_MS)
                    metadataClearJob = null
                    refreshState(allowMetadataGrace = false)
                }
            }
        } else {
            metadataClearJob?.cancel()
            metadataClearJob = null
        }

        val visibility = resolvePackageVisibility(packageName)
        if (visibility?.pendingStopCheck == true) {
            if (scheduleVisibilityRecheck) {
                visibilityRecheckJob?.cancel()
                visibilityRecheckJob = scope.launch {
                    delay(VISIBILITY_STOP_RECHECK_DELAY_MS)
                    refreshState(scheduleVisibilityRecheck = false)
                }
            }
        } else {
            visibilityRecheckJob?.cancel()
            visibilityRecheckJob = null
        }

        val prev = currentSnapshot.nowPlaying
        val nowPlaying = if (deferBlankMetadata) {
            NowPlaying(
                title = prev.title,
                artist = prev.artist,
                seriesTitle = prev.seriesTitle,
                season = prev.season,
                episode = prev.episode,
                durationMs = durationMs ?: prev.durationMs,
                positionMs = positionMs,
                positionUpdatedAt = positionUpdatedAt,
                supportedActions = pb?.actions ?: 0L,
                artHash = prev.artHash
            )
        } else {
            val preservedArtHash = when {
                artSource == ArtworkResolver.Source.None -> null
                packageName == currentSnapshot.appId -> prev.artHash
                else -> null
            }
            NowPlaying(
                title = title,
                artist = artist,
                seriesTitle = seriesTitle,
                season = matchedRow?.season,
                episode = matchedRow?.episode,
                durationMs = durationMs,
                positionMs = positionMs,
                positionUpdatedAt = positionUpdatedAt,
                supportedActions = pb?.actions ?: 0L,
                artHash = preservedArtHash
            )
        }

        val snapshot = BridgeSnapshot(
            state = status,
            appId = packageName.takeIf { it.isNotEmpty() },
            appName = appName,
            dreaming = isDreaming,
            hasNotification = hasActiveMediaNotification(controller.sessionToken),
            appVisible = visibility?.visible,
            nowPlaying = nowPlaying,
            volume = volume,
            upNext = upNext
        )
        publishSnapshot(snapshot)

        if (!deferBlankMetadata && artKey != lastArtworkKey) {
            lastArtworkKey = artKey
            artworkJob?.cancel()
            if (artSource == ArtworkResolver.Source.None) {
                artworkJob = null
                currentArtwork = ResolvedArtwork()
            } else {
                artworkJob = scope.launch {
                    val resolved = ArtworkResolver.resolve(this@MediaBridgeService, artSource)
                    currentArtwork = resolved
                    val updated = currentSnapshot.copy(
                        nowPlaying = currentSnapshot.nowPlaying.copy(artHash = resolved.hash)
                    )
                    publishSnapshot(updated)
                }
            }
        }
    }

    private fun publishSnapshot(snapshot: BridgeSnapshot) {
        if (snapshot == currentSnapshot) return
        currentSnapshot = snapshot
        server?.broadcastState(snapshot)
    }

    private fun handleCommand(cmd: JSONObject): Boolean {
        val action = cmd.optString("action", "")

        return when (action) {
            "seek_to" -> {
                val posMs = cmd.optLong("position_ms", -1L)
                val controls = activeController?.transportControls
                if (posMs < 0L || controls == null) false else {
                    controls.seekTo(posMs)
                    true
                }
            }
            "volume_set" -> {
                val level = cmd.optDouble("level", -1.0)
                if (level !in 0.0..1.0) false else {
                    val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val target = (level * maxVol).roundToInt().coerceIn(0, maxVol)
                    scope.launch { startVolumeSet(target) }
                    true
                }
            }
            "volume_up" -> adjustVolume(AudioManager.ADJUST_RAISE)
            "volume_down" -> adjustVolume(AudioManager.ADJUST_LOWER)
            "volume_mute" -> adjustVolume(
                if (cmd.optBoolean("muted")) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
            )
            "start_screensaver" -> launchComponent("com.android.systemui", "com.android.systemui.Somnambulator")
            "refresh_state" -> {
                scope.launch { refreshState() }
                true
            }
            "launch_app" -> launchPackage(cmd.optString("package", ""))
            "launch_activity" -> launchComponent(cmd.optString("package", ""), cmd.optString("class", ""))
            "launch_intent_uri" -> launchIntentUri(cmd.optString("intent_uri", ""))
            else -> false
        }
    }

    private fun launchPackage(packageName: String): Boolean {
        if (packageName.isEmpty()) return false
        val intent = packageManager.getLeanbackLaunchIntentForPackage(packageName)
            ?: packageManager.getLaunchIntentForPackage(packageName)
            ?: return false
        return startActivityIntent(intent)
    }

    private fun launchComponent(packageName: String, className: String): Boolean {
        if (packageName.isEmpty() || className.isEmpty()) return false
        val intent = Intent(Intent.ACTION_MAIN).apply {
            component = ComponentName(packageName, className)
        }
        return startActivityIntent(intent)
    }

    private fun launchIntentUri(uriString: String): Boolean {
        if (uriString.isEmpty()) return false
        return try {
            startActivityIntent(Intent.parseUri(uriString, Intent.URI_INTENT_SCHEME))
        } catch (_: Exception) {
            false
        }
    }

    private fun startActivityIntent(intent: Intent): Boolean {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun adjustVolume(direction: Int): Boolean {
        volumeJob?.cancel()
        volumeJob = null
        audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0)
        publishVolumeOnly()
        return true
    }

    private fun publishVolumeOnly() {
        publishSnapshot(currentSnapshot.copy(volume = readVolumeState()))
    }

    private fun isHdmiArcCecActive(): Boolean {
        val cecEnabled = Settings.Global.getInt(contentResolver, "hdmi_control_enabled", 0) == 1
        val systemAudioEnabled = Settings.Global.getInt(
            contentResolver,
            "hdmi_system_audio_control_enabled",
            0
        ) == 1
        if (!cecEnabled || !systemAudioEnabled) return false

        val outputs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            audioManager.getAudioDevicesForAttributes(MEDIA_AUDIO_ATTRIBUTES)
        } else {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).asList()
        }
        return outputs.any { device ->
            device.type == AudioDeviceInfo.TYPE_HDMI_ARC ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    device.type == AudioDeviceInfo.TYPE_HDMI_EARC)
        }
    }

    private fun startVolumeSet(target: Int) {
        volumeJob?.cancel()
        volumeJob = null
        val start = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (start == target) {
            publishVolumeOnly()
            return
        }
        if (!isHdmiArcCecActive()) {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            publishVolumeOnly()
            return
        }
        val direction = if (target > start) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
        val steps = abs(target - start)
        volumeJob = scope.launch {
            withTimeoutOrNull(VOLUME_STEP_MAX_DURATION_MS) {
                repeat(steps) { i ->
                    audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0)
                    if (i + 1 < steps) delay(VOLUME_CEC_STEP_DELAY_MS)
                }
            }
            publishVolumeOnly()
        }
    }

    private fun hasActiveMediaAudio(): Boolean =
        audioManager.isMusicActive ||
            audioManager.activePlaybackConfigurations.any {
                it.audioAttributes.usage == AudioAttributes.USAGE_MEDIA
            }

    private fun readVolumeState(): VolumeState {
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val level = if (maxVol > 0) curVol.toFloat() / maxVol else 0f
        val muted = audioManager.isStreamMute(AudioManager.STREAM_MUSIC)
        return VolumeState(level = level, muted = muted)
    }

    private fun resolveDeviceName(): String {
        val globalName = Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME)
        return globalName?.takeIf { it.isNotBlank() } ?: Build.MODEL
    }

    private fun resolveInstalledAppName(packageName: String): String? {
        if (packageName.isEmpty()) return null
        return try {
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getApplicationInfo(packageName, 0)
            }
            packageManager.getApplicationLabel(appInfo).toString().takeIf { it.isNotBlank() }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
    }

    private fun queryLaunchableApps(): List<AppEntry> {
        val seen = linkedMapOf<String, String>()
        for (category in listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)) {
            val queryIntent = Intent(Intent.ACTION_MAIN).addCategory(category)
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.queryIntentActivities(queryIntent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryIntentActivities(queryIntent, 0)
            }
            for (info in resolved) {
                val pkg = info.activityInfo?.packageName ?: continue
                if (pkg == packageName || pkg in seen) continue
                val label = info.loadLabel(packageManager)?.toString()?.takeIf { it.isNotBlank() } ?: pkg
                seen[pkg] = label
            }
        }
        return seen.entries
            .map { AppEntry(it.key, it.value) }
            .sortedBy { it.name.lowercase() }
    }

    private fun extractTitle(metadata: MediaMetadata?): String? {
        if (metadata == null) return null
        return metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)?.takeIf { it.isNotBlank() }
            ?: metadata.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }
    }

    private fun extractArtist(metadata: MediaMetadata?): String? =
        metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }

    data class ServiceStatus(
        val port: Int,
        val fingerprint: String,
        val pairingCode: String,
        val isPaired: Boolean,
        val connectedClients: Int
    )

    companion object {
        // Hard wall-clock cap for a single volume_set CEC stepping sweep so an accidental
        // large jump (e.g. to 100%) stops promptly and reports the actual stopped level.
        private const val VOLUME_STEP_MAX_DURATION_MS = 4_000L

        private const val USAGE_EVENTS_LOOKBACK_MS = 6L * 60L * 60L * 1000L
        private const val VISIBILITY_STOP_RECHECK_DELAY_MS = 2_500L
        private const val TRANSIENT_BLANK_METADATA_DELAY_MS = 100L
        private const val APPS_BROADCAST_DEBOUNCE_MS = 500L
        internal const val PERMISSION_READ_TV_LISTINGS = "android.permission.READ_TV_LISTINGS"

        // Inter-step pacing delay for open-loop HDMI-ARC CEC adjustStreamVolume() sweeps.
        // Sits just above AOSP HdmiConfig.IRT_MS (300 ms); benchmarked 50-400 ms on Hisense
        // Android 11 + Samsung ARC soundbar: <=250 ms drops 1-2/5 steps, 300 ms drops 1/7 on
        // longer sweeps, 325 ms delivered 6/6 steps with 0 drops (up to 13 steps within 4 s).
        private const val VOLUME_CEC_STEP_DELAY_MS = 325L

        private val MEDIA_AUDIO_ATTRIBUTES = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        @Volatile
        var activeInstance: MediaBridgeService? = null
            private set

        fun hasUsageStatsPermission(context: Context): Boolean {
            val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName
                )
            }
            return mode == AppOpsManager.MODE_ALLOWED
        }
    }
}
