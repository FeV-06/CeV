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

internal fun typingTarget(
    anchor: TypingViewport.Point,
    width: Float,
    height: Float,
    frameW: Float,
    frameH: Float,
    ime: Float,
    preferredScale: Float? = null,
): TypingViewport.View? {
    if (width <= 0 || height <= 0 || frameW <= 0 || frameH <= 0 || ime <= 0 || ime >= height) return null
    val visible = (height - ime).coerceAtLeast(height * 0.25f)
    val scale = (preferredScale ?: (height / visible * 0.72f).coerceIn(1.35f, 1.65f)).coerceIn(1f, 3f)
    val targetX = width / 2f + anchor.x - frameW / 2f
    val targetY = visible * 0.45f
    val maxX = (frameW * (scale - 1f) / 2f).coerceAtLeast(0f)
    val x = (targetX - width / 2f - scale * (anchor.x - frameW / 2f)).coerceIn(-maxX, maxX)
    // Allow lifting the frame upward past the symmetric clamp so bottom-of-screen
    // text fields (terminal prompts, chat bars) sit cleanly above the landscape IME.
    // The area vacated below is covered by the soft keyboard anyway.
    val maxPanDown = (frameH * (scale - 1f) / 2f).coerceAtLeast(0f)
    val minPanUp = (visible - height / 2f) - frameH * scale / 2f
    val desiredY = targetY - height / 2f - scale * (anchor.y - frameH / 2f)
    val y = desiredY.coerceIn(minOf(minPanUp, -maxPanDown), maxPanDown)
    return TypingViewport.View(scale, x, y)
}
