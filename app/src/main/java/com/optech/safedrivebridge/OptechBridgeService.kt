package com.optech.safedrivebridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Observer
import com.tmapmobility.tmap.tmapsdk.ui.util.TmapUISDK
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class OptechBridgeService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** TmapDataExtractor 는 내부 상태를 가지므로 추출 작업을 한 번에 하나씩, 도착 순서대로 처리한다. */
    private val extractDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val isRunning = AtomicBoolean(false)
    private val extractor = TmapDataExtractor()
    private lateinit var gpsSpeedTracker: GpsSpeedTracker

    /** Tmap 데이터가 끊겨 OPTECH 에 빈 값(안전정보 해제)을 보내는 중인지 — 로그용 */
    private var isSendingEmptyForGap = false
    private var hasSentFreshData = false

    // 실차 검증용: Tmap EDC 이벤트 간격 통계 (extractDispatcher 에서만 접근)
    @Volatile private var lastEdcEventMs: Long = 0L

    // Tmap 끊김 감시·자동 재시작 (송신 루프에서만 접근, lastTmapRestartMs 는 EDC 처리에서도 읽음)
    private var lastStallWatchLogMs: Long = 0L
    @Volatile private var lastTmapRestartMs: Long = 0L
    @Volatile private var isWaitingTmapRestartResult = false
    private var tmapRestartCount: Int = 0
    private var isRestartSkipLoggedForNoGps = false
    private var edcStatsWindowStartMs: Long = 0L
    private var edcEventCountInWindow: Int = 0
    private var edcIntervalSumMs: Long = 0L
    private var edcIntervalMaxMs: Long = 0L
    private lateinit var prefs: BridgePrefs

    private lateinit var localNetworkSockets: LocalNetworkSockets
    @Volatile private var lastNetworkMode: BridgeNetworkMode = BridgeNetworkMode.AUTO
    private var beaconSocket: DatagramSocket? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val payloadSelector = CarrotPayloadSelector()
    private val packetIndex = AtomicInteger(0)
    private val latestNaviVersion = AtomicLong(0L)
    @Volatile private var latestNaviState: OptechNaviState? = null
    @Volatile private var discoveredOptechIp: String? = null
    @Volatile private var discoveredOptechPort: Int = CARROT_RECEIVE_PORT
    @Volatile private var lastBeaconMs: Long = 0L

    /** 폰 IP 로 직접(유니캐스트) 온 비콘의 마지막 수신 시각. 수신부가 우리 패킷을 받고 있다는 증거. */
    @Volatile private var lastUnicastBeaconMs: Long = 0L

    /** 이번 송신을 시작한 시각 (자동 종료의 C2 부팅 대기 계산용) */
    @Volatile private var serviceStartedMs: Long = 0L
    /** 자동 종료를 이미 요청했는지 (한 번만) */
    @Volatile private var isAutoExitRequested = false

    /** 진단 로그용: 마지막으로 기록한 OPTECH 주행 상태 / 송신 경로 / 송신 오류 */
    @Volatile private var lastLoggedOnroad: Boolean? = null
    @Volatile private var lastLoggedSendRoute = ""
    @Volatile private var lastLoggedSendError = ""

    /** 폰의 로컬 IPv4 별 유니캐스트 비콘 수신 소켓 (IP → 소켓) */
    private val unicastBeaconSockets = ConcurrentHashMap<String, DatagramSocket>()
    private val unicastBeaconJobs = ConcurrentHashMap<String, Job>()
    @Volatile private var lastSocketRecreateMs: Long = 0L

    private val edcObserver = Observer<Any?> { data ->
        val bundle = data as? Bundle ?: return@Observer
        if (!isRunning.get()) return@Observer
        serviceScope.launch(extractDispatcher) {
            recordEdcEventInterval()
            val extractedState = extractor.extract(
                bundle           = bundle,
                ignoreMobileCam  = prefs.ignoreMobileCam,
                decelForRearCam  = prefs.decelForRearCam,
                fallbackSpeedMps = gpsSpeedTracker.freshSpeedMps()
            )
            BridgeStateStore.updateNaviState(extractedState)
            BridgeStateStore.setTmapStatus("Tmap 안전정보 수신 중", ready = true)
            latestNaviState = extractedState
            latestNaviVersion.incrementAndGet()
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = BridgePrefs(this)
        BridgeLog.init(this)
        gpsSpeedTracker = GpsSpeedTracker(this)
        localNetworkSockets = LocalNetworkSockets(this)
        createNotificationChannel()
        startAsForeground()
        acquireWakeLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        // 종료 직후(2초 안) 다시 시작 요청이 오면 무시하고 서비스를 끝낸다
        if (!isRunning.get() && prefs.isRightAfterExit()) {
            BridgeLog.d("[서비스] 종료 직후 시작 요청이라 무시합니다")
            stopSelf()
            return START_NOT_STICKY
        }

        if (isRunning.compareAndSet(false, true)) {
            serviceStartedMs = System.currentTimeMillis()
            isAutoExitRequested = false
            BridgeStateStore.setServiceRunning(true)
            BridgeStateStore.resetSessionCounters()
            BridgeLog.d(
                "[서비스] 송신 시작 (앱=v${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE}), " +
                    "네트워크=${prefs.networkMode.label}, " +
                    "수동IP=${prefs.targetIp.ifEmpty { "없음" }}, 후면카메라감속=${prefs.decelForRearCam})"
            )
            latestNaviState = null
            payloadSelector.reset()
            refreshSendSockets()
            gpsSpeedTracker.start()
            CoroutineScope(Dispatchers.Main).launch {
                TmapUISDK.observableEDCData.observeForever(edcObserver)
            }
            startBeaconListenLoop()
            startUnicastBeaconWatchLoop()
            startUdpSendLoop()
        }
        // 시스템이 서비스를 정리해도 다시 띄우지 않는다.
        // (다시 떠도 화면과 Tmap SDK 가 없으면 보낼 안전정보가 없고, 알림만 남는다)
        return START_NOT_STICKY
    }

    /** 최근 앱 목록에서 앱을 밀어서 닫으면 송신도 함께 끝낸다. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        BridgeLog.d("[서비스] 앱 작업이 닫혀 송신을 종료합니다")
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Tmap EDC 이벤트가 몇 ms 간격으로 오는지 10초마다 로그로 남긴다.
     * 간격이 CarrotPayloadSelector.STALE_LIMIT_MS(1.5초)보다 자주 길어지면 카메라 정보가 깜빡일 수 있다.
     */
    private fun recordEdcEventInterval() {
        val nowMs = System.currentTimeMillis()
        if (lastEdcEventMs > 0L) {
            val intervalMs = nowMs - lastEdcEventMs
            edcIntervalSumMs += intervalMs
            edcIntervalMaxMs = maxOf(edcIntervalMaxMs, intervalMs)
            edcEventCountInWindow++
        }
        lastEdcEventMs = nowMs
        if (isWaitingTmapRestartResult) {
            isWaitingTmapRestartResult = false
            BridgeLog.d("[Tmap 재시작] Tmap 데이터 다시 들어옴 (재시작 요청 ${(nowMs - lastTmapRestartMs) / 1000}초 뒤)")
        }
        if (edcStatsWindowStartMs == 0L) edcStatsWindowStartMs = nowMs

        if (nowMs - edcStatsWindowStartMs >= EDC_STATS_WINDOW_MS && edcEventCountInWindow > 0) {
            val averageIntervalMs = edcIntervalSumMs / edcEventCountInWindow
            BridgeLog.d(
                "[EDC] 최근 ${(nowMs - edcStatsWindowStartMs) / 1000}초: 이벤트 ${edcEventCountInWindow}회, " +
                    "평균 간격 ${averageIntervalMs}ms, 최대 간격 ${edcIntervalMaxMs}ms, " +
                    "GPS 속도=${gpsSpeedTracker.freshSpeedMps()?.let { "%.1fkm/h".format(java.util.Locale.US, it * 3.6) } ?: "없음"}"
            )
            edcStatsWindowStartMs = nowMs
            edcEventCountInWindow = 0
            edcIntervalSumMs = 0L
            edcIntervalMaxMs = 0L
        }
    }

    override fun onDestroy() {
        isRunning.set(false)
        BridgeLog.d("[서비스] 송신 중지")
        BridgeStateStore.setServiceRunning(false)
        CoroutineScope(Dispatchers.Main).launch {
            try {
                TmapUISDK.observableEDCData.removeObserver(edcObserver)
            } catch (_: Throwable) {
            }
        }
        gpsSpeedTracker.stop()
        serviceScope.cancel()
        extractor.reset()
        localNetworkSockets.closeAll()
        try { beaconSocket?.close() } catch (_: Exception) {}
        closeAllUnicastBeaconSockets()
        beaconSocket = null
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun startAsForeground() {
        val notification = buildNotification("OPTECH 연결 대기 중")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "OPTECH 당근 프로토콜 송신",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, OptechBridgeService::class.java).setAction(ACTION_STOP)
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // 알림의 "앱 종료": 화면을 열어 MainActivity.exitApp() 으로 Tmap SDK 까지 완전히 종료
        val exitAppIntent = Intent(this, MainActivity::class.java).apply {
            action = MainActivity.ACTION_EXIT_APP
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val exitAppPendingIntent = PendingIntent.getActivity(
            this,
            2,
            exitAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_safedrive)
            .setColor(ContextCompat.getColor(this, R.color.accent_blue))
            .setContentTitle(getString(R.string.app_name))
            .setContentText(statusText)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "중지", stopPendingIntent)
            .addAction(android.R.drawable.ic_lock_power_off, "앱 종료", exitAppPendingIntent)
            .build()
    }

    private fun updateNotification(statusText: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(statusText))
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SafeDriveBridge::WakeLock")
            wakeLock?.acquire()
        } catch (_: Exception) {
        }
    }

    /**
     * OPTECH road_speed_limiter.py 가 매 1초마다 7705 포트로 뿌리는 비콘을 수신한다.
     * {"Carrot2": "OPTECH C2", "IsOnroad": ..., "ip": "...", "port": 7706, ...}
     */
    private fun startBeaconListenLoop() {
        serviceScope.launch {
            while (isActive && isRunning.get()) {
                var sock: DatagramSocket? = null
                try {
                    sock = DatagramSocket(null).apply {
                        reuseAddress = true
                        // Wi-Fi 전용 모드일 때만 Wi-Fi 네트워크에 묶는다.
                        // (자동/핫스팟 모드에서 묶으면 핫스팟 쪽 비콘을 놓칠 수 있음)
                        if (prefs.networkMode == BridgeNetworkMode.WIFI) {
                            bindToWifiIfClientMode(this)
                        }
                        bind(InetSocketAddress("0.0.0.0", CARROT_BEACON_PORT))
                        soTimeout = 3000
                    }
                    beaconSocket = sock
                    val buf = ByteArray(4096)
                    while (isActive && isRunning.get()) {
                        val packet = DatagramPacket(buf, buf.size)
                        try {
                            sock.receive(packet)
                        } catch (_: SocketTimeoutException) {
                            checkBeaconTimeout()
                            continue
                        }
                        handleBeaconPacket(packet, isUnicastToPhone = false)
                    }
                } catch (_: Exception) {
                    if (!isActive || !isRunning.get()) break
                    delay(2000)
                } finally {
                    try { sock?.close() } catch (_: Exception) {}
                    beaconSocket = null
                }
            }
        }
    }

    /**
     * 비콘 1건 처리.
     * @param isUnicastToPhone 폰 IP 로 직접 온 비콘이면 true.
     *   수신부(road_speed_limiter.py carrot_broadcast_thread)는 7706 으로 데이터를 받은 지 10초 이내일 때만
     *   비콘을 "보낸 폰의 IP" 로 직접 보내고, 아니면 브로드캐스트한다. → 유니캐스트 비콘 = 수신 확인.
     */
    private fun handleBeaconPacket(
        packet: DatagramPacket,
        isUnicastToPhone: Boolean,
        localReceiveLabel: String = "브로드캐스트 소켓"
    ) {
        val rawBeacon = String(packet.data, 0, packet.length, Charsets.UTF_8)
        val beaconJson = try { JSONObject(rawBeacon) } catch (_: Exception) { null } ?: return
        // OPTECH 비콘에는 항상 "Carrot2" 키가 있다. 다른 JSON 으로 송신 대상이 바뀌지 않게 걸러낸다.
        if (!beaconJson.has(BEACON_IDENTITY_KEY)) return

        val optechIp = beaconJson.optString("ip").takeIf { it.isNotBlank() }
            ?: packet.address?.hostAddress
            ?: return
        val optechPort = beaconJson.optInt("port", CARROT_RECEIVE_PORT)
            .takeIf { it in 1..65535 } ?: CARROT_RECEIVE_PORT
        val isOnroad = beaconJson.optBoolean("IsOnroad", false)

        val wasConnected = discoveredOptechIp != null
        val previousOptechIp = discoveredOptechIp
        val nowMs = System.currentTimeMillis()
        if (previousOptechIp != optechIp || discoveredOptechPort != optechPort) {
            BridgeLog.d("[OPTECH] 비콘 발견: $optechIp:$optechPort (보낸 주소=${packet.address?.hostAddress}, " +
                "${if (isUnicastToPhone) "폰으로 직접" else "브로드캐스트"}, 주행중=$isOnroad)")
        }
        if (lastLoggedOnroad != null && lastLoggedOnroad != isOnroad) {
            BridgeLog.d("[OPTECH] 주행 상태 변경: ${if (isOnroad) "주행 중" else "주행 아님"}")
        }
        lastLoggedOnroad = isOnroad
        discoveredOptechIp = optechIp
        discoveredOptechPort = optechPort
        lastBeaconMs = nowMs
        BridgeStateStore.updateOptechBeacon(optechIp, optechPort, isOnroad)
        // 새 OPTECH IP: 그 대역의 인터페이스로 바로 송신 소켓을 연다 (네트워크 선택과 관계없이)
        if (previousOptechIp != optechIp) refreshSendSockets()

        if (isUnicastToPhone) {
            val wasConfirmed = BridgeStateStore.uiState.value.optechReceiveConfirmed
            lastUnicastBeaconMs = nowMs
            BridgeStateStore.setOptechReceiveConfirmed(true)
            if (!wasConfirmed) {
                BridgeLog.d("[OPTECH] 수신 확인됨: OPTECH 가 폰($localReceiveLabel)으로 직접 비콘을 보냄")
                updateNotification("OPTECH 수신 확인됨 ($optechIp)")
            }
        } else if (!wasConnected) {
            updateNotification("OPTECH 발견 ($optechIp:$optechPort) · 수신 확인 대기")
        }
    }

    /**
     * 폰의 로컬 IPv4 주소마다 7705 소켓을 "그 주소에" 바인딩해 둔다.
     * 리눅스는 특정 주소에 바인딩된 소켓으로는 브로드캐스트를 넘기지 않고, 그 주소로 온 유니캐스트만 넘긴다.
     * 따라서 이 소켓들로 비콘이 들어오면 수신부가 우리 폰을 송신자로 인식하고 있다는 뜻이다.
     * Wi-Fi/핫스팟 변경에 대비해 주소 목록을 주기적으로 다시 확인한다.
     */
    private fun startUnicastBeaconWatchLoop() {
        serviceScope.launch {
            while (isActive && isRunning.get()) {
                // 설정에서 네트워크 선택을 바꾸거나 Wi-Fi/핫스팟이 켜지고 꺼지면 여기서 반영된다 (5초 주기)
                refreshSendSockets()
                val currentLocalIps = findLocalIpv4Addresses()

                // 사라진 주소의 소켓 정리
                for (staleIp in unicastBeaconSockets.keys - currentLocalIps.keys) {
                    closeUnicastBeaconSocket(staleIp)
                }
                // 새 주소에 소켓 추가
                for ((localIp, localAddress) in currentLocalIps) {
                    // 바인딩 실패 등으로 끝난 작업이 남아 있어도 다시 시도한다.
                    if (unicastBeaconJobs[localIp]?.isActive != true) {
                        unicastBeaconJobs[localIp] = launchUnicastBeaconListener(localIp, localAddress)
                    }
                }
                delay(UNICAST_ADDRESS_REFRESH_MS)
            }
        }
    }

    private fun launchUnicastBeaconListener(localIp: String, localAddress: Inet4Address): Job {
        return serviceScope.launch {
            var unicastSocket: DatagramSocket? = null
            try {
                unicastSocket = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(localAddress, CARROT_BEACON_PORT))
                    soTimeout = 3000
                }
                unicastBeaconSockets[localIp] = unicastSocket
                val receiveBuffer = ByteArray(4096)
                while (isActive && isRunning.get()) {
                    val beaconPacket = DatagramPacket(receiveBuffer, receiveBuffer.size)
                    try {
                        unicastSocket.receive(beaconPacket)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    handleBeaconPacket(beaconPacket, isUnicastToPhone = true, localReceiveLabel = localIp)
                }
            } catch (_: Exception) {
                // 바인딩 실패/소켓 닫힘: 다음 주소 확인 주기에 다시 시도
            } finally {
                try { unicastSocket?.close() } catch (_: Exception) {}
                unicastBeaconSockets.remove(localIp)
                unicastBeaconJobs.remove(localIp)
            }
        }
    }

    private fun closeUnicastBeaconSocket(localIp: String) {
        try { unicastBeaconSockets.remove(localIp)?.close() } catch (_: Exception) {}
        unicastBeaconJobs.remove(localIp)?.cancel()
    }

    private fun closeAllUnicastBeaconSockets() {
        for (localIp in unicastBeaconSockets.keys.toList() + unicastBeaconJobs.keys.toList()) {
            closeUnicastBeaconSocket(localIp)
        }
    }

    /** Wi-Fi/핫스팟 등 로컬 네트워크 IPv4 (모바일 데이터·VPN·루프백 제외) */
    private fun findLocalIpv4Addresses(): Map<String, Inet4Address> {
        val localIpv4Map = LinkedHashMap<String, Inet4Address>()
        try {
            val networkInterfaces = NetworkInterface.getNetworkInterfaces()
            while (networkInterfaces.hasMoreElements()) {
                val networkInterface = networkInterfaces.nextElement()
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                val interfaceName = networkInterface.name.lowercase()
                if (EXCLUDED_INTERFACE_KEYWORDS.any { interfaceName.contains(it) }) continue
                val interfaceAddresses = networkInterface.inetAddresses
                while (interfaceAddresses.hasMoreElements()) {
                    val interfaceAddress = interfaceAddresses.nextElement()
                    if (interfaceAddress is Inet4Address) {
                        val hostIp = interfaceAddress.hostAddress ?: continue
                        localIpv4Map[hostIp] = interfaceAddress
                    }
                }
            }
        } catch (_: Exception) {
        }
        return localIpv4Map
    }

    private fun checkBeaconTimeout() {
        val now = System.currentTimeMillis()
        if (discoveredOptechIp != null && now - lastBeaconMs > BEACON_TIMEOUT_MS) {
            BridgeLog.d("[OPTECH] 비콘 끊김: ${discoveredOptechIp} (${BEACON_TIMEOUT_MS / 1000}초 동안 비콘 없음)")
            discoveredOptechIp = null
            BridgeStateStore.markOptechDisconnected()
            updateNotification("OPTECH 비콘 대기 중")
        }
        // 비콘은 1초마다 오므로, 유니캐스트 비콘이 끊기면 수신 확인 해제
        if (BridgeStateStore.uiState.value.optechReceiveConfirmed &&
            now - lastUnicastBeaconMs > RECEIVE_CONFIRM_TIMEOUT_MS
        ) {
            BridgeStateStore.setOptechReceiveConfirmed(false)
            BridgeLog.d("[OPTECH] 수신 확인 해제: 직접 비콘이 ${RECEIVE_CONFIRM_TIMEOUT_MS}ms 동안 없음 (OPTECH 가 우리 패킷을 못 받는 중)")
            if (discoveredOptechIp != null) {
                updateNotification("OPTECH 발견 · 수신 미확인")
            }
        }
        checkAutoExitWhenDisconnected(now)
    }

    /**
     * OPTECH 와 통신(수신 확인)이 오래 없으면 앱을 완전히 종료한다.
     * (주차 후 C2 가 꺼졌는데 앱만 계속 돌며 배터리·GPS 를 쓰는 것 방지)
     *
     *  - 통신 기준: OPTECH 가 폰으로 직접 보내는 비콘 = 우리 데이터를 받고 있다는 수신 확인
     *  1. 시작 후 연결 없음: 송신 시작 후 STARTUP_NO_CONNECTION_EXIT_MS(5분) 동안 수신 확인이 한 번도 없으면
     *     화면이 보이고 있어도 종료한다.
     *  2. 백그라운드 끊김: 한 번 연결된 뒤, 화면(PIP 창·설정 화면 포함)이 안 보이는 상태에서
     *     DISCONNECTED_EXIT_MS(5분) 동안 수신 확인이 없으면 종료한다.
     *     대기 기준 시각 = 마지막 수신 확인 · 백그라운드로 간 시각 중 늦은 쪽
     */
    private fun checkAutoExitWhenDisconnected(nowMs: Long) {
        if (isAutoExitRequested || !prefs.autoExitWhenDisconnected) return

        val exitReason: String = if (lastUnicastBeaconMs == 0L) {
            if (nowMs - serviceStartedMs < STARTUP_NO_CONNECTION_EXIT_MS) return
            "시작 후 ${STARTUP_NO_CONNECTION_EXIT_MS / 60_000}분 동안 OPTECH 와 연결되지 않아 앱을 종료했습니다"
        } else {
            val backgroundSinceMs = AppLifecycleMonitor.backgroundSinceMs
            if (backgroundSinceMs == 0L) return
            val countFromMs = maxOf(lastUnicastBeaconMs, backgroundSinceMs)
            if (nowMs - countFromMs < DISCONNECTED_EXIT_MS) return
            "백그라운드에서 OPTECH 와 ${DISCONNECTED_EXIT_MS / 60_000}분 이상 통신이 없어 앱을 종료했습니다"
        }

        isAutoExitRequested = true
        val lastConfirmText = if (lastUnicastBeaconMs > 0L) {
            SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date(lastUnicastBeaconMs))
        } else {
            "없음"
        }
        BridgeLog.d("[자동 종료] $exitReason (마지막 수신 확인: $lastConfirmText)")
        showAutoExitNotification(exitReason)
        requestAppExit(exitReason)
    }

    /** 화면이 살아 있으면 화면의 완전 종료(Tmap SDK 정리 포함)를 쓰고, 없으면 서비스가 직접 정리한다. */
    private fun requestAppExit(exitReason: String) {
        prefs.lastExitRequestedMs = System.currentTimeMillis()
        Handler(Looper.getMainLooper()).post {
            val exitRequestHandler = AppLifecycleMonitor.exitRequestHandler
            if (exitRequestHandler != null) {
                exitRequestHandler(exitReason)
                return@post
            }
            stopSelf()
            try {
                TmapUISDK.finish()
            } catch (_: Throwable) {
            }
            Handler(Looper.getMainLooper()).postDelayed({
                Process.killProcess(Process.myPid())
            }, AUTO_EXIT_KILL_DELAY_MS)
        }
    }

    /** 종료 후에도 남는 알림 (왜 꺼졌는지 알 수 있게). 누르면 앱을 다시 연다. */
    private fun showAutoExitNotification(exitReason: String) {
        val notificationManager = getSystemService(NotificationManager::class.java) ?: return
        val reopenIntent = Intent(this, MainActivity::class.java)
        val reopenPendingIntent = PendingIntent.getActivity(
            this,
            3,
            reopenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val exitNotification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_safedrive)
            .setColor(ContextCompat.getColor(this, R.color.accent_blue))
            .setContentTitle(getString(R.string.app_name) + " 자동 종료")
            .setContentText(exitReason)
            .setStyle(NotificationCompat.BigTextStyle().bigText(exitReason))
            .setAutoCancel(true)
            .setContentIntent(reopenPendingIntent)
            .build()
        try {
            notificationManager.notify(AUTO_EXIT_NOTIFICATION_ID, exitNotification)
        } catch (_: SecurityException) {
        }
    }

    private fun startUdpSendLoop() {
        serviceScope.launch {
            while (isActive && isRunning.get()) {
                sendCurrentPayload()
                checkBeaconTimeout()
                checkTmapDataStall(System.currentTimeMillis())
                delay(SEND_INTERVAL_MS)
            }
        }
    }

    private fun sendCurrentPayload() {
        val sendDecision = payloadSelector.decide(
            latestNaviState = latestNaviState,
            latestVersion   = latestNaviVersion.get(),
            nowMs           = System.currentTimeMillis()
        )
        logTmapDataGap(sendDecision)
        val payloadState = when (sendDecision) {
            is CarrotPayloadSelector.Decision.SendFresh -> sendDecision.naviState
            CarrotPayloadSelector.Decision.SendEmpty    -> OptechNaviState()
            CarrotPayloadSelector.Decision.Skip         -> return
        }
        val payloadJson = payloadState.toCarrotJson(packetIndex.getAndIncrement()).toString()
        val bytes = payloadJson.toByteArray(Charsets.UTF_8)
        val manualIp = prefs.targetIp
        val targetPort = if (manualIp.isNotEmpty()) CARROT_RECEIVE_PORT else discoveredOptechPort
        val targetIp = manualIp.ifEmpty { discoveredOptechIp }

        val sendResult = localNetworkSockets.send(bytes, targetIp, targetPort)
        if (BridgeLog.isVerbose) {
            val sendKindText = if (sendDecision is CarrotPayloadSelector.Decision.SendFresh) "새 데이터" else "해제(빈 값)"
            val sendResultText = if (sendResult.anySucceeded) "성공" else "실패"
            BridgeLog.v("[상세][송신] $sendKindText → ${targetIp ?: "브로드캐스트"}:$targetPort $sendResultText: $payloadJson")
        }
        if (sendResult.anySucceeded) {
            BridgeStateStore.recordSendResult(true, null)
            BridgeStateStore.setActiveNetwork(sendResult.usedLinkLabels.joinToString(", "))
            val sendRoute = "${targetIp ?: "브로드캐스트"}:$targetPort via ${sendResult.usedLinkLabels.joinToString(", ")}"
            if (sendRoute != lastLoggedSendRoute) {
                lastLoggedSendRoute = sendRoute
                lastLoggedSendError = ""
                BridgeLog.d("[송신] 경로: $sendRoute")
            }
            return
        }

        val sendError = sendResult.lastError ?: return
        val sendErrorText = sendError.message ?: sendError.javaClass.simpleName
        BridgeStateStore.recordSendResult(false, sendErrorText)
        if (sendErrorText != lastLoggedSendError) {
            lastLoggedSendError = sendErrorText
            lastLoggedSendRoute = ""
            BridgeLog.d("[송신] 실패: $sendErrorText (대상=${targetIp ?: "브로드캐스트"}:$targetPort)")
        }
        val nowMs = System.currentTimeMillis()
        if (isRecoverableSendError(sendError) && nowMs - lastSocketRecreateMs > SOCKET_RECREATE_COOLDOWN_MS) {
            lastSocketRecreateMs = nowMs
            BridgeLog.d("[네트워크] 송신 실패(${sendError.message}) → 소켓 다시 열기")
            localNetworkSockets.closeAll()
            refreshSendSockets()
        }
    }

    /** 설정의 네트워크 선택(자동/Wi-Fi/핫스팟)에 맞게 송신 소켓을 맞춘다. */
    private fun refreshSendSockets() {
        val networkMode = prefs.networkMode
        if (networkMode != lastNetworkMode) {
            BridgeLog.d("[네트워크] 선택 변경: ${lastNetworkMode.label} → ${networkMode.label}")
            lastNetworkMode = networkMode
            localNetworkSockets.closeAll()
        }
        val optechIp = prefs.targetIp.ifEmpty { discoveredOptechIp }
        localNetworkSockets.refresh(networkMode, optechIp)
    }

    private fun bindToWifiIfClientMode(socket: DatagramSocket) {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val wifiNet = cm.allNetworks.firstOrNull { net ->
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            } ?: return
            wifiNet.bindSocket(socket)
        } catch (_: Exception) {
        }
    }

    private fun isRecoverableSendError(e: Exception): Boolean {
        val msg = e.message.orEmpty()
        return msg.contains("ENETUNREACH") || msg.contains("ENETDOWN") || msg.contains("EINVAL")
    }

    /**
     * Tmap 안전정보(EDC)가 끊겼을 때:
     *  1. [상세] 끊김 감시: 10초 넘게 안 오면 10초마다 폰 GPS 상태를 기록 ("상세 로그"를 켰을 때만)
     *     → 폰 GPS 까지 끊긴 건지, Tmap 만 멈춘 건지 구분하려는 기록
     *  2. 자동 재시작(설정): 폰 GPS 는 정상인데 30초 넘게 안 오면 Tmap 안전운행을 다시 시작 (1분에 한 번까지)
     */
    private fun checkTmapDataStall(nowMs: Long) {
        val lastTmapDataMs = if (lastEdcEventMs > 0L) lastEdcEventMs else serviceStartedMs
        if (lastTmapDataMs == 0L) return
        val tmapSilentMs = nowMs - lastTmapDataMs
        if (tmapSilentMs < TMAP_SILENCE_WATCH_MS) {
            lastStallWatchLogMs = 0L
            isRestartSkipLoggedForNoGps = false
            return
        }

        if (BridgeLog.isVerbose && nowMs - lastStallWatchLogMs >= TMAP_SILENCE_WATCH_MS) {
            lastStallWatchLogMs = nowMs
            val screenText = if (AppLifecycleMonitor.isInBackground) "백그라운드" else "화면 보임"
            BridgeLog.v(
                "[상세][감시] Tmap 데이터 ${tmapSilentMs / 1000}초 없음 · ${gpsSpeedTracker.describeGpsStatus()} · 앱 $screenText"
            )
        }

        if (!prefs.autoRestartTmapWhenStalled) return
        if (tmapSilentMs < TMAP_RESTART_AFTER_SILENCE_MS) return
        if (nowMs - lastTmapRestartMs < TMAP_RESTART_COOLDOWN_MS) return
        if (!gpsSpeedTracker.hasFreshFix()) {
            // 폰 GPS 까지 끊겼으면 Tmap 을 다시 시작해도 소용없다 (위치·거치 문제)
            if (!isRestartSkipLoggedForNoGps) {
                isRestartSkipLoggedForNoGps = true
                BridgeLog.d("[Tmap 재시작] Tmap 데이터 ${tmapSilentMs / 1000}초 없음, 폰 GPS 도 끊겨 재시작하지 않음 · ${gpsSpeedTracker.describeGpsStatus()}")
            }
            return
        }

        lastTmapRestartMs = nowMs
        isWaitingTmapRestartResult = true
        tmapRestartCount++
        BridgeLog.d(
            "[Tmap 재시작] Tmap 데이터 ${tmapSilentMs / 1000}초 없음 (폰 GPS 정상) → 안전운행 다시 시작 요청 " +
                "(${tmapRestartCount}번째) · ${gpsSpeedTracker.describeGpsStatus()}"
        )
        Handler(Looper.getMainLooper()).post {
            val tmapRestartHandler = AppLifecycleMonitor.tmapRestartHandler
            if (tmapRestartHandler == null) {
                BridgeLog.d("[Tmap 재시작] 앱 화면이 없어 다시 시작하지 못함")
            } else {
                tmapRestartHandler()
            }
        }
    }

    /**
     * Tmap 데이터가 1.5초 넘게 끊겨 OPTECH 로 빈 값(카메라·제한속도 해제)을 보내기 시작할 때와 다시 들어올 때 기록.
     * (OPTECH 화면에서 카메라가 일찍 사라지거나 다시 나타나는 원인 확인용)
     */
    private fun logTmapDataGap(sendDecision: CarrotPayloadSelector.Decision) {
        when (sendDecision) {
            is CarrotPayloadSelector.Decision.SendFresh -> {
                if (isSendingEmptyForGap) BridgeLog.d("[송신] Tmap 데이터 다시 들어옴 → 안전정보 송신 재개")
                isSendingEmptyForGap = false
                hasSentFreshData = true
            }
            CarrotPayloadSelector.Decision.SendEmpty -> {
                if (hasSentFreshData && !isSendingEmptyForGap) {
                    BridgeLog.d("[송신] Tmap 데이터가 ${CarrotPayloadSelector.STALE_LIMIT_MS}ms 넘게 없음 → OPTECH 안전정보 해제 송신")
                }
                isSendingEmptyForGap = true
            }
            CarrotPayloadSelector.Decision.Skip -> Unit
        }
    }

    companion object {
        private const val CHANNEL_ID = "SafeDriveBridgeChannel"
        private const val NOTIFICATION_ID = 1001
        private const val AUTO_EXIT_NOTIFICATION_ID = 1002

        /** 백그라운드에서 이 시간 동안 OPTECH 수신 확인이 없으면 자동 종료 */
        private const val DISCONNECTED_EXIT_MS = 5 * 60_000L
        /** 송신 시작 후 이 시간 동안 OPTECH 수신 확인이 한 번도 없으면 종료 (C2 부팅 시간 포함) */
        private const val STARTUP_NO_CONNECTION_EXIT_MS = 5 * 60_000L
        /** 화면 없이 서비스가 직접 종료할 때 정리를 기다렸다가 프로세스를 끝낼 시간 */
        private const val AUTO_EXIT_KILL_DELAY_MS = 500L
        private const val CARROT_BEACON_PORT = 7705
        private const val CARROT_RECEIVE_PORT = 7706
        private const val SEND_INTERVAL_MS = 300L
        private const val BEACON_TIMEOUT_MS = 10_000L
        private const val SOCKET_RECREATE_COOLDOWN_MS = 5_000L
        private const val BEACON_IDENTITY_KEY = "Carrot2"
        private const val RECEIVE_CONFIRM_TIMEOUT_MS = 3_500L
        private const val EDC_STATS_WINDOW_MS = 10_000L
        /** [상세] 끊김 감시: Tmap 데이터가 이 시간 넘게 없으면 이 간격으로 폰 GPS 상태 기록 */
        private const val TMAP_SILENCE_WATCH_MS = 10_000L
        /** 자동 재시작: Tmap 데이터가 이 시간 넘게 없고 폰 GPS 가 정상이면 다시 시작 */
        private const val TMAP_RESTART_AFTER_SILENCE_MS = 30_000L
        /** 자동 재시작: 다시 시작한 뒤 이 시간 안에는 또 하지 않음 */
        private const val TMAP_RESTART_COOLDOWN_MS = 60_000L
        private const val UNICAST_ADDRESS_REFRESH_MS = 5_000L
        /** 송신에 쓰지 않는 인터페이스 (모바일 데이터·VPN·블루투스 테더링 등) */
        private val EXCLUDED_INTERFACE_KEYWORDS = listOf("rmnet", "ccmni", "wwan", "tun", "ppp", "clat", "dummy", "bt-pan")
        const val ACTION_STOP = "com.optech.safedrivebridge.action.STOP"

        fun start(context: Context) {
            val intent = Intent(context, OptechBridgeService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, OptechBridgeService::class.java))
        }
    }
}
