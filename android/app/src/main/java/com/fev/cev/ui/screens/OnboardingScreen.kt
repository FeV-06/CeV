package com.fev.cev.ui.screens

import android.Manifest
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.HapticFeedbackConstants
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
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
import com.fev.cev.nativecore.NiriActions
import com.fev.cev.ui.components.QrScannerSheet
import com.fev.cev.ui.theme.AmoledPalette
import com.fev.cev.ui.theme.CeVColors
import com.fev.cev.ui.theme.CeVIcons
import com.fev.cev.ui.theme.CeVPalette
import com.fev.cev.ui.theme.ObsidianPalette
import com.fev.cev.ui.theme.cevSwitchColors
import com.fev.cev.ui.theme.cevTextFieldColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.roundToInt

@Composable
fun OnboardingScreen(
    savedHosts: List<SavedHost>,
    settings: CeVSettings,
    isConnected: Boolean,
    isConnecting: Boolean,
    activeHostLabel: String?,
    transportLabel: String,
    rttMs: Double?,
    connectError: String?,
    niriSnapshot: NiriSnapshot,
    onConnectHost: (SavedHost) -> Unit,
    onSaveHost: (SavedHost) -> Unit,
    onUpdateSettings: (CeVSettings) -> Unit,
    onFinish: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val animatorsEnabled = remember { ValueAnimator.areAnimatorsEnabled() }

    var step by remember { mutableIntStateOf(0) }
    var showQrScanner by remember { mutableStateOf(false) }
    var copiedTag by remember { mutableStateOf<String?>(null) }

    var scanning by remember { mutableStateOf(false) }
    var discovered by remember { mutableStateOf<List<DiscoveredHost>>(emptyList()) }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var manualUri by remember { mutableStateOf("") }
    var showManualUri by remember { mutableStateOf(false) }

    var pairTargetHost by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var pairTargetName by remember { mutableStateOf("arch-niri") }
    var pairPin by remember { mutableStateOf("") }
    var pairingBusy by remember { mutableStateOf(false) }

    fun tick(strong: Boolean = false) {
        if (settings.hapticsEnabled) {
            view.performHapticFeedback(
                if (strong) HapticFeedbackConstants.LONG_PRESS else HapticFeedbackConstants.KEYBOARD_TAP,
            )
        }
    }

    BackHandler(enabled = step > 0 && !showQrScanner) {
        tick()
        step -= 1
    }

    fun copyCommand(tag: String, cmd: String) {
        tick()
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("CeV command", cmd))
        copiedTag = tag
    }

    LaunchedEffect(copiedTag) {
        if (copiedTag != null) {
            delay(1800)
            copiedTag = null
        }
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
                statusMsg = "No LAN hosts replied on UDP 49153 — scan QR or plug in USB."
            }
            scanning = false
        }
    }

    LaunchedEffect(step) {
        if (step == 1) {
            scanLan()
        }
    }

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

    if (showQrScanner) {
        QrScannerSheet(
            haptics = settings.hapticsEnabled,
            onScanned = { host ->
                showQrScanner = false
                statusMsg = null
                onSaveHost(host)
                onConnectHost(host)
            },
            onPasteUri = {
                showQrScanner = false
                showManualUri = true
            },
            onClose = { showQrScanner = false },
        )
        return
    }

    val stepTags = listOf("01 DESKTOP", "02 LINK", "03 DEVICE", "04 CONTROL")

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CeVColors.BgApp)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        // Hardware instrument header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CeVDotMatrixMark(
                    amber = CeVColors.Amber,
                    muted = CeVColors.TextMuted,
                    modifier = Modifier.size(26.dp),
                )
                Column {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "CeV",
                            color = CeVColors.TextPrimary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp,
                            letterSpacing = (-0.3).sp,
                        )
                        Text(
                            text = "NIRI · HYPR",
                            color = CeVColors.Amber,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(5.dp))
                                .background(CeVColors.AmberSubtle)
                                .border(1.dp, CeVColors.AmberStroke, RoundedCornerShape(5.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                    Text(
                        text = stepTags[step],
                        color = CeVColors.TextMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                    )
                }
            }

            Box(
                modifier = Modifier
                    .heightIn(min = 40.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(CeVColors.SurfaceCard)
                    .border(1.dp, CeVColors.Border, RoundedCornerShape(8.dp))
                    .clickable {
                        tick()
                        onFinish()
                    }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Skip",
                    color = CeVColors.TextSecondary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.sp,
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        // Segmented step rail
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for (i in 0..3) {
                val active = i == step
                val done = i < step
                val fillFrac by animateFloatAsState(
                    targetValue = if (done || active) 1f else 0f,
                    animationSpec = tween(if (animatorsEnabled) 260 else 0),
                    label = "stepRail$i",
                )
                Box(
                    modifier = Modifier
                        .weight(if (active) 1.45f else 1f)
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(CeVColors.Border),
                ) {
                    if (fillFrac > 0f) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(fillFrac)
                                .fillMaxHeight()
                                .background(if (active) CeVColors.Amber else CeVColors.AmberDark),
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        // Animated step body
        AnimatedContent(
            targetState = step,
            transitionSpec = {
                if (!animatorsEnabled) {
                    fadeIn(tween(0)) togetherWith fadeOut(tween(0))
                } else {
                    val forward = targetState >= initialState
                    (slideInHorizontally(tween(240, easing = FastOutSlowInEasing)) { w ->
                        if (forward) w / 5 else -w / 5
                    } + fadeIn(tween(200))) togetherWith
                        (slideOutHorizontally(tween(180)) { w ->
                            if (forward) -w / 6 else w / 6
                        } + fadeOut(tween(150)))
                }
            },
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            label = "onboardingStep",
        ) { currentStep ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                when (currentStep) {
                    0 -> StepDesktopSetup(
                        copiedTag = copiedTag,
                        animatorsEnabled = animatorsEnabled,
                        onCopy = ::copyCommand,
                    )

                    1 -> StepPairAndConnect(
                        savedHosts = savedHosts,
                        isConnected = isConnected,
                        isConnecting = isConnecting,
                        activeHostLabel = activeHostLabel,
                        transportLabel = transportLabel,
                        rttMs = rttMs,
                        connectError = connectError,
                        statusMsg = statusMsg,
                        scanning = scanning,
                        discovered = discovered,
                        manualUri = manualUri,
                        showManualUri = showManualUri,
                        onToggleManualUri = { showManualUri = !showManualUri },
                        onManualUriChange = { manualUri = it },
                        onOpenQrScanner = {
                            tick(true)
                            showQrScanner = true
                        },
                        onRescan = ::scanLan,
                        onConnectHost = { h ->
                            tick()
                            onConnectHost(h)
                        },
                        onStartPinPair = { host, port, name ->
                            tick()
                            pairTargetHost = host to port
                            pairTargetName = name
                        },
                        onSubmitUri = {
                            val candidate = manualUri.ifBlank {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                            }
                            val parsed = parseCevUri(candidate, context)
                            if (parsed != null) {
                                onSaveHost(parsed)
                                onConnectHost(parsed)
                                manualUri = ""
                                statusMsg = null
                            } else {
                                statusMsg = "Invalid cev:// URI"
                            }
                        },
                    )

                    2 -> StepDeviceReadiness(
                        notifGranted = notifGranted,
                        batteryUnrestricted = batteryUnrestricted,
                        settings = settings,
                        onRequestNotif = {
                            tick()
                            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        },
                        onRequestBattery = {
                            tick()
                            val intent = Intent(
                                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:${context.packageName}"),
                            )
                            runCatching { context.startActivity(intent) }.onFailure {
                                runCatching {
                                    context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                }
                            }
                        },
                        onUpdateSettings = onUpdateSettings,
                    )

                    else -> StepControlsAndLiveCheck(
                        settings = settings,
                        isConnected = isConnected,
                        niriSnapshot = niriSnapshot,
                        onTick = ::tick,
                        onGoToPair = {
                            tick()
                            step = 1
                        },
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // Bottom thumb-zone navigation bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (step > 0) {
                OutlinedButton(
                    onClick = {
                        tick()
                        step -= 1
                    },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(0.42f).heightIn(min = 50.dp),
                ) {
                    Text(
                        text = "BACK",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                    )
                }
            }

            val primaryLabel = when (step) {
                0 -> "PAIR DESKTOP →"
                1 -> if (isConnected) "CONTINUE →" else "SKIP FOR NOW →"
                2 -> "CONTINUE →"
                else -> "START USING CEV"
            }
            Button(
                onClick = {
                    tick(step == 3)
                    if (step < 3) {
                        step += 1
                    } else {
                        onFinish()
                    }
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = CeVColors.Amber,
                    contentColor = CeVColors.BgApp,
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(1f).heightIn(min = 50.dp),
            ) {
                Text(
                    text = primaryLabel,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                )
            }
        }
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
                        text = "$host:$port · Enter the 6-digit PIN shown by `cevd setup` or `cevd pair`.",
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
                                statusMsg = null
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
private fun StepDesktopSetup(
    copiedTag: String?,
    animatorsEnabled: Boolean,
    onCopy: (String, String) -> Unit,
) {
    HardwareLinkHero(animatorsEnabled = animatorsEnabled)

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = "Hardware-grade control for Arch + Wayland",
            color = CeVColors.TextPrimary,
            fontWeight = FontWeight.Bold,
            fontSize = 22.sp,
            lineHeight = 27.sp,
            letterSpacing = (-0.4).sp,
        )
        Text(
            text = "240Hz+ unbuffered trackpad, gyro air-mouse, live keyboard sync, and direct Niri / Hyprland IPC over encrypted UDP + TCP.",
            color = CeVColors.TextSecondary,
            fontSize = 13.sp,
            lineHeight = 19.sp,
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(CeVColors.SurfaceRecessed)
            .border(1.dp, CeVColors.Border, RoundedCornerShape(16.dp)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(CeVColors.SurfaceCard)
                .padding(horizontal = 14.dp, vertical = 9.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "DESKTOP SETUP",
                color = CeVColors.TextSecondary,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 10.sp,
            )
            Text(
                text = "TUI · SYSTEMD",
                color = CeVColors.Amber,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 10.sp,
            )
        }
        HorizontalDivider(color = CeVColors.Border)

        TerminalCommandRow(
            index = "1",
            title = "One-click Arch installer (TUI)",
            subtitle = "Supports Niri, Hyprland, and manual/guided sudo",
            command = "curl -fsSL https://raw.githubusercontent.com/FeV-06/CeV/main/scripts/install-cevd.sh | bash",
            copied = copiedTag == "install",
            onCopy = { onCopy("install", "curl -fsSL https://raw.githubusercontent.com/FeV-06/CeV/main/scripts/install-cevd.sh | bash") },
        )
        HorizontalDivider(color = CeVColors.BorderSubtle)
        TerminalCommandRow(
            index = "2",
            title = "Run guided setup inside Niri or Hyprland",
            subtitle = "Checks /dev/uinput, compositor IPC, wl-clipboard, firewalld, enables cevd.service, and prints QR + PIN",
            command = "cevd setup",
            copied = copiedTag == "setup",
            onCopy = { onCopy("setup", "cevd setup") },
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TransportBadgeCard(
            icon = CeVIcons.Wifi,
            title = "Wi-Fi LAN",
            detail = "QR scan or UDP 49153",
            modifier = Modifier.weight(1f),
        )
        TransportBadgeCard(
            icon = CeVIcons.Usb,
            title = "USB Cable",
            detail = "Auto adb reverse",
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun HardwareLinkHero(animatorsEnabled: Boolean) {
    val amber = CeVColors.Amber
    val amberStroke = CeVColors.AmberStroke
    val dotColor = CeVColors.TextMuted.copy(alpha = 0.28f)
    val frameColor = CeVColors.TextSecondary
    val online = CeVColors.Online

    val pulse = if (animatorsEnabled) {
        val inf = rememberInfiniteTransition(label = "linkPulse")
        inf.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(1800, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "pulsePos",
        ).value
    } else {
        0.5f
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(126.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(CeVColors.SurfaceRecessed)
            .border(1.dp, CeVColors.Border, RoundedCornerShape(16.dp)),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val step = 18.dp.toPx()
            val dotR = 1.1.dp.toPx()
            var gx = step * 0.7f
            while (gx < size.width) {
                var gy = step * 0.7f
                while (gy < size.height) {
                    drawCircle(dotColor, dotR, Offset(gx, gy))
                    gy += step
                }
                gx += step
            }

            val cy = size.height * 0.41f
            val phoneW = 34.dp.toPx()
            val phoneH = 56.dp.toPx()
            val phoneX = size.width * 0.14f - phoneW * 0.5f
            val phoneY = cy - phoneH * 0.5f
            drawRoundRect(
                color = frameColor,
                topLeft = Offset(phoneX, phoneY),
                size = Size(phoneW, phoneH),
                cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
                style = Stroke(width = 1.6.dp.toPx()),
            )
            drawCircle(amber, 3.dp.toPx(), Offset(phoneX + phoneW * 0.5f, phoneY + phoneH * 0.46f))

            val monW = 76.dp.toPx()
            val monH = 48.dp.toPx()
            val monX = size.width * 0.84f - monW * 0.5f
            val monY = cy - monH * 0.5f
            drawRoundRect(
                color = frameColor,
                topLeft = Offset(monX, monY),
                size = Size(monW, monH),
                cornerRadius = CornerRadius(5.dp.toPx(), 5.dp.toPx()),
                style = Stroke(width = 1.6.dp.toPx()),
            )
            val pad = 5.dp.toPx()
            val colGap = 3.dp.toPx()
            val colW = (monW - pad * 2 - colGap * 2) / 3f
            val colH = monH - pad * 2
            for (c in 0..2) {
                val cx = monX + pad + c * (colW + colGap)
                drawRoundRect(
                    color = if (c == 1) amber else amberStroke,
                    topLeft = Offset(cx, monY + pad),
                    size = Size(colW, colH),
                    cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx()),
                    style = Stroke(width = if (c == 1) 1.5.dp.toPx() else 1.dp.toPx()),
                )
            }

            val lineStart = phoneX + phoneW + 12.dp.toPx()
            val lineEnd = monX - 12.dp.toPx()
            drawLine(
                color = amberStroke,
                start = Offset(lineStart, cy),
                end = Offset(lineEnd, cy),
                strokeWidth = 1.5.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f), 0f),
            )
            val packetX = lineStart + (lineEnd - lineStart) * pulse
            drawCircle(amber.copy(alpha = 0.28f), 8.dp.toPx(), Offset(packetX, cy))
            drawCircle(online, 3.2.dp.toPx(), Offset(packetX, cy))
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "240Hz+ TOUCH · GYRO",
                color = CeVColors.TextMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 9.sp,
            )
            Text(
                text = "0xC2 AEAD",
                color = CeVColors.Amber,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 9.sp,
            )
            Text(
                text = "uinput · WM IPC",
                color = CeVColors.TextMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 9.sp,
            )
        }
    }
}

@Composable
private fun TerminalCommandRow(
    index: String,
    title: String,
    subtitle: String,
    command: String,
    copied: Boolean,
    onCopy: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(CeVColors.AmberSubtle)
                    .border(1.dp, CeVColors.AmberStroke, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = index,
                    color = CeVColors.Amber,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.sp,
                )
            }
            Text(
                text = title,
                color = CeVColors.TextPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(CeVColors.BgApp)
                .border(
                    1.dp,
                    if (copied) CeVColors.Online else CeVColors.Border,
                    RoundedCornerShape(10.dp),
                )
                .clickable(onClick = onCopy)
                .padding(horizontal = 12.dp, vertical = 11.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "$ $command",
                color = CeVColors.AmberGlow,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = if (command.length > 32) 11.sp else 13.sp,
                lineHeight = 16.sp,
                modifier = Modifier.weight(1f),
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = if (copied) CeVIcons.CheckCircle else CeVIcons.ContentCopy,
                    contentDescription = "Copy command",
                    tint = if (copied) CeVColors.Online else CeVColors.Amber,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    text = if (copied) "COPIED" else "COPY",
                    color = if (copied) CeVColors.Online else CeVColors.Amber,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.sp,
                )
            }
        }

        Text(
            text = subtitle,
            color = CeVColors.TextSecondary,
            fontSize = 12.sp,
            lineHeight = 17.sp,
        )
    }
}

@Composable
private fun TransportBadgeCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    detail: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(CeVColors.SurfaceCard)
            .border(1.dp, CeVColors.Border, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Icon(icon, contentDescription = null, tint = CeVColors.Amber, modifier = Modifier.size(18.dp))
        Column {
            Text(
                text = title,
                color = CeVColors.TextPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 12.sp,
            )
            Text(
                text = detail,
                color = CeVColors.TextSecondary,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
            )
        }
    }
}

@Composable
private fun StepPairAndConnect(
    savedHosts: List<SavedHost>,
    isConnected: Boolean,
    isConnecting: Boolean,
    activeHostLabel: String?,
    transportLabel: String,
    rttMs: Double?,
    connectError: String?,
    statusMsg: String?,
    scanning: Boolean,
    discovered: List<DiscoveredHost>,
    manualUri: String,
    showManualUri: Boolean,
    onToggleManualUri: () -> Unit,
    onManualUriChange: (String) -> Unit,
    onOpenQrScanner: () -> Unit,
    onRescan: () -> Unit,
    onConnectHost: (SavedHost) -> Unit,
    onStartPinPair: (String, Int, String) -> Unit,
    onSubmitUri: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = "Pair your desktop",
            color = CeVColors.TextPrimary,
            fontWeight = FontWeight.Bold,
            fontSize = 21.sp,
            letterSpacing = (-0.3).sp,
        )
        Text(
            text = "Scan the QR printed by `cevd setup`, or pick a host below.",
            color = CeVColors.TextSecondary,
            fontSize = 13.sp,
        )
    }

    if (isConnected) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(CeVColors.AmberSubtle)
                .border(1.dp, CeVColors.Online, RoundedCornerShape(14.dp))
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(CeVColors.Online),
            )
            Column(modifier = Modifier.weight(1f)) {
                val rttStr = rttMs?.let { " · ${"%.1f".format(it)}ms" } ?: ""
                Text(
                    text = "Connected to ${activeHostLabel ?: "Desktop"}",
                    color = CeVColors.Online,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                )
                Text(
                    text = "$transportLabel$rttStr",
                    color = CeVColors.TextSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                )
            }
            Icon(
                imageVector = CeVIcons.CheckCircle,
                contentDescription = "Connected",
                tint = CeVColors.Online,
                modifier = Modifier.size(22.dp),
            )
        }
    } else if (isConnecting) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(CeVColors.SurfaceCard)
                .border(1.dp, CeVColors.AmberStroke, RoundedCornerShape(12.dp))
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(CeVColors.Amber))
            Text(
                text = "Connecting to ${activeHostLabel ?: "host"}...",
                color = CeVColors.Amber,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
        }
    }

    (connectError ?: statusMsg)?.let { msg ->
        Text(
            text = msg,
            color = if (connectError != null) CeVColors.Offline else CeVColors.Amber,
            fontSize = 12.sp,
        )
    }

    val amber = CeVColors.Amber
    val dotColor = CeVColors.TextMuted.copy(alpha = 0.25f)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(CeVColors.SurfaceRecessed)
            .border(1.dp, CeVColors.AmberStroke, RoundedCornerShape(16.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(CeVColors.BgApp)
                    .border(1.dp, CeVColors.Border, RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val step = 10.dp.toPx()
                    var x = step * 0.6f
                    while (x < size.width) {
                        var y = step * 0.6f
                        while (y < size.height) {
                            drawCircle(dotColor, 0.9.dp.toPx(), Offset(x, y))
                            y += step
                        }
                        x += step
                    }
                    val m = 7.dp.toPx()
                    val c = 9.dp.toPx()
                    val s = 2.dp.toPx()
                    drawLine(amber, Offset(m, m), Offset(m + c, m), s, StrokeCap.Round)
                    drawLine(amber, Offset(m, m), Offset(m, m + c), s, StrokeCap.Round)
                    drawLine(amber, Offset(size.width - m - c, m), Offset(size.width - m, m), s, StrokeCap.Round)
                    drawLine(amber, Offset(size.width - m, m), Offset(size.width - m, m + c), s, StrokeCap.Round)
                    drawLine(amber, Offset(m, size.height - m - c), Offset(m, size.height - m), s, StrokeCap.Round)
                    drawLine(amber, Offset(m, size.height - m), Offset(m + c, size.height - m), s, StrokeCap.Round)
                    drawLine(amber, Offset(size.width - m - c, size.height - m), Offset(size.width - m, size.height - m), s, StrokeCap.Round)
                    drawLine(amber, Offset(size.width - m, size.height - m - c), Offset(size.width - m, size.height - m), s, StrokeCap.Round)
                }
                Icon(
                    imageVector = CeVIcons.QrCodeScanner,
                    contentDescription = null,
                    tint = CeVColors.Amber,
                    modifier = Modifier.size(22.dp),
                )
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Instant QR Pairing",
                    color = CeVColors.TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                )
                Text(
                    text = "Offline CameraX + ZXing scanner. Imports host, port, and 256-bit key in one scan.",
                    color = CeVColors.TextSecondary,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                )
            }
        }

        Button(
            onClick = onOpenQrScanner,
            colors = ButtonDefaults.buttonColors(
                containerColor = CeVColors.Amber,
                contentColor = CeVColors.BgApp,
            ),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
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
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "OTHER WAYS TO LINK",
            color = CeVColors.TextMuted,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 10.sp,
        )
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(CeVColors.SurfaceCard)
                .border(1.dp, CeVColors.Border, RoundedCornerShape(8.dp))
                .clickable(enabled = !scanning) { onRescan() }
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(CeVIcons.Refresh, contentDescription = null, tint = CeVColors.Amber, modifier = Modifier.size(13.dp))
            Text(
                text = if (scanning) "SCANNING..." else "RESCAN LAN",
                color = CeVColors.Amber,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 10.sp,
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(CeVColors.SurfaceCard)
            .border(1.dp, CeVColors.Border, RoundedCornerShape(14.dp)),
    ) {
        for (d in discovered) {
            val existing = savedHosts.find { it.host == d.ip && it.port == d.port }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        if (existing != null) onConnectHost(existing)
                        else onStartPinPair(d.ip, d.port, d.name)
                    }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(CeVIcons.Wifi, contentDescription = null, tint = CeVColors.Online, modifier = Modifier.size(18.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = d.name,
                        color = CeVColors.TextPrimary,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                    )
                    Text(
                        text = buildString {
                            append("${d.ip}:${d.port}")
                            append(if (d.niri) " · WM ready" else " · uinput")
                            if (d.pairing) append(" · PIN OPEN")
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
            HorizontalDivider(color = CeVColors.BorderSubtle)
        }

        val defaultPsk = savedHosts.firstOrNull()?.pskHex
        Row(
            modifier = Modifier
                .fillMaxWidth()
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
                        onStartPinPair("127.0.0.1", 49152, "USB (adb)")
                    }
                }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(CeVIcons.Usb, contentDescription = null, tint = CeVColors.Amber, modifier = Modifier.size(18.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "USB ADB Tunnel",
                    color = CeVColors.TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                )
                Text(
                    text = "127.0.0.1:49152 · ${if (defaultPsk != null) "Ready over USB" else "Pair with 6-digit PIN"}",
                    color = CeVColors.TextSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                )
            }
            Text(
                text = if (defaultPsk != null) "CONNECT" else "PAIR PIN",
                color = CeVColors.Amber,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp,
            )
        }

        HorizontalDivider(color = CeVColors.BorderSubtle)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onToggleManualUri() }
                .padding(horizontal = 14.dp, vertical = 11.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Paste cev:// URI manually",
                color = CeVColors.TextSecondary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = if (showManualUri) "HIDE" else "OPEN",
                color = CeVColors.Amber,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 10.sp,
            )
        }

        if (showManualUri) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = manualUri,
                    onValueChange = onManualUriChange,
                    placeholder = { Text("cev://192.168.1.x:49152?k=...", fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    colors = cevTextFieldColors(),
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = onSubmitUri,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(
                        text = if (manualUri.isBlank()) "PASTE" else "ADD",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun StepDeviceReadiness(
    notifGranted: Boolean,
    batteryUnrestricted: Boolean,
    settings: CeVSettings,
    onRequestNotif: () -> Unit,
    onRequestBattery: () -> Unit,
    onUpdateSettings: (CeVSettings) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = "Phone & HyperOS readiness",
            color = CeVColors.TextPrimary,
            fontWeight = FontWeight.Bold,
            fontSize = 21.sp,
            letterSpacing = (-0.3).sp,
        )
        Text(
            text = "Keep active links stable while CeV's 30s idle disconnect protects battery.",
            color = CeVColors.TextSecondary,
            fontSize = 13.sp,
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(CeVColors.SurfaceCard)
            .border(1.dp, CeVColors.Border, RoundedCornerShape(16.dp)),
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            PermissionRow(
                title = "Keep-Alive Notification",
                subtitle = if (notifGranted) {
                    "Shows 30s background grace timer & quick Disconnect."
                } else {
                    "Needed on Android 13+ so brief app switches stay connected."
                },
                granted = notifGranted,
                onAllow = onRequestNotif,
            )
            HorizontalDivider(color = CeVColors.BorderSubtle)
        }
        PermissionRow(
            title = "Unrestricted Battery",
            subtitle = if (batteryUnrestricted) {
                "OEM background killers won't throttle Wi-Fi latency."
            } else {
                "Recommended on HyperOS/MIUI. CeV still disconnects after 30s idle."
            },
            granted = batteryUnrestricted,
            onAllow = onRequestBattery,
        )
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(CeVColors.AmberSubtle)
            .border(1.dp, CeVColors.AmberStroke, RoundedCornerShape(14.dp))
            .padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(7.dp))
                .background(CeVColors.Amber)
                .padding(horizontal = 9.dp, vertical = 6.dp),
        ) {
            Text(
                text = "NIRI",
                color = CeVColors.BgApp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 10.sp,
            )
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = "HyperOS 3-finger screenshot conflict",
                color = CeVColors.AmberGlow,
                fontWeight = FontWeight.SemiBold,
                fontSize = 12.sp,
            )
            Text(
                text = "HyperOS intercepts 3-finger vertical swipes. Toggle the NIRI / HYPR pill on the trackpad for 1-finger workspace/window swipes.",
                color = CeVColors.TextSecondary,
                fontSize = 11.sp,
                lineHeight = 16.sp,
            )
        }
    }

    Text(
        text = "SURFACE THEME",
        color = CeVColors.TextMuted,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Bold,
        fontSize = 10.sp,
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ThemeSwatchCard(
            title = "Obsidian Studio",
            hex = "#0C0A09",
            palette = ObsidianPalette,
            selected = !settings.amoledMode,
            onClick = { onUpdateSettings(settings.copy(amoledMode = false)) },
            modifier = Modifier.weight(1f),
        )
        ThemeSwatchCard(
            title = "AMOLED Stealth",
            hex = "#000000",
            palette = AmoledPalette,
            selected = settings.amoledMode,
            onClick = { onUpdateSettings(settings.copy(amoledMode = true)) },
            modifier = Modifier.weight(1f),
        )
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(CeVColors.SurfaceCard)
            .border(1.dp, CeVColors.Border, RoundedCornerShape(14.dp))
            .padding(horizontal = 14.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Haptic Feedback",
                color = CeVColors.TextPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
            )
            Text(
                text = "Tactile ticks on clicks, keycaps, and Niri swipes",
                color = CeVColors.TextSecondary,
                fontSize = 11.sp,
            )
        }
        Switch(
            checked = settings.hapticsEnabled,
            onCheckedChange = { onUpdateSettings(settings.copy(hapticsEnabled = it)) },
            colors = cevSwitchColors(),
        )
    }
}

@Composable
private fun ThemeSwatchCard(
    title: String,
    hex: String,
    palette: CeVPalette,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(palette.bgApp)
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = if (selected) palette.amber else CeVColors.Border,
                shape = RoundedCornerShape(14.dp),
            )
            .clickable(onClick = onClick)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(42.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(palette.surfaceRecessed)
                .border(1.dp, palette.border, RoundedCornerShape(8.dp)),
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val step = 10.dp.toPx()
                var x = step * 0.7f
                while (x < size.width) {
                    var y = step * 0.7f
                    while (y < size.height) {
                        drawCircle(palette.textMuted.copy(alpha = 0.35f), 0.9.dp.toPx(), Offset(x, y))
                        y += step
                    }
                    x += step
                }
                drawCircle(palette.amber.copy(alpha = 0.22f), 9.dp.toPx(), Offset(size.width * 0.68f, size.height * 0.55f))
                drawCircle(palette.amber, 2.5.dp.toPx(), Offset(size.width * 0.68f, size.height * 0.55f))
            }
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(palette.amber)
                    .padding(horizontal = 5.dp, vertical = 1.dp),
            ) {
                Text(
                    text = if (selected) "ACTIVE" else "PREVIEW",
                    color = palette.bgApp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 8.sp,
                )
            }
        }
        Column {
            Text(
                text = title,
                color = palette.textPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 12.sp,
            )
            Text(
                text = hex,
                color = palette.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
            )
        }
    }
}

@Composable
private fun StepControlsAndLiveCheck(
    settings: CeVSettings,
    isConnected: Boolean,
    niriSnapshot: NiriSnapshot,
    onTick: (Boolean) -> Unit,
    onGoToPair: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = "Controls & live check",
            color = CeVColors.TextPrimary,
            fontWeight = FontWeight.Bold,
            fontSize = 21.sp,
            letterSpacing = (-0.3).sp,
        )
        Text(
            text = "Core gestures and tactile controls — test them live below.",
            color = CeVColors.TextSecondary,
            fontSize = 13.sp,
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        GestureTile(
            kind = 0,
            title = "1F Move & Tap",
            detail = "Tap = LMB · 2× hold = drag",
            modifier = Modifier.weight(1f),
        )
        GestureTile(
            kind = 1,
            title = "2F Tap & Scroll",
            detail = "Tap = RMB · Drag = scroll",
            modifier = Modifier.weight(1f),
        )
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        GestureTile(
            kind = 2,
            title = "2F Pinch Zoom",
            detail = "Pinch out/in zooms app",
            modifier = Modifier.weight(1f),
        )
        GestureTile(
            kind = 3,
            title = "WM & GYRO",
            detail = "1F swipes · Air-mouse + scroll",
            modifier = Modifier.weight(1f),
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(CeVColors.SurfaceCard)
            .border(1.dp, CeVColors.Border, RoundedCornerShape(14.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            MiniKeycap("SUPER", active = false)
            MiniKeycap("SHIFT*", active = true)
            MiniKeycap("LIVE", active = true)
            MiniKeycap("PULL", active = false)
            MiniKeycap("30s WAKE", active = false)
        }
        Text(
            text = "Tap modifiers to latch, double-tap to lock (*). Tap inside the live text bar to move the desktop cursor, or PULL from GUI boxes. Idle links wake & replay your tap automatically.",
            color = CeVColors.TextSecondary,
            fontSize = 11.sp,
            lineHeight = 16.sp,
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(CeVColors.SurfaceCard)
            .border(
                1.dp,
                if (isConnected) CeVColors.AmberStroke else CeVColors.Border,
                RoundedCornerShape(16.dp),
            )
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "LIVE INPUT CHECK",
                color = if (isConnected) CeVColors.Amber else CeVColors.TextMuted,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 10.sp,
            )
            Text(
                text = if (isConnected) {
                    niriSnapshot.focusedWindow?.appId ?: "CONNECTED"
                } else {
                    "OFFLINE"
                },
                color = if (isConnected) CeVColors.Online else CeVColors.TextMuted,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (isConnected) {
            var reticlePos by remember { mutableStateOf<Offset?>(null) }
            var testMoved by remember { mutableStateOf(false) }
            val dotColor = CeVColors.TextMuted.copy(alpha = 0.32f)
            val amber = CeVColors.Amber

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(96.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(CeVColors.SurfaceRecessed)
                    .border(1.dp, CeVColors.Border, RoundedCornerShape(12.dp))
                    .pointerInput(settings.pointerSensitivity) {
                        detectDragGestures(
                            onDragStart = { pos -> reticlePos = pos },
                            onDragEnd = { reticlePos = null },
                            onDragCancel = { reticlePos = null },
                        ) { change, dragAmount ->
                            change.consume()
                            reticlePos = change.position
                            val scale = settings.pointerSensitivity * 16f
                            val dxQ4 = (dragAmount.x * scale).roundToInt()
                            val dyQ4 = (dragAmount.y * scale).roundToInt()
                            if (dxQ4 != 0 || dyQ4 != 0) {
                                testMoved = true
                                NativeCore.sendMouseDelta(dxQ4, dyQ4)
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val step = 20.dp.toPx()
                    var x = step * 0.8f
                    while (x < size.width) {
                        var y = step * 0.8f
                        while (y < size.height) {
                            drawCircle(dotColor, 1.1.dp.toPx(), Offset(x, y))
                            y += step
                        }
                        x += step
                    }
                    reticlePos?.let { p ->
                        drawCircle(amber.copy(alpha = 0.22f), 22.dp.toPx(), p)
                        drawCircle(amber, 4.dp.toPx(), p)
                    }
                }
                Text(
                    text = if (testMoved) "Desktop cursor responding" else "Drag here to test desktop cursor",
                    color = if (testMoved) CeVColors.Online else CeVColors.TextSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        onTick(false)
                        NativeCore.centerCursor()
                    },
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                ) {
                    Text(
                        text = "CENTER CURSOR",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp,
                    )
                }
                OutlinedButton(
                    onClick = {
                        onTick(true)
                        NativeCore.sendNiriAction(NiriActions.TOGGLE_OVERVIEW, 0, "")
                    },
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                ) {
                    Text(
                        text = "TEST OVERVIEW",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp,
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Pair a desktop to test live cursor & compositor actions.",
                    color = CeVColors.TextSecondary,
                    fontSize = 12.sp,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                OutlinedButton(
                    onClick = onGoToPair,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.heightIn(min = 44.dp),
                ) {
                    Text(
                        text = "PAIR NOW",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun GestureTile(
    kind: Int,
    title: String,
    detail: String,
    modifier: Modifier = Modifier,
) {
    val amber = CeVColors.Amber
    val muted = CeVColors.TextSecondary
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(CeVColors.SurfaceCard)
            .border(1.dp, CeVColors.Border, RoundedCornerShape(14.dp))
            .padding(11.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Canvas(modifier = Modifier.size(width = 44.dp, height = 24.dp)) {
            val cy = size.height * 0.5f
            when (kind) {
                0 -> {
                    drawCircle(amber.copy(alpha = 0.22f), 8.dp.toPx(), Offset(10.dp.toPx(), cy))
                    drawCircle(amber, 3.5.dp.toPx(), Offset(10.dp.toPx(), cy))
                    drawLine(muted, Offset(18.dp.toPx(), cy), Offset(36.dp.toPx(), cy), 1.6.dp.toPx(), StrokeCap.Round)
                    drawLine(muted, Offset(31.dp.toPx(), cy - 4.dp.toPx()), Offset(36.dp.toPx(), cy), 1.6.dp.toPx(), StrokeCap.Round)
                    drawLine(muted, Offset(31.dp.toPx(), cy + 4.dp.toPx()), Offset(36.dp.toPx(), cy), 1.6.dp.toPx(), StrokeCap.Round)
                }
                1 -> {
                    drawCircle(amber.copy(alpha = 0.22f), 7.dp.toPx(), Offset(11.dp.toPx(), cy))
                    drawCircle(amber, 3.dp.toPx(), Offset(11.dp.toPx(), cy))
                    drawCircle(amber.copy(alpha = 0.22f), 7.dp.toPx(), Offset(24.dp.toPx(), cy))
                    drawCircle(amber, 3.dp.toPx(), Offset(24.dp.toPx(), cy))
                    drawLine(muted, Offset(34.dp.toPx(), 5.dp.toPx()), Offset(34.dp.toPx(), size.height - 5.dp.toPx()), 1.6.dp.toPx(), StrokeCap.Round)
                }
                2 -> {
                    val p1 = Offset(9.dp.toPx(), cy + 5.dp.toPx())
                    val p2 = Offset(33.dp.toPx(), cy - 5.dp.toPx())
                    drawCircle(amber, 3.dp.toPx(), p1)
                    drawCircle(amber, 3.dp.toPx(), p2)
                    drawLine(muted, Offset(14.dp.toPx(), cy + 3.dp.toPx()), Offset(28.dp.toPx(), cy - 3.dp.toPx()), 1.5.dp.toPx(), StrokeCap.Round)
                    drawLine(muted, Offset(24.dp.toPx(), cy - 4.dp.toPx()), Offset(28.dp.toPx(), cy - 3.dp.toPx()), 1.5.dp.toPx(), StrokeCap.Round)
                    drawLine(muted, Offset(26.dp.toPx(), cy + 1.dp.toPx()), Offset(28.dp.toPx(), cy - 3.dp.toPx()), 1.5.dp.toPx(), StrokeCap.Round)
                }
                else -> {
                    drawRoundRect(
                        color = amber,
                        topLeft = Offset(2.dp.toPx(), 4.dp.toPx()),
                        size = Size(38.dp.toPx(), 16.dp.toPx()),
                        cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                        style = Stroke(width = 1.5.dp.toPx()),
                    )
                    drawCircle(amber, 2.5.dp.toPx(), Offset(12.dp.toPx(), cy))
                    drawCircle(muted, 2.5.dp.toPx(), Offset(21.dp.toPx(), cy))
                    drawCircle(amber, 2.5.dp.toPx(), Offset(30.dp.toPx(), cy))
                }
            }
        }
        Text(
            text = title,
            color = CeVColors.TextPrimary,
            fontWeight = FontWeight.SemiBold,
            fontSize = 12.sp,
        )
        Text(
            text = detail,
            color = CeVColors.TextSecondary,
            fontSize = 11.sp,
            lineHeight = 14.sp,
        )
    }
}

@Composable
private fun MiniKeycap(label: String, active: Boolean) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (active) CeVColors.AmberSubtle else CeVColors.SurfaceElevated)
            .border(
                1.dp,
                if (active) CeVColors.Amber else CeVColors.Border,
                RoundedCornerShape(6.dp),
            )
            .padding(horizontal = 7.dp, vertical = 4.dp),
    ) {
        Text(
            text = label,
            color = if (active) CeVColors.Amber else CeVColors.TextSecondary,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 9.sp,
        )
    }
}

@Composable
private fun CeVDotMatrixMark(
    amber: Color,
    muted: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val step = size.minDimension / 3f
        val r = step * 0.22f
        for (row in 0..2) {
            for (col in 0..2) {
                val cx = step * (col + 0.5f)
                val cy = step * (row + 0.5f)
                val isAccent = (row == 1 && col == 1) || (row == 0 && col == 2) || (row == 2 && col == 0)
                drawCircle(if (isAccent) amber else muted.copy(alpha = 0.45f), r, Offset(cx, cy))
            }
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    onAllow: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                color = CeVColors.TextPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
            )
            Text(
                text = subtitle,
                color = if (granted) CeVColors.Online else CeVColors.TextSecondary,
                fontSize = 11.sp,
                lineHeight = 15.sp,
            )
        }
        if (granted) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(CeVColors.Online.copy(alpha = 0.14f))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(CeVIcons.CheckCircle, contentDescription = null, tint = CeVColors.Online, modifier = Modifier.size(13.dp))
                Text(
                    text = "OK",
                    color = CeVColors.Online,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.sp,
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .heightIn(min = 40.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(CeVColors.AmberSubtle)
                    .border(1.dp, CeVColors.Amber, RoundedCornerShape(8.dp))
                    .clickable(onClick = onAllow)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "ALLOW",
                    color = CeVColors.Amber,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp,
                )
            }
        }
    }
}
