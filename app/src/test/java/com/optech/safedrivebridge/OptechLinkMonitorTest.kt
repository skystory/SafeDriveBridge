package com.optech.safedrivebridge

import com.optech.safedrivebridge.OptechLinkMonitor.LinkEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 이동 중 끊겼을 때만 한 번 알리고, 주차 뒤 OPTECH 가 꺼진 것은 끊김으로 세지 않는다 */
class OptechLinkMonitorTest {
    private val baseMs = 1_000_000L

    /** 1초마다 부르며 나온 알림을 모은다 */
    private fun OptechLinkMonitor.runSeconds(
        fromSecond: Int, untilSecond: Int, lastConfirmedSecond: Int?, isConfirmed: Boolean, speedKph: Double?
    ): List<LinkEvent> = (fromSecond until untilSecond).mapNotNull { second ->
        update(
            nowMs           = baseMs + second * 1000L,
            lastConfirmedMs = lastConfirmedSecond?.let { baseMs + it * 1000L } ?: 0L,
            isConfirmed     = isConfirmed,
            vehicleSpeedKph = speedKph
        )
    }

    @Test
    fun neverConnected_noAlert() {
        val linkMonitor = OptechLinkMonitor()
        assertTrue(linkMonitor.runSeconds(0, 60, null, false, 50.0).isEmpty())
        assertEquals(0, linkMonitor.finish(baseMs + 60_000L).lossCount)
    }

    @Test
    fun lostWhileMoving_alertsOnceThenRecovers() {
        val linkMonitor = OptechLinkMonitor()
        linkMonitor.runSeconds(0, 10, 9, true, 50.0)
        val lossEvents = linkMonitor.runSeconds(10, 40, 9, false, 50.0)
        assertEquals(1, lossEvents.size)
        assertTrue(lossEvents.first() is LinkEvent.LostWhileMoving)
        assertEquals(listOf(LinkEvent.Recovered(31_000L)), linkMonitor.runSeconds(40, 41, 40, true, 50.0))
        val lossStats = linkMonitor.finish(baseMs + 41_000L)
        assertEquals(1, lossStats.lossCount)
        assertEquals(31_000L, lossStats.longestLossMs)
    }

    @Test
    fun lostWhileStopped_alertsOnlyAfterMovingAgain() {
        val linkMonitor = OptechLinkMonitor()
        linkMonitor.runSeconds(0, 10, 9, true, 0.0)
        assertTrue(linkMonitor.runSeconds(10, 60, 9, false, 0.0).isEmpty())
        assertEquals(1, linkMonitor.runSeconds(60, 70, 9, false, 30.0).size)
    }

    @Test
    fun recoveredWhileStopped_countedWithoutAlert() {
        val linkMonitor = OptechLinkMonitor()
        linkMonitor.runSeconds(0, 10, 9, true, 0.0)
        linkMonitor.runSeconds(10, 48, 9, false, null)
        assertNull(linkMonitor.update(baseMs + 48_000L, baseMs + 48_000L, true, 0.0))
        val lossStats = linkMonitor.finish(baseMs + 49_000L)
        assertEquals(1, lossStats.lossCount)
        assertEquals(0L, lossStats.movingLossMs)
    }

    @Test
    fun optechTurnedOffAfterParking_notCounted() {
        val linkMonitor = OptechLinkMonitor()
        linkMonitor.runSeconds(0, 10, 9, true, 0.0)
        linkMonitor.runSeconds(10, 100, 9, false, 0.0)
        assertEquals(0, linkMonitor.finish(baseMs + 100_000L).lossCount)
    }
}
