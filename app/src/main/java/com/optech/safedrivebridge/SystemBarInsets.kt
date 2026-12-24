package com.optech.safedrivebridge

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Android 15(targetSdk 35)부터 앱이 상태바/내비게이션바 뒤까지 그려진다(edge-to-edge 강제).
 * 콘텐츠가 상태바에 가려 버튼을 누를 수 없으므로 시스템 바·노치·키보드 영역만큼 안쪽 여백을 준다.
 * 레이아웃 XML 에 지정한 원래 padding 은 유지하고 그 위에 더한다.
 */
object SystemBarInsets {

    fun applyPadding(targetView: View) {
        val originalPaddingLeft   = targetView.paddingLeft
        val originalPaddingTop    = targetView.paddingTop
        val originalPaddingRight  = targetView.paddingRight
        val originalPaddingBottom = targetView.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(targetView) { insetView, windowInsets ->
            val barAndCutoutInsets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val keyboardInsets = windowInsets.getInsets(WindowInsetsCompat.Type.ime())

            insetView.setPadding(
                originalPaddingLeft   + barAndCutoutInsets.left,
                originalPaddingTop    + barAndCutoutInsets.top,
                originalPaddingRight  + barAndCutoutInsets.right,
                originalPaddingBottom + maxOf(barAndCutoutInsets.bottom, keyboardInsets.bottom)
            )
            windowInsets
        }
        ViewCompat.requestApplyInsets(targetView)
    }
}
