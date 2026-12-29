package com.optech.safedrivebridge

/**
 * Tmap 에 넣을 위치를 폰 GPS 로 할지, 차량 GPS 로 할지 정한다. (Android 없이 시험할 수 있게 판단만 분리)
 *
 *  - 평소: 폰 GPS·Fused 위치를 그대로 Tmap 에 넘긴다. (Tmap 기본 동작과 같음)
 *  - 폰 GPS 가 PHONE_GPS_STALE_MS 동안 쓸 만한 위치(오차 GOOD_PHONE_ACCURACY_M 이하·방금 잡은 위치)를 못 주고
 *    차량 GPS 가 살아 있으면: 차량 위치를 1초마다 Tmap 에 넣는다. (지하주차장 출발·터널 등)
 *    이때 폰 위치는 Tmap 에 넘기지 않는다. (두 위치가 번갈아 들어가 지도가 튀지 않게)
 *  - 쓸 만한 폰 GPS 위치가 RETURN_GOOD_FIX_COUNT 번 이어서(각각 RETURN_GOOD_FIX_GAP_MS 안에) 오면 폰 GPS 로 돌아간다.
 *    (지하에서 가끔 한 번 잡히는 위치로 바로 돌아갔다가 3초 뒤 다시 차량으로 바뀌기를 반복하지 않게)
 *
 * 여러 스레드(Tmap 위치 스레드·메인 스레드)에서 불릴 수 있어 모든 공개 메서드를 동기화한다.
 */
class TmapLocationSourceSelector {

    enum class PhoneLocationDecision { FORWARD, DROP }

    /** 차량 위치 넣기 상태가 바뀐 이유 (로그용) */
    enum class FeedTransition { STARTED, STOPPED_PHONE_GPS_BACK, STOPPED_CAR_GPS_LOST }

    data class TickResult(
        /** 이번에 차량 위치를 Tmap 에 넣어야 하는지 */
        val shouldFeedCarLocation: Boolean,
        /** 상태가 바뀌었으면 그 이유 (안 바뀌었으면 null) */
        val transition: FeedTransition?,
        /** 멈춘 경우: 차량 위치를 넣은 시간 (ms) */
        val feedDurationMs: Long = 0L
    )

    /** 지금 차량 위치를 Tmap 에 넣는 중인지 */
    @get:Synchronized
    var isFeedingCarLocation: Boolean = false
        private set

    /** 쓸 만한 폰 GPS 위치를 마지막으로 받은 시각 (0 = 아직 없음) */
    private var lastGoodPhoneFixMs: Long = 0L
    /** 첫 tick 시각 (0 = 아직). 시작 직후 폰 GPS 가 잡힐 시간을 주려고 둔다 */
    private var trackingStartedMs: Long = 0L
    private var feedStartedMs: Long = 0L
    /** 차량 위치를 넣는 중 이어서 받은 쓸 만한 폰 GPS 위치 수 */
    private var goodPhoneFixStreak: Int = 0
    /** 폰 GPS 가 돌아와서 멈춘 경우, 다음 tick 에 알려 줄 멈춤 기록 */
    private var pendingStopResult: TickResult? = null

    /**
     * 폰(SDK GpsProvider·FusedLocationProvider)이 위치를 줄 때.
     * @param provider Location.getProvider() ("gps", "fused", "network" …)
     * @param accuracyM 오차 (없으면 null)
     * @param fixAgeMs 위치를 잡은 뒤 지난 시간 (모르면 null). 마지막으로 알던 위치(최대 60초 전)는 "쓸 만함"에서 뺀다
     */
    @Synchronized
    fun onPhoneLocation(provider: String?, accuracyM: Float?, fixAgeMs: Long?, nowMs: Long): PhoneLocationDecision {
        val isFreshFix = fixAgeMs == null || fixAgeMs <= MAX_GOOD_FIX_AGE_MS
        val isGoodPhoneGpsFix = provider == PHONE_GPS_PROVIDER && isFreshFix &&
            accuracyM != null && accuracyM in 0f..GOOD_PHONE_ACCURACY_M
        if (!isFeedingCarLocation) {
            if (isGoodPhoneGpsFix) lastGoodPhoneFixMs = nowMs
            return PhoneLocationDecision.FORWARD
        }
        if (!isGoodPhoneGpsFix) return PhoneLocationDecision.DROP

        // 차량 위치를 넣는 중: 쓸 만한 폰 GPS 가 이어서 와야 돌아간다
        val isStreakContinued = lastGoodPhoneFixMs != 0L && nowMs - lastGoodPhoneFixMs <= RETURN_GOOD_FIX_GAP_MS
        goodPhoneFixStreak = if (isStreakContinued) goodPhoneFixStreak + 1 else 1
        lastGoodPhoneFixMs = nowMs
        if (goodPhoneFixStreak < RETURN_GOOD_FIX_COUNT) return PhoneLocationDecision.DROP

        isFeedingCarLocation = false
        goodPhoneFixStreak = 0
        pendingStopResult = TickResult(
            shouldFeedCarLocation = false,
            transition            = FeedTransition.STOPPED_PHONE_GPS_BACK,
            feedDurationMs        = nowMs - feedStartedMs
        )
        return PhoneLocationDecision.FORWARD
    }

    /**
     * 1초마다 부른다.
     * @param hasFreshCarGpsFix 차량 GPS 위치가 지금 쓸 만한지 (받기 켜짐·최근 수신·차량 GPS 유효)
     */
    @Synchronized
    fun onTick(nowMs: Long, hasFreshCarGpsFix: Boolean): TickResult {
        pendingStopResult?.let { stopResult ->
            pendingStopResult = null
            return stopResult
        }
        if (trackingStartedMs == 0L) trackingStartedMs = nowMs
        // 아직 폰 GPS 를 한 번도 못 받았으면 시작 시각부터 센다 (시작하자마자 차량 위치로 바꾸지 않게)
        val phoneGpsReferenceMs = if (lastGoodPhoneFixMs == 0L) trackingStartedMs else lastGoodPhoneFixMs
        val isPhoneGpsStale = nowMs - phoneGpsReferenceMs > PHONE_GPS_STALE_MS
        if (!isFeedingCarLocation) {
            if (!isPhoneGpsStale || !hasFreshCarGpsFix) return TickResult(false, null)
            isFeedingCarLocation = true
            feedStartedMs = nowMs
            goodPhoneFixStreak = 0
            return TickResult(true, FeedTransition.STARTED)
        }
        if (!hasFreshCarGpsFix) {
            isFeedingCarLocation = false
            goodPhoneFixStreak = 0
            return TickResult(false, FeedTransition.STOPPED_CAR_GPS_LOST, nowMs - feedStartedMs)
        }
        return TickResult(true, null)
    }

    @Synchronized
    fun reset() {
        isFeedingCarLocation = false
        lastGoodPhoneFixMs = 0L
        trackingStartedMs = 0L
        feedStartedMs = 0L
        goodPhoneFixStreak = 0
        pendingStopResult = null
    }

    companion object {
        /** Tmap SDK 가 폰 GPS 위치에 붙이는 provider 이름 */
        const val PHONE_GPS_PROVIDER = "gps"
        /** 폰 GPS 위치가 이 오차(m) 이하여야 "쓸 만함"으로 본다 (지하에서 수백 m 오차 위치가 띄엄띄엄 오는 것은 제외) */
        const val GOOD_PHONE_ACCURACY_M = 30f
        /** 잡은 지 이보다 오래된 폰 위치(마지막으로 알던 위치)는 "쓸 만함"으로 보지 않는다 */
        const val MAX_GOOD_FIX_AGE_MS = 2_000L
        /** 쓸 만한 폰 GPS 위치가 이만큼 없으면 차량 위치를 넣기 시작 (시작 직후는 시작부터 이만큼) */
        const val PHONE_GPS_STALE_MS = 3_000L
        /** 차량 위치를 넣는 중 폰 GPS 로 돌아가려면 쓸 만한 위치가 이만큼 이어서 와야 한다 */
        const val RETURN_GOOD_FIX_COUNT = 3
        /** 위 "이어서"의 기준: 쓸 만한 위치 사이 간격이 이 안이어야 한다 (폰 GPS 는 1초마다) */
        const val RETURN_GOOD_FIX_GAP_MS = 2_000L
    }
}
