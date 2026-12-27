package com.optech.safedrivebridge

import android.content.Context

class BridgePrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var tmapApiKey: String
        get() = prefs.getString(KEY_TMAP_API_KEY, "")?.trim().orEmpty()
        set(value) = prefs.edit().putString(KEY_TMAP_API_KEY, value.trim()).apply()

    /** Empty string means auto-discover via UDP 7705 beacon + broadcast. */
    var targetIp: String
        get() = prefs.getString(KEY_TARGET_IP, "")?.trim().orEmpty()
        set(value) = prefs.edit().putString(KEY_TARGET_IP, value.trim()).apply()

    /** 송신 네트워크 선택: 자동 / Wi-Fi(접속한 Wi-Fi) / 핫스팟(내 폰 핫스팟) */
    var networkMode: BridgeNetworkMode
        get() = BridgeNetworkMode.fromName(prefs.getString(KEY_NETWORK_MODE, null))
        set(value) = prefs.edit().putString(KEY_NETWORK_MODE, value.name).apply()

    var ignoreMobileCam: Boolean
        get() = prefs.getBoolean(KEY_IGNORE_MOBILE_CAM, false)
        set(value) = prefs.edit().putBoolean(KEY_IGNORE_MOBILE_CAM, value).apply()

    /**
     * 후면 단속 카메라(75 후면 과속, 76 후면 신호과속, 86~89 후면 구간단속)를
     * OPTECH 가 감속하는 일반 카메라 타입으로 바꿔 보낼지 여부.
     * (OPTECH 수신부는 0,1,2,3,4,8 만 감속에 사용. 7 이동식은 카메라로 받은 뒤 값을 지워 버린다)
     */
    var decelForRearCam: Boolean
        get() = prefs.getBoolean(KEY_REAR_CAM_DECEL, true)
        set(value) = prefs.edit().putBoolean(KEY_REAR_CAM_DECEL, value).apply()

    var muteTmapVoice: Boolean
        get() = prefs.getBoolean(KEY_MUTE_TMAP_VOICE, true)
        set(value) = prefs.edit().putBoolean(KEY_MUTE_TMAP_VOICE, value).apply()

    var autoPipOnLeave: Boolean
        get() = prefs.getBoolean(KEY_AUTO_PIP, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_PIP, value).apply()

    /** 로그 기록 사용 여부 (켜져 있을 때만 logcat·로그 파일에 남김) */
    var logEnabled: Boolean
        get() = prefs.getBoolean(KEY_LOG_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_LOG_ENABLED, value).apply()

    /** 상세 로그 (1초마다 Tmap 원본 값과 OPTECH 로 보낸 값 기록). 로그 기록이 켜져 있을 때만 의미 있음 */
    var verboseLogEnabled: Boolean
        get() = prefs.getBoolean(KEY_VERBOSE_LOG_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_VERBOSE_LOG_ENABLED, value).apply()

    /** 폰 GPS 는 잡히는데 Tmap 안전정보가 30초 넘게 안 오면 Tmap 안전운행을 자동으로 다시 시작 */
    var autoRestartTmapWhenStalled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_RESTART_TMAP, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_RESTART_TMAP, value).apply()

    /** OPTECH 와 통신이 없으면 앱 자동 종료 (시작 후 5분 동안 연결 없음 / 백그라운드에서 5분 이상 끊김) */
    var autoExitWhenDisconnected: Boolean
        get() = prefs.getBoolean(KEY_AUTO_EXIT_DISCONNECTED, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_EXIT_DISCONNECTED, value).apply()

    /**
     * 마지막으로 앱 종료를 요청한 시각.
     * 종료 직후 시스템이 화면·송신을 다시 띄우는 경우를 막는 데 쓴다.
     * (종료 0.5초 뒤 프로세스를 끝내므로 비동기 apply 가 아니라 commit 으로 바로 저장)
     */
    var lastExitRequestedMs: Long
        get() = prefs.getLong(KEY_LAST_EXIT_REQUESTED_MS, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_EXIT_REQUESTED_MS, value).commit()
        }

    /** 종료 요청 후 아직 RELAUNCH_BLOCK_AFTER_EXIT_MS 가 지나지 않았는지 */
    fun isRightAfterExit(nowMs: Long = System.currentTimeMillis()): Boolean {
        val elapsedSinceExitMs = nowMs - lastExitRequestedMs
        return elapsedSinceExitMs in 0 until RELAUNCH_BLOCK_AFTER_EXIT_MS
    }

    /** "이 버전 건너뛰기"로 안내를 끈 버전 (예: 1.0.2). 더 새 버전이 나오면 다시 안내한다 */
    var skippedUpdateVersion: String
        get() = prefs.getString(KEY_SKIPPED_UPDATE_VERSION, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SKIPPED_UPDATE_VERSION, value).apply()

    var autoStartOnLaunch: Boolean
        get() = prefs.getBoolean(KEY_AUTO_START, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_START, value).apply()

    companion object {
        private const val PREFS_NAME = "safe_drive_bridge_prefs"
        private const val KEY_TMAP_API_KEY = "tmap_api_key"
        private const val KEY_TARGET_IP = "target_ip"
        private const val KEY_NETWORK_MODE = "network_mode"
        private const val KEY_IGNORE_MOBILE_CAM = "ignore_mobile_cam"
        private const val KEY_MUTE_TMAP_VOICE = "mute_tmap_voice"
        private const val KEY_REAR_CAM_DECEL = "rear_cam_decel"
        private const val KEY_AUTO_PIP = "auto_pip_on_leave"
        private const val KEY_AUTO_START = "auto_start_on_launch"
        private const val KEY_LOG_ENABLED = "log_enabled"
        private const val KEY_VERBOSE_LOG_ENABLED = "verbose_log_enabled"
        private const val KEY_AUTO_EXIT_DISCONNECTED = "auto_exit_when_disconnected"
        private const val KEY_AUTO_RESTART_TMAP = "auto_restart_tmap_when_stalled"
        private const val KEY_LAST_EXIT_REQUESTED_MS = "last_exit_requested_ms"
        private const val KEY_SKIPPED_UPDATE_VERSION = "skipped_update_version"

        /** 종료 후 이 시간 안에 다시 열리면 시스템이 띄운 것으로 보고 바로 닫는다 */
        const val RELAUNCH_BLOCK_AFTER_EXIT_MS = 2_000L
    }
}
