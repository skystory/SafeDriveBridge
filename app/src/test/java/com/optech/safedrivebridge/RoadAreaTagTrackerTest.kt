package com.optech.safedrivebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 터널·지하차도 표시는 마지막 감지 뒤 3초 유지 (입구·출구 깜빡임 방지) */
class RoadAreaTagTrackerTest {
    private val gpsGood = 2
    private val gpsUnderpass = 4
    private val gpsTunnel = 3

    @Test
    fun oneSecondUnderpass_isHeldForThreeSeconds() {
        val tracker = RoadAreaTagTracker()
        assertNull(tracker.update(gpsGood, 0L))
        assertEquals("[지하차도]", tracker.update(gpsUnderpass, 1_000L))
        assertEquals("[지하차도]", tracker.update(gpsGood, 2_000L))
        assertEquals("[지하차도]", tracker.update(gpsGood, 3_999L))
        assertNull(tracker.update(gpsGood, 4_000L))
    }

    @Test
    fun flickeringUnderpass_staysShown() {
        val tracker = RoadAreaTagTracker()
        // 2026-12-23 20:56:47~20:57:00 실차 로그: 4 → 2 → 4 (11초) → 2
        assertEquals("[지하차도]", tracker.update(gpsUnderpass, 0L))
        assertEquals("[지하차도]", tracker.update(gpsGood, 10L))
        assertEquals("[지하차도]", tracker.update(gpsUnderpass, 2_000L))
        assertEquals("[지하차도]", tracker.update(gpsUnderpass, 13_000L))
        assertEquals("[지하차도]", tracker.update(gpsGood, 13_100L))
        assertNull(tracker.update(gpsGood, 16_000L))
    }

    @Test
    fun latestAreaWins() {
        val tracker = RoadAreaTagTracker()
        tracker.update(gpsUnderpass, 0L)
        assertEquals("[터널]", tracker.update(gpsTunnel, 500L))
    }
}
