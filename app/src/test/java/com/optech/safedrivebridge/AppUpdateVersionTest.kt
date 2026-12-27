package com.optech.safedrivebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateVersionTest {

    @Test
    fun newerPatchVersion_isNewer() {
        assertTrue(AppUpdateChecker.isNewerVersion("1.0.2", "1.0.1"))
        assertTrue(AppUpdateChecker.isNewerVersion("v1.0.2", "1.0.1"))
    }

    @Test
    fun sameOrOlderVersion_isNotNewer() {
        assertFalse(AppUpdateChecker.isNewerVersion("v1.0.1", "1.0.1"))
        assertFalse(AppUpdateChecker.isNewerVersion("1.0.0", "1.0.1"))
    }

    @Test
    fun versionsAreComparedAsNumbers() {
        assertTrue(AppUpdateChecker.isNewerVersion("1.0.10", "1.0.9"))
        assertTrue(AppUpdateChecker.isNewerVersion("1.1", "1.0.9"))
        assertFalse(AppUpdateChecker.isNewerVersion("1.0", "1.0.0"))
    }

    @Test
    fun suffixAfterNumberIsIgnored() {
        assertTrue(AppUpdateChecker.isNewerVersion("1.0.2-beta", "1.0.1"))
        assertEquals("1.0.2", AppUpdateChecker.normalizeVersion(" v1.0.2 "))
    }

    @Test
    fun changeNotes_dropAppTitleAndMarkdownHeader() {
        val releaseNotes = "SafeDrive Bridge v1.0.4\r\n\r\nTmap 안전운전 정보를 OPTECH openpilot 으로 보내는 앱\r\n\r\n" +
            "## 변경 내용\r\n- v1.0.4: 업데이트 안내 정리\r\n- 버전 표시 정리"
        assertEquals(
            "- v1.0.4: 업데이트 안내 정리\n- 버전 표시 정리",
            AppUpdateChecker.extractChangeNotes(releaseNotes)
        )
    }

    @Test
    fun changeNotes_withoutHeader_keepWholeText() {
        assertEquals("직접 쓴 설명", AppUpdateChecker.extractChangeNotes("# 직접 쓴 설명\n"))
    }

    @Test
    fun installedUpdateApk_sameOrOlderVersionIsDeleted() {
        assertTrue(AppUpdateChecker.isInstalledUpdateApk("SafeDriveBridge-v1.0.5.apk", "1.0.5"))
        assertTrue(AppUpdateChecker.isInstalledUpdateApk("SafeDriveBridge-v1.0.4.apk", "1.0.5"))
    }

    @Test
    fun installedUpdateApk_newerVersionAndOtherFilesAreKept() {
        assertFalse(AppUpdateChecker.isInstalledUpdateApk("SafeDriveBridge-v1.0.6.apk", "1.0.5"))
        assertFalse(AppUpdateChecker.isInstalledUpdateApk("other.apk", "1.0.5"))
        assertEquals("1.0.10", AppUpdateChecker.versionFromUpdateApkFileName(AppUpdateChecker.updateApkFileName("1.0.10")))
    }
}
