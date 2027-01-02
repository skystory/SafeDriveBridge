package com.optech.safedrivebridge

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Rational
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.optech.safedrivebridge.databinding.ActivityMainBinding
import com.tmapmobility.tmap.tmapsdk.ui.data.LocationInitParam
import com.tmapmobility.tmap.tmapsdk.ui.data.MapSetting
import com.tmapmobility.tmap.tmapsdk.ui.fragment.NavigationFragment
import com.tmapmobility.tmap.tmapsdk.ui.util.TmapUISDK
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: BridgePrefs
    private val builtInKeyUsageGuard by lazy { BuiltInKeyUsageGuard(prefs) }

    private var navigationFragment: NavigationFragment? = null
    private var initializedApiKey: String? = null
    private var isInitializingSdk = false
    /**
     * 앱이 직접 다른 화면(설정·권한·배터리·설치 화면)을 여는 중인지.
     * 안드로이드 11 이하는 이때도 onUserLeaveHint 가 불려 자동 PIP 로 바뀌므로 막는다.
     */
    private var isOpeningOwnScreen = false

    /** 종료 버튼을 여러 번 눌러도 종료 처리는 한 번만 */
    private var isExitingApp = false
    /** 종료 직후 다시 열린 화면을 바로 닫는 중 (Tmap SDK 를 초기화한 적이 없으므로 SDK 종료는 건너뜀) */
    private var isClosingRightAfterExit = false
    /** [오디오] 로그: 마지막으로 기록한 "다른 앱 소리 자동 줄이기" 값 (같은 값이면 다시 기록하지 않음) */
    private var lastLoggedMusicVolumeAutoControl: Boolean? = null
    /** [Tmap] 로그: 마지막으로 기록한 백그라운드 동작 유지 설정 결과 */
    private var lastLoggedBackgroundKeepResult: Boolean? = null

    /** 서비스 → 화면 요청 처리기 (onDestroy 에서 자기 것일 때만 내려놓으려고 참조를 둔다) */
    private val appExitRequestHandler: (String?) -> Unit = { _ -> exitApp(exitLogMessage = null) }
    private val tmapSafeDriveRestartHandler: () -> Boolean = { restartTmapSafeDrive() }
    private val widgetStartHandler: () -> Boolean = { startWithoutScreen() }

    /** 위젯에서 시작해 화면이 잠깐 열린 상태: Tmap 안전운전이 시작되면 홈 화면으로 돌아간다 (화면을 만지면 취소) */
    private var isReturnHomePending = false
    /** 위젯 시작 뒤 홈으로 돌아갈 때는 PIP 로 바뀌지 않게 한다 (다시 화면을 열면 원래대로) */
    private var isAutoPipSuppressed = false
    /** 배터리 "제한 없음" 설정 화면을 열어 둔 상태 (돌아오면 결과 확인) */
    private var isWaitingBatterySettingResult = false
    /** 위치 권한 설정 화면(앱 정보)을 열어 둔 상태 (돌아오면 결과 확인) */
    private var isWaitingLocationSettingResult = false
    /** 시작 시 확인에서 배터리 다음에 할 일 (위치 확인). 한 번만 실행 */
    private var pendingStartupSettingCheck: (() -> Unit)? = null
    private lateinit var appUpdateManager: AppUpdateManager

    /** PIP 버튼 아이콘(시작/중지)을 서비스 상태가 바뀔 때만 다시 만들기 위한 마지막 반영 상태 */
    private var lastPipServiceRunning: Boolean? = null

    /** 지금 화면이 어두운 테마 색으로 그려져 있는지 (테마가 바뀌었는지 비교용) */
    private var isShownInDarkTheme = false

    /** PIP 창의 시작/중지, 종료 버튼 클릭 수신 */
    private val pipActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_PIP_TOGGLE -> togglePipBridge()
                ACTION_PIP_EXIT   -> exitApp()
            }
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val fineGranted = results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (fineGranted) {
            startBridgeFlow()
        } else {
            Toast.makeText(this, "위치 권한이 있어야 Tmap 안전정보를 받을 수 있습니다.", Toast.LENGTH_LONG).show()
        }
    }

    /** 위치 "항상 허용" 요청 (안드로이드 10: 선택 창, 11 이상: 위치 권한 설정 화면으로 이동) */
    private val backgroundLocationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isBackgroundGranted ->
        // 여러 번 거부해 시스템이 더 묻지 않고 바로 거부한 경우: 앱 정보 화면으로 직접 안내한다
        val isPermanentlyDenied = !isBackgroundGranted &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        if (isPermanentlyDenied) {
            BridgeLog.d("[위치] '항상 허용' 요청이 바로 거부됨 → 앱 정보 화면으로 안내")
            openAppDetailsForLocation()
            return@registerForActivityResult
        }
        reportLocationSettingResult()
    }

    private val settingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            applyVoiceMuteSetting()
            updatePipParams()
            val effectiveApiKey = prefs.effectiveTmapApiKey
            if (effectiveApiKey.isNotEmpty() && effectiveApiKey != initializedApiKey) {
                initializedApiKey = null
                checkPermissionsAndStart()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 시작 화면(로고) 테마 → 기본 테마로 교체 (첫 화면이 그려지면 시작 화면이 사라진다)
        setTheme(R.style.Theme_SafeDriveBridge)
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        isShownInDarkTheme = AppTheme.isDarkShown(this)
        AppTheme.applyWindowColors(this)
        // 일반 화면만 상태바 아래로 내림 (PIP 화면은 시스템 바가 없으므로 제외)
        SystemBarInsets.applyPadding(binding.normalContentContainer)
        prefs = BridgePrefs(this)
        BridgeLog.init(this)

        // 종료 직후(2초 안) 시스템이 화면을 다시 띄운 경우: 아무것도 시작하지 않고 바로 닫는다
        if (prefs.isRightAfterExit()) {
            val elapsedSinceExitMs = System.currentTimeMillis() - prefs.lastExitRequestedMs
            BridgeLog.d("[앱] 종료 직후(${elapsedSinceExitMs}ms) 다시 열려 바로 닫습니다")
            isExitingApp = true
            isClosingRightAfterExit = true
            finishAndRemoveTask()
            return
        }

        // 차량 데이터 받기를 켜 두었는데 지난 실행에서 헤드유닛 패키지로부터 한 번도 못 받았으면 끄고 시작.
        // 프로세스마다 한 번만 확인한다 (최근 앱에서 복원된 새 프로세스는 확인, 같은 프로세스에서 화면만 다시 만들어진 경우는 건너뜀)
        if (!hasCheckedCarDataThisProcess && !BridgeStateStore.uiState.value.isServiceRunning) {
            hasCheckedCarDataThisProcess = true
            turnOffCarDataIfNeverReceived()
        }

        // 백그라운드 여부 추적 + 서비스의 종료·Tmap 재시작 요청을 이 화면이 받는다
        AppLifecycleMonitor.register(application)
        AppLifecycleMonitor.exitRequestHandler = appExitRequestHandler
        AppLifecycleMonitor.tmapRestartHandler = tmapSafeDriveRestartHandler
        AppLifecycleMonitor.widgetStartHandler = widgetStartHandler

        // 다크 모드 전환 등으로 화면이 다시 만들어졌으면 남아 있는 Tmap 지도 화면을 다시 잡는다
        // (Tmap 자동 재시작·종료 때 stopDrive 가 이 참조를 쓴다)
        if (savedInstanceState != null) {
            navigationFragment = supportFragmentManager.findFragmentById(R.id.tmapUILayout) as? NavigationFragment
        }

        updatePipModeVisibility(isInPictureInPictureMode)
        setupButtons()
        registerPipActionReceiver()
        registerBackKeyExitDialog()
        observeUiState()

        BridgeWidgetUpdater.startWatching(this)

        // 새 버전 안내 (GitHub 최신 릴리스 확인) — 화면 회전 등 재생성 때는 다시 확인하지 않음
        appUpdateManager = AppUpdateManager(this, prefs)
        if (savedInstanceState == null) appUpdateManager.checkOnLaunch()

        // 시작할 때마다 배터리 "제한 없음"·위치 "항상 허용"을 차례로 확인하고, 아니면 안내
        // (둘 다 백그라운드에서 Tmap 안전정보·GPS 가 멈추는 원인)
        if (savedInstanceState == null) checkBatteryUnrestrictedOnLaunch()

        val isWidgetStart = savedInstanceState == null && isStartRequestedByWidget(intent)
        if (prefs.effectiveTmapApiKey.isEmpty()) {
            // 처음 실행(키 없음)이면 바로 설정 화면으로 안내. 화면 회전 등 재생성 때는 다시 열지 않음
            if (savedInstanceState == null) openSettingsForApiKey()
        } else if (prefs.autoStartOnLaunch || isWidgetStart) {
            if (isWidgetStart) requestReturnHomeAfterStart()
            checkPermissionsAndStart()
        }
    }

    /** 앱이 이미 떠 있을 때 위젯에서 시작을 누른 경우 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (isExitingApp || !isStartRequestedByWidget(intent)) return
        if (BridgeStateStore.uiState.value.isServiceRunning) return
        if (prefs.effectiveTmapApiKey.isNotEmpty()) requestReturnHomeAfterStart()
        startByUserRequest()
    }

    /**
     * 위젯 시작: 앱이 백그라운드에 떠 있고 Tmap 이 이미 준비돼 있으면 화면을 열지 않고 송신만 다시 시작한다.
     * @return 시작했으면(이미 송신 중이어도) true, 화면을 열어야 하면 false
     */
    private fun startWithoutScreen(): Boolean {
        if (isExitingApp || isFinishing || isDestroyed) return false
        if (BridgeStateStore.uiState.value.isServiceRunning) return true
        val appKey = prefs.effectiveTmapApiKey
        val isTmapReady = appKey.isNotEmpty() && initializedApiKey == appKey && navigationFragment != null
        if (!isTmapReady || !isPermissionGranted(Manifest.permission.ACCESS_FINE_LOCATION)) return false
        return try {
            startBridgeFlow()
            BridgeLog.d("[위젯] 화면을 열지 않고 송신 시작")
            true
        } catch (startError: Exception) {
            BridgeLog.d("[위젯] 화면 없이 시작 실패 → 앱 화면을 엽니다: ${startError.message}")
            false
        }
    }

    /** 위젯에서 시작해 화면이 열렸을 때: Tmap 안전운전이 시작되면 홈 화면으로 돌아가도록 표시 */
    private fun requestReturnHomeAfterStart() {
        isReturnHomePending = true
        Toast.makeText(this, "Tmap 을 켜는 중입니다. 시작되면 홈 화면으로 돌아갑니다.", Toast.LENGTH_SHORT).show()
    }

    /** Tmap 안전운전을 시작한 뒤 부른다. 안내 창이 떠 있거나 사용자가 화면을 만졌으면 돌아가지 않는다 */
    private fun returnHomeIfPending() {
        if (!isReturnHomePending) return
        binding.root.postDelayed({
            val canReturnHome = isReturnHomePending && !isFinishing && !isDestroyed &&
                hasWindowFocus() && !isInPictureInPictureMode &&
                BridgeStateStore.uiState.value.isServiceRunning
            isReturnHomePending = false
            if (!canReturnHome) return@postDelayed
            isAutoPipSuppressed = true
            updatePipParams()
            BridgeLog.d("[위젯] 시작 완료 → 홈 화면으로 돌아감")
            moveTaskToBack(true)
        }, RETURN_HOME_DELAY_MS)
    }

    /** 사용자가 화면을 만지면 앱을 쓰려는 것이므로 홈으로 돌려보내지 않는다 */
    override fun onUserInteraction() {
        super.onUserInteraction()
        isReturnHomePending = false
    }

    /** 위젯의 시작 버튼으로 열렸는지 (최근 앱 목록에서 다시 열 때 예전 요청이 되살아난 경우는 제외) */
    private fun isStartRequestedByWidget(launchIntent: Intent?): Boolean =
        launchIntent?.action == ACTION_START_BRIDGE &&
            (launchIntent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0

    /** 시작 버튼(화면·위젯): 키가 없으면 설정 화면으로, 있으면 권한 확인 후 시작 */
    private fun startByUserRequest() {
        if (prefs.effectiveTmapApiKey.isEmpty()) {
            openSettingsForApiKey()
            return
        }
        checkPermissionsAndStart()
    }

    /** 휴대폰 다크 모드가 바뀐 경우 (테마 "휴대폰 설정 따르기"). PIP 창으로 떠 있을 때도 불린다 */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        AppTheme.onScreenConfigurationChanged(newConfig)
        updateThemeColorsIfChanged()
    }

    /**
     * 테마가 바뀌었으면 화면 색만 바꾼다.
     * 화면을 다시 만들면(recreate) Tmap 지도·SDK 를 다시 켜야 해서 안전정보가 끊기므로 지도는 그대로 둔다.
     */
    private fun updateThemeColorsIfChanged() {
        val isDarkTheme = AppTheme.isDarkShown(this)
        if (!::binding.isInitialized || isClosingRightAfterExit || isDarkTheme == isShownInDarkTheme) return
        isShownInDarkTheme = isDarkTheme
        val themedBinding = ActivityMainBinding.inflate(layoutInflater)
        AppTheme.copyThemeColors(
            themedView     = themedBinding.root,
            shownView      = binding.root,
            excludedViewId = R.id.tmapUILayout
        )
        AppTheme.applyWindowColors(this)
        // 상태에 따라 바뀌는 색(시작/중지 버튼, 연결 점)은 지금 상태로 다시 그린다
        renderState(BridgeStateStore.uiState.value)
        BridgeLog.d("[화면] 테마 변경: ${if (isDarkTheme) "어둡게" else "밝게"}")
    }

    override fun onDestroy() {
        // 이 화면이 사라지면 서비스가 직접 종료하도록 처리기를 내려놓는다.
        // 새 화면이 먼저 등록한 경우를 지우지 않게 자기 것일 때만 내려놓는다.
        if (AppLifecycleMonitor.exitRequestHandler === appExitRequestHandler) {
            AppLifecycleMonitor.exitRequestHandler = null
        }
        if (AppLifecycleMonitor.tmapRestartHandler === tmapSafeDriveRestartHandler) {
            AppLifecycleMonitor.tmapRestartHandler = null
        }
        if (AppLifecycleMonitor.widgetStartHandler === widgetStartHandler) {
            AppLifecycleMonitor.widgetStartHandler = null
        }
        try {
            unregisterReceiver(pipActionReceiver)
        } catch (_: Exception) {
        }
        // super.onDestroy() 에서 지도 화면(NavigationFragment)이 먼저 정리된다
        super.onDestroy()
        navigationFragment = null
        // 화면이 사라졌으므로 위젯의 종료 버튼 표시를 맞춘다
        BridgeWidgetUpdater.refresh(this)
        if (isExitingApp) finishTmapSdkAndProcess(isSdkInitialized = !isClosingRightAfterExit)
    }

    private fun registerPipActionReceiver() {
        val pipActionFilter = IntentFilter().apply {
            addAction(ACTION_PIP_TOGGLE)
            addAction(ACTION_PIP_EXIT)
        }
        ContextCompat.registerReceiver(
            this,
            pipActionReceiver,
            pipActionFilter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    /** PIP 시작/중지 버튼: 송신 중이면 중지, 아니면 시작 */
    private fun togglePipBridge() {
        if (BridgeStateStore.uiState.value.isServiceRunning) {
            stopBridgeFlow()
            return
        }
        if (prefs.effectiveTmapApiKey.isEmpty()) {
            Toast.makeText(this, "앱을 열어 설정에서 Tmap App Key를 먼저 입력해 주세요.", Toast.LENGTH_LONG).show()
            return
        }
        checkPermissionsAndStart()
    }

    /**
     * 뒤로가기: Android 12 부터는 첫 화면에서 뒤로가기를 눌러도 앱이 닫히지 않고 백그라운드로만 간다.
     * 그래서 종료할지 백그라운드로 둘지 직접 고르게 한다.
     */
    private fun registerBackKeyExitDialog() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isInPictureInPictureMode) return
                showExitConfirmDialog()
            }
        })
    }

    private fun showExitConfirmDialog() {
        val isServiceRunning = BridgeStateStore.uiState.value.isServiceRunning
        val dialogMessage = if (isServiceRunning) {
            "앱을 종료하면 OPTECH 송신도 멈춥니다.\n백그라운드 실행을 고르면 송신은 계속됩니다."
        } else {
            "앱을 종료할까요?"
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("앱 종료")
            .setMessage(dialogMessage)
            .setPositiveButton("종료") { _, _ -> exitApp() }
            .setNeutralButton("백그라운드 실행") { _, _ -> moveTaskToBack(true) }
            .setNegativeButton("취소", null)
            .show()
    }

    /** 하단 "앱 종료" 버튼: 송신 중이면 실수로 누르지 않았는지 한 번 확인한 뒤 완전 종료 */
    private fun confirmAndExitApp() {
        if (!BridgeStateStore.uiState.value.isServiceRunning) {
            exitApp()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("앱 종료")
            .setMessage("OPTECH 로 송신 중입니다.\n앱을 종료하면 송신도 멈춥니다.")
            .setPositiveButton("종료") { _, _ -> exitApp() }
            .setNegativeButton("취소", null)
            .show()
    }

    /**
     * 완전 종료 (하단 앱 종료 버튼 · PIP 종료 버튼 · 뒤로가기 종료 · 알림의 앱 종료 · 자동 종료 공통)
     *  1. 송신 서비스 중지 → 2. Tmap 주행 중지와 SDK 종료(지도·GPS 엔진 해제)
     *  3. 화면과 최근 앱 목록에서 제거 → 4. 잠시 뒤 프로세스까지 종료
     * @param exitLogMessage 남길 로그 (서비스가 이미 사유를 남긴 알림 종료·자동 종료는 null)
     */
    private fun exitApp(exitLogMessage: String? = EXIT_LOG_USER) {
        if (isExitingApp) return
        isExitingApp = true
        exitLogMessage?.let { BridgeLog.d(it) }
        prefs.lastExitRequestedMs = System.currentTimeMillis()

        OptechBridgeService.stop(this)
        try {
            navigationFragment?.stopDrive()
        } catch (_: Throwable) {
        }
        // Tmap SDK 해제와 프로세스 종료는 onDestroy 에서 한다.
        // (화면을 닫기 전에 SDK 를 먼저 해제하면, 닫히는 지도 화면이 해제된 SDK 를 건드려 비정상 종료됨)
        finishAndRemoveTask()
    }

    /** 완전 종료 마지막 단계: 지도 화면까지 모두 정리된 뒤 Tmap SDK 를 해제하고 프로세스를 끝낸다. */
    private fun finishTmapSdkAndProcess(isSdkInitialized: Boolean) {
        if (isSdkInitialized) {
            try {
                TmapUISDK.finish()
            } catch (e: Throwable) {
                BridgeLog.d("[앱] Tmap SDK 종료 실패: ${e.message}")
            }
        }
        // 서비스가 정리될 시간을 준 뒤 프로세스를 끝내 SDK 스레드까지 남지 않게 한다
        Handler(Looper.getMainLooper()).postDelayed({
            Process.killProcess(Process.myPid())
        }, PROCESS_KILL_DELAY_MS)
    }

    private fun buildPipAction(
        iconResId: Int,
        title: String,
        broadcastAction: String,
        requestCode: Int
    ): RemoteAction {
        val actionIntent = Intent(broadcastAction).setPackage(packageName)
        val actionPendingIntent = PendingIntent.getBroadcast(
            this,
            requestCode,
            actionIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return RemoteAction(
            Icon.createWithResource(this, iconResId),
            title,
            title,
            actionPendingIntent
        )
    }

    private fun buildPipActions(isServiceRunning: Boolean): List<RemoteAction> {
        val toggleAction = if (isServiceRunning) {
            buildPipAction(R.drawable.ic_pip_stop, "중지", ACTION_PIP_TOGGLE, REQUEST_CODE_PIP_TOGGLE)
        } else {
            buildPipAction(R.drawable.ic_pip_start, "시작", ACTION_PIP_TOGGLE, REQUEST_CODE_PIP_TOGGLE)
        }
        val exitAction = buildPipAction(R.drawable.ic_pip_exit, "종료", ACTION_PIP_EXIT, REQUEST_CODE_PIP_EXIT)
        return listOf(toggleAction, exitAction)
    }

    override fun onResume() {
        super.onResume()
        // 설정에서 테마를 바꾸고 돌아왔을 수 있다
        updateThemeColorsIfChanged()
        isOpeningOwnScreen = false
        isAutoPipSuppressed = false
        updatePipParams()
        // 설정에서 "앱에서 나갈 때"를 바꾸고 돌아왔을 수 있으므로 버튼 문구를 다시 맞춘다
        updateLeaveButtonText()
        // 배터리 설정 화면에 다녀왔으면 결과를 확인한다
        if (isWaitingBatterySettingResult) {
            isWaitingBatterySettingResult = false
            val isUnrestricted = isBatteryUnrestricted()
            BridgeLog.d("[배터리] 설정 후 확인: 제한 없음=$isUnrestricted")
            Toast.makeText(
                this,
                if (isUnrestricted) "배터리 사용이 '제한 없음'으로 설정되었습니다." else "아직 '제한 없음'이 아닙니다. 다음 실행 때 다시 안내합니다.",
                Toast.LENGTH_SHORT
            ).show()
            continueStartupSettingChecks()
        }
        // 위치 권한 설정 화면에 다녀왔으면 결과를 확인한다
        if (isWaitingLocationSettingResult) {
            isWaitingLocationSettingResult = false
            reportLocationSettingResult()
        }
        // 설치 권한을 허용하러 설정에 다녀왔으면 업데이트 설치를 이어간다
        if (::appUpdateManager.isInitialized) appUpdateManager.resumePendingInstall()
    }

    private fun setupButtons() {
        binding.btnStartStop.setOnClickListener {
            val state = BridgeStateStore.uiState.value
            if (state.isServiceRunning) stopBridgeFlow() else startByUserRequest()
        }

        // 설정 "앱에서 나갈 때"에 따라 PIP 전환 / 백그라운드 전환
        binding.btnEnterPip.setOnClickListener { leaveScreenBySetting() }
        updateLeaveButtonText()

        binding.btnExitApp.setOnClickListener { confirmAndExitApp() }

        binding.btnSettings.setOnClickListener { openSettings() }

    }

    private fun openSettings() {
        isOpeningOwnScreen = true
        settingsLauncher.launch(Intent(this, SettingsActivity::class.java))
    }

    /** 개인 키 없이 내장 기본 키로 동작 중인지 */
    private fun isUsingBuiltInKey(): Boolean = prefs.tmapApiKey.isEmpty() && prefs.hasBuiltInTmapKey

    /**
     * 기본 키로 API 를 한 번 써도 되는지 판단한다.
     *  - 85% 를 처음 넘기면 경고 토스트, 한도를 다 쓰면 개인 키 입력 안내 창.
     * @return 진행해도 되면 true, 막혔으면 false
     */
    private fun allowBuiltInKeyUse(api: BuiltInKeyUsageGuard.Api): Boolean =
        when (builtInKeyUsageGuard.recordUseIfAllowed(api)) {
            BuiltInKeyUsageGuard.Decision.ALLOWED -> true
            BuiltInKeyUsageGuard.Decision.WARN_NEAR_LIMIT -> {
                Toast.makeText(
                    this,
                    "기본 키 ${api.label} 사용이 오늘 한도(${api.dailyLimit}건)의 85% 를 넘었습니다. " +
                        "곧 개인 키가 필요할 수 있어요. 설정에서 개인 키를 입력할 수 있습니다.",
                    Toast.LENGTH_LONG
                ).show()
                true
            }
            BuiltInKeyUsageGuard.Decision.BLOCKED_LIMIT_REACHED -> {
                BridgeStateStore.setTmapStatus("기본 키 한도 초과 — 개인 키 필요", ready = false)
                showBuiltInKeyLimitDialog(api)
                false
            }
        }

    /** 기본 키 하루 한도를 다 썼을 때: 개인 키 입력을 안내하고 설정으로 보낸다 */
    private fun showBuiltInKeyLimitDialog(api: BuiltInKeyUsageGuard.Api) {
        MaterialAlertDialogBuilder(this)
            .setTitle("기본 키 하루 한도 초과")
            .setMessage(
                "앱에 들어 있는 기본 키의 오늘 ${api.label} 한도(${api.dailyLimit}건)를 다 썼습니다.\n\n" +
                    "계속 쓰려면 설정에서 직접 발급한 개인 키를 입력해 주세요. " +
                    "개인 키를 넣으면 이 한도 없이 사용할 수 있습니다. (한도는 내일 다시 초기화됩니다)"
            )
            .setPositiveButton("설정 열기") { _, _ -> openSettings() }
            .setNegativeButton("닫기", null)
            .show()
    }

    /** 다른 앱의 설정 화면을 연다. 자동 PIP 로 바뀌지 않게 표시하고, 사용자 동작이 아님을 알린다 */
    private fun startOwnScreen(screenIntent: Intent) {
        isOpeningOwnScreen = true
        screenIntent.addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION)
        try {
            startActivity(screenIntent)
        } catch (screenError: Exception) {
            isOpeningOwnScreen = false
            throw screenError
        }
    }

    /** Tmap App Key 는 설정 화면에서만 입력한다. 키가 없으면 안내 후 설정 화면을 연다. */
    private fun openSettingsForApiKey() {
        Toast.makeText(this, "설정에서 Tmap App Key를 먼저 입력해 주세요.", Toast.LENGTH_LONG).show()
        openSettings()
    }

    private fun checkPermissionsAndStart() {
        val needed = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startBridgeFlow()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startBridgeFlow() {
        val appKey = prefs.effectiveTmapApiKey
        if (appKey.isEmpty()) {
            BridgeStateStore.setTmapStatus("API Key를 입력하세요", ready = false)
            return
        }

        // 기본 키로 "새로 인증"해야 하는 경우에만 하루 인증 한도를 검사한다
        //  (이미 초기화돼 있거나 개인 키를 쓰면 검사하지 않는다)
        val isAlreadyInitialized = initializedApiKey == appKey && navigationFragment != null
        val willAuthenticateNow = !isAlreadyInitialized && !isInitializingSdk
        if (willAuthenticateNow && isUsingBuiltInKey() &&
            !allowBuiltInKeyUse(BuiltInKeyUsageGuard.Api.AUTH)
        ) {
            return
        }

        OptechBridgeService.start(this)
        updatePipParams()

        if (isAlreadyInitialized) {
            BridgeStateStore.setTmapStatus("안전운전 실행 중", ready = true)
            returnHomeIfPending()
            return
        }
        if (isInitializingSdk) return

        isInitializingSdk = true
        BridgeStateStore.setTmapStatus("Tmap SDK 초기화 중...", ready = false)

        val tmapInitializeListener = object : TmapUISDK.InitializeListener {
            override fun onSuccess() {
                isInitializingSdk = false
                initializedApiKey = appKey
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    attachAndStartSafeDrive()
                    applyVoiceMuteSetting()
                    BridgeStateStore.setTmapStatus("안전운전 준비 완료", ready = true)
                }
            }

            override fun onFail(errorCode: Int, errorMsg: String?) {
                isInitializingSdk = false
                runOnUiThread {
                    // 실패 내용을 볼 수 있게 화면에 남는다
                    isReturnHomePending = false
                    BridgeStateStore.setTmapStatus("초기화 실패 ($errorCode: ${errorMsg ?: "오류"})", ready = false)
                    Toast.makeText(
                        this@MainActivity,
                        "Tmap SDK 초기화 실패: $errorCode ${errorMsg.orEmpty()}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }

            override fun savedRouteInfoExists(destinationName: String?) {
                // 안전운전 전용이므로 무시
            }
        }
        // "차량 데이터 받기"가 켜져 있으면 폰 GPS 가 없을 때 차량 GPS 를 Tmap 위치로 넣는 제공자를 등록한다.
        // 꺼져 있으면 Tmap 기본 위치 제공자를 그대로 쓴다. (Tmap 초기화 때 한 번 정해져 앱을 다시 켜야 바뀜)
        if (prefs.receiveCarData) {
            CarLocationHub.isTmapProviderRequested = true
            val carAwareLocationParam = LocationInitParam(listOf(TmapCarAwareLocationProvider()))
            TmapUISDK.initialize(this, "", appKey, "", "", tmapInitializeListener, carAwareLocationParam)
        } else {
            TmapUISDK.initialize(this, "", appKey, "", "", tmapInitializeListener)
        }
    }

    private fun stopBridgeFlow() {
        OptechBridgeService.stop(this)
        updatePipParams()
    }

    private fun attachAndStartSafeDrive() {
        val existing = supportFragmentManager.findFragmentById(R.id.tmapUILayout) as? NavigationFragment
        val frag = existing ?: (TmapUISDK.getFragment() as NavigationFragment).also {
            if (!supportFragmentManager.fragments.contains(it)) {
                supportFragmentManager.beginTransaction()
                    .replace(R.id.tmapUILayout, it)
                    .commitAllowingStateLoss()
            }
        }
        navigationFragment = frag
        Handler(Looper.getMainLooper()).postDelayed({
            if (!isFinishing && !isDestroyed) {
                keepTmapRunningInBackground(frag)
                try {
                    frag.startSafeDrive()
                } catch (_: Exception) {
                }
                returnHomeIfPending()
            }
        }, 800L)
    }

    /** 이 앱이 배터리 최적화에서 빠져 있는지 (= 배터리 사용 "제한 없음") */
    private fun isBatteryUnrestricted(): Boolean {
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return powerManager.isIgnoringBatteryOptimizations(packageName)
    }

    /**
     * 시작할 때마다 배터리 사용이 "제한 없음"인지 확인하고, 아니면 설정하라고 안내한다.
     * (최적화 상태면 화면이 꺼지거나 백그라운드일 때 Tmap 안전정보·GPS 가 멈출 수 있다)
     */
    private fun checkBatteryUnrestrictedOnLaunch() {
        val isUnrestricted = isBatteryUnrestricted()
        BridgeLog.d("[배터리] 시작 시 확인: 제한 없음=$isUnrestricted")
        pendingStartupSettingCheck = { checkLocationAlwaysOnLaunch() }
        if (isUnrestricted) {
            continueStartupSettingChecks()
            return
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("배터리 사용을 '제한 없음'으로 설정해 주세요")
            .setMessage(
                "지금은 배터리 최적화 대상이라 백그라운드나 화면이 꺼졌을 때 " +
                    "Tmap 안전정보와 GPS 가 멈출 수 있습니다.\n\n" +
                    "'설정 열기'를 누른 뒤 '허용' 또는 '제한 없음'을 선택해 주세요."
            )
            .setPositiveButton("설정 열기") { _, _ -> openBatteryUnrestrictedSetting() }
            .setNegativeButton("나중에") { _, _ -> continueStartupSettingChecks() }
            .setCancelable(false)
            .show()
    }

    /** 시작 시 확인의 다음 단계 실행 (배터리 → 위치). 이미 실행했으면 아무것도 하지 않음 */
    private fun continueStartupSettingChecks() {
        val nextStartupSettingCheck = pendingStartupSettingCheck ?: return
        pendingStartupSettingCheck = null
        if (isFinishing || isDestroyed) return
        nextStartupSettingCheck()
    }

    /** 위치 권한 단계 */
    private enum class LocationPermissionLevel(val label: String) {
        DENIED("허용 안 함"),
        APPROXIMATE_ONLY("대략적인 위치만"),
        WHILE_IN_USE("앱 사용 중에만 허용"),
        ALWAYS("항상 허용")
    }

    private fun isPermissionGranted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun currentLocationPermissionLevel(): LocationPermissionLevel {
        val isFineGranted = isPermissionGranted(Manifest.permission.ACCESS_FINE_LOCATION)
        val isCoarseGranted = isPermissionGranted(Manifest.permission.ACCESS_COARSE_LOCATION)
        // 안드로이드 9 이하는 "항상 허용"이 따로 없다 (위치 권한 = 항상)
        val isBackgroundGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            isPermissionGranted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        return when {
            !isFineGranted && !isCoarseGranted -> LocationPermissionLevel.DENIED
            !isFineGranted                     -> LocationPermissionLevel.APPROXIMATE_ONLY
            !isBackgroundGranted               -> LocationPermissionLevel.WHILE_IN_USE
            else                               -> LocationPermissionLevel.ALWAYS
        }
    }

    /**
     * 시작할 때마다 위치 권한이 "항상 허용"(+ 정확한 위치)인지 확인하고, 아니면 설정하라고 안내한다.
     * (앱 사용 중에만 허용이면 백그라운드·PIP 에서 위치가 끊겨 Tmap 안전정보가 멈출 수 있다)
     * 아직 위치 권한을 한 번도 허용하지 않았으면 여기서는 안내하지 않는다 (시작할 때 권한 요청 창이 따로 뜬다).
     */
    private fun checkLocationAlwaysOnLaunch() {
        val locationPermissionLevel = currentLocationPermissionLevel()
        BridgeLog.d("[위치] 시작 시 확인: 권한=${locationPermissionLevel.label}")
        if (locationPermissionLevel == LocationPermissionLevel.ALWAYS ||
            locationPermissionLevel == LocationPermissionLevel.DENIED
        ) return

        val currentStateText = if (locationPermissionLevel == LocationPermissionLevel.APPROXIMATE_ONLY) {
            "지금은 '대략적인 위치'만 허용되어 있어 카메라 거리와 제한속도가 정확하지 않을 수 있습니다."
        } else {
            "지금은 '앱 사용 중에만 허용'이라 백그라운드나 PIP 일 때 위치가 끊겨 Tmap 안전정보가 멈출 수 있습니다."
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("위치 권한을 '항상 허용'으로 설정해 주세요")
            .setMessage(
                "$currentStateText\n\n" +
                    "'설정 열기'를 누른 뒤 '항상 허용'을 선택하고 '정확한 위치 사용'을 켜 주세요."
            )
            .setPositiveButton("설정 열기") { _, _ -> openLocationAlwaysSetting(locationPermissionLevel) }
            .setNegativeButton("나중에", null)
            .setCancelable(false)
            .show()
    }

    /**
     * 위치 "항상 허용" 설정 열기.
     *  - 앱 사용 중에만 허용 상태: 시스템 요청으로 바로 위치 권한 화면(안드로이드 10 은 선택 창)을 연다.
     *  - 대략적인 위치만: 앱 정보 화면을 열어 직접 바꾸게 한다.
     */
    private fun openLocationAlwaysSetting(locationPermissionLevel: LocationPermissionLevel) {
        val canRequestBackgroundDirectly = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            locationPermissionLevel == LocationPermissionLevel.WHILE_IN_USE
        if (canRequestBackgroundDirectly) {
            try {
                isOpeningOwnScreen = true
                backgroundLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                return
            } catch (_: Exception) {
                // 아래 앱 정보 화면으로
            }
        }
        openAppDetailsForLocation()
    }

    /** 앱 정보 화면을 열어 위치 권한을 직접 바꾸게 한다 (돌아오면 onResume 에서 결과 확인) */
    private fun openAppDetailsForLocation() {
        val appDetailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        try {
            isWaitingLocationSettingResult = true
            startOwnScreen(appDetailsIntent)
            Toast.makeText(this, "권한 → 위치 → '항상 허용'과 '정확한 위치 사용'을 켜 주세요.", Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            isWaitingLocationSettingResult = false
            Toast.makeText(this, "설정 화면을 열 수 없습니다. 앱 정보 → 권한 → 위치에서 직접 설정해 주세요.", Toast.LENGTH_LONG).show()
        }
    }

    private fun reportLocationSettingResult() {
        val locationPermissionLevel = currentLocationPermissionLevel()
        BridgeLog.d("[위치] 설정 후 확인: 권한=${locationPermissionLevel.label}")
        Toast.makeText(
            this,
            if (locationPermissionLevel == LocationPermissionLevel.ALWAYS) {
                "위치 권한이 '항상 허용'으로 설정되었습니다."
            } else {
                "아직 '${locationPermissionLevel.label}' 상태입니다. 다음 실행 때 다시 안내합니다."
            },
            Toast.LENGTH_SHORT
        ).show()
    }

    /** 배터리 최적화 제외 요청 창을 연다. 안 되면 앱 정보 화면(배터리 메뉴가 있는 곳)을 연다 */
    private fun openBatteryUnrestrictedSetting() {
        val packageUri = Uri.parse("package:$packageName")
        val ignoreOptimizationIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri)
        val appDetailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
        isWaitingBatterySettingResult = true
        try {
            startOwnScreen(ignoreOptimizationIntent)
        } catch (_: Exception) {
            try {
                startOwnScreen(appDetailsIntent)
                Toast.makeText(this, "배터리 → '제한 없음'을 선택해 주세요.", Toast.LENGTH_LONG).show()
            } catch (_: Exception) {
                isWaitingBatterySettingResult = false
                Toast.makeText(this, "설정 화면을 열 수 없습니다. 앱 정보 → 배터리에서 직접 설정해 주세요.", Toast.LENGTH_LONG).show()
                continueStartupSettingChecks()
            }
        }
    }

    /**
     * Tmap 안전운행 다시 시작 (설정 "Tmap 데이터가 끊기면 자동 재시작" — 서비스가 요청).
     * 주행을 멈췄다가 TMAP_RESTART_DELAY_MS 뒤 안전운행을 다시 시작한다.
     */
    private fun restartTmapSafeDrive(): Boolean {
        if (isExitingApp || isFinishing || isDestroyed) {
            BridgeLog.d("[Tmap 재시작] 앱 종료 중이라 다시 시작하지 않음")
            return false
        }
        val fragment = navigationFragment
        if (fragment == null) {
            BridgeLog.d("[Tmap 재시작] Tmap 지도 화면이 없어 다시 시작하지 못함")
            return false
        }
        try {
            fragment.stopDrive()
        } catch (e: Throwable) {
            BridgeLog.d("[Tmap 재시작] 주행 중지 실패: ${e.message}")
        }
        Handler(Looper.getMainLooper()).postDelayed({
            if (isExitingApp || isFinishing || isDestroyed) return@postDelayed
            try {
                keepTmapRunningInBackground(fragment)
                fragment.startSafeDrive()
                BridgeLog.d("[Tmap 재시작] 안전운행 다시 시작함")
            } catch (e: Throwable) {
                BridgeLog.d("[Tmap 재시작] 안전운행 시작 실패: ${e.message}")
            }
        }, TMAP_RESTART_DELAY_MS)
        return true
    }

    /**
     * 앱이 백그라운드/PIP 로 가도 Tmap SDK 가 멈추지 않게 한다. (MapSetting.suspendInBackground = false)
     * 멈추면 EDC 데이터가 끊겨 OPTECH 로 안전정보가 가지 않는다.
     * MapSetting() 기본값을 쓰므로 글자 크기·야간모드 등 다른 지도 설정은 SDK 기본값이 된다.
     */
    private fun keepTmapRunningInBackground(fragment: NavigationFragment) {
        try {
            val backgroundMapSetting = MapSetting().apply { suspendInBackground = false }
            val isApplied = fragment.setSettings(backgroundMapSetting)
            // Tmap 재시작 때마다 같은 결과가 반복 기록되지 않게 결과가 바뀔 때만 남긴다
            if (lastLoggedBackgroundKeepResult != isApplied) {
                lastLoggedBackgroundKeepResult = isApplied
                BridgeLog.d("[Tmap] 백그라운드 동작 유지 설정 적용=$isApplied")
            }
        } catch (e: Throwable) {
            BridgeLog.d("[Tmap] 백그라운드 동작 유지 설정 실패: ${e.message}")
        }
    }

    private fun applyVoiceMuteSetting() {
        try {
            if (prefs.muteTmapVoice) {
                TmapUISDK.setVolume(this, 0)
            } else if (TmapUISDK.getVolume(this) == 0) {
                // 음소거를 껐는데 SDK 에 저장된 음량이 0 이면(예전에 음소거했던 값) 최대 음량으로 되돌린다
                val maxTmapVolume = TmapUISDK.getMaxVolume(this)
                TmapUISDK.setVolume(this, maxTmapVolume)
                BridgeLog.d("[오디오] Tmap 음성 음소거 해제: 음량 0 → $maxTmapVolume")
            }
        } catch (_: Throwable) {
        }
        // 볼륨 0 이어도 SDK 가 안내 때마다 다른 앱(음악·유튜브) 소리를 줄이므로, 음소거 중에는 자동 조절을 끈다.
        // (TMapUISDK 1.0.0.0166 공식 API. 음소거가 아니면 SDK 기본값인 켜짐으로 둔다)
        val isMusicVolumeAutoControlEnabled = !prefs.muteTmapVoice
        try {
            TmapUISDK.setMusicVolumeAutoControlEnabled(this, isMusicVolumeAutoControlEnabled)
            if (lastLoggedMusicVolumeAutoControl != isMusicVolumeAutoControlEnabled) {
                lastLoggedMusicVolumeAutoControl = isMusicVolumeAutoControlEnabled
                BridgeLog.d("[오디오] Tmap 음성 안내 중 다른 앱 소리 자동 줄이기=$isMusicVolumeAutoControlEnabled")
            }
        } catch (e: Throwable) {
            BridgeLog.d("[오디오] 음악 볼륨 자동 조절 설정 실패: ${e.message}")
        }
    }

    private fun buildPipParams(): PictureInPictureParams {
        val isServiceRunning = BridgeStateStore.uiState.value.isServiceRunning
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .setActions(buildPipActions(isServiceRunning))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val shouldAutoEnter = prefs.autoPipOnLeave && !isAutoPipSuppressed && BridgeStateStore.uiState.value.isServiceRunning
            builder.setAutoEnterEnabled(shouldAutoEnter)
        }
        return builder.build()
    }

    private fun updatePipParams() {
        try {
            setPictureInPictureParams(buildPipParams())
        } catch (_: Exception) {
        }
    }

    /** 하단 가운데 버튼 문구: 설정 "앱에서 나갈 때"가 PIP 면 "PIP 전환", 백그라운드면 "백그라운드 전환" */
    private fun updateLeaveButtonText() {
        binding.btnEnterPip.text = if (prefs.autoPipOnLeave) LEAVE_BUTTON_TEXT_PIP else LEAVE_BUTTON_TEXT_BACKGROUND
    }

    /** 하단 가운데 버튼: 설정 "앱에서 나갈 때"에 맞춰 PIP 창으로 바꾸거나 화면을 닫고 백그라운드로 보낸다 */
    private fun leaveScreenBySetting() {
        if (prefs.autoPipOnLeave) {
            enterPipMode()
            return
        }
        val isServiceRunning = BridgeStateStore.uiState.value.isServiceRunning
        Toast.makeText(
            this,
            if (isServiceRunning) "백그라운드에서 계속 송신합니다. 알림을 눌러 다시 열 수 있습니다." else "백그라운드로 전환합니다.",
            Toast.LENGTH_SHORT
        ).show()
        // 앱을 끝내지 않고 홈 화면으로 보낸다 (송신 서비스·Tmap 은 그대로 동작)
        moveTaskToBack(true)
    }

    private fun enterPipMode() {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            Toast.makeText(this, "이 기기는 PIP 모드를 지원하지 않습니다.", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            enterPictureInPictureMode(buildPipParams())
        } catch (e: Exception) {
            Toast.makeText(this, "PIP 전환 실패: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
            !isOpeningOwnScreen &&
            prefs.autoPipOnLeave &&
            !isAutoPipSuppressed &&
            BridgeStateStore.uiState.value.isServiceRunning &&
            !isInPictureInPictureMode
        ) {
            enterPipMode()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        updatePipModeVisibility(isInPictureInPictureMode)
    }

    private fun updatePipModeVisibility(inPip: Boolean) {
        AppLifecycleMonitor.updatePipMode(this, isInPip = inPip)
        if (inPip) {
            binding.normalContentContainer.visibility = View.INVISIBLE
            binding.pipContainer.visibility = View.VISIBLE
        } else {
            binding.pipContainer.visibility = View.GONE
            binding.normalContentContainer.visibility = View.VISIBLE
        }
    }

    private fun observeUiState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // 송신 중에는 상태가 안 바뀌어도 1초마다 다시 그린다 ("N초째 새 데이터 없음"·차량 끊김 초가 멈추지 않게)
                launch {
                    while (true) {
                        delay(SCREEN_REFRESH_INTERVAL_MS)
                        val latestUiState = BridgeStateStore.uiState.value
                        if (latestUiState.isServiceRunning) renderState(latestUiState)
                    }
                }
                BridgeStateStore.uiState.collect { ui ->
                    renderState(ui)
                }
            }
        }
    }

    private fun renderState(ui: BridgeUiState) {
        val navi = ui.naviState

        // 제어 버튼 상태
        if (ui.isServiceRunning) {
            binding.btnStartStop.text = "송신 중지"
            binding.btnStartStop.setBackgroundColor(ContextCompat.getColor(this, R.color.accent_red))
        } else {
            binding.btnStartStop.text = "시작"
            binding.btnStartStop.setBackgroundColor(ContextCompat.getColor(this, R.color.accent_blue))
        }

        // PIP 창 (홈 화면 위젯과 같은 문구를 쓴다)
        val bridgeSummary = BridgeSummary.from(ui)
        val connDotRes = bridgeSummary.optechLinkLevel.dotDrawableRes
        binding.vPipConnDot.setBackgroundResource(connDotRes)
        binding.tvPipStatus.text     = bridgeSummary.optechStatusText
        binding.tvPipRoadLimit.text  = bridgeSummary.roadLimitText
        binding.tvPipCameraMain.text = bridgeSummary.cameraText
        binding.tvPipRoadName.text   = bridgeSummary.roadText

        // 연결 상태 배지: 초록 = 수신 확인, 주황 = 기기 발견(수신 미확인), 회색 = 기기 없음
        binding.vConnDot.setBackgroundResource(connDotRes)

        val onroadSuffix = if (ui.optechOnroad) " · 주행중" else ""
        binding.tvOptechStatus.text = when {
            ui.optechReceiveConfirmed -> "OPTECH 수신 확인됨 (${ui.optechIp})$onroadSuffix"
            ui.optechConnected -> "OPTECH 발견 · 수신 미확인 (${ui.optechIp}:${ui.optechPort})$onroadSuffix"
            ui.isServiceRunning && prefs.targetIp.isNotEmpty() -> "수동 IP 송신 중 (${prefs.targetIp}:7706)"
            ui.isServiceRunning -> "OPTECH 비콘 대기 중 (브로드캐스트 송신 중)"
            else -> "대기 중 (중지됨)"
        }
        binding.tvPacketCount.text = "${ui.sentPacketCount} pkt"
        binding.tvTmapStatus.text = buildString {
            // 상태 문구가 "Tmap …"으로 시작하면 앞의 Tmap 을 빼서 "Tmap 안전운전: Tmap …"처럼 겹치지 않게
            append("Tmap 안전운전: ${ui.tmapStatus.removePrefix("Tmap ")}")
            val tmapSilentSeconds = tmapDataSilentSeconds(ui)
            if (tmapSilentSeconds != null && ui.tmapReady) append(" (${tmapSilentSeconds}초째 새 데이터 없음)")
            if (ui.isServiceRunning && ui.activeNetworkLabel.isNotBlank()) {
                append("\n송신 네트워크: ${ui.activeNetworkLabel}")
            }
            if (!ui.lastSendError.isNullOrBlank()) {
                append(" | 송신오류: ${ui.lastSendError}")
            }
        }

        // 도로/안전정보
        binding.tvRoadLimit.text = bridgeSummary.roadLimitText

        val roadNameDisplay = navi.roadName.ifBlank { "도로 정보 없음" }
        val drivingConditionSuffix = when {
            navi.isTunnel         -> " · 터널/지하차도"
            navi.isGpsLost        -> " · GPS 끊김"
            navi.isMapMatchFailed -> " · 위치 불안정"
            else                  -> ""
        }
        binding.tvRoadName.text = "$roadNameDisplay$drivingConditionSuffix"

        binding.tvCameraInfo.text = if (navi.hasCamera) {
            "${OptechNaviState.sdiTypeLabel(navi.sdiType)} · ${bridgeSummary.cameraText}"
        } else {
            bridgeSummary.cameraText
        }

        binding.tvSectionInfo.text = if (navi.sdiBlockDist > 0) {
            val blkSpd = if (navi.sdiBlockSpeed > 0) "${navi.sdiBlockSpeed}km/h · " else ""
            "구간단속 $blkSpd${BridgeSummary.formatDistance(navi.sdiBlockDist)} 남음"
        } else {
            "구간단속 없음"
        }

        // PIP 시작/중지 아이콘은 서비스 상태가 바뀔 때만 갱신 (패킷마다 갱신하지 않음)
        if (lastPipServiceRunning != ui.isServiceRunning) {
            lastPipServiceRunning = ui.isServiceRunning
            updatePipParams()
        }

        renderCarInfo(ui)
    }

    /** 차량 데이터 받기를 켠 뒤 한 번도 못 받았으면 끄고 알린다 (앱을 켤 때 한 번) */
    private fun turnOffCarDataIfNeverReceived() {
        if (!prefs.turnOffCarDataIfNeverReceived()) return
        BridgeLog.d("[차량] 켠 뒤 헤드유닛 패키지에서 한 번도 받지 못해 '차량 데이터 받기'를 끄고 시작합니다")
        Toast.makeText(
            this,
            "헤드유닛(SafeDriveCarSender)에서 차량 데이터를 한 번도 받지 못해 '차량 데이터 받기'를 껐습니다. " +
                "패키지 설치·차량 Wi-Fi 연결 후 설정에서 다시 켜 주세요.",
            Toast.LENGTH_LONG
        ).show()
    }

    /**
     * 차량 정보 칸 (설정 "차량 데이터 받기"를 켰을 때만). 칸이 보이면 그만큼 Tmap 지도가 줄어든다.
     *  1줄: 수신 상태 + 차속   2줄: 차량 GPS 위치   3줄: 카메라 거리 보정에 쓰는 속도와 출처
     */
    private fun renderCarInfo(ui: BridgeUiState) {
        val isCarInfoShown = prefs.receiveCarData
        binding.layoutCarInfo.visibility = if (isCarInfoShown) View.VISIBLE else View.GONE
        if (!isCarInfoShown) return

        val carData = ui.carData
        val carPacket = carData.latestPacket
        val carDotRes = when {
            carData.isReceiving     -> R.drawable.bg_dot_green
            carData.hasEverReceived -> R.drawable.bg_dot_amber
            else                    -> R.drawable.bg_dot_gray
        }
        binding.vCarDot.setBackgroundResource(carDotRes)
        binding.tvCarStatus.text = when {
            !ui.isServiceRunning            -> "차량: 송신을 시작하면 받습니다"
            carData.openFailureText != null -> "차량: ${carData.openFailureText} (다른 앱이 쓰는 중일 수 있음)"
            !carData.isReceiverOn           -> "차량: 받기 준비 중 (UDP ${CarDataReceiver.CAR_DATA_PORT})"
            carData.isReceiving             -> "차량: 수신 중 (${carData.senderIp ?: "?"})"
            carData.hasEverReceived         -> "차량: 끊김 (${carData.lastReceivedAgoMs / 1000}초 전 마지막 수신)"
            prefs.hasEverReceivedCarData    -> "차량: 신호 대기 중 (차량 Wi-Fi 연결 확인)"
            else                            -> "차량: 신호 대기 중 (헤드유닛 패키지 설치·차량 Wi-Fi 확인)"
        }

        val isFreshPacket = carData.isReceiving && carPacket != null
        // 오른쪽 칸: 숫자만 크게, 단위(km)는 그 아래 줄에 고정 글자로 (레이아웃 tvCarSpeedUnit)
        binding.tvCarSpeed.text = when {
            isFreshPacket && carPacket?.vehicleSpeedKmh != null ->
                String.format(Locale.US, "%.0f", carPacket.vehicleSpeedKmh)
            else -> "--"
        }
        // 위치는 두 줄로 나눠 보여 준다 (각 줄은 한 줄 고정이라 칸 높이가 바뀌지 않음)
        //  2줄(tvCarLocationDetail): GPS 속도 · 오차 · 고도   3줄(tvCarLocation): 위치 위도, 경도
        val hasCarLocation = isFreshPacket && carPacket?.isGpsValid == true &&
            carPacket.latitude != null && carPacket.longitude != null
        val tmapFeedSuffix = if (hasCarLocation && CarLocationHub.isFeedingTmapLocation) " · Tmap 위치로 사용 중" else ""
        binding.tvCarLocation.text = when {
            hasCarLocation -> String.format(Locale.US, "위치: %.5f, %.5f", carPacket?.latitude, carPacket?.longitude) +
                tmapFeedSuffix
            isFreshPacket  -> "위치: 차량 GPS 없음"
            else           -> "위치: -"
        }
        // 차량 GPS 가 계산한 속도 (GPS 를 못 잡았으면 --)
        val gpsSpeedText = carPacket?.gpsSpeedKmh?.takeIf { hasCarLocation }
            ?.let { String.format(Locale.US, "%.0f km", it) } ?: "-- km"
        val accuracyText = carPacket?.accuracyM?.takeIf { hasCarLocation }
            ?.let { String.format(Locale.US, "%.0fm", it) } ?: "-"
        val altitudeText = carPacket?.altitudeM?.takeIf { hasCarLocation }
            ?.let { String.format(Locale.US, "%.0fm", it) } ?: "-"
        binding.tvCarLocationDetail.text = "GPS $gpsSpeedText · 오차 $accuracyText · 고도 $altitudeText"

        // 보정 속도는 Tmap 데이터가 들어올 때만 계산된다. Tmap 이 끊기면 마지막 값을 보여 주지 않고 끊김을 보여 준다.
        val navi = ui.naviState
        val tmapSilentSeconds = tmapDataSilentSeconds(ui)
        binding.tvCarCorrection.text = when {
            !ui.isServiceRunning -> "보정 속도: -"
            ui.lastTmapDataElapsedMs == 0L -> "보정 속도: - (Tmap 데이터 아직 없음)"
            tmapSilentSeconds != null -> "보정 속도: - (Tmap 데이터 ${tmapSilentSeconds}초째 없음)"
            navi.correctionSpeedKph != null -> {
                val tmapSpeedText = if (navi.tmapSpeedKph >= 0) "${navi.tmapSpeedKph}km" else "없음"
                // 숫자를 앞에 둔다 (한 줄이 넘치면 뒤쪽 출처 설명만 잘림)
                String.format(Locale.US, "보정 속도 %.0fkm · Tmap %s · %s", navi.correctionSpeedKph,
                    tmapSpeedText, navi.correctionSpeedSourceLabel)
            }
            else -> "보정 속도: - (속도 정보 없음)"
        }
    }

    /**
     * Tmap 새 데이터가 TMAP_SILENT_SHOW_MS 넘게 없으면 몇 초째인지 (아니면 null).
     * 송신 중이 아니거나 아직 한 번도 못 받았으면 null.
     */
    private fun tmapDataSilentSeconds(ui: BridgeUiState): Long? {
        if (!ui.isServiceRunning || ui.lastTmapDataElapsedMs == 0L) return null
        val silentMs = SystemClock.elapsedRealtime() - ui.lastTmapDataElapsedMs
        return if (silentMs >= TMAP_SILENT_SHOW_MS) silentMs / 1000 else null
    }

    companion object {
        /**
         * 화면: Tmap 새 데이터가 이만큼 없으면 "N초째 없음"을 보여 준다.
         * (주행 중에는 1초마다 오고, 정차 중에는 2~7초 간격이라 정차 중에는 가끔 보일 수 있음)
         */
        private const val TMAP_SILENT_SHOW_MS = 5_000L
        /** 송신 중 화면을 다시 그리는 간격 */
        private const val SCREEN_REFRESH_INTERVAL_MS = 1_000L

        /** 이 프로세스에서 "차량 데이터 받기" 자동 끄기를 이미 확인했는지 */
        private var hasCheckedCarDataThisProcess = false

        /** 완전 종료 때 서비스·화면 정리를 기다렸다가 프로세스를 끝낼 시간 */
        private const val PROCESS_KILL_DELAY_MS = 500L
        private const val LEAVE_BUTTON_TEXT_PIP = "PIP 전환"
        private const val LEAVE_BUTTON_TEXT_BACKGROUND = "백그라운드 전환"
        /** Tmap 재시작: 주행 중지 후 안전운행을 다시 시작하기까지 기다리는 시간 */
        private const val TMAP_RESTART_DELAY_MS = 1_500L
        private const val EXIT_LOG_USER = "[앱] 사용자 종료"

        /** 위젯에서 시작했을 때 Tmap 안전운전 시작 후 홈 화면으로 돌아가기까지 기다리는 시간 */
        private const val RETURN_HOME_DELAY_MS = 1_500L
        /** 홈 화면 위젯의 시작 버튼: 화면을 열면서 송신 시작 */
        const val ACTION_START_BRIDGE = "com.optech.safedrivebridge.action.START_BRIDGE"

        private const val ACTION_PIP_TOGGLE = "com.optech.safedrivebridge.action.PIP_TOGGLE"
        private const val ACTION_PIP_EXIT   = "com.optech.safedrivebridge.action.PIP_EXIT"
        private const val REQUEST_CODE_PIP_TOGGLE = 2001
        private const val REQUEST_CODE_PIP_EXIT   = 2002
    }
}
