package com.optech.safedrivebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class DriveSummaryTest {
    private val koreaZone = ZoneId.of("Asia/Seoul")
    private val startMs = ZonedDateTime.of(2026, 12, 31, 6, 12, 0, 0, koreaZone).toInstant().toEpochMilli()

    @Test
    fun shortMove_isNotSaved() {
        val summaryRecorder = DriveSummaryRecorder()
        for (second in 0..30) summaryRecorder.tick(startMs + second * 1000L, 40.0, isFeedingCarGps = false)
        assertNull(summaryRecorder.finish(OptechLinkMonitor.LossStats(), passedCameraCount = 0))
    }

    @Test
    fun drive_collectsDistanceSpeedAndTimes() {
        val summaryRecorder = DriveSummaryRecorder()
        // 10초 정차 → 60km/h 로 10분 → 5분 정차
        for (second in 0 until 10) summaryRecorder.tick(startMs + second * 1000L, 0.0, isFeedingCarGps = true)
        for (second in 10..610) summaryRecorder.tick(startMs + second * 1000L, 60.0, isFeedingCarGps = false)
        for (second in 611..910) summaryRecorder.tick(startMs + second * 1000L, 0.0, isFeedingCarGps = false)
        summaryRecorder.recordTmapGap(4_000L)
        val driveSummary = summaryRecorder.finish(OptechLinkMonitor.LossStats(2, 60_000L, 12_000L), passedCameraCount = 3)
        assertNotNull(driveSummary)
        assertEquals(
            "12/31 06:12 ~ 06:22 · 10분 · 10.0km · 최고 60km/h\n" +
                "OPTECH 끊김 2번 (최장 1분, 이동 중 12초) · Tmap 끊김 1번 (최장 4초)\n" +
                "지나간 단속 카메라 3개 · 차량 GPS 보조 9초",
            driveSummary!!.toDisplayText(koreaZone)
        )
    }

    @Test
    fun savedSummaries_keepNewestTen() {
        var savedSummaries = ""
        for (driveNumber in 1..12) {
            savedSummaries = BridgePrefs.prependDriveSummary(savedSummaries, "주행 $driveNumber\n둘째 줄")
        }
        val driveSummaries = savedSummaries.split("\n\n")
        assertEquals(BridgePrefs.MAX_DRIVE_SUMMARY_COUNT, driveSummaries.size)
        assertTrue(driveSummaries.first().startsWith("주행 12\n"))
        assertTrue(driveSummaries.last().startsWith("주행 3\n"))
    }

    /** 요약 안에 빈 줄이 섞여도 한 주행이 둘로 나뉘지 않는다 */
    @Test
    fun blankLinesInSummary_areRemovedWhenSaved() {
        val savedSummaries = BridgePrefs.prependDriveSummary("주행 1\n둘째 줄", "\n주행 2\n\n둘째 줄\r\n \n셋째 줄\n")
        assertEquals("주행 2\n둘째 줄\n셋째 줄\n\n주행 1\n둘째 줄", savedSummaries)
    }

    @Test
    fun durationText() {
        assertEquals("45초", DriveSummary.formatDuration(45_900L))
        assertEquals("3분 8초", DriveSummary.formatDuration(188_000L))
        assertEquals("1시간 5분", DriveSummary.formatDuration(3_905_000L))
    }
}
