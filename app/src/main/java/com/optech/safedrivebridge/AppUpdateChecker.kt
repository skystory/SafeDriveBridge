package com.optech.safedrivebridge

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** GitHub 최신 릴리스 정보 */
data class LatestRelease(
    /** "v" 를 뗀 버전 (예: 1.0.2) */
    val versionName: String,
    /** 릴리스 태그 (예: v1.0.2) */
    val tagName: String,
    /** 릴리스 설명 (변경 내용) */
    val releaseNotes: String,
    val apkFileName: String,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long
)

/**
 * GitHub 릴리스(skystory/SafeDriveBridge)의 최신 버전을 확인한다.
 * 저장소가 공개라 토큰 없이 조회된다. (비로그인 조회 한도: 시간당 60회 — 앱 실행 때 한 번이면 충분)
 */
object AppUpdateChecker {

    private const val LATEST_RELEASE_API_URL =
        "https://api.github.com/repos/skystory/SafeDriveBridge/releases/latest"
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 5_000

    /** 최신 릴리스 조회 (네트워크 호출 — 메인 스레드에서 부르지 말 것). 실패하면 null */
    fun fetchLatestRelease(): LatestRelease? {
        val connection = (URL(LATEST_RELEASE_API_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "SafeDriveBridge-Android")
        }
        return try {
            val responseCode = connection.responseCode
            if (responseCode != HttpURLConnection.HTTP_OK) {
                BridgeLog.d("[업데이트] 최신 릴리스 조회 실패: HTTP $responseCode")
                return null
            }
            val responseJson = connection.inputStream.bufferedReader().use { it.readText() }
            parseLatestRelease(responseJson)
        } catch (e: Exception) {
            BridgeLog.d("[업데이트] 최신 릴리스 조회 실패: ${e.message}")
            null
        } finally {
            connection.disconnect()
        }
    }

    /** GitHub releases/latest 응답에서 버전과 첨부된 APK 를 꺼낸다. APK 가 없으면 null */
    fun parseLatestRelease(responseJson: String): LatestRelease? {
        val releaseJson = JSONObject(responseJson)
        val tagName = releaseJson.optString("tag_name").trim()
        if (tagName.isEmpty()) return null

        val assetArray = releaseJson.optJSONArray("assets") ?: return null
        for (assetIndex in 0 until assetArray.length()) {
            val assetJson = assetArray.getJSONObject(assetIndex)
            val assetFileName = assetJson.optString("name")
            if (!assetFileName.endsWith(".apk", ignoreCase = true)) continue
            return LatestRelease(
                versionName = normalizeVersion(tagName),
                tagName = tagName,
                releaseNotes = releaseJson.optString("body").trim(),
                apkFileName = assetFileName,
                apkDownloadUrl = assetJson.optString("browser_download_url"),
                apkSizeBytes = assetJson.optLong("size", 0L)
            )
        }
        return null
    }

    /** 배포 스크립트가 릴리스 설명에 넣는 변경 내용 제목 */
    private const val CHANGE_NOTES_HEADER = "변경 내용"

    /**
     * 릴리스 설명에서 "## 변경 내용" 아래 목록만 꺼낸다. (앱 이름·소개 문구는 빼고, 마크다운 # 기호도 뗀다)
     * 변경 내용 제목이 없는 릴리스는 설명 전체를 쓴다.
     */
    fun extractChangeNotes(releaseNotes: String): String {
        val noteLines = releaseNotes.replace("\r\n", "\n").lines()
        val changeHeaderIndex = noteLines.indexOfFirst { noteLine ->
            noteLine.trim().trimStart('#').trim() == CHANGE_NOTES_HEADER
        }
        val changeLines = if (changeHeaderIndex >= 0) noteLines.drop(changeHeaderIndex + 1) else noteLines
        return changeLines
            .map { changeLine -> changeLine.trim().trimStart('#').trim() }
            .filter { changeLine -> changeLine.isNotEmpty() }
            .joinToString("\n")
    }

    /** 앱이 받는 업데이트 APK 파일 이름 (예: SafeDriveBridge-v1.0.5.apk) */
    private val UPDATE_APK_FILE_NAME_REGEX = Regex("^SafeDriveBridge-v(.+)\\.apk$", RegexOption.IGNORE_CASE)

    fun updateApkFileName(versionName: String): String = "SafeDriveBridge-v$versionName.apk"

    /** "SafeDriveBridge-v1.0.5.apk" → "1.0.5". 업데이트 APK 이름이 아니면 null */
    fun versionFromUpdateApkFileName(apkFileName: String): String? =
        UPDATE_APK_FILE_NAME_REGEX.find(apkFileName)?.groupValues?.get(1)

    /** 받아 둔 업데이트 APK 를 지워도 되는지: 지금 설치된 버전과 같거나 낮으면 이미 설치가 끝난 파일 */
    fun isInstalledUpdateApk(apkFileName: String, installedVersion: String): Boolean {
        val apkVersion = versionFromUpdateApkFileName(apkFileName) ?: return false
        return !isNewerVersion(apkVersion, installedVersion)
    }

    /** "v1.0.2" → "1.0.2" */
    fun normalizeVersion(versionText: String): String =
        versionText.trim().removePrefix("v").removePrefix("V")

    /** candidateVersion 이 currentVersion 보다 높은지 (1.0.10 > 1.0.9 처럼 숫자로 비교) */
    fun isNewerVersion(candidateVersion: String, currentVersion: String): Boolean {
        val candidateParts = toVersionNumbers(candidateVersion)
        val currentParts = toVersionNumbers(currentVersion)
        val partCount = maxOf(candidateParts.size, currentParts.size)
        for (partIndex in 0 until partCount) {
            val candidatePart = candidateParts.getOrElse(partIndex) { 0 }
            val currentPart = currentParts.getOrElse(partIndex) { 0 }
            if (candidatePart != currentPart) return candidatePart > currentPart
        }
        return false
    }

    /** "1.0.2-beta" → [1, 0, 2]  (각 자리의 앞쪽 숫자만 사용) */
    private fun toVersionNumbers(versionText: String): List<Int> =
        normalizeVersion(versionText)
            .split(".")
            .map { versionPart -> versionPart.takeWhile { it.isDigit() }.toIntOrNull() ?: 0 }
}
