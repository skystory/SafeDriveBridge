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

    /** 화면 테마: 어둡게(기본) / 밝게 / 휴대폰 설정 따르기. 앱 화면·PIP 창·홈 화면 위젯에 함께 적용 */
    var themeMode: AppThemeMode
        get() = AppThemeMode.fromName(prefs.getString(KEY_THEME_MODE, null))
        set(value) = prefs.edit().putString(KEY_THEME_MODE, value.name).apply()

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

    /**
     * 차량 데이터 받기 (헤드유닛 NEMESIS 패키지 SafeDriveCarSender 가 UDP 7726 으로 보내는 차량 GPS·차속).
     * 켜면 Tmap 속도가 없거나 차속과 10km/h 이상 차이 날 때 카메라 거리 보정·제한속도 변화 판단에 차속을 쓴다. 기본은 끔.
     * 끔 → 켬으로 바꾸면 "켠 뒤 받았는지" 확인을 처음부터 다시 한다. (turnOffCarDataIfNeverReceived 참고)
     */
    var receiveCarData: Boolean
        get() = prefs.getBoolean(KEY_RECEIVE_CAR_DATA, false)
        set(value) {
            val wasReceiveCarDataEnabled = receiveCarData
            val prefsEditor = prefs.edit().putBoolean(KEY_RECEIVE_CAR_DATA, value)
            if (value && !wasReceiveCarDataEnabled) {
                prefsEditor
                    .putBoolean(KEY_CAR_DATA_LISTENED_SINCE_ENABLED, false)
                    .putBoolean(KEY_CAR_DATA_RECEIVED_SINCE_ENABLED, false)
            }
            prefsEditor.apply()
        }

    /** 헤드유닛 패키지에서 한 번이라도 받은 적 있는지. 받은 뒤로는 켤 때 패키지 설치 안내를 띄우지 않는다 */
    val hasEverReceivedCarData: Boolean
        get() = prefs.getBoolean(KEY_CAR_DATA_EVER_RECEIVED, false)

    /** "차량 데이터 받기"를 켠 뒤 받기 포트를 실제로 열었는지 (받아 볼 기회가 있었는지) */
    val hasListenedCarDataSinceEnabled: Boolean
        get() = prefs.getBoolean(KEY_CAR_DATA_LISTENED_SINCE_ENABLED, false)

    /** "차량 데이터 받기"를 켠 뒤 헤드유닛 패키지에서 한 번이라도 받았는지 */
    val hasReceivedCarDataSinceEnabled: Boolean
        get() = prefs.getBoolean(KEY_CAR_DATA_RECEIVED_SINCE_ENABLED, false)

    /** 받기 포트를 열 때마다 호출. 이미 기록돼 있으면 쓰지 않는다 */
    fun markCarDataListenStarted() {
        if (hasListenedCarDataSinceEnabled) return
        prefs.edit().putBoolean(KEY_CAR_DATA_LISTENED_SINCE_ENABLED, true).apply()
    }

    /**
     * 헤드유닛 패키지에서 받을 때마다 호출 (0.2초마다 오지만 이미 기록돼 있으면 읽기만 한다).
     * @return 처음 받은 것이면 true (설치 안내를 이제 그만 띄움)
     */
    fun markCarDataReceived(): Boolean {
        val isFirstEverReceive = !hasEverReceivedCarData
        if (!isFirstEverReceive && hasReceivedCarDataSinceEnabled && hasListenedCarDataSinceEnabled) return false
        prefs.edit()
            .putBoolean(KEY_CAR_DATA_EVER_RECEIVED, true)
            .putBoolean(KEY_CAR_DATA_LISTENED_SINCE_ENABLED, true)
            .putBoolean(KEY_CAR_DATA_RECEIVED_SINCE_ENABLED, true)
            .apply()
        return isFirstEverReceive
    }

    /**
     * 앱을 켤 때 한 번: "차량 데이터 받기"를 켠 뒤 받기 포트를 열었는데 헤드유닛에서 한 번도 못 받았으면 끈다.
     * (패키지를 설치하지 않았거나 차량 Wi-Fi 에 연결하지 않은 채 켜 둔 경우)
     * @return 이번에 껐으면 true
     */
    fun turnOffCarDataIfNeverReceived(): Boolean {
        if (!receiveCarData) return false
        if (!hasListenedCarDataSinceEnabled || hasReceivedCarDataSinceEnabled) return false
        receiveCarData = false
        return true
    }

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
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_LOG_ENABLED = "log_enabled"
        private const val KEY_VERBOSE_LOG_ENABLED = "verbose_log_enabled"
        private const val KEY_AUTO_EXIT_DISCONNECTED = "auto_exit_when_disconnected"
        private const val KEY_AUTO_RESTART_TMAP = "auto_restart_tmap_when_stalled"
        private const val KEY_LAST_EXIT_REQUESTED_MS = "last_exit_requested_ms"
        private const val KEY_SKIPPED_UPDATE_VERSION = "skipped_update_version"
        private const val KEY_RECEIVE_CAR_DATA = "receive_car_data"
        private const val KEY_CAR_DATA_EVER_RECEIVED = "car_data_ever_received"
        private const val KEY_CAR_DATA_LISTENED_SINCE_ENABLED = "car_data_listened_since_enabled"
        private const val KEY_CAR_DATA_RECEIVED_SINCE_ENABLED = "car_data_received_since_enabled"

        /** 종료 후 이 시간 안에 다시 열리면 시스템이 띄운 것으로 보고 바로 닫는다 */
        const val RELAUNCH_BLOCK_AFTER_EXIT_MS = 2_000L
    }
}
