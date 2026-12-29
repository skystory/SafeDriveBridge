package com.optech.safedrivebridge

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * 헤드유닛 NEMESIS 패키지 SafeDriveCarSender 가 0.2초마다 UDP 7726 으로 보내는 차량 정보 한 건.
 * 형식: SafeDriveCarSender/docs/PROTOCOL.md (type "safedrive-car", version 1)
 */
data class CarDataPacket(
    /** 차 쪽 서비스가 새로 시작될 때마다 바뀌는 값 */
    val sessionId: String,
    /** 1부터 늘어나는 순번 (세션이 바뀌면 다시 1부터) */
    val sequence: Long,
    /** 차가 보낸 시각 (차의 시계, epoch ms) */
    val sentAtMs: Long,
    /** 차가 위치를 받은 지 3초 이내인지. false 면 위치 항목은 모두 null */
    val isGpsValid: Boolean,
    val latitude: Double?,
    val longitude: Double?,
    val altitudeM: Double?,
    val accuracyM: Double?,
    val bearingDeg: Double?,
    val gpsSpeedKmh: Double?,
    /** 위치를 받은 뒤 지난 시간 (ms) */
    val gpsAgeMs: Long?,
    /** 차속을 읽었는지. false 면 vehicleSpeedKmh 는 null */
    val isVehicleSpeedValid: Boolean,
    /** 차속 km/h (hscan = 계기판 표시 속도, bcm = 차체 제어기 값) */
    val vehicleSpeedKmh: Double?,
    val vehicleSpeedSource: String?
) {
    /** 화면·로그용 차속 출처 이름 */
    val vehicleSpeedSourceLabel: String
        get() = when (vehicleSpeedSource) {
            SPEED_SOURCE_HSCAN -> "계기판"
            SPEED_SOURCE_BCM   -> "BCM"
            null               -> "없음"
            else               -> vehicleSpeedSource
        }

    companion object {
        const val PACKET_TYPE = "safedrive-car"
        const val PROTOCOL_VERSION = 1
        /** 받았다고 차 화면에 알리는 응답: "SAFEDRIVE_ACK <seq>" */
        const val ACK_PREFIX = "SAFEDRIVE_ACK"
        private const val SPEED_SOURCE_HSCAN = "hscan"
        private const val SPEED_SOURCE_BCM = "bcm"
        /** 이 범위를 벗어난 차속·GPS 속도는 잘못 읽은 값으로 보고 버린다 (km/h) */
        private const val MAX_PLAUSIBLE_SPEED_KMH = 300.0

        /** JSON 한 건 → 패킷. 종류·버전이 다르거나 필수 항목이 없으면 null */
        fun parse(packetText: String): CarDataPacket? {
            val packetJson = try {
                JsonParser.parseString(packetText).takeIf { it.isJsonObject }?.asJsonObject
            } catch (_: Exception) {
                null
            } ?: return null
            if (packetJson.readString("type") != PACKET_TYPE) return null
            if (packetJson.readLong("version") != PROTOCOL_VERSION.toLong()) return null
            val sessionId = packetJson.readString("session") ?: return null
            val sequence = packetJson.readLong("seq") ?: return null

            val isGpsValid = packetJson.readBoolean("gpsValid") == true
            // 차속은 말이 되는 범위만 쓴다 (음수·터무니없는 값이면 차속 없음으로 봄 → 거리 보정이 거꾸로 되지 않게)
            val vehicleSpeedKmh = if (packetJson.readBoolean("speedValid") == true) {
                packetJson.readDouble("speedKmh")?.takeIf { it in 0.0..MAX_PLAUSIBLE_SPEED_KMH }
            } else {
                null
            }
            val isVehicleSpeedValid = vehicleSpeedKmh != null
            return CarDataPacket(
                sessionId           = sessionId,
                sequence            = sequence,
                sentAtMs            = packetJson.readLong("sentAtMs") ?: 0L,
                isGpsValid          = isGpsValid,
                latitude            = if (isGpsValid) packetJson.readDouble("latitude") else null,
                longitude           = if (isGpsValid) packetJson.readDouble("longitude") else null,
                altitudeM           = if (isGpsValid) packetJson.readDouble("altitudeM") else null,
                accuracyM           = if (isGpsValid) packetJson.readDouble("accuracyM") else null,
                bearingDeg          = if (isGpsValid) packetJson.readDouble("bearingDeg") else null,
                gpsSpeedKmh         = if (isGpsValid) {
                    packetJson.readDouble("gpsSpeedKmh")?.takeIf { it in 0.0..MAX_PLAUSIBLE_SPEED_KMH }
                } else {
                    null
                },
                gpsAgeMs            = if (isGpsValid) packetJson.readLong("gpsAgeMs") else null,
                isVehicleSpeedValid = isVehicleSpeedValid,
                vehicleSpeedKmh     = vehicleSpeedKmh,
                vehicleSpeedSource  = if (isVehicleSpeedValid) packetJson.readString("speedSource") else null
            )
        }

        private fun JsonObject.readValue(fieldName: String): JsonElement? =
            get(fieldName)?.takeUnless { it.isJsonNull }

        private fun JsonObject.readString(fieldName: String): String? =
            try { readValue(fieldName)?.asString } catch (_: Exception) { null }

        private fun JsonObject.readLong(fieldName: String): Long? =
            try { readValue(fieldName)?.asLong } catch (_: Exception) { null }

        private fun JsonObject.readDouble(fieldName: String): Double? =
            try { readValue(fieldName)?.asDouble?.takeIf { it.isFinite() } } catch (_: Exception) { null }

        private fun JsonObject.readBoolean(fieldName: String): Boolean? =
            try { readValue(fieldName)?.asBoolean } catch (_: Exception) { null }
    }
}

/**
 * 같은 패킷이 직접 전송과 브로드캐스트로 두 번 올 수 있어 (세션, 순번)으로 거른다.
 *  - 세션이 바뀌면(차 쪽 서비스 재시작) 순번을 처음부터 받는다.
 *  - 바로 전 세션의 패킷이 늦게 오거나 예전 서비스가 잠깐 더 보내도 버린다 (두 세션 값이 번갈아 쓰이지 않게).
 *  - 같은 세션인데 순번이 크게 줄면 차 쪽이 순번을 다시 센 것으로 보고 받는다 (계속 버려지지 않게).
 */
class CarPacketDeduplicator {
    private var currentSessionId: String? = null
    private var previousSessionId: String? = null
    private var lastSequence: Long = 0L

    /** @return 처음 보는 패킷이면 true (이미 받았거나 지난 세션 패킷이면 false) */
    fun accept(carDataPacket: CarDataPacket): Boolean {
        val packetSessionId = carDataPacket.sessionId
        if (packetSessionId == currentSessionId) {
            val isNewerPacket = carDataPacket.sequence > lastSequence
            val isSequenceRestarted = lastSequence - carDataPacket.sequence > SEQUENCE_RESTART_GAP
            if (!isNewerPacket && !isSequenceRestarted) return false
            lastSequence = carDataPacket.sequence
            return true
        }
        if (packetSessionId == previousSessionId) return false
        previousSessionId = currentSessionId
        currentSessionId = packetSessionId
        lastSequence = carDataPacket.sequence
        return true
    }

    fun reset() {
        currentSessionId = null
        previousSessionId = null
        lastSequence = 0L
    }

    companion object {
        /** 같은 세션에서 순번이 이만큼 넘게 줄면 다시 센 것으로 본다 (0.2초 간격이라 약 10초 분량) */
        const val SEQUENCE_RESTART_GAP = 50L
    }
}
