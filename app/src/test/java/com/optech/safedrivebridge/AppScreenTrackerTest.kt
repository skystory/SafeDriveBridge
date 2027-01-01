package com.optech.safedrivebridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppScreenTrackerTest {
    private val screenTracker = AppScreenTracker()
    private val mainScreen = Any()
    private val settingsScreen = Any()

    @Test
    fun noScreen_isNotFullScreen() {
        assertFalse(screenTracker.isFullScreenShown)
        assertFalse(screenTracker.hasStartedScreen)
    }

    @Test
    fun pipAndBack() {
        screenTracker.onScreenStarted(mainScreen)
        assertTrue(screenTracker.isFullScreenShown)
        screenTracker.onPipModeChanged(mainScreen, isInPip = true)
        assertFalse(screenTracker.isFullScreenShown)
        assertTrue(screenTracker.hasStartedScreen)
        screenTracker.onPipModeChanged(mainScreen, isInPip = false)
        assertTrue(screenTracker.isFullScreenShown)
    }

    @Test
    fun screenOffDuringPip_staysPipWhenScreenTurnsOn() {
        screenTracker.onScreenStarted(mainScreen)
        screenTracker.onPipModeChanged(mainScreen, isInPip = true)
        screenTracker.onScreenStopped(mainScreen)
        screenTracker.onScreenStarted(mainScreen)
        assertFalse(screenTracker.isFullScreenShown)
    }

    /** PIP 창이 "PIP 끝" 알림 없이 사라져도, 다음에 연 화면은 크게 보는 것으로 본다 */
    @Test
    fun pipDestroyedWithoutPipEnd_doesNotAffectNextScreen() {
        screenTracker.onScreenStarted(mainScreen)
        screenTracker.onPipModeChanged(mainScreen, isInPip = true)
        screenTracker.onScreenStopped(mainScreen)
        screenTracker.onScreenDestroyed(mainScreen)
        assertFalse(screenTracker.isFullScreenShown)
        screenTracker.onScreenStarted(Any())
        assertTrue(screenTracker.isFullScreenShown)
    }

    /** 먼저 있던 화면이 늦게 사라져도 새 화면의 PIP 상태를 지우지 않는다 */
    @Test
    fun oldScreenDestroyedLate_keepsNewPip() {
        val newMainScreen = Any()
        screenTracker.onScreenStarted(newMainScreen)
        screenTracker.onPipModeChanged(newMainScreen, isInPip = true)
        screenTracker.onScreenDestroyed(mainScreen)
        assertFalse(screenTracker.isFullScreenShown)
    }

    @Test
    fun settingsOverPip_isFullScreen() {
        screenTracker.onScreenStarted(mainScreen)
        screenTracker.onPipModeChanged(mainScreen, isInPip = true)
        screenTracker.onScreenStarted(settingsScreen)
        assertTrue(screenTracker.isFullScreenShown)
        screenTracker.onScreenStopped(settingsScreen)
        assertFalse(screenTracker.isFullScreenShown)
    }
}
