package com.optech.safedrivebridge

import com.google.gson.JsonObject

/**
 * OPTECH-KR/openpilot (road_speed_limiter.py) UDP 7706 수신부가 실제로 읽는
 * 당근(Carrot) 프로토콜 필드만 담은 상태 및 직렬화 모델.
 */
data class OptechNaviState(
    val roadLimitSpeed: Int = -1,
    val sdiType: Int = -1,
    val sdiDist: Int = -1,
    val sdiSpeedLimit: Int = -1,
    val sdiPlusType: Int = -1,
    val sdiPlusDist: Int = -1,
    val sdiPlusSpeedLimit: Int = -1,
    val sdiBlockType: Int = -1,
    val sdiBlockSpeed: Int = -1,
    val sdiBlockDist: Int = -1,
    val tbtTurnType: Int = -1,
    val tbtDist: Int = -1,
    val roadName: String = "",
    val updatedAtMs: Long = 0L,
    // 아래는 화면 표시용 (OPTECH 로 보내지 않음)
    /** 터널·지하차도 (EDC isShadeArea / gpsState 3,4) */
    val isTunnel: Boolean = false,
    /** GPS 신호 없음 (EDC noLocationSignal / gpsState 0) */
    val isGpsLost: Boolean = false,
    /** 맵매칭 실패 (EDC currentMapMatchStatus == 0, 수신한 GPS 를 믿을 수 없음) */
    val isMapMatchFailed: Boolean = false,
    /** Tmap 이 계산한 차 속도 km/h (모르면 -1). 로그 판단용 (OPTECH 로 보내지 않음) */
    val tmapSpeedKph: Int = -1,
    /** 카메라 거리 보정에 쓴 속도 km/h (없으면 null)와 그 출처 — 화면 표시용 (OPTECH 로 보내지 않음) */
    val correctionSpeedKph: Double? = null,
    val correctionSpeedSourceLabel: String = ""
) {
    fun toCarrotJson(packetIndex: Int): JsonObject {
        return JsonObject().apply {
            addProperty("carrotIndex", packetIndex)
            addProperty("nRoadLimitSpeed", roadLimitSpeed)
            addProperty("nSdiType", sdiType)
            addProperty("nSdiDist", sdiDist)
            addProperty("nSdiSpeedLimit", sdiSpeedLimit)
            addProperty("nSdiPlusType", sdiPlusType)
            addProperty("nSdiPlusDist", sdiPlusDist)
            addProperty("nSdiPlusSpeedLimit", sdiPlusSpeedLimit)
            addProperty("nSdiBlockType", sdiBlockType)
            addProperty("nSdiBlockSpeed", sdiBlockSpeed)
            addProperty("nSdiBlockDist", sdiBlockDist)
            addProperty("nTBTTurnType", tbtTurnType)
            addProperty("nTBTDist", tbtDist)
            addProperty("szPosRoadName", roadName)
        }
    }

    val hasCamera: Boolean
        get() = sdiType in CAMERA_OR_BUMP_TYPES && (sdiSpeedLimit > 0 || sdiType == 22) && sdiDist > 0

    companion object {
        private val CAMERA_OR_BUMP_TYPES = setOf(0, 1, 2, 3, 4, 7, 8, 22)

        fun sdiTypeLabel(type: Int): String = when (type) {
            0 -> "신호·과속 단속"
            1 -> "고정식 단속"
            2 -> "구간단속 시작"
            3 -> "구간단속 종료"
            4 -> "구간단속 중"
            7 -> "이동식 단속"
            8 -> "박스형 단속"
            22 -> "과속방지턱"
            else -> if (type >= 0) "안전정보($type)" else "없음"
        }
    }
}
