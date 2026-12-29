package com.optech.safedrivebridge

import android.os.SystemClock

/**
 * 차량 GPS 위치를 받는 쪽(CarDataReceiver, 서비스)과 Tmap 에 위치를 넣는 쪽(TmapCarAwareLocationProvider, 화면)을 잇는다.
 * 두 쪽이 서로 다른 구성요소(서비스·화면)에서 만들어져 프로세스 전체에서 하나만 둔다.
 */
object CarLocationHub {

    private class ReceivedCarPacket(val carPacket: CarDataPacket, val receivedElapsedMs: Long)

    @Volatile private var latestReceivedPacket: ReceivedCarPacket? = null

    /** Tmap 초기화 때 차량 GPS 위치 보조 제공자를 넘겼는지 (앱 시작 때 "차량 데이터 받기"가 켜져 있었는지) */
    @Volatile var isTmapProviderRequested: Boolean = false

    /** Tmap 이 그 제공자를 실제로 초기화했는지 (로그·진단용) */
    @Volatile var isTmapProviderInstalled: Boolean = false

    /** 지금 차량 위치를 Tmap 에 넣는 중인지 (화면 표시용) */
    @Volatile var isFeedingTmapLocation: Boolean = false

    /** CarDataReceiver: 중복을 거른 패킷을 받을 때마다 */
    fun publish(carPacket: CarDataPacket, receivedElapsedMs: Long) {
        latestReceivedPacket = ReceivedCarPacket(carPacket, receivedElapsedMs)
    }

    /** CarDataReceiver: 받기를 끄거나 서비스가 끝날 때 */
    fun clear() {
        latestReceivedPacket = null
    }

    /**
     * Tmap 에 넣을 수 있는 차량 GPS 위치 (없으면 null).
     * 최근 CAR_PACKET_FRESH_MS 안에 받았고, 차량이 GPS 유효라고 했고, 위치를 받은 지 CAR_GPS_MAX_AGE_MS 이내인 것만.
     */
    fun freshCarGpsFix(nowElapsedMs: Long = SystemClock.elapsedRealtime()): CarDataPacket? {
        val receivedCarPacket = latestReceivedPacket ?: return null
        if (nowElapsedMs - receivedCarPacket.receivedElapsedMs > CAR_PACKET_FRESH_MS) return null
        val carPacket = receivedCarPacket.carPacket
        if (!carPacket.isGpsValid || carPacket.latitude == null || carPacket.longitude == null) return null
        val carGpsAgeMs = carPacket.gpsAgeMs ?: return null
        if (carGpsAgeMs > CAR_GPS_MAX_AGE_MS) return null
        return carPacket
    }

    /** 차량 패킷이 이보다 오래되면 쓰지 않는다 (0.2초마다 오므로 1.5초면 7번 넘게 못 받은 것) */
    private const val CAR_PACKET_FRESH_MS = 1_500L
    /** 차량이 위치를 받은 지 이보다 오래되면 쓰지 않는다 */
    private const val CAR_GPS_MAX_AGE_MS = 2_000L
}
