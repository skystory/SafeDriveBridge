package com.optech.safedrivebridge

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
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

    private val gpsLocationListener = LocationListener { location: Location ->
        if (location.hasSpeed()) {
            latestSpeedMps = location.speed.toDouble()
            latestFixElapsedMs = location.elapsedRealtimeNanos / 1_000_000L
        }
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
        } catch (_: Exception) {
            // 권한 없음/GPS 없음: 속도 보정 없이 동작
        }
    }

    fun stop() {
        try {
            locationManager?.removeUpdates(gpsLocationListener)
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

    companion object {
        private const val GPS_INTERVAL_MS = 500L
        private const val GPS_FRESH_MS = 3_000L
        private const val MAX_SPEED_MPS = 45.0   // 약 160km/h, RusiWay 와 같은 상한
    }
}
