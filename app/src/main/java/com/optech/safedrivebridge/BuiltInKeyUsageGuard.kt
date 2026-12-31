package com.optech.safedrivebridge

import java.time.LocalDate
import kotlin.math.ceil

/**
 * 내장 기본 키를 쓸 때만, API 별로 하루 사용량을 세어 85% 경고·한도 초과를 판단한다.
 *  - 개인 키를 넣으면 이 가드는 쓰지 않는다. (개인 키는 사용자 본인 한도라 세지 않음)
 *  - 기기별 로컬 집계라 전체 사용자 합계와는 다르다. 공용 키를 과하게 쓰지 않도록 돕는 어림 안내용이다.
 *  - 날짜가 바뀌면 그 API 의 카운트는 0 부터 다시 센다.
 */
class BuiltInKeyUsageGuard(private val usageStore: UsageStore) {

    /** 하루 사용량을 날짜와 함께 저장하는 곳 (BridgePrefs 가 구현) */
    interface UsageStore {
        fun readUsageEpochDay(storageKey: String): Long
        fun readUsageCount(storageKey: String): Int
        fun writeUsage(storageKey: String, epochDay: Long, count: Int)
    }

    /** 기본 키로 쓰는 API 와 하루 한도 */
    enum class Api(val label: String, val dailyLimit: Int, val storageKey: String) {
        /** 앱을 켜 Tmap SDK 를 초기화할 때마다 1건 (Navi SDK 안드로이드 인증) */
        AUTH("인증", 100, "builtin_usage_auth"),
        /** 설정의 '연동 테스트' 로 장소검색을 1건 호출할 때 */
        POI_SEARCH("장소검색", 50, "builtin_usage_poi");

        /** 85% 경고 기준 건수 (예: 100→85, 50→43) */
        val warnThreshold: Int get() = ceil(dailyLimit * WARN_RATIO).toInt()
    }

    /** 사용 판단 결과 */
    enum class Decision {
        /** 한도 안이고 경고 기준 아래 — 그대로 진행 */
        ALLOWED,
        /** 이번 사용으로 처음 85% 를 넘김 — 진행하되 경고 1번 */
        WARN_NEAR_LIMIT,
        /** 이미 한도를 다 씀 — 막고 개인 키 입력 안내 (사용량을 늘리지 않음) */
        BLOCKED_LIMIT_REACHED
    }

    /**
     * 기본 키로 API 를 한 번 쓰기 직전에 부른다.
     * 허용되면 오늘 사용량을 1 늘리고, 막히면 늘리지 않는다.
     */
    fun recordUseIfAllowed(api: Api, todayEpochDay: Long = LocalDate.now().toEpochDay()): Decision {
        val usedToday = usedToday(api, todayEpochDay)
        if (usedToday >= api.dailyLimit) return Decision.BLOCKED_LIMIT_REACHED

        val newCount = usedToday + 1
        usageStore.writeUsage(api.storageKey, todayEpochDay, newCount)

        // 경고는 85% 를 처음 넘기는 그 사용에서만 1번 (이후엔 조용히 허용)
        val justCrossedWarnLine = usedToday < api.warnThreshold && newCount >= api.warnThreshold
        return if (justCrossedWarnLine) Decision.WARN_NEAR_LIMIT else Decision.ALLOWED
    }

    /** 오늘 쓴 건수 (날짜가 다르면 0) */
    fun usedToday(api: Api, todayEpochDay: Long = LocalDate.now().toEpochDay()): Int =
        if (usageStore.readUsageEpochDay(api.storageKey) == todayEpochDay) {
            usageStore.readUsageCount(api.storageKey)
        } else {
            0
        }

    /** 오늘 남은 건수 */
    fun remainingToday(api: Api, todayEpochDay: Long = LocalDate.now().toEpochDay()): Int =
        (api.dailyLimit - usedToday(api, todayEpochDay)).coerceAtLeast(0)

    companion object {
        /** 이 비율을 넘기면 경고 */
        const val WARN_RATIO = 0.85
    }
}
