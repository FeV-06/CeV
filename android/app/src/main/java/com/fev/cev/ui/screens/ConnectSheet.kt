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
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import com.fev.cev.ui.components.QrScannerSheet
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
    connectError: String? = null,
    onConnectHost: (SavedHost) -> Unit,
    onDisconnect: () -> Unit,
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

    var manualUri by remember { mutableStateOf("") }
    var showManualPair by remember { mutableStateOf(false) }
    var manualHost by remember { mutableStateOf("") }
    var manualPort by remember { mutableStateOf("49152") }

    BackHandler(enabled = !showQrScanner && pairTargetHost == null, onBack = onClose)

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

    LaunchedEffect(Unit) {
        scanLan()
    }

    if (showQrScanner) {
        QrScannerSheet(
            haptics = settings.hapticsEnabled,
            onScanned = { host ->
                showQrScanner = false
                onSaveHost(host)
                onConnectHost(host)
            },
            onPasteUri = { showQrScanner = false },
            onClose = { showQrScanner = false },
        )
        return
    }

    val needsDeviceAttention = !batteryUnrestricted || !notifGranted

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
            // Sheet Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "Link & Tuning",
                        color = CeVColors.TextPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 18.sp,
                        letterSpacing = (-0.2).sp,
                    )
                    Text(
                        text = when {
                            isConnected -> "Connected · ${activeHostLabel ?: "Desktop"}"
                            idleDisconnected -> "Idle · ${activeHostLabel ?: "Desktop"}"
                            else -> "Manage hosts, pairing & input"
                        },
                        color = when {
                            isConnected -> CeVColors.Online
                            idleDisconnected -> CeVColors.Amber
                            else -> CeVColors.TextSecondary
                        },
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(CeVColors.SurfaceCard)
                        .border(1.dp, CeVColors.Border, RoundedCornerShape(10.dp))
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

            HorizontalDivider(color = CeVColors.Border)

            // 2-Tab Segmented Switcher
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(CeVColors.SurfaceRecessed)
                    .border(1.dp, CeVColors.Border, RoundedCornerShape(12.dp))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SheetSegmentTab(
                    label = "Hosts & Link",
                    icon = CeVIcons.Link,
                    selected = activeSheetTab == SheetTab.LINK,
                    badgeColor = if (isConnected) CeVColors.Online else null,
                    modifier = Modifier.weight(1f),
                    onClick = { activeSheetTab = SheetTab.LINK },
                )
                SheetSegmentTab(
                    label = "Tuning & Device",
                    icon = CeVIcons.Tune,
                    selected = activeSheetTab == SheetTab.TUNING,
                    badgeColor = if (needsDeviceAttention) CeVColors.Amber else null,
                    modifier = Modifier.weight(1f),
                    onClick = { activeSheetTab = SheetTab.TUNING },
                )
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp)
                    .padding(bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (activeSheetTab == SheetTab.LINK) {
                    if (isConnected || idleDisconnected) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(CeVColors.AmberSubtle)
                                .border(
                                    1.dp,
                                    if (isConnected) CeVColors.Online.copy(alpha = 0.55f) else CeVColors.AmberStroke,
                                    RoundedCornerShape(14.dp),
                                )
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(9.dp)
                                        .clip(CircleShape)
                                        .background(if (isConnected) CeVColors.Online else CeVColors.Amber),
                                )
                                Column {
                                    Text(
                                        text = activeHostLabel ?: "Desktop",
                                        color = CeVColors.TextPrimary,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 14.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = if (isConnected) {
                                            transportLabel.ifBlank { "Connected" }
                                        } else {
                                            "Idle disconnected · tap host to wake"
                                        },
                                        color = if (isConnected) CeVColors.Online else CeVColors.Amber,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp,
                                    )
                                }
                            }
                            if (isConnected) {
                                Box(
                                    modifier = Modifier
                                        .heightIn(min = 40.dp)
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(CeVColors.Offline.copy(alpha = 0.14f))
                                        .border(1.dp, CeVColors.Offline.copy(alpha = 0.6f), RoundedCornerShape(9.dp))
                                        .clickable { onDisconnect() }
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "DISCONNECT",
                                        color = CeVColors.Offline,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 10.sp,
                                    )
                                }
                            }
                        }
                    }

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
                                    if (isErr) CeVColors.Offline.copy(alpha = 0.5f) else CeVColors.AmberStroke,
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

                    // USB ADB Tunnel Card
                    val defaultPsk = savedHosts.firstOrNull()?.pskHex
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(CeVColors.SurfaceCard)
                            .border(1.dp, CeVColors.Border, RoundedCornerShape(14.dp))
                            .clickable {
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
                            }
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(CeVIcons.Usb, contentDescription = null, tint = CeVColors.Amber, modifier = Modifier.size(20.dp))
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "USB ADB Tunnel",
                                color = CeVColors.TextPrimary,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp,
                            )
                            Text(
                                text = if (defaultPsk != null) {
                                    "127.0.0.1:49152 · cevd serve --auto-adb"
                                } else {
                                    "127.0.0.1:49152 · Run cevd adb + cevd pair"
                                },
                                color = CeVColors.TextSecondary,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(
                                modifier = Modifier
                                    .heightIn(min = 38.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(CeVColors.SurfaceElevated)
                                    .border(1.dp, CeVColors.Border, RoundedCornerShape(8.dp))
                                    .clickable {
                                        pairTargetHost = "127.0.0.1" to 49152
                                        pairTargetName = "USB (adb)"
                                    }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "PAIR",
                                    color = CeVColors.TextPrimary,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 10.sp,
                                )
                            }
                            if (defaultPsk != null) {
                                Box(
                                    modifier = Modifier
                                        .heightIn(min = 38.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(CeVColors.AmberSubtle)
                                        .border(1.dp, CeVColors.AmberStroke, RoundedCornerShape(8.dp))
                                        .clickable {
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
                                        }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "CONNECT",
                                        color = CeVColors.Amber,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 10.sp,
                                    )
                                }
                            }
                        }
                    }

                    // LAN Discovery
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "LAN DISCOVERY",
                            color = CeVColors.TextMuted,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.sp,
                        )
                        if (scanning) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.padding(vertical = 6.dp),
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(13.dp),
                                    strokeWidth = 1.8.dp,
                                    color = CeVColors.Amber,
                                )
                                Text(
                                    text = "Scanning UDP 49153...",
                                    color = CeVColors.TextSecondary,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                )
                            }
                        } else {
                            Row(
                                modifier = Modifier
                                    .heightIn(min = 36.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(CeVColors.SurfaceElevated)
                                    .border(1.dp, CeVColors.Border, RoundedCornerShape(8.dp))
                                    .clickable { scanLan() }
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Icon(CeVIcons.Refresh, contentDescription = null, tint = CeVColors.Amber, modifier = Modifier.size(14.dp))
                                Text(
                                    text = "RESCAN",
                                    color = CeVColors.Amber,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 10.sp,
                                )
                            }
                        }
                    }

                    if (!scanning && discovered.isEmpty()) {
                        Text(
                            text = "No LAN hosts replied on UDP 49153. Check firewalld ports, scan QR, or plug in USB.",
                            color = CeVColors.TextSecondary,
                            fontSize = 12.sp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(CeVColors.SurfaceRecessed)
                                .border(1.dp, CeVColors.BorderSubtle, RoundedCornerShape(12.dp))
                                .padding(12.dp),
                        )
                    }

                    for (d in discovered) {
                        val existing = savedHosts.find { it.host == d.ip && it.port == d.port }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(CeVColors.SurfaceCard)
                                .border(1.dp, CeVColors.Border, RoundedCornerShape(14.dp))
                                .clickable {
                                    if (existing != null) {
                                        onConnectHost(existing)
                                    } else {
                                        pairTargetHost = d.ip to d.port
                                        pairTargetName = d.name
                                    }
                                }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(CeVIcons.Wifi, contentDescription = null, tint = CeVColors.Online, modifier = Modifier.size(20.dp))
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = d.name,
                                    color = CeVColors.TextPrimary,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 14.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = buildString {
                                        append("${d.ip}:${d.port}")
                                        append(if (d.niri) " · WM IPC ready" else " · uinput only")
                                        if (d.pairing) append(" · PAIRING OPEN")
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
                                    .border(1.dp, CeVColors.AmberStroke, RoundedCornerShape(8.dp))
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

                    if (savedHosts.isNotEmpty()) {
                        Text(
                            text = "SAVED HOSTS",
                            color = CeVColors.TextMuted,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.sp,
                        )
                        for (h in savedHosts) {
                            val isActiveHost = isConnected && (activeHostId == h.id || activeHostLabel == h.name)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(if (isActiveHost) CeVColors.AmberSubtle else CeVColors.SurfaceCard)
                                    .border(
                                        1.dp,
                                        if (isActiveHost) CeVColors.AmberStroke else CeVColors.Border,
                                        RoundedCornerShape(14.dp),
                                    )
                                    .clickable { onConnectHost(h) }
                                    .padding(start = 12.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = h.name,
                                            color = CeVColors.TextPrimary,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 14.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (isActiveHost) {
                                            Text(
                                                text = "ACTIVE",
                                                color = CeVColors.Online,
                                                fontFamily = FontFamily.Monospace,
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 9.sp,
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(4.dp))
                                                    .background(CeVColors.Online.copy(alpha = 0.14f))
                                                    .padding(horizontal = 5.dp, vertical = 1.dp),
                                            )
                                        }
                                    }
                                    Text(
                                        text = "${h.host}:${h.port} · ${if (h.tcpOnly) "TCP" else "UDP+TCP"}",
                                        color = CeVColors.TextSecondary,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp,
                                    )
                                }
                                if (!isActiveHost) {
                                    Text(
                                        text = "CONNECT",
                                        color = CeVColors.Amber,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 10.sp,
                                    )
                                }
                                IconButton(
                                    onClick = {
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
                                    modifier = Modifier.size(44.dp),
                                ) {
                                    Icon(
                                        imageVector = CeVIcons.Delete,
                                        contentDescription = "Delete ${h.name}",
                                        tint = CeVColors.TextSecondary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }

                    // Manual PIN pairing works without LAN discovery (for example over Tailscale).
                    OutlinedButton(
                        onClick = { showManualPair = true },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text("PAIR WITH IP & PIN") }

                    // QR & URI Import Card
                    Text(
                        text = "QR & URI IMPORT",
                        color = CeVColors.TextMuted,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp,
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(CeVColors.SurfaceCard)
                            .border(1.dp, CeVColors.Border, RoundedCornerShape(14.dp))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = { showQrScanner = true },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = CeVColors.Amber,
                                contentColor = CeVColors.BgApp,
                            ),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) {
                            Icon(CeVIcons.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "SCAN PAIRING QR",
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                            )
                        }

                        HorizontalDivider(color = CeVColors.BorderSubtle)

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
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
                                modifier = Modifier.weight(1f),
                            )
                            Box(
                                modifier = Modifier
                                    .heightIn(min = 52.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(CeVColors.AmberSubtle)
                                    .border(1.dp, CeVColors.AmberStroke, RoundedCornerShape(10.dp))
                                    .clickable {
                                        val candidate = manualUri.ifBlank {
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            cm?.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                                        }
                                        val parsed = parseCevUri(candidate, context)
                                        if (parsed != null) {
                                            onSaveHost(parsed)
                                            onConnectHost(parsed)
                                            manualUri = ""
                                        } else {
                                            statusMsg = "Invalid cev:// URI"
                                        }
                                    }
                                    .padding(horizontal = 14.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = if (manualUri.isBlank()) "PASTE" else "ADD",
                                    color = CeVColors.Amber,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 11.sp,
                                )
                            }
                        }
                    }
                } else {
                    // TUNING & DEVICE TAB
                    Text(
                        text = "INPUT SENSITIVITY",
                        color = CeVColors.TextMuted,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp,
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(CeVColors.SurfaceCard)
                            .border(1.dp, CeVColors.Border, RoundedCornerShape(14.dp))
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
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
                            label = "Gyro Air-Mouse Speed",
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

                    Text(
                        text = "DISPLAY & POWER",
                        color = CeVColors.TextMuted,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp,
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(CeVColors.SurfaceCard)
                            .border(1.dp, CeVColors.Border, RoundedCornerShape(14.dp))
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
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
                                        .heightIn(min = 42.dp)
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(if (sel) CeVColors.AmberSubtle else CeVColors.SurfaceElevated)
                                        .border(1.dp, if (sel) CeVColors.Amber else CeVColors.Border, RoundedCornerShape(9.dp))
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
                        Text(
                            text = "Desktop Layout",
                            color = CeVColors.TextPrimary,
                            fontWeight = FontWeight.Medium,
                            fontSize = 13.sp,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            listOf(0 to "Split", 1 to "Slide-over").forEach { (mode, lbl) ->
                                val sel = settings.displayMode == mode
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 42.dp)
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(if (sel) CeVColors.AmberSubtle else CeVColors.SurfaceElevated)
                                        .border(1.dp, if (sel) CeVColors.Amber else CeVColors.Border, RoundedCornerShape(9.dp))
                                        .clickable { onUpdateSettings(settings.copy(displayMode = mode)) },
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

                    Text(
                        text = "DEVICE READINESS",
                        color = CeVColors.TextMuted,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp,
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(CeVColors.SurfaceCard)
                            .border(1.dp, CeVColors.Border, RoundedCornerShape(14.dp))
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Battery Optimization",
                                    color = CeVColors.TextPrimary,
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 13.sp,
                                )
                                Text(
                                    text = if (batteryUnrestricted) "Unrestricted (HyperOS safe)" else "Restricted (HyperOS may drop link)",
                                    color = if (batteryUnrestricted) CeVColors.Online else CeVColors.Amber,
                                    fontSize = 11.sp,
                                )
                            }
                            if (!batteryUnrestricted) {
                                Box(
                                    modifier = Modifier
                                        .heightIn(min = 40.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(CeVColors.AmberSubtle)
                                        .border(1.dp, CeVColors.Amber, RoundedCornerShape(8.dp))
                                        .clickable {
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
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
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

                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            HorizontalDivider(color = CeVColors.BorderSubtle)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Keep-Alive Notification",
                                        color = CeVColors.TextPrimary,
                                        fontWeight = FontWeight.Medium,
                                        fontSize = 13.sp,
                                    )
                                    Text(
                                        text = if (notifGranted) "Allowed" else "Off (grant so OS keeps service alive)",
                                        color = if (notifGranted) CeVColors.Online else CeVColors.TextSecondary,
                                        fontSize = 11.sp,
                                    )
                                }
                                if (!notifGranted) {
                                    Box(
                                        modifier = Modifier
                                            .heightIn(min = 40.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(CeVColors.AmberSubtle)
                                            .border(1.dp, CeVColors.Amber, RoundedCornerShape(8.dp))
                                            .clickable {
                                                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                            }
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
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
                    }

                    OutlinedButton(
                        onClick = onOpenOnboarding,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text(
                            text = "Open Onboarding Guide",
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp,
                        )
                    }
                }
            }
        }
    }

    if (showManualPair) {
        val host = manualHost.trim()
        val port = manualPort.toIntOrNull()
        val validHost = host.isNotEmpty() && host.length <= 253 && host.none { it.isWhitespace() || it == '/' || it == ':' }
        AlertDialog(
            onDismissRequest = { showManualPair = false },
            title = { Text("Pair with IP & PIN") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Enter the Tailscale address or hostname of your computer.")
                    OutlinedTextField(value = manualHost, onValueChange = { manualHost = it }, label = { Text("Host or IP address") }, singleLine = true)
                    OutlinedTextField(value = manualPort, onValueChange = { manualPort = it.filter(Char::isDigit).take(5) }, label = { Text("Port") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                }
            },
            confirmButton = {
                Button(enabled = validHost && port != null && port in 1..65535, onClick = {
                    pairTargetName = host
                    pairPin = ""
                    pairTargetHost = host to port!!
                    showManualPair = false
                }) { Text("NEXT") }
            },
            dismissButton = { TextButton(onClick = { showManualPair = false }) { Text("CANCEL") } },
        )
    }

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
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = pairPin.length == 6 && !pairingBusy,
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
                    Text(if (pairingBusy) "PAIRING..." else "PAIR", fontFamily = FontFamily.Monospace)
                }
            },
            dismissButton = {
                TextButton(enabled = !pairingBusy, onClick = { pairTargetHost = null }) {
                    Text("CANCEL", fontFamily = FontFamily.Monospace)
                }
            },
        )
    }
}

@Composable
private fun SheetSegmentTab(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    badgeColor: androidx.compose.ui.graphics.Color?,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Row(
        modifier = modifier
            .heightIn(min = 42.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(if (selected) CeVColors.SurfaceCard else CeVColors.SurfaceRecessed)
            .border(
                1.dp,
                if (selected) CeVColors.AmberStroke else CeVColors.SurfaceRecessed,
                RoundedCornerShape(9.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (selected) CeVColors.Amber else CeVColors.TextSecondary,
            modifier = Modifier.size(15.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            color = if (selected) CeVColors.TextPrimary else CeVColors.TextSecondary,
            fontWeight = FontWeight.SemiBold,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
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
