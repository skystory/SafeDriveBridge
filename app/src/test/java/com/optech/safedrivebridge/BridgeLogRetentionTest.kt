package com.optech.safedrivebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Calendar
import java.util.Locale

/** 로그는 오늘 포함 7일치만 보관하고 그보다 오래된 파일은 지운다. */
class BridgeLogRetentionTest {

    private val dayMs = 24L * 60 * 60 * 1000

    /** 2026-12-23 14:30 (한국 시간) */
    private val nowMs: Long = Calendar.getInstance(Locale.KOREA).apply {
        set(2026, Calendar.DECEMBER, 23, 14, 30, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun newLogDirectory(): File = Files.createTempDirectory("bridge-log-test").toFile()

    private fun createDailyFile(logDirectory: File, daysAgo: Int): File =
        BridgeLog.dailyLogFile(logDirectory, nowMs - daysAgo * dayMs).apply { writeText("log\n") }

    @Test
    fun keepsTodayAndSixPreviousDays_deletesOlder() {
        val logDirectory = newLogDirectory()
        val keptFiles = (0..6).map { daysAgo -> createDailyFile(logDirectory, daysAgo) }
        val expiredFiles = listOf(7, 8, 30).map { daysAgo -> createDailyFile(logDirectory, daysAgo) }

        val deletedFileCount = BridgeLog.pruneOldLogFiles(logDirectory, nowMs)

        assertEquals(3, deletedFileCount)
        keptFiles.forEach { assertTrue("${it.name} 는 남아야 함", it.exists()) }
        expiredFiles.forEach { assertFalse("${it.name} 는 지워져야 함", it.exists()) }
    }

    @Test
    fun oldestKeptDay_isSixDaysAgo() {
        val logDirectory = newLogDirectory()
        BridgeLog.pruneOldLogFiles(logDirectory, nowMs)
        assertTrue(BridgeLog.dailyLogFile(logDirectory, nowMs - 6 * dayMs).name.endsWith("20261217.txt"))
        assertTrue(BridgeLog.dailyLogFile(logDirectory, nowMs - 7 * dayMs).name.endsWith("20261216.txt"))
    }

    @Test
    fun legacyFiles_areJudgedByLastModified() {
        val logDirectory = newLogDirectory()
        val oldLegacyFile = File(logDirectory, "safedrive_log.1.txt").apply {
            writeText("old\n")
            setLastModified(nowMs - 10 * dayMs)
        }
        val recentLegacyFile = File(logDirectory, "safedrive_log.txt").apply {
            writeText("recent\n")
            setLastModified(nowMs - 1 * dayMs)
        }

        BridgeLog.pruneOldLogFiles(logDirectory, nowMs)

        assertFalse(oldLegacyFile.exists())
        assertTrue(recentLegacyFile.exists())
    }

    @Test
    fun otherFiles_areNotTouched() {
        val logDirectory = newLogDirectory()
        val unrelatedFile = File(logDirectory, "notes.txt").apply {
            writeText("keep\n")
            setLastModified(nowMs - 100 * dayMs)
        }
        BridgeLog.pruneOldLogFiles(logDirectory, nowMs)
        assertTrue(unrelatedFile.exists())
    }

    @Test
    fun exportOrder_isLegacyThenDailyByDate() {
        val logDirectory = newLogDirectory()
        val laterDailyFile = createDailyFile(logDirectory, 0)
        val earlierDailyFile = createDailyFile(logDirectory, 3)
        val legacyFile = File(logDirectory, "safedrive_log.txt").apply { writeText("legacy\n") }

        assertEquals(listOf(legacyFile, earlierDailyFile, laterDailyFile), BridgeLog.orderedLogFiles(logDirectory))
    }
}
