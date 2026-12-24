package com.fev.cev.ui.screens

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fev.cev.data.CeVSettings
import com.fev.cev.data.LiveTextState
import com.fev.cev.data.StickyMods
import com.fev.cev.nativecore.NativeCore
import com.fev.cev.ui.components.DisplayKeyBridge
import com.fev.cev.ui.theme.CeVColors
import com.fev.cev.ui.theme.cevTextFieldColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.util.Locale

object DisplayFrames {
    var bitmap by mutableStateOf<Bitmap?>(null)
    var status by mutableStateOf("Select a desktop")
    /** True while a viewer session is live. The idle-disconnect monitor treats this as active use. */
    var sessionActive by mutableStateOf(false)
    var fps by mutableStateOf(0)
    private var framesInWindow = 0
    private var windowStart = 0L
    private val parts = mutableListOf<String>()
    private var pending = false
    private var requestAt = 0L

    fun request(command: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (pending && now - requestAt < 10000) return
        pending = true; requestAt = now
        NativeCore.nativeSendMacro(command)
    }

    fun reset() {
        pending = false; parts.clear(); bitmap = null; status = "Disconnected"
        fps = 0; framesInWindow = 0; windowStart = 0L; sessionActive = false
    }

    fun receive(state: JsonObject) {
        when (state["kind"]?.jsonPrimitive?.content) {
            "display_device" -> { status = "Choose a desktop" }
            "display" -> {
                pending = false
                val error = state["error"]?.jsonPrimitive?.content
                status = error ?: "Ready"
            }
            "display_frame" -> {
                val index = state["index"]?.jsonPrimitive?.intOrNull ?: return
                val count = state["count"]?.jsonPrimitive?.intOrNull ?: return
                val data = state["hex"]?.jsonPrimitive?.content ?: return
                if (count !in 1..125 || data.length > 32000) return
                if (index == 0) parts.clear()
                if (index != parts.size || index >= count) { parts.clear(); return }
                parts.add(data)
                if (parts.size == count) {
                    pending = false
                    val hex = parts.joinToString(""); parts.clear()
                    if (hex.length > 4000000 || hex.length % 2 != 0) return
                    val bytes = runCatching {
                        ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
                    }.getOrNull() ?: return
                    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    bitmap = decoded
                    status = if (decoded == null) "Invalid frame" else "Connected"
                    if (decoded != null) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (windowStart == 0L) windowStart = now
                        framesInWindow++
                        val span = now - windowStart
                        if (span >= 1000L) {
                            fps = (framesInWindow * 1000L / span).toInt()
                            framesInWindow = 0
                            windowStart = now
                        }
                    }
                }
            }
        }
    }
}

/* ------------------------------------------------------------------ */
/* Primitives                                                          */
/* ------------------------------------------------------------------ */

@Composable
private fun DeckButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    height: Dp = 48.dp,
    width: Dp? = null,
) {
    val bg = if (active) CeVColors.AmberSubtle else CeVColors.SurfaceElevated
    val stroke = if (active) CeVColors.AmberStroke else CeVColors.Border
    val fg = if (active) CeVColors.AmberGlow else CeVColors.TextPrimary
    Box(
        modifier = modifier
            .then(if (width != null) Modifier.width(width) else Modifier)
            .height(height)
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .border(1.dp, stroke, RoundedCornerShape(12.dp))
            .clickable { NativeCore.notifyUserActivity(); onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = fg,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ModeBadge(mode: String?) {
    val active = mode != null
    val label = when (mode) {
        "existing" -> "EXISTING"
        "remote" -> "REMOTE"
        else -> "IDLE"
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) CeVColors.AmberSubtle else CeVColors.SurfaceCard)
            .border(1.dp, if (active) CeVColors.AmberStroke else CeVColors.Border, RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Text(
            label,
            color = if (active) CeVColors.AmberGlow else CeVColors.TextMuted,
            style = MaterialTheme.typography.labelMedium,
            fontFamily = FontFamily.Monospace,
            letterSpacing = 0.8.sp,
        )
    }
}

@Composable
private fun TelemetryBlock(rttMs: Double?, fps: Int, horizontal: Boolean = false) {
    val dot = if (fps > 0) CeVColors.Online else CeVColors.TextMuted
    val fpsText = if (fps > 0) "$fps fps" else "\u2014 fps"
    val rttText = rttMs?.let { String.format(Locale.US, "%.0f ms", it) } ?: "\u2014 ms"
    val mono = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace)
    if (horizontal) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(dot))
            Text("$fpsText \u00b7 $rttText", color = CeVColors.TextSecondary, style = mono)
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(dot))
                Text(fpsText, color = CeVColors.TextSecondary, style = mono)
            }
            Text(rttText, color = CeVColors.TextMuted, style = mono)
        }
    }
}

@Composable
private fun StatusPill(connected: Boolean, status: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(if (connected) CeVColors.Online else CeVColors.Offline))
        Text(
            status,
            color = CeVColors.TextSecondary,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/* ------------------------------------------------------------------ */
/* Desktop frame with direct tap + ripple (absolute click)             */
/* ------------------------------------------------------------------ */

@Composable
private fun FrameBox(
    frame: Bitmap,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val ripple = remember { Animatable(1f) }
    var rippleAt by remember { mutableStateOf(Offset.Zero) }
    val amber = CeVColors.Amber
    val hairline = CeVColors.Border

    Box(
        modifier = modifier
            .border(1.dp, hairline)
            .pointerInput(frame.width, frame.height) {
                detectTapGestures { point ->
                    val px = ((point.x / size.width) * 65535f).toInt().coerceIn(0, 65535)
                    val py = ((point.y / size.height) * 65535f).toInt().coerceIn(0, 65535)
                    rippleAt = point
                    scope.launch {
                        ripple.snapTo(0f)
                        ripple.animateTo(1f, tween(240))
                    }
                    NativeCore.sendMacro("cev.display.click:$px,$py")
                }
            },
    ) {
        Image(
            frame.asImageBitmap(),
            "Desktop screen",
            contentScale = ContentScale.FillBounds,
            modifier = Modifier.fillMaxSize(),
        )
        Canvas(Modifier.fillMaxSize()) {
            val v = ripple.value
            if (v < 1f) {
                drawCircle(
                    color = amber.copy(alpha = 0.6f * (1f - v)),
                    radius = 10.dp.toPx() + 22.dp.toPx() * v,
                    center = rippleAt,
                )
            }
        }
    }
}

/* ------------------------------------------------------------------ */
/* Empty state                                                         */
/* ------------------------------------------------------------------ */

@Composable
private fun EmptyState(
    connected: Boolean,
    onStartExisting: () -> Unit,
    onStartRemote: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .widthIn(max = 420.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(CeVColors.SurfaceCard)
            .border(1.dp, CeVColors.Border, RoundedCornerShape(18.dp))
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            "NO DESKTOP RUNNING",
            color = CeVColors.TextMuted,
            style = MaterialTheme.typography.labelMedium,
            fontFamily = FontFamily.Monospace,
            letterSpacing = 1.2.sp,
        )
        Text(
            if (connected) "Pick a desktop to start streaming" else "Not connected to a host",
            color = CeVColors.TextPrimary,
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        if (connected) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                DeckButton("EXISTING", onStartExisting, Modifier.weight(1f))
                DeckButton("REMOTE", onStartRemote, Modifier.weight(1f))
            }
            Text(
                "Existing mirrors your logged-in desktop. Remote starts a separate nested compositor.",
                color = CeVColors.TextMuted,
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/* ------------------------------------------------------------------ */
/* Viewer: real trackpad instrument + desktop frame                    */
/* ------------------------------------------------------------------ */

@Composable
private fun DesktopViewer(
    frame: Bitmap?,
    mode: String?,
    connected: Boolean,
    settings: CeVSettings,
    onUpdateSettings: (CeVSettings) -> Unit,
    rttMs: Double?,
    fullscreen: Boolean,
    padFirst: Boolean,
    onTogglePadFirst: () -> Unit,
    padOpen: Boolean,
    onPadOpen: (Boolean) -> Unit,
    mods: StickyMods,
    onModsChange: (StickyMods) -> Unit,
    liveText: LiveTextState,
    onLiveTextChange: (LiveTextState) -> Unit,
    imeVisible: Boolean,
    onToggleIme: () -> Unit,
    isForeground: Boolean,
    isConnected: Boolean,
    idleDisconnected: Boolean,
    onExit: () -> Unit,
    onEnd: () -> Unit,
    onStartExisting: () -> Unit,
    onStartRemote: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val animatorsEnabled = remember { android.animation.ValueAnimator.areAnimatorsEnabled() }

    @Composable
    fun Instrument(mod: Modifier) {
        TrackpadScreen(
            couch = null,
            settings = settings,
            onUpdateSettings = onUpdateSettings,
            mods = mods,
            onModsChange = onModsChange,
            liveText = liveText,
            onLiveTextChange = onLiveTextChange,
            onDesktopPointerClick = { onLiveTextChange(liveText.markDesynced()) },
            imeVisible = imeVisible,
            onToggleIme = onToggleIme,
            isForeground = isForeground,
            isConnected = isConnected,
            idleDisconnected = idleDisconnected,
            compositorLabel = "NIRI",
            desktop = true,
            sink = DisplaySink,
            keyBridge = DisplayKeyBridge,
            stackedLayout = true,
            modifier = mod,
        )
    }

    @Composable
    fun FramePane(mod: Modifier) {
        Box(mod.background(Color.Black), contentAlignment = Alignment.Center) {
            if (frame != null) {
                val aspect = frame.width.toFloat() / frame.height
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val fitW = minOf(maxWidth, maxHeight * aspect)
                    val fitH = fitW / aspect
                    FrameBox(frame, Modifier.size(fitW, fitH).align(Alignment.Center))
                }
            } else {
                EmptyState(
                    connected = connected,
                    onStartExisting = onStartExisting,
                    onStartRemote = onStartRemote,
                    modifier = Modifier.align(Alignment.Center).padding(16.dp),
                )
            }
        }
    }

    BoxWithConstraints(modifier.background(Color.Black)) {
        val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
        val split = settings.displayMode == 0

        if (landscape) {
            if (padFirst) {
                Box(Modifier.fillMaxSize()) {
                    Instrument(Modifier.fillMaxSize())
                    FramePane(
                        Modifier
                            .align(Alignment.BottomStart)
                            .padding(8.dp)
                            .fillMaxWidth(0.34f)
                            .aspectRatio(16f / 9f)
                            .clip(RoundedCornerShape(10.dp))
                            .border(1.dp, CeVColors.AmberStroke, RoundedCornerShape(10.dp)),
                    )
                }
            } else if (split) {
                Row(Modifier.fillMaxSize()) {
                    FramePane(Modifier.weight(0.57f).fillMaxHeight())
                    Instrument(Modifier.weight(0.43f).fillMaxHeight())
                }
            } else {
                Box(Modifier.fillMaxSize()) {
                    FramePane(Modifier.fillMaxSize())
                    AnimatedVisibility(
                        visible = padOpen,
                        enter = if (animatorsEnabled) slideInHorizontally(tween(200)) { it } + fadeIn(tween(160)) else fadeIn(tween(0)),
                        exit = if (animatorsEnabled) slideOutHorizontally(tween(180)) { it } + fadeOut(tween(140)) else fadeOut(tween(0)),
                    ) {
                        Box(
                            Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(0.43f)
                                .background(CeVColors.BgApp),
                        ) {
                            Instrument(Modifier.fillMaxSize())
                        }
                    }
                    if (!padOpen) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .padding(end = 8.dp)
                                .height(56.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(CeVColors.AmberSubtle)
                                .border(1.dp, CeVColors.Amber, RoundedCornerShape(12.dp))
                                .clickable { NativeCore.notifyUserActivity(); onPadOpen(true) }
                                .padding(horizontal = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                "PAD \u203a",
                                color = CeVColors.Amber,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                            )
                        }
                    }
                }
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                FramePane(
                    Modifier
                        .weight(if (imeVisible) 0.30f else 0.42f)
                        .fillMaxWidth(),
                )
                Instrument(
                    Modifier
                        .weight(if (imeVisible) 0.70f else 0.58f)
                        .fillMaxWidth(),
                )
            }
        }

        // Top bar: fullscreen overlay (non-fullscreen chrome lives above the viewer)
        if (fullscreen) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .padding(8.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.Black.copy(alpha = 0.55f))
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ModeBadge(mode)
                TelemetryBlock(rttMs, DisplayFrames.fps, horizontal = true)
                Spacer(Modifier.weight(1f))
                DeckButton(
                    label = if (padFirst) "PIP" else "PAD",
                    onClick = { onTogglePadFirst(); onPadOpen(false) },
                    height = 38.dp,
                    width = 68.dp,
                    active = padFirst,
                )
                if (!padFirst && settings.displayMode == 1) {
                    DeckButton(
                        label = if (padOpen) "CLOSE" else "PAD \u203a",
                        onClick = { onPadOpen(!padOpen) },
                        height = 38.dp,
                        width = 72.dp,
                        active = padOpen,
                    )
                }
                DeckButton("END", onEnd, height = 38.dp, width = 60.dp)
                DeckButton("EXIT", onExit, height = 38.dp, width = 60.dp, active = true)
            }
        }
    }
}

/* ------------------------------------------------------------------ */
/* Keys strip                                                          */
/* ------------------------------------------------------------------ */

@Composable
private fun KeysStrip(
    input: String,
    onInput: (String) -> Unit,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = input,
                onValueChange = { onInput(it.take(1000)) },
                placeholder = { Text("Type text\u2026", color = CeVColors.TextMuted) },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium,
                colors = cevTextFieldColors(),
                modifier = Modifier.weight(1f),
            )
            DeckButton("SEND", onSend, Modifier.width(84.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DeckButton("ESC", { NativeCore.sendMacro("cev.display.input:key:Escape") }, Modifier.weight(1f))
            DeckButton("BKSP", { NativeCore.sendMacro("cev.display.input:key:BackSpace") }, Modifier.weight(1f))
            DeckButton("ENTER", { NativeCore.sendMacro("cev.display.input:key:Return") }, Modifier.weight(1f))
        }
    }
}

/* ------------------------------------------------------------------ */
/* Screen                                                              */
/* ------------------------------------------------------------------ */

@Composable
fun DisplayScreen(
    connected: Boolean,
    fullscreen: Boolean = false,
    onEnterFullscreen: () -> Unit = {},
    onExitFullscreen: () -> Unit = {},
    settings: CeVSettings = CeVSettings(),
    onUpdateSettings: (CeVSettings) -> Unit = {},
    rttMs: Double? = null,
    mods: StickyMods = StickyMods(),
    onModsChange: (StickyMods) -> Unit = {},
    liveText: LiveTextState = LiveTextState(),
    onLiveTextChange: (LiveTextState) -> Unit = {},
    imeVisible: Boolean = false,
    onToggleIme: () -> Unit = {},
    isForeground: Boolean = true,
    isConnected: Boolean = false,
    idleDisconnected: Boolean = false,
) {
    var mode by remember { mutableStateOf<String?>(null) }
    var keysOpen by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var padFirst by remember { mutableStateOf(false) }
    var padOpen by remember { mutableStateOf(false) }

    LaunchedEffect(connected) { if (!connected) DisplayFrames.reset() }
    DisposableEffect(connected) {
        onDispose {
            if (connected) NativeCore.nativeSendMacro("cev.display.pause")
            DisplayFrames.reset()
        }
    }
    LaunchedEffect(mode, connected) {
        DisplayFrames.sessionActive = connected && mode != null
        while (mode != null && connected) {
            DisplayFrames.request(if (mode == "remote") "cev.display.video" else "cev.display.video-existing")
            delay(100)
        }
        DisplayFrames.sessionActive = false
    }
    LaunchedEffect(mode) { DisplayFrames.bitmap = null }

    val startExisting: () -> Unit = { mode = "existing" }
    val startRemote: () -> Unit = { NativeCore.sendMacro("cev.display.start"); mode = "remote" }
    val stop: () -> Unit = {
        mode = null
        padFirst = false
        padOpen = false
        NativeCore.sendMacro("cev.display.end")
        DisplayFrames.bitmap = null
    }

    if (fullscreen) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            DesktopViewer(
                frame = DisplayFrames.bitmap,
                mode = mode,
                connected = connected,
                settings = settings,
                onUpdateSettings = onUpdateSettings,
                rttMs = rttMs,
                fullscreen = true,
                padFirst = padFirst,
                onTogglePadFirst = { padFirst = !padFirst; if (!padFirst) padOpen = false },
                padOpen = padOpen,
                onPadOpen = { padOpen = it },
                mods = mods,
                onModsChange = onModsChange,
                liveText = liveText,
                onLiveTextChange = onLiveTextChange,
                imeVisible = imeVisible,
                onToggleIme = onToggleIme,
                isForeground = isForeground,
                isConnected = isConnected,
                idleDisconnected = idleDisconnected,
                onExit = onExitFullscreen,
                onEnd = stop,
                onStartExisting = startExisting,
                onStartRemote = startRemote,
                modifier = Modifier.fillMaxSize(),
            )
        }
        return
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 6.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Desktop", style = MaterialTheme.typography.titleLarge, color = CeVColors.TextPrimary)
            StatusPill(connected, DisplayFrames.status, Modifier.weight(1f))
            if (mode != null) {
                DeckButton(
                    label = if (settings.displayMode == 0) "SPLIT" else "SLIDE",
                    onClick = { onUpdateSettings(settings.copy(displayMode = if (settings.displayMode == 0) 1 else 0)) },
                    height = 40.dp,
                    width = 68.dp,
                )
                DeckButton("PIP", { padFirst = !padFirst; if (!padFirst) padOpen = false }, height = 40.dp, width = 56.dp, active = padFirst)
                DeckButton("KEYS", { keysOpen = !keysOpen }, height = 40.dp, width = 60.dp, active = keysOpen)
                DeckButton("FULL", onEnterFullscreen, height = 40.dp, width = 60.dp)
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DeckButton("EXISTING", startExisting, Modifier.weight(1f), active = mode == "existing")
            DeckButton("REMOTE", startRemote, Modifier.weight(1f), active = mode == "remote")
            if (mode != null) DeckButton("STOP", stop, Modifier.weight(0.7f))
        }
        Spacer(Modifier.height(8.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(16.dp))
                .background(Color.Black),
        ) {
            DesktopViewer(
                frame = DisplayFrames.bitmap,
                mode = mode,
                connected = connected,
                settings = settings,
                onUpdateSettings = onUpdateSettings,
                rttMs = rttMs,
                fullscreen = false,
                padFirst = padFirst,
                onTogglePadFirst = { padFirst = !padFirst; if (!padFirst) padOpen = false },
                padOpen = padOpen,
                onPadOpen = { padOpen = it },
                mods = mods,
                onModsChange = onModsChange,
                liveText = liveText,
                onLiveTextChange = onLiveTextChange,
                imeVisible = imeVisible,
                onToggleIme = onToggleIme,
                isForeground = isForeground,
                isConnected = isConnected,
                idleDisconnected = idleDisconnected,
                onExit = onExitFullscreen,
                onEnd = stop,
                onStartExisting = startExisting,
                onStartRemote = startRemote,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (mode != null && keysOpen) {
            Spacer(Modifier.height(8.dp))
            KeysStrip(
                input = input,
                onInput = { input = it },
                onSend = {
                    val text = input
                    input = ""
                    for (chunk in text.chunked(40)) NativeCore.sendMacro("cev.display.input:" + chunk)
                },
            )
        }
    }
}