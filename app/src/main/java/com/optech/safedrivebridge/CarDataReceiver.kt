package com.optech.safedrivebridge

import android.os.SystemClock
import kotlinx.coroutines.delay
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.Locale

/**
 * 헤드유닛 SafeDriveCarSender 가 보내는 차량 GPS·차속(UDP 7726)을 받는다.
 *  - 설정 "차량 데이터 받기"가 켜져 있을 때만 포트를 연다. (1초마다 설정을 확인해 바로 열고 닫음)
 *  - 같은 패킷이 직접 전송과 브로드캐스트로 두 번 와서 (세션, 순번)으로 거른다.
 *  - 1초에 한 번 "SAFEDRIVE_ACK <seq>"를 차량 Wi-Fi 로 돌려보내 차 화면에 "수신 확인"이 나오게 한다. (CarAckSender)
 *  - 받은 값은 카메라 거리 보정(freshVehicleSpeedKph), 화면(BridgeStateStore.carData),
 *    Tmap 위치 보조(CarLocationHub → TmapCarAwareLocationProvider)에 쓴다.
 * 폰이 차량 Wi-Fi(헤드유닛 핫스팟)에 연결돼 있어야 받을 수 있다.
 */
class CarDataReceiver(
    /** 설정 "차량 데이터 받기" (매번 읽어 바로 반영) */
    private val isReceiveEnabled: () -> Boolean,
    /** 받기 포트를 열 때마다 (받아 볼 기회가 있었다는 기록용) */
    private val onListenStarted: () -> Unit = {},
    /** 헤드유닛 패킷을 받을 때마다 (헤드유닛 패키지 동작 확인 기록용) */
    private val onPacketAccepted: () -> Unit = {},
    /** 수신 확인(ACK)을 차량 Wi-Fi 로 보내는 곳 */
    private val ackSender: CarAckSender = CarAckSender(connectivityManager = null)
) {
    @Volatile private var receiveSocket: DatagramSocket? = null
    @Volatile private var latestCarPacket: CarDataPacket? = null
    @Volatile private var latestReceivedElapsedMs: Long = 0L
    @Volatile private var latestSenderIp: String? = null
    /** 받기 포트를 못 열었을 때 화면에 보여 줄 문구 (열리면 null) */
    @Volatile private var openFailureText: String? = null

    // 아래는 받기 루프(한 스레드)에서만 쓴다
    private val packetDeduplicator = CarPacketDeduplicator()
    @Volatile private var isReceiverOpen = false
    private var lastAckElapsedMs: Long = 0L
    private var lastUiPublishElapsedMs: Long = 0L
    private var isReceivingLogged = false
    /** 끊김을 기록한 뒤 다시 들어오기를 기다리는 중인지 */
    private var isWaitingAfterLost = false
    private var lastLoggedSessionId: String? = null
    private var speedValidLogState = DebouncedFlagLog(CAR_STATE_LOG_HOLD_MS)
    private var gpsValidLogState = DebouncedFlagLog(CAR_STATE_LOG_HOLD_MS)
    private var lastSocketErrorText: String? = null
    private var hasLoggedUnknownPacket = false
    /** 실패를 이미 기록한 콜백 이름 */
    private val failedCallbackNames = mutableSetOf<String>()
    private var packetCountInWindow: Int = 0
    private var statsWindowStartElapsedMs: Long = 0L

    /**
     * 받기 루프. 서비스가 도는 동안(isServiceRunning) IO 스레드에서 계속 돈다.
     * 소켓 receive 가 1초마다 풀려 설정 변경·끊김을 확인한다.
     */
    suspend fun runReceiveLoop(isServiceRunning: () -> Boolean) {
        val receiveBuffer = ByteArray(RECEIVE_BUFFER_BYTES)
        // 이 루프가 마지막으로 연 소켓. close() 가 필드를 비우는 순간과 겹쳐도 끝날 때 반드시 닫는다
        var lastOpenedSocket: DatagramSocket? = null
        try {
            while (isServiceRunning()) {
                if (!isReceiveEnabled()) {
                    if (isReceiverOpen) closeReceiver("설정에서 끔")
                    delay(SETTING_CHECK_INTERVAL_MS)
                    continue
                }
                val socket = receiveSocket ?: openReceiver()?.also { lastOpenedSocket = it }
                if (socket == null) {
                    delay(SOCKET_RETRY_DELAY_MS)
                    continue
                }
                try {
                    val receivedPacket = DatagramPacket(receiveBuffer, receiveBuffer.size)
                    socket.receive(receivedPacket)
                    handleReceivedPacket(socket, receivedPacket)
                } catch (_: SocketTimeoutException) {
                    // 1초 동안 아무것도 안 옴: 아래에서 끊김 확인
                } catch (e: Exception) {
                    if (!isServiceRunning()) break
                    logSocketErrorOnce("받기 오류: ${e.javaClass.simpleName} ${e.message.orEmpty()}")
                    closeSocketQuietly()
                    delay(SOCKET_RETRY_DELAY_MS)
                }
                checkReceiveTimeout()
                publishUiStateIfDue(force = false)
            }
        } finally {
            // 서비스 종료(코루틴 취소 포함): 소켓을 닫고 화면의 차량 정보를 비운다
            try { lastOpenedSocket?.close() } catch (_: Exception) {}
            if (isReceiverOpen || receiveSocket != null) closeReceiver(reason = null)
        }
    }

    /** 최근 CAR_DATA_FRESH_MS 안에 받은 차속 km/h (받기를 껐거나 끊겼거나 차속을 못 읽으면 null) */
    fun freshVehicleSpeedKph(): Double? {
        val carPacket = latestCarPacket ?: return null
        if (SystemClock.elapsedRealtime() - latestReceivedElapsedMs > CAR_DATA_FRESH_MS) return null
        return carPacket.vehicleSpeedKmh
    }

    /** 마지막 차량 패킷을 받은 지 몇 ms (받기를 껐거나 이번 송신에서 받은 적 없으면 null) */
    fun silentMs(): Long? {
        val receivedElapsedMs = latestReceivedElapsedMs
        if (receivedElapsedMs == 0L) return null
        return SystemClock.elapsedRealtime() - receivedElapsedMs
    }

    /** 서비스 종료: 받기 소켓을 닫아 receive 를 풀어 준다 */
    fun close() {
        closeSocketQuietly()
    }

    private fun openReceiver(): DatagramSocket? {
        var openingSocket: DatagramSocket? = null
        return try {
            val socket = DatagramSocket(null)
            openingSocket = socket
            socket.reuseAddress = true
            socket.broadcast = true
            socket.soTimeout = RECEIVE_TIMEOUT_MS
            socket.bind(InetSocketAddress(CAR_DATA_PORT))
            receiveSocket = socket
            openFailureText = null
            notifySafely("포트 열림 기록", onListenStarted)
            if (!isReceiverOpen) {
                isReceiverOpen = true
                lastSocketErrorText = null
                BridgeLog.d("[차량] 차량 데이터 받기 시작 (UDP $CAR_DATA_PORT, 차량 Wi-Fi 에 연결돼 있어야 받음)")
            }
            publishUiStateIfDue(force = true)
            socket
        } catch (e: Exception) {
            // 바인드에 실패한 소켓도 닫는다 (3초마다 다시 시도하므로 안 닫으면 파일 핸들이 계속 샌다)
            try { openingSocket?.close() } catch (_: Exception) {}
            logSocketErrorOnce("UDP $CAR_DATA_PORT 열기 실패: ${e.javaClass.simpleName} ${e.message.orEmpty()}")
            if (openFailureText == null) {
                openFailureText = "UDP $CAR_DATA_PORT 열기 실패"
                publishUiStateIfDue(force = true)
            }
            null
        }
    }

    private fun closeReceiver(reason: String?) {
        closeSocketQuietly()
        isReceiverOpen = false
        latestCarPacket = null
        latestReceivedElapsedMs = 0L
        latestSenderIp = null
        CarLocationHub.clear()
        ackSender.close()
        packetDeduplicator.reset()
        isReceivingLogged = false
        isWaitingAfterLost = false
        lastLoggedSessionId = null
        speedValidLogState = DebouncedFlagLog(CAR_STATE_LOG_HOLD_MS)
        gpsValidLogState = DebouncedFlagLog(CAR_STATE_LOG_HOLD_MS)
        openFailureText = null
        hasLoggedUnknownPacket = false
        statsWindowStartElapsedMs = 0L
        packetCountInWindow = 0
        if (reason != null) BridgeLog.d("[차량] 차량 데이터 받기 멈춤 ($reason)")
        BridgeStateStore.updateCarData(CarDataUiState())
    }

    private fun closeSocketQuietly() {
        try { receiveSocket?.close() } catch (_: Exception) {}
        receiveSocket = null
    }

    private fun handleReceivedPacket(socket: DatagramSocket, receivedPacket: DatagramPacket) {
        val packetText = String(receivedPacket.data, receivedPacket.offset, receivedPacket.length, Charsets.UTF_8)
        val carPacket = CarDataPacket.parse(packetText)
        if (carPacket == null) {
            logUnknownPacketOnce(receivedPacket)
            return
        }
        if (!packetDeduplicator.accept(carPacket)) return
        // 받기가 정상으로 돌아왔으니 같은 오류가 다시 나면 또 기록되게 한다
        lastSocketErrorText = null

        val nowElapsedMs = SystemClock.elapsedRealtime()
        val senderIp = receivedPacket.address?.hostAddress
        val previousReceivedElapsedMs = latestReceivedElapsedMs
        latestCarPacket = carPacket
        latestReceivedElapsedMs = nowElapsedMs
        latestSenderIp = senderIp
        CarLocationHub.publish(carPacket, nowElapsedMs)
        packetCountInWindow++
        notifySafely("수신 기록", onPacketAccepted)

        logReceiveStateChanges(carPacket, senderIp, previousReceivedElapsedMs, nowElapsedMs)
        sendAckIfDue(socket, receivedPacket, carPacket.sequence, nowElapsedMs)
        logVerboseStatsIfDue(carPacket, nowElapsedMs)
    }

    /** 수신 시작·다시 들어옴·차 쪽 재시작·차속/GPS 상태 변화를 바뀔 때만 기록 */
    private fun logReceiveStateChanges(
        carPacket: CarDataPacket,
        senderIp: String?,
        previousReceivedElapsedMs: Long,
        nowElapsedMs: Long
    ) {
        if (!isReceivingLogged) {
            isReceivingLogged = true
            val receiveStartText = if (isWaitingAfterLost) {
                "다시 들어옴 (약 ${(nowElapsedMs - previousReceivedElapsedMs) / 1000}초 끊김)"
            } else {
                "수신 시작"
            }
            isWaitingAfterLost = false
            val restartedText = if (lastLoggedSessionId != null && lastLoggedSessionId != carPacket.sessionId) {
                " · 차량 쪽 서비스 다시 시작됨"
            } else {
                ""
            }
            BridgeLog.d(
                "[차량] $receiveStartText$restartedText · 보내는 곳 ${senderIp ?: "?"} · ${describeCarPacket(carPacket)}"
            )
            lastLoggedSessionId = carPacket.sessionId
            speedValidLogState.reset(carPacket.isVehicleSpeedValid)
            gpsValidLogState.reset(carPacket.isGpsValid)
            publishUiStateIfDue(force = true)
            return
        }
        if (carPacket.sessionId != lastLoggedSessionId) {
            lastLoggedSessionId = carPacket.sessionId
            BridgeLog.d("[차량] 차량 쪽 서비스가 다시 시작됨 (세션 ${carPacket.sessionId})")
        }
        // 차속·GPS 가 잠깐씩 들어왔다 나갔다 해도 줄이 늘지 않게 3초 유지될 때만 기록
        val changedSpeedValid = speedValidLogState.update(carPacket.isVehicleSpeedValid, nowElapsedMs)
        if (changedSpeedValid != null) {
            BridgeLog.d(
                if (changedSpeedValid) "[차량] 차속 다시 읽음 (${carPacket.vehicleSpeedSourceLabel})"
                else "[차량] 차속을 못 읽음 → 보정 속도는 Tmap 속도만 사용"
            )
        }
        val changedGpsValid = gpsValidLogState.update(carPacket.isGpsValid, nowElapsedMs)
        if (changedGpsValid != null) {
            BridgeLog.d(if (changedGpsValid) "[차량] 차량 GPS 다시 잡힘" else "[차량] 차량 GPS 없음")
        }
    }

    /** 끊김: CAR_DATA_LOST_MS 넘게 안 오면 한 줄 기록 */
    private fun checkReceiveTimeout() {
        if (!isReceivingLogged) return
        val nowElapsedMs = SystemClock.elapsedRealtime()
        if (nowElapsedMs - latestReceivedElapsedMs < CAR_DATA_LOST_MS) return
        isReceivingLogged = false
        isWaitingAfterLost = true
        BridgeLog.d("[차량] 수신 끊김 (${CAR_DATA_LOST_MS / 1000}초 넘게 안 옴) → 보정 속도는 Tmap 속도만 사용")
        publishUiStateIfDue(force = true)
    }

    /** 1초에 한 번 받은 순번을 돌려보내 차 화면에 "수신 확인"이 나오게 한다 */
    private fun sendAckIfDue(socket: DatagramSocket, receivedPacket: DatagramPacket, sequence: Long, nowElapsedMs: Long) {
        if (nowElapsedMs - lastAckElapsedMs < ACK_INTERVAL_MS) return
        lastAckElapsedMs = nowElapsedMs
        val senderAddress = receivedPacket.address ?: return
        // 실패는 CarAckSender 가 기록한다 (응답 실패는 차 화면 표시만 영향, 받기에는 영향 없음)
        ackSender.sendAck(
            sequence       = sequence,
            targetAddress  = senderAddress,
            targetPort     = receivedPacket.port,
            fallbackSocket = socket,
            nowElapsedMs   = nowElapsedMs
        )
    }

    /** 화면 갱신: 0.5초에 한 번 (패킷은 0.2초마다 와서 매번 그리면 화면이 바쁨) */
    private fun publishUiStateIfDue(force: Boolean) {
        val nowElapsedMs = SystemClock.elapsedRealtime()
        if (!force && nowElapsedMs - lastUiPublishElapsedMs < UI_PUBLISH_INTERVAL_MS) return
        lastUiPublishElapsedMs = nowElapsedMs
        val hasEverReceived = latestReceivedElapsedMs > 0L
        val lastReceivedAgoMs = if (hasEverReceived) nowElapsedMs - latestReceivedElapsedMs else -1L
        BridgeStateStore.updateCarData(
            CarDataUiState(
                isReceiverOn      = isReceiverOpen,
                isReceiving       = hasEverReceived && lastReceivedAgoMs <= CAR_DATA_FRESH_MS,
                hasEverReceived   = hasEverReceived,
                senderIp          = latestSenderIp,
                lastReceivedAgoMs = lastReceivedAgoMs,
                latestPacket      = latestCarPacket,
                openFailureText   = openFailureText
            )
        )
    }

    /** [상세] 10초마다 받은 개수와 마지막 값 */
    private fun logVerboseStatsIfDue(carPacket: CarDataPacket, nowElapsedMs: Long) {
        if (statsWindowStartElapsedMs == 0L) statsWindowStartElapsedMs = nowElapsedMs
        if (nowElapsedMs - statsWindowStartElapsedMs < VERBOSE_STATS_WINDOW_MS) return
        if (BridgeLog.isVerbose) {
            BridgeLog.v(
                "[상세][차량] 최근 ${(nowElapsedMs - statsWindowStartElapsedMs) / 1000}초: 패킷 ${packetCountInWindow}개 · " +
                    describeCarPacket(carPacket)
            )
        }
        statsWindowStartElapsedMs = nowElapsedMs
        packetCountInWindow = 0
    }

    /**
     * 7726 으로 왔는데 차량 패킷으로 읽지 못한 것: 받기를 켤 때마다 한 번만 기록.
     * (차 쪽 패키지 버전이 달라 형식이 바뀌었거나 패킷이 버퍼보다 커서 잘린 경우를 로그로 알 수 있게)
     */
    private fun logUnknownPacketOnce(receivedPacket: DatagramPacket) {
        if (hasLoggedUnknownPacket) return
        hasLoggedUnknownPacket = true
        val truncatedText = if (receivedPacket.length >= RECEIVE_BUFFER_BYTES) ", 버퍼보다 커서 잘림" else ""
        BridgeLog.d(
            "[차량] UDP $CAR_DATA_PORT 로 읽을 수 없는 패킷 받음 " +
                "(${receivedPacket.length}바이트$truncatedText, 보낸 곳 ${receivedPacket.address?.hostAddress ?: "?"}) " +
                "→ 헤드유닛 패키지 버전 확인"
        )
    }

    /** 기록 콜백이 실패해도 받기는 계속한다 (콜백마다 실패는 한 번만 기록. 0.2초마다 불려 줄이 늘지 않게) */
    private fun notifySafely(callbackName: String, callback: () -> Unit) {
        try {
            callback()
        } catch (e: Exception) {
            if (failedCallbackNames.add(callbackName)) {
                BridgeLog.d("[차량] $callbackName 실패: ${e.javaClass.simpleName} ${e.message.orEmpty()}")
            }
        }
    }

    private fun logSocketErrorOnce(errorText: String) {
        if (errorText == lastSocketErrorText) return
        lastSocketErrorText = errorText
        BridgeLog.d("[차량] $errorText")
    }

    /** 로그용: "차속 62km/h(계기판) · GPS 37.56662,126.97796 고도 38m 오차 4m" */
    private fun describeCarPacket(carPacket: CarDataPacket): String {
        val speedText = carPacket.vehicleSpeedKmh?.let {
            String.format(Locale.US, "차속 %.0fkm/h(%s)", it, carPacket.vehicleSpeedSourceLabel)
        } ?: "차속 없음"
        val gpsText = if (carPacket.isGpsValid && carPacket.latitude != null && carPacket.longitude != null) {
            String.format(
                Locale.US, "GPS %.5f,%.5f 고도 %s 오차 %s",
                carPacket.latitude, carPacket.longitude,
                carPacket.altitudeM?.let { String.format(Locale.US, "%.0fm", it) } ?: "?",
                carPacket.accuracyM?.let { String.format(Locale.US, "%.0fm", it) } ?: "?"
            )
        } else {
            "GPS 없음"
        }
        return "$speedText · $gpsText"
    }

    /**
     * 켜짐/꺼짐이 holdMs 동안 유지될 때만 "바뀜"으로 보는 로그용 상태.
     * update 가 바뀐 값을 돌려주면 그때 한 줄 남긴다 (안 바뀌었으면 null).
     */
    private class DebouncedFlagLog(private val holdMs: Long) {
        private var loggedValue: Boolean? = null
        private var candidateValue: Boolean? = null
        private var candidateSinceMs: Long = 0L

        fun reset(currentValue: Boolean) {
            loggedValue = currentValue
            candidateValue = null
        }

        fun update(currentValue: Boolean, nowMs: Long): Boolean? {
            if (currentValue == loggedValue) {
                candidateValue = null
                return null
            }
            if (currentValue != candidateValue) {
                candidateValue = currentValue
                candidateSinceMs = nowMs
                return null
            }
            if (nowMs - candidateSinceMs < holdMs) return null
            loggedValue = currentValue
            candidateValue = null
            return currentValue
        }
    }

    companion object {
        /** SafeDriveCarSender 가 보내는 포트 (docs/PROTOCOL.md) */
        const val CAR_DATA_PORT = 7726
        /** 이 시간 안에 받은 값만 거리 보정·화면 "수신 중"에 쓴다 (프로토콜: 1초 넘게 없으면 끊긴 것) */
        const val CAR_DATA_FRESH_MS = 1_000L
        /** 이만큼 안 오면 [차량] 수신 끊김을 기록 */
        private const val CAR_DATA_LOST_MS = 3_000L
        private const val CAR_STATE_LOG_HOLD_MS = 3_000L
        private const val RECEIVE_TIMEOUT_MS = 1_000
        /** 차량 패킷은 약 400바이트. 형식이 늘어나도 잘리지 않게 넉넉히 */
        private const val RECEIVE_BUFFER_BYTES = 4_096
        private const val SETTING_CHECK_INTERVAL_MS = 1_000L
        private const val SOCKET_RETRY_DELAY_MS = 3_000L
        private const val ACK_INTERVAL_MS = 1_000L
        private const val UI_PUBLISH_INTERVAL_MS = 500L
        private const val VERBOSE_STATS_WINDOW_MS = 10_000L
    }
}
