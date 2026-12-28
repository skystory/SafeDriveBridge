package com.optech.safedrivebridge

import android.annotation.SuppressLint
import android.content.Context
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * 카메라 거리 보정용 차량 속도(GPS).
 * RusiWay 는 openpilot 차속을 받아 쓰지만, 이 앱은 받을 수 없으므로 폰 GPS 속도를 쓴다.
 */
class GpsSpeedTracker(context: Context) {

    private val locationManager =
        context.applicationContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    @Volatile private var latestSpeedMps: Double? = null
    @Volatile private var latestFixElapsedMs: Long = 0L

    /** 속도 유무와 관계없는 마지막 GPS 수신 (끊김 감시·Tmap 재시작 판단용) */
    @Volatile private var latestAnyFixElapsedMs: Long = 0L
    @Volatile private var latestFixAccuracyM: Float? = null

    // 폰 GNSS 위성 상태 (폰이 위성을 아예 못 보는지, 보는데 위치만 안 오는지 구분용)
    @Volatile private var visibleSatelliteCount: Int = -1
    @Volatile private var usedInFixSatelliteCount: Int = -1
    @Volatile private var latestSatelliteStatusElapsedMs: Long = 0L

    /**
     * 폰 GNSS 엔진 켜짐·꺼짐·첫 위치와 위성 수.
     * Android Auto 화면의 위치·속도는 차(헤드유닛)의 GPS 를 쓸 수 있어 폰 GPS 상태와 다를 수 있으므로,
     * 폰 자체가 위성을 몇 개 보고 있는지 따로 남긴다.
     */
    private val gnssStatusCallback = object : GnssStatus.Callback() {
        override fun onStarted() {
            BridgeLog.d("[위치] 폰 GPS 엔진 켜짐")
        }

        override fun onStopped() {
            BridgeLog.d("[위치] 폰 GPS 엔진 꺼짐")
        }

        override fun onFirstFix(ttffMillis: Int) {
            BridgeLog.d(String.format(java.util.Locale.US, "[위치] 폰 GPS 첫 위치 잡음 (%.1f초 걸림)", ttffMillis / 1000.0))
        }

        override fun onSatelliteStatusChanged(status: GnssStatus) {
            val satelliteCount = status.satelliteCount
            var usedSatelliteCount = 0
            for (satelliteIndex in 0 until satelliteCount) {
                if (status.usedInFix(satelliteIndex)) usedSatelliteCount++
            }
            visibleSatelliteCount = satelliteCount
            usedInFixSatelliteCount = usedSatelliteCount
            latestSatelliteStatusElapsedMs = SystemClock.elapsedRealtime()
        }
    }

    /**
     * 람다(LocationListener { })로 만들면 안 된다: 안드로이드 8~10 에는 onProviderEnabled/Disabled·onStatusChanged 의
     * 기본 구현이 없어, 위치(GPS)를 끄는 순간 시스템이 그 메서드를 부르다 앱이 죽는다 (AbstractMethodError).
     * 그래서 네 메서드를 모두 직접 구현한다.
     */
    private val gpsLocationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            latestAnyFixElapsedMs = location.elapsedRealtimeNanos / 1_000_000L
            latestFixAccuracyM = if (location.hasAccuracy()) location.accuracy else null
            if (location.hasSpeed()) {
                latestSpeedMps = location.speed.toDouble()
                latestFixElapsedMs = location.elapsedRealtimeNanos / 1_000_000L
            }
        }

        override fun onProviderEnabled(provider: String) = Unit

        override fun onProviderDisabled(provider: String) = Unit

        @Deprecated("안드로이드 10 이하 호환용 (Q 부터 호출되지 않음)")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }

    @SuppressLint("MissingPermission")
    fun start() {
        try {
            locationManager?.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                GPS_INTERVAL_MS,
                0f,
                gpsLocationListener,
                Looper.getMainLooper()
            )
        } catch (e: Exception) {
            // 권한 없음/GPS 없음: 속도 보정 없이 동작 (끊김 감시의 "폰 GPS 끊김" 원인을 알 수 있게 남긴다)
            BridgeLog.d("[위치] 폰 GPS 수신 시작 실패: ${e.javaClass.simpleName} ${e.message.orEmpty()}")
        }
        try {
            locationManager?.registerGnssStatusCallback(gnssStatusCallback, Handler(Looper.getMainLooper()))
        } catch (e: Exception) {
            BridgeLog.d("[위치] 폰 GPS 위성 상태 확인 시작 실패: ${e.javaClass.simpleName} ${e.message.orEmpty()}")
        }
    }

    fun stop() {
        try {
            locationManager?.removeUpdates(gpsLocationListener)
        } catch (_: Exception) {
        }
        try {
            locationManager?.unregisterGnssStatusCallback(gnssStatusCallback)
        } catch (_: Exception) {
        }
        latestSpeedMps = null
    }

    /** 최근 GPS_FRESH_MS 이내의 속도(m/s). 없으면 null. */
    fun freshSpeedMps(): Double? {
        val fixAgeMs = SystemClock.elapsedRealtime() - latestFixElapsedMs
        if (fixAgeMs > GPS_FRESH_MS) return null
        return latestSpeedMps?.coerceIn(0.0, MAX_SPEED_MPS)
    }

    /** 폰 GPS 가 최근 GPS_FRESH_MS 안에 위치를 받았는지 */
    /** 마지막 위치를 받은 지 몇 ms 지났는지 (한 번도 못 받았으면 null) */
    fun lastFixAgeMs(): Long? {
        if (latestAnyFixElapsedMs == 0L) return null
        return SystemClock.elapsedRealtime() - latestAnyFixElapsedMs
    }

    fun hasFreshFix(): Boolean {
        if (latestAnyFixElapsedMs == 0L) return false
        return SystemClock.elapsedRealtime() - latestAnyFixElapsedMs <= GPS_FRESH_MS
    }

    /** 끊김 감시 로그용 폰 GPS 상태 한 줄 (위치 서비스 켜짐 · 마지막 수신 · 정확도 · 속도) */
    fun describeGpsStatus(): String {
        val gpsProviderText = try {
            if (locationManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true) "켜짐" else "꺼짐"
        } catch (_: Exception) {
            "확인 불가"
        }
        val lastFixText = if (latestAnyFixElapsedMs == 0L) {
            "없음(시작 후 한 번도 못 잡음)"
        } else {
            val fixAgeSeconds = (SystemClock.elapsedRealtime() - latestAnyFixElapsedMs) / 1000.0
            String.format(java.util.Locale.US, "%.1f초 전", fixAgeSeconds)
        }
        val accuracyText = latestFixAccuracyM?.let { String.format(java.util.Locale.US, "%.0fm", it) } ?: "?"
        val speedText = freshSpeedMps()?.let { String.format(java.util.Locale.US, "%.1fkm/h", it * 3.6) } ?: "없음"
        val satelliteText = if (latestSatelliteStatusElapsedMs == 0L) {
            "정보 없음"
        } else {
            val satelliteStatusAgeSeconds = (SystemClock.elapsedRealtime() - latestSatelliteStatusElapsedMs) / 1000
            "보임 ${visibleSatelliteCount}개·위치에 사용 ${usedInFixSatelliteCount}개 (${satelliteStatusAgeSeconds}초 전)"
        }
        return "폰 GPS: 위치서비스 $gpsProviderText · 마지막 수신 $lastFixText · 정확도 $accuracyText · 속도 $speedText · 위성 $satelliteText"
    }

    companion object {
        private const val GPS_INTERVAL_MS = 500L
        private const val GPS_FRESH_MS = 3_000L
        private const val MAX_SPEED_MPS = 45.0   // 약 160km/h, RusiWay 와 같은 상한
    }
}
