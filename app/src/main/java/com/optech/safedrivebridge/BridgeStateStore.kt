package com.optech.safedrivebridge

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** 화면에 보여 줄 차량 정보 (SafeDriveCarSender 에서 받은 값) */
data class CarDataUiState(
    /** 받기 루프가 켜져 있는지 (설정 "차량 데이터 받기" + 송신 중) */
    val isReceiverOn: Boolean = false,
    /** 최근 CAR_DATA_FRESH_MS 안에 받았는지 */
    val isReceiving: Boolean = false,
    /** 한 번이라도 받았는지 (끊김과 아직 못 받음 구분) */
    val hasEverReceived: Boolean = false,
    val senderIp: String? = null,
    /** 마지막으로 받은 지 몇 ms (못 받았으면 -1) */
    val lastReceivedAgoMs: Long = -1L,
    val latestPacket: CarDataPacket? = null,
    /** 받기 포트(UDP 7726)를 못 열었을 때 문구 (다른 앱이 쓰는 중 등). 열리면 null */
    val openFailureText: String? = null
)

data class BridgeUiState(
    val isServiceRunning: Boolean = false,
    val tmapStatus: String = "대기 중",
    val tmapReady: Boolean = false,
    val optechConnected: Boolean = false,
    /** 수신부가 우리 패킷을 받고 있음 (폰 IP 로 유니캐스트 비콘이 옴) */
    val optechReceiveConfirmed: Boolean = false,
    val optechIp: String? = null,
    val optechPort: Int = 7706,
    val optechOnroad: Boolean = false,
    val sentPacketCount: Long = 0L,
    val lastSendError: String? = null,
    /** 마지막으로 송신에 성공한 네트워크 (예: "핫스팟(swlan0 192.168.43.1)") */
    val activeNetworkLabel: String = "",
    val naviState: OptechNaviState = OptechNaviState(),
    /** Tmap 안전정보(EDC)를 마지막으로 받은 시각 (SystemClock.elapsedRealtime, 아직 없으면 0). 화면에서 끊김 판단용 */
    val lastTmapDataElapsedMs: Long = 0L,
    val carData: CarDataUiState = CarDataUiState()
)

object BridgeStateStore {
    private val _uiState = MutableStateFlow(BridgeUiState())
    val uiState: StateFlow<BridgeUiState> = _uiState.asStateFlow()

    fun setServiceRunning(running: Boolean) {
        _uiState.update {
            if (running) it.copy(isServiceRunning = true)
            else it.copy(
                isServiceRunning = false,
                optechConnected = false,
                optechReceiveConfirmed = false,
                optechIp = null,
                optechOnroad = false,
                lastSendError = null,
                activeNetworkLabel = "",
                // 중지 후 화면에 이전 카메라/제한속도·차량 정보가 남지 않게 초기화
                naviState = OptechNaviState(),
                lastTmapDataElapsedMs = 0L,
                carData = CarDataUiState()
            )
        }
    }

    fun setTmapStatus(status: String, ready: Boolean) {
        _uiState.update { it.copy(tmapStatus = status, tmapReady = ready) }
    }

    fun updateOptechBeacon(ip: String, port: Int, onroad: Boolean) {
        _uiState.update {
            it.copy(
                optechConnected = true,
                optechIp = ip,
                optechPort = port,
                optechOnroad = onroad
            )
        }
    }

    fun markOptechDisconnected() {
        _uiState.update {
            it.copy(
                optechConnected = false,
                optechReceiveConfirmed = false,
                optechIp = null,
                optechOnroad = false
            )
        }
    }

    fun setOptechReceiveConfirmed(confirmed: Boolean) {
        _uiState.update { it.copy(optechReceiveConfirmed = confirmed) }
    }

    /**
     * @param tmapDataElapsedMs Tmap 에서 새 데이터를 받아 만든 상태면 그 시각, 끊김으로 지우는 경우는 null (시각 유지)
     */
    fun updateNaviState(state: OptechNaviState, tmapDataElapsedMs: Long? = null) {
        _uiState.update {
            it.copy(naviState = state, lastTmapDataElapsedMs = tmapDataElapsedMs ?: it.lastTmapDataElapsedMs)
        }
    }

    fun recordSendResult(succeeded: Boolean, error: String?) {
        _uiState.update {
            it.copy(
                sentPacketCount = if (succeeded) it.sentPacketCount + 1 else it.sentPacketCount,
                lastSendError = if (succeeded) null else error
            )
        }
    }

    fun updateCarData(carData: CarDataUiState) {
        _uiState.update { it.copy(carData = carData) }
    }

    fun setActiveNetwork(networkLabel: String) {
        if (_uiState.value.activeNetworkLabel == networkLabel) return
        _uiState.update { it.copy(activeNetworkLabel = networkLabel) }
    }

    fun resetSessionCounters() {
        _uiState.update { it.copy(sentPacketCount = 0L, lastSendError = null) }
    }
}
