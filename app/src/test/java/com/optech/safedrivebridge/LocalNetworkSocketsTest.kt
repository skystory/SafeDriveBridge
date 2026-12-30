package com.optech.safedrivebridge

import org.junit.Assert.assertEquals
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

    /** 차량 Wi-Fi(헤드유닛)와 폰 핫스팟(OPTECH) 대역 구분 (ACK 경로 찾기에도 쓰임) */
    @Test
    fun carWifiSubnet_isSeparatedFromHotspot() {
        assertTrue(LocalNetworkSockets.isSameSubnet(ip(192, 168, 0, 164), ip(192, 168, 0, 1), 24))
        assertFalse(LocalNetworkSockets.isSameSubnet(ip(10, 157, 75, 4), ip(192, 168, 0, 1), 24))
    }

    /** 삼성 등은 핫스팟(swlan0)을 Wi-Fi 네트워크로 알려도 이름으로 핫스팟을 가려낸다 */
    @Test
    fun hotspotInterfaceName_isDetected() {
        assertTrue(LocalNetworkSockets.isHotspotInterfaceName("swlan0"))
        assertTrue(LocalNetworkSockets.isHotspotInterfaceName("ap0"))
        assertTrue(LocalNetworkSockets.isHotspotInterfaceName("softap1"))
        assertFalse(LocalNetworkSockets.isHotspotInterfaceName("wlan0"))
        assertFalse(LocalNetworkSockets.isHotspotInterfaceName("wlan1"))
        assertFalse(LocalNetworkSockets.isHotspotInterfaceName("rmnet_data1"))
        assertFalse(LocalNetworkSockets.isHotspotInterfaceName("apn0x"))
    }

    /** 192.168.49.x 는 Wi-Fi Direct 대역이라 Wi-Fi·핫스팟 대신 Direct 로 보여 준다 */
    @Test
    fun wifiDirectIp_isShownAsDirect() {
        assertEquals("Direct", LocalNetworkSockets.networkTypeLabel("192.168.49.23", isHotspot = false))
        assertEquals("Direct", LocalNetworkSockets.networkTypeLabel("192.168.49.1", isHotspot = true))
        assertEquals("Wi-Fi", LocalNetworkSockets.networkTypeLabel("192.168.4.90", isHotspot = false))
        assertEquals("Wi-Fi", LocalNetworkSockets.networkTypeLabel("192.168.0.49", isHotspot = false))
        assertEquals("핫스팟", LocalNetworkSockets.networkTypeLabel("192.168.43.1", isHotspot = true))
    }
}
