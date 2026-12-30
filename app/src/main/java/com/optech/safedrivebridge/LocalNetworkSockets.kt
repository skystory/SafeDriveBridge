package com.optech.safedrivebridge

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface

/** 송신에 사용할 네트워크 */
enum class BridgeNetworkMode(val label: String) {
    /** OPTECH IP 가 속한 네트워크를 자동 선택 (모르면 Wi-Fi·핫스팟 모두로 브로드캐스트) */
    AUTO("자동"),
    /** 폰이 접속한 Wi-Fi (클라이언트) */
    WIFI("Wi-Fi"),
    /** 폰이 켠 핫스팟 (테더링) */
    HOTSPOT("핫스팟");

    companion object {
        fun fromName(modeName: String?): BridgeNetworkMode =
            values().firstOrNull { it.name == modeName } ?: AUTO
    }
}

/**
 * 로컬 네트워크(Wi-Fi 클라이언트 / 핫스팟)마다 송신 소켓을 하나씩 둔다.
 *
 * 문제 상황: 폰이 안드로이드 오토 Wi-Fi 에 접속한 채 핫스팟을 켜고 OPTECH 를 핫스팟에 붙이면,
 * 송신 소켓이 Wi-Fi 네트워크(Network.bindSocket)에 묶여 핫스팟 대역으로 경로가 없어
 * "sendto failed: ENETUNREACH" 가 났다.
 *
 * 해결:
 *  - Wi-Fi 클라이언트용 소켓: 그 Wi-Fi Network 에 bindSocket
 *  - 핫스팟용 소켓: 핫스팟 인터페이스 주소에만 bind (Network 에 묶지 않아야 안드로이드가
 *    테더링 대역을 local_network 경로로 보냄)
 *  - OPTECH IP 를 알면 그 IP 와 같은 대역의 소켓으로만 보낸다.
 *  - OPTECH 비콘이 온 대역의 인터페이스는 네트워크 선택(Wi-Fi/핫스팟)과 관계없이 소켓을 연다.
 *    (인터페이스 분류가 기기마다 달라 '핫스팟' 모드에서 소켓이 하나도 안 열리는 경우 대비)
 *  - 인터페이스 목록이 바뀔 때마다 전체 목록(제외 이유 포함)을 로그로 남긴다.
 */
class LocalNetworkSockets(context: Context) {

    enum class LinkKind(val label: String) { WIFI_CLIENT("Wi-Fi"), HOTSPOT("핫스팟") }

    data class LocalLink(
        val kind: LinkKind,
        val interfaceName: String,
        val localAddress: Inet4Address,
        val prefixLength: Int,
        val broadcastAddress: InetAddress?,
        val wifiNetwork: Network?
    ) {
        val localIp: String get() = localAddress.hostAddress.orEmpty()

        /**
         * 폰이 켠 핫스팟인지. 삼성 등 일부 폰은 핫스팟(swlan0)도 Wi-Fi 네트워크로 알려 kind 가 WIFI_CLIENT 로 나온다.
         * (2026-12-29 로그: "swlan0[Wi-Fi 10.157.75.4/24]") 그래서 인터페이스 이름으로 한 번 더 본다.
         * 소켓을 묶는 방식(kind)은 그대로 두고, 화면·로그 표시와 "핫스팟" 네트워크 선택에만 쓴다.
         */
        val isHotspot: Boolean get() = kind == LinkKind.HOTSPOT || isHotspotInterfaceName(interfaceName)

        /** 화면·로그에 보이는 네트워크 이름 */
        val typeLabel: String get() = networkTypeLabel(localIp, isHotspot)

        val displayLabel: String get() = "$typeLabel($interfaceName $localIp)"
    }

    data class SendResult(
        val anySucceeded: Boolean,
        val lastError: Exception?,
        val usedLinkLabels: List<String>
    )

    private class OpenSocket(val link: LocalLink, val socket: DatagramSocket)

    /** 열린 송신 소켓이 하나도 없음 (서비스가 이 경우를 [네트워크] 경고와 같은 사건으로 보고 따로 기록하지 않는다) */
    class NoUsableNetworkException : IllegalStateException("사용할 로컬 네트워크 없음")

    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    /** 로컬 IP → 소켓 */
    private val openSockets = LinkedHashMap<String, OpenSocket>()

    /** 마지막으로 로그에 남긴 인터페이스 목록 (바뀔 때만 다시 기록) */
    private var lastLoggedInterfaceSummary = ""
    /** "쓸 네트워크 없음" 경고를 이미 남겼는지 (상태가 바뀔 때만 기록) */
    private var isNoLinkWarningLogged = false
    /** 소켓 열기 실패를 마지막으로 기록한 내용 (로컬 IP → 오류). 같은 실패가 5초마다 반복 기록되지 않게 */
    private val lastOpenFailureByIp = HashMap<String, String>()

    /** 서비스가 끝나 더는 소켓을 열지 않음 (늦게 도는 작업이 소켓을 다시 열어 남기지 않게) */
    @Volatile private var isShutDown = false

    /** 송신 대상 IP 문자열과 변환 결과 (패킷마다 다시 변환하지 않게) */
    private var cachedTargetIpText: String? = null
    private var cachedTargetAddress: Inet4Address? = null

    /**
     * @param optechIp 비콘으로 찾은(또는 수동 입력한) OPTECH IP. 이 IP 와 같은 대역의 인터페이스는
     *                 네트워크 선택과 관계없이 사용한다.
     */
    @Synchronized
    fun refresh(networkMode: BridgeNetworkMode, optechIp: String? = null) {
        if (isShutDown) return
        // 인터페이스 목록 로그는 로그 기록이 켜져 있을 때만 만든다 (인터페이스 조회·문자열 정렬 비용)
        if (BridgeLog.isLogEnabled) logInterfaceSummaryIfChanged()
        val optechAddress = optechIp?.let { parseIpv4(it) }
        val wantedLinks = findLocalLinks()
            .filter { link ->
                val isModeMatched = when (networkMode) {
                    BridgeNetworkMode.AUTO    -> true
                    // Wi-Fi 모드는 예전처럼 안드로이드 분류(kind)를 따른다 (예전에 보내던 링크가 빠지지 않게).
                    // 핫스팟 모드는 이름으로 찾은 핫스팟(swlan0 등)도 포함한다.
                    BridgeNetworkMode.WIFI    -> link.kind == LinkKind.WIFI_CLIENT
                    BridgeNetworkMode.HOTSPOT -> link.isHotspot
                }
                val isOptechSubnet = optechAddress != null &&
                    isSameSubnet(link.localAddress.address, optechAddress.address, link.prefixLength)
                isModeMatched || isOptechSubnet
            }
            .associateBy { it.localIp }

        if (wantedLinks.isEmpty()) {
            if (!isNoLinkWarningLogged) {
                isNoLinkWarningLogged = true
                BridgeLog.d("[네트워크] 경고: '${networkMode.label}' 모드로 쓸 네트워크가 없어 송신할 수 없습니다 " +
                    "(OPTECH IP=${optechIp ?: "모름"}) — 위 인터페이스 목록 참고")
            }
        } else if (isNoLinkWarningLogged) {
            isNoLinkWarningLogged = false
            BridgeLog.d("[네트워크] 쓸 네트워크 다시 찾음: ${wantedLinks.values.joinToString { it.displayLabel }}")
        }

        // 사라졌거나 종류·Wi-Fi Network 가 바뀐 링크의 소켓은 닫는다
        val staleIps = openSockets.filter { (localIp, openSocket) ->
            val wantedLink = wantedLinks[localIp]
            wantedLink == null ||
                wantedLink.kind != openSocket.link.kind ||
                wantedLink.wifiNetwork != openSocket.link.wifiNetwork
        }.keys.toList()
        for (staleIp in staleIps) {
            closeSocket(staleIp)
        }

        for ((localIp, link) in wantedLinks) {
            if (openSockets.containsKey(localIp)) continue
            val linkSocket = openLinkSocket(link) ?: continue
            openSockets[localIp] = OpenSocket(link, linkSocket)
            lastOpenFailureByIp.remove(localIp)
            BridgeLog.d("[네트워크] 송신 소켓 열림: ${link.displayLabel}/${link.prefixLength}")
        }
    }

    /**
     * @param targetIp OPTECH IP (수동 IP 또는 비콘으로 찾은 IP). null 이면 각 네트워크 브로드캐스트.
     */
    @Synchronized
    fun send(payloadBytes: ByteArray, targetIp: String?, targetPort: Int): SendResult {
        if (isShutDown || openSockets.isEmpty()) {
            return SendResult(false, NoUsableNetworkException(), emptyList())
        }

        val sendPlan: List<Pair<OpenSocket, InetAddress>> = if (targetIp != null) {
            val targetAddress = resolveTargetAddress(targetIp)
                ?: return SendResult(false, IllegalArgumentException("잘못된 IP: $targetIp"), emptyList())
            val sameSubnetSockets = openSockets.values.filter { openSocket ->
                isSameSubnet(
                    openSocket.link.localAddress.address,
                    targetAddress.address,
                    openSocket.link.prefixLength
                )
            }
            // 같은 대역이 없으면(수동 IP 가 다른 대역 등) 열린 모든 소켓으로 시도
            sameSubnetSockets.ifEmpty { openSockets.values.toList() }.map { it to targetAddress }
        } else {
            openSockets.values.mapNotNull { openSocket ->
                openSocket.link.broadcastAddress?.let { openSocket to it }
            }
        }

        var anySucceeded = false
        var lastError: Exception? = null
        val usedLinkLabels = mutableListOf<String>()
        for ((openSocket, destinationAddress) in sendPlan) {
            try {
                openSocket.socket.send(
                    DatagramPacket(payloadBytes, payloadBytes.size, destinationAddress, targetPort)
                )
                anySucceeded = true
                usedLinkLabels.add(openSocket.link.displayLabel)
            } catch (e: Exception) {
                lastError = e
            }
        }
        return SendResult(anySucceeded, lastError, usedLinkLabels)
    }

    @Synchronized
    fun closeAll() {
        for (localIp in openSockets.keys.toList()) {
            closeSocket(localIp)
        }
        isNoLinkWarningLogged = false
    }

    /** 서비스 종료: 소켓을 모두 닫고, 이후 refresh·send 를 무시한다 */
    @Synchronized
    fun shutdown() {
        isShutDown = true
        closeAll()
    }

    /** 송신 대상 IP → 주소. 숫자 IPv4 만 받는다 (DNS 조회를 하지 않게). 같은 IP 면 이전 변환 결과를 쓴다 */
    private fun resolveTargetAddress(targetIp: String): Inet4Address? {
        if (targetIp != cachedTargetIpText) {
            cachedTargetIpText = targetIp
            cachedTargetAddress = parseIpv4(targetIp)
        }
        return cachedTargetAddress
    }

    private fun closeSocket(localIp: String) {
        val openSocket = openSockets.remove(localIp) ?: return
        try { openSocket.socket.close() } catch (_: Exception) {}
        BridgeLog.d("[네트워크] 송신 소켓 닫힘: ${openSocket.link.displayLabel}")
    }

    private fun openLinkSocket(link: LocalLink): DatagramSocket? {
        return try {
            DatagramSocket(null).apply {
                reuseAddress = true
                if (link.kind == LinkKind.WIFI_CLIENT && link.wifiNetwork != null) {
                    link.wifiNetwork.bindSocket(this)
                }
                bind(InetSocketAddress(link.localAddress, 0))
                broadcast = true
            }
        } catch (e: Exception) {
            // 같은 링크가 같은 이유로 계속 실패하면 처음 한 번만 남긴다
            val failureText = e.message ?: e.javaClass.simpleName
            if (lastOpenFailureByIp[link.localIp] != failureText) {
                lastOpenFailureByIp[link.localIp] = failureText
                BridgeLog.d("[네트워크] 소켓 열기 실패 ${link.displayLabel}: $failureText")
            }
            null
        }
    }

    /** Wi-Fi 클라이언트 인터페이스와 그 외(핫스팟·USB 테더링 등) 로컬 IPv4 인터페이스 목록 */
    private fun findLocalLinks(): List<LocalLink> {
        val wifiNetworkByInterface = findWifiClientNetworks()
        val localLinks = mutableListOf<LocalLink>()
        try {
            val networkInterfaces = NetworkInterface.getNetworkInterfaces()
            while (networkInterfaces.hasMoreElements()) {
                val networkInterface = networkInterfaces.nextElement()
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                val interfaceName = networkInterface.name
                val lowerName = interfaceName.lowercase()
                if (EXCLUDED_INTERFACE_KEYWORDS.any { lowerName.contains(it) }) continue

                for (interfaceAddress in networkInterface.interfaceAddresses) {
                    val ipv4Address = interfaceAddress.address as? Inet4Address ?: continue
                    val wifiNetwork = wifiNetworkByInterface[interfaceName]
                    localLinks.add(
                        LocalLink(
                            kind = if (wifiNetwork != null) LinkKind.WIFI_CLIENT else LinkKind.HOTSPOT,
                            interfaceName = interfaceName,
                            localAddress = ipv4Address,
                            prefixLength = interfaceAddress.networkPrefixLength.toInt(),
                            broadcastAddress = interfaceAddress.broadcast,
                            wifiNetwork = wifiNetwork
                        )
                    )
                }
            }
        } catch (e: Exception) {
            BridgeLog.d("[네트워크] 인터페이스 조회 실패: ${e.message}")
        }
        return localLinks
    }

    /**
     * 진단용: 폰의 모든 네트워크 인터페이스와 분류(Wi-Fi/핫스팟/제외 이유)를 바뀔 때만 기록한다.
     * 예) "wlan0[Wi-Fi 10.10.10.11/24], swlan0[핫스팟 192.168.43.1/24], rmnet0[제외:모바일]"
     */
    private fun logInterfaceSummaryIfChanged() {
        val wifiNetworkByInterface = findWifiClientNetworks()
        val interfaceDescriptions = mutableListOf<String>()
        try {
            val networkInterfaces = NetworkInterface.getNetworkInterfaces()
            while (networkInterfaces.hasMoreElements()) {
                val networkInterface = networkInterfaces.nextElement()
                if (networkInterface.isLoopback) continue
                val interfaceName = networkInterface.name
                val ipv4Descriptions = networkInterface.interfaceAddresses
                    .filter { it.address is Inet4Address }
                    .map { "${it.address.hostAddress}/${it.networkPrefixLength}" }
                val excludedKeyword = EXCLUDED_INTERFACE_KEYWORDS.firstOrNull { interfaceName.lowercase().contains(it) }
                // 송신에 쓰지 않는 인터페이스(모바일 데이터 등)는 IP 를 빼고 이름만 남긴다
                // (주행 중 모바일 IP 가 바뀔 때마다 목록 전체가 다시 기록되지 않게)
                if (excludedKeyword != null) {
                    if (networkInterface.isUp && ipv4Descriptions.isNotEmpty()) {
                        interfaceDescriptions.add("$interfaceName[제외:$excludedKeyword]")
                    }
                    continue
                }
                val classification = when {
                    !networkInterface.isUp      -> "꺼짐"
                    ipv4Descriptions.isEmpty()  -> "IPv4없음"
                    else -> networkTypeLabel(
                        localIp   = ipv4Descriptions.first().substringBefore('/'),
                        isHotspot = isHotspotInterfaceName(interfaceName) || !wifiNetworkByInterface.containsKey(interfaceName)
                    )
                }
                // IPv4 도 없고 꺼진 인터페이스는 너무 많아 생략
                if (classification == "꺼짐" && ipv4Descriptions.isEmpty()) continue
                interfaceDescriptions.add("$interfaceName[$classification ${ipv4Descriptions.joinToString(" ")}]".replace(" ]", "]"))
            }
        } catch (e: Exception) {
            interfaceDescriptions.add("조회 실패: ${e.message}")
        }
        val interfaceSummary = interfaceDescriptions.sorted().joinToString(", ").ifEmpty { "없음" }
        if (interfaceSummary != lastLoggedInterfaceSummary) {
            lastLoggedInterfaceSummary = interfaceSummary
            BridgeLog.d("[네트워크] 인터페이스: $interfaceSummary")
        }
    }

    /** 숫자 IPv4 만 변환한다 (숫자가 아니면 DNS 조회를 하지 않고 null) */
    private fun parseIpv4(ipText: String): Inet4Address? {
        if (!isValidIpv4Text(ipText)) return null
        return try { InetAddress.getByName(ipText) as? Inet4Address } catch (_: Exception) { null }
    }

    /** 폰이 "접속한" Wi-Fi 네트워크 (인터페이스 이름 → Network). 핫스팟은 여기 나오지 않는다. */
    @Suppress("DEPRECATION")
    private fun findWifiClientNetworks(): Map<String, Network> {
        val wifiNetworkByInterface = HashMap<String, Network>()
        val manager = connectivityManager ?: return wifiNetworkByInterface
        try {
            for (network in manager.allNetworks) {
                val capabilities = manager.getNetworkCapabilities(network) ?: continue
                if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                val interfaceName = manager.getLinkProperties(network)?.interfaceName ?: continue
                wifiNetworkByInterface[interfaceName] = network
            }
        } catch (_: Exception) {
        }
        return wifiNetworkByInterface
    }

    companion object {
        /** 핫스팟(테더링 AP) 인터페이스 이름: 삼성 swlan0, 일반 ap0 / softap0 */
        private val HOTSPOT_INTERFACE_NAME_PATTERN = Regex("^(swlan|softap|ap)\\d+$")

        fun isHotspotInterfaceName(interfaceName: String): Boolean =
            HOTSPOT_INTERFACE_NAME_PATTERN.matches(interfaceName.lowercase())

        /** Wi-Fi Direct 는 안드로이드가 항상 이 대역을 쓴다 (그룹을 만든 기기가 192.168.49.1) */
        private const val WIFI_DIRECT_IP_PREFIX = "192.168.49."
        private const val WIFI_DIRECT_LABEL = "Direct"

        /** Wi-Fi Direct 로 연결된 주소인지 (폰이 접속한 쪽이든 만든 쪽이든) */
        fun isWifiDirectIp(ipText: String): Boolean = ipText.startsWith(WIFI_DIRECT_IP_PREFIX)

        /** 화면·로그에 보이는 네트워크 이름: Direct > 핫스팟 > Wi-Fi */
        fun networkTypeLabel(localIp: String, isHotspot: Boolean): String = when {
            isWifiDirectIp(localIp) -> WIFI_DIRECT_LABEL
            isHotspot               -> LinkKind.HOTSPOT.label
            else                    -> LinkKind.WIFI_CLIENT.label
        }

        /** 송신에 쓰지 않는 인터페이스 (모바일 데이터·VPN·블루투스 테더링 bt-pan 등. OPTECH 는 Wi-Fi 로만 붙는다) */
        private val EXCLUDED_INTERFACE_KEYWORDS = listOf("rmnet", "ccmni", "wwan", "tun", "ppp", "clat", "dummy", "bt-pan")

        /** "192.168.0.10" 처럼 숫자 4칸(각 0~255)인 IPv4 인지 (설정 저장 때도 쓴다) */
        fun isValidIpv4Text(ipText: String): Boolean {
            val ipParts = ipText.trim().split('.')
            if (ipParts.size != 4) return false
            return ipParts.all { ipPart ->
                ipPart.isNotEmpty() && ipPart.length <= 3 && ipPart.all(Char::isDigit) && ipPart.toInt() in 0..255
            }
        }

        /** IPv4 두 주소가 prefixLength 기준 같은 대역인지 */
        fun isSameSubnet(firstAddress: ByteArray, secondAddress: ByteArray, prefixLength: Int): Boolean {
            if (firstAddress.size != 4 || secondAddress.size != 4) return false
            if (prefixLength !in 1..32) return false
            val firstValue = toUnsignedInt(firstAddress)
            val secondValue = toUnsignedInt(secondAddress)
            val subnetMask = if (prefixLength == 32) -1L and 0xFFFFFFFFL
            else ((0xFFFFFFFFL shl (32 - prefixLength)) and 0xFFFFFFFFL)
            return (firstValue and subnetMask) == (secondValue and subnetMask)
        }

        private fun toUnsignedInt(addressBytes: ByteArray): Long =
            addressBytes.fold(0L) { accumulated, addressByte -> (accumulated shl 8) or (addressByte.toLong() and 0xFF) }
    }
}
