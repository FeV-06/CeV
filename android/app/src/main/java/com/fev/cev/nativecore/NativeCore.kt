package com.fev.cev.nativecore

import android.os.SystemClock

object NativeCore {
    init {
        System.loadLibrary("cev_core")
    }

    @Volatile
    var lastActivityElapsedMs: Long = SystemClock.elapsedRealtime()
        private set

    @Volatile
    var onUserActivity: (() -> Unit)? = null

    fun notifyUserActivity() {
        lastActivityElapsedMs = SystemClock.elapsedRealtime()
        onUserActivity?.invoke()
    }

    external fun nativeConnect(
        host: String,
        port: Int,
        pskHex: String,
        tcpOnly: Boolean,
        clientName: String,
    ): String

    external fun nativeDisconnect()
    external fun nativeDisconnectIdle()
    external fun nativeSetAutoQueue(enabled: Boolean)
    external fun nativeClearPendingActions()
    external fun nativeWakeEventPoller()
    external fun nativeIsConnected(): Boolean
    external fun nativeDiscover(timeoutMs: Int, extraBroadcasts: String): String
    external fun nativePairWithPin(host: String, port: Int, pin: String): String
    external fun nativePollEvent(timeoutMs: Int): String?
    external fun nativePollVideo(timeoutMs: Int): ByteArray?

    external fun nativeSendMouseDelta(dxQ4: Int, dyQ4: Int)
    external fun nativeSendScroll(dxHi: Int, dyHi: Int)
    external fun nativeSendMouseButton(button: Int, pressed: Boolean)
    external fun nativeSendKey(evdevCode: Int, state: Int)
    external fun nativeSendAndroidKey(androidKeycode: Int, state: Int): Boolean
    external fun nativeSendCombo(mods: Int, code1: Int, code2: Int)
    external fun nativeSendText(text: String)
    external fun nativeSendNiriAction(actionId: Int, argI32: Int, argStr: String)
    external fun nativeSendMacro(name: String)
    external fun nativeSendMediaControl(cmd: Int, value: Int)
    external fun nativeCenterCursor()
    external fun nativeMoveTextCursor(delta: Int)
    external fun nativePullText()
    external fun nativeSendClientState(active: Boolean)
    external fun nativeSendPinchZoom(deltaHi: Int, phase: Int)
    external fun nativeSendTouch(phase: Int, slot: Int, x: Int, y: Int)
    external fun nativeProbeTcp()
    external fun nativeReleaseAll()
    external fun nativePing()

    fun sendMouseDelta(dxQ4: Int, dyQ4: Int) {
        notifyUserActivity()
        nativeSendMouseDelta(dxQ4, dyQ4)
    }

    fun sendScroll(dxHi: Int, dyHi: Int) {
        notifyUserActivity()
        nativeSendScroll(dxHi, dyHi)
    }

    fun sendMouseButton(button: Int, pressed: Boolean) {
        notifyUserActivity()
        nativeSendMouseButton(button, pressed)
    }

    fun sendKey(evdevCode: Int, state: Int) {
        notifyUserActivity()
        nativeSendKey(evdevCode, state)
    }

    fun sendAndroidKey(androidKeycode: Int, state: Int): Boolean {
        notifyUserActivity()
        return nativeSendAndroidKey(androidKeycode, state)
    }

    fun sendCombo(mods: Int, code1: Int, code2: Int) {
        notifyUserActivity()
        nativeSendCombo(mods, code1, code2)
    }

    fun sendText(text: String) {
        notifyUserActivity()
        nativeSendText(text)
    }

    fun sendNiriAction(actionId: Int, argI32: Int, argStr: String) {
        notifyUserActivity()
        nativeSendNiriAction(actionId, argI32, argStr)
    }

    fun sendMacro(name: String) {
        notifyUserActivity()
        nativeSendMacro(name)
    }

    fun sendMediaControl(cmd: Int, value: Int) {
        notifyUserActivity()
        nativeSendMediaControl(cmd, value)
    }

    fun centerCursor() {
        notifyUserActivity()
        nativeCenterCursor()
    }

    fun moveTextCursor(delta: Int) {
        notifyUserActivity()
        nativeMoveTextCursor(delta)
    }

    fun pullText() {
        notifyUserActivity()
        nativePullText()
    }

    fun sendPinchZoom(deltaHi: Int, phase: Int) {
        notifyUserActivity()
        nativeSendPinchZoom(deltaHi, phase)
    }

    // Dedicated touch sender: moves are coalesced per slot (latest position wins), while
    // down/up/cancel stay ordered. Keeps JNI + socket work off the Compose/UI thread.
    private val touchLock = Any()
    private val touchPending = LongArray(10) { -1L }
    private var touchDrainQueued = false
    private val touchHandler by lazy {
        val t = android.os.HandlerThread("cev-touch", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY)
        t.start()
        android.os.Handler(t.looper)
    }
    private val touchDrain = Runnable {
        val moves = ArrayList<Long>(10)
        synchronized(touchLock) {
            touchDrainQueued = false
            for (slot in 0 until 10) {
                val packed = touchPending[slot]
                if (packed >= 0L) {
                    touchPending[slot] = -1L
                    moves.add((slot.toLong() shl 40) or packed)
                }
            }
        }
        for (m in moves) {
            val slot = (m ushr 40).toInt()
            val packed = m and 0xFFFFFFFFFFL
            nativeSendTouch(1, slot, ((packed ushr 32) and 0xFFFF).toInt(), (packed and 0xFFFF).toInt())
        }
    }

    fun sendTouch(phase: Int, slot: Int, x: Int, y: Int) {
        notifyUserActivity()
        if (phase == 1) {
            synchronized(touchLock) {
                touchPending[slot.coerceIn(0, 9)] =
                    (x.coerceIn(0, 65535).toLong() shl 32) or y.coerceIn(0, 65535).toLong()
                if (!touchDrainQueued) {
                    touchDrainQueued = true
                    touchHandler.post(touchDrain)
                }
            }
        } else {
            touchHandler.post { nativeSendTouch(phase, slot, x, y) }
        }
    }
}

object PinchPhase {
    const val STEP = 0
    const val START = 1
    const val END = 2
}

object MouseBtn {
    const val LEFT = 0
    const val RIGHT = 1
    const val MIDDLE = 2
    const val SIDE = 3
    const val EXTRA = 4
}

object MediaCmds {
    const val PLAY_PAUSE = 1
    const val NEXT = 2
    const val PREV = 3
    const val MUTE_TOGGLE = 4
    const val MIC_MUTE_TOGGLE = 5
    const val SET_VOLUME = 6
    const val VOL_UP = 7
    const val VOL_DOWN = 8
}

object ModBits {
    const val LCTRL = 1 shl 0
    const val LSHIFT = 1 shl 1
    const val LALT = 1 shl 2
    const val LMETA = 1 shl 3
}

object EvdevKeys {
    const val ESC = 1
    const val K1 = 2
    const val K2 = 3
    const val K3 = 4
    const val K4 = 5
    const val K5 = 6
    const val K6 = 7
    const val K7 = 8
    const val K8 = 9
    const val K9 = 10
    const val K0 = 11
    const val MINUS = 12
    const val EQUAL = 13
    const val BACKSPACE = 14
    const val TAB = 15
    const val Q = 16
    const val W = 17
    const val E = 18
    const val R = 19
    const val T = 20
    const val Y = 21
    const val U = 22
    const val I = 23
    const val O = 24
    const val P = 25
    const val LEFTBRACE = 26
    const val RIGHTBRACE = 27
    const val ENTER = 28
    const val LEFTCTRL = 29
    const val A = 30
    const val S = 31
    const val D = 32
    const val F = 33
    const val G = 34
    const val H = 35
    const val J = 36
    const val K = 37
    const val L = 38
    const val SEMICOLON = 39
    const val APOSTROPHE = 40
    const val GRAVE = 41
    const val LEFTSHIFT = 42
    const val BACKSLASH = 43
    const val Z = 44
    const val X = 45
    const val C = 46
    const val V = 47
    const val B = 48
    const val N = 49
    const val M = 50
    const val COMMA = 51
    const val DOT = 52
    const val SLASH = 53
    const val LEFTALT = 56
    const val SPACE = 57
    const val CAPSLOCK = 58
    const val F1 = 59
    const val F2 = 60
    const val F3 = 61
    const val F4 = 62
    const val F5 = 63
    const val F6 = 64
    const val F7 = 65
    const val F8 = 66
    const val F9 = 67
    const val F10 = 68
    const val F11 = 87
    const val F12 = 88
    const val HOME = 102
    const val UP = 103
    const val PAGEUP = 104
    const val LEFT = 105
    const val RIGHT = 106
    const val END = 107
    const val DOWN = 108
    const val PAGEDOWN = 109
    const val INSERT = 110
    const val DELETE = 111
    const val MUTE = 113
    const val VOLUMEDOWN = 114
    const val VOLUMEUP = 115
    const val LEFTMETA = 125
    const val NEXTSONG = 163
    const val PLAYPAUSE = 164
    const val PREVIOUSSONG = 165
    const val PRINT = 210
    const val BRIGHTNESSDOWN = 224
    const val BRIGHTNESSUP = 225
    const val MICMUTE = 248
}

object NiriActions {
    const val TOGGLE_OVERVIEW = 1
    const val OPEN_OVERVIEW = 2
    const val CLOSE_OVERVIEW = 3

    const val FOCUS_COLUMN_LEFT = 10
    const val FOCUS_COLUMN_RIGHT = 11
    const val FOCUS_COLUMN_FIRST = 12
    const val FOCUS_COLUMN_LAST = 13
    const val FOCUS_COLUMN_OR_MONITOR_LEFT = 16
    const val FOCUS_COLUMN_OR_MONITOR_RIGHT = 17
    const val FOCUS_WINDOW_DOWN = 18
    const val FOCUS_WINDOW_UP = 19
    const val FOCUS_WINDOW_PREVIOUS = 20

    const val MOVE_COLUMN_LEFT = 30
    const val MOVE_COLUMN_RIGHT = 31
    const val MOVE_WINDOW_DOWN = 34
    const val MOVE_WINDOW_UP = 35
    const val CONSUME_OR_EXPEL_LEFT = 36
    const val CONSUME_OR_EXPEL_RIGHT = 37
    const val SWAP_WINDOW_LEFT = 40
    const val SWAP_WINDOW_RIGHT = 41
    const val TOGGLE_COLUMN_TABBED = 42
    const val CENTER_COLUMN = 43
    const val CENTER_VISIBLE_COLUMNS = 45

    const val SWITCH_PRESET_COLUMN_WIDTH = 50
    const val SWITCH_PRESET_WINDOW_HEIGHT = 52
    const val MAXIMIZE_COLUMN = 54
    const val FULLSCREEN_WINDOW = 56
    const val TOGGLE_WINDOW_FLOATING = 58
    const val SWITCH_FLOATING_TILING = 59
    const val CLOSE_WINDOW = 60
    const val SET_COLUMN_WIDTH = 61
    const val SET_WINDOW_HEIGHT = 62
    const val EXPAND_COLUMN = 64

    const val FOCUS_WORKSPACE_UP = 70
    const val FOCUS_WORKSPACE_DOWN = 71
    const val FOCUS_WORKSPACE_PREVIOUS = 72
    const val FOCUS_WORKSPACE_INDEX = 73
    const val FOCUS_WORKSPACE_NAME = 74
    const val MOVE_WINDOW_TO_WORKSPACE_UP = 75
    const val MOVE_WINDOW_TO_WORKSPACE_DOWN = 76
    const val MOVE_COLUMN_TO_WORKSPACE_UP = 78
    const val MOVE_COLUMN_TO_WORKSPACE_DOWN = 79

    const val FOCUS_MONITOR_LEFT = 90
    const val FOCUS_MONITOR_RIGHT = 91
    const val FOCUS_MONITOR_NEXT = 92
    const val MOVE_COLUMN_TO_MONITOR_LEFT = 94
    const val MOVE_COLUMN_TO_MONITOR_RIGHT = 95

    const val SCREENSHOT = 110
    const val SCREENSHOT_SCREEN = 111
    const val SCREENSHOT_WINDOW = 112
    const val POWER_OFF_MONITORS = 113
    const val POWER_ON_MONITORS = 114
    const val SWITCH_LAYOUT_NEXT = 115
    const val SHOW_HOTKEY_OVERLAY = 117
    const val SPAWN_SH = 119
    const val OUTPUT_TRANSFORM = 120

    const val TOGGLE_SPECIAL_WORKSPACE = 121
    const val MOVE_TO_SPECIAL_WORKSPACE = 122
    const val PIN_WINDOW = 123
    const val CYCLE_NEXT_WINDOW = 124
    const val CYCLE_PREV_WINDOW = 125
    const val TOGGLE_SPLIT = 126
}
