package com.fev.cev.ui.screens

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.view.HapticFeedbackConstants
import android.view.TextureView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.fev.cev.data.CeVSettings
import com.fev.cev.data.LiveTextState
import com.fev.cev.data.StickyMods
import com.fev.cev.data.WorkspaceInfo
import com.fev.cev.nativecore.NativeCore
import com.fev.cev.nativecore.EvdevKeys
import com.fev.cev.nativecore.NiriActions
import com.fev.cev.ui.components.DisplayKeyBridge
import com.fev.cev.ui.components.LocalKeyBridge
import com.fev.cev.ui.theme.CeVColors
import com.fev.cev.ui.theme.cevTextFieldColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln

object DisplayFrames {
    var bitmap by mutableStateOf<Bitmap?>(null)
    var status by mutableStateOf("Select a desktop")
    /** True while a viewer session is live. The idle-disconnect monitor treats this as active use. */
    var sessionActive by mutableStateOf(false)
    var fps by mutableStateOf(0)
    /** True while the host hardware video stream (H.264) is negotiated and running. */
    var streamActive by mutableStateOf(false)
    var streamError by mutableStateOf<String?>(null)
    /** Negotiated stream profile (high/balanced/low) and host-side touch inject latency. */
    var profile by mutableStateOf("high")
    var injectMs by mutableStateOf<Double?>(null)
    var queuedBytes by mutableStateOf(0)
    /** True while the active view's Wayland input-method seat has a text field focused (cevd im_v2 watch). */
    var textFocus by mutableStateOf(false)
    /** Increments on every host focus event, including field-to-field jumps while already focused. */
    var textFocusSerial by mutableIntStateOf(0)
    var textEmpty by mutableStateOf<Boolean?>(null)
    var textEmptySerial by mutableIntStateOf(0)
    /** Workspaces of the nested remote compositor (polled while a remote session is live). */
    var remoteWorkspaces by mutableStateOf<List<WorkspaceInfo>>(emptyList())
    private var framesInWindow = 0
    private var windowStart = 0L
    private val parts = mutableListOf<String>()
    private var pending = false
    private var requestAt = 0L
    private val decodeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun request(command: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (pending && now - requestAt < 10000) return
        pending = true; requestAt = now
        NativeCore.nativeSendMacro(command)
    }

    fun reset() {
        pending = false; parts.clear(); bitmap = null; status = "Disconnected"
        fps = 0; framesInWindow = 0; windowStart = 0L; sessionActive = false
        textFocus = false
        textEmpty = null
        remoteWorkspaces = emptyList()
        streamActive = false; streamError = null
        injectMs = null; queuedBytes = 0; profile = "high"
        VideoStream.end()
    }

    fun receive(state: JsonObject) {
        when (state["kind"]?.jsonPrimitive?.content) {
            "display_device" -> { status = "Choose a desktop" }
            "text_focus" -> {
                val active = state["active"]?.jsonPrimitive?.booleanOrNull == true
                textFocus = active
                textEmpty = null
                if (active) textFocusSerial++
            }
            "text_empty" -> {
                if (textFocus) {
                    textEmpty = state["empty"]?.jsonPrimitive?.booleanOrNull
                    textEmptySerial++
                }
            }
            "display_workspaces" -> {
                val arr = state["workspaces"] as? JsonArray ?: return
                remoteWorkspaces = arr.mapNotNull { el ->
                    val o = el as? JsonObject ?: return@mapNotNull null
                    WorkspaceInfo(
                        id = o["id"]?.jsonPrimitive?.longOrNull ?: 0L,
                        idx = o["idx"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null,
                        name = o["name"]?.jsonPrimitive?.contentOrNull,
                        output = o["output"]?.jsonPrimitive?.contentOrNull,
                        isActive = o["is_active"]?.jsonPrimitive?.booleanOrNull == true,
                        isFocused = o["is_focused"]?.jsonPrimitive?.booleanOrNull == true,
                        isUrgent = o["is_urgent"]?.jsonPrimitive?.booleanOrNull == true,
                    )
                }
            }
            "display_stream" -> {
                pending = false
                val active = state["active"]?.jsonPrimitive?.booleanOrNull == true
                streamActive = active
                if (active) {
                    VideoStream.width = state["width"]?.jsonPrimitive?.intOrNull ?: 0
                    VideoStream.height = state["height"]?.jsonPrimitive?.intOrNull ?: 0
                    VideoStream.fps = state["fps"]?.jsonPrimitive?.intOrNull ?: 0
                    state["profile"]?.jsonPrimitive?.contentOrNull?.let { profile = it }
                    streamError = null
                    status = "Stream ${VideoStream.fps} fps"
                    VideoStream.begin()
                } else {
                    streamError = state["error"]?.jsonPrimitive?.contentOrNull
                    VideoStream.end()
                    streamError?.let { status = it }
                }
            }
            "display_stats" -> {
                state["inject_us"]?.jsonPrimitive?.longOrNull?.let { injectMs = it / 1000.0 }
                queuedBytes = state["queued"]?.jsonPrimitive?.intOrNull ?: 0
            }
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
                    // Decode off the UI thread: hex -> bytes -> Bitmap is the expensive JPEG-fallback work.
                    decodeScope.launch {
                        val bytes = runCatching {
                            ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
                        }.getOrNull()
                        val decoded = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                        withContext(Dispatchers.Main) {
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
    compact: Boolean = false,
) {
    val bg = if (active) CeVColors.AmberSubtle else CeVColors.SurfaceElevated
    val stroke = if (active) CeVColors.AmberStroke else CeVColors.Border
    val fg = if (active) CeVColors.AmberGlow else CeVColors.TextPrimary
    val shape = RoundedCornerShape(if (compact) 7.dp else 12.dp)
    Box(
        modifier = modifier
            .then(if (width != null) Modifier.width(width) else Modifier)
            .height(height)
            .clip(shape)
            .background(bg)
            .border(1.dp, stroke, shape)
            .clickable { NativeCore.notifyUserActivity(); onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = fg,
            style = if (compact) {
                TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 9.5.sp,
                )
            } else {
                MaterialTheme.typography.labelLarge
            },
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
            .clip(RoundedCornerShape(6.dp))
            .background(if (active) CeVColors.AmberSubtle else CeVColors.SurfaceCard)
            .border(1.dp, if (active) CeVColors.AmberStroke else CeVColors.Border, RoundedCornerShape(6.dp))
            .padding(horizontal = 5.dp, vertical = 3.dp),
    ) {
        Text(
            label,
            color = if (active) CeVColors.AmberGlow else CeVColors.TextMuted,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 9.sp,
            letterSpacing = 0.6.sp,
        )
    }
}

@Composable
private fun WorkspaceChip(ws: WorkspaceInfo, onClick: () -> Unit) {
    val focused = ws.isFocused
    val bg = when {
        focused -> CeVColors.Amber
        ws.isActive -> CeVColors.AmberSubtle
        else -> CeVColors.SurfaceCard
    }
    val stroke = when {
        ws.isUrgent -> CeVColors.Offline
        focused -> CeVColors.Amber
        ws.isActive -> CeVColors.AmberStroke
        else -> CeVColors.Border
    }
    val fg = when {
        focused -> CeVColors.BgApp
        ws.isActive -> CeVColors.Amber
        else -> CeVColors.TextSecondary
    }
    Box(
        modifier = Modifier
            .height(26.dp)
            .widthIn(min = 26.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .border(1.dp, stroke, RoundedCornerShape(6.dp))
            .clickable { NativeCore.notifyUserActivity(); onClick() }
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = ws.name ?: "${ws.idx}",
            color = fg,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 9.5.sp,
            maxLines = 1,
        )
    }
}

/** Pick a stream profile from the phone's active transport (ignoring the Tailscale VPN). */
private fun networkProfile(context: Context): String {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        ?: return "balanced"
    var wifi = false
    var cellular = false
    for (net in cm.allNetworks) {
        val caps = cm.getNetworkCapabilities(net) ?: continue
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        ) wifi = true
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) cellular = true
    }
    return when {
        wifi -> "high"
        cellular -> "low"
        else -> "balanced"
    }
}

@Composable
private fun TelemetryBlock(rttMs: Double?, fps: Int, horizontal: Boolean = false) {
    val dot = if (fps > 0) CeVColors.Online else CeVColors.TextMuted
    val fpsText = if (fps > 0) "$fps fps" else "\u2014 fps"
    val rttText = rttMs?.let { String.format(Locale.US, "%.0f ms", it) } ?: "\u2014 ms"
    val mono = MaterialTheme.typography.labelMedium.copy(
        fontFamily = FontFamily.Monospace,
        fontSize = 9.5.sp,
        fontWeight = FontWeight.Medium,
    )
    if (horizontal) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Box(Modifier.size(6.dp).clip(CircleShape).background(dot))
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
private fun InjectBadge(ms: Double?, queued: Int) {
    if (ms == null) return
    val mono = MaterialTheme.typography.labelMedium.copy(
        fontFamily = FontFamily.Monospace,
        fontSize = 9.5.sp,
        fontWeight = FontWeight.Medium,
    )
    val q = if (queued > 1024) String.format(Locale.US, " \u00b7 q%.0fK", queued / 1024.0) else ""
    Text(
        String.format(Locale.US, "inj %.1fms", ms) + q,
        color = CeVColors.TextMuted,
        style = mono,
    )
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
/* Desktop frame: local view transform + TAP-mode direct gestures      */
/* ------------------------------------------------------------------ */

@Composable
private fun LiveFrame(
    frame: Bitmap?,
    width: Dp,
    height: Dp,
    scale: Float,
    panX: Float,
    panY: Float,
    containerCenter: Offset,
    viewMode: Boolean,
    naturalScroll: Boolean,
    touchEnabled: Boolean = true,
    onTouch: (phase: Int, slot: Int, x: Int, y: Int) -> Unit,
    onTap: (Offset) -> Unit,
    onLocalZoom: (factor: Float, fx: Float, fy: Float) -> Unit,
    onLocalPan: (dx: Float, dy: Float) -> Unit,
    onActivity: () -> Unit,
    /** Touchscreen-laptop gesture layer (Existing touch mode): long-press rclick, 2F wheel, swipe mode. */
    gestureLayer: Boolean = false,
    swipeMode: Boolean = false,
    onWheelBegin: (nx: Int, ny: Int) -> Unit = { _, _ -> },
    onWheel: (dyPx: Float) -> Unit = {},
    onRightClick: (nx: Int, ny: Int) -> Unit = { _, _ -> },
    onSwipe: (dx: Float, dy: Float) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val ripple = remember { Animatable(1f) }
    var rippleAt by remember { mutableStateOf(Offset.Zero) }
    val amber = CeVColors.Amber
    val hairline = CeVColors.Border

    // Pointer blocks outlive recompositions; read the latest values through updated state.
    val curScale by rememberUpdatedState(scale)
    val curPanX by rememberUpdatedState(panX)
    val curPanY by rememberUpdatedState(panY)
    val curCenter by rememberUpdatedState(containerCenter)
    val curViewMode by rememberUpdatedState(viewMode)
    val curTap by rememberUpdatedState(onTap)
    val curTouch by rememberUpdatedState(onTouch)
    val curLocalZoom by rememberUpdatedState(onLocalZoom)
    val curLocalPan by rememberUpdatedState(onLocalPan)
    val curActivity by rememberUpdatedState(onActivity)
    val curGestureLayer by rememberUpdatedState(gestureLayer)
    val curSwipeMode by rememberUpdatedState(swipeMode)
    val curWheelBegin by rememberUpdatedState(onWheelBegin)
    val curWheel by rememberUpdatedState(onWheel)
    val curRightClick by rememberUpdatedState(onRightClick)
    val curSwipe by rememberUpdatedState(onSwipe)
    val frameW = frame?.width ?: VideoStream.width.coerceAtLeast(1)
    val frameH = frame?.height ?: VideoStream.height.coerceAtLeast(1)

    Box(
        modifier = modifier
            .size(width, height)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = panX
                translationY = panY
            }
            .border(1.dp, hairline)
            .pointerInput(frameW, frameH, touchEnabled) {
                if (!touchEnabled) return@pointerInput
                val slots = mutableMapOf<Int, Int>() // Compose pointer id -> MT slot
                fun normX(x: Float): Int = ((x / size.width) * 65535f).toInt().coerceIn(0, 65535)
                fun normY(y: Float): Int = ((y / size.height) * 65535f).toInt().coerceIn(0, 65535)
                fun send(phase: Int, slot: Int, p: Offset) {
                    curTouch(phase, slot, normX(p.x), normY(p.y))
                }
                fun slotFor(pid: Int): Int {
                    slots[pid]?.let { return it }
                    val used = slots.values.toSet()
                    val slot = if (pid in 0..9 && pid !in used) pid
                    else (0..9).firstOrNull { it !in used } ?: 0
                    slots[pid] = slot
                    return slot
                }
                fun cancelContacts() {
                    if (slots.isNotEmpty()) {
                        curTouch(3, 0, 0, 0)
                        slots.clear()
                    }
                }
                fun centroidOf(list: List<PointerInputChange>): Offset {
                    var sx = 0f
                    var sy = 0f
                    for (c in list) {
                        sx += c.position.x
                        sy += c.position.y
                    }
                    val n = list.size.coerceAtLeast(1)
                    return Offset(sx / n, sy / n)
                }
                var prevCentroid: Offset? = null
                var prevSpan = 0f
                // Gesture-layer state (touchscreen-laptop model, Existing touch mode only)
                val touchSlopPx = viewConfiguration.touchSlop
                val swipeSlopPx = 24.dp.toPx()
                var longPressJob: Job? = null
                var longPressFired = false
                var swipeFired = false
                var twoFingerScrolling = false
                var downPos = Offset.Zero
                var scrollLastY = 0f
                var scrollLastT = 0L
                var scrollVel = 0f
                var touchGen = 0
                try {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (curViewMode && pressed.size >= 2) {
                                // VIEW mode: local pinch/pan; cancel any forwarded contacts.
                                longPressJob?.cancel(); longPressJob = null
                                twoFingerScrolling = false
                                if (slots.isNotEmpty()) {
                                    for ((_, slot) in slots) curTouch(3, slot, 0, 0)
                                    slots.clear()
                                }
                                val p0 = pressed[0].position
                                val p1 = pressed[1].position
                                val c = Offset((p0.x + p1.x) * 0.5f, (p0.y + p1.y) * 0.5f)
                                val span = hypot((p1.x - p0.x).toDouble(), (p1.y - p0.y).toDouble()).toFloat()
                                val prev = prevCentroid
                                if (prev != null) {
                                    val dc = c - prev
                                    val factor = if (prevSpan > 1f && span > 1f) span / prevSpan else 1f
                                    val fx = curCenter.x + curScale * (c.x - size.width / 2f) + curPanX
                                    val fy = curCenter.y + curScale * (c.y - size.height / 2f) + curPanY
                                    if (factor != 1f) curLocalZoom(factor, fx, fy)
                                    if (dc.x != 0f || dc.y != 0f) curLocalPan(dc.x * curScale, dc.y * curScale)
                                    curActivity()
                                }
                                prevCentroid = c
                                prevSpan = span
                                pressed.forEach { it.consume() }
                                continue
                            }
                            prevCentroid = null
                            prevSpan = 0f

                            if (curGestureLayer) {
                                val now = android.os.SystemClock.uptimeMillis()
                                val justDown = event.changes.filter { it.pressed && !it.previousPressed }
                                if (justDown.isNotEmpty()) touchGen++

                                if (twoFingerScrolling) {
                                    if (pressed.isEmpty()) {
                                        twoFingerScrolling = false
                                        val v = scrollVel
                                        if (abs(v) > 0.04f) {
                                            val gen = touchGen
                                            scope.launch {
                                                var vel = v
                                                var steps = 0
                                                while (abs(vel) > 0.02f && steps < 24 && gen == touchGen) {
                                                    delay(16)
                                                    curWheel(vel * 16f)
                                                    vel *= 0.90f
                                                    steps++
                                                }
                                            }
                                        }
                                    } else {
                                        val c = centroidOf(pressed)
                                        val dy = c.y - scrollLastY
                                        val dt = (now - scrollLastT).coerceAtLeast(1L)
                                        scrollLastY = c.y
                                        scrollLastT = now
                                        if (dy != 0f) {
                                            curWheel(dy)
                                            scrollVel = dy / dt.toFloat()
                                        }
                                    }
                                    for (ch in event.changes) ch.consume()
                                    continue
                                }

                                if (pressed.size >= 2) {
                                    // Two fingers down: cancel the raw contacts and scroll with the wheel.
                                    longPressJob?.cancel(); longPressJob = null
                                    cancelContacts()
                                    val c = centroidOf(pressed)
                                    twoFingerScrolling = true
                                    scrollLastY = c.y
                                    scrollLastT = now
                                    scrollVel = 0f
                                    curWheelBegin(normX(c.x), normY(c.y))
                                    for (ch in event.changes) ch.consume()
                                    continue
                                }

                                val ch = event.changes.firstOrNull()
                                if (ch != null) {
                                    val pid = ch.id.value.toInt()
                                    if (ch.pressed && !ch.previousPressed && pressed.size == 1) {
                                        downPos = ch.position
                                        longPressFired = false
                                        swipeFired = false
                                        rippleAt = ch.position
                                        scope.launch { ripple.snapTo(0f); ripple.animateTo(1f, tween(240)) }
                                        curActivity()
                                        curTap(ch.position)
                                        send(0, slotFor(pid), ch.position)
                                        longPressJob?.cancel()
                                        longPressJob = scope.launch {
                                            delay(500)
                                            if (!longPressFired && !swipeFired && !twoFingerScrolling &&
                                                slots.size == 1 && curGestureLayer
                                            ) {
                                                longPressFired = true
                                                cancelContacts()
                                                curRightClick(normX(downPos.x), normY(downPos.y))
                                                curActivity()
                                            }
                                        }
                                    } else if (ch.pressed && ch.previousPressed) {
                                        if (curSwipeMode) {
                                            val dx = ch.position.x - downPos.x
                                            val dy = ch.position.y - downPos.y
                                            if (!swipeFired && !longPressFired &&
                                                hypot(dx.toDouble(), dy.toDouble()) > swipeSlopPx
                                            ) {
                                                longPressJob?.cancel(); longPressJob = null
                                                swipeFired = true
                                                cancelContacts()
                                                curSwipe(dx, dy)
                                                curActivity()
                                            }
                                        } else if (!longPressFired) {
                                            if (slots.containsKey(pid)) {
                                                if ((ch.position - downPos).getDistance() > touchSlopPx) {
                                                    longPressJob?.cancel(); longPressJob = null
                                                }
                                                if (ch.position != ch.previousPosition) {
                                                    // Moves do not bump activity state: no recomposition per finger move.
                                                    send(1, slotFor(pid), ch.position)
                                                }
                                            }
                                        }
                                    } else if (!ch.pressed && ch.previousPressed) {
                                        longPressJob?.cancel(); longPressJob = null
                                        val slot = slots.remove(pid)
                                        if (slot != null && !longPressFired && !swipeFired) {
                                            send(2, slot, ch.position)
                                            curActivity()
                                        }
                                    }
                                }
                                for (c in event.changes) c.consume()
                                continue
                            }

                            // Legacy raw multitouch path (portrait / non-touch)
                            for (ch in event.changes) {
                                val pid = ch.id.value.toInt()
                                if (ch.pressed && !ch.previousPressed) {
                                    rippleAt = ch.position
                                    scope.launch { ripple.snapTo(0f); ripple.animateTo(1f, tween(240)) }
                                    curActivity()
                                    curTap(ch.position)
                                    send(0, slotFor(pid), ch.position)
                                } else if (ch.pressed && ch.previousPressed) {
                                    if (ch.position != ch.previousPosition) {
                                        // Moves do not bump activity state: no recomposition per finger move.
                                        send(1, slotFor(pid), ch.position)
                                    }
                                } else if (!ch.pressed && ch.previousPressed) {
                                    val slot = slots.remove(pid)
                                    if (slot != null) {
                                        send(2, slot, ch.position)
                                        curActivity()
                                    }
                                }
                                ch.consume()
                            }
                        }
                    }
                } finally {
                    longPressJob?.cancel()
                    if (slots.isNotEmpty()) {
                        for ((_, slot) in slots) curTouch(3, slot, 0, 0)
                    }
                }
            },
    ) {
        if (VideoStream.active) {
            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).apply {
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                VideoStream.attachSurface(android.view.Surface(st))
                            }
                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                VideoStream.attachSurface(null)
                                return true
                            }
                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                        }
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        } else if (frame != null) {
            Image(
                frame.asImageBitmap(),
                "Desktop screen",
                contentScale = ContentScale.FillBounds,
                modifier = Modifier.fillMaxSize(),
            )
        }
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
    mods: StickyMods,
    onModsChange: (StickyMods) -> Unit,
    liveText: LiveTextState,
    onLiveTextChange: (LiveTextState) -> Unit,
    imeVisible: Boolean,
    onToggleIme: () -> Unit,
    isForeground: Boolean,
    isConnected: Boolean,
    idleDisconnected: Boolean,
    couch: CouchState?,
    compositorLabel: String,
    isHyprland: Boolean,
    workspaces: List<WorkspaceInfo>,
    onExit: () -> Unit,
    onEnd: () -> Unit,
    onStartExisting: () -> Unit,
    onStartRemote: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val animatorsEnabled = remember { android.animation.ValueAnimator.areAnimatorsEnabled() }
    val sink = remember { DisplaySink() }
    // The physical desktop shares the trackpad's uinput keyboard; virtual
    // keyboards may not trigger compositor shortcuts. Keep those for Remote.
    val keyBridge = if (mode == "existing") LocalKeyBridge else DisplayKeyBridge
    val view = LocalView.current
    val shownWorkspaces = if (mode == "remote") DisplayFrames.remoteWorkspaces else workspaces

    // Option C landscape state
    var viewToggle by remember { mutableStateOf(false) }
    // NIRI/WM swipe mode: 1F swipes focus columns/workspaces (trackpad parity) instead of raw touch.
    var niriSwipeMode by remember { mutableStateOf(false) }
    // true = frame is the touchscreen; false = trackpad panel on the left + edge rail
    var touchMode by rememberSaveable { mutableStateOf(true) }
    // Touch injection targets the physical Wayland desktop only; Remote keeps the pad.
    val touchActive = touchMode && mode == "existing"
    val padShown = !touchActive && mode != null
    var hudHidden by remember { mutableStateOf(false) }
    var hudAwake by remember { mutableStateOf(true) }
    var activityTick by remember { mutableIntStateOf(0) }
    var scale by remember { mutableFloatStateOf(1f) }
    var panX by remember { mutableFloatStateOf(0f) }
    var panY by remember { mutableFloatStateOf(0f) }
    var lastTap by remember { mutableStateOf<Offset?>(null) }
    var autoZoomed by remember { mutableStateOf(false) }
    // Live IME opened optimistically by a tap on a still-focused field; closed if focus is lost.
    val typing = remember(mode) { TypingViewport() }
    var focusAnchor by remember(mode) { mutableStateOf<TypingViewport.Point?>(null) }
    var viewportTick by remember { mutableIntStateOf(0) }
    var manualRevision by remember { mutableIntStateOf(0) }
    // Bumped to re-show the system keyboard when the bar is visible but the keyboard was dismissed.
    var imeShowTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(mode) {
        niriSwipeMode = false
    }

    LaunchedEffect(activityTick, hudHidden) {
        if (hudHidden) return@LaunchedEffect
        hudAwake = true
        delay(2500)
        hudAwake = false
    }
    val chromeAlpha = if (!animatorsEnabled || hudAwake) 0.94f else 0.34f

    fun sendTouch(phase: Int, slot: Int, x: Int, y: Int) {
        NativeCore.sendTouch(phase, slot, x, y)
    }

    // Two-finger drag wheel accumulator (same math as the pad-mode EdgeScrollRail).
    val wheelRem = remember { mutableFloatStateOf(0f) }
    fun wheelBy(dyPx: Float) {
        if (dyPx == 0f) return
        val sign = if (settings.naturalScroll) 1f else -1f
        wheelRem.floatValue += dyPx * settings.scrollSensitivity * 4.2f * sign
        val hi = Math.round(wheelRem.floatValue)
        if (hi != 0) {
            wheelRem.floatValue -= hi
            sink.scroll(0, hi)
        }
    }

    fun fireSwipe(dx: Float, dy: Float) {
        if (settings.hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        if (abs(dx) > abs(dy)) {
            NativeCore.sendNiriAction(
                if (dx > 0) NiriActions.FOCUS_COLUMN_LEFT else NiriActions.FOCUS_COLUMN_RIGHT, 0, "",
            )
        } else {
            NativeCore.sendNiriAction(
                if (dy < 0) NiriActions.FOCUS_WORKSPACE_UP else NiriActions.FOCUS_WORKSPACE_DOWN, 0, "",
            )
        }
        activityTick++
    }

    @Composable
    fun Instrument(mod: Modifier) {
        TrackpadScreen(
            couch = if (mode == "existing") couch else null,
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
            compositorLabel = compositorLabel,
            isHyprland = isHyprland,
            desktop = true,
            sink = sink,
            keyBridge = keyBridge,
            stackedLayout = true,
            modifier = mod,
        )
    }

    @Composable
    fun FramePane(mod: Modifier) {
        Box(mod.background(Color.Black), contentAlignment = Alignment.Center) {
            if (frame != null || VideoStream.active) {
                val fw = frame?.width ?: VideoStream.width
                val fh = frame?.height ?: VideoStream.height
                val aspect = if (fw > 0 && fh > 0) fw.toFloat() / fh else 16f / 9f
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = LocalDensity.current
                    val fitW = minOf(maxWidth, maxHeight * aspect)
                    val fitH = fitW / aspect
                    val wPx = with(density) { fitW.toPx() }
                    val hPx = with(density) { fitH.toPx() }
                    val center = Offset(constraints.maxWidth / 2f, constraints.maxHeight / 2f)
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        LiveFrame(
                            frame = frame,
                            width = fitW,
                            height = fitH,
                            scale = 1f,
                            panX = 0f,
                            panY = 0f,
                            containerCenter = center,
                            viewMode = false,
                            naturalScroll = settings.naturalScroll,
                            touchEnabled = true,
                            onTouch = { phase, slot, x, y -> sendTouch(phase, slot, x, y) },
                            onTap = { activityTick++ },
                            onLocalZoom = { _, _, _ -> },
                            onLocalPan = { _, _ -> },
                            onActivity = { activityTick++ },
                        )
                    }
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
        val density = LocalDensity.current
        val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
        val containerW = constraints.maxWidth.toFloat()
        val containerH = constraints.maxHeight.toFloat()
        val containerCenter = Offset(containerW / 2f, containerH / 2f)
        val vw = frame?.width ?: VideoStream.width
        val vh = frame?.height ?: VideoStream.height
        val aspect = if (vw > 0 && vh > 0) vw.toFloat() / vh else (16f / 9f)
        val fitW = minOf(maxWidth, maxHeight * aspect)
        val fitH = fitW / aspect
        val fitWpx = with(density) { fitW.toPx() }
        val fitHpx = with(density) { fitH.toPx() }
        val workspaceIslandMaxWidth = maxWidth * 0.42f
        val padPanelWidth = minOf(maxWidth * 0.46f, 460.dp)
        val imePx = WindowInsets.ime.getBottom(density).toFloat()
        val imePxRef = remember { mutableFloatStateOf(imePx) }
        SideEffect { imePxRef.floatValue = imePx }
        val imeOpen = imeVisible && imePx > 1f

        fun clampPan() {
            val maxX = fitWpx * (scale - 1f) / 2f
            val maxY = fitHpx * (scale - 1f) / 2f
            panX = panX.coerceIn(-maxX, maxX)
            panY = panY.coerceIn(-maxY, maxY)
        }

        fun zoomAbout(factor: Float, fx: Float, fy: Float) {
            val newScale = (scale * factor).coerceIn(1f, 4f)
            if (newScale == scale) return
            val k = newScale / scale
            val fcx = fx - containerCenter.x
            val fcy = fy - containerCenter.y
            panX = fcx - k * (fcx - panX)
            panY = fcy - k * (fcy - panY)
            scale = newScale
            clampPan()
        }

        fun panBy(dx: Float, dy: Float) {
            if (scale <= 1.001f) return
            panX += dx
            panY += dy
            clampPan()
        }

        fun resetView() {
            scale = 1f; panX = 0f; panY = 0f
        }

        SideEffect {
            sink.viewMode = landscape && viewToggle
            sink.onLocalZoom = { delta, cx, cy ->
                manualRevision++
                val fx = if (cx < 0f) containerCenter.x else cx
                val fy = if (cy < 0f) containerCenter.y else cy
                zoomAbout(exp(delta * 0.002f), fx, fy)
                activityTick++
            }
            sink.onLocalPan = { dx, dy ->
                manualRevision++
                panBy(-dx * 0.25f, -dy * 0.25f)
                activityTick++
            }
        }

        LaunchedEffect(DisplayFrames.textFocusSerial, DisplayFrames.textFocus) {
            val active = DisplayFrames.textFocus
            focusAnchor = typing.focus(active, android.os.SystemClock.elapsedRealtime())
            if (landscape && active && DisplayFrames.textFocusSerial > 0 && !imeVisible) onToggleIme()
            viewportTick++
        }
        LaunchedEffect(DisplayFrames.textEmptySerial) {
            DisplayFrames.textEmpty?.let {
                if (typing.content(it, android.os.SystemClock.elapsedRealtime())) viewportTick++
            }
        }
        val wantAutoZoom = landscape && DisplayFrames.textFocus && imeOpen && !typing.suppressed && focusAnchor != null
        LaunchedEffect(wantAutoZoom, DisplayFrames.textFocusSerial, viewportTick) {
            if (wantAutoZoom) {
                var previousInset = -1f
                var stable = 0
                var waited = 0
                while (waited < 900) {
                    val current = imePxRef.floatValue
                    if (current > 1f) {
                        if (current == previousInset) stable++ else { stable = 0; previousInset = current }
                        if (stable >= 2) break
                    }
                    delay(32); waited += 32
                }
                val target = focusAnchor?.let { typingTarget(it, containerW, containerH, fitWpx, fitHpx, imePxRef.floatValue) } ?: return@LaunchedEffect
                typing.begin(TypingViewport.View(scale, panX, panY))
                autoZoomed = true
                val s0 = scale; val x0 = panX; val y0 = panY
                val revision = manualRevision
                animate(0f, 1f, animationSpec = tween(220)) { t, _ ->
                    if (revision == manualRevision) {
                        scale = s0 + (target.scale - s0) * t
                        panX = x0 + (target.x - x0) * t
                        panY = y0 + (target.y - y0) * t
                    }
                }
            } else {
                val target = typing.savedView() ?: return@LaunchedEffect
                autoZoomed = false
                val s0 = scale; val x0 = panX; val y0 = panY
                animate(0f, 1f, animationSpec = tween(220)) { t, _ ->
                    scale = s0 + (target.scale - s0) * t
                    panX = x0 + (target.x - x0) * t
                    panY = y0 + (target.y - y0) * t
                }
                typing.finishRestore()
            }
        }

        if (landscape) {
            Box(Modifier.fillMaxSize()) {
                // 1. Full-bleed desktop frame with local view transform
                if (frame != null || VideoStream.active) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        LiveFrame(
                            frame = frame,
                            width = fitW,
                            height = fitH,
                            scale = scale,
                            panX = panX,
                            panY = panY,
                            containerCenter = containerCenter,
                            viewMode = viewToggle,
                            naturalScroll = settings.naturalScroll,
                            touchEnabled = touchActive,
                            onTouch = { phase, slot, x, y -> sendTouch(phase, slot, x, y) },
                            onTap = { p ->
                                lastTap = p
                                typing.tap(TypingViewport.Point(p.x, p.y), android.os.SystemClock.elapsedRealtime())
                                activityTick++
                            },
                            onLocalZoom = { factor, fx, fy -> manualRevision++; zoomAbout(factor, fx, fy); activityTick++ },
                            onLocalPan = { dx, dy -> manualRevision++; panBy(dx, dy); activityTick++ },
                            onActivity = { activityTick++ },
                            gestureLayer = touchActive,
                            swipeMode = niriSwipeMode,
                            onWheelBegin = { nx, ny -> NativeCore.sendMacro("cev.display.move-to:$nx,$ny") },
                            onWheel = { dy -> wheelBy(dy) },
                            onRightClick = { nx, ny -> NativeCore.sendMacro("cev.display.rclick:$nx,$ny") },
                            onSwipe = { dx, dy -> fireSwipe(dx, dy) },
                        )
                    }
                } else {
                    EmptyState(
                        connected = connected,
                        onStartExisting = onStartExisting,
                        onStartRemote = onStartRemote,
                        modifier = Modifier.align(Alignment.Center).padding(16.dp),
                    )
                }

                // 2. Pad mode: trackpad panel docked left + edge scroll rail on the far right
                if (padShown) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .fillMaxHeight()
                            .width(padPanelWidth),
                    ) {
                        TrackpadScreen(
                            couch = if (mode == "existing") couch else null,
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
                            compositorLabel = compositorLabel,
                            isHyprland = isHyprland,
                            desktop = true,
                            sink = sink,
                            keyBridge = keyBridge,
                            stackedLayout = true,
                        )
                    }
                    EdgeScrollRail(
                        sink = sink,
                        settings = settings,
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .fillMaxHeight()
                            .width(30.dp),
                    )
                } else {
                    // 2b. Touch mode: Option C overlay chrome (no trackpad surface)
                    TrackpadScreen(
                        couch = if (mode == "existing") couch else null,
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
                        compositorLabel = compositorLabel,
                        isHyprland = isHyprland,
                        desktop = true,
                        sink = sink,
                        keyBridge = keyBridge,
                        stackedLayout = true,
                        overlay = true,
                        chromeVisible = !hudHidden,
                        chromeAlpha = chromeAlpha,
                        chromeTopInset = 58.dp,
                        imeShowTick = imeShowTick,
                        onImeInputKey = { code, mask ->
                            if (code == EvdevKeys.ENTER) typing.enter(android.os.SystemClock.elapsedRealtime(), mask == 0)
                            else typing.edit()
                        },
                        onOverlayActivity = { activityTick++ },
                    )
                }

                // 3. Top HUD islands (all hidden while the live IME is on)
                if (imeVisible) {
                    // Live IME owns the chrome: only the keyboard keys + IME bar remain.
                } else if (hudHidden) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 8.dp, end = 8.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color.Black.copy(alpha = 0.45f))
                            .clickable { NativeCore.notifyUserActivity(); hudHidden = false; activityTick++ }
                            .padding(horizontal = 7.dp, vertical = 4.dp),
                    ) {
                        Text(
                            "HUD",
                            color = CeVColors.TextSecondary,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 9.sp,
                        )
                    }
                } else {
                    // Left island: mode + telemetry
                    Column(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(start = if (padShown) padPanelWidth + 8.dp else 8.dp, top = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .graphicsLayer(alpha = chromeAlpha)
                                .clip(RoundedCornerShape(9.dp))
                                .background(Color.Black.copy(alpha = 0.55f))
                                .padding(horizontal = 5.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            ModeBadge(mode)
                            TelemetryBlock(
                                rttMs,
                                if (VideoStream.active) VideoStream.decodedFps else DisplayFrames.fps,
                                horizontal = true,
                            )
                            InjectBadge(DisplayFrames.injectMs, DisplayFrames.queuedBytes)
                        }
                        // Left island: workspace numbers
                        if (shownWorkspaces.isNotEmpty()) {
                            Row(
                                modifier = Modifier
                                    .graphicsLayer(alpha = chromeAlpha)
                                    .widthIn(max = workspaceIslandMaxWidth)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(Color.Black.copy(alpha = 0.55f))
                                    .padding(horizontal = 4.dp, vertical = 3.dp)
                                    .horizontalScroll(rememberScrollState()),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                for (ws in shownWorkspaces) {
                                    WorkspaceChip(ws) {
                                        val wsName = ws.name
                                        if (settings.hapticsEnabled) {
                                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                        }
                                        activityTick++
                                        when {
                                            mode == "remote" ->
                                                NativeCore.sendMacro("cev.display.action:focus-workspace:${ws.idx}")
                                            !wsName.isNullOrBlank() ->
                                                NativeCore.sendNiriAction(NiriActions.FOCUS_WORKSPACE_NAME, 0, wsName)
                                            else ->
                                                NativeCore.sendNiriAction(NiriActions.FOCUS_WORKSPACE_INDEX, ws.idx, "")
                                        }
                                    }
                                }
                            }
                        }
                    }
                    // Right island: view + session controls
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(end = if (padShown) 38.dp else 8.dp, top = 8.dp)
                            .graphicsLayer(alpha = chromeAlpha)
                            .clip(RoundedCornerShape(9.dp))
                            .background(Color.Black.copy(alpha = 0.55f))
                            .padding(horizontal = 4.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (mode == "existing" && touchActive) {
                            DeckButton(
                                label = compositorLabel,
                                onClick = { niriSwipeMode = !niriSwipeMode; activityTick++ },
                                height = 28.dp,
                                width = 46.dp,
                                active = niriSwipeMode,
                                compact = true,
                            )
                        }
                        if (mode == "existing") {
                            DeckButton(
                                label = if (touchMode) "TOUCH" else "PAD",
                                onClick = { touchMode = !touchMode; activityTick++ },
                                height = 28.dp,
                                width = 52.dp,
                                active = touchMode,
                                compact = true,
                            )
                        }
                        if (scale > 1.02f) {
                            DeckButton(
                                label = String.format(Locale.US, "%.1f\u00d7", scale),
                                onClick = { resetView(); autoZoomed = false; activityTick++ },
                                height = 28.dp,
                                width = 44.dp,
                                active = true,
                                compact = true,
                            )
                        }
                        DeckButton(
                            label = if (viewToggle) "VIEW" else "INTERACT",
                            onClick = { viewToggle = !viewToggle; activityTick++ },
                            height = 28.dp,
                            width = 70.dp,
                            active = viewToggle,
                            compact = true,
                        )
                        DeckButton("HIDE", { hudHidden = true }, height = 28.dp, width = 42.dp, compact = true)
                        DeckButton("END", onEnd, height = 28.dp, width = 40.dp, compact = true)
                        DeckButton("EXIT", onExit, height = 28.dp, width = 40.dp, active = true, compact = true)
                    }
                    if (niriSwipeMode && touchActive) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .padding(end = 48.dp)
                                .graphicsLayer(alpha = chromeAlpha)
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color.Black.copy(alpha = 0.6f))
                                .border(1.dp, CeVColors.AmberStroke, RoundedCornerShape(6.dp))
                                .padding(horizontal = 6.dp, vertical = 3.dp),
                        ) {
                            Text(
                                "$compositorLabel SWIPE \u00b7 1F L/R/U/D",
                                color = CeVColors.Amber,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 8.sp,
                            )
                        }
                    }
                }
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                FramePane(
                    Modifier
                        .weight(if (touchActive) 1f else if (imeVisible) 0.30f else 0.42f)
                        .fillMaxWidth(),
                )
                if (!touchActive) {
                    Instrument(
                        Modifier
                            .weight(if (imeVisible) 0.70f else 0.58f)
                            .fillMaxWidth(),
                    )
                }
            }
            if (mode == "existing") {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 8.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(horizontal = 4.dp, vertical = 3.dp),
                ) {
                    DeckButton(
                        label = if (touchMode) "TOUCH" else "PAD",
                        onClick = { touchMode = !touchMode; activityTick++ },
                        height = 28.dp,
                        width = 52.dp,
                        active = touchMode,
                        compact = true,
                    )
                }
            }
            if (fullscreen) {
                Row(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(horizontal = 5.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    ModeBadge(mode)
                    TelemetryBlock(
                        rttMs,
                        if (VideoStream.active) VideoStream.decodedFps else DisplayFrames.fps,
                        horizontal = true,
                    )
                    InjectBadge(DisplayFrames.injectMs, DisplayFrames.queuedBytes)
                }
                Row(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(horizontal = 4.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    DeckButton("END", onEnd, height = 28.dp, width = 42.dp, compact = true)
                    DeckButton("EXIT", onExit, height = 28.dp, width = 42.dp, active = true, compact = true)
                }
            }
        }
    }
}

/* ------------------------------------------------------------------ */
/* Edge scroll rail (pad mode, far right)                              */
/* ------------------------------------------------------------------ */

@Composable
private fun EdgeScrollRail(
    sink: DisplaySink,
    settings: CeVSettings,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val view = LocalView.current
    var thumbY by remember { mutableFloatStateOf(-1f) }
    var engaged by remember { mutableStateOf(false) }
    var lastDetentY by remember { mutableFloatStateOf(0f) }
    var scrollRem by remember { mutableFloatStateOf(0f) }
    val alpha = androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (engaged) 1f else 0.45f,
        animationSpec = tween(140),
        label = "railAlpha",
    )
    val amber = CeVColors.Amber
    val border = CeVColors.Border
    val muted = CeVColors.TextMuted

    Box(
        modifier = modifier.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                engaged = true
                thumbY = down.position.y
                lastDetentY = down.position.y
                scrollRem = 0f
                var prevY = down.position.y
                down.consume()
                while (true) {
                    val event = awaitPointerEvent()
                    val ch = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (!ch.pressed) break
                    val y = ch.position.y
                    thumbY = y
                    val dy = y - prevY
                    prevY = y
                    val sign = if (settings.naturalScroll) 1f else -1f
                    scrollRem += dy * settings.scrollSensitivity * 4.2f * sign
                    val hi = Math.round(scrollRem)
                    if (hi != 0) {
                        scrollRem -= hi
                        sink.scroll(0, hi)
                    }
                    if (kotlin.math.abs(y - lastDetentY) >= 28f * density.density) {
                        lastDetentY = y
                        if (settings.hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    ch.consume()
                }
                engaged = false
            }
        },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val railX = size.width / 2f
            val top = 38.dp.toPx()
            val bottom = (size.height - 20.dp.toPx()).coerceAtLeast(top + 20.dp.toPx())
            val a = alpha.value
            drawLine(
                color = if (engaged) amber.copy(alpha = 0.85f) else border.copy(alpha = 0.6f),
                start = Offset(railX, top),
                end = Offset(railX, bottom),
                strokeWidth = 1.6.dp.toPx(),
            )
            val halfW = 5.dp.toPx()
            val magnet = 32.dp.toPx()
            var ty = top
            while (ty <= bottom) {
                val dist = kotlin.math.abs(ty - thumbY)
                val mag = if (thumbY >= 0f && dist < magnet) {
                    val u = 1f - dist / magnet
                    u * u * a
                } else 0f
                drawLine(
                    color = if (mag > 0.05f) amber.copy(alpha = 0.25f + 0.65f * mag)
                    else muted.copy(alpha = 0.35f * a),
                    start = Offset(railX - halfW, ty),
                    end = Offset(railX + halfW, ty),
                    strokeWidth = (1.1f + 0.7f * mag).dp.toPx(),
                )
                ty += 18.dp.toPx()
            }
            if (thumbY >= 0f) {
                val halfH = 14.dp.toPx()
                val y = thumbY.coerceIn(top, bottom)
                val h = (halfH * 2f).coerceAtMost(bottom - top)
                drawRoundRect(
                    color = amber.copy(alpha = 0.9f * a),
                    topLeft = Offset(railX - 2.4.dp.toPx(), (y - halfH).coerceIn(top, (bottom - h).coerceAtLeast(top))),
                    size = androidx.compose.ui.geometry.Size(4.8.dp.toPx(), h),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(2.4.dp.toPx()),
                )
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
    couch: CouchState? = null,
    compositorLabel: String = "NIRI",
    isHyprland: Boolean = false,
    workspaces: List<WorkspaceInfo> = emptyList(),
) {
    var mode by remember { mutableStateOf<String?>(null) }
    var keysOpen by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }

    LaunchedEffect(connected) { if (!connected) DisplayFrames.reset() }
    DisposableEffect(connected) {
        onDispose {
            if (connected) NativeCore.nativeSendMacro("cev.display.pause")
            DisplayFrames.reset()
        }
    }
    val appContext = LocalContext.current.applicationContext
    LaunchedEffect(mode, connected) {
        DisplayFrames.sessionActive = connected && mode != null
        if (mode != null && connected) {
            val profile = networkProfile(appContext)
            DisplayFrames.profile = profile
            DisplayFrames.request(
                "cev.display.stream:${if (mode == "remote") "remote" else "existing"}:$profile"
            )
            var waited = 0
            while (waited < 2500 && connected && mode != null &&
                !DisplayFrames.streamActive && DisplayFrames.streamError == null
            ) {
                delay(50)
                waited += 50
            }
        }
        while (mode != null && connected) {
            if (!DisplayFrames.streamActive) {
                DisplayFrames.request(if (mode == "remote") "cev.display.video" else "cev.display.video-existing")
            }
            // JPEG fallback poll: slower on mobile links, and back off when the stream errored
            // so a failed stream never floods the phone's radio.
            val base = when (DisplayFrames.profile) {
                "low" -> 500L
                "balanced" -> 250L
                else -> 100L
            }
            delay(if (DisplayFrames.streamError != null) 1000L else base)
        }
        DisplayFrames.sessionActive = false
    }
    // Host-side touch inject telemetry (no pending-gate: independent of frame requests).
    LaunchedEffect(mode, connected) {
        while (mode != null && connected) {
            NativeCore.nativeSendMacro("cev.display.stats")
            delay(1000)
        }
    }
    LaunchedEffect(mode) {
        if (mode == null) {
            DisplayFrames.streamActive = false
            DisplayFrames.streamError = null
            VideoStream.end()
        }
        DisplayFrames.bitmap = null
        DisplayFrames.textFocus = false
        DisplayFrames.remoteWorkspaces = emptyList()
    }
    // Remote nested compositor workspaces (number buttons in the landscape HUD)
    LaunchedEffect(mode, connected) {
        while (mode == "remote" && connected) {
            NativeCore.sendMacro("cev.display.workspaces")
            delay(1200)
        }
    }

    val startExisting: () -> Unit = { mode = "existing" }
    val startRemote: () -> Unit = { NativeCore.sendMacro("cev.display.start"); mode = "remote" }
    val stop: () -> Unit = {
        mode = null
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
                mods = mods,
                onModsChange = onModsChange,
                liveText = liveText,
                onLiveTextChange = onLiveTextChange,
                imeVisible = imeVisible,
                onToggleIme = onToggleIme,
                isForeground = isForeground,
                isConnected = isConnected,
                idleDisconnected = idleDisconnected,
                couch = couch,
                compositorLabel = compositorLabel,
                isHyprland = isHyprland,
                workspaces = workspaces,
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
                mods = mods,
                onModsChange = onModsChange,
                liveText = liveText,
                onLiveTextChange = onLiveTextChange,
                imeVisible = imeVisible,
                onToggleIme = onToggleIme,
                isForeground = isForeground,
                isConnected = isConnected,
                idleDisconnected = idleDisconnected,
                couch = couch,
                compositorLabel = compositorLabel,
                isHyprland = isHyprland,
                workspaces = workspaces,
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