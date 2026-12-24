package com.optech.safedrivebridge

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy

/**
 * Tmap 음성을 음소거해도 유튜브·뮤직 소리가 작아지는 문제를 막는다.
 *
 * 원인 (tmap-ui-sdk 1.0.0.0163 의 NavigationTTSManager, 난독화 이름 view.z):
 *  - 안내 음성을 낼 때마다 AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK 오디오 포커스를 요청해
 *    다른 앱 소리를 줄이고(덕킹), 재생이 끝나면 포커스를 돌려준다.
 *  - TmapUISDK.setVolume(0) 은 재생기(ExoPlayer) 볼륨만 0 으로 만들어,
 *    들리지 않는 안내가 나올 때마다 다른 앱 소리만 작아진다.
 *
 * 해결: 음소거 중이면 SDK 의 안내 재생기에 리스너를 달아, 재생이 시작되는 즉시
 * SDK 가 요청한 오디오 포커스를 돌려준다. (재생 자체는 건드리지 않아 SDK 내부 상태는 그대로)
 *
 * SDK 내부(공개되지 않은 부분)를 리플렉션으로 다루므로, SDK 버전이 바뀌어 구조가 달라지면
 * 아무것도 하지 않고 로그만 남긴다. 클래스 이름 외에는 필드를 "타입"으로 찾아 이름 변경에 덜 민감하게 했다.
 */
object TmapVoiceDuckingGuard {

    /** SDK 의 음성 안내 관리자 클래스 (tmap-ui-sdk 1.0.0.0163 기준 난독화 이름) */
    private const val TTS_MANAGER_CLASS_NAME = "com.tmapmobility.tmap.tmapsdk.ui.view.z"
    private const val PLAYER_CLASS_NAME = "androidx.media3.common.Player"
    private const val PLAYER_LISTENER_CLASS_NAME = "androidx.media3.common.Player\$Listener"
    private const val EXO_PLAYER_CLASS_NAME = "androidx.media3.exoplayer.ExoPlayer"

    /** 음소거 여부 (리스너가 재생 시작 때마다 확인) */
    @Volatile
    private var isVoiceMuted = false

    /** 리스너를 이미 단 재생기 (같은 재생기에 두 번 달지 않기 위해) */
    private var hookedPlayerReference: WeakReference<Any>? = null

    private var sdkAudioManager: AudioManager? = null
    private var sdkFocusRequest: AudioFocusRequest? = null

    private var isFailureLogged = false
    private var isFirstReleaseLogged = false

    /**
     * Tmap SDK 초기화 뒤, 음소거 설정을 적용할 때마다 호출한다.
     * 음소거가 꺼져 있으면 리스너는 달려 있어도 아무것도 하지 않는다.
     */
    @Synchronized
    fun apply(context: Context, muteVoice: Boolean) {
        isVoiceMuted = muteVoice
        if (!muteVoice) return
        try {
            installHook(context.applicationContext)
        } catch (error: Throwable) {
            logFailureOnce("${error.javaClass.simpleName}: ${error.message}")
        }
    }

    private fun installHook(applicationContext: Context) {
        val ttsManagerClass = Class.forName(TTS_MANAGER_CLASS_NAME)
        val ttsManager = findTtsManagerInstance(ttsManagerClass, applicationContext)
            ?: return logFailureOnce("음성 안내 관리자 인스턴스를 찾지 못함")

        val player = findInstanceFieldByTypeName(ttsManagerClass, EXO_PLAYER_CLASS_NAME)?.get(ttsManager)
            ?: return logFailureOnce("안내 재생기(ExoPlayer)를 찾지 못함")
        if (hookedPlayerReference?.get() === player) return

        val audioManager = findInstanceFieldByType(ttsManagerClass, AudioManager::class.java)?.get(ttsManager) as? AudioManager
        val focusRequest = findInstanceFieldByType(ttsManagerClass, AudioFocusRequest::class.java)?.get(ttsManager) as? AudioFocusRequest
        if (audioManager == null || focusRequest == null) {
            return logFailureOnce("오디오 포커스 요청 정보를 찾지 못함")
        }
        sdkAudioManager = audioManager
        sdkFocusRequest = focusRequest

        addIsPlayingListener(player)
        hookedPlayerReference = WeakReference(player)
        BridgeLog.d("[오디오] Tmap 음성 덕킹 방지 연결됨 (음소거 중 안내가 나와도 다른 앱 소리를 줄이지 않음)")
    }

    /** 싱글턴 필드(static, 같은 타입)를 먼저 보고, 없으면 companion 의 (Context) -> 관리자 함수로 만든다. */
    private fun findTtsManagerInstance(ttsManagerClass: Class<*>, applicationContext: Context): Any? {
        val singletonField = ttsManagerClass.declaredFields.firstOrNull { field ->
            Modifier.isStatic(field.modifiers) && field.type == ttsManagerClass
        }
        singletonField?.let { field ->
            field.isAccessible = true
            field.get(null)?.let { return it }
        }
        for (companionField in ttsManagerClass.declaredFields) {
            if (!Modifier.isStatic(companionField.modifiers) || companionField.type == ttsManagerClass) continue
            val factoryMethod = companionField.type.declaredMethods.firstOrNull { method ->
                method.returnType == ttsManagerClass &&
                    method.parameterTypes.size == 1 &&
                    method.parameterTypes[0] == Context::class.java
            } ?: continue
            companionField.isAccessible = true
            val companionInstance = companionField.get(null) ?: continue
            factoryMethod.isAccessible = true
            return factoryMethod.invoke(companionInstance, applicationContext)
        }
        return null
    }

    private fun findInstanceFieldByType(ownerClass: Class<*>, fieldType: Class<*>): Field? =
        ownerClass.declaredFields
            .firstOrNull { !Modifier.isStatic(it.modifiers) && it.type == fieldType }
            ?.apply { isAccessible = true }

    private fun findInstanceFieldByTypeName(ownerClass: Class<*>, fieldTypeName: String): Field? =
        ownerClass.declaredFields
            .firstOrNull { !Modifier.isStatic(it.modifiers) && it.type.name == fieldTypeName }
            ?.apply { isAccessible = true }

    /** media3 를 직접 의존하지 않도록 Player.Listener 를 Proxy 로 구현해 onIsPlayingChanged 만 받는다. */
    private fun addIsPlayingListener(player: Any) {
        val playerClass = Class.forName(PLAYER_CLASS_NAME)
        val listenerClass = Class.forName(PLAYER_LISTENER_CLASS_NAME)
        val isPlayingListener = Proxy.newProxyInstance(
            listenerClass.classLoader,
            arrayOf(listenerClass)
        ) { proxy, method, arguments ->
            when (method.name) {
                "onIsPlayingChanged" -> {
                    if (arguments?.getOrNull(0) == true) releaseFocusIfMuted()
                    null
                }
                "equals"   -> proxy === arguments?.getOrNull(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "TmapVoiceDuckingGuard"
                else       -> null   // Player.Listener 의 나머지 콜백은 모두 반환값 없음
            }
        }
        playerClass.getMethod("addListener", listenerClass).invoke(player, isPlayingListener)
    }

    /** 음소거 중 안내 재생이 시작되면, SDK 가 요청한 "다른 앱 소리 줄이기" 포커스를 바로 돌려준다. */
    private fun releaseFocusIfMuted() {
        if (!isVoiceMuted) return
        val audioManager = sdkAudioManager ?: return
        val focusRequest = sdkFocusRequest ?: return
        try {
            audioManager.abandonAudioFocusRequest(focusRequest)
            if (!isFirstReleaseLogged) {
                isFirstReleaseLogged = true
                BridgeLog.d("[오디오] 음소거 중 Tmap 안내 재생 → 다른 앱 소리 줄이기 해제 (이후 같은 동작은 기록 생략)")
            }
        } catch (error: Throwable) {
            logFailureOnce("포커스 해제 실패: ${error.message}")
        }
    }

    private fun logFailureOnce(reason: String) {
        if (isFailureLogged) return
        isFailureLogged = true
        BridgeLog.d("[오디오] Tmap 음성 덕킹 방지를 적용하지 못함 ($reason) — SDK 버전이 바뀌었을 수 있음")
    }
}
