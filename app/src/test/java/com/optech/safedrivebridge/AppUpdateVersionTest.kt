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
}
