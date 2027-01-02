package com.fev.cev.ui.screens

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.fev.cev.data.*
import com.fev.cev.nativecore.NativeCore
import com.fev.cev.ui.components.OptionDropdownRow
import com.fev.cev.ui.components.QrScannerSheet
import com.fev.cev.ui.components.STREAM_CODEC_OPTIONS
import com.fev.cev.ui.components.STREAM_PRESET_OPTIONS
import com.fev.cev.ui.components.STREAM_TRANSPORT_OPTIONS
import com.fev.cev.ui.components.findStreamCodec
import com.fev.cev.ui.components.findStreamPreset
import com.fev.cev.ui.theme.CeVColors
import com.fev.cev.ui.theme.CeVIcons
import com.fev.cev.ui.theme.cevSliderColors
import com.fev.cev.ui.theme.cevSwitchColors
import com.fev.cev.ui.theme.cevTextFieldColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale

private enum class SheetTab {
    LINK,
    TUNING,
}

@Composable
fun ConnectSheet(
    savedHosts: List<SavedHost>,
    settings: CeVSettings,
    isConnected: Boolean,
    idleDisconnected: Boolean = false,
    activeHostId: String? = null,
    activeHostLabel: String?,
    transportLabel: String = "",
    rttMs: Double? = null,
    compositorLabel: String = "",
    connectError: String? = null,
    onConnectHost: (SavedHost) -> Unit,
    onDisconnect: () -> Unit,
    onOpenScreen: () -> Unit = {},
    onSaveHost: (SavedHost) -> Unit,
    onDeleteHost: (String) -> Unit,
    onUpdateSettings: (CeVSettings) -> Unit,
    onOpenOnboarding: () -> Unit = {},
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var activeSheetTab by remember { mutableStateOf(SheetTab.LINK) }
    var scanning by remember { mutableStateOf(false) }
    var showQrScanner by remember { mutableStateOf(false) }
    var discovered by remember { mutableStateOf<List<DiscoveredHost>>(emptyList()) }
    var statusMsg by remember { mutableStateOf<String?>(null) }

    var pairTargetHost by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var pairTargetName by remember { mutableStateOf("archfev") }
    var pairPin by remember { mutableStateOf("") }
    var pairingBusy by remember { mutableStateOf(false) }

    var showManualPair by remember { mutableStateOf(false) }
    var manualHost by remember { mutableStateOf("") }
    var manualPort by remember { mutableStateOf("49152") }

    var showUriDialog by remember { mutableStateOf(false) }
    var manualUri by remember { mutableStateOf("") }

    var expPointer by remember { mutableStateOf(true) }
    var expStream by remember { mutableStateOf(true) }
    var expDisplay by remember { mutableStateOf(false) }
    var expDevice by remember { mutableStateOf(false) }

    BackHandler(
        enabled = !showQrScanner && pairTargetHost == null && !showManualPair && !showUriDialog,
        onBack = onClose,
    )

    fun checkBatteryUnrestricted(): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun checkNotifGranted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    var batteryUnrestricted by remember { mutableStateOf(checkBatteryUnrestricted()) }
    var notifGranted by remember { mutableStateOf(checkNotifGranted()) }

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        notifGranted = granted || checkNotifGranted()
    }

    DisposableEffect(context) {
        val act = context as? ComponentActivity
        val obs = LifecycleEventObserver { _, ev ->
            if (ev == Lifecycle.Event.ON_RESUME) {
                batteryUnrestricted = checkBatteryUnrestricted()
                notifGranted = checkNotifGranted()
            }
        }
        act?.lifecycle?.addObserver(obs)
        onDispose { act?.lifecycle?.removeObserver(obs) }
    }

    fun scanLan() {
        scope.launch {
            scanning = true
            statusMsg = null
            val bcasts = getSubnetBroadcasts(context)
            val raw = withContext(Dispatchers.IO) {
                NativeCore.nativeDiscover(900, bcasts)
            }
            discovered = runCatching { cevJson.decodeFromString<List<DiscoveredHost>>(raw) }
                .getOrDefault(emptyList())
            scanning = false
        }
    }

    LaunchedEffect(Unit) { scanLan() }

    if (showQrScanner) {
        QrScannerSheet(
            haptics = settings.hapticsEnabled,
            onScanned = { host ->
                showQrScanner = false
                onSaveHost(host)
                onConnectHost(host)
            },
            onPasteUri = {
                showQrScanner = false
                showUriDialog = true
            },
            onClose = { showQrScanner = false },
        )
        return
    }

    val pendingDeviceActions = (if (!batteryUnrestricted) 1 else 0) +
        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notifGranted) 1 else 0)
    val needsDeviceAttention = pendingDeviceActions > 0
    val defaultPsk = savedHosts.firstOrNull()?.pskHex

    fun requestBatteryAllow() {
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}"),
        )
        runCatching { context.startActivity(intent) }.onFailure {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    Scaffold(
        containerColor = CeVColors.BgApp,
        snackbarHost = {
            SnackbarHost(hostState = snackbarHostState) { data ->
                Snackbar(
                    snackbarData = data,
                    containerColor = CeVColors.SurfaceElevated,
                    contentColor = CeVColors.TextPrimary,
                    actionColor = CeVColors.Amber,
                    shape = RoundedCornerShape(10.dp),
                )
            }
        },
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {},
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(CeVColors.BgApp)
                .padding(innerPadding),
        ) {
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "CeV Hub",
                        color = CeVColors.TextPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 20.sp,
                        letterSpacing = (-0.3).sp,
                    )
                    Text(
                        text = "Hosts & Preferences",
                        color = CeVColors.TextMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                    )
                }
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(CeVColors.SurfaceElevated)
                        .clickable(onClick = onClose),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = CeVIcons.Close,
                        contentDescription = "Close",
                        tint = CeVColors.TextSecondary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            // Segmented Switcher (Hosts / Tuning)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp)
                    .padding(bottom = 12.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(CeVColors.SurfaceRecessed)
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                HubSegmentTab(
                    label = "Hosts",
                    selected = activeSheetTab == SheetTab.LINK,
                    badgeColor = if (isConnected) CeVColors.Online else null,
                    modifier = Modifier.weight(1f),
                    onClick = { activeSheetTab = SheetTab.LINK },
                )
                HubSegmentTab(
                    label = "Tuning",
                    selected = activeSheetTab == SheetTab.TUNING,
                    badgeColor = if (needsDeviceAttention) CeVColors.Amber else null,
                    modifier = Modifier.weight(1f),
                    onClick = { activeSheetTab = SheetTab.TUNING },
                )
            }

            // Scrollable body
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp)
                    .padding(bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (activeSheetTab == SheetTab.LINK) {
                    // Hero Status Card
                    HeroStatusCard(
                        isConnected = isConnected,
                        idleDisconnected = idleDisconnected,
                        hostLabel = activeHostLabel ?: savedHosts.firstOrNull()?.name,
                        transportLabel = transportLabel,
                        rttMs = rttMs,
                        compositorLabel = compositorLabel,
                        canConnect = savedHosts.isNotEmpty(),
                        onOpenScreen = {
                            onOpenScreen()
                            onClose()
                        },
                        onDisconnect = onDisconnect,
                        onConnectFirst = {
                            savedHosts.firstOrNull()?.let(onConnectHost)
                        },
                    )

                    val bannerMsg = statusMsg ?: connectError
                    if (bannerMsg != null) {
                        val isErr = connectError != null && statusMsg == null
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (isErr) CeVColors.Offline.copy(alpha = 0.12f) else CeVColors.AmberSubtle)
                                .border(
                                    1.dp,
                                    if (isErr) CeVColors.Offline.copy(alpha = 0.45f) else CeVColors.AmberStroke,
                                    RoundedCornerShape(12.dp),
                                )
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = bannerMsg,
                                color = if (isErr) CeVColors.Offline else CeVColors.AmberGlow,
                                fontSize = 12.sp,
                                modifier = Modifier.weight(1f),
                            )
                            if (statusMsg != null) {
                                Icon(
                                    imageVector = CeVIcons.Close,
                                    contentDescription = "Dismiss",
                                    tint = CeVColors.TextSecondary,
                                    modifier = Modifier
                                        .size(20.dp)
                                        .clickable { statusMsg = null },
                                )
                            }
                        }
                    }

                    // Horizontal Host Carousel
                    SectionLabelRow(
                        label = "SWITCH HOST",
                        actionLabel = if (scanning) "SCANNING..." else "↻ SCAN",
                        actionEnabled = !scanning,
                        onAction = { scanLan() },
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        for (h in savedHosts) {
                            val isActiveHost = isConnected && (activeHostId == h.id || activeHostLabel == h.name)
                            val badge = when {
                                isActiveHost -> "ACTIVE" to CeVColors.Online
                                h.host == "127.0.0.1" -> "USB" to CeVColors.TextSecondary
                                isTailscaleIpString(h.host) -> "TAILSCALE" to CeVColors.Amber
                                else -> "LAN" to CeVColors.TextSecondary
                            }
                            HostCarouselCard(
                                name = h.name,
                                address = "${h.host}:${h.port}",
                                badgeText = badge.first,
                                badgeColor = badge.second,
                                active = isActiveHost,
                                onClick = { onConnectHost(h) },
                                onDelete = {
                                    val removed = h
                                    onDeleteHost(h.id)
                                    scope.launch {
                                        val res = snackbarHostState.showSnackbar(
                                            message = "Removed ${removed.name}",
                                            actionLabel = "UNDO",
                                            duration = SnackbarDuration.Short,
                                        )
                                        if (res == SnackbarResult.ActionPerformed) {
                                            onSaveHost(removed)
                                        }
                                    }
                                },
                            )
                        }

                        // Always-available USB ADB tunnel card
                        if (savedHosts.none { it.host == "127.0.0.1" }) {
                            HostCarouselCard(
                                name = "USB (adb)",
                                address = "127.0.0.1:49152",
                                badgeText = "USB",
                                badgeColor = CeVColors.TextSecondary,
                                active = isConnected && transportLabel.contains("USB", ignoreCase = true),
                                onClick = {
                                    if (defaultPsk != null) {
                                        onConnectHost(
                                            SavedHost(
                                                id = "usb-127.0.0.1:49152",
                                                name = "USB (adb)",
                                                host = "127.0.0.1",
                                                port = 49152,
                                                pskHex = defaultPsk,
                                                tcpOnly = true,
                                            ),
                                        )
                                    } else {
                                        pairTargetHost = "127.0.0.1" to 49152
                                        pairTargetName = "USB (adb)"
                                    }
                                },
                                onDelete = null,
                            )
                        }
                    }

                    // Nearby on LAN
                    SectionLabelRow(
                        label = "NEARBY ON LAN",
                        actionLabel = if (scanning) null else null,
                        showSpinner = scanning,
                    )
                    if (!scanning && discovered.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(CeVColors.SurfaceRecessed)
                                .border(1.dp, CeVColors.BorderSubtle, RoundedCornerShape(14.dp))
                                .padding(14.dp),
                        ) {
                            Text(
                                text = "No LAN hosts replied on UDP 49153. Scan a QR code, pair with IP & PIN, or plug in USB.",
                                color = CeVColors.TextSecondary,
                                fontSize = 12.sp,
                            )
                        }
                    } else if (discovered.isNotEmpty()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(CeVColors.SurfaceCard)
                                .border(1.dp, CeVColors.BorderSubtle, RoundedCornerShape(14.dp)),
                        ) {
                            discovered.forEachIndexed { idx, d ->
                                if (idx > 0) HorizontalDivider(color = CeVColors.BorderSubtle)
                                val existing = savedHosts.find { it.host == d.ip && it.port == d.port }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            if (existing != null) {
                                                onConnectHost(existing)
                                            } else {
                                                pairTargetHost = d.ip to d.port
                                                pairTargetName = d.name
                                            }
                                        }
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(CeVColors.Online),
                                    )
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = d.name,
                                            color = CeVColors.TextPrimary,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 13.5.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = buildString {
                                                append("${d.ip}:${d.port}")
                                                if (d.niri) append(" · WM IPC ready")
                                                if (d.pairing) append(" · Pairing open")
                                            },
                                            color = CeVColors.TextSecondary,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 10.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(CeVColors.AmberSubtle)
                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                    ) {
                                        Text(
                                            text = if (existing != null) "CONNECT" else "PAIR PIN",
                                            color = CeVColors.Amber,
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 10.sp,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Readiness shortcut when attention needed
                    if (needsDeviceAttention) {
                        SectionLabelRow(label = "READINESS")
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(CeVColors.SurfaceCard)
                                .border(1.dp, CeVColors.BorderSubtle, RoundedCornerShape(14.dp)),
                        ) {
                            if (!batteryUnrestricted) {
                                ReadinessRow(
                                    title = "Battery Unrestricted",
                                    subtitle = "HyperOS may drop background link",
                                    allowed = false,
                                    onAllow = ::requestBatteryAllow,
                                )
                            }
                            if (!batteryUnrestricted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notifGranted) {
                                HorizontalDivider(color = CeVColors.BorderSubtle)
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notifGranted) {
                                ReadinessRow(
                                    title = "Keep-Alive Notification",
                                    subtitle = "Lets OS keep the link service running",
                                    allowed = false,
                                    onAllow = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                                )
                            }
                        }
                    }
                } else {
                    // TUNING TAB — Collapsible Accordions
                    TuningAccordion(
                        title = "Pointer & Gyro",
                        summary = "${"%.2f".format(settings.pointerSensitivity)}x · ${"%.2f".format(settings.scrollSensitivity)}x",
                        expanded = expPointer,
                        onToggle = { expPointer = !expPointer },
                    ) {
                        TuningSliderRow(
                            label = "Pointer Speed",
                            valueText = "${"%.2f".format(settings.pointerSensitivity)}x",
                            value = settings.pointerSensitivity,
                            range = 0.3f..4.0f,
                            onChange = { onUpdateSettings(settings.copy(pointerSensitivity = it)) },
                        )
                        TuningSliderRow(
                            label = "Scroll Speed",
                            valueText = "${"%.2f".format(settings.scrollSensitivity)}x",
                            value = settings.scrollSensitivity,
                            range = 0.3f..3.0f,
                            onChange = { onUpdateSettings(settings.copy(scrollSensitivity = it)) },
                        )
                        TuningSliderRow(
                            label = "Gyro Air-Mouse",
                            valueText = "${"%.2f".format(settings.gyroSensitivity)}x",
                            value = settings.gyroSensitivity,
                            range = 0.4f..3.5f,
                            onChange = { onUpdateSettings(settings.copy(gyroSensitivity = it)) },
                        )
                        HorizontalDivider(color = CeVColors.BorderSubtle)
                        ToggleRow("Pointer Acceleration", settings.pointerAccel) {
                            onUpdateSettings(settings.copy(pointerAccel = it))
                        }
                        ToggleRow("Natural Scroll", settings.naturalScroll) {
                            onUpdateSettings(settings.copy(naturalScroll = it))
                        }
                        ToggleRow("Haptic Feedback", settings.hapticsEnabled) {
                            onUpdateSettings(settings.copy(hapticsEnabled = it))
                        }
                    }

                    TuningAccordion(
                        title = "Video Stream",
                        summary = "${findStreamPreset(settings.streamPreset).shortLabel} · ${findStreamCodec(settings.streamCodec).shortLabel}",
                        expanded = expStream,
                        onToggle = { expStream = !expStream },
                    ) {
                        OptionDropdownRow(
                            fieldLabel = "QUALITY PRESET",
                            options = STREAM_PRESET_OPTIONS,
                            selectedId = settings.streamPreset,
                            onSelect = { onUpdateSettings(settings.copy(streamPreset = it)) },
                        )
                        OptionDropdownRow(
                            fieldLabel = "CONNECTION MODE",
                            options = STREAM_TRANSPORT_OPTIONS,
                            selectedId = settings.streamTransport,
                            onSelect = { onUpdateSettings(settings.copy(streamTransport = it)) },
                        )
                        OptionDropdownRow(
                            fieldLabel = "VIDEO FORMAT",
                            options = STREAM_CODEC_OPTIONS,
                            selectedId = settings.streamCodec,
                            onSelect = { onUpdateSettings(settings.copy(streamCodec = it)) },
                        )
                    }

                    TuningAccordion(
                        title = "Display & Power",
                        summary = "${if (settings.adaptiveRefreshRate) "120Hz" else "Auto"} · ${if (settings.idleDisconnectSecs > 0) "${settings.idleDisconnectSecs}s" else "Always on"}",
                        expanded = expDisplay,
                        onToggle = { expDisplay = !expDisplay },
                    ) {
                        Text(
                            text = "Orientation Lock",
                            color = CeVColors.TextPrimary,
                            fontWeight = FontWeight.Medium,
                            fontSize = 13.sp,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            listOf(0 to "Auto", 1 to "Portrait", 2 to "Landscape").forEach { (mode, lbl) ->
                                val sel = settings.orientationMode == mode
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 40.dp)
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(if (sel) CeVColors.AmberSubtle else CeVColors.SurfaceElevated)
                                        .border(1.dp, if (sel) CeVColors.AmberStroke else Color.Transparent, RoundedCornerShape(9.dp))
                                        .clickable { onUpdateSettings(settings.copy(orientationMode = mode)) },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = lbl,
                                        color = if (sel) CeVColors.Amber else CeVColors.TextSecondary,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 12.sp,
                                    )
                                }
                            }
                        }
                        HorizontalDivider(color = CeVColors.BorderSubtle)
                        ToggleRow("AMOLED Black Mode (#000000)", settings.amoledMode) {
                            onUpdateSettings(settings.copy(amoledMode = it))
                        }
                        ToggleRow("Keep Screen On (Active)", settings.keepScreenOn) {
                            onUpdateSettings(settings.copy(keepScreenOn = it))
                        }
                        ToggleRow("30s Idle Disconnect", settings.idleDisconnectSecs > 0) {
                            onUpdateSettings(settings.copy(idleDisconnectSecs = if (it) 30 else 0))
                        }
                        ToggleRow("Adaptive 120Hz (Touch/Gyro)", settings.adaptiveRefreshRate) {
                            onUpdateSettings(settings.copy(adaptiveRefreshRate = it))
                        }
                        ToggleRow("Background Grace Service (30s)", settings.keepAliveService) {
                            onUpdateSettings(settings.copy(keepAliveService = it))
                        }
                    }

                    TuningAccordion(
                        title = "Device Readiness",
                        summary = if (needsDeviceAttention) "$pendingDeviceActions action${if (pendingDeviceActions > 1) "s" else ""}" else "All set",
                        summaryColor = if (needsDeviceAttention) CeVColors.Amber else CeVColors.Online,
                        expanded = expDevice,
                        onToggle = { expDevice = !expDevice },
                    ) {
                        ReadinessRow(
                            title = "Battery Optimization",
                            subtitle = if (batteryUnrestricted) "Unrestricted (HyperOS safe)" else "Restricted (HyperOS may drop link)",
                            allowed = batteryUnrestricted,
                            onAllow = ::requestBatteryAllow,
                            horizontalPadding = 0.dp,
                        )
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            HorizontalDivider(color = CeVColors.BorderSubtle)
                            ReadinessRow(
                                title = "Keep-Alive Notification",
                                subtitle = if (notifGranted) "Allowed" else "Off (grant so OS keeps service alive)",
                                allowed = notifGranted,
                                onAllow = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                                horizontalPadding = 0.dp,
                            )
                        }
                        HorizontalDivider(color = CeVColors.BorderSubtle)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(CeVColors.SurfaceElevated)
                                .clickable(onClick = onOpenOnboarding)
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Open Onboarding Guide",
                                color = CeVColors.TextPrimary,
                                fontWeight = FontWeight.Medium,
                                fontSize = 13.sp,
                            )
                            Icon(
                                imageVector = CeVIcons.ChevronRight,
                                contentDescription = null,
                                tint = CeVColors.TextMuted,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }

            // Sticky Bottom Pairing Bar
            if (activeSheetTab == SheetTab.LINK) {
                HorizontalDivider(color = CeVColors.BorderSubtle)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(CeVColors.SurfaceRecessed)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1.25f)
                            .heightIn(min = 46.dp)
                            .clip(RoundedCornerShape(11.dp))
                            .background(CeVColors.Amber)
                            .clickable { showQrScanner = true }
                            .padding(horizontal = 12.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = CeVIcons.QrCodeScanner,
                            contentDescription = null,
                            tint = CeVColors.BgApp,
                            modifier = Modifier.size(17.dp),
                        )
                        Spacer(Modifier.width(7.dp))
                        Text(
                            text = "SCAN QR",
                            color = CeVColors.BgApp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 46.dp)
                            .clip(RoundedCornerShape(11.dp))
                            .background(CeVColors.SurfaceElevated)
                            .clickable { showManualPair = true }
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "IP & PIN",
                            color = CeVColors.TextPrimary,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .heightIn(min = 46.dp)
                            .clip(RoundedCornerShape(11.dp))
                            .background(CeVColors.SurfaceElevated)
                            .clickable { showUriDialog = true }
                            .padding(horizontal = 13.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "URI",
                            color = CeVColors.TextSecondary,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.sp,
                        )
                    }
                }
            }
        }
    }

    // Paste cev:// URI dialog (CeV themed)
    if (showUriDialog) {
        AlertDialog(
            onDismissRequest = { showUriDialog = false },
            containerColor = CeVColors.SurfaceCard,
            title = {
                Text(
                    text = "Import cev:// Link",
                    color = CeVColors.TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Paste a pairing link from cevd pair, or leave blank to import from your clipboard.",
                        color = CeVColors.TextSecondary,
                        fontSize = 12.sp,
                    )
                    OutlinedTextField(
                        value = manualUri,
                        onValueChange = { manualUri = it },
                        placeholder = {
                            Text(
                                text = "cev://192.168.1.120:49152?k=...",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                            )
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(10.dp),
                        colors = cevTextFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CeVColors.Amber,
                        contentColor = CeVColors.BgApp,
                    ),
                    shape = RoundedCornerShape(9.dp),
                    onClick = {
                        val candidate = manualUri.ifBlank {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                        }
                        val parsed = parseCevUri(candidate, context)
                        if (parsed != null) {
                            onSaveHost(parsed)
                            onConnectHost(parsed)
                            manualUri = ""
                            showUriDialog = false
                        } else {
                            statusMsg = "Invalid cev:// URI"
                            showUriDialog = false
                        }
                    },
                ) {
                    Text(if (manualUri.isBlank()) "PASTE" else "IMPORT", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showUriDialog = false }) {
                    Text("CANCEL", color = CeVColors.TextSecondary, fontFamily = FontFamily.Monospace)
                }
            },
        )
    }

    // Manual IP & PIN dialog (CeV themed)
    if (showManualPair) {
        val host = manualHost.trim()
        val port = manualPort.toIntOrNull()
        val validHost = host.isNotEmpty() && host.length <= 253 && host.none { it.isWhitespace() || it == '/' || it == ':' }
        AlertDialog(
            onDismissRequest = { showManualPair = false },
            containerColor = CeVColors.SurfaceCard,
            title = {
                Text(
                    text = "Pair with IP & PIN",
                    color = CeVColors.TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Enter the LAN or Tailscale address of your computer.",
                        color = CeVColors.TextSecondary,
                        fontSize = 12.sp,
                    )
                    OutlinedTextField(
                        value = manualHost,
                        onValueChange = { manualHost = it },
                        placeholder = { Text("Host or IP address", fontFamily = FontFamily.Monospace, fontSize = 12.sp) },
                        singleLine = true,
                        shape = RoundedCornerShape(10.dp),
                        colors = cevTextFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = manualPort,
                        onValueChange = { manualPort = it.filter(Char::isDigit).take(5) },
                        placeholder = { Text("49152", fontFamily = FontFamily.Monospace, fontSize = 12.sp) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        shape = RoundedCornerShape(10.dp),
                        colors = cevTextFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = validHost && port != null && port in 1..65535,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CeVColors.Amber,
                        contentColor = CeVColors.BgApp,
                    ),
                    shape = RoundedCornerShape(9.dp),
                    onClick = {
                        pairTargetName = host
                        pairPin = ""
                        pairTargetHost = host to port!!
                        showManualPair = false
                    },
                ) { Text("NEXT", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { showManualPair = false }) {
                    Text("CANCEL", color = CeVColors.TextSecondary, fontFamily = FontFamily.Monospace)
                }
            },
        )
    }

    // 6-digit PIN dialog (CeV themed)
    pairTargetHost?.let { (host, port) ->
        AlertDialog(
            onDismissRequest = { if (!pairingBusy) pairTargetHost = null },
            containerColor = CeVColors.SurfaceCard,
            title = {
                Text(
                    text = "Pair with $pairTargetName",
                    color = CeVColors.TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "$host:$port · Run cevd pair on desktop and enter the 6-digit PIN:",
                        color = CeVColors.TextSecondary,
                        fontSize = 12.sp,
                    )
                    OutlinedTextField(
                        value = pairPin,
                        onValueChange = { if (it.length <= 6) pairPin = it.filter(Char::isDigit) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                            imeAction = ImeAction.Done,
                        ),
                        shape = RoundedCornerShape(10.dp),
                        colors = cevTextFieldColors(),
                        placeholder = { Text("6-digit PIN", fontFamily = FontFamily.Monospace) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = pairPin.length == 6 && !pairingBusy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CeVColors.Amber,
                        contentColor = CeVColors.BgApp,
                    ),
                    shape = RoundedCornerShape(9.dp),
                    onClick = {
                        scope.launch {
                            pairingBusy = true
                            val resRaw = withContext(Dispatchers.IO) {
                                NativeCore.nativePairWithPin(host, port, pairPin)
                            }
                            val obj = runCatching { cevJson.parseToJsonElement(resRaw).jsonObject }.getOrNull()
                            val ok = obj?.get("ok")?.jsonPrimitive?.content == "true"
                            if (ok) {
                                val psk = obj?.get("psk_hex")?.jsonPrimitive?.content.orEmpty()
                                val saved = SavedHost(
                                    id = "$host:$port",
                                    name = pairTargetName,
                                    host = host,
                                    port = port,
                                    pskHex = psk,
                                    tcpOnly = host == "127.0.0.1",
                                )
                                onSaveHost(saved)
                                onConnectHost(saved)
                                pairPin = ""
                                pairTargetHost = null
                            } else {
                                statusMsg = obj?.get("error")?.jsonPrimitive?.content ?: "Pairing failed"
                            }
                            pairingBusy = false
                        }
                    },
                ) {
                    Text(if (pairingBusy) "PAIRING..." else "PAIR", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(enabled = !pairingBusy, onClick = { pairTargetHost = null }) {
                    Text("CANCEL", color = CeVColors.TextSecondary, fontFamily = FontFamily.Monospace)
                }
            },
        )
    }
}

private fun isTailscaleIpString(ip: String): Boolean {
    val parts = ip.split('.')
    if (parts.size != 4) return false
    val a = parts[0].toIntOrNull() ?: return false
    val b = parts[1].toIntOrNull() ?: return false
    return a == 100 && b in 64..127
}

@Composable
private fun HeroStatusCard(
    isConnected: Boolean,
    idleDisconnected: Boolean,
    hostLabel: String?,
    transportLabel: String,
    rttMs: Double?,
    compositorLabel: String,
    canConnect: Boolean,
    onOpenScreen: () -> Unit,
    onDisconnect: () -> Unit,
    onConnectFirst: () -> Unit,
) {
    val palette = CeVColors.palette
    val gradStart = if (palette.isAmoled) Color(0xFF160E05) else Color(0xFF21180D)
    val badgeColor = when {
        isConnected -> CeVColors.Online
        idleDisconnected -> CeVColors.Amber
        else -> CeVColors.TextMuted
    }
    val badgeText = when {
        isConnected -> "LINKED"
        idleDisconnected -> "IDLE"
        else -> "OFFLINE"
    }
    val metaLine = buildList {
        rttMs?.let { add("${"%.1f".format(Locale.US, it)}ms") }
        if (transportLabel.isNotBlank()) add(transportLabel)
        if (compositorLabel.isNotBlank()) add(compositorLabel)
    }.joinToString(" · ")

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Brush.linearGradient(listOf(gradStart, CeVColors.SurfaceCard)))
            .border(1.dp, CeVColors.AmberStroke, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(badgeColor.copy(alpha = 0.14f))
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(badgeColor),
                    )
                    Text(
                        text = badgeText,
                        color = badgeColor,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 9.5.sp,
                        letterSpacing = 0.4.sp,
                    )
                }
                Text(
                    text = hostLabel ?: "No host paired",
                    color = CeVColors.TextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 19.sp,
                    letterSpacing = (-0.3).sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = metaLine.ifBlank {
                        when {
                            isConnected -> "Connected"
                            idleDisconnected -> "Tap connect to wake host"
                            else -> "Scan a QR code to pair your desktop"
                        }
                    },
                    color = CeVColors.TextSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = CeVIcons.Monitor,
                contentDescription = null,
                tint = CeVColors.Amber.copy(alpha = 0.65f),
                modifier = Modifier.size(28.dp),
            )
        }

        if (isConnected) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 42.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(CeVColors.Amber)
                        .clickable(onClick = onOpenScreen),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "OPEN SCREEN",
                        color = CeVColors.BgApp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.5.sp,
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 42.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(CeVColors.Offline.copy(alpha = 0.16f))
                        .clickable(onClick = onDisconnect),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "DISCONNECT",
                        color = CeVColors.Offline,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.5.sp,
                    )
                }
            }
        } else if (canConnect) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 42.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(CeVColors.Amber)
                    .clickable(onClick = onConnectFirst),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (idleDisconnected) "WAKE HOST" else "CONNECT",
                    color = CeVColors.BgApp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.5.sp,
                )
            }
        }
    }
}

@Composable
private fun HostCarouselCard(
    name: String,
    address: String,
    badgeText: String,
    badgeColor: Color,
    active: Boolean,
    onClick: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    Column(
        modifier = Modifier
            .width(152.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (active) CeVColors.SurfaceRecessed else CeVColors.SurfaceCard)
            .border(
                1.dp,
                if (active) CeVColors.Online.copy(alpha = 0.8f) else CeVColors.BorderSubtle,
                RoundedCornerShape(14.dp),
            )
            .clickable(onClick = onClick)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = badgeText,
                color = badgeColor,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 9.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(5.dp))
                    .background(badgeColor.copy(alpha = 0.14f))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
            if (onDelete != null) {
                Icon(
                    imageVector = CeVIcons.Delete,
                    contentDescription = "Remove $name",
                    tint = CeVColors.TextMuted,
                    modifier = Modifier
                        .size(16.dp)
                        .clickable(onClick = onDelete),
                )
            }
        }
        Text(
            text = name,
            color = CeVColors.TextPrimary,
            fontWeight = FontWeight.SemiBold,
            fontSize = 13.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = address,
            color = CeVColors.TextMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SectionLabelRow(
    label: String,
    actionLabel: String? = null,
    actionEnabled: Boolean = true,
    showSpinner: Boolean = false,
    onAction: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = CeVColors.TextMuted,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 10.5.sp,
            letterSpacing = 0.7.sp,
        )
        if (showSpinner) {
            CircularProgressIndicator(
                modifier = Modifier.size(12.dp),
                strokeWidth = 1.6.dp,
                color = CeVColors.Amber,
            )
        } else if (actionLabel != null && onAction != null) {
            Text(
                text = actionLabel,
                color = if (actionEnabled) CeVColors.Amber else CeVColors.TextMuted,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 10.sp,
                modifier = Modifier.clickable(enabled = actionEnabled, onClick = onAction),
            )
        }
    }
}

@Composable
private fun TuningAccordion(
    title: String,
    summary: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    summaryColor: Color? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val resolvedSummaryColor = summaryColor ?: CeVColors.TextMuted
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(CeVColors.SurfaceCard)
            .border(1.dp, CeVColors.BorderSubtle, RoundedCornerShape(14.dp)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle)
                .padding(horizontal = 14.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = title,
                    color = CeVColors.TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.5.sp,
                )
                Text(
                    text = summary,
                    color = resolvedSummaryColor,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = if (expanded) "▾" else "▸",
                color = CeVColors.TextSecondary,
                fontSize = 14.sp,
            )
        }
        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(0.dp, Color.Transparent)
                    .padding(horizontal = 14.dp)
                    .padding(bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                HorizontalDivider(color = CeVColors.BorderSubtle)
                content()
            }
        }
    }
}

@Composable
private fun ReadinessRow(
    title: String,
    subtitle: String,
    allowed: Boolean,
    onAllow: () -> Unit,
    horizontalPadding: androidx.compose.ui.unit.Dp = 14.dp,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f).padding(end = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (allowed) CeVColors.Online else CeVColors.Amber),
            )
            Column {
                Text(
                    text = title,
                    color = CeVColors.TextPrimary,
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp,
                )
                Text(
                    text = subtitle,
                    color = if (allowed) CeVColors.Online else CeVColors.TextSecondary,
                    fontSize = 11.sp,
                )
            }
        }
        if (!allowed) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(CeVColors.AmberSubtle)
                    .clickable(onClick = onAllow)
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "ALLOW",
                    color = CeVColors.Amber,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.sp,
                )
            }
        }
    }
}

@Composable
private fun HubSegmentTab(
    label: String,
    selected: Boolean,
    badgeColor: Color?,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Row(
        modifier = modifier
            .heightIn(min = 40.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(if (selected) CeVColors.AmberSubtle else Color.Transparent)
            .border(
                1.dp,
                if (selected) CeVColors.AmberStroke else Color.Transparent,
                RoundedCornerShape(9.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = if (selected) CeVColors.Amber else CeVColors.TextSecondary,
            fontWeight = FontWeight.SemiBold,
            fontSize = 12.5.sp,
            maxLines = 1,
        )
        if (badgeColor != null) {
            Spacer(Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(badgeColor),
            )
        }
    }
}

@Composable
private fun TuningSliderRow(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                color = CeVColors.TextPrimary,
                fontWeight = FontWeight.Medium,
                fontSize = 13.sp,
            )
            Text(
                text = valueText,
                color = CeVColors.Amber,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
            )
        }
        Slider(
            value = value,
            onValueChange = onChange,
            valueRange = range,
            colors = cevSliderColors(),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = CeVColors.TextPrimary,
            fontSize = 13.sp,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = cevSwitchColors(),
        )
    }
}
