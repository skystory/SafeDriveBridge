package com.optech.safedrivebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CarrotPayloadSelectorTest {

    private val baseTimeMs = 1_000_000L
    private val cameraState = OptechNaviState(
        roadLimitSpeed = 80,
        sdiType        = 1,
        sdiDist        = 420,
        sdiSpeedLimit  = 60,
        updatedAtMs    = baseTimeMs
    )

    @Test
    fun noData_sendsEmptyPayload() {
        val payloadSelector = CarrotPayloadSelector()
        val sendDecision = payloadSelector.decide(null, 0L, baseTimeMs)
        assertEquals(CarrotPayloadSelector.Decision.SendEmpty, sendDecision)
    }

    @Test
    fun freshData_isSentOnlyOnce() {
        val payloadSelector = CarrotPayloadSelector()

        val firstDecision = payloadSelector.decide(cameraState, 1L, baseTimeMs + 100)
        assertTrue(firstDecision is CarrotPayloadSelector.Decision.SendFresh)

        // 같은 버전을 다시 보내면 수신부 거리가 되돌아가므로 건너뛰어야 한다.
        val repeatDecision = payloadSelector.decide(cameraState, 1L, baseTimeMs + 400)
        assertEquals(CarrotPayloadSelector.Decision.Skip, repeatDecision)
    }

    @Test
    fun newVersion_isSentAgain() {
        val payloadSelector = CarrotPayloadSelector()
        payloadSelector.decide(cameraState, 1L, baseTimeMs + 100)

        val nextState = cameraState.copy(sdiDist = 390, updatedAtMs = baseTimeMs + 1000)
        val nextDecision = payloadSelector.decide(nextState, 2L, baseTimeMs + 1100)
        assertEquals(CarrotPayloadSelector.Decision.SendFresh(nextState), nextDecision)
    }

    @Test
    fun staleData_sendsEmptyPayloadToReleaseReceiver() {
        val payloadSelector = CarrotPayloadSelector()
        payloadSelector.decide(cameraState, 1L, baseTimeMs + 100)

        val staleTimeMs = baseTimeMs + CarrotPayloadSelector.STALE_LIMIT_MS + 1
        val staleDecision = payloadSelector.decide(cameraState, 1L, staleTimeMs)
        assertEquals(CarrotPayloadSelector.Decision.SendEmpty, staleDecision)
    }

    @Test
    fun decodeEngineRoadLimit_matchesReceiverRule() {
        assertEquals(80, TmapDataExtractor.decodeEngineRoadLimit(820))   // 인코딩 값
        assertEquals(30, TmapDataExtractor.decodeEngineRoadLimit(320))
        assertEquals(80, TmapDataExtractor.decodeEngineRoadLimit(80))    // 평문 값
        assertEquals(-1, TmapDataExtractor.decodeEngineRoadLimit(0))
        assertEquals(-1, TmapDataExtractor.decodeEngineRoadLimit(-5))
    }
}
