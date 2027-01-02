package com.fev.cev.ui.screens

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.fev.cev.data.CeVSettings
import com.fev.cev.data.LiveTextState
import com.fev.cev.data.StickyMods
import com.fev.cev.nativecore.MouseBtn
import com.fev.cev.nativecore.NativeCore
import com.fev.cev.nativecore.NiriActions
import com.fev.cev.nativecore.PinchPhase
import com.fev.cev.ui.components.StickyModBar
import com.fev.cev.ui.components.SystemImeBridgeBar
import com.fev.cev.ui.components.VerticalModStrip
import com.fev.cev.ui.components.KeyBridge
import com.fev.cev.ui.components.LocalKeyBridge
import com.fev.cev.ui.theme.CeVColors
import com.fev.cev.ui.theme.CeVIcons
import com.fev.cev.ui.theme.CeVPalette
import com.fev.cev.ui.theme.cevSliderColors
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

@Stable
/* ------------------------------------------------------------------ */
/* Pointer sinks: local HID (Trackpad tab) vs remote display host     */
/* ------------------------------------------------------------------ */

interface PointerSink {
    val pinchEnabled: Boolean get() = true
    fun mouseDelta(dxQ4: Int, dyQ4: Int)
    fun mouseButton(button: Int, pressed: Boolean)
    fun scroll(dxHi: Int, dyHi: Int)
    fun pinchZoom(delta: Int, phase: Int)
    fun pinchZoomAt(delta: Int, phase: Int, cx: Float, cy: Float) = pinchZoom(delta, phase)
    fun niriAction(actionId: Int, argI32: Int, argStr: String)
    fun centerCursor()
}

object LocalSink : PointerSink {
    override fun mouseDelta(dxQ4: Int, dyQ4: Int) = NativeCore.sendMouseDelta(dxQ4, dyQ4)
    override fun mouseButton(button: Int, pressed: Boolean) = NativeCore.sendMouseButton(button, pressed)
    override fun scroll(dxHi: Int, dyHi: Int) = NativeCore.sendScroll(dxHi, dyHi)
    override fun pinchZoom(delta: Int, phase: Int) = NativeCore.sendPinchZoom(delta, phase)
    override fun niriAction(actionId: Int, argI32: Int, argStr: String) = NativeCore.sendNiriAction(actionId, argI32, argStr)
    override fun centerCursor() = NativeCore.centerCursor()
}

class DisplaySink : PointerSink {
    override val pinchEnabled: Boolean = true
    /** When true, pinch / 2F drag modify the local Android view instead of the remote desktop. */
    var viewMode: Boolean = false
    /** Local view pinch: delta (hi-res units), focal x/y in screen pixels (negative = unknown). */
    var onLocalZoom: ((Float, Float, Float) -> Unit)? = null
    /** Local view two-finger pan in hi-res scroll units. */
    var onLocalPan: ((Float, Float) -> Unit)? = null
    private val btnNames = mapOf(
        MouseBtn.LEFT to "left",
        MouseBtn.RIGHT to "right",
        MouseBtn.MIDDLE to "middle",
        MouseBtn.SIDE to "back",
        MouseBtn.EXTRA to "forward",
    )
    private var scrollRem = 0
    private var zoomRem = 0f

    override fun mouseDelta(dxQ4: Int, dyQ4: Int) {
        if (dxQ4 == 0 && dyQ4 == 0) return
        val dx = ((dxQ4 / 16.0) * 100.0).toInt() / 100.0
        val dy = ((dyQ4 / 16.0) * 100.0).toInt() / 100.0
        NativeCore.sendMacro("cev.display.move:$dx,$dy")
    }

    override fun mouseButton(button: Int, pressed: Boolean) {
        val name = btnNames[button] ?: return
        NativeCore.sendMacro("cev.display.hold:$name:${if (pressed) 1 else 0}")
    }

    override fun scroll(dxHi: Int, dyHi: Int) {
        if (viewMode) {
            onLocalPan?.invoke(dxHi.toFloat(), dyHi.toFloat())
            return
        }
        scrollRem += dyHi
        val notches = scrollRem / 120
        if (notches != 0) {
            scrollRem -= notches * 120
            NativeCore.sendMacro("cev.display.scroll:$notches")
        }
    }

    override fun pinchZoom(delta: Int, phase: Int) = pinchZoomAt(delta, phase, -1f, -1f)

    override fun pinchZoomAt(delta: Int, phase: Int, cx: Float, cy: Float) {
        if (viewMode) {
            onLocalZoom?.invoke(delta.toFloat(), cx, cy)
            return
        }
        zoomRem += delta
        val steps = (zoomRem / 120f).toInt()
        if (steps != 0) {
            zoomRem -= steps * 120f
            NativeCore.sendMacro("cev.display.zoom:$steps")
        }
    }

    override fun niriAction(actionId: Int, argI32: Int, argStr: String) {
        val name = when (actionId) {
            NiriActions.TOGGLE_OVERVIEW -> "toggle-overview"
            NiriActions.FOCUS_COLUMN_LEFT -> "focus-column-left"
            NiriActions.FOCUS_COLUMN_RIGHT -> "focus-column-right"
            NiriActions.FOCUS_WORKSPACE_UP -> "focus-workspace-up"
            NiriActions.FOCUS_WORKSPACE_DOWN -> "focus-workspace-down"
            else -> return
        }
        NativeCore.sendMacro("cev.display.action:$name")
    }

    override fun centerCursor() {}
}

private class TrackpadHudState {
    var activeFingers by mutableIntStateOf(0)
    var dragLocked by mutableStateOf(false)
    var lastGestureLabel by mutableStateOf("MOVE · TAP · 2F SCROLL · PINCH")
    var liveHz by mutableIntStateOf(0)
}

@Composable
fun TrackpadScreen(
    couch: CouchState? = null,
    settings: CeVSettings,
    onUpdateSettings: (CeVSettings) -> Unit,
    mods: StickyMods,
    onModsChange: (StickyMods) -> Unit,
    liveText: LiveTextState,
    onLiveTextChange: (LiveTextState) -> Unit,
    onDesktopPointerClick: () -> Unit,
    imeVisible: Boolean,
    onToggleIme: () -> Unit,
    isForeground: Boolean = true,
    isConnected: Boolean = false,
    idleDisconnected: Boolean = false,
    compositorLabel: String = "NIRI",
    isHyprland: Boolean = false,
    onTrackpadActiveChanged: (Boolean) -> Unit = {},
    desktop: Boolean = false,
    sink: PointerSink = LocalSink,
    keyBridge: KeyBridge = LocalKeyBridge,
    stackedLayout: Boolean = false,
    overlay: Boolean = false,
    chromeVisible: Boolean = true,
    chromeAlpha: Float = 1f,
    chromeTopInset: Dp = 54.dp,
    imeShowTick: Int = 0,
    imeZoomLabel: String? = null,
    onCycleImeZoom: (() -> Unit)? = null,
    onImeInputKey: (Int, Int) -> Unit = { _, _ -> },
    onOverlayActivity: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val palette = CeVColors.palette
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val animatorsEnabled = remember { ValueAnimator.areAnimatorsEnabled() }
    val animateWaves = isForeground && !idleDisconnected && animatorsEnabled

    val hudState = remember {
        TrackpadHudState().apply {
            if (!sink.pinchEnabled) lastGestureLabel = "MOVE · TAP · 2F SCROLL"
        }
    }
    var scrollLocked by remember { mutableStateOf(false) }
    var showTuning by remember { mutableStateOf(false) }
    LaunchedEffect(imeVisible, showTuning) {
        if (imeVisible || showTuning) {
            couch?.release()
            couch?.stopLens()
        }
    }
    var niriGestureMode by remember { mutableStateOf(false) }

    var gyroLocked by remember { mutableStateOf(false) }
    val gyroActive = gyroLocked
    val precision by rememberUpdatedState(couch?.gain ?: 1f)
    val singleFingerScroll = gyroActive || scrollLocked

    val currentOnDesktopPointerClick by rememberUpdatedState(onDesktopPointerClick)
    val currentOnTrackpadActiveChanged by rememberUpdatedState(onTrackpadActiveChanged)

    // Disarm gyro on idle disconnect so a stationary phone never keeps IMU powered
    LaunchedEffect(idleDisconnected) {
        if (idleDisconnected && gyroLocked) {
            gyroLocked = false
        }
    }

    // Adaptive 120Hz boost only while touching or using gyro (+1.5s tail)
    LaunchedEffect(hudState.activeFingers, gyroActive) {
        if (hudState.activeFingers > 0 || gyroActive) {
            currentOnTrackpadActiveChanged(true)
        } else {
            delay(1500)
            currentOnTrackpadActiveChanged(false)
        }
    }

    // Center cursor on focused monitor whenever GYRO activates
    LaunchedEffect(gyroActive) {
        if (gyroActive) {
            sink.centerCursor()
        }
    }

    // Gyro Air-Mouse sensor listener (active only while gyroLocked && foreground && connected)
    DisposableEffect(gyroActive, isForeground, isConnected, settings.gyroSensitivity) {
        if (!gyroActive || !isForeground || !isConnected) {
            onDispose { }
        } else {
            val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            val gyro = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

            fun readRotation(): Int {
                @Suppress("DEPRECATION")
                return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    context.display?.rotation ?: Surface.ROTATION_0
                } else {
                    wm?.defaultDisplay?.rotation ?: Surface.ROTATION_0
                }
            }

            var cachedRotation = readRotation()
            val displayListener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) {}
                override fun onDisplayRemoved(displayId: Int) {}
                override fun onDisplayChanged(displayId: Int) {
                    if (displayId == Display.DEFAULT_DISPLAY) {
                        cachedRotation = readRotation()
                    }
                }
            }
            dm?.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))

            var lastNs = 0L
            val listener = object : SensorEventListener {
                override fun onSensorChanged(ev: SensorEvent) {
                    if (lastNs == 0L) {
                        lastNs = ev.timestamp
                        return
                    }
                    val dt = ((ev.timestamp - lastNs) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                    lastNs = ev.timestamp

                    val gx = ev.values[0]
                    val gy = ev.values[1]
                    val gz = ev.values[2]

                    val (yawRate, pitchRate) = when (cachedRotation) {
                        Surface.ROTATION_90 -> -(gz * 0.85f + gx * 0.35f) to gy
                        Surface.ROTATION_270 -> -(gz * 0.85f - gx * 0.35f) to -gy
                        Surface.ROTATION_180 -> -(gz * 0.85f - gy * 0.35f) to gx
                        else -> -(gz * 0.85f + gy * 0.35f) to -gx
                    }

                    val deadzone = 0.022f
                    val vx = if (abs(yawRate) < deadzone) 0f else yawRate
                    val vy = if (abs(pitchRate) < deadzone) 0f else pitchRate
                    if (vx == 0f && vy == 0f) return

                    val gain = settings.gyroSensitivity * precision * 950f * dt * 16f
                    val dxQ4 = (vx * gain).roundToInt()
                    val dyQ4 = (vy * gain).roundToInt()
                    if (dxQ4 != 0 || dyQ4 != 0) {
                        sink.mouseDelta(dxQ4, dyQ4)
                    }
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }
            if (gyro != null) {
                sm.registerListener(listener, gyro, 8_000, 0)
            }
            onDispose {
                sm?.unregisterListener(listener)
                dm?.unregisterDisplayListener(displayListener)
            }
        }
    }

    fun toggleScrollLock() {
        NativeCore.notifyUserActivity()
        if (settings.hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        val next = !scrollLocked
        scrollLocked = next
        if (next) niriGestureMode = false
    }

    @Composable
    fun TuningDrawer() {
        AnimatedVisibility(visible = showTuning) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(CeVColors.SurfaceCard)
                    .border(1.dp, CeVColors.AmberStroke, RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SliderRow(
                    label = "POINTER SENSITIVITY",
                    valueText = "${"%.2f".format(settings.pointerSensitivity)}x",
                    value = settings.pointerSensitivity,
                    range = 0.3f..4.0f,
                    onChange = { onUpdateSettings(settings.copy(pointerSensitivity = it)) },
                )
                SliderRow(
                    label = "SCROLL SPEED",
                    valueText = "${"%.2f".format(settings.scrollSensitivity)}x",
                    value = settings.scrollSensitivity,
                    range = 0.3f..3.0f,
                    onChange = { onUpdateSettings(settings.copy(scrollSensitivity = it)) },
                )
                if (!desktop) {
                    SliderRow(
                        label = "GYRO AIR-MOUSE",
                        valueText = "${"%.2f".format(settings.gyroSensitivity)}x",
                        value = settings.gyroSensitivity,
                        range = 0.4f..3.5f,
                        onChange = { onUpdateSettings(settings.copy(gyroSensitivity = it)) },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TuningChip("ACCEL", settings.pointerAccel, Modifier.weight(1f)) {
                        onUpdateSettings(settings.copy(pointerAccel = !settings.pointerAccel))
                    }
                    TuningChip("NAT SCROLL", settings.naturalScroll, Modifier.weight(1f)) {
                        onUpdateSettings(settings.copy(naturalScroll = !settings.naturalScroll))
                    }
                    TuningChip("HAPTICS", settings.hapticsEnabled, Modifier.weight(1f)) {
                        onUpdateSettings(settings.copy(hapticsEnabled = !settings.hapticsEnabled))
                    }
                }
            }
        }
    }

    @Composable
    fun TouchCanvas(modifier: Modifier) {
        AndroidView(
            factory = { ctx ->
                TrackpadTouchView(ctx).apply {
                    this.sink = sink
                    this.settings = settings
                    this.niriGestureMode = niriGestureMode
                    this.singleFingerScroll = singleFingerScroll
                    this.animateWaves = animateWaves
                    this.updatePalette(palette)
                    this.onPointerClick = { currentOnDesktopPointerClick() }
                    onStateUpdate = { fingers, drag, label, hz ->
                        hudState.activeFingers = fingers
                        hudState.dragLocked = drag
                        if (label != null) hudState.lastGestureLabel = label
                        if (hz != null) hudState.liveHz = hz
                        if (fingers > 0) onOverlayActivity()
                    }
                }
            },
            update = { tv ->
                tv.sink = sink
                tv.settings = settings
                tv.couch = couch
                tv.niriGestureMode = niriGestureMode
                tv.singleFingerScroll = singleFingerScroll
                tv.animateWaves = animateWaves
                tv.onPointerClick = { currentOnDesktopPointerClick() }
                tv.updatePalette(palette)
            },
            modifier = modifier,
        )
    }

    @Composable
    fun TuningPill(modifier: Modifier = Modifier) {
        Row(
            modifier = modifier
                .height(28.dp)
                .clip(RoundedCornerShape(7.dp))
                .background(if (showTuning) CeVColors.AmberSubtle else CeVColors.SurfaceElevated)
                .border(
                    1.dp,
                    if (showTuning) CeVColors.Amber else CeVColors.Border,
                    RoundedCornerShape(7.dp),
                )
                .clickable {
                    NativeCore.notifyUserActivity()
                    if (settings.hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    showTuning = !showTuning
                }
                .padding(horizontal = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Icon(
                imageVector = CeVIcons.Tune,
                contentDescription = "Sensitivity",
                tint = if (showTuning) CeVColors.Amber else CeVColors.TextSecondary,
                modifier = Modifier.size(12.dp),
            )
            Text(
                text = "${"%.2f".format(settings.pointerSensitivity)}x",
                color = if (showTuning) CeVColors.Amber else CeVColors.TextPrimary,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 9.sp,
            )
        }
    }

    @Composable
    fun TrayContent(modifier: Modifier) {
        Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Compositor 1F swipe mode toggle (Niri / Hyprland) — inert in the TAP-only overlay
                if (!overlay) {
                    BezelModePill(
                        label = compositorLabel,
                        active = niriGestureMode,
                        onClick = {
                            NativeCore.notifyUserActivity()
                            if (settings.hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            val next = !niriGestureMode
                            niriGestureMode = next
                            if (next) {
                                gyroLocked = false
                                scrollLocked = false
                            }
                        },
                    )
                }

                if (!desktop) {
                    // Gyro lock toggle pill
                    BezelModePill(
                        label = "GYRO",
                        icon = CeVIcons.ScreenRotation,
                        active = gyroLocked,
                        onClick = {
                            NativeCore.notifyUserActivity()
                            if (settings.hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            val next = !gyroLocked
                            gyroLocked = next
                            if (next) niriGestureMode = false
                        },
                    )

                    // Live Gyro Re-Center button
                    AnimatedVisibility(visible = gyroActive) {
                        Box(
                            modifier = Modifier
                                .height(36.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(CeVColors.AmberSubtle)
                                .border(1.dp, CeVColors.AmberStroke, RoundedCornerShape(9.dp))
                                .clickable {
                                    NativeCore.notifyUserActivity()
                                    if (settings.hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                    sink.centerCursor()
                                }
                                .padding(horizontal = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "CENTER",
                                color = CeVColors.Amber,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 10.sp,
                            )
                        }
                    }
                }

                // 1F Scroll Lock toggle pill (trackpad-only; inert in the TAP overlay)
                if (!overlay) {
                    BezelModePill(
                        label = if (scrollLocked) "1F SCR*" else "1F SCR",
                        active = scrollLocked,
                        onClick = { toggleScrollLock() },
                    )
                }

                // Couch / scale pills live in the same horizontal bezel tray (Lens is removed in overlay)
                if (couch != null) {
                    CouchTrayPills(couch, isConnected && isForeground, showLens = !overlay)
                }
            }

            // Sensitivity drawer toggle pill
            TuningPill()
        }
    }

    @Composable
    fun GestureTelemetryRow(modifier: Modifier) {
        Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TrackpadGestureLabel(
                hudState = hudState,
                gyroActive = gyroActive,
                scrollLocked = scrollLocked,
                niriGestureMode = niriGestureMode,
                compositorLabel = compositorLabel,
                modifier = Modifier.weight(1f),
            )

            if (hudState.dragLocked) {
                Box(
                    modifier = Modifier
                        .height(22.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(CeVColors.Amber)
                        .padding(horizontal = 7.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "DRAG",
                        color = CeVColors.BgApp,
                        style = TextStyle(
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 9.5.sp,
                            lineHeight = 10.sp,
                            platformStyle = PlatformTextStyle(includeFontPadding = false),
                            lineHeightStyle = LineHeightStyle(
                                alignment = LineHeightStyle.Alignment.Center,
                                trim = LineHeightStyle.Trim.Both,
                            ),
                        ),
                    )
                }
            }

            TrackpadHzBadge(hudState = hudState)
        }
    }

    @Composable
    fun TrackpadSurface(surfaceModifier: Modifier) {
        val modeActive = hudState.dragLocked || gyroActive || scrollLocked || niriGestureMode
        Column(
            modifier = surfaceModifier
                .clip(RoundedCornerShape(18.dp))
                .background(CeVColors.SurfaceRecessed)
                .border(
                    width = 1.dp,
                    color = if (modeActive) CeVColors.Amber else CeVColors.Border,
                    shape = RoundedCornerShape(18.dp),
                ),
        ) {
            // Attached Top Mode Bezel (outside TrackpadTouchView bounds — zero accidental cursor jumps)
            TrayContent(
                Modifier
                    .fillMaxWidth()
                    .background(CeVColors.SurfaceCard)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            )

            HorizontalDivider(thickness = 1.dp, color = CeVColors.BorderSubtle)

            if (couch != null && !imeVisible && !showTuning) {
                CouchTrayNotice(couch, isConnected && isForeground)
                AnimatedVisibility(visible = couch.lens) {
                    LensPreview(
                        couch,
                        { currentOnDesktopPointerClick() },
                        Modifier.weight(.8f).fillMaxWidth(),
                    )
                }
            }
            // Touch Canvas + Passive Telemetry Overlay
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(CeVColors.SurfaceRecessed),
            ) {
                TouchCanvas(Modifier.fillMaxSize())

                GestureTelemetryRow(
                    Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .padding(start = 12.dp, end = 30.dp, top = 8.dp),
                )
            }
        }
    }

    if (overlay) {
        val overlayDensity = LocalDensity.current
        val imeInsetDp = with(overlayDensity) {
            WindowInsets.ime.getBottom(overlayDensity).toDp()
        }
        Box(modifier.fillMaxSize()) {
            if (imeVisible) {
                // Live IME: hidden capture field + thin floating live-echo pill above the keyboard,
                // plus the right-edge modifier strip with optional 1-tap zoom cycle.
                SystemImeBridgeBar(
                    mods = mods,
                    onModsChange = onModsChange,
                    liveText = liveText,
                    onLiveTextChange = onLiveTextChange,
                    autoFocus = true,
                    isForeground = isForeground,
                    showTick = imeShowTick,
                    bridge = keyBridge,
                    onInputKey = onImeInputKey,
                    barVisible = false,
                    compactEcho = true,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = imeInsetDp + 6.dp),
                )
                VerticalModStrip(
                    mods = mods,
                    onModsChange = onModsChange,
                    imeVisible = true,
                    onToggleIme = onToggleIme,
                    haptics = settings.hapticsEnabled,
                    bridge = keyBridge,
                    zoomLabel = imeZoomLabel,
                    onCycleZoom = onCycleImeZoom,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 5.dp, bottom = imeInsetDp),
                )
            } else if (chromeVisible) {
                // Right-side island Row 2: [COUCH / %] + [TUNING] paired below the top-right controls
                // (Option B — avoids colliding with the left corner's workspace chip row).
                Column(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(end = 8.dp, top = chromeTopInset),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .graphicsLayer(alpha = chromeAlpha)
                            .clip(RoundedCornerShape(9.dp))
                            .background(Color.Black.copy(alpha = 0.55f))
                            .border(
                                1.dp,
                                CeVColors.AmberStroke.copy(alpha = 0.55f),
                                RoundedCornerShape(9.dp),
                            )
                            .padding(horizontal = 4.dp, vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (couch != null) {
                            CouchTrayPills(couch, isConnected && isForeground, showLens = false)
                        }
                        TuningPill()
                    }
                    if (couch != null && !showTuning) {
                        Box(
                            Modifier
                                .widthIn(max = 320.dp)
                                .graphicsLayer(alpha = chromeAlpha),
                        ) {
                            CouchTrayNotice(couch, isConnected && isForeground)
                        }
                    }
                    if (showTuning) {
                        Box(
                            Modifier
                                .width(280.dp)
                                .graphicsLayer(alpha = chromeAlpha),
                        ) {
                            TuningDrawer()
                        }
                    }
                }
                // Right-edge vertical modifier strip (replaces the bottom mod strip)
                VerticalModStrip(
                    mods = mods,
                    onModsChange = onModsChange,
                    imeVisible = imeVisible,
                    onToggleIme = onToggleIme,
                    haptics = settings.hapticsEnabled,
                    bridge = keyBridge,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 5.dp)
                        .graphicsLayer(alpha = chromeAlpha),
                )
            } else {
                // Keep the modifier + keyboard strip docked in the 20:9 right margin even when HUD is hidden.
                VerticalModStrip(
                    mods = mods,
                    onModsChange = onModsChange,
                    imeVisible = false,
                    onToggleIme = onToggleIme,
                    haptics = settings.hapticsEnabled,
                    bridge = keyBridge,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 5.dp)
                        .graphicsLayer(alpha = 0.45f),
                )
            }
        }
    } else if (isLandscape && !stackedLayout) {
        Column(
            modifier = modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (imeVisible) {
                SystemImeBridgeBar(
                    mods = mods,
                    onModsChange = onModsChange,
                    liveText = liveText,
                    onLiveTextChange = onLiveTextChange,
                    autoFocus = true,
                    isForeground = isForeground,
                    bridge = keyBridge,
                )
            }
            TuningDrawer()
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TrackpadSurface(Modifier.weight(1f).fillMaxHeight())

                if (!imeVisible) {
                    Column(
                        modifier = Modifier.width(232.dp).fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        StickyModBar(
                            mods = mods,
                            onModsChange = onModsChange,
                            imeVisible = imeVisible,
                            onToggleIme = onToggleIme,
                            haptics = settings.hapticsEnabled,
                            liveText = liveText,
                            onLiveTextChange = onLiveTextChange,
                            bridge = keyBridge,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            HoldMouseButton("LMB", MouseBtn.LEFT, settings.hapticsEnabled, Modifier.weight(1f).fillMaxHeight(), onPress = { currentOnDesktopPointerClick() }, sink = sink)
                            HoldMouseButton("RMB", MouseBtn.RIGHT, settings.hapticsEnabled, Modifier.weight(1f).fillMaxHeight(), onPress = { currentOnDesktopPointerClick() }, sink = sink)
                        }
                        HoldMouseButton("MMB", MouseBtn.MIDDLE, settings.hapticsEnabled, Modifier.fillMaxWidth().height(48.dp), sink = sink)
                        Row(
                            modifier = Modifier.fillMaxWidth().height(48.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            HoldMouseButton("BACK", MouseBtn.SIDE, settings.hapticsEnabled, Modifier.weight(1f).fillMaxHeight(), sink = sink)
                            HoldMouseButton("FWD", MouseBtn.EXTRA, settings.hapticsEnabled, Modifier.weight(1f).fillMaxHeight(), sink = sink)
                        }
                    }
                }
            }
        }
    } else {
        Column(
            modifier = modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            StickyModBar(
                mods = mods,
                onModsChange = onModsChange,
                imeVisible = imeVisible,
                onToggleIme = onToggleIme,
                haptics = settings.hapticsEnabled,
                liveText = liveText,
                onLiveTextChange = onLiveTextChange,
                bridge = keyBridge,
            )

            if (imeVisible) {
                SystemImeBridgeBar(
                    mods = mods,
                    onModsChange = onModsChange,
                    liveText = liveText,
                    onLiveTextChange = onLiveTextChange,
                    autoFocus = true,
                    isForeground = isForeground,
                    bridge = keyBridge,
                )
            }

            TuningDrawer()

            TrackpadSurface(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp),
            )

            AnimatedVisibility(visible = niriGestureMode) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val leftLbl = if (isHyprland) "← WIN" else "← COL"
                    val rightLbl = if (isHyprland) "WIN →" else "COL →"
                    listOf(
                        leftLbl to NiriActions.FOCUS_COLUMN_LEFT,
                        "WS ↑" to NiriActions.FOCUS_WORKSPACE_UP,
                        "OVW" to NiriActions.TOGGLE_OVERVIEW,
                        "WS ↓" to NiriActions.FOCUS_WORKSPACE_DOWN,
                        rightLbl to NiriActions.FOCUS_COLUMN_RIGHT,
                    ).forEach { (lbl, act) ->
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(42.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(CeVColors.SurfaceCard)
                                .border(1.dp, CeVColors.AmberStroke, RoundedCornerShape(10.dp))
                                .clickable {
                                    if (settings.hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                    sink.niriAction(act, 0, "")
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = lbl,
                                color = CeVColors.Amber,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 10.sp,
                            )
                        }
                    }
                }
            }

            // Auto-hide mouse button row while Android soft keyboard is open to preserve trackpad space
            if (!imeVisible) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp)
                        .padding(bottom = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HoldMouseButton("BACK", MouseBtn.SIDE, settings.hapticsEnabled, Modifier.weight(0.7f), sink = sink)
                    HoldMouseButton("LMB", MouseBtn.LEFT, settings.hapticsEnabled, Modifier.weight(1.45f), onPress = { currentOnDesktopPointerClick() }, sink = sink)
                    HoldMouseButton("MMB", MouseBtn.MIDDLE, settings.hapticsEnabled, Modifier.weight(0.85f), sink = sink)
                    HoldMouseButton("RMB", MouseBtn.RIGHT, settings.hapticsEnabled, Modifier.weight(1.45f), onPress = { currentOnDesktopPointerClick() }, sink = sink)
                    HoldMouseButton("FWD", MouseBtn.EXTRA, settings.hapticsEnabled, Modifier.weight(0.7f), sink = sink)
                }
            }
        }
    }
}

@Composable
private fun BezelModePill(
    label: String,
    active: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .height(28.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(if (active) CeVColors.Amber else CeVColors.SurfaceElevated)
            .border(
                1.dp,
                if (active) CeVColors.AmberGlow else CeVColors.Border,
                RoundedCornerShape(7.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (active) CeVColors.BgApp else CeVColors.TextSecondary,
                modifier = Modifier.size(12.dp),
            )
        }
        Text(
            text = label,
            color = if (active) CeVColors.BgApp else CeVColors.TextPrimary,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 9.sp,
            maxLines = 1,
        )
    }
}

@Composable
private fun TrackpadGestureLabel(
    hudState: TrackpadHudState,
    gyroActive: Boolean,
    scrollLocked: Boolean,
    niriGestureMode: Boolean,
    compositorLabel: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = when {
            gyroActive -> "GYRO AIR-MOUSE · 1F SCROLL"
            scrollLocked -> "1F SCROLL LOCKED"
            niriGestureMode -> "$compositorLabel SWIPE MODE · 1F L/R/U/D"
            else -> hudState.lastGestureLabel
        },
        color = if (gyroActive || scrollLocked || niriGestureMode) CeVColors.Amber else CeVColors.TextSecondary,
        style = TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            lineHeight = 11.sp,
            platformStyle = PlatformTextStyle(includeFontPadding = false),
            lineHeightStyle = LineHeightStyle(
                alignment = LineHeightStyle.Alignment.Center,
                trim = LineHeightStyle.Trim.Both,
            ),
        ),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

@Composable
private fun TrackpadHzBadge(hudState: TrackpadHudState) {
    val hz = hudState.liveHz
    if (hz > 0) {
        Box(
            modifier = Modifier
                .height(22.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(CeVColors.AmberSubtle)
                .border(1.dp, CeVColors.AmberStroke, RoundedCornerShape(6.dp))
                .padding(horizontal = 7.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "${hz}Hz",
                color = CeVColors.Amber,
                style = TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 9.5.sp,
                    lineHeight = 10.sp,
                    platformStyle = PlatformTextStyle(includeFontPadding = false),
                    lineHeightStyle = LineHeightStyle(
                        alignment = LineHeightStyle.Alignment.Center,
                        trim = LineHeightStyle.Trim.Both,
                    ),
                ),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun SliderRow(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = CeVColors.TextSecondary,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 10.sp,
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
        modifier = Modifier.fillMaxWidth().heightIn(min = 36.dp),
    )
}

@Composable
private fun TuningChip(
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .heightIn(min = 36.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) CeVColors.AmberSubtle else CeVColors.SurfaceElevated)
            .border(1.dp, if (active) CeVColors.Amber else CeVColors.Border, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (active) CeVColors.Amber else CeVColors.TextSecondary,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 10.sp,
        )
    }
}

private class TrackpadTouchView(context: Context) : View(context) {
    var sink: PointerSink = LocalSink
    var couch: CouchState? = null
    private var desktopPinch: CouchState? = null
    private fun routePinch(delta: Int, phase: Int, cx: Float = -1f, cy: Float = -1f) {
        if (phase == PinchPhase.START) {
            desktopPinch = couch?.takeIf { it.zooming }
            desktopPinch?.resetPinch()
        }
        val desktop = desktopPinch
        if (desktop == null) sink.pinchZoomAt(delta, phase, cx, cy)
        else if (phase == PinchPhase.STEP) desktop.pinchBy(delta)
        if (phase == PinchPhase.END) desktopPinch = null
    }
    var settings: CeVSettings = CeVSettings()
    var niriGestureMode: Boolean = false
    var singleFingerScroll: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                gyroScrollEngaged = false
                gyroScrollAccumY = 0f
                scrollRemY = 0f
                invalidate()
            }
        }
    var animateWaves: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                removeCallbacks(waveInvalidateRunnable)
                if (value && isAttachedToWindow) {
                    lastAnimMs = SystemClock.uptimeMillis()
                    invalidate()
                }
            }
        }
    var onStateUpdate: ((fingers: Int, dragLocked: Boolean, label: String?, hz: Int?) -> Unit)? = null
    var onPointerClick: (() -> Unit)? = null

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val reticleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val reticlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val spanLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val railTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val railTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val railThumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val railThumbHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dragBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private var amberRgb = 0xF59E0B
    private var amberGlowRgb = 0xFEF3C7
    private var borderRgb = 0x292524
    private var mutedRgb = 0x78716C

    // Multi-finger visual tracking (up to 10 pointers, zero allocations in onDraw)
    private val pointerActive = BooleanArray(10)
    private val pointerX = FloatArray(10)
    private val pointerY = FloatArray(10)
    private val pointerAlpha = FloatArray(10)
    private val pointerFadeStartMs = LongArray(10)
    private val pointerFadeX = FloatArray(10)
    private val pointerFadeY = FloatArray(10)

    // Dynamic right-edge magnetic scroll rail state
    private var edgeScrollActive = false
    private var railThumbY = -1f
    private var railThumbDrawnY = -1f
    private var railGlow = 0f
    private var railThumbAlpha = 0f
    private var dragGlow = 0f
    private var lastAnimMs = 0L
    private var lastDetentY = 0f

    private var startMs = 0L
    private var twoFingerDownMs = 0L
    private var lastDragReleaseMs = 0L
    private var maxPointers = 0
    private var totalTravel = 0f
    private var maxDisp = 0f
    private var isDragLock = false
    private var pendingTapPending = false
    private val tapHandler = Handler(Looper.getMainLooper())
    private val pendingTapRunnable = Runnable {
        if (pendingTapPending) {
            pendingTapPending = false
            sink.mouseButton(MouseBtn.LEFT, true)
            sink.mouseButton(MouseBtn.LEFT, false)
            tick()
            onPointerClick?.invoke()
            emitState(0, false, "TAP → LMB", 0)
        }
    }
    private var swipeDx = 0f
    private var swipeDy = 0f
    private var swipeFired = false
    private var gyroScrollEngaged = false
    private var twoFingerScrollEngaged = false
    private var twoFingerPinchEngaged = false
    private var twoFingerPinchUsed = false
    private var twoFingerPid0 = -1
    private var twoFingerPid1 = -1
    private var twoFingerStartX0 = 0f
    private var twoFingerStartY0 = 0f
    private var twoFingerStartX1 = 0f
    private var twoFingerStartY1 = 0f
    private var twoFingerStartSpan = 0f
    private var prevSpan = 0f
    private var gyroScrollAccumY = 0f
    private var scrollRemY = 0f
    private var zoomRemHi = 0f
    private val exclusionRect = Rect()

    private var lastReportedFingers = -1
    private var lastReportedDrag = false
    private var lastReportedLabel: String? = null

    private val prevX = FloatArray(4)
    private val prevY = FloatArray(4)
    private val downX = FloatArray(10)
    private val downY = FloatArray(10)

    private var hzWindowStartNs = 0L
    private var hzSamples = 0
    private var gridX = FloatArray(0)
    private var gridY = FloatArray(0)
    private var gridCount = 0
    private var waveTimeSec = 0f
    private val waveInvalidateRunnable = Runnable {
        if (isAttachedToWindow && animateWaves) {
            invalidate()
        }
    }

    init {
        isClickable = true
        isFocusable = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            requestUnbufferedDispatch(InputDevice.SOURCE_ANY)
        }
    }

    private fun argb(rgb: Int, alpha: Int): Int =
        ((alpha.coerceIn(0, 255)) shl 24) or (rgb and 0x00FFFFFF)

    private fun lerpRgbWithAlpha(rgbA: Int, rgbB: Int, t: Float, alpha: Int): Int {
        val u = t.coerceIn(0f, 1f)
        val rA = (rgbA ushr 16) and 0xFF
        val gA = (rgbA ushr 8) and 0xFF
        val bA = rgbA and 0xFF
        val rB = (rgbB ushr 16) and 0xFF
        val gB = (rgbB ushr 8) and 0xFF
        val bB = rgbB and 0xFF
        val r = (rA + (rB - rA) * u).toInt().coerceIn(0, 255)
        val g = (gA + (gB - gA) * u).toInt().coerceIn(0, 255)
        val b = (bA + (bB - bA) * u).toInt().coerceIn(0, 255)
        return ((alpha.coerceIn(0, 255)) shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun rebuildGridPoints(w: Int, h: Int) {
        if (w <= 0 || h <= 0) {
            gridCount = 0
            return
        }
        val density = resources.displayMetrics.density
        val step = 30f * density
        val startX = 22f * density
        val rightLimit = w - 26f * density
        val startY = 36f * density
        val bottomLimit = h - 14f * density
        if (rightLimit <= startX || bottomLimit <= startY) {
            gridCount = 0
            return
        }
        val cols = floor((rightLimit - startX) / step).toInt() + 1
        val rows = floor((bottomLimit - startY) / step).toInt() + 1
        val total = (cols * rows).coerceAtLeast(0)
        if (gridX.size < total) {
            gridX = FloatArray(total)
            gridY = FloatArray(total)
        }
        var idx = 0
        for (r in 0 until rows) {
            val y = startY + r * step
            for (c in 0 until cols) {
                gridX[idx] = startX + c * step
                gridY[idx] = y
                idx++
            }
        }
        gridCount = idx
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildGridPoints(w, h)
        if (railThumbY < 0f && h > 0) {
            railThumbY = h * 0.5f
            railThumbDrawnY = railThumbY
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && width > 0 && height > 0) {
            exclusionRect.set(0, 0, width, height)
            systemGestureExclusionRects = listOf(exclusionRect)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(waveInvalidateRunnable)
        tapHandler.removeCallbacks(pendingTapRunnable)
        pendingTapPending = false
        if (twoFingerPinchEngaged) {
            twoFingerPinchEngaged = false
            routePinch(0, PinchPhase.END)
        }
        twoFingerPinchUsed = false
        edgeScrollActive = false
    }

    fun updatePalette(pal: CeVPalette) {
        val d = pal.textMuted.copy(alpha = 0.32f).toArgb()
        val h = pal.amber.copy(alpha = 0.20f).toArgb()
        val r = pal.amber.toArgb()
        val nextAmberRgb = pal.amber.toArgb() and 0x00FFFFFF
        val nextGlowRgb = pal.amberGlow.toArgb() and 0x00FFFFFF
        val nextBorderRgb = pal.border.toArgb() and 0x00FFFFFF
        val nextMutedRgb = pal.textMuted.toArgb() and 0x00FFFFFF
        if (dotPaint.color != d || haloPaint.color != h || reticlePaint.color != r || amberRgb != nextAmberRgb) {
            dotPaint.color = d
            haloPaint.color = h
            reticlePaint.color = r
            amberRgb = nextAmberRgb
            amberGlowRgb = nextGlowRgb
            borderRgb = nextBorderRgb
            mutedRgb = nextMutedRgb
            invalidate()
        }
    }

    private fun emitState(fingers: Int, drag: Boolean, label: String?, hz: Int?) {
        if (hz != null || fingers != lastReportedFingers || drag != lastReportedDrag || (label != null && label != lastReportedLabel)) {
            lastReportedFingers = fingers
            lastReportedDrag = drag
            if (label != null) lastReportedLabel = label
            onStateUpdate?.invoke(fingers, drag, label, hz)
        }
    }

    private fun tick(strong: Boolean = false) {
        if (settings.hapticsEnabled) {
            performHapticFeedback(
                if (strong) HapticFeedbackConstants.LONG_PRESS else HapticFeedbackConstants.KEYBOARD_TAP,
            )
        }
    }

    private fun detentTick() {
        if (settings.hapticsEnabled) {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    private fun recordSampleHz() {
        val now = System.nanoTime()
        if (hzWindowStartNs == 0L) {
            hzWindowStartNs = now
            hzSamples = 1
            return
        }
        hzSamples++
        val elapsedNs = now - hzWindowStartNs
        if (elapsedNs >= 350_000_000L) {
            val hz = ((hzSamples * 1_000_000_000.0) / elapsedNs).roundToInt()
            hzWindowStartNs = now
            hzSamples = 0
            emitState(maxPointers.coerceAtLeast(1), isDragLock, null, hz)
        }
    }

    private fun snapshotPointers(event: MotionEvent, skipIndex: Int = -1) {
        var slot = 0
        for (i in 0 until event.pointerCount) {
            if (i == skipIndex) continue
            if (slot < 4) {
                prevX[slot] = event.getX(i)
                prevY[slot] = event.getY(i)
                slot++
            }
        }
    }

    private fun emitMoveSample(x: Float, y: Float) {
        val dx = x - prevX[0]
        val dy = y - prevY[0]
        prevX[0] = x
        prevY[0] = y
        val dist = hypot(dx, dy)
        totalTravel += dist
        if (dist > 0.005f) {
            val accel = if (settings.pointerAccel) {
                1f + (dist / 24f).coerceAtMost(1.45f)
            } else {
                1f
            }
            val scale = settings.pointerSensitivity * (couch?.gain ?: 1f) * accel * 16f
            val dxQ4 = (dx * scale).roundToInt()
            val dyQ4 = (dy * scale).roundToInt()
            if (dxQ4 != 0 || dyQ4 != 0) {
                sink.mouseDelta(dxQ4, dyQ4)
            }
        }
        recordSampleHz()
    }

    private fun emitSingleFingerScrollSample(x: Float, y: Float, isEdgeRail: Boolean) {
        val dx = x - prevX[0]
        val dy = y - prevY[0]
        prevX[0] = x
        prevY[0] = y
        totalTravel += hypot(dx, dy)
        val sign = if (settings.naturalScroll) 1f else -1f
        val scrollScale = settings.scrollSensitivity * 4.2f * sign
        val density = resources.displayMetrics.density
        if (!gyroScrollEngaged) {
            gyroScrollAccumY += dy
            if (abs(gyroScrollAccumY) < 12f) {
                recordSampleHz()
                return
            }
            gyroScrollEngaged = true
            lastDetentY = y
            if (isEdgeRail) detentTick()
            scrollRemY += gyroScrollAccumY * scrollScale
        } else {
            scrollRemY += dy * scrollScale
            if (abs(y - lastDetentY) >= 28f * density) {
                lastDetentY = y
                detentTick()
            }
        }
        val dyHi = scrollRemY.roundToInt()
        if (dyHi != 0) {
            scrollRemY -= dyHi
            sink.scroll(0, dyHi)
            emitState(1, isDragLock, if (isEdgeRail) "EDGE SCROLL" else "1F SCROLL", null)
        }
        recordSampleHz()
    }

    private fun emitScrollSample(x0: Float, y0: Float, x1: Float, y1: Float) {
        val dx = ((x0 - prevX[0]) + (x1 - prevX[1])) * 0.5f
        val dy = ((y0 - prevY[0]) + (y1 - prevY[1])) * 0.5f
        prevX[0] = x0
        prevY[0] = y0
        prevX[1] = x1
        prevY[1] = y1
        totalTravel += hypot(dx, dy)
        val sign = if (settings.naturalScroll) 1f else -1f
        val scrollScale = settings.scrollSensitivity * 4.2f * sign
        val dxHi = (dx * scrollScale).roundToInt()
        val dyHi = (dy * scrollScale).roundToInt()
        if (dxHi != 0 || dyHi != 0) {
            sink.scroll(dxHi, dyHi)
            emitState(2, isDragLock, "2F SCROLL", null)
        }
        recordSampleHz()
    }

    private fun emitPinchSample(x0: Float, y0: Float, x1: Float, y1: Float, density: Float) {
        val span = hypot(x1 - x0, y1 - y0)
        val dSpan = span - prevSpan
        prevSpan = span
        totalTravel += abs(dSpan)
        val dSpanDp = dSpan / density.coerceAtLeast(1f)
        zoomRemHi += dSpanDp * 6.5f * settings.scrollSensitivity
        val deltaHi = zoomRemHi.roundToInt()
        if (abs(deltaHi) >= 8) {
            zoomRemHi -= deltaHi
            routePinch(deltaHi, PinchPhase.STEP, (x0 + x1) * 0.5f, (y0 + y1) * 0.5f)
            if (sink.pinchEnabled) {
                emitState(
                    2,
                    isDragLock,
                    if (deltaHi > 0) "2F PINCH OUT · ZOOM +" else "2F PINCH IN · ZOOM -",
                    null,
                )
            }
        }
        recordSampleHz()
    }

    private fun fireNiriSwipe(dx: Float, dy: Float, fingers: Int) {
        swipeFired = true
        tick(strong = true)
        if (abs(dx) > abs(dy)) {
            if (dx > 0) {
                sink.niriAction(NiriActions.FOCUS_COLUMN_LEFT, 0, "")
                emitState(fingers, isDragLock, "→ COL LEFT", null)
            } else {
                sink.niriAction(NiriActions.FOCUS_COLUMN_RIGHT, 0, "")
                emitState(fingers, isDragLock, "← COL RIGHT", null)
            }
        } else {
            // Tablet-style drag: swipe up scrolls down to the workspace below; swipe down scrolls up.
            if (dy < 0) {
                sink.niriAction(NiriActions.FOCUS_WORKSPACE_DOWN, 0, "")
                emitState(fingers, isDragLock, "↑ WS DOWN", null)
            } else {
                sink.niriAction(NiriActions.FOCUS_WORKSPACE_UP, 0, "")
                emitState(fingers, isDragLock, "↓ WS UP", null)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val density = resources.displayMetrics.density
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                NativeCore.notifyUserActivity()
                requestUnbufferedDispatch(event)
                parent?.requestDisallowInterceptTouchEvent(true)
                startMs = System.currentTimeMillis()
                maxPointers = 1
                totalTravel = 0f
                maxDisp = 0f
                swipeDx = 0f
                swipeDy = 0f
                swipeFired = false
                gyroScrollEngaged = false
                twoFingerScrollEngaged = false
                twoFingerPinchEngaged = false
                twoFingerPinchUsed = false
                twoFingerPid0 = -1
                twoFingerPid1 = -1
                twoFingerStartSpan = 0f
                prevSpan = 0f
                gyroScrollAccumY = 0f
                scrollRemY = 0f
                zoomRemHi = 0f
                hzWindowStartNs = System.nanoTime()
                hzSamples = 0

                for (p in 0..9) {
                    pointerActive[p] = false
                }
                val id0 = event.getPointerId(0)
                if (id0 in 0..9) {
                    downX[id0] = event.x
                    downY[id0] = event.y
                    pointerActive[id0] = true
                    pointerX[id0] = event.x
                    pointerY[id0] = event.y
                    pointerAlpha[id0] = 1f
                    pointerFadeStartMs[id0] = 0L
                }

                val railHitWidthPx = 28f * density
                edgeScrollActive = !niriGestureMode && !singleFingerScroll && width > 0 && event.x >= (width - railHitWidthPx)
                if (edgeScrollActive) {
                    railThumbY = event.y
                    if (railThumbDrawnY < 0f) railThumbDrawnY = event.y
                    lastDetentY = event.y
                }

                if (pendingTapPending) {
                    tapHandler.removeCallbacks(pendingTapRunnable)
                    pendingTapPending = false
                    if (!niriGestureMode && !singleFingerScroll && !edgeScrollActive) {
                        isDragLock = true
                        sink.mouseButton(MouseBtn.LEFT, true)
                        tick()
                        emitState(1, true, "DRAG LOCK", null)
                    } else {
                        sink.mouseButton(MouseBtn.LEFT, true)
                        sink.mouseButton(MouseBtn.LEFT, false)
                        onPointerClick?.invoke()
                        isDragLock = false
                        emitState(1, false, null, null)
                    }
                } else {
                    isDragLock = false
                    emitState(1, false, null, null)
                }

                prevX[0] = event.x
                prevY[0] = event.y
                lastAnimMs = SystemClock.uptimeMillis()
                invalidate()
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                NativeCore.notifyUserActivity()
                maxPointers = maxOf(maxPointers, event.pointerCount)
                edgeScrollActive = false
                if (isDragLock &&
                    maxDisp < 8f * density &&
                    (System.currentTimeMillis() - startMs) < 90L
                ) {
                    sink.mouseButton(MouseBtn.LEFT, false)
                    isDragLock = false
                }
                gyroScrollEngaged = false
                twoFingerScrollEngaged = false
                if (twoFingerPinchEngaged) {
                    twoFingerPinchEngaged = false
                    routePinch(0, PinchPhase.END)
                }
                gyroScrollAccumY = 0f
                scrollRemY = 0f
                zoomRemHi = 0f
                val idx = event.actionIndex
                val pid = event.getPointerId(idx)
                if (pid in 0..9) {
                    val px = event.getX(idx)
                    val py = event.getY(idx)
                    downX[pid] = px
                    downY[pid] = py
                    pointerActive[pid] = true
                    pointerX[pid] = px
                    pointerY[pid] = py
                    pointerAlpha[pid] = 1f
                    pointerFadeStartMs[pid] = 0L
                }
                if (event.pointerCount == 2) {
                    twoFingerDownMs = System.currentTimeMillis()
                    twoFingerPid0 = event.getPointerId(0)
                    twoFingerPid1 = event.getPointerId(1)
                    twoFingerStartX0 = event.getX(0)
                    twoFingerStartY0 = event.getY(0)
                    twoFingerStartX1 = event.getX(1)
                    twoFingerStartY1 = event.getY(1)
                    twoFingerStartSpan = hypot(twoFingerStartX1 - twoFingerStartX0, twoFingerStartY1 - twoFingerStartY0)
                    prevSpan = twoFingerStartSpan
                }
                snapshotPointers(event)
                emitState(event.pointerCount, isDragLock, null, null)
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val count = event.pointerCount
                var anyVisualMoved = false
                for (i in 0 until count) {
                    val pid = event.getPointerId(i)
                    if (pid in 0..9) {
                        val nx = event.getX(i)
                        val ny = event.getY(i)
                        if (!pointerActive[pid] || abs(nx - pointerX[pid]) >= 0.75f || abs(ny - pointerY[pid]) >= 0.75f) {
                            anyVisualMoved = true
                        }
                        pointerActive[pid] = true
                        pointerX[pid] = nx
                        pointerY[pid] = ny
                        pointerAlpha[pid] = 1f
                        pointerFadeStartMs[pid] = 0L
                        maxDisp = maxOf(maxDisp, hypot(nx - downX[pid], ny - downY[pid]))
                    }
                }

                val use1FScroll = singleFingerScroll || edgeScrollActive
                if (use1FScroll && count == 1 && maxPointers == 1) {
                    val isEdge = edgeScrollActive && !singleFingerScroll
                    railThumbY = event.getY(0)
                    val hist = event.historySize
                    for (h in 0 until hist) {
                        emitSingleFingerScrollSample(event.getHistoricalX(0, h), event.getHistoricalY(0, h), isEdge)
                    }
                    emitSingleFingerScrollSample(event.getX(0), event.getY(0), isEdge)
                } else if (niriGestureMode && count == 1 && maxPointers == 1) {
                    val dx = event.getX(0) - prevX[0]
                    val dy = event.getY(0) - prevY[0]
                    prevX[0] = event.getX(0)
                    prevY[0] = event.getY(0)
                    totalTravel += hypot(dx, dy)
                    swipeDx += dx
                    swipeDy += dy
                    if (!swipeFired && hypot(swipeDx, swipeDy) > 65f) {
                        fireNiriSwipe(swipeDx, swipeDy, 1)
                    }
                } else if (count == 1 && maxPointers == 1) {
                    val hist = event.historySize
                    for (h in 0 until hist) {
                        emitMoveSample(event.getHistoricalX(0, h), event.getHistoricalY(0, h))
                    }
                    emitMoveSample(event.getX(0), event.getY(0))
                } else if (count == 2 && maxPointers == 2) {
                    val i0 = event.findPointerIndex(twoFingerPid0).let { if (it in 0..1) it else 0 }
                    val i1 = event.findPointerIndex(twoFingerPid1).let { if (it in 0..1 && it != i0) it else 1 - i0 }
                    val x0 = event.getX(i0)
                    val y0 = event.getY(i0)
                    val x1 = event.getX(i1)
                    val y1 = event.getY(i1)
                    val d0x = x0 - twoFingerStartX0
                    val d0y = y0 - twoFingerStartY0
                    val d1x = x1 - twoFingerStartX1
                    val d1y = y1 - twoFingerStartY1
                    val disp0 = hypot(d0x, d0y)
                    val disp1 = hypot(d1x, d1y)
                    val curSpan = hypot(x1 - x0, y1 - y0)
                    val spanDelta = abs(curSpan - twoFingerStartSpan)
                    val centerDisp = hypot((d0x + d1x) * 0.5f, (d0y + d1y) * 0.5f)
                    val dot = d0x * d1x + d0y * d1y
                    val minOpp = 2.5f * density
                    val opposing = dot < -(minOpp * minOpp) && disp0 >= minOpp && disp1 >= minOpp
                    val elapsed2F = System.currentTimeMillis() - twoFingerDownMs

                    if (twoFingerPinchEngaged) {
                        val hist = event.historySize
                        for (h in 0 until hist) {
                            emitPinchSample(
                                event.getHistoricalX(i0, h),
                                event.getHistoricalY(i0, h),
                                event.getHistoricalX(i1, h),
                                event.getHistoricalY(i1, h),
                                density,
                            )
                        }
                        emitPinchSample(x0, y0, x1, y1, density)
                    } else if (twoFingerScrollEngaged) {
                        // Rescue early scroll misdetection if fingers clearly diverge/converge within 180ms
                        if (elapsed2F < 180L &&
                            ((opposing && spanDelta >= 12f * density) ||
                                (spanDelta >= 15f * density && spanDelta > centerDisp * 1.05f))
                        ) {
                            twoFingerScrollEngaged = false
                            twoFingerPinchEngaged = true
                            twoFingerPinchUsed = true
                            prevSpan = curSpan
                            zoomRemHi = 0f
                            routePinch(0, PinchPhase.START)
                            tick()
                            emitPinchSample(x0, y0, x1, y1, density)
                        } else {
                            val hist = event.historySize
                            for (h in 0 until hist) {
                                emitScrollSample(
                                    event.getHistoricalX(0, h),
                                    event.getHistoricalY(0, h),
                                    event.getHistoricalX(1, h),
                                    event.getHistoricalY(1, h),
                                )
                            }
                            emitScrollSample(event.getX(0), event.getY(0), event.getX(1), event.getY(1))
                        }
                    } else if (elapsed2F >= 35L) {
                        val isPinch = (opposing && spanDelta >= 6.5f * density) ||
                            (spanDelta >= 8.5f * density && spanDelta >= centerDisp * 1.05f)
                        val isScroll = !opposing &&
                            centerDisp >= 10f * density &&
                            spanDelta < centerDisp * 0.55f

                        if (isPinch) {
                            twoFingerPinchEngaged = true
                            twoFingerPinchUsed = true
                            prevSpan = twoFingerStartSpan
                            zoomRemHi = 0f
                            routePinch(0, PinchPhase.START)
                            tick()
                            val hist = event.historySize
                            for (h in 0 until hist) {
                                emitPinchSample(
                                    event.getHistoricalX(i0, h),
                                    event.getHistoricalY(i0, h),
                                    event.getHistoricalX(i1, h),
                                    event.getHistoricalY(i1, h),
                                    density,
                                )
                            }
                            emitPinchSample(x0, y0, x1, y1, density)
                        } else if (isScroll) {
                            twoFingerScrollEngaged = true
                            val hist = event.historySize
                            for (h in 0 until hist) {
                                emitScrollSample(
                                    event.getHistoricalX(0, h),
                                    event.getHistoricalY(0, h),
                                    event.getHistoricalX(1, h),
                                    event.getHistoricalY(1, h),
                                )
                            }
                            emitScrollSample(event.getX(0), event.getY(0), event.getX(1), event.getY(1))
                        } else {
                            snapshotPointers(event)
                        }
                    } else {
                        snapshotPointers(event)
                    }
                } else if (count >= 3) {
                    var sumDx = 0f
                    var sumDy = 0f
                    val n = minOf(count, 4)
                    for (i in 0 until n) {
                        val x = event.getX(i)
                        val y = event.getY(i)
                        sumDx += x - prevX[i]
                        sumDy += y - prevY[i]
                        prevX[i] = x
                        prevY[i] = y
                    }
                    val avgDx = sumDx / n
                    val avgDy = sumDy / n
                    totalTravel += hypot(avgDx, avgDy)
                    swipeDx += avgDx
                    swipeDy += avgDy
                    if (!swipeFired && hypot(swipeDx, swipeDy) > 75f) {
                        fireNiriSwipe(swipeDx, swipeDy, count)
                    }
                }
                if (anyVisualMoved) {
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val upIdx = event.actionIndex
                val upPid = event.getPointerId(upIdx)
                if (upPid in 0..9 && pointerActive[upPid]) {
                    pointerActive[upPid] = false
                    pointerFadeX[upPid] = event.getX(upIdx)
                    pointerFadeY[upPid] = event.getY(upIdx)
                    pointerFadeStartMs[upPid] = SystemClock.uptimeMillis()
                }
                gyroScrollEngaged = false
                if (twoFingerPinchEngaged) {
                    twoFingerPinchEngaged = false
                    routePinch(0, PinchPhase.END)
                }
                gyroScrollAccumY = 0f
                scrollRemY = 0f
                zoomRemHi = 0f
                snapshotPointers(event, skipIndex = upIdx)
                emitState((event.pointerCount - 1).coerceAtLeast(0), isDragLock, null, null)
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val fadeNow = SystemClock.uptimeMillis()
                for (p in 0..9) {
                    if (pointerActive[p]) {
                        pointerActive[p] = false
                        pointerFadeX[p] = pointerX[p]
                        pointerFadeY[p] = pointerY[p]
                        pointerFadeStartMs[p] = fadeNow
                    }
                }
                val wasEdgeScroll = edgeScrollActive && gyroScrollEngaged
                val wasGyroScroll = !edgeScrollActive && gyroScrollEngaged
                val wasTwoFingerScroll = twoFingerScrollEngaged
                val wasTwoFingerPinch = twoFingerPinchUsed || twoFingerPinchEngaged
                edgeScrollActive = false
                if (twoFingerPinchEngaged) {
                    twoFingerPinchEngaged = false
                    routePinch(0, PinchPhase.END)
                }
                twoFingerPinchUsed = false
                gyroScrollEngaged = false
                twoFingerScrollEngaged = false
                gyroScrollAccumY = 0f
                scrollRemY = 0f
                zoomRemHi = 0f
                val now = System.currentTimeMillis()
                val elapsed = now - startMs
                val tapSlop = if (maxPointers >= 2) 18f * density else 8f * density
                val tapTimeout = if (maxPointers >= 2) 320L else 240L
                if (isDragLock) {
                    isDragLock = false
                    lastDragReleaseMs = now
                    if (event.actionMasked == MotionEvent.ACTION_UP &&
                        maxDisp < tapSlop &&
                        elapsed < 200L
                    ) {
                        // Fast double-tap without dragging -> complete Click #1 and emit Click #2
                        sink.mouseButton(MouseBtn.LEFT, false)
                        sink.mouseButton(MouseBtn.LEFT, true)
                        sink.mouseButton(MouseBtn.LEFT, false)
                        tick()
                        onPointerClick?.invoke()
                        emitState(0, false, "2X TAP → DBLCLICK", 0)
                    } else {
                        sink.mouseButton(MouseBtn.LEFT, false)
                        onPointerClick?.invoke()
                        emitState(0, false, "DRAG RELEASE", 0)
                    }
                } else if (event.actionMasked == MotionEvent.ACTION_UP &&
                    !swipeFired &&
                    !wasEdgeScroll &&
                    !wasGyroScroll &&
                    !wasTwoFingerScroll &&
                    !wasTwoFingerPinch &&
                    maxDisp < tapSlop &&
                    elapsed < tapTimeout &&
                    (now - lastDragReleaseMs > 220L)
                ) {
                    when (maxPointers) {
                        1 -> {
                            if (niriGestureMode && !singleFingerScroll) {
                                sink.niriAction(NiriActions.TOGGLE_OVERVIEW, 0, "")
                                tick()
                                emitState(0, false, "TAP → OVERVIEW", 0)
                            } else if (singleFingerScroll) {
                                sink.mouseButton(MouseBtn.LEFT, true)
                                sink.mouseButton(MouseBtn.LEFT, false)
                                tick()
                                onPointerClick?.invoke()
                                emitState(0, false, "TAP → LMB", 0)
                            } else {
                                pendingTapPending = true
                                tapHandler.postDelayed(pendingTapRunnable, 190L)
                            }
                        }
                        2 -> {
                            sink.mouseButton(MouseBtn.RIGHT, true)
                            sink.mouseButton(MouseBtn.RIGHT, false)
                            tick()
                            onPointerClick?.invoke()
                            emitState(0, false, "2F TAP → RMB", 0)
                        }
                        else -> {
                            sink.mouseButton(MouseBtn.MIDDLE, true)
                            sink.mouseButton(MouseBtn.MIDDLE, false)
                            tick()
                            emitState(0, false, "TAP → MMB", 0)
                        }
                    }
                } else {
                    emitState(0, false, null, 0)
                }
                lastAnimMs = fadeNow
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val density = resources.displayMetrics.density
        val now = SystemClock.uptimeMillis()
        val dtMs = if (lastAnimMs == 0L) 16f else (now - lastAnimMs).coerceIn(1L, 64L).toFloat()
        lastAnimMs = now
        var needsNextFrame = false

        // Update pointer fade alphas
        for (p in 0..9) {
            if (pointerActive[p]) {
                pointerAlpha[p] = 1f
            } else if (pointerFadeStartMs[p] > 0L) {
                val elapsed = (now - pointerFadeStartMs[p]).coerceAtLeast(0L)
                val a = (1f - elapsed / 150f).coerceIn(0f, 1f)
                pointerAlpha[p] = a
                if (a <= 0f) {
                    pointerFadeStartMs[p] = 0L
                } else {
                    needsNextFrame = true
                }
            } else {
                pointerAlpha[p] = 0f
            }
        }

        // Update smooth rail & drag animations
        val targetRailGlow = if (edgeScrollActive || singleFingerScroll) 1f else 0f
        if (abs(railGlow - targetRailGlow) > 0.01f) {
            val step = dtMs / 140f
            railGlow = if (railGlow < targetRailGlow) minOf(1f, railGlow + step) else maxOf(0f, railGlow - step)
            needsNextFrame = true
        } else {
            railGlow = targetRailGlow
        }

        val thumbActive = edgeScrollActive || (singleFingerScroll && gyroScrollEngaged)
        val targetThumbAlpha = if (thumbActive) 1f else 0f
        if (abs(railThumbAlpha - targetThumbAlpha) > 0.01f) {
            val step = dtMs / 160f
            railThumbAlpha = if (railThumbAlpha < targetThumbAlpha) minOf(1f, railThumbAlpha + step) else maxOf(0f, railThumbAlpha - step)
            needsNextFrame = true
        } else {
            railThumbAlpha = targetThumbAlpha
        }

        if (thumbActive && railThumbY >= 0f) {
            if (railThumbDrawnY < 0f) railThumbDrawnY = railThumbY
            val diff = railThumbY - railThumbDrawnY
            if (abs(diff) > 0.5f) {
                railThumbDrawnY += diff * (dtMs / 24f).coerceIn(0.35f, 1f)
                needsNextFrame = true
            } else {
                railThumbDrawnY = railThumbY
            }
        }

        val targetDragGlow = if (isDragLock) 1f else 0f
        if (abs(dragGlow - targetDragGlow) > 0.01f) {
            val step = dtMs / 140f
            dragGlow = if (dragGlow < targetDragGlow) minOf(1f, dragGlow + step) else maxOf(0f, dragGlow - step)
            needsNextFrame = true
        } else {
            dragGlow = targetDragGlow
        }

        if (animateWaves) {
            waveTimeSec = (waveTimeSec + dtMs * 0.001f) % 628.3185f
        }

        // 1 & 2. Ocean-wave idle dot grid + true magnetic inward pull toward all active/fading fingers
        val magRadius = 112f * density
        val magRadiusSq = magRadius * magRadius
        val maxPull = 11.5f * density
        val centerTaperDist = 20f * density
        val t = waveTimeSec
        val invDensity = 1f / density.coerceAtLeast(1f)

        for (i in 0 until gridCount) {
            val gx = gridX[i]
            val gy = gridY[i]
            val nx = gx * invDensity
            val ny = gy * invDensity

            val warp = sin(nx * 0.011f + t * 0.37f) * 0.65f + cos(ny * 0.013f - t * 0.29f) * 0.55f
            val p1 = nx * 0.024f + ny * 0.015f - t * 1.25f + warp
            val p2 = -nx * 0.017f + ny * 0.026f - t * 0.91f - warp * 0.6f
            val p3 = nx * 0.031f - ny * 0.019f + t * 1.53f
            val wh = sin(p1) * 0.52f + sin(p2) * 0.33f + cos(p3) * 0.15f
            val wx = cos(p1) * 0.52f - cos(p2) * 0.33f
            val crest = ((wh + 1f) * 0.5f).coerceIn(0f, 1f)
            val crestSq = crest * crest

            val waveDx = wx * 2.4f * density
            val waveDy = wh * 3.0f * density
            val baseR = (1.05f + 0.85f * crestSq) * density
            val baseAlpha = 38f + 92f * crestSq

            var pullDx = 0f
            var pullDy = 0f
            var magGlow = 0f
            for (p in 0..9) {
                val alpha = pointerAlpha[p]
                if (alpha <= 0.01f) continue
                val px = if (pointerActive[p]) pointerX[p] else pointerFadeX[p]
                val py = if (pointerActive[p]) pointerY[p] else pointerFadeY[p]
                val dx = px - gx
                val dy = py - gy
                val d2 = dx * dx + dy * dy
                if (d2 < magRadiusSq && d2 > 0.25f) {
                    val dist = sqrt(d2)
                    val u = 1f - dist / magRadius
                    val uSq = u * u
                    val centerTaper = (dist / centerTaperDist).coerceAtMost(1f)
                    val pullMag = maxPull * uSq * centerTaper * alpha
                    pullDx += (dx / dist) * pullMag
                    pullDy += (dy / dist) * pullMag
                    val g = uSq * alpha
                    if (g > magGlow) magGlow = g
                }
            }

            val pullLen = hypot(pullDx, pullDy)
            if (pullLen > maxPull && pullLen > 0.001f) {
                val s = maxPull / pullLen
                pullDx *= s
                pullDy *= s
            }

            val waveDamp = 1f - magGlow * 0.7f
            val drawX = gx + waveDx * waveDamp + pullDx
            val drawY = gy + waveDy * waveDamp + pullDy
            val finalR = baseR + 1.15f * density * magGlow
            val finalAlpha = (baseAlpha + (225f - baseAlpha) * magGlow).toInt()
            val amberMix = (crestSq * 0.28f + magGlow * (1f - crestSq * 0.28f)).coerceIn(0f, 1f)
            dotPaint.color = lerpRgbWithAlpha(mutedRgb, amberRgb, amberMix, finalAlpha)
            canvas.drawCircle(drawX, drawY, finalR, dotPaint)
        }

        // 3. Dynamic right-edge magnetic scroll rail
        if (!niriGestureMode) {
            val railX = w - 13f * density
            val railTop = 38f * density
            val railBottom = (h - 20f * density).coerceAtLeast(railTop + 20f)
            val trackAlpha = (55 + (railGlow * 115f)).toInt()
            railTrackPaint.strokeWidth = (1.5f + 0.8f * railGlow) * density
            railTrackPaint.color = argb(if (railGlow > 0.15f) amberRgb else borderRgb, trackAlpha)
            canvas.drawLine(railX, railTop, railX, railBottom, railTrackPaint)

            val tickStep = 14f * density
            val thumbY = railThumbDrawnY.coerceIn(railTop, railBottom)
            val magRadius = 44f * density
            var ty = railTop
            while (ty <= railBottom) {
                val dist = abs(ty - thumbY)
                val mag = if ((railThumbAlpha > 0.02f || railGlow > 0.02f) && dist < magRadius) {
                    val u = 1f - dist / magRadius
                    u * u * maxOf(railThumbAlpha, railGlow * 0.65f)
                } else {
                    0f
                }
                val halfW = (2.2f + 3.6f * mag) * density
                railTickPaint.strokeWidth = (1.1f + 0.7f * mag) * density
                railTickPaint.color = if (mag > 0.05f) {
                    argb(amberRgb, (70 + mag * 185f).toInt())
                } else {
                    argb(mutedRgb, (55 + railGlow * 55f).toInt())
                }
                canvas.drawLine(railX - halfW, ty, railX + halfW, ty, railTickPaint)
                ty += tickStep
            }

            if (railThumbAlpha > 0.02f) {
                val halfH = 17f * density
                railThumbHaloPaint.color = argb(amberRgb, (railThumbAlpha * 56f).toInt())
                canvas.drawRoundRect(
                    railX - 9f * density,
                    (thumbY - halfH - 4f * density).coerceAtLeast(railTop),
                    railX + 9f * density,
                    (thumbY + halfH + 4f * density).coerceAtMost(railBottom),
                    9f * density,
                    9f * density,
                    railThumbHaloPaint,
                )
                railThumbPaint.color = argb(amberGlowRgb, (railThumbAlpha * 240f).toInt())
                canvas.drawRoundRect(
                    railX - 2.4f * density,
                    (thumbY - halfH).coerceAtLeast(railTop),
                    railX + 2.4f * density,
                    (thumbY + halfH).coerceAtMost(railBottom),
                    2.4f * density,
                    2.4f * density,
                    railThumbPaint,
                )
            }
        }

        // 4. 2-finger span line & pinch midpoint ring
        var activeCount = 0
        var p0 = -1
        var p1 = -1
        for (p in 0..9) {
            if (pointerActive[p]) {
                if (activeCount == 0) p0 = p
                else if (activeCount == 1) p1 = p
                activeCount++
            }
        }
        if (activeCount == 2 && p0 >= 0 && p1 >= 0) {
            val x0 = pointerX[p0]
            val y0 = pointerY[p0]
            val x1 = pointerX[p1]
            val y1 = pointerY[p1]
            val engaged = twoFingerPinchEngaged || twoFingerScrollEngaged
            spanLinePaint.strokeWidth = (if (engaged) 1.8f else 1.2f) * density
            spanLinePaint.color = argb(amberRgb, if (engaged) 155 else 75)
            canvas.drawLine(x0, y0, x1, y1, spanLinePaint)
            if (twoFingerPinchEngaged) {
                val mx = (x0 + x1) * 0.5f
                val my = (y0 + y1) * 0.5f
                reticleRingPaint.strokeWidth = 1.6f * density
                reticleRingPaint.color = argb(amberGlowRgb, 190)
                canvas.drawCircle(mx, my, 7f * density, reticleRingPaint)
            }
        }

        // 5. Multi-finger reticles (all active + smoothly fading pointers)
        for (p in 0..9) {
            val alpha = pointerAlpha[p]
            if (alpha <= 0.02f) continue
            val px = if (pointerActive[p]) pointerX[p] else pointerFadeX[p]
            val py = if (pointerActive[p]) pointerY[p] else pointerFadeY[p]
            haloPaint.color = argb(amberRgb, (alpha * 52f).toInt())
            canvas.drawCircle(px, py, (26f + 6f * alpha) * density, haloPaint)

            reticleRingPaint.strokeWidth = 1.4f * density
            reticleRingPaint.color = argb(amberRgb, (alpha * 145f).toInt())
            canvas.drawCircle(px, py, (13f + 5f * (1f - alpha)) * density, reticleRingPaint)

            reticlePaint.color = argb(amberRgb, (alpha * 255f).toInt())
            canvas.drawCircle(px, py, (1.5f + 3.8f * alpha) * density, reticlePaint)
        }

        // 6. Drag-lock inner border glow
        if (dragGlow > 0.02f) {
            val inset = 2f * density
            dragBorderPaint.strokeWidth = 2f * density
            dragBorderPaint.color = argb(amberRgb, (dragGlow * 160f).toInt())
            canvas.drawRoundRect(
                inset,
                inset,
                w - inset,
                h - inset,
                16f * density,
                16f * density,
                dragBorderPaint,
            )
        }

        removeCallbacks(waveInvalidateRunnable)
        if (needsNextFrame) {
            postInvalidateOnAnimation()
        } else if (animateWaves) {
            postDelayed(waveInvalidateRunnable, 33L)
        }
    }
}

@Composable
private fun HoldMouseButton(
    label: String,
    button: Int,
    haptics: Boolean,
    modifier: Modifier = Modifier,
    onPress: (() -> Unit)? = null,
    sink: PointerSink = LocalSink,
) {
    val view = LocalView.current
    var pressed by remember { mutableStateOf(false) }
    val currentOnPress by rememberUpdatedState(onPress)
    val currentSink by rememberUpdatedState(sink)

    Box(
        modifier = modifier
            .height(50.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (pressed) CeVColors.AmberSubtle else CeVColors.SurfaceCard)
            .border(
                1.dp,
                if (pressed) CeVColors.Amber else CeVColors.Border,
                RoundedCornerShape(12.dp),
            )
            .pointerInput(button) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    pressed = true
                    if (haptics) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    currentOnPress?.invoke()
                    currentSink.mouseButton(button, true)
                    while (true) {
                        val ev = awaitPointerEvent()
                        if (ev.changes.none { it.pressed }) break
                    }
                    pressed = false
                    currentSink.mouseButton(button, false)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (pressed) CeVColors.Amber else CeVColors.TextPrimary,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            fontSize = 12.sp,
        )
    }
}
