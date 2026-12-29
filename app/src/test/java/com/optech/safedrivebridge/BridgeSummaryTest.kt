package com.optech.safedrivebridge

import org.junit.Assert.assertEquals
import org.junit.Test

/** PIP 창·홈 화면 위젯 문구 */
class BridgeSummaryTest {

    private val drivingUiState = BridgeUiState(
        isServiceRunning       = true,
        tmapReady              = true,
        tmapStatus             = "Tmap 안전정보 수신 중",
        optechConnected        = true,
        optechReceiveConfirmed = true,
        sentPacketCount        = 1234L,
        naviState              = OptechNaviState(
            roadLimitSpeed = 80,
            sdiType        = 1,
            sdiDist        = 350,
            sdiSpeedLimit  = 80,
            roadName       = "강변북로"
        )
    )

    @Test
    fun driving_showsLimitCameraAndRoadName() {
        val bridgeSummary = BridgeSummary.from(drivingUiState)
        assertEquals("OPTECH 수신 확인 (1234)", bridgeSummary.optechStatusText)
        assertEquals(OptechLinkLevel.RECEIVE_CONFIRMED, bridgeSummary.optechLinkLevel)
        assertEquals("80", bridgeSummary.roadLimitText)
        assertEquals("80km · 350m", bridgeSummary.cameraText)
        assertEquals("강변북로", bridgeSummary.roadText)
    }

    @Test
    fun speedBumpAndLongDistance() {
        val speedBumpState = drivingUiState.naviState.copy(sdiType = 22, sdiSpeedLimit = -1, sdiDist = 1250)
        assertEquals("35km · 1.3km", BridgeSummary.from(drivingUiState.copy(naviState = speedBumpState)).cameraText)
    }

    @Test
    fun tmapGap_showsTmapStatusInsteadOfOldRoadName() {
        val tmapGapUiState = drivingUiState.copy(
            tmapReady  = false,
            tmapStatus = "GPS 신호 없음 · 위치 잡는 중",
            naviState  = OptechNaviState(roadName = "강변북로")
        )
        val bridgeSummary = BridgeSummary.from(tmapGapUiState)
        assertEquals("GPS 신호 없음 · 위치 잡는 중", bridgeSummary.roadText)
        assertEquals("--", bridgeSummary.roadLimitText)
        assertEquals("카메라 없음", bridgeSummary.cameraText)
    }

    @Test
    fun optechStates() {
        val foundOnlyUiState = drivingUiState.copy(optechReceiveConfirmed = false)
        assertEquals("OPTECH 미확인 (1234)", BridgeSummary.from(foundOnlyUiState).optechStatusText)
        assertEquals(OptechLinkLevel.FOUND_ONLY, BridgeSummary.from(foundOnlyUiState).optechLinkLevel)

        val notFoundUiState = foundOnlyUiState.copy(optechConnected = false)
        assertEquals("OPTECH 대기 (1234)", BridgeSummary.from(notFoundUiState).optechStatusText)
        assertEquals(OptechLinkLevel.NOT_FOUND, BridgeSummary.from(notFoundUiState).optechLinkLevel)
    }

    @Test
    fun stopped_showsStoppedEvenIfTmapWasReady() {
        val stoppedSummary = BridgeSummary.from(BridgeUiState(tmapReady = true, tmapStatus = "안전운전 준비 완료"))
        assertEquals("중지됨", stoppedSummary.optechStatusText)
        assertEquals("대기 중", stoppedSummary.roadText)
        assertEquals("--", stoppedSummary.roadLimitText)
        assertEquals("카메라 없음", stoppedSummary.cameraText)
    }
}
