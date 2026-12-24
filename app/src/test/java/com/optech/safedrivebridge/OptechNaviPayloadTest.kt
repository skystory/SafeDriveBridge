package com.optech.safedrivebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OptechNaviPayloadTest {
    @Test
    fun toCarrotJson_containsExpectedOptechKeys() {
        val state = OptechNaviState(
            roadLimitSpeed = 80,
            sdiType = 1,
            sdiDist = 420,
            sdiSpeedLimit = 60,
            sdiPlusType = 22,
            sdiPlusDist = 150,
            sdiPlusSpeedLimit = 0,
            sdiBlockType = -1,
            sdiBlockSpeed = -1,
            sdiBlockDist = -1,
            tbtTurnType = 12,
            tbtDist = 300,
            roadName = "테헤란로"
        )
        val json = state.toCarrotJson(42)
        assertEquals(42, json.get("carrotIndex").asInt)
        assertEquals(80, json.get("nRoadLimitSpeed").asInt)
        assertEquals(1, json.get("nSdiType").asInt)
        assertEquals(420, json.get("nSdiDist").asInt)
        assertEquals(60, json.get("nSdiSpeedLimit").asInt)
        assertEquals(22, json.get("nSdiPlusType").asInt)
        assertEquals(150, json.get("nSdiPlusDist").asInt)
        assertEquals(12, json.get("nTBTTurnType").asInt)
        assertEquals(300, json.get("nTBTDist").asInt)
        assertEquals("테헤란로", json.get("szPosRoadName").asString)
        assertFalse(json.has("navitype"))
        assertTrue(state.hasCamera)
    }

    @Test
    fun hasCamera_falseWhenNoDistance() {
        val state = OptechNaviState(sdiType = 1, sdiSpeedLimit = 60, sdiDist = 0)
        assertFalse(state.hasCamera)
    }
}
