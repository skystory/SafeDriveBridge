package com.optech.safedrivebridge

import android.util.Base64

/**
 * 앱에 숨겨 둔 기본 Tmap App Key 를 되돌려 온다.
 *  - 키는 local.properties 의 tmap.default.key 에서 빌드할 때만 읽어, XOR 로 섞은 뒤 Base64 로
 *    BuildConfig.TMAP_DEFAULT_KEY_ENC 에 넣는다. (소스·git 에는 키가 없고, APK 문자열을 뒤져도 평문으로 보이지 않는다.
 *    완전한 보호는 아니며 추출을 늦추는 수준)
 *  - 키 없이 빌드하면(배포용 오픈소스 등) 빈 문자열을 돌려주고, 앱은 개인 키 입력을 받는다.
 */
object DefaultTmapKey {
    /** 한 번 되돌려 둔 기본 키 (없으면 빈 문자열) */
    val value: String by lazy { decodeBuiltInKey() }

    /** build.gradle.kts 의 tmapKeyXorPad 와 반드시 같아야 한다 */
    private val xorPad = intArrayOf(
        0x4B, 0x7A, 0x19, 0x2C, 0x5E, 0x33, 0x61, 0x08,
        0x74, 0x1D, 0x46, 0x2F, 0x53, 0x6A, 0x11, 0x3C
    )

    private fun decodeBuiltInKey(): String {
        val encodedKey = BuildConfig.TMAP_DEFAULT_KEY_ENC
        if (encodedKey.isEmpty()) return ""
        return try {
            val encodedBytes = Base64.decode(encodedKey, Base64.DEFAULT)
            val keyBytes = ByteArray(encodedBytes.size) { byteIndex ->
                (encodedBytes[byteIndex].toInt() xor xorPad[byteIndex % xorPad.size]).toByte()
            }
            String(keyBytes, Charsets.US_ASCII)
        } catch (_: Throwable) {
            ""
        }
    }
}
