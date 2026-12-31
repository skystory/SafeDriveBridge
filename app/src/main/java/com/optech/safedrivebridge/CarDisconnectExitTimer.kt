package com.optech.safedrivebridge

/**
 * 차에서 내린 뒤 앱을 끝낼 때를 정한다. (설정 "차량 연결이 끊기면 앱 자동 종료")
 * 아래가 모두 EXIT_AFTER_MS 동안 이어질 때만 끝낸다. 주행 중 잠깐 끊긴 것으로 앱이 꺼지지 않게 하려는 조건이다.
 *  - 이번 송신에서 차량 데이터를 받은 적이 있고, 지금은 끊김 (시동 꺼짐 = 차량 Wi-Fi 꺼짐)
 *  - 차가 움직이지 않음
 *  - OPTECH 가 "주행 중"으로 연결돼 있지 않음
 *  - 앱 화면을 보고 있지 않음 (PIP 창·백그라운드는 해당 없음)
 */
class CarDisconnectExitTimer {
    /** 조건이 모두 맞기 시작한 시각 (0 = 아님) */
    private var conditionsMetSinceMs: Long = 0L

    /** @param carDataSilentMs 마지막 차량 데이터를 받은 지 몇 ms (이번 송신에서 받은 적 없으면 null) */
    fun shouldExit(
        nowMs: Long,
        carDataSilentMs: Long?,
        vehicleSpeedKph: Double?,
        isOptechDriving: Boolean,
        isAppScreenOpen: Boolean
    ): Boolean {
        val isCarDisconnected = carDataSilentMs != null && carDataSilentMs >= CAR_LOST_MS
        val isMoving = vehicleSpeedKph != null && vehicleSpeedKph >= OptechLinkMonitor.MOVING_SPEED_KPH
        if (!isCarDisconnected || isMoving || isOptechDriving || isAppScreenOpen) {
            conditionsMetSinceMs = 0L
            return false
        }
        if (conditionsMetSinceMs == 0L) conditionsMetSinceMs = nowMs
        return nowMs - conditionsMetSinceMs >= EXIT_AFTER_MS
    }

    companion object {
        const val EXIT_AFTER_MS = 60_000L
        /** 차량 데이터는 0.2초마다 오므로 이만큼 없으면 끊긴 것 */
        const val CAR_LOST_MS = 3_000L
    }
}
