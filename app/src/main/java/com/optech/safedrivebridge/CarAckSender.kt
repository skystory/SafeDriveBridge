package com.optech.safedrivebridge

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress

/**
 * 헤드유닛(SafeDriveCarSender)에 수신 확인 "SAFEDRIVE_ACK <seq>" 을 차량 Wi-Fi 로 보낸다.
 *
 * 차량 Wi-Fi 는 인터넷이 없어 안드로이드가 기본 네트워크를 모바일 데이터로 두는 경우가 많다.
 * 그때 어느 네트워크에도 묶지 않은 소켓으로 보내면 응답이 모바일 데이터 쪽으로 나가 헤드유닛에 닿지 않는다.
 * 그래서 보낸 곳(헤드유닛) IP 가 속한 Wi-Fi 네트워크를 찾아 그 네트워크에 묶은 소켓으로 보낸다.
 * 그런 Wi-Fi 가 없으면(찾기 실패) 받기 소켓으로 보낸다(예전 방식).
 *
 * 로그: 경로가 바뀔 때 한 줄, 실패가 시작될 때 한 줄(오류가 바뀌면 다시 한 줄), 다시 보내지면 한 줄.
 * 받기 루프(한 스레드)에서만 부른다.
 */
class CarAckSender(private val connectivityManager: ConnectivityManager?) {

    private var carWifiSocket: DatagramSocket? = null
    private var carWifiNetwork: Network? = null
    /** 지금 쓰는 경로 이름 (예: "차량 Wi-Fi(wlan0 192.168.0.164)", "기본 경로") */
    private var routeLabel: String = ""
    private var lastLoggedRouteLabel: String? = null
    private var routeTargetIp: String? = null
    /** 이 시각이 지나면 차량 Wi-Fi 를 다시 찾는다 */
    private var nextRouteLookupElapsedMs: Long = 0L

    /** 보내기 실패 후 다음 경로 찾기 때 소켓을 새로 열어야 하는지 */
    private var isSocketRefreshNeeded = false

    /** 이어지는 실패 횟수 (성공하면 0) */
    private var consecutiveFailureCount: Int = 0
    private var lastLoggedFailureText: String? = null

    /**
     * @param fallbackSocket 차량 Wi-Fi 를 못 찾았을 때 쓸 소켓 (받기 소켓)
     */
    fun sendAck(
        sequence: Long,
        targetAddress: InetAddress,
        targetPort: Int,
        fallbackSocket: DatagramSocket,
        nowElapsedMs: Long
    ) {
        val targetIp = targetAddress.hostAddress.orEmpty()
        prepareRoute(targetAddress, targetIp, nowElapsedMs)
        val ackBytes = "${CarDataPacket.ACK_PREFIX} $sequence".toByteArray(Charsets.US_ASCII)
        val sendSocket = carWifiSocket ?: fallbackSocket
        try {
            sendSocket.send(DatagramPacket(ackBytes, ackBytes.size, targetAddress, targetPort))
            if (consecutiveFailureCount > 0) {
                BridgeLog.d("[차량] 수신 확인(ACK) 다시 보내짐 (${consecutiveFailureCount}번 실패 후 · 경로 $routeLabel)")
            }
            consecutiveFailureCount = 0
            lastLoggedFailureText = null
        } catch (e: Exception) {
            consecutiveFailureCount++
            val failureText = "${e.javaClass.simpleName} ${e.message.orEmpty()}".trim()
            if (failureText != lastLoggedFailureText) {
                lastLoggedFailureText = failureText
                BridgeLog.d(
                    "[차량] 수신 확인(ACK) 보내기 실패: $failureText (대상 $targetIp:$targetPort · 경로 $routeLabel) " +
                        "→ 헤드유닛 화면에 '수신 확인'이 안 나올 수 있음 (차량 데이터 받기는 계속)"
                )
            }
            // 네트워크가 바뀌었을 수 있어 FAILURE_RECHECK_MS 뒤 차량 Wi-Fi 를 다시 찾고 소켓도 새로 연다
            // (실패할 때마다 바로 찾고 소켓을 열고 닫지 않게)
            nextRouteLookupElapsedMs = minOf(nextRouteLookupElapsedMs, nowElapsedMs + FAILURE_RECHECK_MS)
            isSocketRefreshNeeded = true
        }
    }

    /** 받기를 끄거나 서비스가 끝날 때 */
    fun close() {
        closeCarWifiSocket()
        routeTargetIp = null
        nextRouteLookupElapsedMs = 0L
        isSocketRefreshNeeded = false
        routeLabel = ""
        lastLoggedRouteLabel = null
        consecutiveFailureCount = 0
        lastLoggedFailureText = null
    }

    /** 대상이 바뀌었거나 다시 찾을 때가 됐으면 차량 Wi-Fi 를 찾아 소켓을 맞춘다 */
    private fun prepareRoute(targetAddress: InetAddress, targetIp: String, nowElapsedMs: Long) {
        val isRouteFresh = targetIp == routeTargetIp && nowElapsedMs < nextRouteLookupElapsedMs
        if (isRouteFresh) return
        routeTargetIp = targetIp
        nextRouteLookupElapsedMs = nowElapsedMs + ROUTE_RECHECK_MS
        // 보내기에 실패했었으면 같은 네트워크여도 소켓을 새로 연다
        if (isSocketRefreshNeeded) {
            isSocketRefreshNeeded = false
            closeCarWifiSocket()
        }

        val matchedWifi = (targetAddress as? Inet4Address)?.let { findWifiNetworkContaining(it) }
        if (matchedWifi == null) {
            closeCarWifiSocket()
            routeLabel = "기본 경로 (차량 Wi-Fi 를 찾지 못함)"
        } else if (matchedWifi.network != carWifiNetwork || carWifiSocket == null) {
            closeCarWifiSocket()
            routeLabel = try {
                val boundSocket = DatagramSocket()
                try {
                    matchedWifi.network.bindSocket(boundSocket)
                } catch (e: Exception) {
                    boundSocket.close()
                    throw e
                }
                carWifiSocket = boundSocket
                carWifiNetwork = matchedWifi.network
                "차량 Wi-Fi(${matchedWifi.interfaceLabel})"
            } catch (e: Exception) {
                "기본 경로 (차량 Wi-Fi 소켓 열기 실패: ${e.javaClass.simpleName})"
            }
        }
        if (routeLabel != lastLoggedRouteLabel) {
            lastLoggedRouteLabel = routeLabel
            BridgeLog.d("[차량] 수신 확인(ACK) 경로: $routeLabel → $targetIp")
        }
    }

    private fun closeCarWifiSocket() {
        try { carWifiSocket?.close() } catch (_: Exception) {}
        carWifiSocket = null
        carWifiNetwork = null
    }

    private class MatchedWifiNetwork(val network: Network, val interfaceLabel: String)

    /** 대상 IP 와 같은 대역의 주소를 가진 Wi-Fi 네트워크 (폰이 접속한 차량 Wi-Fi) */
    @Suppress("DEPRECATION")
    private fun findWifiNetworkContaining(targetAddress: Inet4Address): MatchedWifiNetwork? {
        val manager = connectivityManager ?: return null
        return try {
            for (network in manager.allNetworks) {
                val capabilities = manager.getNetworkCapabilities(network) ?: continue
                if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                val linkProperties = manager.getLinkProperties(network) ?: continue
                for (linkAddress in linkProperties.linkAddresses) {
                    val localAddress = linkAddress.address as? Inet4Address ?: continue
                    if (LocalNetworkSockets.isSameSubnet(localAddress.address, targetAddress.address, linkAddress.prefixLength)) {
                        return MatchedWifiNetwork(network, "${linkProperties.interfaceName} ${localAddress.hostAddress}")
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        /** 차량 Wi-Fi 를 다시 찾는 간격 (연결이 바뀌어도 이 안에 따라감) */
        private const val ROUTE_RECHECK_MS = 10_000L
        /** 보내기에 실패하면 이만큼 뒤에 다시 찾는다 */
        private const val FAILURE_RECHECK_MS = 5_000L
    }
}
