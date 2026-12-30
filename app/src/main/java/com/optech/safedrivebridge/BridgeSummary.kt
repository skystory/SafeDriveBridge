package com.optech.safedrivebridge

import java.util.Locale

/** OPTECH 연결 단계 (점 색): 초록 = 수신 확인, 주황 = 기기 발견(수신 미확인), 회색 = 기기 없음 */
enum class OptechLinkLevel(val dotDrawableRes: Int, val dotColorRes: Int) {
    RECEIVE_CONFIRMED(R.drawable.bg_dot_green, R.color.accent_green),
    FOUND_ONLY(R.drawable.bg_dot_amber, R.color.accent_amber),
    NOT_FOUND(R.drawable.bg_dot_gray, R.color.text_secondary)
}

/**
 * PIP 창과 홈 화면 위젯이 함께 쓰는 요약 문구.
 * 두 화면의 내용이 서로 달라지지 않도록 문구는 여기에서만 만든다.
 */
data class BridgeSummary(
    val isServiceRunning: Boolean,
    val optechLinkLevel: OptechLinkLevel,
    /** 예: "OPTECH 수신 확인 (1234)" */
    val optechStatusText: String,
    /** 제한속도 원 안 숫자 (모르면 "--") */
    val roadLimitText: String,
    /** 예: "80km · 350m" */
    val cameraText: String,
    /** 도로명. Tmap 데이터가 안 들어오는 중이면 예전 도로명 대신 Tmap 상태 */
    val roadText: String
) {
    companion object {
        private const val SPEED_BUMP_SDI_TYPE = 22
        private const val SPEED_BUMP_TEXT = "35km"

        fun from(uiState: BridgeUiState): BridgeSummary {
            val naviState = uiState.naviState
            return BridgeSummary(
                isServiceRunning = uiState.isServiceRunning,
                optechLinkLevel  = optechLinkLevelOf(uiState),
                optechStatusText = when {
                    !uiState.isServiceRunning       -> "중지됨"
                    uiState.optechReceiveConfirmed  -> "OPTECH 수신 확인 (${uiState.sentPacketCount})"
                    uiState.optechConnected         -> "OPTECH 미확인 (${uiState.sentPacketCount})"
                    else                            -> "OPTECH 대기 (${uiState.sentPacketCount})"
                },
                roadLimitText    = if (naviState.roadLimitSpeed > 0) naviState.roadLimitSpeed.toString() else "--",
                cameraText       = if (naviState.hasCamera) {
                    "${cameraSpeedText(naviState)} · ${formatDistance(naviState.sdiDist)}"
                } else {
                    "카메라 없음"
                },
                roadText         = when {
                    !uiState.isServiceRunning         -> "대기 중"
                    !uiState.tmapReady                -> uiState.tmapStatus
                    naviState.roadName.isNotBlank()   -> naviState.roadName
                    else                              -> "Tmap 안전운전 송신 중"
                }
            )
        }

        fun optechLinkLevelOf(uiState: BridgeUiState): OptechLinkLevel = when {
            uiState.optechReceiveConfirmed -> OptechLinkLevel.RECEIVE_CONFIRMED
            uiState.optechConnected        -> OptechLinkLevel.FOUND_ONLY
            else                           -> OptechLinkLevel.NOT_FOUND
        }

        /** 카메라 단속 속도 (과속방지턱은 속도 값이 없어 고정 문구) */
        fun cameraSpeedText(naviState: OptechNaviState): String =
            if (naviState.sdiType == SPEED_BUMP_SDI_TYPE) SPEED_BUMP_TEXT else "${naviState.sdiSpeedLimit}km"

        fun formatDistance(distanceMeters: Int): String =
            if (distanceMeters >= 1000) {
                String.format(Locale.US, "%.1fkm", distanceMeters / 1000.0)
            } else {
                "${distanceMeters}m"
            }
    }
}
