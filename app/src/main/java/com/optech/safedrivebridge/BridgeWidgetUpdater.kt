package com.optech.safedrivebridge

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 홈 화면 위젯 그리기.
 *  - 송신 상태(BridgeStateStore)를 따라 최대 1초에 한 번, 보이는 내용이 바뀌었을 때만 다시 그린다.
 *  - 놓인 위젯이 없거나 화면이 꺼져 있으면 그리지 않는다.
 *  - 앱이 비정상 종료되면 마지막 제한속도·카메라가 위젯에 계속 남을 수 있으므로,
 *    송신 중에는 "약 1분 뒤 다시 그리기" 알람을 계속 뒤로 미룬다. 앱이 죽으면 알람이 울려 "중지됨"으로 바뀐다.
 */
object BridgeWidgetUpdater {

    /** 위젯에 보이는 내용 (같으면 다시 그리지 않는다) */
    private data class WidgetContent(
        val bridgeSummary: BridgeSummary,
        val isExitAvailable: Boolean,
        val themeMode: AppThemeMode,
        /** 휴대폰이 지금 다크 모드인지 ("휴대폰 설정 따르기"일 때 바뀌면 다시 그리려고) */
        val isPhoneDark: Boolean
    )

    private val updaterScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val isStateWatchStarted = AtomicBoolean(false)

    /** 아래 값들은 drawLock 안에서만 쓴다 (상태 감시 스레드와 메인 스레드가 함께 부른다) */
    private val drawLock = Any()
    private var placedWidgetIds: IntArray? = null
    private var lastDrawnContent: WidgetContent? = null
    private var heartbeatArmedElapsedMs: Long = NOT_ARMED

    /** 송신 상태를 따라 위젯을 갱신하기 시작한다. 여러 번 불러도 한 번만 시작 */
    fun startWatching(context: Context) {
        if (!isStateWatchStarted.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        updaterScope.launch {
            // StateFlow 라 기다리는 동안 바뀐 값은 건너뛰고 마지막 값만 받는다
            BridgeStateStore.uiState.collect {
                refresh(appContext)
                delay(REFRESH_INTERVAL_MS)
            }
        }
    }

    /** 위젯을 놓거나 지우거나 크기를 바꿨을 때: 놓인 위젯 목록을 다시 읽고 바로 그린다 */
    fun onPlacedWidgetsChanged(context: Context) {
        synchronized(drawLock) { placedWidgetIds = null }
        startWatching(context)
        refresh(context, isForced = true)
    }

    /**
     * 지금 상태로 위젯을 그린다.
     * @param isForced true 면 내용이 같거나 화면이 꺼져 있어도 그린다
     */
    fun refresh(context: Context, isForced: Boolean = false) {
        val appContext = context.applicationContext
        try {
            synchronized(drawLock) { drawIfNeeded(appContext, isForced) }
        } catch (widgetError: Exception) {
            // 위젯 문제로 송신이 멈추면 안 되므로 기록만 한다
            BridgeLog.d("[위젯] 갱신 실패: ${widgetError.javaClass.simpleName} ${widgetError.message.orEmpty()}")
        }
    }

    private fun drawIfNeeded(appContext: Context, isForced: Boolean) {
        val appWidgetManager = AppWidgetManager.getInstance(appContext) ?: return
        val widgetIds = placedWidgetIds
            ?: appWidgetManager.getAppWidgetIds(ComponentName(appContext, BridgeWidgetProvider::class.java))
                .also { queriedWidgetIds -> placedWidgetIds = queriedWidgetIds }

        val uiState = BridgeStateStore.uiState.value
        keepHeartbeat(appContext, isNeeded = uiState.isServiceRunning && widgetIds.isNotEmpty())
        if (widgetIds.isEmpty()) return

        val widgetContent = WidgetContent(
            bridgeSummary   = BridgeSummary.from(uiState),
            isExitAvailable = uiState.isServiceRunning || AppLifecycleMonitor.exitRequestHandler != null,
            themeMode       = BridgePrefs(appContext).themeMode,
            isPhoneDark     = AppTheme.isDarkShown(appContext)
        )
        if (!isForced) {
            if (widgetContent == lastDrawnContent) return
            // 송신 중 화면이 꺼져 있으면 건너뛴다 (켜지면 1초 안에 다시 그림). 중지로 바뀐 것은 꺼져 있어도 그린다
            if (uiState.isServiceRunning && !isScreenOn(appContext)) return
        }

        for (widgetId in widgetIds) {
            appWidgetManager.updateAppWidget(widgetId, buildSizedViews(appContext, appWidgetManager, widgetId, widgetContent))
        }
        lastDrawnContent = widgetContent
    }

    private fun isScreenOn(appContext: Context): Boolean =
        (appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true

    // ───────────── 모양 ─────────────

    /** 위젯 높이에 맞춰 작은 모양(1줄)과 큰 모양(2줄 이상)을 고른다 */
    private fun buildSizedViews(
        appContext: Context,
        appWidgetManager: AppWidgetManager,
        widgetId: Int,
        widgetContent: WidgetContent
    ): RemoteViews {
        val compactViews = buildViews(appContext, R.layout.widget_bridge_compact, widgetContent)
        val largeViews = buildViews(appContext, R.layout.widget_bridge_large, widgetContent)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return RemoteViews(
                mapOf(
                    SizeF(LAYOUT_MIN_WIDTH_DP, COMPACT_LAYOUT_MIN_HEIGHT_DP) to compactViews,
                    SizeF(LAYOUT_MIN_WIDTH_DP, LARGE_LAYOUT_MIN_HEIGHT_DP) to largeViews
                )
            )
        }
        // 안드로이드 11 이하: 가로 화면 높이 = 최소 높이, 세로 화면 높이 = 최대 높이로 알려 준다
        val widgetOptions = appWidgetManager.getAppWidgetOptions(widgetId)
        val landscapeHeightDp = widgetOptions.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT)
        val portraitHeightDp = widgetOptions.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT)
        return RemoteViews(
            if (landscapeHeightDp >= LARGE_LAYOUT_MIN_HEIGHT_DP) largeViews else compactViews,
            if (portraitHeightDp >= LARGE_LAYOUT_MIN_HEIGHT_DP) largeViews else compactViews
        )
    }

    private fun buildViews(appContext: Context, layoutRes: Int, widgetContent: WidgetContent): RemoteViews {
        val bridgeSummary = widgetContent.bridgeSummary
        return RemoteViews(appContext.packageName, layoutRes).apply {
            setImageViewResource(R.id.ivWidgetConnDot, bridgeSummary.optechLinkLevel.dotDrawableRes)
            setTextViewText(R.id.tvWidgetStatus, bridgeSummary.optechStatusText)
            setTextViewText(R.id.tvWidgetRoadLimit, bridgeSummary.roadLimitText)
            setTextViewText(R.id.tvWidgetCamera, bridgeSummary.cameraText)
            setTextViewText(R.id.tvWidgetRoadName, bridgeSummary.roadText)

            if (bridgeSummary.isServiceRunning) {
                setImageViewResource(R.id.btnWidgetToggle, R.drawable.ic_pip_stop)
                setContentDescription(R.id.btnWidgetToggle, "송신 중지")
                setOnClickPendingIntent(R.id.btnWidgetToggle, stopPendingIntent(appContext))
            } else {
                setImageViewResource(R.id.btnWidgetToggle, R.drawable.ic_pip_start)
                setContentDescription(R.id.btnWidgetToggle, "송신 시작")
                setOnClickPendingIntent(R.id.btnWidgetToggle, startPendingIntent(appContext))
            }
            setViewVisibility(R.id.btnWidgetExit, if (widgetContent.isExitAvailable) View.VISIBLE else View.GONE)
            setOnClickPendingIntent(R.id.btnWidgetExit, exitPendingIntent(appContext))
            setOnClickPendingIntent(R.id.widgetRoot, openAppPendingIntent(appContext))
            applyThemeColors(appContext, widgetContent)
        }
    }

    /**
     * 위젯은 홈 화면 앱이 그려서 색 리소스가 "휴대폰" 다크 모드를 따른다.
     *  - 휴대폰 설정 따르기: 리소스 이름으로 넘겨 홈 화면 앱이 고르게 한다 (앱이 꺼져 있어도 다크 모드에 맞춰 바뀜, 안드로이드 12 이상)
     *  - 어둡게/밝게: 고정된 바탕 그림과 색 값을 넘긴다
     * 홈 화면 앱이 예전 뷰를 다시 쓰므로 어느 쪽이든 모든 색을 매번 지정한다.
     */
    private fun RemoteViews.applyThemeColors(appContext: Context, widgetContent: WidgetContent) {
        val cardBackgroundRes: Int
        val buttonBackgroundRes: Int
        when (widgetContent.themeMode) {
            AppThemeMode.DARK -> {
                cardBackgroundRes   = R.drawable.bg_widget_card_dark
                buttonBackgroundRes = R.drawable.bg_widget_button_dark
            }
            AppThemeMode.LIGHT -> {
                cardBackgroundRes   = R.drawable.bg_widget_card_light
                buttonBackgroundRes = R.drawable.bg_widget_button_light
            }
            AppThemeMode.SYSTEM -> {
                cardBackgroundRes   = R.drawable.bg_card
                buttonBackgroundRes = R.drawable.bg_widget_button
            }
        }
        setInt(R.id.widgetRoot, "setBackgroundResource", cardBackgroundRes)
        setInt(R.id.btnWidgetToggle, "setBackgroundResource", buttonBackgroundRes)
        setInt(R.id.btnWidgetExit, "setBackgroundResource", buttonBackgroundRes)

        val themedContext = AppTheme.themedContext(appContext, widgetContent.themeMode)
        val isColorChosenByHome = widgetContent.themeMode == AppThemeMode.SYSTEM &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        for ((viewId, colorMethod, colorRes) in themeColorTargets(widgetContent.bridgeSummary.optechLinkLevel)) {
            if (isColorChosenByHome) {
                setColor(viewId, colorMethod, colorRes)
            } else {
                setInt(viewId, colorMethod, ContextCompat.getColor(themedContext, colorRes))
            }
        }
    }

    /** 위젯에서 테마 색을 쓰는 곳: (뷰, 색을 지정하는 함수, 색). 제한속도 원은 두 테마 모두 흰 바탕이라 제외 */
    private fun themeColorTargets(optechLinkLevel: OptechLinkLevel): List<Triple<Int, String, Int>> = listOf(
        Triple(R.id.tvWidgetStatus,   "setTextColor",   R.color.text_primary),
        Triple(R.id.tvWidgetCamera,   "setTextColor",   R.color.accent_amber),
        Triple(R.id.tvWidgetRoadName, "setTextColor",   R.color.text_secondary),
        Triple(R.id.ivWidgetConnDot,  "setColorFilter", optechLinkLevel.dotColorRes),
        Triple(R.id.btnWidgetToggle,  "setColorFilter", R.color.text_primary),
        Triple(R.id.btnWidgetExit,    "setColorFilter", R.color.text_primary)
    )

    // ───────────── 누름 동작 ─────────────

    private fun openAppPendingIntent(appContext: Context): PendingIntent {
        val openAppIntent = Intent(appContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(appContext, REQUEST_CODE_OPEN_APP, openAppIntent, PENDING_INTENT_FLAGS)
    }

    /** 시작: 앱이 떠 있으면 화면 없이 바로, 꺼져 있으면 앱 화면을 잠깐 열어 시작 (WidgetStartActivity 가 고름) */
    private fun startPendingIntent(appContext: Context): PendingIntent {
        val startIntent = Intent(appContext, WidgetStartActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(appContext, REQUEST_CODE_START, startIntent, PENDING_INTENT_FLAGS)
    }

    private fun stopPendingIntent(appContext: Context): PendingIntent =
        widgetBroadcastPendingIntent(appContext, REQUEST_CODE_STOP, BridgeWidgetProvider.ACTION_WIDGET_STOP)

    private fun exitPendingIntent(appContext: Context): PendingIntent =
        widgetBroadcastPendingIntent(appContext, REQUEST_CODE_EXIT, BridgeWidgetProvider.ACTION_WIDGET_EXIT)

    private fun widgetBroadcastPendingIntent(appContext: Context, requestCode: Int, broadcastAction: String): PendingIntent {
        val broadcastIntent = Intent(appContext, BridgeWidgetProvider::class.java).setAction(broadcastAction)
        return PendingIntent.getBroadcast(appContext, requestCode, broadcastIntent, PENDING_INTENT_FLAGS)
    }

    // ───────────── 앱이 죽었을 때 위젯 되돌리기 ─────────────

    /** 송신 중이면 알람을 뒤로 미루고(HEARTBEAT_REARM_MS 마다), 아니면 취소한다 */
    private fun keepHeartbeat(appContext: Context, isNeeded: Boolean) {
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val isArmed = heartbeatArmedElapsedMs != NOT_ARMED
        if (!isNeeded && !isArmed) return
        if (isNeeded && isArmed && nowElapsedMs - heartbeatArmedElapsedMs < HEARTBEAT_REARM_MS) return

        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val heartbeatPendingIntent = widgetBroadcastPendingIntent(
            appContext, REQUEST_CODE_HEARTBEAT, BridgeWidgetProvider.ACTION_WIDGET_HEARTBEAT
        )
        if (isNeeded) {
            // 화면이 꺼진 기기를 깨우지 않는 종류 (깨어 있을 때만 울림)
            alarmManager.set(AlarmManager.ELAPSED_REALTIME, nowElapsedMs + HEARTBEAT_DELAY_MS, heartbeatPendingIntent)
            heartbeatArmedElapsedMs = nowElapsedMs
        } else {
            alarmManager.cancel(heartbeatPendingIntent)
            heartbeatArmedElapsedMs = NOT_ARMED
        }
    }

    private const val REFRESH_INTERVAL_MS = 1_000L
    private const val HEARTBEAT_DELAY_MS = 60_000L
    private const val HEARTBEAT_REARM_MS = 20_000L
    private const val NOT_ARMED = -1L

    private const val LAYOUT_MIN_WIDTH_DP = 180f
    private const val COMPACT_LAYOUT_MIN_HEIGHT_DP = 50f
    private const val LARGE_LAYOUT_MIN_HEIGHT_DP = 132f

    private const val REQUEST_CODE_OPEN_APP  = 3001
    private const val REQUEST_CODE_START     = 3002
    private const val REQUEST_CODE_STOP      = 3003
    private const val REQUEST_CODE_EXIT      = 3004
    private const val REQUEST_CODE_HEARTBEAT = 3005
    private const val PENDING_INTENT_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
}
