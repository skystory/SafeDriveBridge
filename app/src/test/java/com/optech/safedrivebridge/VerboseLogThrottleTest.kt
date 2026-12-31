package com.optech.safedrivebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VerboseLogThrottleTest {
    @Test
    fun sameContent_isLoggedOnlyAtInterval() {
        val logThrottle = VerboseLogThrottle()
        assertTrue(logThrottle.shouldLog("A", 1_000_000L, 10_000L))
        assertFalse(logThrottle.shouldLog("A", 1_009_000L, 10_000L))
        assertTrue(logThrottle.shouldLog("A", 1_010_000L, 10_000L))
        assertTrue(logThrottle.shouldLog("B", 1_011_000L, 10_000L))
    }

    @Test
    fun zeroInterval_logsEveryTime() {
        val logThrottle = VerboseLogThrottle()
        assertTrue(logThrottle.shouldLog("A", 1_000_000L, 0L))
        assertTrue(logThrottle.shouldLog("A", 1_000_000L, 0L))
    }

    @Test
    fun jsonKey_ignoresDistanceButNotCameraOrLimit() {
        fun payload(carrotIndex: Int, cameraDist: Int, speedLimit: Int) =
            """{"carrotIndex":$carrotIndex,"nSdiType":1,"nSdiDist":$cameraDist,"nSdiSpeedLimit":$speedLimit}"""
        val firstKey = VerboseLogThrottle.jsonContentKey(payload(1, 300, 50))
        assertEquals(firstKey, VerboseLogThrottle.jsonContentKey(payload(2, 280, 50)))
        assertNotEquals(firstKey, VerboseLogThrottle.jsonContentKey(payload(2, 280, 60)))
    }
}
