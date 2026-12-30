package com.optech.safedrivebridge

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.IdRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.google.android.material.button.MaterialButton

/** 화면 테마 선택 (설정 → 앱 동작 → 화면 테마) */
enum class AppThemeMode(val nightMode: Int) {
    DARK(AppCompatDelegate.MODE_NIGHT_YES),
    LIGHT(AppCompatDelegate.MODE_NIGHT_NO),
    /** 휴대폰의 다크 모드 설정을 따라간다 */
    SYSTEM(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM);

    companion object {
        /** 저장된 값이 없거나 모르는 값이면 지금까지의 모습(어둡게) */
        fun fromName(themeModeName: String?): AppThemeMode =
            entries.firstOrNull { themeMode -> themeMode.name == themeModeName } ?: DARK
    }
}

/**
 * 테마 적용 (색 값: values/colors.xml = 밝게, values-night/colors.xml = 어둡게).
 * 화면을 다시 만들면 Tmap 지도·SDK 까지 다시 켜지므로, 떠 있는 화면은 색만 갈아 끼운다. (copyThemeColors)
 */
object AppTheme {

    fun apply(themeMode: AppThemeMode) {
        AppCompatDelegate.setDefaultNightMode(themeMode.nightMode)
    }

    fun isDarkShown(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /** 고른 테마의 색을 읽을 수 있는 Context (화면이 없는 곳 — 위젯 — 용). SYSTEM 이면 휴대폰 설정 그대로 */
    fun themedContext(context: Context, themeMode: AppThemeMode): Context {
        val nightFlag = when (themeMode) {
            AppThemeMode.DARK   -> Configuration.UI_MODE_NIGHT_YES
            AppThemeMode.LIGHT  -> Configuration.UI_MODE_NIGHT_NO
            AppThemeMode.SYSTEM -> return context
        }
        val themedConfiguration = Configuration(context.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightFlag
        }
        return context.createConfigurationContext(themedConfiguration)
    }

    /** 상태바·내비게이션바: 바탕색과 아이콘 색(밝은 테마 = 어두운 아이콘)을 테마에 맞춘다 */
    @Suppress("DEPRECATION")  // Android 15 부터는 바탕색을 무시하고 앱 화면이 그대로 비친다
    fun applyWindowColors(activity: Activity) {
        val screenBackgroundColor = ContextCompat.getColor(activity, R.color.screen_background)
        val isLightShown = !isDarkShown(activity)
        activity.window.setBackgroundDrawableResource(R.color.screen_background)
        activity.window.statusBarColor = screenBackgroundColor
        activity.window.navigationBarColor = screenBackgroundColor
        WindowCompat.getInsetsController(activity.window, activity.window.decorView).apply {
            isAppearanceLightStatusBars = isLightShown
            isAppearanceLightNavigationBars = isLightShown
        }
    }

    /**
     * 같은 레이아웃으로 새 테마에서 만든 화면([themedView])의 색을 떠 있는 화면([shownView])으로 옮긴다.
     * 글자 내용·보임 여부·크기는 건드리지 않는다. 코드에서 상태에 따라 바꾸는 색은 부른 쪽에서 다시 그려야 한다.
     * @param excludedViewId 이 뷰와 그 안쪽은 건너뛴다 (Tmap 지도)
     */
    fun copyThemeColors(themedView: View, shownView: View, @IdRes excludedViewId: Int) {
        if (shownView.id == excludedViewId) return
        if (themedView is MaterialButton && shownView is MaterialButton) {
            // MaterialButton 은 바탕을 스스로 관리하므로 바탕 그림이 아니라 색만 옮긴다
            shownView.backgroundTintList = themedView.backgroundTintList
            shownView.rippleColor = themedView.rippleColor
        } else {
            val themedBackground = themedView.background
            themedView.background = null
            shownView.background = themedBackground
        }
        if (themedView is TextView && shownView is TextView) {
            shownView.setTextColor(themedView.textColors)
        }
        if (themedView is ImageView && shownView is ImageView) {
            val themedImage = themedView.drawable
            themedView.setImageDrawable(null)
            shownView.setImageDrawable(themedImage)
        }
        if (themedView is ViewGroup && shownView is ViewGroup) {
            for (childIndex in 0 until minOf(themedView.childCount, shownView.childCount)) {
                copyThemeColors(themedView.getChildAt(childIndex), shownView.getChildAt(childIndex), excludedViewId)
            }
        }
    }
}
