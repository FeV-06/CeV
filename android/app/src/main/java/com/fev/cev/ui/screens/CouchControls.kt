package com.fev.cev.ui.screens

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fev.cev.nativecore.NativeCore
import com.fev.cev.ui.theme.CeVColors
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

internal data class LensFrame(val token: Long, val bitmap: Bitmap, val x: Int, val y: Int)

@Stable
class CouchState(private val scope: CoroutineScope, private val send: (String) -> Unit = { NativeCore.nativeSendMacro(it) }) {
    var ready by mutableStateOf(false)
    var active by mutableStateOf(false)
    var desk by mutableIntStateOf(0)
    var current by mutableIntStateOf(0)
    var target by mutableIntStateOf(200)
    var hasZoom by mutableStateOf(false)
    var hasLens by mutableStateOf(false)
    var panLens by mutableStateOf(false)
    private var anchorX = .5f
    private var anchorY = .5f
    private var cropW = 0f
    private var cropH = 0f
    private var panning = false
    fun pan(dx: Float, dy: Float) {
        if (!panLens || frozen || frame == null) return
        anchorX = (anchorX - dx * cropW).coerceIn(cropW / 2, 1f - cropW / 2)
        anchorY = (anchorY - dy * cropH).coerceIn(cropH / 2, 1f - cropH / 2)
        panning = true
    }
    fun endPan() { panning = false }
    var busy by mutableStateOf(false)
    var held by mutableStateOf(false)
    var locked by mutableStateOf(false)
    var steps by mutableIntStateOf(8)
    var error by mutableStateOf<String?>(null)
    var scaleError by mutableStateOf<String?>(null)
    val zooming get() = held || locked
    val gain get() = (if (active) .75f else 1f) * (if (zooming) (16 - steps) / 16f else 1f)
    var lens by mutableStateOf(false)
    var frozen by mutableStateOf(false)
    var level by mutableIntStateOf(2)
    internal var frame by mutableStateOf<LensFrame?>(null)
    private var pending: Long? = null
    private var started = 0L
    private var parts = 0
    private val bytes = StringBuilder()
    private var decode: Job? = null
    private var timeout: Job? = null
    private var zoomTimeout: Job? = null
    private var lastZoom = 0
    private var pinch = 0
    private var inFlight = false
    private var wanted = 0
    private var enabled = false

    fun attach() {
        enabled = true
        query("status", autoRetry = true)
    }
    fun detach() {
        if (enabled && !panLens && (lastZoom != 0 || inFlight || zooming)) send("cev.couch.zoom:0")
        enabled = false
        zoomTimeout?.cancel()
        timeout?.cancel()
        ready = false; busy = false; held = false; locked = false
        inFlight = false; wanted = 0; lastZoom = 0; error = null
        stopLens()
    }
    fun query(op: String, autoRetry: Boolean = false) {
        if (!enabled || busy) return
        error = null; busy = true
        if (op != "status") stopLens()
        timeout?.cancel()
        timeout = scope.launch {
            if (autoRetry && op == "status") {
                // Retry initial status probe quickly to avoid losing a race right after
                // connect (before cevd finishes registering the session cipher / poller).
                val waits = longArrayOf(400L, 900L, 1800L, 1900L)
                for (w in waits) {
                    if (!enabled || ready || !busy) return@launch
                    send("cev.couch.$op")
                    delay(w)
                }
            } else {
                send("cev.couch.$op")
                delay(5000)
            }
            if (!enabled || ready) return@launch
            busy = false
            error = "No Couch reply. Check cevd, then retry."
        }
    }
    fun zoom(n: Int) {
        if (panLens) {
            if (n == 0) stopLens() else {
                val factor = (16f / (16 - n) + .5f).toInt().coerceIn(1,4)
                if (factor != level) { clearFrame(); level = factor }
                lens = true
            }
            return
        }
        if (n > 0 && lens) stopLens()
        wanted = n
        if (!enabled || (inFlight && n != 0) || (!inFlight && wanted == lastZoom)) return
        // Never wait for the zoom-in acknowledgement to transmit a release.
        inFlight = true
        send("cev.couch.zoom:$wanted")
        zoomTimeout?.cancel()
        zoomTimeout = scope.launch {
            delay(3500)
            if (inFlight) {
                inFlight = false; locked = false; held = false; wanted = 0; lastZoom = 0
                send("cev.couch.zoom:0")
                error = "Zoom timed out; reset requested"
            }
        }
    }
    fun release() { held = false; locked = false; zoom(0) }
    fun pinchBy(delta: Int) {
        if (!zooming) return
        pinch += delta
        val ticks = pinch / 120
        if (ticks == 0) return
        pinch %= 120
        steps = (steps + ticks).coerceIn(1, 12)
        zoom(steps)
    }
    fun resetPinch() { pinch = 0 }
    fun receive(obj: JsonObject) {
        if (!enabled) return
        val kind = obj["kind"]?.jsonPrimitive?.content
        if (kind == "lens") { receiveLens(obj); return }
        if (kind != "couch") return
        val op = obj["op"]?.jsonPrimitive?.content ?: return
        val problem = obj["error"]?.jsonPrimitive?.contentOrNull
        if (op.startsWith("zoom:")) {
            if (wanted == 0 && op != "zoom:0" && inFlight) {
                if (problem != null) error = problem
                return
            }
            zoomTimeout?.cancel()
            inFlight = false
            if (problem != null) {
                error = problem; held = false; locked = false
                if (op != "zoom:0") { lastZoom = -1; zoom(0) }
                else { locked = true; lastZoom = steps; wanted = steps }
                return
            }
            lastZoom = obj["zoom"]?.jsonPrimitive?.intOrNull ?: 0
            zoom(wanted)
            return
        }
        timeout?.cancel(); busy = false
        if (problem != null) {
            if (op != "status") query("status")
            error = problem
            return
        }
        ready = true
        active = obj["active"]?.jsonPrimitive?.booleanOrNull == true
        desk = obj["desk"]?.jsonPrimitive?.intOrNull ?: 0
        current = obj["scale"]?.jsonPrimitive?.intOrNull ?: 0
        scaleError = obj["scaleError"]?.jsonPrimitive?.contentOrNull
        hasZoom = obj["magnifier"]?.jsonPrimitive?.booleanOrNull == true
        hasLens = obj["lens"]?.jsonPrimitive?.booleanOrNull == true
        panLens = obj["panLens"]?.jsonPrimitive?.booleanOrNull == true
        if (target <= desk) target = scales.firstOrNull { it > desk } ?: 0
        if (op == "desk") { lastZoom = 0; held = false; locked = false }
    }
    fun clearFrame() {
        decode?.cancel(); pending = null; parts = 0; bytes.clear(); frame = null
    }
    fun stopLens() {
        if (panLens) { held = false; locked = false }
        lens = false; frozen = false; panning = false; clearFrame()
    }
    fun requestLens() {
        if (!enabled || !lens || frozen) return
        val now = SystemClock.elapsedRealtime()
        if (pending != null) {
            if (now - started > 4500) { stopLens(); error = "Lens timed out" }
            return
        }
        val token = SystemClock.elapsedRealtimeNanos()
        started = now; pending = token; parts = 0; bytes.clear()
        val anchor = if (panLens) ":${(anchorX * 65535).toInt()}:${(anchorY * 65535).toInt()}" else ""
        send("cev.display.lens:$token:$level$anchor")
    }
    private fun receiveLens(obj: JsonObject) {
        if (!lens || frozen) return
        val id = obj["token"]?.jsonPrimitive?.longOrNull ?: return
        if (id != pending && id != frame?.token) return
        obj["error"]?.jsonPrimitive?.contentOrNull?.let { stopLens(); error = it; return }
        if (id != pending) return
        val n = obj.getValue("count").jsonPrimitive.int
        val i = obj.getValue("index").jsonPrimitive.int
        val data = obj.getValue("hex").jsonPrimitive.content
        if (n !in 1..32 || i != parts || i >= n || data.length > 32000 || data.length % 2 != 0) {
            stopLens(); error = "Incomplete Lens frame"; return
        }
        bytes.append(data); parts++
        if (parts != n) return
        val hex = bytes.toString()
        val x = obj.getValue("x").jsonPrimitive.int
        val y = obj.getValue("y").jsonPrimitive.int
        if (panLens) {
            val w = obj.getValue("screenW").jsonPrimitive.int.coerceAtLeast(1)
            val h = obj.getValue("screenH").jsonPrimitive.int.coerceAtLeast(1)
            cropW = (obj.getValue("width").jsonPrimitive.int.toFloat() / w).coerceIn(0f, 1f)
            cropH = (obj.getValue("height").jsonPrimitive.int.toFloat() / h).coerceIn(0f, 1f)
            if (!panning) {
                anchorX = anchorX.coerceIn(cropW / 2, 1f - cropW / 2)
                anchorY = anchorY.coerceIn(cropH / 2, 1f - cropH / 2)
            }
        }
        decode = scope.launch {
            val bitmap = withContext(Dispatchers.Default) {
                runCatching {
                    val b = ByteArray(hex.length / 2) { j ->
                        (hex[j*2].digitToInt(16)*16 + hex[j*2+1].digitToInt(16)).toByte()
                    }
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(b, 0, b.size, bounds)
                    require(bounds.outWidth in 1..640 && bounds.outHeight in 1..320)
                    BitmapFactory.decodeByteArray(b, 0, b.size)
                }.getOrNull()
            }
            if (pending != id || frozen || !lens) return@launch
            pending = null
            if (bitmap == null) { stopLens(); error = "Invalid Lens image" }
            else frame = LensFrame(id, bitmap, x, y)
        }
    }
    fun freeze() {
        if (frame == null) return
        frozen = !frozen; pending = null; decode?.cancel()
        if (!frozen) frame = null
    }
    companion object { val scales = listOf(150, 175, 200, 225, 250) }
}

/** Slim bezel pill matching BezelModePill in TrackpadScreen. */
@Composable
private fun TrayPill(
    label: String,
    active: Boolean = false,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    Box(
        modifier
            .height(28.dp)
            .widthIn(min = 36.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(if (active) CeVColors.Amber else CeVColors.SurfaceElevated)
            .border(1.dp, if (active) CeVColors.AmberGlow else CeVColors.Border, RoundedCornerShape(7.dp))
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, onClick = onClick) else Modifier)
            .padding(horizontal = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = when {
                !enabled -> CeVColors.TextMuted
                active -> CeVColors.BgApp
                else -> CeVColors.TextPrimary
            },
            fontFamily = FontFamily.Monospace,
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
    }
}

/** Couch / scale / Lens pills rendered inside the Top Mode Bezel horizontal scroll tray. */
@Composable
internal fun CouchTrayPills(s: CouchState, connected: Boolean, showLens: Boolean = true) {
    if (!connected) return
    val options = CouchState.scales.filter { it > s.desk }
    val modeLabel = when {
        s.busy -> "WAIT\u2026"
        !s.ready -> "RETRY"
        s.scaleError != null || options.isEmpty() -> "SCALE ?"
        s.active -> "DESK"
        else -> "COUCH"
    }
    TrayPill(modeLabel, active = s.active) {
        NativeCore.notifyUserActivity()
        when {
            !s.ready -> s.query("status")
            s.active -> s.query("desk")
            s.scaleError != null || options.isEmpty() -> s.error = s.scaleError ?: "Already at maximum scale"
            else -> s.query("on:${s.target}")
        }
    }
    if (s.ready && s.desk > 0 && options.isNotEmpty()) {
        TrayPill("${if (s.active) s.current else s.target}%", active = s.active, enabled = !s.busy && !s.active) {
            NativeCore.notifyUserActivity()
            s.target = options[(options.indexOf(s.target) + 1) % options.size]
        }
    }
    if (s.hasLens && showLens) {
        TrayPill("LENS", active = s.lens) {
            NativeCore.notifyUserActivity()
            if (s.lens) s.stopLens() else { s.error = null; s.lens = true }
        }
    }
}

/** Compact status / error strip shown under the top bezel, above the canvas. */
@Composable
internal fun CouchTrayNotice(s: CouchState, connected: Boolean) {
    if (!connected) return
    val error = s.error
    if (error != null) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 3.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(CeVColors.AmberSubtle)
                .border(1.dp, CeVColors.AmberStroke, RoundedCornerShape(8.dp))
                .clickable { s.error = null }
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(error, color = CeVColors.Amber, fontSize = 11.sp, maxLines = 2)
        }
        return
    }
    val notice = when {
        s.ready && !s.hasZoom && !s.panLens -> "Desktop zoom unavailable on this host. Update cevd for Niri Lens."
        s.panLens && s.lens -> "Phone zoom  \u00b7  Drag to pan  \u00b7  Tap to click"
        else -> null
    }
    if (notice != null) {
        Text(notice, color = CeVColors.TextSecondary, fontSize = 11.sp,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 3.dp))
    }
}

@Composable
internal fun LensPreview(s: CouchState, onClick: () -> Unit, modifier: Modifier) {
    LaunchedEffect(s.lens, s.frozen, s.level) {
        while (s.lens && !s.frozen) { s.requestLens(); delay(100) }
    }
    val f = s.frame
    Column(
        modifier
            .padding(horizontal = 10.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(CeVColors.SurfaceCard)
            .border(1.dp, CeVColors.Border, RoundedCornerShape(14.dp)),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                "LENS ${s.level}\u00d7",
                color = CeVColors.Amber,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.weight(1f),
            )
            TrayPill(if (s.frozen) "LIVE" else "FREEZE", active = s.frozen) {
                NativeCore.notifyUserActivity(); s.freeze()
            }
            TrayPill("\u00d7") {
                NativeCore.notifyUserActivity(); s.stopLens()
            }
        }
        HorizontalDivider(thickness = 1.dp, color = CeVColors.BorderSubtle)
        Row(Modifier.weight(1f).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                if (f == null) Text("Waiting for Lens\u2026", color = CeVColors.TextSecondary)
                else {
                    val bmp = f.bitmap
                    Box(Modifier.aspectRatio(bmp.width.toFloat() / bmp.height)) {
                        Image(bmp.asImageBitmap(), "Desktop around cursor", contentScale = ContentScale.FillBounds,
                            modifier = Modifier.fillMaxSize().pointerInput(s.frozen, s.panLens) {
                                if (s.panLens && !s.frozen) detectDragGestures(
                                    onDragStart = { NativeCore.notifyUserActivity() },
                                    onDragEnd = { s.endPan() }, onDragCancel = { s.endPan() }
                                ) { change, delta ->
                                    change.consume(); s.pan(delta.x / size.width, delta.y / size.height)
                                }
                            }.pointerInput(s.frozen) {
                                if (!s.frozen) detectTapGestures { p ->
                                    val live = s.frame ?: return@detectTapGestures
                                    val u = (p.x * 65536 / size.width).toInt().coerceIn(0, 65535)
                                    val v = (p.y * 65536 / size.height).toInt().coerceIn(0, 65535)
                                    NativeCore.sendMacro("cev.display.lens:${live.token}:tap:$u:$v"); onClick()
                                }
                            })
                        if (f.x >= 0 && f.y >= 0) Canvas(Modifier.fillMaxSize()) {
                            val at = Offset((f.x + .5f) * size.width / bmp.width, (f.y + .5f) * size.height / bmp.height)
                            drawCircle(Color.Black, 8.dp.toPx(), at, style = Stroke(4.dp.toPx()))
                            drawCircle(Color(0xffffba48), 8.dp.toPx(), at, style = Stroke(2.dp.toPx()))
                        }
                    }
                }
            }
            Column(Modifier.padding(end = 6.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                TrayPill("${s.level}\u00d7", active = true) {
                    NativeCore.notifyUserActivity(); s.clearFrame(); s.frozen = false; s.level = s.level % 4 + 1
                }
            }
        }
    }
}
