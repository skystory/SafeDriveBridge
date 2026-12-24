package com.optech.safedrivebridge

/**
 * OPTECH 도로명에 붙일 터널·지하차도 표시를 정한다.
 *
 * Tmap gpsState 는 지하차도 입구·출구에서 2 → 4 → 2 처럼 1초 만에 바뀌는 일이 많아
 * 그대로 쓰면 OPTECH 화면의 "[지하차도]" 가 깜빡이거나 거의 보이지 않는다.
 * 그래서 마지막으로 터널·지하차도가 감지된 뒤 holdMs 동안은 표시를 유지한다.
 */
class RoadAreaTagTracker(private val holdMs: Long = HOLD_MS) {

    private var heldTag: String? = null
    private var lastSeenMs: Long = 0L

    /** @return 지금 붙일 표시 ("[터널]" / "[지하차도]"), 없으면 null */
    fun update(gpsState: Int?, nowMs: Long): String? {
        val currentTag = TmapDataExtractor.roadAreaTag(gpsState)
        if (currentTag != null) {
            heldTag = currentTag
            lastSeenMs = nowMs
            return currentTag
        }
        if (heldTag != null && nowMs - lastSeenMs < holdMs) return heldTag
        heldTag = null
        return null
    }

    fun reset() {
        heldTag = null
        lastSeenMs = 0L
    }

    companion object {
        const val HOLD_MS = 3_000L
    }
}
