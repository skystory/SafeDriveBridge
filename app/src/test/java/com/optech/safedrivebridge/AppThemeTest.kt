package com.optech.safedrivebridge

import android.content.res.Configuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppThemeTest {
    @Test
    fun systemTheme_followsPhone() {
        assertTrue(AppThemeMode.SYSTEM.isDark(isPhoneDark = true))
        assertFalse(AppThemeMode.SYSTEM.isDark(isPhoneDark = false))
    }

    @Test
    fun fixedTheme_ignoresPhone() {
        for (isPhoneDark in listOf(true, false)) {
            assertTrue(AppThemeMode.DARK.isDark(isPhoneDark))
            assertFalse(AppThemeMode.LIGHT.isDark(isPhoneDark))
        }
    }

    /** uiMode 에는 기기 종류(일반·차량 등)도 함께 들어 있으므로 밤낮 값만 본다 */
    @Test
    fun phoneDark_isReadFromNightBitsOnly() {
        assertEquals(true, AppTheme.readPhoneDark(Configuration.UI_MODE_TYPE_NORMAL or Configuration.UI_MODE_NIGHT_YES))
        assertEquals(false, AppTheme.readPhoneDark(Configuration.UI_MODE_TYPE_CAR or Configuration.UI_MODE_NIGHT_NO))
        assertNull(AppTheme.readPhoneDark(Configuration.UI_MODE_TYPE_NORMAL))
    }

    @Test
    fun savedThemeName_isKept() {
        for (themeMode in AppThemeMode.entries) assertEquals(themeMode, AppThemeMode.fromName(themeMode.name))
        assertEquals(AppThemeMode.DARK, AppThemeMode.fromName(null))
    }
}
