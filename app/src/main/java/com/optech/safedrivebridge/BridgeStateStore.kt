package com.optech.safedrivebridge

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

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
    val naviState: OptechNaviState = OptechNaviState()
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
                // 중지 후 화면에 이전 카메라/제한속도가 남지 않게 초기화
                naviState = OptechNaviState()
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

    fun updateNaviState(state: OptechNaviState) {
        _uiState.update { it.copy(naviState = state) }
    }

    fun recordSendResult(succeeded: Boolean, error: String?) {
        _uiState.update {
            it.copy(
                sentPacketCount = if (succeeded) it.sentPacketCount + 1 else it.sentPacketCount,
                lastSendError = if (succeeded) null else error
            )
        }
    }

    fun setActiveNetwork(networkLabel: String) {
        if (_uiState.value.activeNetworkLabel == networkLabel) return
        _uiState.update { it.copy(activeNetworkLabel = networkLabel) }
    }

    fun resetSessionCounters() {
        _uiState.update { it.copy(sentPacketCount = 0L, lastSendError = null) }
    }
}
