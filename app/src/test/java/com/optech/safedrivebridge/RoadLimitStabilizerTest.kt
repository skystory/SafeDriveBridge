package com.optech.safedrivebridge

import org.junit.Assert.assertEquals
import org.junit.Test

class RoadLimitStabilizerTest {

    private val noTurnType = -1
    private val noTurnDist = -1

    @Test
    fun firstValueAndSmallRaise_areAppliedImmediately() {
        val stabilizer = RoadLimitStabilizer()
        assertEquals(60, stabilizer.update(60, 0L, noTurnType, noTurnDist, null))
        assertEquals(70, stabilizer.update(70, 100L, noTurnType, noTurnDist, null))
    }

    @Test
    fun bigRaise_isAppliedAfterHoldTime() {
        val stabilizer = RoadLimitStabilizer()
        stabilizer.update(60, 0L, noTurnType, noTurnDist, null)
        val cruisingSpeedKph = 70.0
        assertEquals(60, stabilizer.update(100, 1_000L, noTurnType, noTurnDist, cruisingSpeedKph))
        assertEquals(60, stabilizer.update(100, 2_000L, noTurnType, noTurnDist, cruisingSpeedKph))
        val heldUntilMs = 1_000L + RoadLimitStabilizer.BIG_RISE_HOLD_MS
        assertEquals(100, stabilizer.update(100, heldUntilMs, noTurnType, noTurnDist, cruisingSpeedKph))
    }

    @Test
    fun briefBigRaise_isIgnored() {
        val stabilizer = RoadLimitStabilizer()
        stabilizer.update(50, 0L, noTurnType, noTurnDist, null)
        // 고가도로 120 이 2초 동안만 잡혔다가 50 으로 돌아옴 → 반영 안 함
        assertEquals(50, stabilizer.update(120, 1_000L, noTurnType, noTurnDist, 60.0))
        assertEquals(50, stabilizer.update(120, 2_000L, noTurnType, noTurnDist, 60.0))
        assertEquals(50, stabilizer.update(50, 3_000L, noTurnType, noTurnDist, 60.0))
        // 다시 120 이 와도 확인 시간은 처음부터
        assertEquals(50, stabilizer.update(120, 4_000L, noTurnType, noTurnDist, 60.0))
    }

    @Test
    fun implausibleRaiseAtLowSpeed_waitsLonger() {
        val stabilizer = RoadLimitStabilizer()
        stabilizer.update(50, 0L, noTurnType, noTurnDist, null)
        val citySpeedKph = 20.0   // 새 제한 120 의 절반(60) 미만
        stabilizer.update(120, 1_000L, noTurnType, noTurnDist, citySpeedKph)
        assertEquals(50, stabilizer.update(120, 1_000L + RoadLimitStabilizer.BIG_RISE_HOLD_MS, noTurnType, noTurnDist, citySpeedKph))
        assertEquals(120, stabilizer.update(120, 1_000L + RoadLimitStabilizer.IMPLAUSIBLE_RISE_HOLD_MS, noTurnType, noTurnDist, citySpeedKph))
    }

    /** 2026-12-23 06:39 실차 로그 재현: 시속 20km 시내에서 120 이 섞여 들어오고 이어서 GPS 가 끊김 */
    @Test
    fun cityDriveWithFlickeringHighwayLimit_neverReaches120() {
        val stabilizer = RoadLimitStabilizer()
        stabilizer.update(50, 0L, noTurnType, noTurnDist, null)
        val flickeringCandidates = listOf(120, 120, 50, 120, 50, 50, 120, 40, 40, 120, 40, 40, 40)
        var nowMs = 1_000L
        for (candidateLimit in flickeringCandidates) {
            val confirmedLimit = stabilizer.update(candidateLimit, nowMs, noTurnType, noTurnDist, 18.0)
            assertEquals("${nowMs}ms 후보=$candidateLimit", true, confirmedLimit <= 50)
            nowMs += 1_000L
        }
        // GPS 끊김(holdDrops) 중에도 120 으로 오르지 않는다
        assertEquals(true, stabilizer.update(120, nowMs, noTurnType, noTurnDist, null, holdDrops = true) <= 50)
    }

    @Test
    fun invalidValue_keepsPreviousLimit() {
        val stabilizer = RoadLimitStabilizer()
        stabilizer.update(80, 0L, noTurnType, noTurnDist, null)
        assertEquals(80, stabilizer.update(-1, 500L, noTurnType, noTurnDist, null))
        assertEquals(80, stabilizer.update(0, 900L, noTurnType, noTurnDist, null))
    }

    @Test
    fun briefDrop_isIgnored() {
        val stabilizer = RoadLimitStabilizer()
        stabilizer.update(80, 0L, noTurnType, noTurnDist, null)
        // 분기점에서 2초 동안만 40 이 잡혔다가 80 으로 돌아옴 (EDC 1초 주기)
        assertEquals(80, stabilizer.update(40, 1_000L, noTurnType, noTurnDist, null))
        assertEquals(80, stabilizer.update(40, 2_000L, noTurnType, noTurnDist, null))
        assertEquals(80, stabilizer.update(80, 3_000L, noTurnType, noTurnDist, null))
        assertEquals(80, stabilizer.update(80, 4_000L, noTurnType, noTurnDist, null))
        assertEquals(80, stabilizer.update(80, 5_000L, noTurnType, noTurnDist, null))   // 2초 연속 → 하락 대기 취소
        // 다시 40 이 와도 확인 시간은 처음부터 다시 잰다
        assertEquals(80, stabilizer.update(40, 6_000L, noTurnType, noTurnDist, null))
        assertEquals(80, stabilizer.update(40, 9_000L, noTurnType, noTurnDist, null))
    }

    @Test
    fun dropWithOccasionalOldValue_isStillApplied() {
        val stabilizer = RoadLimitStabilizer()
        stabilizer.update(80, 0L, noTurnType, noTurnDist, null)
        // 실제로는 50 인데 이전 값 80 이 1초씩 섞여 들어옴 → 대기 시간이 이어져 반영된다
        stabilizer.update(50, 1_000L, noTurnType, noTurnDist, null)
        stabilizer.update(80, 2_000L, noTurnType, noTurnDist, null)
        stabilizer.update(50, 3_000L, noTurnType, noTurnDist, null)
        stabilizer.update(80, 4_000L, noTurnType, noTurnDist, null)
        assertEquals(50, stabilizer.update(50, 1_000L + RoadLimitStabilizer.DROP_HOLD_MS, noTurnType, noTurnDist, null))
    }

    @Test
    fun sustainedDrop_isAppliedAfterHoldTime() {
        val stabilizer = RoadLimitStabilizer()
        stabilizer.update(80, 0L, noTurnType, noTurnDist, null)
        assertEquals(80, stabilizer.update(60, 1_000L, noTurnType, noTurnDist, null))
        val heldUntilMs = 1_000L + RoadLimitStabilizer.DROP_HOLD_MS
        assertEquals(60, stabilizer.update(60, heldUntilMs, noTurnType, noTurnDist, null))
    }

    @Test
    fun bigDropWhileFast_waitsLonger() {
        val stabilizer = RoadLimitStabilizer()
        stabilizer.update(100, 0L, noTurnType, noTurnDist, null)
        val vehicleSpeedKph = 95.0   // 새 제한 50 의 1.25배(62.5) 초과
        stabilizer.update(50, 1_000L, noTurnType, noTurnDist, vehicleSpeedKph)
        assertEquals(100, stabilizer.update(50, 1_000L + RoadLimitStabilizer.DROP_HOLD_MS, noTurnType, noTurnDist, vehicleSpeedKph))
        assertEquals(50, stabilizer.update(50, 1_000L + RoadLimitStabilizer.BIG_DROP_HOLD_MS, noTurnType, noTurnDist, vehicleSpeedKph))
    }

    @Test
    fun dropNearExitTurn_isAppliedImmediately() {
        val stabilizer = RoadLimitStabilizer()
        stabilizer.update(100, 0L, noTurnType, noTurnDist, null)
        val exitTurnType = 104   // 오른쪽 방향 고속도로 출구
        assertEquals(60, stabilizer.update(60, 500L, exitTurnType, 200, null))
    }

    @Test
    fun dropDuringTunnelOrGpsLoss_isHeld() {
        val stabilizer = RoadLimitStabilizer()
        stabilizer.update(80, 0L, noTurnType, noTurnDist, null)
        stabilizer.update(40, 1_000L, noTurnType, noTurnDist, null, holdDrops = true)
        assertEquals(80, stabilizer.update(40, 20_000L, noTurnType, noTurnDist, null, holdDrops = true))
        // 작은 상승은 그대로 반영
        assertEquals(90, stabilizer.update(90, 21_000L, noTurnType, noTurnDist, null, holdDrops = true))
        // 큰 상승은 위치를 믿기 어려운 동안 반영하지 않는다
        assertEquals(90, stabilizer.update(120, 22_000L, noTurnType, noTurnDist, null, holdDrops = true))
        assertEquals(90, stabilizer.update(120, 40_000L, noTurnType, noTurnDist, null, holdDrops = true))
    }

    @Test
    fun highwayEntrance_isNotTreatedAsExit() {
        val stabilizer = RoadLimitStabilizer()
        stabilizer.update(100, 0L, noTurnType, noTurnDist, null)
        val highwayEntranceTurnType = 101
        assertEquals(100, stabilizer.update(60, 500L, highwayEntranceTurnType, 200, null))
    }

    @Test
    fun rearCameraTypes_areMappedOnlyWhenEnabled() {
        assertEquals(1, TmapDataExtractor.mapRearCameraType(75, true))
        assertEquals(0, TmapDataExtractor.mapRearCameraType(76, true))
        assertEquals(2, TmapDataExtractor.mapRearCameraType(86, true))
        assertEquals(3, TmapDataExtractor.mapRearCameraType(89, true))
        assertEquals(75, TmapDataExtractor.mapRearCameraType(75, false))
        assertEquals(22, TmapDataExtractor.mapRearCameraType(22, true))
    }

    @Test
    fun traveledDistance_usesSpeedAndCapsElapsedTime() {
        assertEquals(0, TmapDataExtractor.traveledDistanceM(1_000L, null))
        assertEquals(0, TmapDataExtractor.traveledDistanceM(0L, 27.8))
        assertEquals(27, TmapDataExtractor.traveledDistanceM(1_000L, 27.8))   // 100km/h, 1초
        assertEquals(55, TmapDataExtractor.traveledDistanceM(5_000L, 27.8))   // 최대 2초까지만
    }
}
