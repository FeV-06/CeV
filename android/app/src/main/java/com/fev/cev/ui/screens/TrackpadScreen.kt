package com.fev.cev.ui.screens

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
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
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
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
import com.fev.cev.ui.theme.CeVColors
import com.fev.cev.ui.theme.CeVIcons
import com.fev.cev.ui.theme.CeVPalette
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

@Stable
private class TrackpadHudState {
    var activeFingers by mutableIntStateOf(0)
    var dragLocked by mutableStateOf(false)
    var lastGestureLabel by mutableStateOf("MOVE · TAP · 2F SCROLL · PINCH")
    var liveHz by mutableIntStateOf(0)
}

@Composable
fun TrackpadScreen(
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
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val palette = CeVColors.palette
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    val hudState = remember { TrackpadHudState() }
    var scrollLocked by remember { mutableStateOf(false) }
    var showTuning by remember { mutableStateOf(false) }
    var niriGestureMode by remember { mutableStateOf(false) }

    var gyroLocked by remember { mutableStateOf(false) }
    val gyroActive = gyroLocked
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

    // Center cursor on focused Niri monitor whenever GYRO activates
    LaunchedEffect(gyroActive) {
        if (gyroActive) {
            NativeCore.centerCursor()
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

                    val gain = settings.gyroSensitivity * 950f * dt * 16f
                    val dxQ4 = (vx * gain).roundToInt()
                    val dyQ4 = (vy * gain).roundToInt()
                    if (dxQ4 != 0 || dyQ4 != 0) {
                        NativeCore.sendMouseDelta(dxQ4, dyQ4)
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
                    .padding(horizontal = 8.dp)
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
                SliderRow(
                    label = "GYRO AIR-MOUSE",
                    valueText = "${"%.2f".format(settings.gyroSensitivity)}x",
                    value = settings.gyroSensitivity,
                    range = 0.4f..3.5f,
                    onChange = { onUpdateSettings(settings.copy(gyroSensitivity = it)) },
                )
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
    fun TrackpadSurface(surfaceModifier: Modifier) {
        Box(
            modifier = surfaceModifier
                .clip(RoundedCornerShape(18.dp))
                .background(CeVColors.SurfaceRecessed)
                .border(
                    width = 1.dp,
                    color = if (hudState.dragLocked || gyroActive || scrollLocked || niriGestureMode) CeVColors.Amber else CeVColors.Border,
                    shape = RoundedCornerShape(18.dp),
                ),
        ) {
            AndroidView(
                factory = { ctx ->
                    TrackpadTouchView(ctx).apply {
                        this.settings = settings
                        this.niriGestureMode = niriGestureMode
                        this.singleFingerScroll = singleFingerScroll
                        this.updatePalette(palette)
                        this.onPointerClick = { currentOnDesktopPointerClick() }
                        onStateUpdate = { fingers, drag, label, hz ->
                            hudState.activeFingers = fingers
                            hudState.dragLocked = drag
                            if (label != null) hudState.lastGestureLabel = label
                            if (hz != null) hudState.liveHz = hz
                        }
                    }
                },
                update = { tv ->
                    tv.settings = settings
                    tv.niriGestureMode = niriGestureMode
                    tv.singleFingerScroll = singleFingerScroll
                    tv.onPointerClick = { currentOnDesktopPointerClick() }
                    tv.updatePalette(palette)
                },
                modifier = Modifier.fillMaxSize(),
            )

            TrackpadGestureLabel(
                hudState = hudState,
                gyroActive = gyroActive,
                scrollLocked = scrollLocked,
                niriGestureMode = niriGestureMode,
                compositorLabel = compositorLabel,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(12.dp),
            )

            Row(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(10.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TrackpadHzBadge(hudState = hudState)

                // Compositor 1F swipe mode toggle (Niri / Hyprland)
                Box(
                    modifier = Modifier
                        .height(28.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(if (niriGestureMode) CeVColors.Amber else CeVColors.SurfaceCard)
                        .border(
                            1.dp,
                            if (niriGestureMode) CeVColors.AmberGlow else CeVColors.Border,
                            RoundedCornerShape(7.dp),
                        )
                        .clickable {
                            NativeCore.notifyUserActivity()
                            if (settings.hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            val next = !niriGestureMode
                            niriGestureMode = next
                            if (next) {
                                gyroLocked = false
                                scrollLocked = false
                            }
                        }
                        .padding(horizontal = 9.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = compositorLabel,
                        color = if (niriGestureMode) CeVColors.BgApp else CeVColors.TextPrimary,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp,
                    )
                }

                // Gyro lock toggle pill
                Row(
                    modifier = Modifier
                        .height(28.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(if (gyroLocked) CeVColors.Amber else CeVColors.SurfaceCard)
                        .border(
                            1.dp,
                            if (gyroLocked) CeVColors.AmberGlow else CeVColors.Border,
                            RoundedCornerShape(7.dp),
                        )
                        .clickable {
                            NativeCore.notifyUserActivity()
                            if (settings.hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            val next = !gyroLocked
                            gyroLocked = next
                            if (next) niriGestureMode = false
                        }
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = CeVIcons.ScreenRotation,
                        contentDescription = "Gyro Air-Mouse",
                        tint = if (gyroLocked) CeVColors.BgApp else CeVColors.TextSecondary,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = "GYRO",
                        color = if (gyroLocked) CeVColors.BgApp else CeVColors.TextPrimary,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp,
                    )
                }

                // Sensitivity drawer toggle pill
                Row(
                    modifier = Modifier
                        .height(28.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(if (showTuning) CeVColors.AmberSubtle else CeVColors.SurfaceCard)
                        .border(
                            1.dp,
                            if (showTuning) CeVColors.Amber else CeVColors.Border,
                            RoundedCornerShape(7.dp),
                        )
                        .clickable {
                            NativeCore.notifyUserActivity()
                            showTuning = !showTuning
                        }
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = CeVIcons.Tune,
                        contentDescription = "Sensitivity",
                        tint = if (showTuning) CeVColors.Amber else CeVColors.TextSecondary,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = "${"%.2f".format(settings.pointerSensitivity)}x",
                        color = if (showTuning) CeVColors.Amber else CeVColors.TextPrimary,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp,
                    )
                }
            }
        }
    }

    if (isLandscape) {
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
                )
            }
            TuningDrawer()
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TrackpadSurface(Modifier.weight(1f).fillMaxHeight())

                if (!imeVisible) {
                    Column(
                        modifier = Modifier.width(196.dp).fillMaxHeight(),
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
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            HoldMouseButton("LMB", MouseBtn.LEFT, settings.hapticsEnabled, Modifier.weight(1f).fillMaxHeight(), onPress = { currentOnDesktopPointerClick() })
                            HoldMouseButton("RMB", MouseBtn.RIGHT, settings.hapticsEnabled, Modifier.weight(1f).fillMaxHeight(), onPress = { currentOnDesktopPointerClick() })
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().height(48.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(2f)
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (scrollLocked) CeVColors.Amber else CeVColors.SurfaceCard)
                                    .border(1.dp, if (scrollLocked) CeVColors.AmberGlow else CeVColors.Border, RoundedCornerShape(12.dp))
                                    .clickable { toggleScrollLock() },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = if (scrollLocked) "1F SCR*" else "1F SCR",
                                    color = if (scrollLocked) CeVColors.BgApp else CeVColors.TextPrimary,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 11.sp,
                                )
                            }
                            HoldMouseButton("MMB", MouseBtn.MIDDLE, settings.hapticsEnabled, Modifier.weight(1f).fillMaxHeight())
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().height(48.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            HoldMouseButton("BACK", MouseBtn.SIDE, settings.hapticsEnabled, Modifier.weight(1f).fillMaxHeight())
                            HoldMouseButton("FWD", MouseBtn.EXTRA, settings.hapticsEnabled, Modifier.weight(1f).fillMaxHeight())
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
            )

            if (imeVisible) {
                SystemImeBridgeBar(
                    mods = mods,
                    onModsChange = onModsChange,
                    liveText = liveText,
                    onLiveTextChange = onLiveTextChange,
                    autoFocus = true,
                    isForeground = isForeground,
                )
            }

            TuningDrawer()

            TrackpadSurface(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
            )

            AnimatedVisibility(visible = niriGestureMode) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp),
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
                                .height(40.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(CeVColors.SurfaceCard)
                                .border(1.dp, CeVColors.AmberStroke, RoundedCornerShape(10.dp))
                                .clickable {
                                    if (settings.hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                    NativeCore.sendNiriAction(act, 0, "")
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
                        .padding(horizontal = 8.dp)
                        .padding(bottom = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HoldMouseButton("BACK", MouseBtn.SIDE, settings.hapticsEnabled, Modifier.weight(0.75f))
                    HoldMouseButton("LMB", MouseBtn.LEFT, settings.hapticsEnabled, Modifier.weight(1.25f), onPress = { currentOnDesktopPointerClick() })
                    Box(
                        modifier = Modifier
                            .weight(1.6f)
                            .height(48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (scrollLocked) CeVColors.Amber else CeVColors.SurfaceCard)
                            .border(
                                1.dp,
                                if (scrollLocked) CeVColors.AmberGlow else CeVColors.Border,
                                RoundedCornerShape(12.dp),
                            )
                            .clickable { toggleScrollLock() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (scrollLocked) "1F SCR*" else "1F SCR",
                            color = if (scrollLocked) CeVColors.BgApp else CeVColors.TextPrimary,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 11.sp,
                        )
                    }
                    HoldMouseButton("RMB", MouseBtn.RIGHT, settings.hapticsEnabled, Modifier.weight(1.15f), onPress = { currentOnDesktopPointerClick() })
                    HoldMouseButton("FWD", MouseBtn.EXTRA, settings.hapticsEnabled, Modifier.weight(0.75f))
                }
            }
        }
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
        fontFamily = FontFamily.Monospace,
        fontSize = 10.sp,
        modifier = modifier,
    )
}

@Composable
private fun TrackpadHzBadge(hudState: TrackpadHudState) {
    val hz = hudState.liveHz
    if (hz > 0) {
        Box(
            modifier = Modifier
                .height(28.dp)
                .clip(RoundedCornerShape(7.dp))
                .background(CeVColors.AmberSubtle)
                .border(1.dp, CeVColors.AmberStroke, RoundedCornerShape(7.dp))
                .padding(horizontal = 7.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "${hz}Hz",
                color = CeVColors.Amber,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 10.sp,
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
        colors = SliderDefaults.colors(
            thumbColor = CeVColors.Amber,
            activeTrackColor = CeVColors.Amber,
            inactiveTrackColor = CeVColors.Border,
        ),
        modifier = Modifier.height(26.dp),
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
    var settings: CeVSettings = CeVSettings()
    var niriGestureMode: Boolean = false
    var singleFingerScroll: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                gyroScrollEngaged = false
                gyroScrollAccumY = 0f
                scrollRemY = 0f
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
    private val reticlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private var touchX = -1f
    private var touchY = -1f
    private var lastDrawnTouchX = -1f
    private var lastDrawnTouchY = -1f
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
            NativeCore.sendMouseButton(MouseBtn.LEFT, true)
            NativeCore.sendMouseButton(MouseBtn.LEFT, false)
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
    private var dotGridBitmap: Bitmap? = null

    init {
        isClickable = true
        isFocusable = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            requestUnbufferedDispatch(InputDevice.SOURCE_ANY)
        }
    }

    private fun rebuildDotGrid(w: Int, h: Int) {
        dotGridBitmap?.recycle()
        dotGridBitmap = null
        if (w <= 0 || h <= 0) return
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val density = resources.displayMetrics.density
        val step = 36f * density
        val dotR = 1.4f * density
        var x = step
        while (x < w) {
            var y = step
            while (y < h) {
                c.drawCircle(x, y, dotR, dotPaint)
                y += step
            }
            x += step
        }
        dotGridBitmap = bmp
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildDotGrid(w, h)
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
        tapHandler.removeCallbacks(pendingTapRunnable)
        pendingTapPending = false
        if (twoFingerPinchEngaged) {
            twoFingerPinchEngaged = false
            NativeCore.sendPinchZoom(0, PinchPhase.END)
        }
        twoFingerPinchUsed = false
        dotGridBitmap?.recycle()
        dotGridBitmap = null
    }

    fun updatePalette(pal: CeVPalette) {
        val d = pal.textMuted.copy(alpha = 0.35f).toArgb()
        val h = pal.amber.copy(alpha = 0.20f).toArgb()
        val r = pal.amber.toArgb()
        if (dotPaint.color != d || haloPaint.color != h || reticlePaint.color != r) {
            val dotChanged = dotPaint.color != d
            dotPaint.color = d
            haloPaint.color = h
            reticlePaint.color = r
            if (dotChanged && width > 0 && height > 0) {
                rebuildDotGrid(width, height)
            }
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
            val scale = settings.pointerSensitivity * accel * 16f
            val dxQ4 = (dx * scale).roundToInt()
            val dyQ4 = (dy * scale).roundToInt()
            if (dxQ4 != 0 || dyQ4 != 0) {
                NativeCore.sendMouseDelta(dxQ4, dyQ4)
            }
        }
        recordSampleHz()
    }

    private fun emitSingleFingerScrollSample(x: Float, y: Float) {
        val dx = x - prevX[0]
        val dy = y - prevY[0]
        prevX[0] = x
        prevY[0] = y
        totalTravel += hypot(dx, dy)
        val sign = if (settings.naturalScroll) 1f else -1f
        val scrollScale = settings.scrollSensitivity * 4.2f * sign
        if (!gyroScrollEngaged) {
            gyroScrollAccumY += dy
            if (abs(gyroScrollAccumY) < 12f) {
                recordSampleHz()
                return
            }
            gyroScrollEngaged = true
            scrollRemY += gyroScrollAccumY * scrollScale
        } else {
            scrollRemY += dy * scrollScale
        }
        val dyHi = scrollRemY.roundToInt()
        if (dyHi != 0) {
            scrollRemY -= dyHi
            NativeCore.sendScroll(0, dyHi)
            emitState(1, isDragLock, "1F SCROLL", null)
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
            NativeCore.sendScroll(dxHi, dyHi)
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
            NativeCore.sendPinchZoom(deltaHi, PinchPhase.STEP)
            emitState(
                2,
                isDragLock,
                if (deltaHi > 0) "2F PINCH OUT · ZOOM +" else "2F PINCH IN · ZOOM -",
                null,
            )
        }
        recordSampleHz()
    }

    private fun fireNiriSwipe(dx: Float, dy: Float, fingers: Int) {
        swipeFired = true
        tick(strong = true)
        if (abs(dx) > abs(dy)) {
            if (dx > 0) {
                NativeCore.sendNiriAction(NiriActions.FOCUS_COLUMN_LEFT, 0, "")
                emitState(fingers, isDragLock, "→ COL LEFT", null)
            } else {
                NativeCore.sendNiriAction(NiriActions.FOCUS_COLUMN_RIGHT, 0, "")
                emitState(fingers, isDragLock, "← COL RIGHT", null)
            }
        } else {
            if (dy < 0) {
                NativeCore.sendNiriAction(NiriActions.FOCUS_WORKSPACE_UP, 0, "")
                emitState(fingers, isDragLock, "↑ WS UP", null)
            } else {
                NativeCore.sendNiriAction(NiriActions.FOCUS_WORKSPACE_DOWN, 0, "")
                emitState(fingers, isDragLock, "↓ WS DOWN", null)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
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

                val id0 = event.getPointerId(0)
                if (id0 in 0..9) {
                    downX[id0] = event.x
                    downY[id0] = event.y
                }

                if (pendingTapPending) {
                    tapHandler.removeCallbacks(pendingTapRunnable)
                    pendingTapPending = false
                    if (!niriGestureMode && !singleFingerScroll) {
                        isDragLock = true
                        NativeCore.sendMouseButton(MouseBtn.LEFT, true)
                        tick()
                        emitState(1, true, "DRAG LOCK", null)
                    } else {
                        NativeCore.sendMouseButton(MouseBtn.LEFT, true)
                        NativeCore.sendMouseButton(MouseBtn.LEFT, false)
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
                touchX = event.x
                touchY = event.y
                lastDrawnTouchX = touchX
                lastDrawnTouchY = touchY
                invalidate()
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                NativeCore.notifyUserActivity()
                maxPointers = maxOf(maxPointers, event.pointerCount)
                if (isDragLock &&
                    maxDisp < 8f * resources.displayMetrics.density &&
                    (System.currentTimeMillis() - startMs) < 90L
                ) {
                    NativeCore.sendMouseButton(MouseBtn.LEFT, false)
                    isDragLock = false
                }
                gyroScrollEngaged = false
                twoFingerScrollEngaged = false
                if (twoFingerPinchEngaged) {
                    twoFingerPinchEngaged = false
                    NativeCore.sendPinchZoom(0, PinchPhase.END)
                }
                gyroScrollAccumY = 0f
                scrollRemY = 0f
                zoomRemHi = 0f
                val idx = event.actionIndex
                val pid = event.getPointerId(idx)
                if (pid in 0..9) {
                    downX[pid] = event.getX(idx)
                    downY[pid] = event.getY(idx)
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
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val count = event.pointerCount
                touchX = event.getX(0)
                touchY = event.getY(0)
                for (i in 0 until count) {
                    val pid = event.getPointerId(i)
                    if (pid in 0..9) {
                        maxDisp = maxOf(maxDisp, hypot(event.getX(i) - downX[pid], event.getY(i) - downY[pid]))
                    }
                }

                if (singleFingerScroll && count == 1 && maxPointers == 1) {
                    val hist = event.historySize
                    for (h in 0 until hist) {
                        emitSingleFingerScrollSample(event.getHistoricalX(0, h), event.getHistoricalY(0, h))
                    }
                    emitSingleFingerScrollSample(event.getX(0), event.getY(0))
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
                    val density = resources.displayMetrics.density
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
                            NativeCore.sendPinchZoom(0, PinchPhase.START)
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
                            NativeCore.sendPinchZoom(0, PinchPhase.START)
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
                if (abs(touchX - lastDrawnTouchX) >= 1f || abs(touchY - lastDrawnTouchY) >= 1f) {
                    lastDrawnTouchX = touchX
                    lastDrawnTouchY = touchY
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                gyroScrollEngaged = false
                if (twoFingerPinchEngaged) {
                    twoFingerPinchEngaged = false
                    NativeCore.sendPinchZoom(0, PinchPhase.END)
                }
                gyroScrollAccumY = 0f
                scrollRemY = 0f
                zoomRemHi = 0f
                snapshotPointers(event, skipIndex = event.actionIndex)
                emitState((event.pointerCount - 1).coerceAtLeast(0), isDragLock, null, null)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touchX = -1f
                touchY = -1f
                lastDrawnTouchX = -1f
                lastDrawnTouchY = -1f
                val wasGyroScroll = gyroScrollEngaged
                val wasTwoFingerScroll = twoFingerScrollEngaged
                val wasTwoFingerPinch = twoFingerPinchUsed || twoFingerPinchEngaged
                if (twoFingerPinchEngaged) {
                    twoFingerPinchEngaged = false
                    NativeCore.sendPinchZoom(0, PinchPhase.END)
                }
                twoFingerPinchUsed = false
                gyroScrollEngaged = false
                twoFingerScrollEngaged = false
                gyroScrollAccumY = 0f
                scrollRemY = 0f
                zoomRemHi = 0f
                val now = System.currentTimeMillis()
                val elapsed = now - startMs
                val density = resources.displayMetrics.density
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
                        NativeCore.sendMouseButton(MouseBtn.LEFT, false)
                        NativeCore.sendMouseButton(MouseBtn.LEFT, true)
                        NativeCore.sendMouseButton(MouseBtn.LEFT, false)
                        tick()
                        onPointerClick?.invoke()
                        emitState(0, false, "2X TAP → DBLCLICK", 0)
                    } else {
                        NativeCore.sendMouseButton(MouseBtn.LEFT, false)
                        onPointerClick?.invoke()
                        emitState(0, false, "DRAG RELEASE", 0)
                    }
                } else if (event.actionMasked == MotionEvent.ACTION_UP &&
                    !swipeFired &&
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
                                NativeCore.sendNiriAction(NiriActions.TOGGLE_OVERVIEW, 0, "")
                                tick()
                                emitState(0, false, "TAP → OVERVIEW", 0)
                            } else if (singleFingerScroll) {
                                NativeCore.sendMouseButton(MouseBtn.LEFT, true)
                                NativeCore.sendMouseButton(MouseBtn.LEFT, false)
                                tick()
                                onPointerClick?.invoke()
                                emitState(0, false, "TAP → LMB", 0)
                            } else {
                                pendingTapPending = true
                                tapHandler.postDelayed(pendingTapRunnable, 190L)
                            }
                        }
                        2 -> {
                            NativeCore.sendMouseButton(MouseBtn.RIGHT, true)
                            NativeCore.sendMouseButton(MouseBtn.RIGHT, false)
                            tick()
                            onPointerClick?.invoke()
                            emitState(0, false, "2F TAP → RMB", 0)
                        }
                        else -> {
                            NativeCore.sendMouseButton(MouseBtn.MIDDLE, true)
                            NativeCore.sendMouseButton(MouseBtn.MIDDLE, false)
                            tick()
                            emitState(0, false, "TAP → MMB", 0)
                        }
                    }
                } else {
                    emitState(0, false, null, 0)
                }
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        dotGridBitmap?.let { canvas.drawBitmap(it, 0f, 0f, null) }
        if (touchX >= 0f && touchY >= 0f) {
            val density = resources.displayMetrics.density
            canvas.drawCircle(touchX, touchY, 34f * density, haloPaint)
            canvas.drawCircle(touchX, touchY, 5f * density, reticlePaint)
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
) {
    val view = LocalView.current
    var pressed by remember { mutableStateOf(false) }
    val currentOnPress by rememberUpdatedState(onPress)

    Box(
        modifier = modifier
            .height(48.dp)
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
                    NativeCore.sendMouseButton(button, true)
                    while (true) {
                        val ev = awaitPointerEvent()
                        if (ev.changes.none { it.pressed }) break
                    }
                    pressed = false
                    NativeCore.sendMouseButton(button, false)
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
