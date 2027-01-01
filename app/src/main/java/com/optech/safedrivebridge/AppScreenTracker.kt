package com.optech.safedrivebridge

/**
 * 앱 화면이 몇 개 보이는지, 그중 크게(PIP 창이 아닌 상태로) 보이는 화면이 있는지 기억한다.
 * 화면이 바뀔 때마다 처음부터 다시 계산하므로, 이미 사라진 PIP 창의 상태가 남아 판단을 그르치지 않는다.
 *
 * 바꾸는 쪽은 메인 스레드만, 읽는 쪽은 송신 루프도 쓴다. (isFullScreenShown 은 Volatile)
 */
class AppScreenTracker {
    /** 시작된(started) 화면. PIP 창도 들어 있다. 멈추면 바로 빼므로 사라진 화면을 붙잡지 않는다 */
    private val startedScreens = mutableSetOf<Any>()

    /** PIP 창으로 떠 있는 화면 (없으면 null) */
    private var pipScreen: Any? = null

    /** 크게 보이는 화면이 하나라도 있는지. PIP 창만 있거나 화면이 없으면 false */
    @Volatile
    var isFullScreenShown: Boolean = false
        private set

    val hasStartedScreen: Boolean
        get() = startedScreens.isNotEmpty()

    fun onScreenStarted(screen: Any) {
        startedScreens.add(screen)
        updateFullScreenShown()
    }

    fun onScreenStopped(screen: Any) {
        startedScreens.remove(screen)
        updateFullScreenShown()
    }

    /** PIP 창을 쓰는 화면은 MainActivity 하나뿐이라, PIP 가 아니라고 알려 오면 그대로 비운다 */
    fun onPipModeChanged(screen: Any, isInPip: Boolean) {
        pipScreen = if (isInPip) screen else null
        updateFullScreenShown()
    }

    /** PIP 창을 밀어서 없애면 "PIP 끝" 알림 없이 화면이 사라질 수 있으므로 여기서도 비운다 */
    fun onScreenDestroyed(screen: Any) {
        startedScreens.remove(screen)
        if (pipScreen === screen) pipScreen = null
        updateFullScreenShown()
    }

    private fun updateFullScreenShown() {
        isFullScreenShown = startedScreens.any { startedScreen -> startedScreen !== pipScreen }
    }
}
