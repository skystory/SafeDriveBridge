package com.optech.safedrivebridge

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * 위젯의 시작 버튼을 받는, 화면에 보이지 않는 중간 화면.
 *  - 앱이 떠 있고 Tmap 이 준비돼 있으면: 화면을 열지 않고 바로 송신을 시작한다.
 *  - 앱이 꺼져 있으면: Tmap SDK 는 앱 화면에서만 켤 수 있으므로 MainActivity 를 연다.
 *    (MainActivity 는 Tmap 안전운전이 시작되면 홈 화면으로 돌아간다)
 *
 * 방송(BroadcastReceiver)이 아니라 화면으로 받는 이유: 안드로이드는 백그라운드에서 위치 서비스를 시작하거나
 * 다른 화면을 여는 것을 막는데, 사용자가 누른 화면에서는 허용된다.
 */
class WidgetStartActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BridgeLog.init(this)
        val isStartedWithoutScreen = AppLifecycleMonitor.widgetStartHandler?.invoke() == true
        if (!isStartedWithoutScreen) openMainScreenToStart()
        // 화면 없는 테마(NoDisplay)는 onCreate 안에서 반드시 닫아야 한다
        finish()
    }

    private fun openMainScreenToStart() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .setAction(MainActivity.ACTION_START_BRIDGE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        )
    }
}
