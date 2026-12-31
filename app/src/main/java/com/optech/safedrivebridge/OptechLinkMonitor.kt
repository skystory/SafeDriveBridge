package com.optech.safedrivebridge

/**
 * OPTECH 수신 확인이 끊긴 구간을 지켜본다.
 *  - 한 번 연결된 뒤 끊겼고, 끊긴 동안 차가 움직이면 한 번 알린다. (정차 중 끊김은 알리지 않음)
 *  - 주행 요약에 쓸 끊김 횟수·가장 긴 끊김·이동 중 끊긴 시간을 센다.
 * 시각은 모두 System.currentTimeMillis 기준.
 */
class OptechLinkMonitor {

    sealed class LinkEvent {
        /** 이동 중인데 끊겨 있음 → 알림. 한 번 끊긴 동안 한 번만 */
        data class LostWhileMoving(val lostMs: Long) : LinkEvent()

        /** 알림을 띄운 끊김이 끝남 */
        data class Recovered(val lostMs: Long) : LinkEvent()
    }

    data class LossStats(
        val lossCount: Int = 0,
        val longestLossMs: Long = 0L,
        val movingLossMs: Long = 0L
    )

    private var lossStats = LossStats()
    /** 지금 끊김이 시작된 시각 = 마지막 수신 확인 시각 (0 = 끊기지 않음) */
    private var lossStartMs: Long = 0L
    private var movingMsInLoss: Long = 0L
    private var isAlertedInLoss = false
    private var lastUpdateMs: Long = 0L

    /**
     * 송신 루프에서 주기적으로 부른다.
     * @param lastConfirmedMs 마지막 수신 확인 시각 (아직 한 번도 없으면 0)
     * @param vehicleSpeedKph 지금 속도 (모르면 null → 움직이지 않는 것으로 봄)
     */
    @Synchronized
    fun update(nowMs: Long, lastConfirmedMs: Long, isConfirmed: Boolean, vehicleSpeedKph: Double?): LinkEvent? {
        val elapsedMs = if (lastUpdateMs == 0L) 0L else (nowMs - lastUpdateMs).coerceIn(0L, MAX_UPDATE_GAP_MS)
        lastUpdateMs = nowMs
        if (lastConfirmedMs == 0L) return null

        if (isConfirmed) {
            if (lossStartMs == 0L) return null
            val lostMs = (nowMs - lossStartMs).coerceAtLeast(0L)
            val recoveredEvent = if (isAlertedInLoss) LinkEvent.Recovered(lostMs) else null
            closeLoss(lostMs)
            return recoveredEvent
        }

        if (lossStartMs == 0L) lossStartMs = lastConfirmedMs
        if (vehicleSpeedKph != null && vehicleSpeedKph >= MOVING_SPEED_KPH) movingMsInLoss += elapsedMs
        val lostMs = nowMs - lossStartMs
        if (isAlertedInLoss || lostMs < ALERT_AFTER_LOST_MS || movingMsInLoss < ALERT_AFTER_MOVING_MS) return null
        isAlertedInLoss = true
        return LinkEvent.LostWhileMoving(lostMs)
    }

    /**
     * 송신이 끝날 때 지금까지의 통계.
     * 끊긴 채 끝났으면 그동안 움직였을 때만 센다. (주차하고 OPTECH 가 꺼진 것은 끊김이 아님)
     */
    @Synchronized
    fun finish(nowMs: Long): LossStats {
        if (lossStartMs != 0L && movingMsInLoss >= ALERT_AFTER_MOVING_MS) {
            closeLoss((nowMs - lossStartMs).coerceAtLeast(0L))
        }
        return lossStats
    }

    private fun closeLoss(lostMs: Long) {
        lossStats = LossStats(
            lossCount     = lossStats.lossCount + 1,
            longestLossMs = maxOf(lossStats.longestLossMs, lostMs),
            movingLossMs  = lossStats.movingLossMs + movingMsInLoss
        )
        lossStartMs = 0L
        movingMsInLoss = 0L
        isAlertedInLoss = false
    }

    companion object {
        /** 이 속도 이상이면 움직이는 중 (걷는 속도·정차 중 GPS 흔들림 제외) */
        const val MOVING_SPEED_KPH = 10.0
        /** 끊긴 지 이만큼 지나야 알린다 (비콘은 1초마다 옴) */
        const val ALERT_AFTER_LOST_MS = 6_000L
        /** 끊긴 동안 이만큼 움직여야 알린다 */
        const val ALERT_AFTER_MOVING_MS = 3_000L
        /** 루프가 늦게 돌아도 한 번에 이보다 길게 더하지 않는다 */
        private const val MAX_UPDATE_GAP_MS = 3_000L
    }
}
