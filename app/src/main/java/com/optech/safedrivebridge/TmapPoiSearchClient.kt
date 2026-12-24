package com.optech.safedrivebridge

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** App Key 연동 테스트 결과 */
sealed class AppKeyCheckResult {
    /** 키 사용 가능 (장소검색 API 호출 성공) */
    object Usable : AppKeyCheckResult()
    /** 키가 틀렸거나, 이 키에 장소검색 권한이 없음 */
    data class Rejected(val httpCode: Int, val serverMessage: String) : AppKeyCheckResult()
    /** 네트워크 오류 등으로 확인하지 못함 */
    data class Unreachable(val reason: String) : AppKeyCheckResult()
}

/**
 * TMAP 장소(POI) 통합 검색 REST API.
 *   GET https://apis.openapi.sk.com/tmap/pois?version=1&searchKeyword=...
 *   Header appKey: Tmap App Key (앱에서 쓰는 키와 같은 키)
 * 설정 화면의 'App Key 연동 테스트'에만 쓴다. (길찾기 기능은 제거됨)
 * 네트워크 호출이므로 반드시 IO 스레드에서 부른다.
 */
object TmapPoiSearchClient {
    private const val POI_SEARCH_URL = "https://apis.openapi.sk.com/tmap/pois"
    private const val KEY_CHECK_KEYWORD = "서울역"

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    /**
     * App Key 연동 테스트: 장소검색을 1건만 요청해서 키가 받아들여지는지 본다.
     * (안전운전용 Tmap SDK 인증은 앱에서 '시작'할 때 따로 확인된다)
     */
    fun checkAppKey(appKey: String): AppKeyCheckResult {
        val checkUrl = POI_SEARCH_URL.toHttpUrl().newBuilder()
            .addQueryParameter("version", "1")
            .addQueryParameter("format", "json")
            .addQueryParameter("searchKeyword", KEY_CHECK_KEYWORD)
            .addQueryParameter("count", "1")
            .build()
        val checkRequest = Request.Builder()
            .url(checkUrl)
            .header("appKey", appKey)
            .header("Accept", "application/json")
            .get()
            .build()

        return try {
            httpClient.newCall(checkRequest).execute().use { checkResponse ->
                if (checkResponse.isSuccessful) {
                    AppKeyCheckResult.Usable
                } else {
                    val errorBody = checkResponse.body?.string().orEmpty()
                    BridgeLog.d("[키확인] 거부 HTTP ${checkResponse.code}: ${errorBody.take(200)}")
                    AppKeyCheckResult.Rejected(checkResponse.code, parseServerErrorMessage(errorBody))
                }
            }
        } catch (e: IOException) {
            AppKeyCheckResult.Unreachable(e.message ?: e.javaClass.simpleName)
        }
    }

    /** TMAP 오류 응답 {"error":{"code":"...","message":"..."}} 에서 메시지만 꺼낸다 */
    private fun parseServerErrorMessage(errorBody: String): String {
        return try {
            val errorJson = JSONObject(errorBody).optJSONObject("error")
            listOf(errorJson?.optString("code").orEmpty(), errorJson?.optString("message").orEmpty())
                .filter { it.isNotBlank() }
                .joinToString(" - ")
        } catch (_: Exception) {
            ""
        }
    }

}
