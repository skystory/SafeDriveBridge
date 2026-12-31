package com.optech.safedrivebridge

/**
 * 매초 거의 같은 내용이 반복되는 상세 로그를 줄인다.
 * 내용(contentKey)이 바뀌면 바로 남기고, 그대로면 repeatIntervalMs 마다 한 번만 남긴다.
 */
class VerboseLogThrottle {
    private var lastContentKey: String? = null
    private var lastLoggedMs: Long = 0L

    fun shouldLog(contentKey: String, nowMs: Long, repeatIntervalMs: Long): Boolean {
        val isRepeatDue = nowMs - lastLoggedMs !in 0 until repeatIntervalMs
        if (contentKey == lastContentKey && !isRepeatDue) return false
        lastContentKey = contentKey
        lastLoggedMs = nowMs
        return true
    }

    fun reset() {
        lastContentKey = null
        lastLoggedMs = 0L
    }

    companion object {
        /** 달리면 계속 바뀌는 값 (거리·남은 시간·평균 속도·패킷 번호). 이것만 바뀐 것은 같은 내용으로 본다 */
        private val CHANGING_JSON_VALUE = Regex(
            "\"(carrotIndex|nSdiDist|nSdiPlusDist|nSdiBlockDist|nSdiBlockTime|nSdiBlockAverageSpeed|nTBTDist)\":-?\\d+"
        )

        /** JSON 에서 계속 바뀌는 값을 뺀 비교용 글자 */
        fun jsonContentKey(jsonText: String): String = CHANGING_JSON_VALUE.replace(jsonText, "")
    }
}
