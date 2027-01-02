package com.fev.cev.ui.components

import android.app.Activity
import android.content.Context
import android.view.HapticFeedbackConstants
import android.view.inputmethod.InputMethodManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fev.cev.data.LiveTextState
import com.fev.cev.data.ModLatch
import com.fev.cev.data.StickyMods
import com.fev.cev.nativecore.EvdevKeys
import com.fev.cev.nativecore.ModBits
import com.fev.cev.nativecore.NativeCore
import com.fev.cev.ui.theme.CeVColors
import com.fev.cev.ui.theme.CeVIcons
import kotlinx.coroutines.delay

/** Abstracts key/text injection so the same sticky-mod and IME bar can drive local HID or the remote desktop. */
interface KeyBridge {
    fun keyPress(evdevCode: Int, modsMask: Int)
    fun sendText(text: String)
    fun sendAndroidKey(androidKeyCode: Int, state: Int): Boolean
    fun pullText()
    fun moveTextCursor(delta: Int)
    fun releaseAll()
}

object LocalKeyBridge : KeyBridge {
    override fun keyPress(evdevCode: Int, modsMask: Int) {
        if (modsMask != 0) {
            NativeCore.sendCombo(modsMask, evdevCode, 0)
        } else {
            NativeCore.sendKey(evdevCode, 1)
            NativeCore.sendKey(evdevCode, 0)
        }
    }
    override fun sendText(text: String) = NativeCore.sendText(text)
    override fun sendAndroidKey(androidKeyCode: Int, state: Int): Boolean =
        NativeCore.sendAndroidKey(androidKeyCode, state)
    override fun pullText() = NativeCore.pullText()
    override fun moveTextCursor(delta: Int) = NativeCore.moveTextCursor(delta)
    override fun releaseAll() = NativeCore.nativeReleaseAll()
}

private val evdevKeyTokens: Map<Int, String> = mapOf(
    EvdevKeys.ESC to "Escape", EvdevKeys.TAB to "Tab", EvdevKeys.ENTER to "Return",
    EvdevKeys.BACKSPACE to "BackSpace", EvdevKeys.SPACE to "space",
    EvdevKeys.LEFT to "Left", EvdevKeys.RIGHT to "Right", EvdevKeys.UP to "Up", EvdevKeys.DOWN to "Down",
    EvdevKeys.HOME to "Home", EvdevKeys.END to "End", EvdevKeys.DELETE to "Delete",
    EvdevKeys.PAGEUP to "Prior", EvdevKeys.PAGEDOWN to "Next",
    EvdevKeys.MINUS to "minus", EvdevKeys.EQUAL to "equal",
    EvdevKeys.LEFTBRACE to "bracketleft", EvdevKeys.RIGHTBRACE to "bracketright",
    EvdevKeys.SEMICOLON to "semicolon", EvdevKeys.APOSTROPHE to "apostrophe",
    EvdevKeys.GRAVE to "grave", EvdevKeys.COMMA to "comma", EvdevKeys.DOT to "period",
    EvdevKeys.SLASH to "slash", EvdevKeys.BACKSLASH to "backslash",
    EvdevKeys.K0 to "0", EvdevKeys.K1 to "1", EvdevKeys.K2 to "2", EvdevKeys.K3 to "3",
    EvdevKeys.K4 to "4", EvdevKeys.K5 to "5", EvdevKeys.K6 to "6", EvdevKeys.K7 to "7",
    EvdevKeys.K8 to "8", EvdevKeys.K9 to "9",
    EvdevKeys.A to "a", EvdevKeys.B to "b", EvdevKeys.C to "c", EvdevKeys.D to "d",
    EvdevKeys.E to "e", EvdevKeys.F to "f", EvdevKeys.G to "g", EvdevKeys.H to "h",
    EvdevKeys.I to "i", EvdevKeys.J to "j", EvdevKeys.K to "k", EvdevKeys.L to "l",
    EvdevKeys.M to "m", EvdevKeys.N to "n", EvdevKeys.O to "o", EvdevKeys.P to "p",
    EvdevKeys.Q to "q", EvdevKeys.R to "r", EvdevKeys.S to "s", EvdevKeys.T to "t",
    EvdevKeys.U to "u", EvdevKeys.V to "v", EvdevKeys.W to "w", EvdevKeys.X to "x",
    EvdevKeys.Y to "y", EvdevKeys.Z to "z",
)

/** Routes sticky-mod keys and live text to `cev.display.key` / `cev.display.input` (echo-only, no cursor sync). */
object DisplayKeyBridge : KeyBridge {
    override fun keyPress(evdevCode: Int, modsMask: Int) {
        val token = evdevKeyTokens[evdevCode] ?: return
        NativeCore.sendMacro("cev.display.key:$modsMask:$token")
    }
    override fun sendText(text: String) {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.split("\n")
        lines.forEachIndexed { index, line ->
            var start = 0
            while (start < line.length) {
                val end = minOf(start + 40, line.length)
                NativeCore.sendMacro("cev.display.input:" + line.substring(start, end))
                start = end
            }
            if (index < lines.size - 1) NativeCore.sendMacro("cev.display.input:key:Return")
        }
    }
    override fun sendAndroidKey(androidKeyCode: Int, state: Int): Boolean {
        val token = when (androidKeyCode) {
            android.view.KeyEvent.KEYCODE_DEL -> "BackSpace"
            android.view.KeyEvent.KEYCODE_ENTER -> "Return"
            android.view.KeyEvent.KEYCODE_TAB -> "Tab"
            android.view.KeyEvent.KEYCODE_ESCAPE -> "Escape"
            android.view.KeyEvent.KEYCODE_DPAD_UP -> "Up"
            android.view.KeyEvent.KEYCODE_DPAD_DOWN -> "Down"
            android.view.KeyEvent.KEYCODE_DPAD_LEFT -> "Left"
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> "Right"
            else -> null
        } ?: return false
        if (state != 0) NativeCore.sendMacro("cev.display.key:0:$token")
        return true
    }
    override fun pullText() {}
    override fun moveTextCursor(delta: Int) {}
    override fun releaseAll() {}
}

fun cycleModLatch(cur: ModLatch): ModLatch = when (cur) {
    ModLatch.OFF -> ModLatch.LATCHED
    ModLatch.LATCHED -> ModLatch.LOCKED
    ModLatch.LOCKED -> ModLatch.OFF
}

fun sendKeyWithMods(
    evdevCode: Int,
    mods: StickyMods,
    onModsChange: (StickyMods) -> Unit,
    extraMods: Int = 0,
    bridge: KeyBridge = LocalKeyBridge,
) {
    val mask = mods.toBitmask() or extraMods
    bridge.keyPress(evdevCode, mask)
    if (mask != 0) onModsChange(mods.consumeLatched())
}

@Composable
fun StickyModBar(
    mods: StickyMods,
    onModsChange: (StickyMods) -> Unit,
    imeVisible: Boolean,
    onToggleIme: () -> Unit,
    haptics: Boolean,
    liveText: LiveTextState = LiveTextState(),
    onLiveTextChange: ((LiveTextState) -> Unit)? = null,
    bridge: KeyBridge = LocalKeyBridge,
    /** Live-IME mode: keep only the keyboard-related keys (IME toggle + modifiers + REL). */
    modsOnly: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    fun tick() {
        if (haptics) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    val scrollState = rememberScrollState()
    val bgApp = CeVColors.BgApp

    Row(
        modifier = modifier
            .then(if (modsOnly) Modifier.wrapContentWidth() else Modifier.fillMaxWidth())
            .padding(horizontal = if (modsOnly) 8.dp else 10.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Pinned left group: IME toggle + modifiers inside one clean container pill
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(11.dp))
                .background(CeVColors.SurfaceCard)
                .border(1.dp, CeVColors.BorderSubtle, RoundedCornerShape(11.dp))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .height(34.dp)
                    .widthIn(min = 34.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (imeVisible) CeVColors.Amber else CeVColors.SurfaceElevated)
                    .clickable {
                        NativeCore.notifyUserActivity()
                        tick()
                        onToggleIme()
                    }
                    .padding(horizontal = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = CeVIcons.Keyboard,
                    contentDescription = "System Keyboard",
                    tint = if (imeVisible) CeVColors.BgApp else CeVColors.TextPrimary,
                    modifier = Modifier.size(15.dp),
                )
            }

            ModChip("SUP", mods.meta, height = 34.dp) {
                NativeCore.notifyUserActivity()
                tick()
                onModsChange(mods.copy(meta = cycleModLatch(mods.meta)))
            }
            ModChip("CTL", mods.ctrl, height = 34.dp) {
                NativeCore.notifyUserActivity()
                tick()
                onModsChange(mods.copy(ctrl = cycleModLatch(mods.ctrl)))
            }
            ModChip("ALT", mods.alt, height = 34.dp) {
                NativeCore.notifyUserActivity()
                tick()
                onModsChange(mods.copy(alt = cycleModLatch(mods.alt)))
            }
            ModChip("SHF", mods.shift, height = 34.dp) {
                NativeCore.notifyUserActivity()
                tick()
                onModsChange(mods.copy(shift = cycleModLatch(mods.shift)))
            }

            AnimatedVisibility(visible = mods.anyActive() || modsOnly) {
                Box(
                    modifier = Modifier
                        .height(34.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (mods.anyActive()) CeVColors.Offline.copy(alpha = 0.14f)
                            else Color.Transparent,
                        )
                        .border(
                            1.dp,
                            if (mods.anyActive()) CeVColors.Offline.copy(alpha = 0.4f)
                            else Color.Transparent,
                            RoundedCornerShape(8.dp),
                        )
                        .clickable {
                            NativeCore.notifyUserActivity()
                            tick()
                            onModsChange(StickyMods())
                            bridge.releaseAll()
                        }
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "REL",
                        color = if (mods.anyActive()) CeVColors.Offline else CeVColors.TextSecondary,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp,
                    )
                }
            }
        }

        if (!modsOnly) {
            // Scrollable right group: quick action keys (fixes previously unattached scrollState)
            Box(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(scrollState)
                        .padding(vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    QuickKeyChip("ESC") { tick(); sendKeyWithMods(EvdevKeys.ESC, mods, onModsChange, bridge = bridge) }
                    QuickKeyChip("TAB") { tick(); sendKeyWithMods(EvdevKeys.TAB, mods, onModsChange, bridge = bridge) }
                    QuickKeyChip("RET") {
                        tick()
                        val mask = mods.toBitmask()
                        sendKeyWithMods(EvdevKeys.ENTER, mods, onModsChange, bridge = bridge)
                        onLiveTextChange?.invoke(
                            if (mask == 0 || mask == ModBits.LSHIFT) liveText.insertAtCursor("\n")
                            else liveText.markDesynced(),
                        )
                    }
                    QuickKeyChip("BKSP") {
                        tick()
                        val hasMods = mods.anyActive()
                        sendKeyWithMods(EvdevKeys.BACKSPACE, mods, onModsChange, bridge = bridge)
                        onLiveTextChange?.invoke(
                            if (!hasMods) liveText.backspaceAtCursor() else liveText.markDesynced(),
                        )
                    }
                    QuickKeyChip("←") {
                        tick()
                        val hasMods = mods.anyActive()
                        sendKeyWithMods(EvdevKeys.LEFT, mods, onModsChange, bridge = bridge)
                        onLiveTextChange?.invoke(
                            if (!hasMods) liveText.moveCursorLeft() else liveText.markDesynced(),
                        )
                    }
                    QuickKeyChip("↓") {
                        tick()
                        sendKeyWithMods(EvdevKeys.DOWN, mods, onModsChange, bridge = bridge)
                        onLiveTextChange?.invoke(liveText.markDesynced())
                    }
                    QuickKeyChip("↑") {
                        tick()
                        sendKeyWithMods(EvdevKeys.UP, mods, onModsChange, bridge = bridge)
                        onLiveTextChange?.invoke(liveText.markDesynced())
                    }
                    QuickKeyChip("→") {
                        tick()
                        val hasMods = mods.anyActive()
                        sendKeyWithMods(EvdevKeys.RIGHT, mods, onModsChange, bridge = bridge)
                        onLiveTextChange?.invoke(
                            if (!hasMods) liveText.moveCursorRight() else liveText.markDesynced(),
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                }
                if (scrollState.canScrollForward) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .width(18.dp)
                            .height(34.dp)
                            .background(
                                Brush.horizontalGradient(
                                    colors = listOf(Color.Transparent, bgApp),
                                ),
                            ),
                    )
                }
            }
        }
    }
}

@Composable
fun ModChip(
    label: String,
    state: ModLatch,
    width: Dp? = null,
    height: Dp = 34.dp,
    subtle: Boolean = true,
    onClick: () -> Unit,
) {
    val bg = when (state) {
        ModLatch.OFF -> if (subtle) Color.Transparent else CeVColors.SurfaceCard
        ModLatch.LATCHED -> CeVColors.AmberSubtle
        ModLatch.LOCKED -> CeVColors.Amber
    }
    val border = when (state) {
        ModLatch.OFF -> if (subtle) Color.Transparent else CeVColors.Border
        ModLatch.LATCHED -> CeVColors.AmberStroke
        ModLatch.LOCKED -> CeVColors.Amber
    }
    val fg = when (state) {
        ModLatch.OFF -> CeVColors.TextSecondary
        ModLatch.LATCHED -> CeVColors.Amber
        ModLatch.LOCKED -> CeVColors.BgApp
    }
    Box(
        modifier = Modifier
            .then(if (width != null) Modifier.width(width) else Modifier)
            .height(height)
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = if (width != null) 0.dp else 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = if (state == ModLatch.LOCKED) "$label*" else label,
            color = fg,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 10.sp,
        )
    }
}

/**
 * Slim vertical modifier strip docked to the screen edge (Screen-tab overlay):
 * SUP / CTL / ALT / SHF / REL + the keyboard (IME) toggle. Same semantics as StickyModBar.
 */
@Composable
fun VerticalModStrip(
    mods: StickyMods,
    onModsChange: (StickyMods) -> Unit,
    imeVisible: Boolean,
    onToggleIme: () -> Unit,
    haptics: Boolean,
    bridge: KeyBridge = LocalKeyBridge,
    zoomLabel: String? = null,
    onCycleZoom: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    fun tick() {
        if (haptics) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF0C0A09).copy(alpha = 0.78f))
            .border(1.dp, Color.White.copy(alpha = 0.09f), RoundedCornerShape(14.dp))
            .padding(5.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ModChip("SUP", mods.meta, width = 44.dp, height = 34.dp) {
            NativeCore.notifyUserActivity()
            tick()
            onModsChange(mods.copy(meta = cycleModLatch(mods.meta)))
        }
        ModChip("CTL", mods.ctrl, width = 44.dp, height = 34.dp) {
            NativeCore.notifyUserActivity()
            tick()
            onModsChange(mods.copy(ctrl = cycleModLatch(mods.ctrl)))
        }
        ModChip("ALT", mods.alt, width = 44.dp, height = 34.dp) {
            NativeCore.notifyUserActivity()
            tick()
            onModsChange(mods.copy(alt = cycleModLatch(mods.alt)))
        }
        ModChip("SHF", mods.shift, width = 44.dp, height = 34.dp) {
            NativeCore.notifyUserActivity()
            tick()
            onModsChange(mods.copy(shift = cycleModLatch(mods.shift)))
        }
        Box(
            modifier = Modifier
                .width(22.dp)
                .height(1.dp)
                .background(CeVColors.Border),
        )
        Box(
            modifier = Modifier
                .width(44.dp)
                .height(34.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(if (mods.anyActive()) CeVColors.AmberSubtle else Color.White.copy(alpha = 0.04f))
                .border(
                    1.dp,
                    if (mods.anyActive()) CeVColors.AmberStroke else Color.Transparent,
                    RoundedCornerShape(9.dp),
                )
                .clickable {
                    NativeCore.notifyUserActivity()
                    tick()
                    onModsChange(StickyMods())
                    bridge.releaseAll()
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "REL",
                color = if (mods.anyActive()) CeVColors.Amber else CeVColors.TextSecondary,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 9.5.sp,
            )
        }
        Box(
            modifier = Modifier
                .width(44.dp)
                .height(34.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(if (imeVisible) CeVColors.Amber else CeVColors.SurfaceElevated)
                .border(
                    1.dp,
                    if (imeVisible) CeVColors.Amber else CeVColors.Border,
                    RoundedCornerShape(9.dp),
                )
                .clickable {
                    NativeCore.notifyUserActivity()
                    tick()
                    onToggleIme()
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = CeVIcons.Keyboard,
                contentDescription = "System Keyboard",
                tint = if (imeVisible) CeVColors.BgApp else CeVColors.TextPrimary,
                modifier = Modifier.size(15.dp),
            )
        }
        if (zoomLabel != null && onCycleZoom != null) {
            Box(
                modifier = Modifier
                    .width(44.dp)
                    .height(30.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(CeVColors.AmberSubtle)
                    .border(1.dp, CeVColors.AmberStroke, RoundedCornerShape(9.dp))
                    .clickable {
                        NativeCore.notifyUserActivity()
                        tick()
                        onCycleZoom()
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = zoomLabel,
                    color = CeVColors.Amber,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 9.5.sp,
                )
            }
        }
    }
}

@Composable
private fun QuickKeyChip(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(34.dp)
            .widthIn(min = 34.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(CeVColors.SurfaceCard)
            .border(1.dp, CeVColors.BorderSubtle, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = CeVColors.TextPrimary,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            fontSize = 10.sp,
        )
    }
}

@Composable
fun SystemImeBridgeBar(
    mods: StickyMods,
    onModsChange: (StickyMods) -> Unit,
    liveText: LiveTextState,
    onLiveTextChange: (LiveTextState) -> Unit,
    autoFocus: Boolean,
    isForeground: Boolean = true,
    showTick: Int = 0,
    bridge: KeyBridge = LocalKeyBridge,
    onInputKey: (Int, Int) -> Unit = { _, _ -> },
    /**
     * When false the visible echo bar (LIVE/PULL/SYNC/CLR chrome) is not drawn; only the
     * hidden capture field stays mounted so typing, Enter/Backspace/arrows still stream.
     * Used by the Screen tab where the desktop frame already shows what is typed.
     */
    barVisible: Boolean = true,
    /**
     * When barVisible is false and compactEcho is true, show a razor-thin translucent
     * live-echo pill only while text has been typed (zero chrome buttons).
     */
    compactEcho: Boolean = false,
    modifier: Modifier = Modifier,
) {
    var liveMode by remember { mutableStateOf(true) }
    var isFocused by remember { mutableStateOf(false) }
    var cursorVisible by remember { mutableStateOf(true) }
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var viewportWidthPx by remember { mutableIntStateOf(0) }
    var fieldValue by remember {
        mutableStateOf(
            TextFieldValue(
                text = if (liveMode) " " else "",
                selection = TextRange(if (liveMode) 1 else 0),
            ),
        )
    }
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val view = LocalView.current
    val echoScroll = rememberScrollState()
    // Robust soft-keyboard show: focus request + Compose controller + window insets
    // controller + InputMethodManager fallback. Compose show() alone is dropped while
    // system bars are hidden (fullscreen immersive), which left the live IME dead.
    fun showIme() {
        focusRequester.requestFocus()
        keyboardController?.show()
        val ctx = view.context
        (ctx as? Activity)?.window?.let { window ->
            WindowCompat.getInsetsController(window, view)
                .show(WindowInsetsCompat.Type.ime())
        }
        view.postDelayed({
            val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
        }, 80)
    }

    val currentMods by rememberUpdatedState(mods)
    val currentOnModsChange by rememberUpdatedState(onModsChange)
    val currentLiveText by rememberUpdatedState(liveText)
    val currentOnLiveTextChange by rememberUpdatedState(onLiveTextChange)
    val currentBridge by rememberUpdatedState(bridge)
    val currentOnInputKey by rememberUpdatedState(onInputKey)

    val amberColor = CeVColors.Amber
    val (displayEcho, visualToLogical) = remember(liveText.text, amberColor) {
        val map = ArrayList<Int>(liveText.text.length * 2 + 1)
        val annotated = buildAnnotatedString {
            var i = 0
            while (i < liveText.text.length) {
                val ch = liveText.text[i]
                if (ch == '\n') {
                    map.add(i)
                    map.add(i)
                    map.add(i + 1)
                    withStyle(SpanStyle(color = amberColor, fontWeight = FontWeight.Bold)) {
                        append(" ↵ ")
                    }
                    i += 1
                } else {
                    val cp = liveText.text.codePointAt(i)
                    val cc = Character.charCount(cp)
                    repeat(cc) { map.add(i) }
                    append(liveText.text.substring(i, i + cc))
                    i += cc
                }
            }
            map.add(liveText.text.length)
        }
        annotated to map.toIntArray()
    }

    val visualCursor = remember(liveText.text, liveText.cursor) {
        var v = 0
        var i = 0
        val target = liveText.cursor.coerceIn(0, liveText.text.length)
        while (i < target) {
            if (liveText.text[i] == '\n') {
                v += 3
                i += 1
            } else {
                val cp = liveText.text.codePointAt(i)
                val cc = Character.charCount(cp)
                v += cc
                i += cc
            }
        }
        v
    }

    fun appendEcho(s: String) {
        val normalized = s.replace("\r\n", "\n").replace('\r', '\n')
        currentOnLiveTextChange(currentLiveText.insertAtCursor(normalized))
    }

    fun popEcho() {
        currentOnLiveTextChange(currentLiveText.backspaceAtCursor())
    }

    fun moveCursorTo(target: Int) {
        val curState = currentLiveText
        if (curState.desynced || curState.text.isEmpty()) return
        val clampedTarget = target.coerceIn(0, curState.text.length)
        val cur = curState.cursor.coerceIn(0, curState.text.length)
        val delta = when {
            clampedTarget < cur -> -curState.text.codePointCount(clampedTarget, cur)
            clampedTarget > cur -> curState.text.codePointCount(cur, clampedTarget)
            else -> 0
        }
        if (delta != 0) {
            currentBridge.moveTextCursor(delta)
        }
        currentOnLiveTextChange(curState.copy(cursor = clampedTarget, statusNote = null))
    }

    fun dispatchLiveText(delta: String) {
        val activeMods = currentMods
        val normalized = delta.replace("\r\n", "\n").replace('\r', '\n')
        if (normalized == "\n") {
            val mask = activeMods.toBitmask()
            currentOnInputKey(EvdevKeys.ENTER, mask)
            sendKeyWithMods(EvdevKeys.ENTER, activeMods, currentOnModsChange, bridge = currentBridge)
            if (mask == 0 || mask == ModBits.LSHIFT) {
                appendEcho("\n")
            } else {
                currentOnLiveTextChange(currentLiveText.markDesynced())
            }
            return
        }
        currentOnInputKey(0, 0)
        if (normalized.length == 1 && activeMods.anyActive()) {
            val mapped = asciiCharToEvdev(normalized[0])
            if (mapped != null) {
                val (code, charShift) = mapped
                val extra = if (charShift) ModBits.LSHIFT else 0
                val nonShiftMods = activeMods.ctrl != ModLatch.OFF ||
                    activeMods.alt != ModLatch.OFF ||
                    activeMods.meta != ModLatch.OFF
                sendKeyWithMods(code, activeMods, currentOnModsChange, extraMods = extra, bridge = currentBridge)
                if (nonShiftMods) {
                    currentOnLiveTextChange(currentLiveText.markDesynced())
                } else {
                    val shown = if (activeMods.shift != ModLatch.OFF) normalized.uppercase() else normalized
                    appendEcho(shown)
                }
                return
            }
        }
        appendEcho(normalized)
        currentBridge.sendText(normalized)
    }

    LaunchedEffect(liveText.text, liveText.cursor, textLayout, viewportWidthPx) {
        val layout = textLayout
        if (layout != null && viewportWidthPx > 0 && liveText.text.isNotEmpty()) {
            val rect = layout.getCursorRect(visualCursor.coerceIn(0, displayEcho.length))
            val curScroll = echoScroll.value
            if (rect.left < curScroll) {
                echoScroll.animateScrollTo((rect.left - 24f).coerceAtLeast(0f).toInt())
            } else if (rect.right > curScroll + viewportWidthPx) {
                echoScroll.animateScrollTo((rect.right - viewportWidthPx + 24f).coerceAtLeast(0f).toInt())
            }
        } else {
            echoScroll.animateScrollTo(echoScroll.maxValue)
        }
    }

    LaunchedEffect(liveText.statusNote) {
        if (liveText.statusNote != null) {
            delay(2500)
            if (currentLiveText.statusNote == liveText.statusNote) {
                currentOnLiveTextChange(currentLiveText.copy(statusNote = null))
            }
        }
    }

    LaunchedEffect(isFocused, liveMode, isForeground, liveText.desynced) {
        if (isFocused && liveMode && isForeground && !liveText.desynced) {
            while (true) {
                cursorVisible = true
                delay(520)
                cursorVisible = false
                delay(520)
            }
        } else {
            cursorVisible = false
        }
    }

    LaunchedEffect(autoFocus, showTick) {
        if (autoFocus) {
            focusRequester.requestFocus()
            // Let the focus request settle before asking the IME to show.
            delay(80)
            showIme()
        }
    }

    // Hidden IME capture field: tracks the IME buffer and dispatches only the diff.
    // Shared by the visible bar and the barVisible=false (hidden-chrome) path.
    @Composable
    fun CaptureField(fieldModifier: Modifier) {
        BasicTextField(
            value = fieldValue,
            onValueChange = { next ->
                if (!liveMode) {
                    fieldValue = next
                    return@BasicTextField
                }
                // Track the IME buffer as-is and dispatch only the diff.
                // Resetting the field on every keystroke raced fast/composing IMEs
                // and dropped or duplicated characters.
                val prev = fieldValue.text
                val cur = next.text
                var common = 0
                val minLen = minOf(prev.length, cur.length)
                while (common < minLen && prev[common] == cur[common]) common++
                val deleted = prev.length - common
                if (deleted > 0) {
                    repeat(deleted) {
                        sendKeyWithMods(EvdevKeys.BACKSPACE, currentMods, currentOnModsChange, bridge = currentBridge)
                    }
                    var st = currentLiveText
                    repeat(deleted) { st = st.backspaceAtCursor() }
                    currentOnLiveTextChange(st)
                }
                if (cur.length > common) {
                    dispatchLiveText(cur.substring(common))
                }
                fieldValue = if (cur.isEmpty()) TextFieldValue(" ", TextRange(1)) else next
            },
            textStyle = TextStyle(
                color = CeVColors.TextPrimary,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
            ),
            cursorBrush = SolidColor(CeVColors.Amber),
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = if (liveMode) ImeAction.None else ImeAction.Send),
            keyboardActions = KeyboardActions(
                onSend = {
                    if (!liveMode && fieldValue.text.isNotEmpty()) {
                        currentBridge.sendText(fieldValue.text)
                        fieldValue = TextFieldValue("", TextRange(0))
                    }
                },
            ),
            modifier = fieldModifier
                .focusRequester(focusRequester)
                .onFocusChanged { isFocused = it.isFocused }
                .onPreviewKeyEvent { ev ->
                    val native = ev.nativeKeyEvent
                    val state = when (ev.type) {
                        KeyEventType.KeyDown -> if (native.repeatCount > 0) 2 else 1
                        KeyEventType.KeyUp -> 0
                        else -> return@onPreviewKeyEvent false
                    }
                    val activeMods = currentMods
                    val mappedEvdev = when (native.keyCode) {
                        android.view.KeyEvent.KEYCODE_DEL -> EvdevKeys.BACKSPACE
                        android.view.KeyEvent.KEYCODE_ENTER -> EvdevKeys.ENTER
                        android.view.KeyEvent.KEYCODE_TAB -> EvdevKeys.TAB
                        android.view.KeyEvent.KEYCODE_ESCAPE -> EvdevKeys.ESC
                        android.view.KeyEvent.KEYCODE_DPAD_UP -> EvdevKeys.UP
                        android.view.KeyEvent.KEYCODE_DPAD_DOWN -> EvdevKeys.DOWN
                        android.view.KeyEvent.KEYCODE_DPAD_LEFT -> EvdevKeys.LEFT
                        android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> EvdevKeys.RIGHT
                        else -> null
                    }
                    if (mappedEvdev != null) {
                        if (state != 0) currentOnInputKey(mappedEvdev, activeMods.toBitmask())
                        if (liveMode && state != 0) {
                            val mask = activeMods.toBitmask()
                            when (mappedEvdev) {
                                EvdevKeys.BACKSPACE -> {
                                    if (mask == 0) popEcho()
                                    else currentOnLiveTextChange(currentLiveText.markDesynced())
                                }
                                EvdevKeys.ENTER -> {
                                    if (mask == 0 || mask == ModBits.LSHIFT) appendEcho("\n")
                                    else currentOnLiveTextChange(currentLiveText.markDesynced())
                                }
                                EvdevKeys.LEFT -> {
                                    if (mask == 0) currentOnLiveTextChange(currentLiveText.moveCursorLeft())
                                    else currentOnLiveTextChange(currentLiveText.markDesynced())
                                }
                                EvdevKeys.RIGHT -> {
                                    if (mask == 0) currentOnLiveTextChange(currentLiveText.moveCursorRight())
                                    else currentOnLiveTextChange(currentLiveText.markDesynced())
                                }
                                EvdevKeys.UP, EvdevKeys.DOWN -> {
                                    currentOnLiveTextChange(currentLiveText.markDesynced())
                                }
                            }
                        }
                        if (activeMods.anyActive()) {
                            if (state != 0) {
                                sendKeyWithMods(mappedEvdev, activeMods, currentOnModsChange, bridge = currentBridge)
                            }
                            true
                        } else {
                            currentBridge.sendAndroidKey(native.keyCode, state)
                        }
                    } else {
                        false
                    }
                },
        )
    }

    if (!barVisible) {
        // Hidden capture field only: optionally show a thin live-echo pill while typing.
        Box(modifier = modifier) {
            Box(modifier = Modifier.size(1.dp).alpha(0f)) {
                CaptureField(Modifier.matchParentSize())
            }
            if (compactEcho && liveText.text.isNotEmpty()) {
                val peekScroll = rememberScrollState()
                LaunchedEffect(liveText.text, liveText.cursor) {
                    peekScroll.animateScrollTo(peekScroll.maxValue)
                }
                Row(
                    modifier = Modifier
                        .widthIn(max = 360.dp)
                        .height(28.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color(0xFF0C0A09).copy(alpha = 0.80f))
                        .border(1.dp, CeVColors.AmberStroke.copy(alpha = 0.7f), RoundedCornerShape(999.dp))
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = displayEcho,
                        color = if (liveText.desynced) CeVColors.TextSecondary else CeVColors.TextPrimary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.5.sp,
                        softWrap = false,
                        modifier = Modifier.horizontalScroll(peekScroll),
                    )
                    if (isFocused && cursorVisible && !liveText.desynced) {
                        Spacer(Modifier.width(2.dp))
                        Box(
                            modifier = Modifier
                                .width(1.5.dp)
                                .height(13.dp)
                                .background(amberColor),
                        )
                    }
                }
            }
        }
        return
    }

    // Single unified input bar (tappable cursor, desync indicator, PULL + CLR)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 40.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(CeVColors.SurfaceCard)
                .border(
                    1.dp,
                    when {
                        liveText.desynced -> CeVColors.Amber
                        isFocused -> CeVColors.Amber
                        else -> CeVColors.AmberStroke
                    },
                    RoundedCornerShape(9.dp),
                )
                .clickable {
                    NativeCore.notifyUserActivity()
                    showIme()
                }
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
        Box(
            modifier = Modifier
                .height(26.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(if (liveMode) CeVColors.AmberSubtle else CeVColors.SurfaceElevated)
                .border(1.dp, if (liveMode) CeVColors.Amber else CeVColors.Border, RoundedCornerShape(6.dp))
                .clickable {
                    liveMode = !liveMode
                    fieldValue = if (liveMode) {
                        TextFieldValue(" ", TextRange(1))
                    } else {
                        TextFieldValue("", TextRange(0))
                    }
                }
                .padding(horizontal = 7.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (liveMode) "LIVE" else "LINE",
                color = if (liveMode) CeVColors.Amber else CeVColors.TextSecondary,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 9.sp,
            )
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .onSizeChanged { viewportWidthPx = it.width },
            contentAlignment = Alignment.CenterStart,
        ) {
            CaptureField(if (liveMode) Modifier.matchParentSize().alpha(0f) else Modifier.fillMaxWidth())

            if (liveMode) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(echoScroll)
                        .pointerInput(Unit) {
                            detectTapGestures {
                                NativeCore.notifyUserActivity()
                                showIme()
                                moveCursorTo(currentLiveText.text.length)
                            }
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (liveText.text.isEmpty()) {
                        if (isFocused) {
                            Box(
                                modifier = Modifier
                                    .padding(end = 4.dp)
                                    .width(2.dp)
                                    .height(16.dp)
                                    .drawBehind {
                                        if (cursorVisible) drawRect(amberColor)
                                    },
                            )
                        }
                        Text(
                            text = liveText.statusNote ?: if (isFocused) "Type to stream..." else "Tap to type...",
                            color = if (liveText.statusNote != null) CeVColors.Amber else CeVColors.TextMuted,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            softWrap = false,
                        )
                    } else {
                        Text(
                            text = displayEcho,
                            color = if (liveText.desynced) CeVColors.TextSecondary else CeVColors.TextPrimary,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp,
                            softWrap = false,
                            onTextLayout = { textLayout = it },
                            modifier = Modifier
                                .padding(end = 4.dp)
                                .drawWithContent {
                                    drawContent()
                                    if (isFocused && cursorVisible && !liveText.desynced) {
                                        textLayout?.let { layout ->
                                            val rect = layout.getCursorRect(
                                                visualCursor.coerceIn(0, displayEcho.length),
                                            )
                                            drawRect(
                                                color = amberColor,
                                                topLeft = Offset(rect.left, rect.top + 1f),
                                                size = Size(2.dp.toPx(), (rect.height - 2f).coerceAtLeast(12f)),
                                            )
                                        }
                                    }
                                }
                                .pointerInput(displayEcho) {
                                    detectTapGestures { pos ->
                                        showIme()
                                        val layout = textLayout
                                        if (layout != null && !currentLiveText.desynced && currentLiveText.text.isNotEmpty()) {
                                            val vOff = layout.getOffsetForPosition(pos)
                                                .coerceIn(0, visualToLogical.lastIndex)
                                            moveCursorTo(visualToLogical[vOff])
                                        }
                                    }
                                },
                        )
                    }
                }
            } else if (fieldValue.text.isEmpty()) {
                Text(
                    text = "Compose / swipe phrase, tap Send...",
                    color = CeVColors.TextMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    softWrap = false,
                )
            }
        }

        if (liveMode) {
            Box(
                modifier = Modifier
                    .height(26.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(if (liveText.desynced) CeVColors.AmberSubtle else CeVColors.SurfaceElevated)
                    .border(
                        1.dp,
                        if (liveText.desynced) CeVColors.Amber else CeVColors.Border,
                        RoundedCornerShape(6.dp),
                    )
                    .clickable {
                        currentBridge.pullText()
                        showIme()
                    }
                    .padding(horizontal = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (liveText.desynced) "SYNC" else "PULL",
                    color = if (liveText.desynced) CeVColors.Amber else CeVColors.TextSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 9.sp,
                )
            }
        }

        if (liveMode && (liveText.text.isNotEmpty() || liveText.statusNote != null)) {
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(CeVColors.SurfaceElevated)
                    .border(1.dp, CeVColors.Border, RoundedCornerShape(6.dp))
                    .clickable { onLiveTextChange(LiveTextState()) },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = CeVIcons.Close,
                    contentDescription = "Clear preview",
                    tint = CeVColors.TextSecondary,
                    modifier = Modifier.size(12.dp),
                )
            }
        } else if (!liveMode) {
            Box(
                modifier = Modifier
                    .height(26.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(CeVColors.Amber)
                    .clickable {
                        if (fieldValue.text.isNotEmpty()) {
                            currentBridge.sendText(fieldValue.text)
                            fieldValue = TextFieldValue("", TextRange(0))
                        } else {
                            sendKeyWithMods(EvdevKeys.ENTER, currentMods, currentOnModsChange, bridge = currentBridge)
                        }
                    }
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = CeVIcons.Send,
                    contentDescription = "Send",
                    tint = CeVColors.BgApp,
                    modifier = Modifier.size(13.dp),
                )
            }
        }
        }
        if (liveMode && liveText.statusNote != null && liveText.text.isNotEmpty()) {
            Text(
                text = liveText.statusNote,
                color = CeVColors.Amber,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}

private fun asciiCharToEvdev(ch: Char): Pair<Int, Boolean>? = when (ch) {
    in 'a'..'z' -> asciiLowerToEvdev(ch)?.let { it to false }
    in 'A'..'Z' -> asciiLowerToEvdev(ch.lowercaseChar())?.let { it to true }
    '0' -> EvdevKeys.K0 to false
    '1' -> EvdevKeys.K1 to false
    '2' -> EvdevKeys.K2 to false
    '3' -> EvdevKeys.K3 to false
    '4' -> EvdevKeys.K4 to false
    '5' -> EvdevKeys.K5 to false
    '6' -> EvdevKeys.K6 to false
    '7' -> EvdevKeys.K7 to false
    '8' -> EvdevKeys.K8 to false
    '9' -> EvdevKeys.K9 to false
    ')' -> EvdevKeys.K0 to true
    '!' -> EvdevKeys.K1 to true
    '@' -> EvdevKeys.K2 to true
    '#' -> EvdevKeys.K3 to true
    '$' -> EvdevKeys.K4 to true
    '%' -> EvdevKeys.K5 to true
    '^' -> EvdevKeys.K6 to true
    '&' -> EvdevKeys.K7 to true
    '*' -> EvdevKeys.K8 to true
    '(' -> EvdevKeys.K9 to true
    ' ' -> EvdevKeys.SPACE to false
    '-' -> EvdevKeys.MINUS to false
    '_' -> EvdevKeys.MINUS to true
    '=' -> EvdevKeys.EQUAL to false
    '+' -> EvdevKeys.EQUAL to true
    '[' -> EvdevKeys.LEFTBRACE to false
    '{' -> EvdevKeys.LEFTBRACE to true
    ']' -> EvdevKeys.RIGHTBRACE to false
    '}' -> EvdevKeys.RIGHTBRACE to true
    '\\' -> EvdevKeys.BACKSLASH to false
    '|' -> EvdevKeys.BACKSLASH to true
    ';' -> EvdevKeys.SEMICOLON to false
    ':' -> EvdevKeys.SEMICOLON to true
    '\'' -> EvdevKeys.APOSTROPHE to false
    '"' -> EvdevKeys.APOSTROPHE to true
    '`' -> EvdevKeys.GRAVE to false
    '~' -> EvdevKeys.GRAVE to true
    ',' -> EvdevKeys.COMMA to false
    '<' -> EvdevKeys.COMMA to true
    '.' -> EvdevKeys.DOT to false
    '>' -> EvdevKeys.DOT to true
    '/' -> EvdevKeys.SLASH to false
    '?' -> EvdevKeys.SLASH to true
    else -> null
}

private fun asciiLowerToEvdev(ch: Char): Int? = when (ch) {
    'a' -> EvdevKeys.A
    'b' -> EvdevKeys.B
    'c' -> EvdevKeys.C
    'd' -> EvdevKeys.D
    'e' -> EvdevKeys.E
    'f' -> EvdevKeys.F
    'g' -> EvdevKeys.G
    'h' -> EvdevKeys.H
    'i' -> EvdevKeys.I
    'j' -> EvdevKeys.J
    'k' -> EvdevKeys.K
    'l' -> EvdevKeys.L
    'm' -> EvdevKeys.M
    'n' -> EvdevKeys.N
    'o' -> EvdevKeys.O
    'p' -> EvdevKeys.P
    'q' -> EvdevKeys.Q
    'r' -> EvdevKeys.R
    's' -> EvdevKeys.S
    't' -> EvdevKeys.T
    'u' -> EvdevKeys.U
    'v' -> EvdevKeys.V
    'w' -> EvdevKeys.W
    'x' -> EvdevKeys.X
    'y' -> EvdevKeys.Y
    'z' -> EvdevKeys.Z
    else -> null
}
