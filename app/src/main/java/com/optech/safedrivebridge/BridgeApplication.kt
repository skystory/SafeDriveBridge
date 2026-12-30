package com.optech.safedrivebridge

import android.app.Application

/** 앱 프로세스 시작: 어느 화면이 먼저 열려도 저장된 테마로 보이게 화면보다 먼저 적용한다 */
class BridgeApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AppTheme.apply(BridgePrefs(this).themeMode)
    }
}
