package com.optech.safedrivebridge

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.Spinner
import android.widget.TextView
import androidx.annotation.IdRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.tabs.TabLayout

/** 화면 테마 선택 (설정 → 앱 동작 → 화면 테마) */
enum class AppThemeMode {
    DARK,
    LIGHT,
    /** 휴대폰의 다크 모드 설정을 따라간다 */
    SYSTEM;

    /** 휴대폰이 [isPhoneDark] 상태일 때 이 테마로 보이는 모습이 어두운지 */
    fun isDark(isPhoneDark: Boolean): Boolean = when (this) {
        DARK   -> true
        LIGHT  -> false
        SYSTEM -> isPhoneDark
    }

    companion object {
        /** 저장된 값이 없거나 모르는 값이면 지금까지의 모습(어둡게) */
        fun fromName(themeModeName: String?): AppThemeMode =
            entries.firstOrNull { themeMode -> themeMode.name == themeModeName } ?: DARK
    }
}

/**
 * 테마 적용 (색 값: values/colors.xml = 밝게, values-night/colors.xml = 어둡게).
 * 화면을 다시 만들면 Tmap 지도·SDK 까지 다시 켜지므로, 떠 있는 화면은 색만 갈아 끼운다. (copyThemeColors)
 *
 * "휴대폰 설정 따르기"에 AppCompat 의 MODE_NIGHT_FOLLOW_SYSTEM 을 쓰지 않는다.
 * 그 방식은 화면이 받은 새 값 대신 앱(Application) 설정을 다시 읽는데, 그 값이 아직 예전 것이면
 * 화면을 예전 테마로 되돌리고 끝나 버린다. 그래서 휴대폰 상태를 직접 기억해 어둡게/밝게로 정해 준다.
 * 메인 스레드에서 부른다. (isPhoneDark 만 위젯을 그리는 스레드에서도 읽는다)
 */
object AppTheme {

    private var appliedThemeMode: AppThemeMode = AppThemeMode.DARK

    /** 휴대폰이 지금 다크 모드인지 (앱 테마와 관계없음) */
    @Volatile
    var isPhoneDark: Boolean = false
        private set

    /** 앱 프로세스가 시작될 때 한 번 */
    fun start(application: Application, savedThemeMode: AppThemeMode) {
        isPhoneDark = readPhoneDark(application.resources.configuration.uiMode) ?: false
        apply(savedThemeMode)
    }

    /** 테마를 적용한다. 떠 있는 화면에는 onConfigurationChanged 로 전달된다 */
    fun apply(themeMode: AppThemeMode) {
        appliedThemeMode = themeMode
        AppCompatDelegate.setDefaultNightMode(
            if (themeMode.isDark(isPhoneDark)) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )
    }

    /**
     * 앱 전체 설정이 바뀌었을 때. 다크 모드가 바뀌었으면 기억하고, "휴대폰 설정 따르기"면 바로 적용한다.
     * @return 다크 모드가 바뀌었으면 true
     */
    fun onPhoneConfigurationChanged(phoneConfiguration: Configuration): Boolean {
        val isNowPhoneDark = readPhoneDark(phoneConfiguration.uiMode) ?: return false
        if (isNowPhoneDark == isPhoneDark) return false
        // 적용하는 동안 화면의 onConfigurationChanged 가 다시 불리므로 먼저 기억해 둔다
        isPhoneDark = isNowPhoneDark
        BridgeLog.d("[화면] 휴대폰 다크 모드: ${if (isNowPhoneDark) "켜짐" else "꺼짐"}")
        if (appliedThemeMode == AppThemeMode.SYSTEM) apply(AppThemeMode.SYSTEM)
        return true
    }

    /**
     * 화면의 설정이 바뀌었을 때. 앱 전체 알림이 늦거나 오지 않은 경우를 보완한다.
     * 테마를 어둡게/밝게로 정해 둔 동안에는 화면 값이 휴대폰이 아니라 앱 테마일 수 있어 쓰지 않는다.
     */
    fun onScreenConfigurationChanged(screenConfiguration: Configuration) {
        if (appliedThemeMode == AppThemeMode.SYSTEM) onPhoneConfigurationChanged(screenConfiguration)
    }

    /** @return 다크 모드면 true, 밝은 모드면 false, 값이 정해지지 않았으면 null */
    fun readPhoneDark(uiMode: Int): Boolean? = when (uiMode and Configuration.UI_MODE_NIGHT_MASK) {
        Configuration.UI_MODE_NIGHT_YES -> true
        Configuration.UI_MODE_NIGHT_NO  -> false
        else                            -> null
    }

    fun isDarkShown(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /** 고른 테마의 색을 읽을 수 있는 Context (화면이 없는 곳 — 위젯 — 용) */
    fun themedContext(context: Context, themeMode: AppThemeMode): Context {
        val nightFlag =
            if (themeMode.isDark(isPhoneDark)) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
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
     * 선택 상자(Spinner)의 항목 글자는 레이아웃에 없으므로 부른 쪽에서 항목을 다시 채워야 한다.
     * @param excludedViewId 이 뷰와 그 안쪽은 건너뛴다 (Tmap 지도). 없으면 null
     */
    fun copyThemeColors(themedView: View, shownView: View, @IdRes excludedViewId: Int? = null) {
        if (excludedViewId != null && shownView.id == excludedViewId) return
        if (themedView is TabLayout && shownView is TabLayout) {
            // 탭은 코드에서 추가한 것이라 안쪽 뷰를 비교할 수 없다. 색만 옮긴다
            shownView.tabTextColors = themedView.tabTextColors
            shownView.setSelectedTabIndicatorColor(ContextCompat.getColor(themedView.context, R.color.tab_selected_background))
            return
        }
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
            shownView.setHintTextColor(themedView.hintTextColors)
        }
        if (themedView is SwitchCompat && shownView is SwitchCompat) {
            val themedTrack = themedView.trackDrawable
            themedView.trackDrawable = null
            shownView.trackDrawable = themedTrack
            // 새 그림이 지금 켜짐/꺼짐 상태의 색으로 보이게 한다
            shownView.refreshDrawableState()
        }
        if (themedView is Spinner && shownView is Spinner) {
            shownView.setPopupBackgroundDrawable(themedView.popupBackground)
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
