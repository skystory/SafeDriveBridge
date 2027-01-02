package com.optech.safedrivebridge

import android.app.Application
import android.content.res.Configuration

class BridgeApplication : Application() {

    /** 앱 프로세스 시작: 어느 화면이 먼저 열려도 저장된 테마로 보이게 화면보다 먼저 적용한다 */
    override fun onCreate() {
        super.onCreate()
        AppTheme.start(this, BridgePrefs(this).themeMode)
    }

    /** 휴대폰 다크 모드가 켜지거나 꺼지면(일몰 자동 전환 등) 화면과 위젯에 바로 반영한다. 화면이 없어도 불린다 */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (AppTheme.onPhoneConfigurationChanged(newConfig)) BridgeWidgetUpdater.refresh(this)
    }
}
