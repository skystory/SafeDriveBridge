package com.optech.safedrivebridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalNetworkSocketsTest {

    private fun ip(a: Int, b: Int, c: Int, d: Int) = byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte())

    @Test
    fun hotspotSubnet_matchesOptechIp() {
        val hotspotLocalIp = ip(192, 168, 43, 1)
        val optechIp = ip(192, 168, 43, 157)
        assertTrue(LocalNetworkSockets.isSameSubnet(hotspotLocalIp, optechIp, 24))
    }

    @Test
    fun androidAutoWifi_doesNotMatchHotspotOptechIp() {
        val androidAutoWifiLocalIp = ip(192, 168, 1, 23)
        val optechIpOnHotspot = ip(192, 168, 43, 157)
        assertFalse(LocalNetworkSockets.isSameSubnet(androidAutoWifiLocalIp, optechIpOnHotspot, 24))
    }

    @Test
    fun prefixLength_isRespected() {
        assertTrue(LocalNetworkSockets.isSameSubnet(ip(10, 0, 0, 1), ip(10, 0, 255, 9), 16))
        assertFalse(LocalNetworkSockets.isSameSubnet(ip(10, 0, 0, 1), ip(10, 1, 0, 9), 16))
        assertTrue(LocalNetworkSockets.isSameSubnet(ip(172, 20, 10, 1), ip(172, 20, 10, 14), 28))
        assertFalse(LocalNetworkSockets.isSameSubnet(ip(172, 20, 10, 1), ip(172, 20, 10, 17), 28))
        assertFalse(LocalNetworkSockets.isSameSubnet(ip(192, 168, 0, 1), ip(192, 168, 0, 2), 0))
    }
}
