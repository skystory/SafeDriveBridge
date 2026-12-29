package com.optech.safedrivebridge

import com.optech.safedrivebridge.TmapLocationSourceSelector.FeedTransition
import com.optech.safedrivebridge.TmapLocationSourceSelector.PhoneLocationDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TmapLocationSourceSelectorTest {

    /** 차량 위치를 넣는 상태로 만든다 (시작 1초 → 3초 넘게 폰 GPS 없음) */
    private fun feedingSelector(): TmapLocationSourceSelector {
        val selector = TmapLocationSourceSelector()
        selector.onTick(1_000, hasFreshCarGpsFix = true)
        selector.onTick(5_000, hasFreshCarGpsFix = true)
        assertTrue(selector.isFeedingCarLocation)
        return selector
    }

    /** 시작 직후 3초는 폰 GPS 를 기다리고, 그래도 없으면 차량 위치를 넣는다 */
    @Test
    fun startsFeedingCarAfterStartupGraceWithoutPhoneGps() {
        val selector = TmapLocationSourceSelector()
        assertFalse(selector.onTick(1_000, hasFreshCarGpsFix = true).shouldFeedCarLocation)
        assertFalse(selector.onTick(4_000, hasFreshCarGpsFix = true).shouldFeedCarLocation)
        val startResult = selector.onTick(4_001, hasFreshCarGpsFix = true)
        assertTrue(startResult.shouldFeedCarLocation)
        assertEquals(FeedTransition.STARTED, startResult.transition)
        val nextResult = selector.onTick(5_001, hasFreshCarGpsFix = true)
        assertTrue(nextResult.shouldFeedCarLocation)
        assertNull(nextResult.transition)
    }

    @Test
    fun goodPhoneGpsKeepsTmapOnPhone() {
        val selector = TmapLocationSourceSelector()
        for (nowMs in 1_000L..10_000L step 1_000L) {
            assertEquals(PhoneLocationDecision.FORWARD, selector.onPhoneLocation("gps", 5f, 100, nowMs))
            assertFalse(selector.onTick(nowMs, hasFreshCarGpsFix = true).shouldFeedCarLocation)
        }
    }

    /** 차량 위치를 넣는 중에는 폰 위치를 버리고, 쓸 만한 폰 GPS 가 3번 이어서 와야 돌아간다 */
    @Test
    fun returnsToPhoneOnlyAfterThreeGoodFixesInARow() {
        val selector = feedingSelector()
        assertEquals(PhoneLocationDecision.DROP, selector.onPhoneLocation("gps", 250f, 100, 5_500))
        assertEquals(PhoneLocationDecision.DROP, selector.onPhoneLocation("fused", 20f, 100, 5_600))
        assertEquals(PhoneLocationDecision.DROP, selector.onPhoneLocation("gps", 12f, 100, 6_000))
        assertEquals(PhoneLocationDecision.DROP, selector.onPhoneLocation("gps", 12f, 100, 7_000))
        assertTrue(selector.isFeedingCarLocation)
        assertEquals(PhoneLocationDecision.FORWARD, selector.onPhoneLocation("gps", 12f, 100, 8_000))
        assertFalse(selector.isFeedingCarLocation)
        val stopResult = selector.onTick(8_500, true)
        assertEquals(FeedTransition.STOPPED_PHONE_GPS_BACK, stopResult.transition)
        assertEquals(3_000L, stopResult.feedDurationMs)
        assertFalse(selector.onTick(9_000, true).shouldFeedCarLocation)
    }

    /** 지하에서 가끔 한 번씩 잡히는 폰 GPS(6초 간격)로는 돌아가지 않는다 (번갈아 바뀜 방지) */
    @Test
    fun sporadicGoodFixesDoNotFlipBack() {
        val selector = feedingSelector()
        for (nowMs in 6_000L..60_000L step 6_000L) {
            assertEquals(PhoneLocationDecision.DROP, selector.onPhoneLocation("gps", 25f, 100, nowMs))
            assertTrue(selector.onTick(nowMs + 500, true).shouldFeedCarLocation)
        }
    }

    /** 마지막으로 알던 위치(잡은 지 오래된 위치)는 쓸 만한 위치로 세지 않는다 */
    @Test
    fun staleLastKnownFixIsNotGood() {
        val selector = feedingSelector()
        repeat(5) { index ->
            assertEquals(
                PhoneLocationDecision.DROP,
                selector.onPhoneLocation("gps", 5f, fixAgeMs = 30_000, nowMs = 6_000L + index * 1_000L)
            )
        }
        assertTrue(selector.isFeedingCarLocation)
    }

    @Test
    fun stopsWhenCarGpsIsLost() {
        val selector = feedingSelector()
        val stopResult = selector.onTick(8_000, hasFreshCarGpsFix = false)
        assertFalse(stopResult.shouldFeedCarLocation)
        assertEquals(FeedTransition.STOPPED_CAR_GPS_LOST, stopResult.transition)
        assertEquals(PhoneLocationDecision.FORWARD, selector.onPhoneLocation("fused", 40f, 100, 8_100))
    }

    /** 차량 위치를 안 넣는 중에는 폰 위치를 모두 그대로 넘긴다 (Tmap 기본 동작과 같게) */
    @Test
    fun forwardsAllPhoneLocationsWhenNotFeeding() {
        val selector = TmapLocationSourceSelector()
        assertEquals(PhoneLocationDecision.FORWARD, selector.onPhoneLocation("gps", 250f, 100, 1_000))
        assertEquals(PhoneLocationDecision.FORWARD, selector.onPhoneLocation("fused", 40f, null, 1_000))
        assertEquals(PhoneLocationDecision.FORWARD, selector.onPhoneLocation(null, null, null, 1_000))
    }
}
