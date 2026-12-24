package com.fev.cev.ui.screens

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CouchStateTest {
    @Test fun niriUsesPhonePreviewWithoutChangingOutput() {
        state.attach()
        state.receive(buildJsonObject {
            put("kind", "couch"); put("op", "status"); put("desk", 100); put("scale",225)
            put("active", true); put("panLens",true); put("magnifier",false); put("lens",true)
        })
        state.held = true; state.zoom(8)
        assertTrue(state.lens && state.panLens); assertEquals(2, state.level)
        state.pinchBy(480); assertEquals(4, state.level)
        state.release(); assertFalse(state.lens); assertTrue(state.active)
        state.detach(); assertEquals(listOf("cev.couch.status"), output)
    }
    private val output = mutableListOf<String>()
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val state = CouchState(scope) { output.add(it) }
    private fun ack(n: Int) = state.receive(buildJsonObject {
        put("kind", "couch"); put("op", "zoom:$n"); put("zoom", n)
    })
    @Test fun releaseOvertakesUnconfirmedPinch() {
        state.attach(); state.held = true; state.zoom(8); state.pinchBy(240)
        assertEquals(10, state.steps)
        state.release(); ack(8); ack(0)
        assertEquals(listOf("cev.couch.status", "cev.couch.zoom:8", "cev.couch.zoom:0"), output)
        assertFalse(state.zooming); assertEquals(1f, state.gain, 0f); state.detach()
    }
    @Test fun lockedPinchIsCoalescedAndCancelledOnExit() {
        state.attach(); state.locked = true; state.zoom(8); ack(8)
        state.pinchBy(120); state.pinchBy(120); state.pinchBy(240); ack(9)
        assertEquals("cev.couch.zoom:12", output.last())
        state.lens = true; state.detach(); ack(12)
        assertEquals("cev.couch.zoom:0", output.last()); assertFalse(state.lens); assertFalse(state.zooming)
    }
    @Test fun activeDesktopOnlyChangesGainAfterConfirmation() {
        state.attach()
        fun report(active: Boolean) = state.receive(buildJsonObject {
            put("kind", "couch"); put("op", "status"); put("desk", 175)
            put("scale", if (active) 200 else 175); put("active", active)
        })
        report(false); assertEquals(200, state.target); state.query("on:200")
        assertEquals(1f, state.gain, 0f); report(true); assertEquals(.75f, state.gain, 0f)
        state.detach(); assertFalse(output.contains("cev.couch.desk"))
    }
}
