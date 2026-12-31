package com.optech.safedrivebridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 시동을 끈 뒤에만 끝나고, 주행 중 잠깐 끊긴 것으로는 끝나지 않아야 한다 */
class CarDisconnectExitTimerTest {
    private val baseMs = 1_000_000L

    private fun isExitedWithin(
        seconds: Int,
        exitTimer: CarDisconnectExitTimer = CarDisconnectExitTimer(),
        hasCarData: Boolean = true,
        speedKph: Double? = 0.0,
        isOptechDriving: Boolean = false,
        isAppScreenOpen: Boolean = false
    ): Boolean = (0..seconds).any { second ->
        exitTimer.shouldExit(
            nowMs           = baseMs + second * 1000L,
            carDataSilentMs = if (hasCarData) second * 1000L else null,
            vehicleSpeedKph = speedKph,
            isOptechDriving = isOptechDriving,
            isAppScreenOpen = isAppScreenOpen
        )
    }

    @Test
    fun parkedAndCarOff_exitsAfterAboutOneMinute() {
        assertFalse(isExitedWithin(62))
        assertTrue(isExitedWithin(63))
        assertTrue(isExitedWithin(63, speedKph = null))
    }

    @Test
    fun staysOnWhenDrivingOrWatchingScreenOrNoCarData() {
        assertFalse(isExitedWithin(600, speedKph = 40.0))
        assertFalse(isExitedWithin(600, isOptechDriving = true))
        assertFalse(isExitedWithin(600, isAppScreenOpen = true))
        assertFalse(isExitedWithin(600, hasCarData = false))
    }

    @Test
    fun carDataComesBack_startsOver() {
        val exitTimer = CarDisconnectExitTimer()
        assertFalse(isExitedWithin(50, exitTimer))
        assertFalse(exitTimer.shouldExit(baseMs + 51_000L, 200L, 0.0, isOptechDriving = false, isAppScreenOpen = false))
        assertFalse(exitTimer.shouldExit(baseMs + 70_000L, 19_000L, 0.0, isOptechDriving = false, isAppScreenOpen = false))
    }
}
