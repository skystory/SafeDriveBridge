package com.optech.safedrivebridge

import android.location.Location
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.skt.tmap.engine.navigation.SDKLocationProvider
import com.skt.tmap.engine.navigation.location.FusedLocationProvider
import com.skt.tmap.engine.navigation.location.GpsProvider
import com.skt.tmap.engine.navigation.location.LocationProviderListener
import com.skt.tmap.engine.navigation.location.OnErrorListener
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Tmap 에 넣는 위치 제공자: 폰 GPS 를 그대로 쓰다가, 폰 GPS 가 없을 때만 차량 GPS(SafeDriveCarSender) 위치를 넣는다.
 *
 * Tmap SDK 는 위치 제공자를 직접 주면(LocationInitParam) 자기 기본 제공자(GpsProvider + FusedLocationProvider)를 쓰지 않는다.
 * 그래서 기본 제공자 두 개를 안에 그대로 만들어 위치를 받아 넘기고(= 평소에는 기본 동작과 같음),
 * 폰 GPS 가 3초 넘게 쓸 만한 위치를 못 줄 때만 차량 위치를 1초마다 넣는다. (판단: TmapLocationSourceSelector)
 *  - 2026-12-29 로그: 지하주차장 출발 때 폰 GPS 첫 위치까지 69~139초, 그동안 Tmap 데이터가 40~60초 멈춤.
 *    차량 GPS 는 처음부터 위치를 보내고 있었다.
 *
 * 앱을 켤 때 "차량 데이터 받기"가 켜져 있을 때만 등록한다 (MainActivity). 꺼져 있으면 Tmap 기본 제공자를 그대로 쓴다.
 *
 * 스레드: Tmap 은 위치 스레드·메인 스레드 양쪽에서 이 객체를 부른다 (위치 요청 멈춤은 메인, Fused 한 번 요청 결과도 메인).
 * 그래서 판단(selector)은 동기화하고, 1초 tick 은 시작할 때마다 세대 번호를 올려 예전 tick 이 이어지지 않게 한다.
 */
class TmapCarAwareLocationProvider : SDKLocationProvider() {

    @Volatile private var tmapLocationListener: LocationProviderListener? = null
    @Volatile private var locationHandlerThread: HandlerThread? = null

    /** Tmap 기본 제공자 (폰 GPS / Fused). initializeProvider 때 만든다 */
    @Volatile private var phoneGpsProvider: GpsProvider? = null
    @Volatile private var fusedLocationProvider: FusedLocationProvider? = null

    private val locationSourceSelector = TmapLocationSourceSelector()

    // 아래 네 값은 carFeedTickLock 안에서만 읽고 쓴다.
    // tickGeneration 이 바뀌면(멈췄다 다시 시작) 예전 tick 은 다시 예약하지 않고 끝난다.
    private val carFeedTickLock = Any()
    private var locationHandler: Handler? = null
    private var tickGeneration = 0
    private var isLocationUpdateRequested = false
    private var isTickScheduled = false
    private var hasLoggedMissingLooper = false

    // 아래는 tick(위치 스레드)에서만 쓴다
    private var carFeedLocationCount = 0
    /** 마지막으로 넣은 차량 위치를 차량이 잡은 시각 (차의 시계, 같은 위치를 두 번 넣지 않게) */
    private var lastFedCarFixTimeMs: Long = 0L

    /** 기본 제공자가 준 위치를 받아, 차량 위치를 넣는 중이 아니면 Tmap 에 그대로 넘긴다 */
    private val phoneLocationRelay = LocationProviderListener { phoneLocation ->
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val phoneFixAgeMs = phoneLocation?.elapsedRealtimeNanos
            ?.takeIf { it > 0L }
            ?.let { nowElapsedMs - it / 1_000_000L }
        val phoneLocationDecision = locationSourceSelector.onPhoneLocation(
            provider  = phoneLocation?.provider,
            accuracyM = phoneLocation?.takeIf { it.hasAccuracy() }?.accuracy,
            fixAgeMs  = phoneFixAgeMs,
            nowMs     = nowElapsedMs
        )
        if (phoneLocationDecision == TmapLocationSourceSelector.PhoneLocationDecision.FORWARD) {
            tmapLocationListener?.onLocationChanged(phoneLocation)
        }
        // 위치 스레드 Looper 가 늦게 준비된 경우: 위치가 들어오기 시작하면 tick 을 다시 시도
        startCarFeedTickIfRequested()
    }

    override fun setLocationThread(thread: HandlerThread?) {
        super.setLocationThread(thread)
        locationHandlerThread = thread
    }

    override fun getName(): String = PROVIDER_NAME

    override fun initializeProvider(listener: LocationProviderListener?) {
        tmapLocationListener = listener
        val providerContext = context
        val providerThread = locationHandlerThread
        if (providerContext == null || providerThread == null) {
            BridgeLog.d("[위치] Tmap 위치 제공자 준비 실패: 컨텍스트·위치 스레드 없음 (Tmap 위치를 받지 못할 수 있음)")
            return
        }
        // 다시 초기화되면 예전 안쪽 제공자의 위치 요청을 먼저 멈춘다 (위치 리스너가 쌓이지 않게)
        if (phoneGpsProvider != null || fusedLocationProvider != null) {
            stopCarFeedTick()
            phoneGpsProvider?.stop()
            fusedLocationProvider?.stop()
        }
        phoneGpsProvider = GpsProvider(providerContext, providerThread).also { it.initializeProvider(phoneLocationRelay) }
        fusedLocationProvider = FusedLocationProvider(providerContext, providerThread).also {
            it.initializeProvider(phoneLocationRelay)
        }
        CarLocationHub.isTmapProviderInstalled = true
        // Tmap SDK 가 시작할 때 두 번, 끝낼 때 또 부르므로 앱을 켠 뒤 한 번만 남긴다
        if (hasLoggedProviderReady.compareAndSet(false, true)) {
            BridgeLog.d("[위치] Tmap 위치: 폰 GPS 를 쓰고, 폰 GPS 가 없으면 차량 GPS 로 보조")
        }
    }

    override fun requestUpdate(intervalMs: Int) {
        phoneGpsProvider?.requestUpdate(intervalMs)
        fusedLocationProvider?.requestUpdate(intervalMs)
        synchronized(carFeedTickLock) { isLocationUpdateRequested = true }
        startCarFeedTickIfRequested()
    }

    override fun requestUpdateOnce() {
        phoneGpsProvider?.requestUpdateOnce()
        fusedLocationProvider?.requestUpdateOnce()
    }

    override fun removeLocationUpdates() {
        stopCarFeedTick()
        phoneGpsProvider?.removeLocationUpdates()
        fusedLocationProvider?.removeLocationUpdates()
    }

    override fun stop() {
        stopCarFeedTick()
        phoneGpsProvider?.stop()
        fusedLocationProvider?.stop()
    }

    override fun turnOnGPS() {
        phoneGpsProvider?.turnOnGPS()
        fusedLocationProvider?.turnOnGPS()
    }

    override fun setErrorListener(errorListener: OnErrorListener?) {
        if (errorListener == null) return
        phoneGpsProvider?.setErrorListener(errorListener)
        fusedLocationProvider?.setErrorListener(errorListener)
    }

    /** 위치 요청 중인데 tick 이 예약돼 있지 않으면 시작한다 (Looper 가 아직 없으면 다음 위치 때 다시 시도) */
    private fun startCarFeedTickIfRequested() {
        synchronized(carFeedTickLock) {
            if (!isLocationUpdateRequested || isTickScheduled) return
            val looper = locationHandlerThread?.looper
            if (looper == null) {
                if (!hasLoggedMissingLooper) {
                    hasLoggedMissingLooper = true
                    BridgeLog.d("[위치] Tmap 위치 스레드가 아직 준비 전이라 차량 위치 보조를 나중에 시작")
                }
                return
            }
            val handler = locationHandler ?: Handler(looper).also { locationHandler = it }
            tickGeneration++
            isTickScheduled = true
            handler.postDelayed(CarFeedTick(tickGeneration), CAR_FEED_INTERVAL_MS)
        }
    }

    private fun stopCarFeedTick() {
        val wasFeeding: Boolean
        synchronized(carFeedTickLock) {
            isLocationUpdateRequested = false
            isTickScheduled = false
            tickGeneration++
            locationHandler?.removeCallbacksAndMessages(null)
            wasFeeding = locationSourceSelector.isFeedingCarLocation
            locationSourceSelector.reset()
            CarLocationHub.isFeedingTmapLocation = false
        }
        if (wasFeeding) BridgeLog.d("[위치] Tmap 위치 요청이 멈춰 차량 위치 넣기도 멈춤 (${carFeedLocationCount}번 넣음)")
    }

    /** 1초마다 도는 작업. 시작할 때의 세대 번호가 지금과 다르면(멈췄다 다시 시작) 아무것도 하지 않고 끝난다 */
    private inner class CarFeedTick(private val generation: Int) : Runnable {
        override fun run() {
            synchronized(carFeedTickLock) {
                if (generation != tickGeneration || !isTickScheduled) return
            }
            try {
                feedCarLocationIfNeeded(generation)
            } catch (e: Exception) {
                BridgeLog.d("[위치] 차량 위치 넣기 오류: ${e.javaClass.simpleName} ${e.message.orEmpty()}")
            }
            synchronized(carFeedTickLock) {
                if (generation == tickGeneration && isTickScheduled) {
                    locationHandler?.postDelayed(this, CAR_FEED_INTERVAL_MS)
                }
            }
        }
    }

    private fun feedCarLocationIfNeeded(generation: Int) {
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val carGpsFix = CarLocationHub.freshCarGpsFix(nowElapsedMs)?.takeIf { isUsableCarFix(it) }
        val tickResult = locationSourceSelector.onTick(nowElapsedMs, hasFreshCarGpsFix = carGpsFix != null)
        synchronized(carFeedTickLock) {
            // 멈춤과 겹쳤으면 화면 표시를 다시 켜지 않고 넣지도 않는다
            if (generation != tickGeneration) return
            CarLocationHub.isFeedingTmapLocation = locationSourceSelector.isFeedingCarLocation
        }
        logFeedTransition(tickResult, carGpsFix)
        if (!tickResult.shouldFeedCarLocation || carGpsFix == null) return

        // 차량이 같은 위치를 다시 보낸 경우(새로 잡지 못함)는 한 번만 넣는다
        val carFixTimeMs = carGpsFix.sentAtMs - (carGpsFix.gpsAgeMs ?: 0L)
        if (lastFedCarFixTimeMs != 0L && abs(carFixTimeMs - lastFedCarFixTimeMs) < SAME_CAR_FIX_TOLERANCE_MS) return
        lastFedCarFixTimeMs = carFixTimeMs
        tmapLocationListener?.onLocationChanged(buildTmapLocation(carGpsFix))
        carFeedLocationCount++
    }

    /** 오차를 모르거나 큰 차량 위치는 넣지 않는다 (Tmap 은 아래 위성 수 때문에 튐 검사를 덜 하므로) */
    private fun isUsableCarFix(carGpsFix: CarDataPacket): Boolean {
        val carAccuracyM = carGpsFix.accuracyM ?: return false
        return carAccuracyM in 0.0..MAX_CAR_ACCURACY_M
    }

    private fun logFeedTransition(tickResult: TmapLocationSourceSelector.TickResult, carGpsFix: CarDataPacket?) {
        val feedSeconds = tickResult.feedDurationMs / 1000
        when (tickResult.transition) {
            TmapLocationSourceSelector.FeedTransition.STARTED -> {
                carFeedLocationCount = 0
                lastFedCarFixTimeMs = 0L
                val accuracyText = carGpsFix?.accuracyM?.let { String.format(Locale.US, "%.0fm", it) } ?: "?"
                BridgeLog.d("[위치] 폰 GPS 없음 → 차량 GPS 위치를 Tmap 에 넣음 (차량 GPS 오차 $accuracyText)")
            }
            TmapLocationSourceSelector.FeedTransition.STOPPED_PHONE_GPS_BACK ->
                BridgeLog.d("[위치] 폰 GPS 잡힘 → Tmap 위치를 폰 GPS 로 되돌림 (차량 위치 ${feedSeconds}초·${carFeedLocationCount}번 넣음)")
            TmapLocationSourceSelector.FeedTransition.STOPPED_CAR_GPS_LOST ->
                BridgeLog.d("[위치] 차량 GPS 도 없음 → 차량 위치 넣기 멈춤 (${feedSeconds}초·${carFeedLocationCount}번 넣음)")
            null -> Unit
        }
    }

    /**
     * 차량 GPS 위치를 Tmap 이 폰 GPS 위치처럼 받도록 만든다.
     *  - provider "gps": Tmap 이 GPS 위치로 처리 (Fused 보다 우선)
     *  - 위성 수 CAR_FIX_SATELLITE_COUNT: 차량 패킷에는 위성 수가 없다. Tmap 엔진은 4개 미만이면 약한 GPS 로 보고
     *    위치를 버리거나 보정하므로, 차량이 GPS 유효라고 했고 오차가 MAX_CAR_ACCURACY_M 이하인 위치만 넣고
     *    위성 수는 충분한 값으로 붙인다.
     *  - 속도: 차량 GPS 속도, 없으면 차속 (m/s)
     */
    private fun buildTmapLocation(carGpsFix: CarDataPacket): Location {
        return Location(LocationManager.GPS_PROVIDER).apply {
            latitude  = carGpsFix.latitude ?: 0.0
            longitude = carGpsFix.longitude ?: 0.0
            accuracy  = (carGpsFix.accuracyM ?: MAX_CAR_ACCURACY_M).toFloat()
            carGpsFix.altitudeM?.takeIf { it != 0.0 }?.let { altitude = it }
            carGpsFix.bearingDeg?.let { bearing = it.toFloat() }
            (carGpsFix.gpsSpeedKmh ?: carGpsFix.vehicleSpeedKmh)?.let { speed = (it / 3.6).toFloat() }
            time = System.currentTimeMillis()
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            extras = Bundle().apply { putInt(TMAP_SATELLITE_COUNT_KEY, CAR_FIX_SATELLITE_COUNT) }
        }
    }

    companion object {
        const val PROVIDER_NAME = "safedrive_car_aware"
        /** 준비됐다는 로그를 앱을 켠 뒤 남겼는지 */
        private val hasLoggedProviderReady = AtomicBoolean(false)
        /** 차량 위치를 넣는 간격 (Tmap 기본 GPS 요청 간격과 같게) */
        private const val CAR_FEED_INTERVAL_MS = 1_000L
        /** 이보다 오차가 큰 차량 위치는 넣지 않는다 (m) */
        private const val MAX_CAR_ACCURACY_M = 20.0
        /** 차량 위치를 잡은 시각이 이 안에서 같으면 같은 위치로 본다 (차 시계·전송 지연 흔들림) */
        private const val SAME_CAR_FIX_TOLERANCE_MS = 150L
        /** Tmap 엔진이 위치 extras 에서 읽는 위성 수 키 */
        private const val TMAP_SATELLITE_COUNT_KEY = "satelliteCount"
        private const val CAR_FIX_SATELLITE_COUNT = 8
    }
}
