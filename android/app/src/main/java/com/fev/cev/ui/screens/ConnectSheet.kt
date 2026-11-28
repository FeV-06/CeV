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
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fev.cev.data.*
import com.fev.cev.nativecore.NativeCore
import com.fev.cev.ui.components.QrScannerSheet
import com.fev.cev.ui.theme.CeVColors
import com.fev.cev.ui.theme.CeVIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Composable
fun ConnectSheet(
    savedHosts: List<SavedHost>,
    settings: CeVSettings,
    isConnected: Boolean,
    activeHostLabel: String?,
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

    var scanning by remember { mutableStateOf(false) }
    var showQrScanner by remember { mutableStateOf(false) }
    var discovered by remember { mutableStateOf<List<DiscoveredHost>>(emptyList()) }
    var statusMsg by remember { mutableStateOf<String?>(null) }

    var pairTargetHost by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var pairTargetName by remember { mutableStateOf("archfev") }
    var pairPin by remember { mutableStateOf("") }
    var pairingBusy by remember { mutableStateOf(false) }

    var manualUri by remember { mutableStateOf("") }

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
            if (discovered.isEmpty()) {
                statusMsg = "No LAN hosts replied on UDP 49153 (check firewalld or use USB adb)"
            }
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CeVColors.BgApp)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(14.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "CEV LINK & TUNING",
                color = CeVColors.Amber,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
            )
            IconButton(onClick = onClose) {
                Icon(CeVIcons.Close, contentDescription = "Close", tint = CeVColors.TextSecondary)
            }
        }

        if (isConnected) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(CeVColors.AmberSubtle)
                    .border(1.dp, CeVColors.AmberStroke, RoundedCornerShape(12.dp))
                    .padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "ACTIVE: ${activeHostLabel ?: "connected"}",
                    color = CeVColors.AmberGlow,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                )
                Text(
                    text = "DISCONNECT",
                    color = CeVColors.Offline,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp,
                    modifier = Modifier.clickable { onDisconnect() },
                )
            }
        }

        statusMsg?.let { msg ->
            Text(
                text = msg,
                color = CeVColors.Amber,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
        }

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
            Icon(CeVIcons.Usb, contentDescription = null, tint = CeVColors.Amber)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "USB ADB TUNNEL (127.0.0.1:49152)",
                    color = CeVColors.TextPrimary,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                )
                Text(
                    text = if (defaultPsk != null) "Auto-forwarded via `cevd serve --auto-adb`" else "Run `cevd adb` + `cevd pair`, tap to pair",
                    color = CeVColors.TextSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                )
            }
            Text(
                text = "PAIR",
                color = CeVColors.TextSecondary,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable {
                        pairTargetHost = "127.0.0.1" to 49152
                        pairTargetName = "USB (adb)"
                    }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            )
            if (defaultPsk != null) {
                Text(
                    text = "CONNECT",
                    color = CeVColors.Amber,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp,
                )
            }
        }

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
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(CeVColors.SurfaceElevated)
                    .clickable(enabled = !scanning) { scanLan() }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(CeVIcons.Refresh, contentDescription = null, tint = CeVColors.Amber, modifier = Modifier.size(14.dp))
                Text(
                    text = if (scanning) "SCANNING..." else "SCAN",
                    color = CeVColors.Amber,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                )
            }
        }

        for (d in discovered) {
            val existing = savedHosts.find { it.host == d.ip && it.port == d.port }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(CeVColors.SurfaceCard)
                    .border(1.dp, CeVColors.Border, RoundedCornerShape(12.dp))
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
                Icon(CeVIcons.Wifi, contentDescription = null, tint = CeVColors.Online)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${d.name} (${d.ip}:${d.port})",
                        color = CeVColors.TextPrimary,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                    )
                    Text(
                        text = buildString {
                            append(if (d.niri) "Niri IPC ready" else "uinput only")
                            if (d.pairing) append(" · PAIRING OPEN")
                        },
                        color = CeVColors.TextSecondary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                    )
                }
                Text(
                    text = if (existing != null) "CONNECT" else "PAIR PIN",
                    color = CeVColors.Amber,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp,
                )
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
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(CeVColors.SurfaceCard)
                        .border(1.dp, CeVColors.Border, RoundedCornerShape(12.dp))
                        .clickable { onConnectHost(h) }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = h.name,
                            color = CeVColors.TextPrimary,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                        )
                        Text(
                            text = "${h.host}:${h.port} · ${if (h.tcpOnly) "TCP" else "UDP+TCP"}",
                            color = CeVColors.TextSecondary,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                        )
                    }
                    IconButton(onClick = { onDeleteHost(h.id) }) {
                        Icon(CeVIcons.Delete, contentDescription = "Delete", tint = CeVColors.TextMuted, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "IMPORT CEV:// URI OR QR",
                color = CeVColors.TextMuted,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp,
            )
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(CeVColors.AmberSubtle)
                    .border(1.dp, CeVColors.AmberStroke, RoundedCornerShape(8.dp))
                    .clickable { showQrScanner = true }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(CeVIcons.QrCodeScanner, contentDescription = null, tint = CeVColors.Amber, modifier = Modifier.size(14.dp))
                Text(
                    text = "SCAN QR",
                    color = CeVColors.Amber,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.sp,
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = manualUri,
                onValueChange = { manualUri = it },
                placeholder = { Text("cev://192.168.1.120:49152?k=...", fontSize = 11.sp) },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Button(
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
                    } else {
                        statusMsg = "Invalid cev:// URI"
                    }
                },
            ) {
                Text(if (manualUri.isBlank()) "PASTE" else "ADD", fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            }
        }

        Text(
            text = "INPUT & DISPLAY TUNING",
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
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "Pointer Speed: ${"%.2f".format(settings.pointerSensitivity)}x",
                color = CeVColors.TextPrimary,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
            Slider(
                value = settings.pointerSensitivity,
                onValueChange = { onUpdateSettings(settings.copy(pointerSensitivity = it)) },
                valueRange = 0.3f..4.0f,
            )
            Text(
                text = "Scroll Speed: ${"%.2f".format(settings.scrollSensitivity)}x",
                color = CeVColors.TextPrimary,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
            Slider(
                value = settings.scrollSensitivity,
                onValueChange = { onUpdateSettings(settings.copy(scrollSensitivity = it)) },
                valueRange = 0.3f..3.0f,
            )
            Text(
                text = "Gyro Air-Mouse Speed: ${"%.2f".format(settings.gyroSensitivity)}x",
                color = CeVColors.TextPrimary,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
            Slider(
                value = settings.gyroSensitivity,
                onValueChange = { onUpdateSettings(settings.copy(gyroSensitivity = it)) },
                valueRange = 0.4f..3.5f,
            )

            Text(
                text = "Orientation Lock",
                color = CeVColors.TextPrimary,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(0 to "AUTO", 1 to "PORTRAIT", 2 to "LANDSCAPE").forEach { (mode, lbl) ->
                    val sel = settings.orientationMode == mode
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 38.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (sel) CeVColors.AmberSubtle else CeVColors.SurfaceElevated)
                            .border(1.dp, if (sel) CeVColors.Amber else CeVColors.Border, RoundedCornerShape(8.dp))
                            .clickable { onUpdateSettings(settings.copy(orientationMode = mode)) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = lbl,
                            color = if (sel) CeVColors.Amber else CeVColors.TextSecondary,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.sp,
                        )
                    }
                }
            }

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
            ToggleRow("Pointer Acceleration", settings.pointerAccel) {
                onUpdateSettings(settings.copy(pointerAccel = it))
            }
            ToggleRow("Natural Scroll", settings.naturalScroll) {
                onUpdateSettings(settings.copy(naturalScroll = it))
            }
            ToggleRow("Haptic Feedback", settings.hapticsEnabled) {
                onUpdateSettings(settings.copy(hapticsEnabled = it))
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Battery Optimization",
                        color = CeVColors.TextPrimary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                    )
                    Text(
                        text = if (batteryUnrestricted) "Unrestricted (HyperOS safe)" else "Restricted (HyperOS may drop link)",
                        color = if (batteryUnrestricted) CeVColors.Online else CeVColors.Amber,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                    )
                }
                if (!batteryUnrestricted) {
                    Box(
                        modifier = Modifier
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
                            .padding(horizontal = 10.dp, vertical = 6.dp),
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
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Keep-Alive Notification",
                            color = CeVColors.TextPrimary,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                        )
                        Text(
                            text = if (notifGranted) "Allowed" else "Off (grant so OS keeps service alive)",
                            color = if (notifGranted) CeVColors.Online else CeVColors.TextSecondary,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                        )
                    }
                    if (!notifGranted) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(CeVColors.AmberSubtle)
                                .border(1.dp, CeVColors.Amber, RoundedCornerShape(8.dp))
                                .clickable {
                                    notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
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
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Text(
                text = "RUN ONBOARDING GUIDE",
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp,
            )
        }
    }

    pairTargetHost?.let { (host, port) ->
        AlertDialog(
            onDismissRequest = { if (!pairingBusy) pairTargetHost = null },
            containerColor = CeVColors.SurfaceCard,
            title = {
                Text(
                    text = "Pair with $pairTargetName ($host:$port)",
                    color = CeVColors.TextPrimary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 14.sp,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Run `cevd pair` on desktop and enter the 6-digit PIN:",
                        color = CeVColors.TextSecondary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                    )
                    OutlinedTextField(
                        value = pairPin,
                        onValueChange = { if (it.length <= 6) pairPin = it.filter(Char::isDigit) },
                        singleLine = true,
                        placeholder = { Text("6-digit PIN") },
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
                    Text(if (pairingBusy) "PAIRING..." else "PAIR")
                }
            },
            dismissButton = {
                TextButton(enabled = !pairingBusy, onClick = { pairTargetHost = null }) {
                    Text("CANCEL")
                }
            },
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
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
        )
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
