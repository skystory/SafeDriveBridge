package com.optech.safedrivebridge

import android.app.Activity
import android.app.Application
import android.os.Bundle

/**
 * 앱 화면이 보이는지(포그라운드·PIP) 백그라운드인지 추적하고,
 * 서비스가 "앱 완전 종료"를 요청할 수 있게 연결해 준다.
 *
 *  - 시작된(started) 화면이 하나라도 있으면 보이는 상태. PIP 창은 started 상태라 보이는 것으로 본다.
 *    설정 화면으로 넘어갈 때도 MainActivity 는 멈추지만 SettingsActivity 가 시작되므로 보이는 상태다.
 *  - 시작된 화면이 하나도 없으면 백그라운드. 그 시각을 backgroundSinceMs 에 남긴다.
 */
object AppLifecycleMonitor : Application.ActivityLifecycleCallbacks {

    private var isRegistered = false
    private val screenTracker = AppScreenTracker()

    /** 백그라운드로 간 시각 (화면이 보이는 중이면 0) */
    @Volatile
    var backgroundSinceMs: Long = 0L
        private set

    /** 앱 화면(설정 화면 포함)을 크게 띄워 보고 있는지. PIP 창·백그라운드는 false */
    val isFullScreenShown: Boolean
        get() = screenTracker.isFullScreenShown

    val isInBackground: Boolean
        get() = backgroundSinceMs > 0L

    /**
     * 서비스 → 화면 쪽 "완전 종료" 요청 처리기. MainActivity 가 살아 있는 동안 등록해 둔다.
     * (백그라운드에서는 서비스가 화면을 새로 띄울 수 없어서, 살아 있는 화면에 직접 요청한다)
     */
    @Volatile
    var exitRequestHandler: ((exitReason: String?) -> Unit)? = null

    /**
     * 서비스 → 화면 쪽 "Tmap 안전운행 다시 시작" 요청 처리기. Tmap 지도(NavigationFragment)는 화면에 있으므로
     * MainActivity 가 살아 있는 동안 등록해 둔다. 메인 스레드에서 부른다.
     * 돌려주는 값: 실제로 다시 시작을 걸었는지 (지도 화면이 없거나 종료 중이면 false)
     */
    @Volatile
    var tmapRestartHandler: (() -> Boolean)? = null

    /**
     * 위젯 → 화면 쪽 "화면을 열지 않고 송신 시작" 요청 처리기. MainActivity 가 살아 있는 동안 등록해 둔다.
     * 돌려주는 값: 시작했는지 (Tmap 이 아직 준비되지 않아 화면을 열어야 하면 false)
     */
    @Volatile
    var widgetStartHandler: (() -> Boolean)? = null

    /** 앱 작업이 닫혀 화면이 사라질 때: 화면 쪽 처리기를 내려놓는다 */
    fun clearScreenHandlers() {
        exitRequestHandler = null
        tmapRestartHandler = null
        widgetStartHandler = null
    }

    fun register(application: Application) {
        if (isRegistered) return
        isRegistered = true
        application.registerActivityLifecycleCallbacks(this)
    }

    /** MainActivity 가 PIP 창으로 바뀌거나 PIP 창에서 돌아올 때 알려 준다 */
    fun updatePipMode(activity: Activity, isInPip: Boolean) {
        screenTracker.onPipModeChanged(activity, isInPip)
    }

    override fun onActivityStarted(activity: Activity) {
        screenTracker.onScreenStarted(activity)
        if (backgroundSinceMs > 0L) {
            BridgeLog.d("[앱] 화면으로 돌아옴")
        }
        backgroundSinceMs = 0L
    }

    override fun onActivityStopped(activity: Activity) {
        screenTracker.onScreenStopped(activity)
        if (!screenTracker.hasStartedScreen && !activity.isChangingConfigurations) {
            backgroundSinceMs = System.currentTimeMillis()
            // 종료 중(화면을 닫는 중)이면 백그라운드 이동이 아니므로 기록하지 않는다
            if (!activity.isFinishing) BridgeLog.d("[앱] 백그라운드로 이동")
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {
        screenTracker.onScreenDestroyed(activity)
    }
}
