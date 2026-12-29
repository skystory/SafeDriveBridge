package com.optech.safedrivebridge

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.os.Bundle

/**
 * 홈 화면 위젯 (PIP 창과 같은 내용: 연결 상태 · 제한속도 · 카메라 · 도로명 · 시작/중지 · 종료).
 * 화면 그리기는 BridgeWidgetUpdater 가 하고, 여기서는 시스템 알림과 버튼 누름만 받는다.
 */
class BridgeWidgetProvider : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent) {
        BridgeLog.init(context)
        when (intent.action) {
            ACTION_WIDGET_STOP      -> stopBridge(context)
            ACTION_WIDGET_EXIT      -> exitApp(context)
            ACTION_WIDGET_HEARTBEAT -> BridgeWidgetUpdater.refresh(context, isForced = true)
            else                    -> super.onReceive(context, intent)
        }
    }

    /** 위젯을 새로 놓았을 때, 재부팅·앱 업데이트 뒤 */
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        BridgeWidgetUpdater.onPlacedWidgetsChanged(context)
    }

    /** 위젯 크기를 바꿨을 때 (작은/큰 모양 다시 고르기) */
    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        BridgeWidgetUpdater.onPlacedWidgetsChanged(context)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        BridgeWidgetUpdater.onPlacedWidgetsChanged(context)
    }

    private fun stopBridge(context: Context) {
        BridgeLog.d("[위젯] 송신 중지 누름")
        OptechBridgeService.stop(context)
        // 이미 중지된 상태(위젯만 예전 모습)였어도 지금 상태로 다시 그린다
        BridgeWidgetUpdater.refresh(context, isForced = true)
    }

    private fun exitApp(context: Context) {
        val screenExitHandler = AppLifecycleMonitor.exitRequestHandler
        when {
            // 송신 중: 알림의 "앱 종료"와 같은 경로 (화면이 있으면 Tmap SDK 정리까지, 없으면 서비스가 직접 종료)
            BridgeStateStore.uiState.value.isServiceRunning ->
                OptechBridgeService.requestExit(context, exitSourceLabel = "위젯")
            // 송신은 멈췄지만 앱 화면이 백그라운드에 남아 있음
            screenExitHandler != null -> {
                BridgeLog.d("[앱] 위젯에서 앱 종료")
                screenExitHandler(null)
            }
            // 앱이 이미 꺼져 있음 (위젯만 예전 모습)
            else -> BridgeWidgetUpdater.refresh(context, isForced = true)
        }
    }

    companion object {
        const val ACTION_WIDGET_STOP      = "com.optech.safedrivebridge.action.WIDGET_STOP"
        const val ACTION_WIDGET_EXIT      = "com.optech.safedrivebridge.action.WIDGET_EXIT"
        const val ACTION_WIDGET_HEARTBEAT = "com.optech.safedrivebridge.action.WIDGET_HEARTBEAT"
    }
}
