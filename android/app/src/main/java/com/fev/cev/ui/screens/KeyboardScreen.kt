package com.fev.cev.ui.screens

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fev.cev.data.LiveTextState
import com.fev.cev.data.ModLatch
import com.fev.cev.data.StickyMods
import com.fev.cev.nativecore.EvdevKeys
import com.fev.cev.nativecore.NativeCore
import com.fev.cev.ui.components.SystemImeBridgeBar
import com.fev.cev.ui.components.cycleModLatch
import com.fev.cev.ui.components.sendKeyWithMods
import com.fev.cev.ui.theme.CeVColors

private data class KeySpec(
    val label: String,
    val code: Int,
    val weight: Float = 1f,
    val shiftLabel: String? = null,
)

@Composable
fun KeyboardScreen(
    mods: StickyMods,
    onModsChange: (StickyMods) -> Unit,
    liveText: LiveTextState,
    onLiveTextChange: (LiveTextState) -> Unit,
    haptics: Boolean,
    isForeground: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    var showMediaRow by remember { mutableStateOf(false) }
    var showIme by remember { mutableStateOf(false) }

    fun tick() {
        if (haptics) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    val fnKeys = remember {
        listOf(
            KeySpec("ESC", EvdevKeys.ESC),
            KeySpec("F1", EvdevKeys.F1),
            KeySpec("F2", EvdevKeys.F2),
            KeySpec("F3", EvdevKeys.F3),
            KeySpec("F4", EvdevKeys.F4),
            KeySpec("F5", EvdevKeys.F5),
            KeySpec("F6", EvdevKeys.F6),
            KeySpec("F7", EvdevKeys.F7),
            KeySpec("F8", EvdevKeys.F8),
            KeySpec("F9", EvdevKeys.F9),
            KeySpec("F10", EvdevKeys.F10),
            KeySpec("F11", EvdevKeys.F11),
            KeySpec("F12", EvdevKeys.F12),
            KeySpec("PRT", EvdevKeys.PRINT),
            KeySpec("INS", EvdevKeys.INSERT),
            KeySpec("DEL", EvdevKeys.DELETE),
            KeySpec("HOME", EvdevKeys.HOME),
            KeySpec("END", EvdevKeys.END),
            KeySpec("PGUP", EvdevKeys.PAGEUP),
            KeySpec("PGDN", EvdevKeys.PAGEDOWN),
        )
    }

    val mediaKeys = remember {
        listOf(
            KeySpec("ESC", EvdevKeys.ESC),
            KeySpec("MUTE", EvdevKeys.MUTE),
            KeySpec("VOL-", EvdevKeys.VOLUMEDOWN),
            KeySpec("VOL+", EvdevKeys.VOLUMEUP),
            KeySpec("PREV", EvdevKeys.PREVIOUSSONG),
            KeySpec("PLAY", EvdevKeys.PLAYPAUSE),
            KeySpec("NEXT", EvdevKeys.NEXTSONG),
            KeySpec("BRI-", EvdevKeys.BRIGHTNESSDOWN),
            KeySpec("BRI+", EvdevKeys.BRIGHTNESSUP),
            KeySpec("MIC", EvdevKeys.MICMUTE),
            KeySpec("DEL", EvdevKeys.DELETE),
        )
    }

    val row1 = remember {
        listOf(
            KeySpec("`", EvdevKeys.GRAVE, 0.9f, "~"),
            KeySpec("1", EvdevKeys.K1, 1f, "!"),
            KeySpec("2", EvdevKeys.K2, 1f, "@"),
            KeySpec("3", EvdevKeys.K3, 1f, "#"),
            KeySpec("4", EvdevKeys.K4, 1f, "$"),
            KeySpec("5", EvdevKeys.K5, 1f, "%"),
            KeySpec("6", EvdevKeys.K6, 1f, "^"),
            KeySpec("7", EvdevKeys.K7, 1f, "&"),
            KeySpec("8", EvdevKeys.K8, 1f, "*"),
            KeySpec("9", EvdevKeys.K9, 1f, "("),
            KeySpec("0", EvdevKeys.K0, 1f, ")"),
            KeySpec("-", EvdevKeys.MINUS, 0.9f, "_"),
            KeySpec("=", EvdevKeys.EQUAL, 0.9f, "+"),
            KeySpec("⌫", EvdevKeys.BACKSPACE, 1.4f),
        )
    }

    val row2 = remember {
        listOf(
            KeySpec("TAB", EvdevKeys.TAB, 1.3f),
            KeySpec("Q", EvdevKeys.Q),
            KeySpec("W", EvdevKeys.W),
            KeySpec("E", EvdevKeys.E),
            KeySpec("R", EvdevKeys.R),
            KeySpec("T", EvdevKeys.T),
            KeySpec("Y", EvdevKeys.Y),
            KeySpec("U", EvdevKeys.U),
            KeySpec("I", EvdevKeys.I),
            KeySpec("O", EvdevKeys.O),
            KeySpec("P", EvdevKeys.P),
            KeySpec("[", EvdevKeys.LEFTBRACE, 0.9f, "{"),
            KeySpec("]", EvdevKeys.RIGHTBRACE, 0.9f, "}"),
            KeySpec("\\", EvdevKeys.BACKSLASH, 1.0f, "|"),
        )
    }

    val row3 = remember {
        listOf(
            KeySpec("CAPS", EvdevKeys.CAPSLOCK, 1.4f),
            KeySpec("A", EvdevKeys.A),
            KeySpec("S", EvdevKeys.S),
            KeySpec("D", EvdevKeys.D),
            KeySpec("F", EvdevKeys.F),
            KeySpec("G", EvdevKeys.G),
            KeySpec("H", EvdevKeys.H),
            KeySpec("J", EvdevKeys.J),
            KeySpec("K", EvdevKeys.K),
            KeySpec("L", EvdevKeys.L),
            KeySpec(";", EvdevKeys.SEMICOLON, 0.95f, ":"),
            KeySpec("'", EvdevKeys.APOSTROPHE, 0.95f, "\""),
            KeySpec("RET", EvdevKeys.ENTER, 1.7f),
        )
    }

    val row4 = remember {
        listOf(
            KeySpec("Z", EvdevKeys.Z),
            KeySpec("X", EvdevKeys.X),
            KeySpec("C", EvdevKeys.C),
            KeySpec("V", EvdevKeys.V),
            KeySpec("B", EvdevKeys.B),
            KeySpec("N", EvdevKeys.N),
            KeySpec("M", EvdevKeys.M),
            KeySpec(",", EvdevKeys.COMMA, 0.95f, "<"),
            KeySpec(".", EvdevKeys.DOT, 0.95f, ">"),
            KeySpec("/", EvdevKeys.SLASH, 0.95f, "?"),
            KeySpec("↑", EvdevKeys.UP, 1.1f),
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .heightIn(min = 36.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (showIme) CeVColors.AmberSubtle else CeVColors.SurfaceCard)
                    .border(1.dp, if (showIme) CeVColors.Amber else CeVColors.Border, RoundedCornerShape(8.dp))
                    .clickable { tick(); showIme = !showIme }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (showIme) "HIDE IME" else "ANDROID IME",
                    color = if (showIme) CeVColors.Amber else CeVColors.TextPrimary,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp,
                )
            }

            Box(
                modifier = Modifier
                    .heightIn(min = 36.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (showMediaRow) CeVColors.AmberSubtle else CeVColors.SurfaceCard)
                    .border(1.dp, if (showMediaRow) CeVColors.Amber else CeVColors.Border, RoundedCornerShape(8.dp))
                    .clickable { tick(); showMediaRow = !showMediaRow }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (showMediaRow) "MEDIA" else "F1-F12 / NAV",
                    color = if (showMediaRow) CeVColors.Amber else CeVColors.TextSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp,
                )
            }

            Spacer(Modifier.weight(1f))

            Box(
                modifier = Modifier
                    .heightIn(min = 36.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(CeVColors.SurfaceElevated)
                    .border(1.dp, CeVColors.Border, RoundedCornerShape(8.dp))
                    .clickable {
                        NativeCore.notifyUserActivity()
                        tick()
                        onModsChange(StickyMods())
                        NativeCore.nativeReleaseAll()
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "REL ALL",
                    color = CeVColors.TextSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                )
            }
        }

        if (showIme) {
            SystemImeBridgeBar(
                mods = mods,
                onModsChange = onModsChange,
                liveText = liveText,
                onLiveTextChange = onLiveTextChange,
                autoFocus = true,
                isForeground = isForeground,
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val list = if (showMediaRow) mediaKeys else fnKeys
            for (k in list) {
                KeyCap(
                    label = k.label,
                    haptics = haptics,
                    modifier = Modifier.widthIn(min = 48.dp).height(38.dp),
                    onTap = { sendKeyWithMods(k.code, mods, onModsChange) },
                )
            }
        }

        val shifted = mods.shift != ModLatch.OFF

        KeyRow(row1, shifted, mods, onModsChange, liveText, onLiveTextChange, haptics, Modifier.weight(1f))
        KeyRow(row2, shifted, mods, onModsChange, liveText, onLiveTextChange, haptics, Modifier.weight(1f))
        KeyRow(row3, shifted, mods, onModsChange, liveText, onLiveTextChange, haptics, Modifier.weight(1f))

        Row(
            modifier = Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            ModKeyCap(
                label = "SHIFT",
                state = mods.shift,
                haptics = haptics,
                modifier = Modifier.weight(1.5f).fillMaxHeight(),
                onClick = { onModsChange(mods.copy(shift = cycleModLatch(mods.shift))) },
            )
            for (k in row4) {
                val lbl = if (shifted && k.shiftLabel != null) k.shiftLabel else k.label
                KeyCap(
                    label = lbl,
                    haptics = haptics,
                    modifier = Modifier.weight(k.weight).fillMaxHeight(),
                    onTap = {
                        val nextLive = applyKeyToLiveText(k.code, lbl, mods, liveText)
                        sendKeyWithMods(k.code, mods, onModsChange)
                        onLiveTextChange(nextLive)
                    },
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            ModKeyCap(
                label = "CTRL",
                state = mods.ctrl,
                haptics = haptics,
                modifier = Modifier.weight(1.2f).fillMaxHeight(),
                onClick = { onModsChange(mods.copy(ctrl = cycleModLatch(mods.ctrl))) },
            )
            ModKeyCap(
                label = "SUPER",
                state = mods.meta,
                haptics = haptics,
                modifier = Modifier.weight(1.2f).fillMaxHeight(),
                onClick = { onModsChange(mods.copy(meta = cycleModLatch(mods.meta))) },
            )
            ModKeyCap(
                label = "ALT",
                state = mods.alt,
                haptics = haptics,
                modifier = Modifier.weight(1.1f).fillMaxHeight(),
                onClick = { onModsChange(mods.copy(alt = cycleModLatch(mods.alt))) },
            )
            KeyCap(
                label = "SPACE",
                haptics = haptics,
                modifier = Modifier.weight(3.4f).fillMaxHeight(),
                onTap = {
                    val nextLive = applyKeyToLiveText(EvdevKeys.SPACE, " ", mods, liveText)
                    sendKeyWithMods(EvdevKeys.SPACE, mods, onModsChange)
                    onLiveTextChange(nextLive)
                },
            )
            KeyCap(
                label = "←",
                haptics = haptics,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                onTap = {
                    val nextLive = applyKeyToLiveText(EvdevKeys.LEFT, "←", mods, liveText)
                    sendKeyWithMods(EvdevKeys.LEFT, mods, onModsChange)
                    onLiveTextChange(nextLive)
                },
            )
            KeyCap(
                label = "↓",
                haptics = haptics,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                onTap = {
                    val nextLive = applyKeyToLiveText(EvdevKeys.DOWN, "↓", mods, liveText)
                    sendKeyWithMods(EvdevKeys.DOWN, mods, onModsChange)
                    onLiveTextChange(nextLive)
                },
            )
            KeyCap(
                label = "→",
                haptics = haptics,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                onTap = {
                    val nextLive = applyKeyToLiveText(EvdevKeys.RIGHT, "→", mods, liveText)
                    sendKeyWithMods(EvdevKeys.RIGHT, mods, onModsChange)
                    onLiveTextChange(nextLive)
                },
            )
        }
    }
}

private fun applyKeyToLiveText(
    code: Int,
    label: String,
    mods: StickyMods,
    liveText: LiveTextState,
): LiveTextState {
    val nonShift = mods.ctrl != ModLatch.OFF || mods.alt != ModLatch.OFF || mods.meta != ModLatch.OFF
    if (nonShift) return liveText.markDesynced()
    return when (code) {
        EvdevKeys.ENTER -> liveText.insertAtCursor("\n")
        EvdevKeys.BACKSPACE -> liveText.backspaceAtCursor()
        EvdevKeys.SPACE -> liveText.insertAtCursor(" ")
        EvdevKeys.LEFT -> liveText.moveCursorLeft()
        EvdevKeys.RIGHT -> liveText.moveCursorRight()
        EvdevKeys.UP, EvdevKeys.DOWN -> liveText.markDesynced()
        else -> if (label.length == 1) {
            val ch = if (mods.shift != ModLatch.OFF) label else label.lowercase()
            liveText.insertAtCursor(ch)
        } else {
            liveText
        }
    }
}

@Composable
private fun KeyRow(
    keys: List<KeySpec>,
    shifted: Boolean,
    mods: StickyMods,
    onModsChange: (StickyMods) -> Unit,
    liveText: LiveTextState,
    onLiveTextChange: (LiveTextState) -> Unit,
    haptics: Boolean,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (k in keys) {
            val lbl = if (shifted && k.shiftLabel != null) k.shiftLabel else k.label
            KeyCap(
                label = lbl,
                haptics = haptics,
                modifier = Modifier.weight(k.weight).fillMaxHeight(),
                onTap = {
                    val nextLive = applyKeyToLiveText(k.code, lbl, mods, liveText)
                    sendKeyWithMods(k.code, mods, onModsChange)
                    onLiveTextChange(nextLive)
                },
            )
        }
    }
}

@Composable
private fun KeyCap(
    label: String,
    haptics: Boolean,
    modifier: Modifier = Modifier,
    onTap: () -> Unit,
) {
    val view = LocalView.current
    var pressed by remember { mutableStateOf(false) }
    val currentOnTap by rememberUpdatedState(onTap)

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (pressed) CeVColors.AmberSubtle else CeVColors.SurfaceCard)
            .border(
                1.dp,
                if (pressed) CeVColors.Amber else CeVColors.Border,
                RoundedCornerShape(8.dp),
            )
            .pointerInput(label) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    pressed = true
                    if (haptics) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    currentOnTap()
                    while (true) {
                        val ev = awaitPointerEvent()
                        if (ev.changes.none { it.pressed }) break
                    }
                    pressed = false
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (pressed) CeVColors.Amber else CeVColors.TextPrimary,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            fontSize = if (label.length > 2) 10.sp else 13.sp,
            maxLines = 1,
        )
    }
}

@Composable
private fun ModKeyCap(
    label: String,
    state: ModLatch,
    haptics: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val view = LocalView.current
    val bg = when (state) {
        ModLatch.OFF -> CeVColors.SurfaceElevated
        ModLatch.LATCHED -> CeVColors.AmberSubtle
        ModLatch.LOCKED -> CeVColors.Amber
    }
    val border = when (state) {
        ModLatch.OFF -> CeVColors.Border
        ModLatch.LATCHED -> CeVColors.Amber
        ModLatch.LOCKED -> CeVColors.AmberGlow
    }
    val fg = when (state) {
        ModLatch.OFF -> CeVColors.TextSecondary
        ModLatch.LATCHED -> CeVColors.Amber
        ModLatch.LOCKED -> CeVColors.BgApp
    }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(8.dp))
            .clickable {
                NativeCore.notifyUserActivity()
                if (haptics) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = if (state == ModLatch.LOCKED) "$label*" else label,
            color = fg,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 10.sp,
            maxLines = 1,
        )
    }
}
