package com.optech.safedrivebridge

import com.optech.safedrivebridge.BuiltInKeyUsageGuard.Api
import com.optech.safedrivebridge.BuiltInKeyUsageGuard.Decision
import org.junit.Assert.assertEquals
import org.junit.Test

class BuiltInKeyUsageGuardTest {

    /** 메모리 저장소 (실제 SharedPreferences 대신) */
    private class FakeUsageStore : BuiltInKeyUsageGuard.UsageStore {
        private val days = HashMap<String, Long>()
        private val counts = HashMap<String, Int>()
        override fun readUsageEpochDay(storageKey: String): Long = days[storageKey] ?: -1L
        override fun readUsageCount(storageKey: String): Int = counts[storageKey] ?: 0
        override fun writeUsage(storageKey: String, epochDay: Long, count: Int) {
            days[storageKey] = epochDay; counts[storageKey] = count
        }
    }

    private val today = 20_000L
    private val tomorrow = 20_001L

    private fun guard() = BuiltInKeyUsageGuard(FakeUsageStore())

    @Test
    fun auth_warnsOnceAt85ThenAllows_blocksAfter100() {
        val usageGuard = guard()
        val results = (1..101).map { usageGuard.recordUseIfAllowed(Api.AUTH, today) }
        // 1~84: 허용, 85번째: 경고, 86~100: 허용, 101번째: 막힘
        assertEquals(Decision.ALLOWED, results[83])            // 84번째
        assertEquals(Decision.WARN_NEAR_LIMIT, results[84])    // 85번째 (처음 85%)
        assertEquals(Decision.ALLOWED, results[85])            // 86번째 (경고는 1번만)
        assertEquals(Decision.ALLOWED, results[99])            // 100번째
        assertEquals(Decision.BLOCKED_LIMIT_REACHED, results[100]) // 101번째
        assertEquals(100, usageGuard.usedToday(Api.AUTH, today))
        assertEquals(0, usageGuard.remainingToday(Api.AUTH, today))
    }

    @Test
    fun poi_warnsAt43_blocksAfter50() {
        val usageGuard = guard()
        val results = (1..51).map { usageGuard.recordUseIfAllowed(Api.POI_SEARCH, today) }
        assertEquals(Decision.ALLOWED, results[41])            // 42번째
        assertEquals(Decision.WARN_NEAR_LIMIT, results[42])    // 43번째 (ceil(50*0.85)=43)
        assertEquals(Decision.ALLOWED, results[43])            // 44번째
        assertEquals(Decision.ALLOWED, results[49])            // 50번째
        assertEquals(Decision.BLOCKED_LIMIT_REACHED, results[50]) // 51번째
    }

    @Test
    fun blockedUseDoesNotIncrement() {
        val usageGuard = guard()
        repeat(50) { usageGuard.recordUseIfAllowed(Api.POI_SEARCH, today) }
        assertEquals(50, usageGuard.usedToday(Api.POI_SEARCH, today))
        usageGuard.recordUseIfAllowed(Api.POI_SEARCH, today)
        usageGuard.recordUseIfAllowed(Api.POI_SEARCH, today)
        assertEquals(50, usageGuard.usedToday(Api.POI_SEARCH, today)) // 막힌 건 안 늘어남
    }

    @Test
    fun countResetsNextDay() {
        val usageGuard = guard()
        repeat(100) { usageGuard.recordUseIfAllowed(Api.AUTH, today) }
        assertEquals(Decision.BLOCKED_LIMIT_REACHED, usageGuard.recordUseIfAllowed(Api.AUTH, today))
        // 다음 날이면 다시 0 부터
        assertEquals(0, usageGuard.usedToday(Api.AUTH, tomorrow))
        assertEquals(Decision.ALLOWED, usageGuard.recordUseIfAllowed(Api.AUTH, tomorrow))
        assertEquals(1, usageGuard.usedToday(Api.AUTH, tomorrow))
    }

    @Test
    fun apisCountedSeparately() {
        val usageGuard = guard()
        repeat(50) { usageGuard.recordUseIfAllowed(Api.AUTH, today) }
        assertEquals(50, usageGuard.usedToday(Api.AUTH, today))
        assertEquals(0, usageGuard.usedToday(Api.POI_SEARCH, today)) // 서로 영향 없음
    }

    @Test
    fun limitsAreHundredAndFifty() {
        assertEquals(100, Api.AUTH.dailyLimit)
        assertEquals(50, Api.POI_SEARCH.dailyLimit)
    }
}
