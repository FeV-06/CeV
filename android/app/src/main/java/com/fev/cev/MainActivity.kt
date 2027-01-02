package com.fev.cev

import android.Manifest
import android.animation.ValueAnimator
import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.service.quicksettings.TileService
import android.view.HapticFeedbackConstants
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.fev.cev.data.*
import com.fev.cev.nativecore.NativeCore
import com.fev.cev.nativecore.NiriActions
import com.fev.cev.service.CeVKeepAliveService
import com.fev.cev.service.CeVTileService
import com.fev.cev.ui.components.MediaStrip
import com.fev.cev.ui.screens.ConnectSheet
import com.fev.cev.ui.screens.KeyboardScreen
import com.fev.cev.ui.screens.NiriDeckScreen
import com.fev.cev.ui.screens.OnboardingScreen
import com.fev.cev.ui.screens.TrackpadScreen
import com.fev.cev.ui.theme.CeVColors
import com.fev.cev.ui.theme.CeVIcons
import com.fev.cev.ui.theme.CeVTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.atomic.AtomicBoolean

private enum class CeVTab {
    TRACKPAD,
    KEYBOARD,
    NIRI,
    DISPLAY,
}

@Stable
private class CeVTelemetryState {
    var rttMs by mutableStateOf<Double?>(null)
    var niriSnapshot by mutableStateOf(NiriSnapshot())
    var mediaSnapshot by mutableStateOf(MediaSnapshot())
    var activeWindowId by mutableLongStateOf(0L)
    var liveBuffers by mutableStateOf<Map<Long, LiveTextState>>(emptyMap())

    val activeLiveText: LiveTextState
        get() = liveBuffers[activeWindowId] ?: LiveTextState()

    fun updateLiveText(next: LiveTextState) {
        val updated = liveBuffers.toMutableMap()
        updated[activeWindowId] = next
        if (updated.size > 24) {
            val oldest = updated.keys.firstOrNull { it != activeWindowId }
            if (oldest != null) updated.remove(oldest)
        }
        liveBuffers = updated
    }
}

class MainActivity : ComponentActivity() {
    private var wifiLock: WifiManager.WifiLock? = null
    private var maxRefreshModeId: Int = 0
    private var currentHighHz: Boolean? = null
    private var currentKeepScreenOn: Boolean? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        detectMaxRefreshMode()
        initLowLatencyWifiLock()
        setContent {
            CeVRoot(activity = this)
        }
    }

    private fun detectMaxRefreshMode() {
        val disp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay
        } ?: return
        val current = disp.mode
        val best = disp.supportedModes
            .filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
            .maxByOrNull { it.refreshRate }
        if (best != null && best.refreshRate > 65f) {
            maxRefreshModeId = best.modeId
        }
    }

    fun setHighRefreshRate(high: Boolean) {
        if (currentHighHz == high) return
        currentHighHz = high
        val targetModeId = if (high && maxRefreshModeId != 0) maxRefreshModeId else 0
        if (window.attributes.preferredDisplayModeId != targetModeId) {
            window.attributes = window.attributes.apply {
                preferredDisplayModeId = targetModeId
            }
        }
    }

    fun setKeepScreenOn(enabled: Boolean) {
        if (currentKeepScreenOn == enabled) return
        currentKeepScreenOn = enabled
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun initLowLatencyWifiLock() {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wm.createWifiLock(mode, "CeV:LowLatency").apply {
            setReferenceCounted(false)
        }
    }

    fun setLowLatencyWifiLock(enabled: Boolean) {
        runCatching {
            val lock = wifiLock ?: return
            if (enabled) {
                if (!lock.isHeld) lock.acquire()
            } else {
                if (lock.isHeld) lock.release()
            }
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        NativeCore.notifyUserActivity()
    }

    override fun onPause() {
        super.onPause()
        setLowLatencyWifiLock(false)
        setHighRefreshRate(false)
        NativeCore.nativeReleaseAll()
    }

    override fun onDestroy() {
        super.onDestroy()
        setLowLatencyWifiLock(false)
    }
}

@Composable
private fun CeVRoot(activity: MainActivity) {
    val view = LocalView.current
    val context = view.context
    val prefs = remember { CeVPreferences(context) }
    val scope = rememberCoroutineScope()
    val telemetry = remember { CeVTelemetryState() }

    var savedHosts by remember { mutableStateOf(prefs.loadHosts()) }
    var settings by remember { mutableStateOf(prefs.loadSettings()) }
    var showOnboarding by remember { mutableStateOf(!prefs.isOnboardingCompleted()) }
    var activeTab by remember { mutableStateOf(CeVTab.TRACKPAD) }
    var showConnectSheet by remember { mutableStateOf(false) }
    var showMediaStrip by remember { mutableStateOf(false) }
    var imeVisible by remember { mutableStateOf(false) }
    var mods by remember { mutableStateOf(StickyMods()) }
    var trackpadActive by remember { mutableStateOf(false) }

    var isConnected by remember { mutableStateOf(false) }
    var isConnecting by remember { mutableStateOf(false) }
    var manualDisconnect by remember { mutableStateOf(false) }
    var idleDisconnected by remember { mutableStateOf(false) }
    var isForeground by remember { mutableStateOf(true) }
    var activeHost by remember { mutableStateOf<SavedHost?>(prefs.loadLastHost()) }
    var connectedHostId by remember { mutableStateOf<String?>(null) }
    var displayFullscreen by remember { mutableStateOf(false) }
    val insetsController = remember(view) { WindowCompat.getInsetsController(activity.window, view) }
    DisposableEffect(displayFullscreen) {
        if (displayFullscreen) {
            insetsController.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            insetsController.show(WindowInsetsCompat.Type.systemBars())
        }
        onDispose { insetsController.show(WindowInsetsCompat.Type.systemBars()) }
    }
    LaunchedEffect(activeTab) { if (activeTab != CeVTab.DISPLAY) displayFullscreen = false }
    LaunchedEffect(isConnected) { if (!isConnected) displayFullscreen = false }
    LaunchedEffect(showConnectSheet) { if (showConnectSheet) displayFullscreen = false }
    BackHandler(enabled = displayFullscreen) { displayFullscreen = false }
    val couch = remember(connectedHostId) { com.fev.cev.ui.screens.CouchState(scope) }
    val showCouch = isConnected && isForeground && !showConnectSheet &&
        (activeTab == CeVTab.TRACKPAD || activeTab == CeVTab.DISPLAY)
    DisposableEffect(couch, showCouch) {
        if (showCouch) couch.attach()
        onDispose { couch.detach() }
    }
    val latestCouch by rememberUpdatedState(couch)
    var activeHostLabel by remember { mutableStateOf<String?>(activeHost?.name) }
    var transportLabel by remember { mutableStateOf("") }
    var connectError by remember { mutableStateOf<String?>(null) }

    val wakeChannel = remember { Channel<Unit>(Channel.CONFLATED) }
    val reconnectSignal = remember { Channel<Unit>(Channel.CONFLATED) }
    val wakeArmed = remember { AtomicBoolean(false) }

    fun updateSettings(next: CeVSettings) {
        NativeCore.notifyUserActivity()
        settings = next
        prefs.saveSettings(next)
    }

    // Arm Rust action queue whenever auto-reconnect is allowed
    LaunchedEffect(manualDisconnect, activeHost, idleDisconnected, isConnected) {
        val canAuto = !manualDisconnect && activeHost != null
        NativeCore.nativeSetAutoQueue(canAuto)
        wakeArmed.set(canAuto && (idleDisconnected || !isConnected))
    }

    // Hook NativeCore user activity -> wake idle disconnect & trigger immediate reconnect (zero overhead while connected)
    DisposableEffect(Unit) {
        NativeCore.onUserActivity = {
            if (wakeArmed.get()) {
                wakeChannel.trySend(Unit)
            }
        }
        onDispose {
            NativeCore.onUserActivity = null
        }
    }

    LaunchedEffect(Unit) {
        for (ignored in wakeChannel) {
            if (!manualDisconnect && activeHost != null) {
                if (idleDisconnected) {
                    idleDisconnected = false
                } else if (!isConnected && isForeground) {
                    reconnectSignal.trySend(Unit)
                }
            }
        }
    }

    // Smart Keep Screen On: active only while foregrounded and not idle-disconnected
    LaunchedEffect(settings.keepScreenOn, isForeground, idleDisconnected, isConnected, isConnecting) {
        val keepOn = settings.keepScreenOn && isForeground && !idleDisconnected && (isConnected || isConnecting)
        activity.setKeepScreenOn(keepOn)
    }

    // Low-latency WifiLock: held ONLY while foregrounded and connected/connecting
    LaunchedEffect(isForeground, isConnected, isConnecting) {
        activity.setLowLatencyWifiLock(isForeground && (isConnected || isConnecting))
    }

    // Adaptive Display Refresh Rate: 120Hz only during active Trackpad/Gyro or a live desktop stream
    val displaySessionActive = com.fev.cev.ui.screens.DisplayFrames.sessionActive
    LaunchedEffect(isForeground, settings.adaptiveRefreshRate, activeTab, trackpadActive, showConnectSheet, idleDisconnected, displaySessionActive) {
        val wantHighHz = isForeground && !idleDisconnected && !showConnectSheet && (
            if (settings.adaptiveRefreshRate) {
                (activeTab == CeVTab.TRACKPAD && trackpadActive) ||
                    (activeTab == CeVTab.DISPLAY && displaySessionActive)
            } else {
                true
            }
        )
        activity.setHighRefreshRate(wantHighHz)
    }

    // Apply Orientation Lock mode (0=Auto, 1=Portrait, 2=Landscape)
    LaunchedEffect(settings.orientationMode) {
        activity.requestedOrientation = when (settings.orientationMode) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT
            2 -> ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    // Refresh Quick Settings tile state when connection changes
    LaunchedEffect(isConnected) {
        runCatching {
            TileService.requestListeningState(
                context,
                ComponentName(context, CeVTileService::class.java),
            )
        }
    }

    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }

    // Keep-alive foreground service: started while foregrounded (no WifiLock), runs 30s grace timer on ON_STOP
    LaunchedEffect(isConnected, settings.keepAliveService, isForeground, activeHostLabel, transportLabel) {
        if (isConnected && settings.keepAliveService) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !prefs.wasNotifPrompted() &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                prefs.markNotifPrompted()
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (isForeground) {
                CeVKeepAliveService.start(
                    context = context,
                    hostLabel = activeHostLabel ?: "Desktop",
                    transport = transportLabel,
                )
            }
        } else {
            CeVKeepAliveService.stop(context)
        }
    }

    suspend fun connectToSuspend(host: SavedHost): Boolean {
        if (isConnecting) return false
        isConnecting = true
        manualDisconnect = false
        idleDisconnected = false
        CeVKeepAliveService.manualDisconnectRequested.set(false)
        CeVKeepAliveService.idleDisconnectedByService.set(false)
        activeHost = host
        activeHostLabel = host.name
        connectError = null
        NativeCore.nativeSetAutoQueue(true)
        return try {
            val clientName = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
            val rawCandidates = buildList {
                add(host.host)
                for (fb in host.fallbackHosts) {
                    if (fb != host.host && fb !in this) add(fb)
                }
            }
            // Always try LAN (same-subnet non-VPN first, then other private RFC1918)
            // before falling back to Tailscale (100.64.0.0/10), even if a prior session
            // connected via Tailscale.
            val candidates = com.fev.cev.data.orderHostCandidates(rawCandidates, context)
            var lastErr = "Connect failed"
            for (candIp in candidates) {
                val candTcpOnly = if (candIp == host.host) host.tcpOnly else (candIp == "127.0.0.1")
                val resRaw = withContext(Dispatchers.IO) {
                    NativeCore.nativeConnect(candIp, host.port, host.pskHex, candTcpOnly, clientName)
                }
                val obj = runCatching { cevJson.parseToJsonElement(resRaw).jsonObject }.getOrNull()
                val ok = obj?.get("ok")?.jsonPrimitive?.content == "true"
                if (ok) {
                    // Keep activeHost.host as the actually connected IP (so DisplayScreen sees
                    // LAN vs Tailscale accurately), and preserve LAN-first order on saved prefs.
                    val workingHost = host.copy(
                        host = candIp,
                        tcpOnly = candTcpOnly,
                        fallbackHosts = candidates.filter { it != candIp },
                    )
                    val savedOrderHost = host.copy(
                        host = candidates.first(),
                        tcpOnly = if (candidates.first() == host.host) host.tcpOnly else (candidates.first() == "127.0.0.1"),
                        fallbackHosts = candidates.drop(1),
                    )
                    activeHost = workingHost
                    isConnected = true
                    connectedHostId = workingHost.id
                    activeHostLabel = workingHost.name
                    transportLabel = if (workingHost.tcpOnly) "USB TCP" else "UDP+TCP"
                    prefs.saveLastHostId(savedOrderHost.id)
                    prefs.saveLastHost(savedOrderHost)
                    showConnectSheet = false
                    NativeCore.notifyUserActivity()
                    if (!isForeground) {
                        withContext(Dispatchers.IO) { NativeCore.nativeSendClientState(false) }
                    }
                    return true
                }
                lastErr = obj?.get("error")?.jsonPrimitive?.content ?: "Connect failed"
            }
            isConnected = false
            connectedHostId = null
            connectError = lastErr
            false
        } finally {
            isConnecting = false
        }
    }

    fun connectTo(host: SavedHost) {
        if (activeHost?.id != host.id) {
            NativeCore.nativeClearPendingActions()
            telemetry.rttMs = null
            telemetry.niriSnapshot = NiriSnapshot()
            telemetry.mediaSnapshot = MediaSnapshot()
            telemetry.activeWindowId = 0L
        }
        manualDisconnect = false
        idleDisconnected = false
        activeHost = host
        activeHostLabel = host.name
        NativeCore.notifyUserActivity()
        scope.launch {
            while (isConnecting) delay(50)
            if (!isConnected || connectedHostId != host.id) {
                connectToSuspend(host)
            }
        }
    }

    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    isForeground = true
                    NativeCore.notifyUserActivity()
                    NativeCore.nativeWakeEventPoller()
                }
                Lifecycle.Event.ON_RESUME -> {
                    isForeground = true
                    NativeCore.notifyUserActivity()
                    if (CeVKeepAliveService.manualDisconnectRequested.getAndSet(false)) {
                        manualDisconnect = true
                        idleDisconnected = false
                        isConnected = false
                        connectedHostId = null
                        telemetry.rttMs = null
                    } else if (CeVKeepAliveService.idleDisconnectedByService.getAndSet(false)) {
                        idleDisconnected = false
                        isConnected = false
                        connectedHostId = null
                        telemetry.rttMs = null
                        reconnectSignal.trySend(Unit)
                    } else if (isConnected) {
                        CeVKeepAliveService.cancelBackgroundGrace(context)
                        scope.launch(Dispatchers.IO) {
                            NativeCore.nativeSendClientState(true)
                            NativeCore.nativeProbeTcp()
                        }
                    } else if (!manualDisconnect) {
                        idleDisconnected = false
                        reconnectSignal.trySend(Unit)
                    }
                }
                Lifecycle.Event.ON_STOP -> {
                    isForeground = false
                    trackpadActive = false
                    activity.setLowLatencyWifiLock(false)
                    activity.setHighRefreshRate(false)
                    activity.setKeepScreenOn(false)
                    NativeCore.nativeReleaseAll()
                    if (isConnected) {
                        scope.launch(Dispatchers.IO) {
                            NativeCore.nativeSendClientState(false)
                        }
                        if (settings.keepAliveService && settings.idleDisconnectSecs > 0) {
                            CeVKeepAliveService.enterBackgroundGrace(context, settings.idleDisconnectSecs)
                        } else if (!settings.keepAliveService) {
                            idleDisconnected = true
                            isConnected = false
                            connectedHostId = null
                            telemetry.rttMs = null
                            scope.launch(Dispatchers.IO) {
                                NativeCore.nativeDisconnectIdle()
                                NativeCore.nativeWakeEventPoller()
                            }
                        }
                    } else {
                        NativeCore.nativeWakeEventPoller()
                    }
                }
                else -> {}
            }
        }
        activity.lifecycle.addObserver(observer)
        onDispose {
            activity.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(Unit) {
        val target = activeHost ?: prefs.loadLastHost()
        if (!showOnboarding && target == null) {
            showConnectSheet = true
        }
    }

    // Foreground 30s idle disconnect monitor (1 wakeup at deadline, zero polling)
    LaunchedEffect(isConnected, isForeground, settings.idleDisconnectSecs) {
        val idleSecs = settings.idleDisconnectSecs
        if (!isConnected || !isForeground || idleSecs <= 0) return@LaunchedEffect
        val timeoutMs = idleSecs * 1000L
        var pausedByDisplay = false
        while (isActive && isConnected && isForeground) {
            // A live remote desktop is active use, not idleness: keep the session up while the viewer runs.
            if (com.fev.cev.ui.screens.DisplayFrames.sessionActive) {
                pausedByDisplay = true
                delay(500L)
                continue
            }
            if (pausedByDisplay) {
                pausedByDisplay = false
                NativeCore.notifyUserActivity()
            }
            val elapsed = SystemClock.elapsedRealtime() - NativeCore.lastActivityElapsedMs
            val remaining = timeoutMs - elapsed
            if (remaining <= 0L) {
                idleDisconnected = true
                isConnected = false
                connectedHostId = null
                telemetry.rttMs = null
                trackpadActive = false
                withContext(Dispatchers.IO) {
                    NativeCore.nativeReleaseAll()
                    NativeCore.nativeDisconnectIdle()
                    NativeCore.nativeWakeEventPoller()
                }
                break
            }
            delay(remaining.coerceAtLeast(250L))
        }
    }

    // Auto-reconnect whenever foregrounded, armed, and not idle-disconnected
    LaunchedEffect(isConnected, manualDisconnect, idleDisconnected, isForeground, activeHost) {
        if (isConnected || manualDisconnect || idleDisconnected || !isForeground) return@LaunchedEffect
        val target = activeHost ?: prefs.loadLastHost() ?: return@LaunchedEffect
        val backoffs = longArrayOf(0L, 500L, 1000L, 2000L, 5000L, 10000L, 15000L, 30000L)
        var attempt = 0
        while (isActive && !isConnected && !manualDisconnect && !idleDisconnected && isForeground) {
            val waitMs = backoffs[attempt.coerceAtMost(backoffs.lastIndex)]
            if (waitMs > 0L) {
                val woken = withTimeoutOrNull(waitMs) { reconnectSignal.receive() } != null
                if (woken) {
                    attempt = 0
                    continue
                }
            }
            if (!isActive || isConnected || manualDisconnect || idleDisconnected || !isForeground) break
            if (connectToSuspend(target)) break
            attempt++
        }
    }

    // Event poller: runs only while foregrounded or connected (0 background wakeups once idle-disconnected)
    LaunchedEffect(isForeground, isConnected) {
        if (!isForeground && !isConnected) return@LaunchedEffect
        while (isActive && (isForeground || isConnected)) {
            val raw = withContext(Dispatchers.IO) { NativeCore.nativePollEvent(15_000) }
            if (raw != null) {
                // Parse off the main thread: display_frame chunks are ~32k chars each.
                val obj = withContext(Dispatchers.Default) {
                    runCatching { cevJson.parseToJsonElement(raw).jsonObject }.getOrNull()
                }
                when (obj?.get("type")?.jsonPrimitive?.content) {
                    "connected" -> {
                        isConnected = true
                        idleDisconnected = false
                        transportLabel = obj["transport"]?.jsonPrimitive?.content.orEmpty()
                    }
                    "disconnected" -> {
                        val reason = obj["reason"]?.jsonPrimitive?.content.orEmpty()
                        isConnected = false
                        connectedHostId = null
                        telemetry.rttMs = null
                        if (reason == "manual" || CeVKeepAliveService.manualDisconnectRequested.getAndSet(false)) {
                            manualDisconnect = true
                            idleDisconnected = false
                            telemetry.niriSnapshot = NiriSnapshot()
                            telemetry.mediaSnapshot = MediaSnapshot()
                            telemetry.activeWindowId = 0L
                        } else if (reason == "idle" || CeVKeepAliveService.idleDisconnectedByService.getAndSet(false)) {
                            idleDisconnected = true
                        }
                    }
                    "rtt" -> {
                        val us = obj["us"]?.jsonPrimitive?.content?.toLongOrNull()
                        if (us != null) telemetry.rttMs = us / 1000.0
                    }
                    "niri" -> {
                        val st = obj["state"]?.toString()
                        if (st != null) {
                            runCatching { cevJson.decodeFromString<NiriSnapshot>(st) }
                                .onSuccess {
                                    telemetry.niriSnapshot = it
                                    val newWinId = it.focusedWindow?.id ?: 0L
                                    if (newWinId != telemetry.activeWindowId) {
                                        telemetry.activeWindowId = newWinId
                                    }
                                }
                        }
                    }
                    "media" -> {
                        val st = obj["state"]?.toString()
                        if (st != null) {
                            runCatching { cevJson.decodeFromString<MediaSnapshot>(st) }
                                .onSuccess { telemetry.mediaSnapshot = it }
                        }
                    }
                    "text_sync" -> {
                        val payload = obj["state"]?.jsonObject
                        if (payload != null && payload["kind"]?.jsonPrimitive?.content in setOf("couch", "lens")) {
                            runCatching { latestCouch.receive(payload) }
                            continue
                        }
                        obj["state"]?.let { state ->
                            runCatching { com.fev.cev.ui.screens.DisplayFrames.receive(state.jsonObject) }
                        }
                        val st = obj["state"]?.toString()
                        if (st != null) {
                            runCatching { cevJson.decodeFromString<TextSyncEvent>(st) }
                                .onSuccess { ev ->
                                    val targetId = if (ev.windowId != 0L) ev.windowId else telemetry.activeWindowId
                                    when (ev.kind) {
                                        "desync" -> {
                                            val cur = telemetry.liveBuffers[targetId] ?: LiveTextState()
                                            if (cur.text.isNotEmpty()) {
                                                telemetry.liveBuffers = telemetry.liveBuffers + (targetId to cur.markDesynced())
                                            }
                                        }
                                        "pull" -> {
                                            if (ev.ok) {
                                                val normalized = ev.text.replace("\r\n", "\n").replace('\r', '\n')
                                                val trimmed = if (normalized.length > 400) {
                                                    val drop = normalized.length - 400
                                                    val safeDrop = if (Character.isLowSurrogate(normalized[drop])) drop + 1 else drop
                                                    normalized.substring(safeDrop)
                                                } else {
                                                    normalized
                                                }
                                                telemetry.liveBuffers = telemetry.liveBuffers + (
                                                    targetId to LiveTextState(
                                                        text = trimmed,
                                                        cursor = trimmed.length,
                                                        desynced = false,
                                                        statusNote = null,
                                                    )
                                                )
                                            } else {
                                                val cur = telemetry.liveBuffers[targetId] ?: LiveTextState()
                                                telemetry.liveBuffers = telemetry.liveBuffers + (
                                                    targetId to cur.copy(statusNote = ev.error ?: "Pull failed")
                                                )
                                            }
                                        }
                                    }
                                }
                        }
                    }
                }
            } else {
                val alive = withContext(Dispatchers.IO) { NativeCore.nativeIsConnected() }
                if (!alive && isConnected) {
                    isConnected = false
                    connectedHostId = null
                    telemetry.rttMs = null
                    if (CeVKeepAliveService.manualDisconnectRequested.getAndSet(false)) {
                        manualDisconnect = true
                    } else if (CeVKeepAliveService.idleDisconnectedByService.getAndSet(false)) {
                        idleDisconnected = true
                    }
                }
            }
        }
    }

    // Ping loop: foreground-only, 5s steady-state (2s only while probing UDP fallback recovery)
    LaunchedEffect(isConnected, isForeground, transportLabel) {
        if (!isConnected || !isForeground) return@LaunchedEffect
        while (isActive && isConnected && isForeground) {
            val intervalMs = if (transportLabel.contains("fallback", ignoreCase = true)) 2000L else 5000L
            delay(intervalMs)
            if (!isActive || !isConnected || !isForeground) break
            withContext(Dispatchers.IO) { NativeCore.nativePing() }
        }
    }

    LaunchedEffect(settings.amoledMode) {
        activity.window.decorView.setBackgroundColor(
            if (settings.amoledMode) android.graphics.Color.BLACK else 0xFF0C0A09.toInt(),
        )
    }

    val animatorsEnabled = remember { ValueAnimator.areAnimatorsEnabled() }
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val density = LocalDensity.current

    CeVTheme(amoled = settings.amoledMode) {
        if (showOnboarding) {
            OnboardingScreen(
                savedHosts = savedHosts,
                settings = settings,
                isConnected = isConnected,
                isConnecting = isConnecting,
                activeHostLabel = activeHostLabel,
                transportLabel = transportLabel,
                rttMs = telemetry.rttMs,
                connectError = connectError,
                niriSnapshot = telemetry.niriSnapshot,
                onConnectHost = ::connectTo,
                onSaveHost = { h ->
                    val updated = (savedHosts.filterNot { it.id == h.id } + h)
                    savedHosts = updated
                    prefs.saveHosts(updated)
                },
                onUpdateSettings = ::updateSettings,
                onFinish = {
                    prefs.setOnboardingCompleted(true)
                    showOnboarding = false
                },
            )
            return@CeVTheme
        }

        Box(modifier = Modifier.fillMaxSize()) {
            Scaffold(
                containerColor = CeVColors.BgApp,
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
                topBar = {
                    if (!displayFullscreen) Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(CeVColors.BgApp)
                            .statusBarsPadding()
                            .padding(
                                horizontal = 10.dp,
                                vertical = if (isLandscape) 4.dp else 6.dp,
                            ),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            StatusPill(
                                isConnected = isConnected,
                                idleDisconnected = idleDisconnected,
                                activeHostLabel = activeHostLabel,
                                transportLabel = transportLabel,
                                rttMsProvider = { telemetry.rttMs },
                                reconnecting = !manualDisconnect && !idleDisconnected && activeHost != null,
                                reconnectingName = activeHost?.name ?: "HOST",
                                connectError = connectError,
                                onClick = {
                                    NativeCore.notifyUserActivity()
                                    showConnectSheet = true
                                },
                                modifier = Modifier.weight(1f),
                            )

                            // Media strip toggle
                            HudIconPill(
                                icon = CeVIcons.MusicNote,
                                desc = "Media Strip",
                                active = showMediaStrip,
                            ) {
                                NativeCore.notifyUserActivity()
                                if (settings.hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                showMediaStrip = !showMediaStrip
                            }

                            // AMOLED Black toggle
                            HudIconPill(
                                icon = CeVIcons.DarkMode,
                                desc = "AMOLED Black",
                                active = settings.amoledMode,
                            ) {
                                NativeCore.notifyUserActivity()
                                if (settings.hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                updateSettings(settings.copy(amoledMode = !settings.amoledMode))
                            }

                            // Phone Orientation Rotate shortcut (Auto -> Landscape -> Portrait)
                            HudIconPill(
                                icon = CeVIcons.ScreenRotation,
                                desc = "Rotate Orientation",
                                active = settings.orientationMode != 0,
                                badge = when (settings.orientationMode) {
                                    1 -> "P"
                                    2 -> "L"
                                    else -> null
                                },
                            ) {
                                NativeCore.notifyUserActivity()
                                if (settings.hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                val nextMode = when (settings.orientationMode) {
                                    0 -> 2
                                    2 -> 1
                                    else -> 0
                                }
                                updateSettings(settings.copy(orientationMode = nextMode))
                            }

                            OverviewHudPill(
                                telemetry = telemetry,
                                haptics = settings.hapticsEnabled,
                            )
                        }

                        AnimatedVisibility(visible = showMediaStrip) {
                            MediaStrip(
                                media = telemetry.mediaSnapshot,
                                haptics = settings.hapticsEnabled,
                            )
                        }

                        if (!(isLandscape && activeTab == CeVTab.DISPLAY)) {
                            WorkspaceStrip(
                                telemetry = telemetry,
                                haptics = settings.hapticsEnabled,
                            )
                        }
                    }
                },
                bottomBar = {
                    if (!displayFullscreen) {
                    val deckTabLabel = when {
                        telemetry.niriSnapshot.isHyprland -> "Hypr & Media"
                        telemetry.niriSnapshot.niriAvailable -> "Niri & Media"
                        else -> "WM & Media"
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(CeVColors.SurfaceRecessed),
                    ) {
                        HorizontalDivider(thickness = 1.dp, color = CeVColors.Border)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .navigationBarsPadding()
                                .padding(
                                    horizontal = 10.dp,
                                    vertical = if (isLandscape) 4.dp else 8.dp,
                                ),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            TabPill(
                                label = "Trackpad",
                                icon = CeVIcons.TouchApp,
                                selected = activeTab == CeVTab.TRACKPAD,
                                compact = isLandscape,
                                modifier = Modifier.weight(1f),
                            ) {
                                NativeCore.notifyUserActivity()
                                activeTab = CeVTab.TRACKPAD
                            }
                            TabPill(
                                label = "Keyboard",
                                icon = CeVIcons.Keyboard,
                                selected = activeTab == CeVTab.KEYBOARD,
                                compact = isLandscape,
                                modifier = Modifier.weight(1f),
                            ) {
                                NativeCore.notifyUserActivity()
                                activeTab = CeVTab.KEYBOARD
                            }
                            TabPill(
                                label = "Screen",
                                icon = CeVIcons.Monitor,
                                selected = activeTab == CeVTab.DISPLAY,
                                compact = isLandscape,
                                modifier = Modifier.weight(1f),
                            ) { activeTab = CeVTab.DISPLAY }
                            TabPill(
                                label = deckTabLabel,
                                icon = CeVIcons.GridView,
                                selected = activeTab == CeVTab.NIRI,
                                compact = isLandscape,
                                modifier = Modifier.weight(1f),
                            ) {
                                NativeCore.notifyUserActivity()
                                activeTab = CeVTab.NIRI
                            }
                        }
                    }
                    }
                },
            ) { innerPadding ->
                val imeBottomDp = with(density) { WindowInsets.ime.getBottom(density).toDp() }
                val bottomPad = maxOf(innerPadding.calculateBottomPadding(), imeBottomDp)
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(
                            top = if (displayFullscreen) 0.dp else innerPadding.calculateTopPadding(),
                            bottom = if (displayFullscreen) 0.dp else bottomPad,
                        ),
                ) {
                    when (activeTab) {
                        CeVTab.DISPLAY -> com.fev.cev.ui.screens.DisplayScreen(
                            connected = isConnected && isForeground && !showConnectSheet,
                            fullscreen = displayFullscreen,
                            onEnterFullscreen = { displayFullscreen = true },
                            onExitFullscreen = { displayFullscreen = false },
                            settings = settings,
                            onUpdateSettings = ::updateSettings,
                            rttMs = telemetry.rttMs,
                            mods = mods,
                            onModsChange = { mods = it },
                            liveText = telemetry.activeLiveText,
                            onLiveTextChange = telemetry::updateLiveText,
                            imeVisible = imeVisible,
                            onToggleIme = {
                                NativeCore.notifyUserActivity()
                                imeVisible = !imeVisible
                            },
                            isForeground = isForeground && !showConnectSheet,
                            isConnected = isConnected,
                            idleDisconnected = idleDisconnected,
                            couch = couch,
                            compositorLabel = telemetry.niriSnapshot.compositorLabel,
                            isHyprland = telemetry.niriSnapshot.isHyprland,
                            workspaces = telemetry.niriSnapshot.workspaces,
                            hostAddress = activeHost?.host,
                        )
                        CeVTab.TRACKPAD -> TrackpadScreen(
                            couch = couch,
                            settings = settings,
                            onUpdateSettings = ::updateSettings,
                            mods = mods,
                            onModsChange = { mods = it },
                            liveText = telemetry.activeLiveText,
                            onLiveTextChange = telemetry::updateLiveText,
                            onDesktopPointerClick = { telemetry.updateLiveText(telemetry.activeLiveText.markDesynced()) },
                            imeVisible = imeVisible,
                            onToggleIme = {
                                NativeCore.notifyUserActivity()
                                imeVisible = !imeVisible
                            },
                            isForeground = isForeground && !showConnectSheet,
                            isConnected = isConnected,
                            idleDisconnected = idleDisconnected,
                            compositorLabel = telemetry.niriSnapshot.compositorLabel,
                            isHyprland = telemetry.niriSnapshot.isHyprland,
                            onTrackpadActiveChanged = { trackpadActive = it },
                        )
                        CeVTab.KEYBOARD -> KeyboardScreen(
                            mods = mods,
                            onModsChange = { mods = it },
                            liveText = telemetry.activeLiveText,
                            onLiveTextChange = telemetry::updateLiveText,
                            haptics = settings.hapticsEnabled,
                            isForeground = isForeground && !showConnectSheet,
                        )
                        CeVTab.NIRI -> NiriDeckScreen(
                            snapshot = telemetry.niriSnapshot,
                            media = telemetry.mediaSnapshot,
                            haptics = settings.hapticsEnabled,
                        )
                    }
                }
            }

            AnimatedVisibility(
                visible = showConnectSheet,
                enter = if (animatorsEnabled) {
                    slideInVertically(tween(220)) { it / 10 } + fadeIn(tween(180))
                } else {
                    fadeIn(tween(0))
                },
                exit = if (animatorsEnabled) {
                    slideOutVertically(tween(180)) { it / 10 } + fadeOut(tween(150))
                } else {
                    fadeOut(tween(0))
                },
            ) {
                ConnectSheet(
                    savedHosts = savedHosts,
                    settings = settings,
                    isConnected = isConnected,
                    idleDisconnected = idleDisconnected,
                    activeHostId = connectedHostId ?: activeHost?.id,
                    activeHostLabel = activeHostLabel,
                    transportLabel = transportLabel,
                    rttMs = telemetry.rttMs,
                    compositorLabel = telemetry.niriSnapshot.compositorLabel,
                    connectError = connectError,
                    onConnectHost = ::connectTo,
                    onDisconnect = {
                        manualDisconnect = true
                        idleDisconnected = false
                        CeVKeepAliveService.manualDisconnectRequested.set(true)
                        CeVKeepAliveService.stop(context)
                        NativeCore.nativeDisconnect()
                        NativeCore.nativeWakeEventPoller()
                        isConnected = false
                        connectedHostId = null
                        telemetry.rttMs = null
                        telemetry.niriSnapshot = NiriSnapshot()
                        telemetry.mediaSnapshot = MediaSnapshot()
                        telemetry.activeWindowId = 0L
                    },
                    onOpenScreen = {
                        activeTab = CeVTab.DISPLAY
                    },
                    onSaveHost = { h ->
                        val updated = (savedHosts.filterNot { it.id == h.id } + h)
                        savedHosts = updated
                        prefs.saveHosts(updated)
                    },
                    onDeleteHost = { id ->
                        val updated = savedHosts.filterNot { it.id == id }
                        savedHosts = updated
                        prefs.saveHosts(updated)
                        if (activeHost?.id == id) {
                            activeHost = updated.firstOrNull()
                            prefs.saveLastHost(activeHost)
                        }
                    },
                    onUpdateSettings = ::updateSettings,
                    onOpenOnboarding = {
                        showConnectSheet = false
                        showOnboarding = true
                    },
                    onClose = { showConnectSheet = false },
                )
            }
        }
    }
}

@Composable
private fun OverviewHudPill(
    telemetry: CeVTelemetryState,
    haptics: Boolean,
) {
    val view = LocalView.current
    val overviewOpen = telemetry.niriSnapshot.overviewOpen
    Box(
        modifier = Modifier
            .height(46.dp)
            .widthIn(min = 46.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (overviewOpen) CeVColors.Amber else CeVColors.SurfaceCard)
            .border(
                1.dp,
                if (overviewOpen) CeVColors.AmberGlow else CeVColors.Border,
                RoundedCornerShape(10.dp),
            )
            .clickable {
                if (haptics) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                NativeCore.sendNiriAction(NiriActions.TOGGLE_OVERVIEW, 0, "")
            }
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "OVW",
            color = if (overviewOpen) CeVColors.BgApp else CeVColors.TextSecondary,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 10.sp,
        )
    }
}

@Composable
private fun WorkspaceStrip(
    telemetry: CeVTelemetryState,
    haptics: Boolean,
) {
    val view = LocalView.current
    val niriSnapshot = telemetry.niriSnapshot
    val listState = rememberLazyListState()
    val focusedIndex = remember(niriSnapshot.workspaces) {
        niriSnapshot.workspaces.indexOfFirst { it.isFocused }
    }

    LaunchedEffect(focusedIndex) {
        if (focusedIndex >= 0) {
            listState.animateScrollToItem(focusedIndex)
        }
    }

    if (niriSnapshot.workspaces.isNotEmpty() || niriSnapshot.focusedWindow != null) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 1.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (niriSnapshot.workspaces.isNotEmpty()) {
                LazyRow(
                    state = listState,
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(
                        items = niriSnapshot.workspaces,
                        key = { "${it.id}:${it.idx}:${it.name.orEmpty()}" },
                    ) { ws ->
                        val bg = when {
                            ws.isFocused -> CeVColors.Amber
                            ws.isActive -> CeVColors.AmberSubtle
                            else -> CeVColors.SurfaceCard
                        }
                        val border = when {
                            ws.isUrgent -> CeVColors.Offline
                            ws.isFocused -> CeVColors.Amber
                            ws.isActive -> CeVColors.AmberStroke
                            else -> CeVColors.Border
                        }
                        val fg = when {
                            ws.isFocused -> CeVColors.BgApp
                            ws.isActive -> CeVColors.Amber
                            else -> CeVColors.TextSecondary
                        }
                        Box(
                            modifier = Modifier
                                .height(34.dp)
                                .widthIn(min = 34.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(bg)
                                .border(1.dp, border, RoundedCornerShape(8.dp))
                                .clickable {
                                    if (haptics) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                    if (!ws.name.isNullOrBlank()) {
                                        NativeCore.sendNiriAction(NiriActions.FOCUS_WORKSPACE_NAME, 0, ws.name)
                                    } else {
                                        NativeCore.sendNiriAction(NiriActions.FOCUS_WORKSPACE_INDEX, ws.idx, "")
                                    }
                                }
                                .padding(horizontal = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = ws.name ?: "${ws.idx}",
                                color = fg,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                                maxLines = 1,
                            )
                        }
                    }
                }
            } else {
                Spacer(Modifier.weight(1f))
            }

            niriSnapshot.focusedWindow?.let { fw ->
                val app = fw.appId?.takeIf { it.isNotBlank() }
                val title = fw.title?.takeIf { it.isNotBlank() }
                if (app != null || title != null) {
                    val amber = CeVColors.Amber
                    val secondary = CeVColors.TextSecondary
                    val label = remember(app, title, amber, secondary) {
                        buildAnnotatedString {
                            if (app != null) {
                                withStyle(SpanStyle(color = amber, fontWeight = FontWeight.SemiBold)) {
                                    append(app)
                                }
                            }
                            if (title != null) {
                                if (app != null) {
                                    withStyle(SpanStyle(color = secondary)) {
                                        append(" · ")
                                    }
                                }
                                withStyle(SpanStyle(color = secondary)) {
                                    append(title)
                                }
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .height(34.dp)
                            .widthIn(max = 230.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(CeVColors.SurfaceRecessed)
                            .border(1.dp, CeVColors.BorderSubtle, RoundedCornerShape(8.dp))
                            .padding(horizontal = 9.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Text(
                            text = label,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusPill(
    isConnected: Boolean,
    idleDisconnected: Boolean,
    activeHostLabel: String?,
    transportLabel: String,
    rttMsProvider: () -> Double?,
    reconnecting: Boolean,
    reconnectingName: String,
    connectError: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hostTitle = when {
        isConnected || idleDisconnected -> activeHostLabel ?: "Desktop"
        reconnecting -> reconnectingName
        else -> activeHostLabel ?: "No Host"
    }
    val rttMs = rttMsProvider()
    val subText = when {
        isConnected -> {
            val rttStr = rttMs?.let { " · ${"%.1f".format(it)}ms" } ?: ""
            "${transportLabel.ifBlank { "LINKED" }}$rttStr"
        }
        idleDisconnected -> "IDLE · TAP TO WAKE"
        reconnecting -> "RECONNECTING..."
        else -> connectError ?: "OFFLINE · TAP TO LINK"
    }
    val subColor = when {
        isConnected -> CeVColors.Online
        idleDisconnected || reconnecting -> CeVColors.Amber
        else -> CeVColors.Offline
    }

    Row(
        modifier = modifier
            .height(46.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(CeVColors.SurfaceCard)
            .border(
                1.dp,
                when {
                    isConnected -> CeVColors.AmberStroke
                    idleDisconnected -> CeVColors.BorderSubtle
                    else -> CeVColors.Border
                },
                RoundedCornerShape(10.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(
                    when {
                        isConnected -> CeVColors.Online
                        idleDisconnected -> CeVColors.Amber
                        else -> CeVColors.Offline
                    },
                ),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = hostTitle,
                color = CeVColors.TextPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 12.sp,
                lineHeight = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subText,
                color = subColor,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 9.5.sp,
                lineHeight = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            imageVector = CeVIcons.ChevronRight,
            contentDescription = "Open Link & Tuning",
            tint = CeVColors.TextMuted,
            modifier = Modifier.size(15.dp),
        )
    }
}

@Composable
private fun HudIconPill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    desc: String,
    active: Boolean,
    badge: String? = null,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .height(46.dp)
            .widthIn(min = 44.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (active) CeVColors.AmberSubtle else CeVColors.SurfaceCard)
            .border(1.dp, if (active) CeVColors.Amber else CeVColors.Border, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = desc,
            tint = if (active) CeVColors.Amber else CeVColors.TextSecondary,
            modifier = Modifier.size(16.dp),
        )
        if (badge != null) {
            Spacer(Modifier.width(3.dp))
            Text(
                text = badge,
                color = CeVColors.Amber,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 10.sp,
            )
        }
    }
}

@Composable
private fun TabPill(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    compact: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Row(
        modifier = modifier
            .heightIn(min = if (compact) 42.dp else 48.dp)
            .clip(RoundedCornerShape(11.dp))
            .background(if (selected) CeVColors.AmberSubtle else CeVColors.SurfaceCard)
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = if (selected) CeVColors.Amber else CeVColors.Border,
                shape = RoundedCornerShape(11.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = if (compact) 7.dp else 10.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (selected) CeVColors.Amber else CeVColors.TextSecondary,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            color = if (selected) CeVColors.Amber else CeVColors.TextSecondary,
            fontWeight = FontWeight.SemiBold,
            fontSize = 11.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
