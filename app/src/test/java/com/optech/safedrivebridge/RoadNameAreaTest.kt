package com.optech.safedrivebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 도로명에 붙이는 터널·지하차도 표시 (OPTECH 수신부에 터널 필드가 없어 도로명 글자로 전달) */
class RoadNameAreaTest {
    @Test
    fun gpsState_tunnelAndUnderpass_getTags() {
        assertEquals("[터널]", TmapDataExtractor.roadAreaTag(3))
        assertEquals("[지하차도]", TmapDataExtractor.roadAreaTag(4))
    }

    @Test
    fun gpsState_normalOrUnknown_hasNoTag() {
        assertNull(TmapDataExtractor.roadAreaTag(0))
        assertNull(TmapDataExtractor.roadAreaTag(1))
        assertNull(TmapDataExtractor.roadAreaTag(2))
        assertNull(TmapDataExtractor.roadAreaTag(null))
    }

    @Test
    fun composeRoadName_appendsTag() {
        assertEquals("경인로 [터널]", TmapDataExtractor.composeRoadName("경인로", "[터널]"))
        assertEquals("[지하차도]", TmapDataExtractor.composeRoadName("", "[지하차도]"))
    }

    @Test
    fun composeRoadName_removesColon_becauseOptechCutsAtColon() {
        assertEquals("A B [터널]", TmapDataExtractor.composeRoadName("A:B", "[터널]"))
    }
}
