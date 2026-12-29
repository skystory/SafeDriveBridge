package com.optech.safedrivebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HybridSpeedSelectorTest {

    @Test
    fun noCarSpeed_usesTmapThenPhoneGps() {
        val speedSelector = HybridSpeedSelector()
        assertEquals(HybridSpeedSelector.SpeedSource.TMAP, speedSelector.select(60, null, 55.0).source)
        assertEquals(HybridSpeedSelector.SpeedSource.PHONE_GPS, speedSelector.select(null, null, 55.0).source)
        val noSpeed = speedSelector.select(null, null, null)
        assertEquals(HybridSpeedSelector.SpeedSource.NONE, noSpeed.source)
        assertNull(noSpeed.speedKph)
    }

    /** Tmap 속도가 없으면 폰 GPS 보다 차량 차속을 쓴다 */
    @Test
    fun noTmapSpeed_usesCarSpeed() {
        val speedSelection = HybridSpeedSelector().select(null, 62.0, 55.0)
        assertEquals(HybridSpeedSelector.SpeedSource.CAR_NO_TMAP_SPEED, speedSelection.source)
        assertEquals(62.0, speedSelection.speedKph!!, 0.01)
    }

    @Test
    fun smallDifference_keepsTmapSpeed() {
        val speedSelection = HybridSpeedSelector().select(60, 69.0, null)
        assertEquals(HybridSpeedSelector.SpeedSource.TMAP, speedSelection.source)
        assertEquals(60.0, speedSelection.speedKph!!, 0.01)
    }

    /** 10km/h 이상 차이 나면 차량 차속으로 보정하고, 7km/h 이하로 줄어야 Tmap 으로 돌아간다 */
    @Test
    fun largeDifference_correctsWithCarSpeedWithHysteresis() {
        val speedSelector = HybridSpeedSelector()
        assertEquals(HybridSpeedSelector.SpeedSource.CAR_CORRECTION, speedSelector.select(50, 60.0, null).source)
        assertEquals(HybridSpeedSelector.SpeedSource.CAR_CORRECTION, speedSelector.select(52, 60.0, null).source)
        assertEquals(HybridSpeedSelector.SpeedSource.TMAP, speedSelector.select(53, 60.0, null).source)
        assertEquals(HybridSpeedSelector.SpeedSource.TMAP, speedSelector.select(51, 60.0, null).source)
        assertEquals(HybridSpeedSelector.SpeedSource.CAR_CORRECTION, speedSelector.select(70, 60.0, null).source)
    }

    @Test
    fun carSpeedLost_returnsToTmap() {
        val speedSelector = HybridSpeedSelector()
        assertEquals(HybridSpeedSelector.SpeedSource.CAR_CORRECTION, speedSelector.select(40, 60.0, null).source)
        assertEquals(HybridSpeedSelector.SpeedSource.TMAP, speedSelector.select(40, null, null).source)
    }

    /** 차속이 한 번 빠졌다 돌아와도 보정 중이던 상태(7km/h 경계)는 유지된다 */
    @Test
    fun briefCarSpeedGap_keepsCorrectionHysteresis() {
        val speedSelector = HybridSpeedSelector()
        assertEquals(HybridSpeedSelector.SpeedSource.CAR_CORRECTION, speedSelector.select(60, 71.0, null).source)
        assertEquals(HybridSpeedSelector.SpeedSource.TMAP, speedSelector.select(60, null, null).source)
        assertEquals(HybridSpeedSelector.SpeedSource.CAR_NO_TMAP_SPEED, speedSelector.select(null, 69.0, null).source)
        assertEquals(HybridSpeedSelector.SpeedSource.CAR_CORRECTION, speedSelector.select(60, 68.0, null).source)
    }

    @Test
    fun carSourcesShareOneLogGroup() {
        assertEquals(
            HybridSpeedSelector.SpeedSource.CAR_NO_TMAP_SPEED.logGroupName,
            HybridSpeedSelector.SpeedSource.CAR_CORRECTION.logGroupName
        )
        assertEquals("Tmap", HybridSpeedSelector.SpeedSource.TMAP.logGroupName)
    }
}
