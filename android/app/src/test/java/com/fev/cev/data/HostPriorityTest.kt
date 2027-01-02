package com.fev.cev.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostPriorityTest {
    private fun subnet24(a: Int, b: Int, c: Int): Pair<Int, Int> {
        val net = (a shl 24) or (b shl 16) or (c shl 8)
        return net to -256
    }

    @Test
    fun classifiesLanAndTailscaleIps() {
        assertTrue(isTailscaleIp("100.123.255.36"))
        assertTrue(isTailscaleIp("100.64.0.1"))
        assertFalse(isTailscaleIp("100.63.255.255"))
        assertFalse(isTailscaleIp("192.168.1.120"))

        assertTrue(isLanPrivateIp("192.168.1.120"))
        assertTrue(isLanPrivateIp("10.0.0.5"))
        assertTrue(isLanPrivateIp("172.16.1.2"))
        assertFalse(isLanPrivateIp("172.32.0.1"))
        assertFalse(isLanPrivateIp("100.123.255.36"))
    }

    @Test
    fun prioritizesLanOverTailscaleEvenWhenTailscaleIsFirst() {
        val ordered = orderHostCandidates(
            listOf("100.123.255.36", "192.168.1.120"),
            emptyList(),
        )
        assertEquals(listOf("192.168.1.120", "100.123.255.36"), ordered)
    }

    @Test
    fun prefersSameSubnetLanThenOtherLanThenTailscaleThenLoopback() {
        val ordered = orderHostCandidates(
            listOf("127.0.0.1", "100.91.156.92", "10.0.0.8", "192.168.1.120", "192.168.1.120"),
            listOf(subnet24(192, 168, 1)),
        )
        assertEquals(
            listOf("192.168.1.120", "10.0.0.8", "100.91.156.92", "127.0.0.1"),
            ordered,
        )
    }
}
