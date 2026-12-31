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
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Observer
import com.tmapmobility.tmap.tmapsdk.ui.util.TmapUISDK
import kotlinx.coroutines.CoroutineExceptionHandler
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

class OptechBridgeService : Service() {

    /** 송신·비콘·추출 작업에서 예상 못 한 예외가 나도 앱 전체가 죽지 않게 기록만 하고 넘어간다 */
    private val serviceExceptionHandler = CoroutineExceptionHandler { _, unexpectedError ->
        BridgeLog.d("[서비스] 처리 중 오류: ${unexpectedError.javaClass.simpleName} ${unexpectedError.message.orEmpty()}")
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + serviceExceptionHandler)

    /** TmapDataExtractor 는 내부 상태를 가지므로 추출 작업을 한 번에 하나씩, 도착 순서대로 처리한다. */
    private val extractDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val isRunning = AtomicBoolean(false)
    private val extractor = TmapDataExtractor()

    /**
     * 송신을 시작할 때 Tmap LiveData 에 남아 있던 마지막 값.
     * observeForever 로 붙으면 LiveData 가 이 값을 곧바로 다시 주는데, 예전(몇 분 전일 수도 있는) 데이터라
     * 새 데이터처럼 OPTECH 로 보내지 않도록 같은 객체면 무시한다. (SDK 는 위치가 바뀔 때마다 새 Bundle 을 만든다)
     */
    @Volatile private var staleEdcBundle: Bundle? = null
    private lateinit var gpsSpeedTracker: GpsSpeedTracker
    /** 헤드유닛 SafeDriveCarSender 의 차량 GPS·차속 받기 (설정 "차량 데이터 받기"를 켰을 때만 포트를 엶) */
    private lateinit var carDataReceiver: CarDataReceiver

    /** Tmap 데이터가 끊겨 OPTECH 에 빈 값(안전정보 해제)을 보내는 중인지 — 로그용 */
    private var isSendingEmptyForGap = false
    private var hasSentFreshData = false
    /** 마지막으로 새 Tmap 데이터를 보낸 시각과 그때 Tmap 속도 (끊긴 시간·주행 중 여부 판단용, 송신 루프에서만 접근) */
    private var lastFreshSendMs: Long = 0L
    private var lastFreshTmapSpeedKph: Int = -1
    /** 끊김이 길어(TMAP_GAP_SCREEN_MS) 화면에 "Tmap 데이터 끊김"을 표시했는지 */
    private var isTmapGapShownOnScreen = false
    /** 끊김 중 화면에 보여 준 상태 문구 (폰 GPS 상태가 바뀌면 문구를 바꾸고 한 줄 기록) */
    private var shownTmapGapStatusText: String? = null
    /** Tmap 재시작 뒤 데이터가 돌아온 것을 [Tmap 재시작] 로그로 이미 남겼는지 (같은 사건을 [송신] 로그로 또 남기지 않게) */
    @Volatile private var isDataReturnLoggedByRestart = false

    // 실차 검증용: Tmap EDC 이벤트 간격 통계 (extractDispatcher 에서만 접근)
    @Volatile private var lastEdcEventMs: Long = 0L

    // Tmap 끊김 감시·자동 재시작 (송신 루프·메인 스레드에서 접근, 데이터가 돌아오면 EDC 처리에서 초기화)
    private var lastStallWatchLogMs: Long = 0L
    @Volatile private var lastTmapRestartMs: Long = 0L
    @Volatile private var isWaitingTmapRestartResult = false
    @Volatile private var tmapRestartCount: Int = 0
    /** 이번 끊김에서 다시 시작한 횟수 (데이터가 돌아오면 0). TMAP_RESTART_MAX_PER_STALL 번까지만 */
    @Volatile private var tmapRestartCountInStall: Int = 0
    private var isRestartSkipLoggedForNoGps = false
    private var isRestartGiveUpLogged = false
    private var edcStatsWindowStartMs: Long = 0L
    private var edcEventCountInWindow: Int = 0
    private var edcIntervalSumMs: Long = 0L
    private var edcIntervalMaxMs: Long = 0L
    private lateinit var prefs: BridgePrefs

    private lateinit var localNetworkSockets: LocalNetworkSockets
    @Volatile private var lastNetworkMode: BridgeNetworkMode = BridgeNetworkMode.AUTO
    @Volatile private var beaconSocket: DatagramSocket? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val optechLinkMonitor = OptechLinkMonitor()
    private val driveSummaryRecorder = DriveSummaryRecorder()
    private val carDisconnectExitTimer = CarDisconnectExitTimer()
    private lateinit var optechLossNotifier: OptechLossNotifier
    /** 송신 정리(stopBridgeWork)를 이미 했는지. 앱 작업이 닫힐 때와 서비스 종료 때 두 번 불려도 한 번만 */
    private val isBridgeWorkStopped = AtomicBoolean(false)

    /** [상세][송신] 거리만 바뀐 송신은 가끔만 남긴다 (송신 루프에서만 접근) */
    private val sentPayloadLogThrottle = VerboseLogThrottle()

    private val payloadSelector = CarrotPayloadSelector()
    private val packetIndex = AtomicInteger(0)

    /** 추출한 최신 상태와 그 버전 (둘을 따로 두면 송신 루프가 예전 상태를 새 버전으로 보내고 새 상태를 건너뛸 수 있어 한 객체로 묶는다) */
    private data class TmapSnapshot(val version: Long, val naviState: OptechNaviState)
    @Volatile private var latestTmapSnapshot: TmapSnapshot? = null
    @Volatile private var discoveredOptechIp: String? = null
    @Volatile private var discoveredOptechPort: Int = CARROT_RECEIVE_PORT
    @Volatile private var lastBeaconMs: Long = 0L

    /** 폰 IP 로 직접(유니캐스트) 온 비콘의 마지막 수신 시각. 수신부가 우리 패킷을 받고 있다는 증거. */
    @Volatile private var lastUnicastBeaconMs: Long = 0L

    /** 이번 송신을 시작한 시각 (자동 종료의 C2 부팅 대기 계산용) */
    @Volatile private var serviceStartedMs: Long = 0L
    /** 자동 종료를 이미 요청했는지 (한 번만. 비콘 루프·송신 루프가 동시에 확인해도 한 번만 실행되게 원자적으로) */
    private val isAutoExitRequested = AtomicBoolean(false)

    /** 진단 로그용: 마지막으로 기록한 OPTECH 주행 상태 / 송신 경로 / 송신 오류 */
    @Volatile private var lastLoggedOnroad: Boolean? = null
    @Volatile private var lastLoggedSendRoute = ""
    @Volatile private var lastLoggedSendError = ""

    /** 폰의 로컬 IPv4 별 유니캐스트 비콘 수신 소켓 (IP → 소켓) */
    private val unicastBeaconSockets = ConcurrentHashMap<String, DatagramSocket>()
    private val unicastBeaconJobs = ConcurrentHashMap<String, Job>()
    @Volatile private var lastSocketRecreateMs: Long = 0L
    /** 이번 송신 실패가 이어지는 동안 소켓을 다시 연 횟수 (성공하면 0). SOCKET_RECREATE_MAX_PER_FAILURE 번까지만 */
    private var socketRecreateCountInFailure: Int = 0

    private val edcObserver = Observer<Any?> { data ->
        val bundle = data as? Bundle ?: return@Observer
        if (!isRunning.get()) return@Observer
        if (bundle === staleEdcBundle) return@Observer
        serviceScope.launch(extractDispatcher) {
            if (!isRunning.get()) return@launch
            recordEdcEventInterval()
            val extractedState = extractor.extract(
                bundle            = bundle,
                ignoreMobileCam   = prefs.ignoreMobileCam,
                decelForRearCam   = prefs.decelForRearCam,
                decelForMobileCam = prefs.decelForMobileCam,
                fallbackSpeedMps  = gpsSpeedTracker.freshSpeedMps(),
                carSpeedKph       = carDataReceiver.freshVehicleSpeedKph()
            )
            if (!isRunning.get()) return@launch
            BridgeStateStore.updateNaviState(extractedState, tmapDataElapsedMs = SystemClock.elapsedRealtime())
            BridgeStateStore.setTmapStatus("Tmap 안전정보 수신 중", ready = true)
            val nextVersion = (latestTmapSnapshot?.version ?: 0L) + 1L
            latestTmapSnapshot = TmapSnapshot(nextVersion, extractedState)
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = BridgePrefs(this)
        BridgeLog.init(this)
        gpsSpeedTracker = GpsSpeedTracker(this)
        carDataReceiver = CarDataReceiver(
            isReceiveEnabled = { prefs.receiveCarData },
            onListenStarted  = { prefs.markCarDataListenStarted() },
            onPacketAccepted = {
                if (prefs.markCarDataReceived()) {
                    BridgeLog.d("[차량] 헤드유닛 패키지에서 처음 받음 → 이제 켤 때 설치 안내를 띄우지 않음")
                }
            },
            ackSender        = CarAckSender(getSystemService(ConnectivityManager::class.java))
        )
        localNetworkSockets = LocalNetworkSockets(this)
        createNotificationChannel()
        optechLossNotifier = OptechLossNotifier(this).also { it.createChannel() }
        startAsForeground()
        acquireWakeLock()
        BridgeWidgetUpdater.startWatching(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        // 알림·위젯의 "앱 종료": 화면이 있으면 화면의 완전 종료, 없으면 서비스가 직접 정리
        if (intent?.action == ACTION_EXIT_APP) {
            BridgeLog.d("[앱] ${intent.getStringExtra(EXTRA_EXIT_SOURCE_LABEL) ?: "알림"}에서 앱 종료")
            requestAppExit(exitReason = null)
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
            isAutoExitRequested.set(false)
            BridgeStateStore.setServiceRunning(true)
            BridgeStateStore.resetSessionCounters()
            BridgeLog.d(
                "[서비스] 송신 시작 (앱=v${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE}), " +
                    "네트워크=${prefs.networkMode.label}, " +
                    "수동IP=${prefs.targetIp.ifEmpty { "없음" }}, 후면카메라감속=${prefs.decelForRearCam}, " +
                    "이동식카메라감속=${prefs.decelForMobileCam}, 이동식카메라제외=${prefs.ignoreMobileCam}, " +
                    "차량데이터받기=${prefs.receiveCarData}, 끊김알림=${prefs.alertOptechLossWhileDriving}, " +
                    "자동종료=${prefs.autoExitWhenDisconnected}, 차량끊김종료=${prefs.autoExitWhenCarDisconnected})"
            )
            latestTmapSnapshot = null
            payloadSelector.reset()
            // 시작 로그에 이미 네트워크 선택이 있으므로 "선택 변경" 로그가 또 나오지 않게 맞춰 둔다
            lastNetworkMode = prefs.networkMode
            // 송신 소켓은 아래 주소 확인 루프(IO 스레드)가 바로 연다 (인터페이스 조회·소켓 열기를 메인 스레드에서 하지 않게)
            gpsSpeedTracker.start()
            CoroutineScope(Dispatchers.Main).launch {
                staleEdcBundle = TmapUISDK.observableEDCData.value as? Bundle
                TmapUISDK.observableEDCData.observeForever(edcObserver)
            }
            startBeaconListenLoop()
            startUnicastBeaconWatchLoop()
            startUdpSendLoop()
            serviceScope.launch { carDataReceiver.runReceiveLoop(isServiceRunning = { isRunning.get() }) }
        }
        // 시스템이 서비스를 정리해도 다시 띄우지 않는다.
        // (다시 떠도 화면과 Tmap SDK 가 없으면 보낼 안전정보가 없고, 알림만 남는다)
        return START_NOT_STICKY
    }

    /**
     * 최근 앱 목록에서 앱을 밀어서 닫으면 송신도 함께 끝낸다.
     * 이때는 onDestroy 가 불리기 전에 프로세스가 끝날 수 있어, 주행 요약 저장과 위젯 "중지됨" 표시를 여기서 바로 한다.
     * (2026-12-31 로그: 이렇게 닫은 6번 중 5번은 onDestroy 의 "송신 중지"가 없었음)
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        BridgeLog.d("[서비스] 앱 작업이 닫혀 송신을 종료합니다")
        AppLifecycleMonitor.clearScreenHandlers()
        stopBridgeWork()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Tmap EDC 이벤트가 몇 ms 간격으로 오는지 10초마다 상세 로그로 남긴다.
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
        tmapRestartCountInStall = 0
        if (isWaitingTmapRestartResult) {
            isWaitingTmapRestartResult = false
            isDataReturnLoggedByRestart = true
            BridgeLog.d("[Tmap 재시작] Tmap 데이터 다시 들어옴 → 안전정보 송신 재개 (재시작 요청 ${(nowMs - lastTmapRestartMs) / 1000}초 뒤)")
        }
        if (edcStatsWindowStartMs == 0L) edcStatsWindowStartMs = nowMs

        // 10초 통계는 상세 로그로만 (끊김은 [송신] 로그가 끊긴 시간과 함께 남긴다)
        val isStatsWindowDone = nowMs - edcStatsWindowStartMs >= EDC_STATS_WINDOW_MS && edcEventCountInWindow > 0
        if (isStatsWindowDone && BridgeLog.isVerbose) {
            val averageIntervalMs = edcIntervalSumMs / edcEventCountInWindow
            BridgeLog.v(
                "[상세][EDC] 최근 ${(nowMs - edcStatsWindowStartMs) / 1000}초: 이벤트 ${edcEventCountInWindow}회, " +
                    "평균 간격 ${averageIntervalMs}ms, 최대 간격 ${edcIntervalMaxMs}ms, " +
                    "GPS 속도=${gpsSpeedTracker.freshSpeedMps()?.let { "%.1fkm/h".format(Locale.US, it * 3.6) } ?: "없음"}"
            )
        }
        if (isStatsWindowDone) {
            edcStatsWindowStartMs = nowMs
            edcEventCountInWindow = 0
            edcIntervalSumMs = 0L
            edcIntervalMaxMs = 0L
        }
    }

    override fun onDestroy() {
        stopBridgeWork()
        super.onDestroy()
    }

    /** 송신을 멈추고 소켓·위치·화면 상태를 정리한다. 메인 스레드에서 부른다 */
    private fun stopBridgeWork() {
        if (!isBridgeWorkStopped.compareAndSet(false, true)) return
        // 송신을 실제로 시작했던 경우만 "송신 중지"를 남긴다 (종료 직후 시작 요청을 무시한 경우 등은 제외)
        val wasRunning = isRunning.getAndSet(false)
        if (wasRunning) {
            BridgeLog.d("[서비스] 송신 중지")
            saveDriveSummary()
        }
        optechLossNotifier.cancel()
        // 메인 스레드라 바로 해제한다
        try {
            TmapUISDK.observableEDCData.removeObserver(edcObserver)
        } catch (_: Throwable) {
        }
        gpsSpeedTracker.stop()
        carDataReceiver.close()
        serviceScope.cancel()
        // 소켓을 먼저 닫고(뒤늦게 도는 작업이 다시 열지 못하게 막음) 화면 상태는 마지막에 초기화한다
        localNetworkSockets.shutdown()
        try { beaconSocket?.close() } catch (_: Exception) {}
        closeAllUnicastBeaconSockets()
        beaconSocket = null
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        BridgeStateStore.setServiceRunning(false)
        // 앱 종료면 곧 프로세스가 끝나므로 위젯을 기다리지 않고 바로 "중지됨"으로 바꾼다
        BridgeWidgetUpdater.refresh(this)
    }

    /** 이번 주행을 한 건으로 요약해 저장한다 (설정 → 로그에서 확인). 거의 움직이지 않았으면 남기지 않는다 */
    private fun saveDriveSummary() {
        val driveSummary = driveSummaryRecorder.finish(
            optechLossStats   = optechLinkMonitor.finish(System.currentTimeMillis()),
            passedCameraCount = extractor.passedCameraCount
        ) ?: return
        val driveSummaryText = driveSummary.toDisplayText()
        prefs.addDriveSummary(driveSummaryText)
        BridgeLog.d("[주행 요약] ${driveSummaryText.replace("\n", " · ")}")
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
        // 알림의 "앱 종료": 외부에 열려 있지 않은 이 서비스로 보내, 화면이 있으면 화면의 완전 종료(Tmap SDK 정리 포함)를 쓴다
        // (예전처럼 화면(MainActivity)으로 보내면 다른 앱도 같은 동작으로 이 앱을 종료시킬 수 있었다)
        val exitAppIntent = Intent(this, OptechBridgeService::class.java).setAction(ACTION_EXIT_APP)
        val exitAppPendingIntent = PendingIntent.getService(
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
        // 서비스가 끝난 뒤 늦게 도는 작업이 지울 수 없는 알림을 다시 띄우지 않게
        if (!isRunning.get()) return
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
                            // 비콘 끊김 확인은 송신 루프(0.3초마다)가 한다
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
        // 서비스 종료와 겹쳐 늦게 처리되는 비콘이 화면 상태·알림·소켓을 되살리지 않게
        if (!isRunning.get()) return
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
        if (!isRunning.get()) return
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
        val vehicleSpeedKph = currentVehicleSpeedKph(now)
        driveSummaryRecorder.tick(now, vehicleSpeedKph, isFeedingCarGps = CarLocationHub.isFeedingTmapLocation)
        checkOptechLossWhileMoving(now, vehicleSpeedKph)
        checkAutoExitWhenDisconnected(now)
        checkAutoExitWhenCarDisconnected(now, vehicleSpeedKph)
    }

    /** 지금 속도 km/h: 차량 차속 → 최근 Tmap 속도 → 폰 GPS 속도 (모두 없으면 null) */
    private fun currentVehicleSpeedKph(nowMs: Long): Double? {
        carDataReceiver.freshVehicleSpeedKph()?.let { return it }
        val recentTmapSpeedKph = latestTmapSnapshot?.naviState
            ?.takeIf { nowMs - it.updatedAtMs in 0..TMAP_SPEED_FRESH_MS }
            ?.tmapSpeedKph
            ?.takeIf { it >= 0 }
        return recentTmapSpeedKph?.toDouble() ?: gpsSpeedTracker.freshSpeedMps()?.let { it * 3.6 }
    }

    /** 이동 중 OPTECH 수신 확인이 끊기면 알리고, 다시 연결되면 알림을 바꾼다 */
    private fun checkOptechLossWhileMoving(nowMs: Long, vehicleSpeedKph: Double?) {
        val linkEvent = optechLinkMonitor.update(
            nowMs           = nowMs,
            lastConfirmedMs = lastUnicastBeaconMs,
            isConfirmed     = BridgeStateStore.uiState.value.optechReceiveConfirmed,
            vehicleSpeedKph = vehicleSpeedKph
        )
        // 송신을 멈추는 중이면 stopBridgeWork 가 지운 알림을 다시 띄우지 않는다
        if (linkEvent == null || !isRunning.get()) return
        when (linkEvent) {
            is OptechLinkMonitor.LinkEvent.LostWhileMoving -> {
                val isAlertEnabled = prefs.alertOptechLossWhileDriving
                BridgeLog.d("[OPTECH] 이동 중 연결 끊김 ${linkEvent.lostMs / 1000}초째 (알림 ${if (isAlertEnabled) "띄움" else "꺼 둠"})")
                if (isAlertEnabled) optechLossNotifier.showLost()
            }
            is OptechLinkMonitor.LinkEvent.Recovered -> {
                BridgeLog.d("[OPTECH] 이동 중 끊긴 연결이 ${linkEvent.lostMs / 1000}초 만에 돌아옴")
                if (prefs.alertOptechLossWhileDriving) optechLossNotifier.showRecovered(linkEvent.lostMs)
            }
        }
    }

    /** 시동을 꺼 차량 연결이 끊기고 차가 멈춘 채 1분이 지나면 앱을 끝낸다 (조건: CarDisconnectExitTimer) */
    private fun checkAutoExitWhenCarDisconnected(nowMs: Long, vehicleSpeedKph: Double?) {
        if (isAutoExitRequested.get() || !prefs.autoExitWhenCarDisconnected) return
        val uiState = BridgeStateStore.uiState.value
        val isExitDue = carDisconnectExitTimer.shouldExit(
            nowMs           = nowMs,
            carDataSilentMs = carDataReceiver.silentMs(),
            vehicleSpeedKph = vehicleSpeedKph,
            isOptechDriving = uiState.optechReceiveConfirmed && uiState.optechOnroad,
            isAppScreenOpen = AppLifecycleMonitor.isFullScreenShown
        )
        if (isExitDue) {
            requestAutoExit("차량 연결이 끊기고 ${CarDisconnectExitTimer.EXIT_AFTER_MS / 60_000}분이 지나 앱을 종료했습니다")
        }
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
        if (isAutoExitRequested.get() || !prefs.autoExitWhenDisconnected) return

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

        requestAutoExit(exitReason)
    }

    /** 사유를 로그와 알림으로 남기고 앱을 끝낸다. 여러 조건이 겹쳐도 한 번만 */
    private fun requestAutoExit(exitReason: String) {
        if (!isAutoExitRequested.compareAndSet(false, true)) return
        val lastConfirmText = if (lastUnicastBeaconMs > 0L) {
            SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date(lastUnicastBeaconMs))
        } else {
            "없음"
        }
        BridgeLog.d("[자동 종료] $exitReason (마지막 수신 확인: $lastConfirmText)")
        showAutoExitNotification(exitReason)
        requestAppExit(exitReason)
    }

    /**
     * 화면이 살아 있으면 화면의 완전 종료(Tmap SDK 정리 포함)를 쓰고, 없으면 서비스가 직접 정리한다.
     * @param exitReason 자동 종료 사유 (알림의 "앱 종료"처럼 사용자가 끈 경우 null)
     */
    private fun requestAppExit(exitReason: String?) {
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
        if (!isRunning.get()) return
        val tmapSnapshot = latestTmapSnapshot
        val sendDecisionMs = System.currentTimeMillis()
        val sendDecision = payloadSelector.decide(
            latestNaviState = tmapSnapshot?.naviState,
            latestVersion   = tmapSnapshot?.version ?: 0L,
            nowMs           = sendDecisionMs
        )
        val isFirstEmptyOfGap = logTmapDataGap(sendDecision, sendDecisionMs)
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
        // [상세] 빈 값은 0.3초마다 같은 내용이라 끊김이 시작될 때 한 번만 남긴다
        val isVerboseSendLogged = sendDecision is CarrotPayloadSelector.Decision.SendFresh || isFirstEmptyOfGap
        if (BridgeLog.isVerbose && isVerboseSendLogged) {
            val sendKindText = if (sendDecision is CarrotPayloadSelector.Decision.SendFresh) "새 데이터" else "해제(빈 값)"
            val sendResultText = if (sendResult.anySucceeded) "성공" else "실패"
            val sendLogTitle = "$sendKindText → ${targetIp ?: "브로드캐스트"}:$targetPort $sendResultText"
            // 거리만 줄어든 송신은 1분에 한 번만 (매초의 거리는 [상세][Tmap] 의 "보냄"에 있음)
            val sendLogKey = sendLogTitle + VerboseLogThrottle.jsonContentKey(payloadJson)
            if (sentPayloadLogThrottle.shouldLog(sendLogKey, sendDecisionMs, SAME_PAYLOAD_LOG_INTERVAL_MS)) {
                BridgeLog.v("[상세][송신] $sendLogTitle: $payloadJson")
            }
        }
        if (sendResult.anySucceeded) {
            socketRecreateCountInFailure = 0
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

        val sendError = sendResult.lastError
        if (sendError == null) {
            // 보낼 곳이 하나도 없음 (열린 소켓에 브로드캐스트 주소가 없는 경우 등)
            BridgeStateStore.recordSendResult(false, SEND_ERROR_NO_TARGET)
            logSendFailureOnce(SEND_ERROR_NO_TARGET, targetIp, targetPort)
            return
        }
        val sendErrorText = sendError.message ?: sendError.javaClass.simpleName
        BridgeStateStore.recordSendResult(false, sendErrorText)
        // "쓸 네트워크 없음"은 [네트워크] 경고가 이미 같은 상황을 남기므로 여기서는 기록하지 않는다
        if (sendError !is LocalNetworkSockets.NoUsableNetworkException) {
            logSendFailureOnce(sendErrorText, targetIp, targetPort)
        }
        // 소켓 다시 열기: 실패가 이어지는 동안 SOCKET_RECREATE_MAX_PER_FAILURE 번까지만 (경로 문제는 다시 열어도 안 풀림)
        val nowMs = System.currentTimeMillis()
        val canRecreateSockets = isRecoverableSendError(sendError) &&
            socketRecreateCountInFailure < SOCKET_RECREATE_MAX_PER_FAILURE &&
            nowMs - lastSocketRecreateMs > SOCKET_RECREATE_COOLDOWN_MS
        if (canRecreateSockets) {
            lastSocketRecreateMs = nowMs
            socketRecreateCountInFailure++
            BridgeLog.d("[네트워크] 송신 소켓 다시 열기 (${socketRecreateCountInFailure}/${SOCKET_RECREATE_MAX_PER_FAILURE}번째)")
            localNetworkSockets.closeAll()
            refreshSendSockets()
        }
    }

    /** 송신 실패는 오류 내용이 바뀔 때만 한 줄 남긴다 */
    private fun logSendFailureOnce(sendErrorText: String, targetIp: String?, targetPort: Int) {
        if (sendErrorText == lastLoggedSendError) return
        lastLoggedSendError = sendErrorText
        lastLoggedSendRoute = ""
        BridgeLog.d("[송신] 실패: $sendErrorText (대상=${targetIp ?: "브로드캐스트"}:$targetPort)")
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
     *     - Tmap 데이터를 한 번이라도 받은 뒤에만 한다 (시작 직후 SDK 초기화 지연·키 오류는 재시작으로 안 풀림)
     *     - 한 번 끊긴 동안 TMAP_RESTART_MAX_PER_STALL 번까지만 한다 (주차 중 등 계속 안 올 때 끝없이 반복하지 않게)
     */
    private fun checkTmapDataStall(nowMs: Long) {
        val lastTmapDataMs = if (lastEdcEventMs > 0L) lastEdcEventMs else serviceStartedMs
        if (lastTmapDataMs == 0L) return
        val tmapSilentMs = nowMs - lastTmapDataMs
        if (tmapSilentMs < TMAP_SILENCE_WATCH_MS) {
            lastStallWatchLogMs = 0L
            isRestartSkipLoggedForNoGps = false
            isRestartGiveUpLogged = false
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
        if (lastEdcEventMs == 0L) return
        if (tmapSilentMs < TMAP_RESTART_AFTER_SILENCE_MS) return
        if (nowMs - lastTmapRestartMs < TMAP_RESTART_COOLDOWN_MS) return
        if (tmapRestartCountInStall >= TMAP_RESTART_MAX_PER_STALL) {
            if (!isRestartGiveUpLogged) {
                isRestartGiveUpLogged = true
                BridgeLog.d(
                    "[Tmap 재시작] ${TMAP_RESTART_MAX_PER_STALL}번 다시 시작해도 Tmap 데이터가 안 와서 더 하지 않음 " +
                        "(데이터가 다시 들어오면 초기화) · ${gpsSpeedTracker.describeGpsStatus()}"
                )
            }
            return
        }
        if (!gpsSpeedTracker.hasFreshFix()) {
            // 폰 GPS 까지 끊겼으면 Tmap 을 다시 시작해도 소용없다 (위치·거치 문제)
            if (!isRestartSkipLoggedForNoGps) {
                isRestartSkipLoggedForNoGps = true
                BridgeLog.d("[Tmap 재시작] Tmap 데이터 ${tmapSilentMs / 1000}초 없음, 폰 GPS 도 끊겨 재시작하지 않음 · ${gpsSpeedTracker.describeGpsStatus()}")
            }
            return
        }

        lastTmapRestartMs = nowMs
        val gpsStatusText = gpsSpeedTracker.describeGpsStatus()
        Handler(Looper.getMainLooper()).post {
            // 화면(지도)이 있어 실제로 다시 시작했을 때만 횟수·결과 대기를 올린다
            val tmapRestartHandler = AppLifecycleMonitor.tmapRestartHandler
            if (tmapRestartHandler == null) {
                BridgeLog.d("[Tmap 재시작] Tmap 데이터 ${tmapSilentMs / 1000}초 없음, 앱 화면이 없어 다시 시작하지 못함")
                return@post
            }
            tmapRestartCountInStall++
            tmapRestartCount++
            BridgeLog.d(
                "[Tmap 재시작] Tmap 데이터 ${tmapSilentMs / 1000}초 없음 (폰 GPS 정상) → 안전운행 다시 시작 요청 " +
                    "(이번 끊김 ${tmapRestartCountInStall}/${TMAP_RESTART_MAX_PER_STALL}, 누적 ${tmapRestartCount}번) · $gpsStatusText"
            )
            val isRestartStarted = tmapRestartHandler()
            if (isRestartStarted) isWaitingTmapRestartResult = true
        }
    }

    /**
     * Tmap 데이터가 1.5초 넘게 끊겨 OPTECH 로 빈 값(카메라·제한속도 해제)을 보내는 구간을 기록한다.
     *  - 정차 중·실내처럼 위치가 거의 안 바뀌면 Tmap 이 2~7초 간격으로만 데이터를 줘서 짧은 끊김이 계속 생긴다.
     *    (2026-12-27 20:13~20:16 로그: 속도 0, EDC 간격 2초 → 7.4초 반복)
     *    그래서 시작·재개를 한 줄씩 남기지 않고, 다시 들어올 때 끊긴 시간을 한 줄로 남긴다.
     *    일반 로그는 주행 중(Tmap 속도 MOVING_SPEED_KPH 이상)에 TMAP_GAP_LOG_MS 넘게 끊긴 경우만, 나머지는 상세 로그로.
     *  - 화면의 "Tmap 데이터 끊김" 표시와 카메라·제한속도 지우기는 TMAP_GAP_SCREEN_MS 넘게 끊겼을 때만 한다.
     *    (짧은 끊김마다 바꾸면 화면이 계속 깜빡여 연결이 끊긴 것처럼 보인다)
     * @return 이번 송신이 끊김이 시작되고 처음 보내는 빈 값인지
     */
    private fun logTmapDataGap(sendDecision: CarrotPayloadSelector.Decision, nowMs: Long): Boolean = when (sendDecision) {
        is CarrotPayloadSelector.Decision.SendFresh -> {
            val currentTmapSpeedKph = sendDecision.naviState.tmapSpeedKph
            val tmapGapMs = nowMs - lastFreshSendMs
            val gapSpeedKph = maxOf(lastFreshTmapSpeedKph, currentTmapSpeedKph)
            // 화면에 끊김을 표시할 만큼 길었거나, 주행 중에 끊긴 경우만 눈에 띄는 끊김으로 본다
            val isNotableGap = isSendingEmptyForGap &&
                (isTmapGapShownOnScreen || (gapSpeedKph >= MOVING_SPEED_KPH && tmapGapMs >= TMAP_GAP_LOG_MS))
            if (isNotableGap) driveSummaryRecorder.recordTmapGap(tmapGapMs)
            if (isSendingEmptyForGap && !isDataReturnLoggedByRestart) {
                val tmapGapText = String.format(Locale.US, "%.1f", tmapGapMs / 1000.0)
                val gapLogText = "Tmap 데이터 ${tmapGapText}초 끊겼다 다시 들어옴 (Tmap 속도 ${gapSpeedKph}km/h, 그동안 OPTECH 안전정보 해제 송신)"
                if (isNotableGap) {
                    BridgeLog.d("[송신] $gapLogText")
                } else {
                    BridgeLog.v("[상세][송신] $gapLogText")
                }
            }
            isDataReturnLoggedByRestart = false
            isSendingEmptyForGap = false
            isTmapGapShownOnScreen = false
            shownTmapGapStatusText = null
            hasSentFreshData = true
            lastFreshSendMs = nowMs
            lastFreshTmapSpeedKph = currentTmapSpeedKph
            false
        }
        CarrotPayloadSelector.Decision.SendEmpty -> {
            // 시작 직후 첫 데이터 전의 빈 값은 끊김이 아니다
            if (!hasSentFreshData) {
                false
            } else {
                val isGapStarting = !isSendingEmptyForGap
                isSendingEmptyForGap = true
                val tmapGapMs = nowMs - lastFreshSendMs
                if (tmapGapMs >= TMAP_GAP_SCREEN_MS) showLongTmapGap(tmapGapMs)
                isGapStarting
            }
        }
        CarrotPayloadSelector.Decision.Skip -> false
    }

    /**
     * Tmap 데이터가 TMAP_GAP_SCREEN_MS 넘게 끊겼을 때 화면 표시·기록.
     * 폰 GPS 도 위치를 못 잡고 있으면 Tmap 도 위치가 없어 멈춘 것이므로 "GPS 신호 없음"으로 구분해 보여 준다.
     * (2026-12-28 05:33~05:42 로그: 폰 GPS 와 Tmap 이 같은 순간 멈췄고, 폰 GPS 가 다시 잡히자 Tmap 도 돌아옴)
     * 끊김 중 폰 GPS 가 잡히거나 끊기면 문구를 바꾸고 한 줄 남긴다 → Tmap 이 GPS 를 따라 돌아오는지 확인용.
     */
    private fun showLongTmapGap(tmapGapMs: Long) {
        // 약한 신호에서 위치가 띄엄띄엄 들어와도 문구·로그가 몇 초마다 바뀌지 않게:
        // "없음" → "잡힘"은 바로, "잡힘" → "없음"은 PHONE_GPS_LOST_MS 동안 못 받았을 때만
        val wasPhoneGpsAlive = shownTmapGapStatusText == TMAP_GAP_STATUS_GPS_ALIVE
        val phoneGpsFixAgeMs = gpsSpeedTracker.lastFixAgeMs()
        val isPhoneGpsAlive = if (wasPhoneGpsAlive) {
            phoneGpsFixAgeMs != null && phoneGpsFixAgeMs < PHONE_GPS_LOST_MS
        } else {
            gpsSpeedTracker.hasFreshFix()
        }
        val gapStatusText = if (isPhoneGpsAlive) TMAP_GAP_STATUS_GPS_ALIVE else TMAP_GAP_STATUS_GPS_LOST
        if (!isTmapGapShownOnScreen) {
            isTmapGapShownOnScreen = true
            BridgeLog.d(
                "[송신] Tmap 데이터가 ${TMAP_GAP_SCREEN_MS / 1000}초 넘게 없음 → OPTECH 안전정보 해제 송신 중 · " +
                    gpsSpeedTracker.describeGpsStatus()
            )
            val lastNaviState = BridgeStateStore.uiState.value.naviState
            BridgeStateStore.updateNaviState(OptechNaviState(roadName = lastNaviState.roadName))
        } else if (gapStatusText != shownTmapGapStatusText) {
            val gpsChangeText = if (isPhoneGpsAlive) "다시 잡힘" else "끊김"
            BridgeLog.d("[위치] 폰 GPS $gpsChangeText (Tmap 데이터는 ${tmapGapMs / 1000}초째 없음) · ${gpsSpeedTracker.describeGpsStatus()}")
        }
        if (gapStatusText != shownTmapGapStatusText) {
            shownTmapGapStatusText = gapStatusText
            BridgeStateStore.setTmapStatus(gapStatusText, ready = false)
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
        /** 송신 실패가 이어지는 동안 소켓을 다시 열어 보는 최대 횟수 */
        private const val SOCKET_RECREATE_MAX_PER_FAILURE = 2
        private const val SEND_ERROR_NO_TARGET = "보낼 주소 없음 (브로드캐스트 주소가 있는 네트워크 없음)"
        private const val BEACON_IDENTITY_KEY = "Carrot2"
        private const val RECEIVE_CONFIRM_TIMEOUT_MS = 3_500L
        private const val EDC_STATS_WINDOW_MS = 10_000L
        /** Tmap 끊김: 주행 중 이보다 길게 끊겼다 다시 들어오면 일반 로그로 남긴다 */
        private const val TMAP_GAP_LOG_MS = 3_000L
        /** Tmap 끊김 로그: 이 속도 이상이면 주행 중으로 본다 (정차 중에는 Tmap 이 원래 드물게 보냄) */
        private const val MOVING_SPEED_KPH = 10
        /** 지금 속도로 쓸 Tmap 속도의 최대 나이 (이보다 오래됐으면 폰 GPS 속도) */
        private const val TMAP_SPEED_FRESH_MS = 3_000L
        /** [상세][송신]: 거리만 다른 같은 내용은 이 간격으로만 남긴다 */
        private const val SAME_PAYLOAD_LOG_INTERVAL_MS = 60_000L
        private const val TMAP_GAP_STATUS_GPS_ALIVE = "Tmap 데이터 끊김 (안전정보 해제 송신 중)"
        private const val TMAP_GAP_STATUS_GPS_LOST = "GPS 신호 없음 · 위치 잡는 중 (안전정보 해제 송신 중)"
        /** Tmap 끊김 중 폰 GPS 를 "끊김"으로 볼 시간 (위치를 이만큼 못 받으면) */
        private const val PHONE_GPS_LOST_MS = 10_000L
        /** Tmap 끊김: 이보다 길게 끊기면 화면에 "Tmap 데이터 끊김"을 표시하고 카메라·제한속도를 지운다 */
        private const val TMAP_GAP_SCREEN_MS = 10_000L
        /** [상세] 끊김 감시: Tmap 데이터가 이 시간 넘게 없으면 이 간격으로 폰 GPS 상태 기록 */
        private const val TMAP_SILENCE_WATCH_MS = 10_000L
        /** 자동 재시작: Tmap 데이터가 이 시간 넘게 없고 폰 GPS 가 정상이면 다시 시작 */
        private const val TMAP_RESTART_AFTER_SILENCE_MS = 30_000L
        /** 자동 재시작: 다시 시작한 뒤 이 시간 안에는 또 하지 않음 */
        private const val TMAP_RESTART_COOLDOWN_MS = 60_000L
        /** 자동 재시작: 한 번 끊긴 동안 최대 횟수 (데이터가 다시 들어오면 초기화) */
        private const val TMAP_RESTART_MAX_PER_STALL = 3
        private const val UNICAST_ADDRESS_REFRESH_MS = 5_000L
        /** 송신에 쓰지 않는 인터페이스 (모바일 데이터·VPN·블루투스 테더링 등) */
        private val EXCLUDED_INTERFACE_KEYWORDS = listOf("rmnet", "ccmni", "wwan", "tun", "ppp", "clat", "dummy", "bt-pan")
        const val ACTION_STOP = "com.optech.safedrivebridge.action.STOP"
        /** 알림의 "앱 종료" */
        const val ACTION_EXIT_APP = "com.optech.safedrivebridge.action.EXIT_APP"
        /** 앱 종료를 누른 곳 (로그용, 없으면 알림) */
        private const val EXTRA_EXIT_SOURCE_LABEL = "exit_source_label"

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

        /** 송신 중일 때 앱 완전 종료 요청 (위젯의 종료 버튼). 알림의 "앱 종료"와 같은 처리 */
        fun requestExit(context: Context, exitSourceLabel: String) {
            context.startService(
                Intent(context, OptechBridgeService::class.java)
                    .setAction(ACTION_EXIT_APP)
                    .putExtra(EXTRA_EXIT_SOURCE_LABEL, exitSourceLabel)
            )
        }
    }
}
