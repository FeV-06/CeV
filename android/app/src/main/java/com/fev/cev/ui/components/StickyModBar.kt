package com.fev.cev.ui.components

import android.view.HapticFeedbackConstants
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
) {
    val mask = mods.toBitmask() or extraMods
    if (mask != 0) {
        NativeCore.sendCombo(mask, evdevCode, 0)
        onModsChange(mods.consumeLatched())
    } else {
        NativeCore.sendKey(evdevCode, 1)
        NativeCore.sendKey(evdevCode, 0)
    }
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
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    fun tick() {
        if (haptics) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Dedicated IME drawer toggle pinned cleanly on the left
        Box(
            modifier = Modifier
                .height(36.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(if (imeVisible) CeVColors.Amber else CeVColors.SurfaceElevated)
                .border(
                    1.dp,
                    if (imeVisible) CeVColors.AmberGlow else CeVColors.Border,
                    RoundedCornerShape(8.dp),
                )
                .clickable {
                    NativeCore.notifyUserActivity()
                    tick()
                    onToggleIme()
                }
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = CeVIcons.Keyboard,
                contentDescription = "System Keyboard",
                tint = if (imeVisible) CeVColors.BgApp else CeVColors.TextPrimary,
                modifier = Modifier.size(16.dp),
            )
        }

        Box(
            modifier = Modifier
                .width(1.dp)
                .height(22.dp)
                .background(CeVColors.Border),
        )

        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ModChip("SUPER", mods.meta) {
                NativeCore.notifyUserActivity()
                tick()
                onModsChange(mods.copy(meta = cycleModLatch(mods.meta)))
            }
            ModChip("CTRL", mods.ctrl) {
                NativeCore.notifyUserActivity()
                tick()
                onModsChange(mods.copy(ctrl = cycleModLatch(mods.ctrl)))
            }
            ModChip("ALT", mods.alt) {
                NativeCore.notifyUserActivity()
                tick()
                onModsChange(mods.copy(alt = cycleModLatch(mods.alt)))
            }
            ModChip("SHIFT", mods.shift) {
                NativeCore.notifyUserActivity()
                tick()
                onModsChange(mods.copy(shift = cycleModLatch(mods.shift)))
            }
            QuickKeyChip("ESC") { tick(); sendKeyWithMods(EvdevKeys.ESC, mods, onModsChange) }
            QuickKeyChip("TAB") { tick(); sendKeyWithMods(EvdevKeys.TAB, mods, onModsChange) }
            QuickKeyChip("RET") {
                tick()
                val mask = mods.toBitmask()
                sendKeyWithMods(EvdevKeys.ENTER, mods, onModsChange)
                onLiveTextChange?.invoke(
                    if (mask == 0 || mask == ModBits.LSHIFT) liveText.insertAtCursor("\n")
                    else liveText.markDesynced(),
                )
            }
            QuickKeyChip("BKSP") {
                tick()
                val hasMods = mods.anyActive()
                sendKeyWithMods(EvdevKeys.BACKSPACE, mods, onModsChange)
                onLiveTextChange?.invoke(
                    if (!hasMods) liveText.backspaceAtCursor() else liveText.markDesynced(),
                )
            }
            QuickKeyChip("←") {
                tick()
                val hasMods = mods.anyActive()
                sendKeyWithMods(EvdevKeys.LEFT, mods, onModsChange)
                onLiveTextChange?.invoke(
                    if (!hasMods) liveText.moveCursorLeft() else liveText.markDesynced(),
                )
            }
            QuickKeyChip("↓") {
                tick()
                sendKeyWithMods(EvdevKeys.DOWN, mods, onModsChange)
                onLiveTextChange?.invoke(liveText.markDesynced())
            }
            QuickKeyChip("↑") {
                tick()
                sendKeyWithMods(EvdevKeys.UP, mods, onModsChange)
                onLiveTextChange?.invoke(liveText.markDesynced())
            }
            QuickKeyChip("→") {
                tick()
                val hasMods = mods.anyActive()
                sendKeyWithMods(EvdevKeys.RIGHT, mods, onModsChange)
                onLiveTextChange?.invoke(
                    if (!hasMods) liveText.moveCursorRight() else liveText.markDesynced(),
                )
            }
            Spacer(Modifier.width(4.dp))
        }
    }
}

@Composable
fun ModChip(label: String, state: ModLatch, onClick: () -> Unit) {
    val bg = when (state) {
        ModLatch.OFF -> CeVColors.SurfaceCard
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
        modifier = Modifier
            .height(36.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = if (state == ModLatch.LOCKED) "$label*" else label,
            color = fg,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 11.sp,
        )
    }
}

@Composable
private fun QuickKeyChip(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(36.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(CeVColors.SurfaceElevated)
            .border(1.dp, CeVColors.Border, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = CeVColors.TextPrimary,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            fontSize = 11.sp,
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
    val echoScroll = rememberScrollState()

    val currentMods by rememberUpdatedState(mods)
    val currentOnModsChange by rememberUpdatedState(onModsChange)
    val currentLiveText by rememberUpdatedState(liveText)
    val currentOnLiveTextChange by rememberUpdatedState(onLiveTextChange)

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
            NativeCore.moveTextCursor(delta)
        }
        currentOnLiveTextChange(curState.copy(cursor = clampedTarget, statusNote = null))
    }

    fun dispatchLiveText(delta: String) {
        val activeMods = currentMods
        val normalized = delta.replace("\r\n", "\n").replace('\r', '\n')
        if (normalized == "\n") {
            val mask = activeMods.toBitmask()
            sendKeyWithMods(EvdevKeys.ENTER, activeMods, currentOnModsChange)
            if (mask == 0 || mask == ModBits.LSHIFT) {
                appendEcho("\n")
            } else {
                currentOnLiveTextChange(currentLiveText.markDesynced())
            }
            return
        }
        if (normalized.length == 1 && activeMods.anyActive()) {
            val mapped = asciiCharToEvdev(normalized[0])
            if (mapped != null) {
                val (code, charShift) = mapped
                val extra = if (charShift) ModBits.LSHIFT else 0
                val nonShiftMods = activeMods.ctrl != ModLatch.OFF ||
                    activeMods.alt != ModLatch.OFF ||
                    activeMods.meta != ModLatch.OFF
                sendKeyWithMods(code, activeMods, currentOnModsChange, extraMods = extra)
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
        NativeCore.sendText(normalized)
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

    LaunchedEffect(autoFocus) {
        if (autoFocus) {
            focusRequester.requestFocus()
            keyboardController?.show()
        }
    }

    // Single unified input bar (tappable cursor, desync indicator, PULL + CLR)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .heightIn(min = 46.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(CeVColors.SurfaceCard)
            .border(
                1.dp,
                when {
                    liveText.desynced -> CeVColors.Amber
                    isFocused -> CeVColors.Amber
                    else -> CeVColors.AmberStroke
                },
                RoundedCornerShape(12.dp),
            )
            .clickable {
                NativeCore.notifyUserActivity()
                focusRequester.requestFocus()
                keyboardController?.show()
            }
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .height(32.dp)
                .clip(RoundedCornerShape(7.dp))
                .background(if (liveMode) CeVColors.AmberSubtle else CeVColors.SurfaceElevated)
                .border(1.dp, if (liveMode) CeVColors.Amber else CeVColors.Border, RoundedCornerShape(7.dp))
                .clickable {
                    liveMode = !liveMode
                    fieldValue = if (liveMode) {
                        TextFieldValue(" ", TextRange(1))
                    } else {
                        TextFieldValue("", TextRange(0))
                    }
                }
                .padding(horizontal = 9.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (liveMode) "LIVE" else "LINE",
                color = if (liveMode) CeVColors.Amber else CeVColors.TextSecondary,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 10.sp,
            )
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .onSizeChanged { viewportWidthPx = it.width },
            contentAlignment = Alignment.CenterStart,
        ) {
            BasicTextField(
                value = fieldValue,
                onValueChange = { next ->
                    if (!liveMode) {
                        fieldValue = next
                        return@BasicTextField
                    }
                    val txt = next.text
                    if (txt.isEmpty()) {
                        popEcho()
                        sendKeyWithMods(EvdevKeys.BACKSPACE, currentMods, currentOnModsChange)
                    } else if (txt.startsWith(" ") && txt.length > 1) {
                        dispatchLiveText(txt.substring(1))
                    } else if (txt.endsWith(" ") && txt.length > 1) {
                        dispatchLiveText(txt.dropLast(1))
                    } else if (txt != " ") {
                        dispatchLiveText(txt)
                    }
                    fieldValue = TextFieldValue(" ", TextRange(1))
                },
                textStyle = TextStyle(
                    color = CeVColors.TextPrimary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                ),
                cursorBrush = SolidColor(CeVColors.Amber),
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = if (liveMode) ImeAction.None else ImeAction.Send),
                keyboardActions = KeyboardActions(
                    onSend = {
                        if (!liveMode && fieldValue.text.isNotEmpty()) {
                            NativeCore.sendText(fieldValue.text)
                            fieldValue = TextFieldValue("", TextRange(0))
                        }
                    },
                ),
                modifier = Modifier
                    .then(if (liveMode) Modifier.matchParentSize().alpha(0f) else Modifier.fillMaxWidth())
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
                                    sendKeyWithMods(mappedEvdev, activeMods, currentOnModsChange)
                                }
                                true
                            } else {
                                NativeCore.sendAndroidKey(native.keyCode, state)
                            }
                        } else {
                            false
                        }
                    },
            )

            if (liveMode) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(echoScroll)
                        .pointerInput(Unit) {
                            detectTapGestures {
                                NativeCore.notifyUserActivity()
                                focusRequester.requestFocus()
                                keyboardController?.show()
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
                                        focusRequester.requestFocus()
                                        keyboardController?.show()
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
                    .height(32.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(if (liveText.desynced) CeVColors.AmberSubtle else CeVColors.SurfaceElevated)
                    .border(
                        1.dp,
                        if (liveText.desynced) CeVColors.Amber else CeVColors.Border,
                        RoundedCornerShape(7.dp),
                    )
                    .clickable {
                        NativeCore.pullText()
                        focusRequester.requestFocus()
                        keyboardController?.show()
                    }
                    .padding(horizontal = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (liveText.desynced) "SYNC" else "PULL",
                    color = if (liveText.desynced) CeVColors.Amber else CeVColors.TextSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.sp,
                )
            }
        }

        if (liveMode && (liveText.text.isNotEmpty() || liveText.statusNote != null)) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(CeVColors.SurfaceElevated)
                    .border(1.dp, CeVColors.Border, RoundedCornerShape(7.dp))
                    .clickable { onLiveTextChange(LiveTextState()) },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = CeVIcons.Close,
                    contentDescription = "Clear preview",
                    tint = CeVColors.TextSecondary,
                    modifier = Modifier.size(14.dp),
                )
            }
        } else if (!liveMode) {
            Box(
                modifier = Modifier
                    .height(32.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(CeVColors.Amber)
                    .clickable {
                        if (fieldValue.text.isNotEmpty()) {
                            NativeCore.sendText(fieldValue.text)
                            fieldValue = TextFieldValue("", TextRange(0))
                        } else {
                            sendKeyWithMods(EvdevKeys.ENTER, currentMods, currentOnModsChange)
                        }
                    }
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = CeVIcons.Send,
                    contentDescription = "Send",
                    tint = CeVColors.BgApp,
                    modifier = Modifier.size(15.dp),
                )
            }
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
