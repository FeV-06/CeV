package com.fev.cev.ui.screens

import org.junit.Assert.*
import org.junit.Test

class TypingViewportTest {
    @Test fun recentTapAndSnapshot() {
        val state = TypingViewport()
        val point = TypingViewport.Point(20f, 30f)
        state.tap(point, 100)
        assertEquals(point, state.focus(true, 200))
        val original = TypingViewport.View(1.4f, 10f, -20f)
        state.begin(original)
        state.begin(TypingViewport.View(2f, 2f, 2f))
        assertEquals(original, state.savedView())
        state.finishRestore()
        assertNull(state.savedView())
        state.tap(point, 200)
        assertNull(state.focus(true, 2000))
        assertNull(state.focus(true, 2100))
    }
    @Test fun onlyConfirmedSubmitClearRestores() {
        val state = TypingViewport()
        state.focus(true, 0)
        assertFalse(state.content(true, 1))
        state.content(false, 2)
        state.enter(3, false)
        assertFalse(state.content(true, 4))
        state.content(false, 5)
        state.enter(6, true)
        assertTrue(state.content(true, 7))
        assertTrue(state.suppressed)
        state.focus(true, 8)
        assertFalse(state.suppressed)
        state.content(false, 9)
        state.enter(10, true)
        assertFalse(state.content(true, 3000))
    }
    @Test fun boundedGeometryAndInvalidInsets() {
        assertNull(typingTarget(TypingViewport.Point(0f,0f), 1000f, 500f, 900f, 500f, 500f))
        val target = typingTarget(TypingViewport.Point(0f,0f), 1000f, 500f, 900f, 500f, 200f)!!
        assertTrue(target.scale in 1f..2f)
        assertTrue(kotlin.math.abs(target.x) <= 900f * (target.scale - 1f) / 2f)
        assertTrue(kotlin.math.abs(target.y) <= 500f * (target.scale - 1f) / 2f)
    }
}
