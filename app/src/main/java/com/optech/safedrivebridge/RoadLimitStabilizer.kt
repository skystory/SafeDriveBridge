package com.optech.safedrivebridge

/**
 * 도로 제한속도 분기점 오매칭 방지 (RusiWay UdpSenderService 의 히스테리시스를 시간 기준으로 옮김).
 *
 * IC/JC·고가·지하차도에서 Tmap 엔진이 순간적으로 옆 도로의 제한속도를 잡으면
 * openpilot 이 감속하거나(낮은 값) 과하게 가속할 수 있다(높은 값). 그래서
 *  - 처음 값(앱 시작 직후, 아직 확정 값 없음): 바로 쓰지 않고 firstValueHoldMs 동안 같은 값이 이어질 때 반영.
 *      위치를 믿기 어려울 때(holdDrops)나 차 속도에 비해 말이 안 되는 값(예: 정차 중 120)은 반영하지 않는다.
 *      그 전까지는 "값 없음"(-1, 화면 표시 "--")으로 둔다.
 *  - 제한속도 상승
 *      · 작은 상승(20km/h 미만): 즉시 반영
 *      · 큰 상승(20km/h 이상): 같은 방향 값이 bigRiseHoldMs 이상 계속될 때만 반영
 *      · 차 속도에 비해 말이 안 되는 상승(새 제한 80 이상인데 속도가 새 제한의 절반 미만,
 *        예: 시속 20km 시내에서 옆 고가도로 120): 그 상태로는 아무리 오래 와도 반영하지 않는다.
 *        (2026-12-24·25 실차 로그: 주차장·골목에서 Tmap 이 120 을 수 분간 계속 보내 10초 대기로는 막지 못함)
 *        차가 그 값의 절반 이상으로 달리기 시작한 뒤 bigRiseHoldMs 동안 이어지면 반영
 *      · 터널·GPS 끊김·맵매칭 실패 중(holdDrops)에는 큰 상승을 반영하지 않는다
 *  - 제한속도 하락: 하락 값이 dropHoldMs 이상 계속될 때만 반영
 *      · 큰 폭 하락(20km/h 이상)인데 차가 새 제한보다 25% 넘게 빠르면 bigDropHoldMs 로 더 신중하게
 *      · 진출/회전 안내 지점 250m 이내면 실제 진출이므로 즉시 반영
 *      · 하락 대기 중 현재 값이 잠깐(dropCancelMs 미만) 다시 들어와도 대기 시간을 처음부터 다시 재지 않는다
 *        (현재 값이 잘못 잡힌 높은 값일 때, 그 값이 가끔 섞여 들어와 하락이 영영 반영되지 않는 문제 방지)
 *  - 값 없음(30 미만): 이전 값 유지 (OPTECH 수신부도 -1 을 받으면 이전 값을 유지함)
 *      · 단, 값 없음이 invalidResetMs 이상 이어지면 대기 중인 하락·상승을 버리고 다음 값부터 다시 잰다
 *        (램프에서 옆 도로 값 → 한동안 값 없음 → 옆 도로 값 한 번 더, 처럼 두 번만 잡혀도 반영되던 문제 방지)
 */
class RoadLimitStabilizer(
    private val dropHoldMs: Long = DROP_HOLD_MS,
    private val bigDropHoldMs: Long = BIG_DROP_HOLD_MS,
    private val dropCancelMs: Long = DROP_CANCEL_MS,
    private val bigRiseHoldMs: Long = BIG_RISE_HOLD_MS,
    private val firstValueHoldMs: Long = FIRST_VALUE_HOLD_MS,
    private val nearTurnDistM: Int = NEAR_TURN_DIST_M,
    private val invalidResetMs: Long = INVALID_RESET_MS
) {
    var confirmedLimit: Int = -1
        private set

    /** 확인 대기 중인 하락 값 (없으면 -1) — 로그용 */
    var pendingLimit: Int = -1
        private set
    private var pendingSinceMs: Long = 0L

    /** 확인 대기 중인 큰 상승 값 (없으면 -1) — 로그용 */
    var pendingRiseLimit: Int = -1
        private set
    private var pendingRiseSinceMs: Long = 0L

    /** 하락 대기 중 현재(확정) 값이 연속으로 다시 들어오기 시작한 시각 (0 = 아님) */
    private var confirmedSeenSinceMs: Long = 0L

    /** 값 없음(30 미만)이 이어지기 시작한 시각 (0 = 마지막 값이 유효) */
    private var invalidSinceMs: Long = 0L

    fun update(
        candidateLimit: Int,
        nowMs: Long,
        tbtTurnType: Int,
        tbtDist: Int,
        vehicleSpeedKph: Double?,
        holdDrops: Boolean = false
    ): Int {
        if (candidateLimit < MIN_VALID_LIMIT) {
            onInvalidValue(nowMs)
            return confirmedLimit
        }
        invalidSinceMs = 0L
        if (confirmedLimit < MIN_VALID_LIMIT) {
            onFirstValue(candidateLimit, nowMs, vehicleSpeedKph, holdDrops)
            return confirmedLimit
        }
        when {
            candidateLimit == confirmedLimit -> onSameAsConfirmed(nowMs)
            candidateLimit > confirmedLimit  -> onRise(candidateLimit, nowMs, vehicleSpeedKph, holdDrops)
            else                             -> onDrop(candidateLimit, nowMs, tbtTurnType, tbtDist, vehicleSpeedKph, holdDrops)
        }
        return confirmedLimit
    }

    fun reset() {
        confirmedLimit = -1
        invalidSinceMs = 0L
        clearPendingDrop()
        clearPendingRise()
    }

    /** 값 없음이 invalidResetMs 이상 이어지면 대기 중인 하락·상승(처음 값 포함)을 버린다 */
    private fun onInvalidValue(nowMs: Long) {
        if (invalidSinceMs == 0L) invalidSinceMs = nowMs
        if (nowMs - invalidSinceMs >= invalidResetMs) {
            clearPendingDrop()
            clearPendingRise()
        }
    }

    /** 현재 값과 같은 값: 큰 상승 대기는 취소, 하락 대기는 현재 값이 dropCancelMs 이상 이어질 때만 취소 */
    private fun onSameAsConfirmed(nowMs: Long) {
        clearPendingRise()
        if (pendingLimit < 0) return
        if (confirmedSeenSinceMs == 0L) confirmedSeenSinceMs = nowMs
        if (nowMs - confirmedSeenSinceMs >= dropCancelMs) {
            clearPendingDrop()
        }
    }

    /** 처음 값: 확인 시간 동안 같은 값이 이어져야 반영 (시작 직후 위치가 덜 잡혀 엉뚱한 값이 오는 것 방지) */
    private fun onFirstValue(candidateLimit: Int, nowMs: Long, vehicleSpeedKph: Double?, holdDrops: Boolean) {
        if (holdDrops || isImplausibleForSpeed(candidateLimit, vehicleSpeedKph)) {
            clearPendingRise()
            return
        }
        if (pendingRiseLimit != candidateLimit) {
            pendingRiseLimit = candidateLimit
            pendingRiseSinceMs = nowMs
        }
        if (nowMs - pendingRiseSinceMs >= firstValueHoldMs) {
            accept(candidateLimit)
        }
    }

    private fun isImplausibleForSpeed(candidateLimit: Int, vehicleSpeedKph: Double?): Boolean =
        candidateLimit >= IMPLAUSIBLE_RISE_MIN_LIMIT &&
            vehicleSpeedKph != null &&
            vehicleSpeedKph < candidateLimit * IMPLAUSIBLE_RISE_SPEED_RATIO

    private fun onRise(candidateLimit: Int, nowMs: Long, vehicleSpeedKph: Double?, holdDrops: Boolean) {
        confirmedSeenSinceMs = 0L
        val riseKph = candidateLimit - confirmedLimit
        if (riseKph < BIG_RISE_KPH) {
            accept(candidateLimit)
            return
        }
        // 큰 상승: 위치를 믿기 어렵거나 차 속도에 비해 말이 안 되는 값이면 반영하지 않는다
        if (holdDrops || isImplausibleForSpeed(candidateLimit, vehicleSpeedKph)) {
            clearPendingRise()
            return
        }
        if (pendingRiseLimit != candidateLimit) {
            pendingRiseLimit = candidateLimit
            pendingRiseSinceMs = nowMs
        }
        if (nowMs - pendingRiseSinceMs >= bigRiseHoldMs) {
            accept(candidateLimit)
        }
    }

    private fun onDrop(
        candidateLimit: Int,
        nowMs: Long,
        tbtTurnType: Int,
        tbtDist: Int,
        vehicleSpeedKph: Double?,
        holdDrops: Boolean
    ) {
        clearPendingRise()
        confirmedSeenSinceMs = 0L
        // 터널·GPS 끊김·맵매칭 실패 중에는 옆 도로 값일 가능성이 커서 하락을 반영하지 않는다
        // (RusiWay: 터널 추측주행 중 제한속도가 지워져 급감속한 사례 → 직전 값 유지)
        if (holdDrops) {
            clearPendingDrop()
            return
        }
        val isNearExitOrTurn = tbtTurnType in EXIT_OR_TURN_TYPES && tbtDist in 0..nearTurnDistM
        if (isNearExitOrTurn) {
            accept(candidateLimit)
            return
        }
        // 하락 값끼리 바뀌는 것(예: 50 ↔ 40)은 대기 시간을 이어서 잰다. 반영은 가장 최근 하락 값으로.
        if (pendingLimit < 0) pendingSinceMs = nowMs
        pendingLimit = candidateLimit

        val isBigDropWhileCruising = confirmedLimit - candidateLimit >= BIG_DROP_KPH &&
            vehicleSpeedKph != null &&
            vehicleSpeedKph >= candidateLimit * BIG_DROP_SPEED_RATIO
        val requiredHoldMs = if (isBigDropWhileCruising) bigDropHoldMs else dropHoldMs
        if (nowMs - pendingSinceMs >= requiredHoldMs) {
            accept(candidateLimit)
        }
    }

    private fun accept(newLimit: Int) {
        confirmedLimit = newLimit
        clearPendingDrop()
        clearPendingRise()
    }

    private fun clearPendingDrop() {
        pendingLimit = -1
        pendingSinceMs = 0L
        confirmedSeenSinceMs = 0L
    }

    private fun clearPendingRise() {
        pendingRiseLimit = -1
        pendingRiseSinceMs = 0L
    }

    companion object {
        private const val MIN_VALID_LIMIT = 30

        /** RusiWay: 15회 연속(약 4.5초) */
        const val DROP_HOLD_MS = 4_500L

        /** RusiWay: 25회 연속(약 7.5초) */
        const val BIG_DROP_HOLD_MS = 7_500L

        /** 하락 대기 중 현재 값이 이만큼 계속 들어와야 하락 대기를 취소 (EDC 1초 주기 기준 약 3회) */
        const val DROP_CANCEL_MS = 2_000L

        /** 처음 값 확인 시간 (EDC 1초 주기 기준 같은 값 3회) */
        const val FIRST_VALUE_HOLD_MS = 2_000L

        /** 큰 상승(20km/h 이상) 확인 시간 */
        const val BIG_RISE_HOLD_MS = 3_000L

        /** 값 없음이 이만큼 이어지면 대기 중인 하락·상승을 버린다 (EDC 1초 주기 기준 2~3회 연속) */
        const val INVALID_RESET_MS = 1_500L

        const val NEAR_TURN_DIST_M = 250
        private const val BIG_DROP_KPH = 20
        private const val BIG_DROP_SPEED_RATIO = 1.25
        private const val BIG_RISE_KPH = 20

        /** 이 값 이상으로 오르는데 차 속도가 새 제한의 절반 미만이면 "말이 안 되는 상승" */
        private const val IMPLAUSIBLE_RISE_MIN_LIMIT = 80
        private const val IMPLAUSIBLE_RISE_SPEED_RATIO = 0.5

        /**
         * 실제로 본선을 벗어나는 TBT 타입 (TMAP EDC SDK TurnType 문서 기준)
         * 12 좌회전, 13 우회전, 16~19 8·10·2·4시 방향 회전, 43/44 오른쪽/왼쪽,
         * 73~76 첫번째·두번째 오른쪽/왼쪽 길, 104~106 고속도로 출구, 114~116 도시고속도로 출구,
         * 117/118 오른쪽/왼쪽 도로
         * (RusiWay 의 6/7 은 "Y자 안내 없음", 101/102 는 고속도로 "입구"라 제외)
         */
        private val EXIT_OR_TURN_TYPES = setOf(
            12, 13, 16, 17, 18, 19, 43, 44,
            73, 74, 75, 76,
            104, 105, 106, 114, 115, 116,
            117, 118
        )
    }
}
