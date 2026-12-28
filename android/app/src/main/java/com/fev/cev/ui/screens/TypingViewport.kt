package com.fev.cev.ui.screens

/** State is scoped to one desktop viewer; no text contents are retained. */
internal class TypingViewport {
    data class View(val scale: Float, val x: Float, val y: Float)
    data class Point(val x: Float, val y: Float)
    private var tap: Pair<Point, Long>? = null
    private var previous: View? = null
    private var nonEmpty = false
    private var enterAt: Long? = null
    var suppressed = false
        private set

    fun tap(point: Point, now: Long) { tap = point to now }
    fun focus(active: Boolean, now: Long): Point? {
        nonEmpty = false
        enterAt = null
        suppressed = false
        if (!active) { tap = null; return null }
        val candidate = tap
        tap = null
        return candidate?.takeIf { now >= it.second && now - it.second <= 1500 }?.first
    }
    fun enter(now: Long, unmodified: Boolean) { enterAt = if (unmodified && nonEmpty) now else null }
    fun edit() { enterAt = null }
    fun content(empty: Boolean, now: Long): Boolean {
        val submitted = enterAt
        val cleared = empty && nonEmpty && submitted != null && now >= submitted && now - submitted <= 2500
        nonEmpty = !empty
        if (empty) enterAt = null
        if (cleared) suppressed = true
        return cleared
    }
    fun begin(view: View) { if (previous == null) previous = view }
    fun savedView(): View? = previous
    fun finishRestore() { previous = null }
    fun reset() { tap = null; previous = null; nonEmpty = false; enterAt = null; suppressed = false }
}

internal fun typingTarget(anchor: TypingViewport.Point, width: Float, height: Float, frameW: Float, frameH: Float, ime: Float): TypingViewport.View? {
    if (width <= 0 || height <= 0 || frameW <= 0 || frameH <= 0 || ime <= 0 || ime >= height) return null
    val visible = height - ime
    val scale = (height / visible).coerceIn(1.15f, 2f)
    val targetX = width / 2f + anchor.x - frameW / 2f
    val targetY = visible * 0.45f
    val x = (targetX - width / 2f - scale * (anchor.x - frameW / 2f)).coerceIn(-frameW * (scale - 1f) / 2f, frameW * (scale - 1f) / 2f)
    val y = (targetY - height / 2f - scale * (anchor.y - frameH / 2f)).coerceIn(-frameH * (scale - 1f) / 2f, frameH * (scale - 1f) / 2f)
    return TypingViewport.View(scale, x, y)
}
