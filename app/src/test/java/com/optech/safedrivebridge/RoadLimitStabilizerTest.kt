package com.optech.safedrivebridge

import org.junit.Assert.assertEquals
import org.junit.Test

class RoadLimitStabilizerTest {

    private val noTurnType = -1
    private val noTurnDist = -1

    /** 처음 값 확인을 건너뛴 안정화기: 처음 값 이후의 상승·하락 규칙만 따로 검사할 때 사용 */
    private fun stabilizerWithImmediateFirstValue() = RoadLimitStabilizer(firstValueHoldMs = 0L)

    @Test
    fun firstValue_isShownOnlyAfterHoldTime() {
        val stabilizer = RoadLimitStabilizer()
        assertEquals(-1, stabilizer.update(50, 0L, noTurnType, noTurnDist, 0.0))
        assertEquals(-1, stabilizer.update(50, 1_000L, noTurnType, noTurnDist, 0.0))
        assertEquals(50, stabilizer.update(50, RoadLimitStabilizer.FIRST_VALUE_HOLD_MS, noTurnType, noTurnDist, 0.0))
    }

    /** 앱을 켜자마자 정차 중에 120 이 잡히는 경우: 정차해 있는 동안은 끝까지 표시하지 않는다 */
    @Test
    fun implausibleFirstValueWhileStopped_isNeverShown() {
        val stabilizer = RoadLimitStabilizer()
        for (nowMs in 0L..600_000L step 1_000L) {
            assertEquals(-1, stabilizer.update(120, nowMs, noTurnType, noTurnDist, 0.0))
        }
    }

    /** 시작 직후 120 이 잠깐 잡혔다가 실제 값 40 이 오는 경우: 120 은 끝내 표시되지 않는다 */
    @Test
    fun wrongFirstValueReplacedByRealValue() {
        val stabilizer = RoadLimitStabilizer()
        assertEquals(-1, stabilizer.update(120, 0L, noTurnType, noTurnDist, 0.0))
        assertEquals(-1, stabilizer.update(120, 1_000L, noTurnType, noTurnDist, 0.0))
        assertEquals(-1, stabilizer.update(40, 2_000L, noTurnType, noTurnDist, 0.0))
        assertEquals(-1, stabilizer.update(40, 3_000L, noTurnType, noTurnDist, 0.0))
        assertEquals(40, stabilizer.update(40, 4_000L, noTurnType, noTurnDist, 0.0))
    }

    @Test
    fun firstValue_isNotShownWhileLocationUnreliable() {
        val stabilizer = RoadLimitStabilizer()
        assertEquals(-1, stabilizer.update(60, 0L, noTurnType, noTurnDist, null, holdDrops = true))
        assertEquals(-1, stabilizer.update(60, 5_000L, noTurnType, noTurnDist, null, holdDrops = true))
        // 위치가 믿을 만해진 뒤부터 확인 시간을 잰다
        assertEquals(-1, stabilizer.update(60, 6_000L, noTurnType, noTurnDist, null))
        assertEquals(60, stabilizer.update(60, 6_000L + RoadLimitStabilizer.FIRST_VALUE_HOLD_MS, noTurnType, noTurnDist, null))
    }

    @Test
    fun smallRaise_isAppliedImmediately() {
        val stabilizer = stabilizerWithImmediateFirstValue()
        assertEquals(60, stabilizer.update(60, 0L, noTurnType, noTurnDist, null))
        assertEquals(70, stabilizer.update(70, 100L, noTurnType, noTurnDist, null))
    }

    @Test
    fun bigRaise_isAppliedAfterHoldTime() {
        val stabilizer = stabilizerWithImmediateFirstValue()
        stabilizer.update(60, 0L, noTurnType, noTurnDist, null)
        val cruisingSpeedKph = 70.0
        assertEquals(60, stabilizer.update(100, 1_000L, noTurnType, noTurnDist, cruisingSpeedKph))
        assertEquals(60, stabilizer.update(100, 2_000L, noTurnType, noTurnDist, cruisingSpeedKph))
        val heldUntilMs = 1_000L + RoadLimitStabilizer.BIG_RISE_HOLD_MS
        assertEquals(100, stabilizer.update(100, heldUntilMs, noTurnType, noTurnDist, cruisingSpeedKph))
    }

    @Test
    fun briefBigRaise_isIgnored() {
        val stabilizer = stabilizerWithImmediateFirstValue()
        stabilizer.update(50, 0L, noTurnType, noTurnDist, null)
        // 고가도로 120 이 2초 동안만 잡혔다가 50 으로 돌아옴 → 반영 안 함
        assertEquals(50, stabilizer.update(120, 1_000L, noTurnType, noTurnDist, 60.0))
        assertEquals(50, stabilizer.update(120, 2_000L, noTurnType, noTurnDist, 60.0))
        assertEquals(50, stabilizer.update(50, 3_000L, noTurnType, noTurnDist, 60.0))
        // 다시 120 이 와도 확인 시간은 처음부터
        assertEquals(50, stabilizer.update(120, 4_000L, noTurnType, noTurnDist, 60.0))
    }

    /** 2026-12-25 12:28~12:51 실차 로그: 주차장·저속(0~19km/h)에서 120 이 23분 동안 들어옴 → 반영 안 함 */
    @Test
    fun implausibleRaiseAtLowSpeed_isNeverApplied() {
        val stabilizer = stabilizerWithImmediateFirstValue()
        stabilizer.update(50, 0L, noTurnType, noTurnDist, null)
        for (nowMs in 1_000L..1_380_000L step 1_000L) {
            val lowSpeedKph = (nowMs / 1_000L % 20).toDouble()
            assertEquals(50, stabilizer.update(120, nowMs, noTurnType, noTurnDist, lowSpeedKph))
        }
    }

    /** 고속도로에 올라 실제로 빨라지면 그때부터 확인 시간을 재고 반영한다 */
    @Test
    fun implausibleRaiseBecomesValidOnceSpeedMatches() {
        val stabilizer = stabilizerWithImmediateFirstValue()
        stabilizer.update(50, 0L, noTurnType, noTurnDist, null)
        assertEquals(50, stabilizer.update(100, 1_000L, noTurnType, noTurnDist, 30.0))
        assertEquals(50, stabilizer.update(100, 2_000L, noTurnType, noTurnDist, 55.0))
        assertEquals(50, stabilizer.update(100, 4_000L, noTurnType, noTurnDist, 70.0))
        assertEquals(100, stabilizer.update(100, 2_000L + RoadLimitStabilizer.BIG_RISE_HOLD_MS, noTurnType, noTurnDist, 80.0))
    }

    /** 2026-12-23 06:39 실차 로그 재현: 시속 20km 시내에서 120 이 섞여 들어오고 이어서 GPS 가 끊김 */
    @Test
    fun cityDriveWithFlickeringHighwayLimit_neverReaches120() {
        val stabilizer = stabilizerWithImmediateFirstValue()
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
        val stabilizer = stabilizerWithImmediateFirstValue()
        stabilizer.update(80, 0L, noTurnType, noTurnDist, null)
        assertEquals(80, stabilizer.update(-1, 500L, noTurnType, noTurnDist, null))
        assertEquals(80, stabilizer.update(0, 900L, noTurnType, noTurnDist, null))
    }

    @Test
    fun briefDrop_isIgnored() {
        val stabilizer = stabilizerWithImmediateFirstValue()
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
        val stabilizer = stabilizerWithImmediateFirstValue()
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
        val stabilizer = stabilizerWithImmediateFirstValue()
        stabilizer.update(80, 0L, noTurnType, noTurnDist, null)
        assertEquals(80, stabilizer.update(60, 1_000L, noTurnType, noTurnDist, null))
        val heldUntilMs = 1_000L + RoadLimitStabilizer.DROP_HOLD_MS
        assertEquals(60, stabilizer.update(60, heldUntilMs, noTurnType, noTurnDist, null))
    }

    @Test
    fun bigDropWhileFast_waitsLonger() {
        val stabilizer = stabilizerWithImmediateFirstValue()
        stabilizer.update(100, 0L, noTurnType, noTurnDist, null)
        val vehicleSpeedKph = 95.0   // 새 제한 50 의 1.25배(62.5) 초과
        stabilizer.update(50, 1_000L, noTurnType, noTurnDist, vehicleSpeedKph)
        assertEquals(100, stabilizer.update(50, 1_000L + RoadLimitStabilizer.DROP_HOLD_MS, noTurnType, noTurnDist, vehicleSpeedKph))
        assertEquals(50, stabilizer.update(50, 1_000L + RoadLimitStabilizer.BIG_DROP_HOLD_MS, noTurnType, noTurnDist, vehicleSpeedKph))
    }

    @Test
    fun dropNearExitTurn_isAppliedImmediately() {
        val stabilizer = stabilizerWithImmediateFirstValue()
        stabilizer.update(100, 0L, noTurnType, noTurnDist, null)
        val exitTurnType = 104   // 오른쪽 방향 고속도로 출구
        assertEquals(60, stabilizer.update(60, 500L, exitTurnType, 200, null))
    }

    @Test
    fun dropDuringTunnelOrGpsLoss_isHeld() {
        val stabilizer = stabilizerWithImmediateFirstValue()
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
        val stabilizer = stabilizerWithImmediateFirstValue()
        stabilizer.update(100, 0L, noTurnType, noTurnDist, null)
        val highwayEntranceTurnType = 101
        assertEquals(100, stabilizer.update(60, 500L, highwayEntranceTurnType, 200, null))
    }

    @Test
    fun rearCameraTypes_areMappedOnlyWhenEnabled() {
        // 75·76 은 그대로 보낸다 (수신부가 직접 처리), 86~89(후면 구간단속)만 변환
        assertEquals(75, TmapDataExtractor.mapRearCameraType(75, true))
        assertEquals(76, TmapDataExtractor.mapRearCameraType(76, true))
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

    /** 하락 후보 → 한동안 값 없음 → 하락 후보 한 번: 대기를 처음부터 다시 재서 바로 반영하지 않는다 */
    @Test
    fun dropSeparatedByLongInvalidGap_restartsHoldTime() {
        val stabilizer = stabilizerWithImmediateFirstValue()
        assertEquals(80, stabilizer.update(80, 0L, noTurnType, noTurnDist, 70.0))
        assertEquals(80, stabilizer.update(40, 10_000L, noTurnType, noTurnDist, 70.0))
        for (nowMs in 11_000L..17_000L step 1_000L) {
            assertEquals(80, stabilizer.update(-1, nowMs, noTurnType, noTurnDist, 70.0))
        }
        assertEquals(80, stabilizer.update(40, 17_600L, noTurnType, noTurnDist, 70.0))
        // 17.6초부터 다시 잰다 (큰 하락 대기 7.5초)
        assertEquals(80, stabilizer.update(40, 21_000L, noTurnType, noTurnDist, 70.0))
        assertEquals(40, stabilizer.update(40, 17_600L + RoadLimitStabilizer.BIG_DROP_HOLD_MS, noTurnType, noTurnDist, 70.0))
    }

    /** 큰 상승 후보 → 값 없음 2초 → 큰 상승 후보 한 번: 바로 반영하지 않는다 */
    @Test
    fun bigRiseSeparatedByInvalidGap_restartsHoldTime() {
        val stabilizer = stabilizerWithImmediateFirstValue()
        assertEquals(50, stabilizer.update(50, 0L, noTurnType, noTurnDist, 60.0))
        assertEquals(50, stabilizer.update(90, 10_000L, noTurnType, noTurnDist, 60.0))
        assertEquals(50, stabilizer.update(-1, 11_000L, noTurnType, noTurnDist, 60.0))
        assertEquals(50, stabilizer.update(-1, 12_500L, noTurnType, noTurnDist, 60.0))
        assertEquals(50, stabilizer.update(90, 13_000L, noTurnType, noTurnDist, 60.0))
    }

    /** 값 없음이 한 번만 끼면(1.5초 미만) 대기를 이어서 잰다 */
    @Test
    fun singleInvalidValue_keepsHoldTime() {
        val stabilizer = stabilizerWithImmediateFirstValue()
        assertEquals(80, stabilizer.update(80, 0L, noTurnType, noTurnDist, 60.0))
        assertEquals(80, stabilizer.update(60, 1_000L, noTurnType, noTurnDist, 60.0))
        assertEquals(80, stabilizer.update(-1, 2_000L, noTurnType, noTurnDist, 60.0))
        assertEquals(60, stabilizer.update(60, 1_000L + RoadLimitStabilizer.DROP_HOLD_MS, noTurnType, noTurnDist, 60.0))
    }
}
