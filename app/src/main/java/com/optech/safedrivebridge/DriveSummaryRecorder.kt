package com.optech.safedrivebridge

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 송신을 시작해서 끝낼 때까지 한 번의 주행 요약 */
data class DriveSummary(
    /** 처음 움직인 시각 / 마지막으로 움직인 시각 (System.currentTimeMillis) */
    val departedAtMs: Long,
    val arrivedAtMs: Long,
    val distanceM: Double,
    val maxSpeedKph: Double,
    val optechLossStats: OptechLinkMonitor.LossStats,
    val tmapGapCount: Int,
    val longestTmapGapMs: Long,
    val carGpsFeedMs: Long,
    val passedCameraCount: Int
) {
    /** 설정 → 로그의 "최근 주행 요약"에 보이는 글 (빈 줄은 BridgePrefs 가 저장할 때 뺀다: 빈 줄로 주행을 나눔) */
    fun toDisplayText(zoneId: ZoneId = ZoneId.systemDefault()): String {
        val departedText = DEPARTED_FORMAT.format(Instant.ofEpochMilli(departedAtMs).atZone(zoneId))
        val arrivedText = ARRIVED_FORMAT.format(Instant.ofEpochMilli(arrivedAtMs).atZone(zoneId))
        val distanceText = String.format(Locale.US, "%.1fkm", distanceM / 1000.0)
        val optechText = if (optechLossStats.lossCount == 0) {
            "OPTECH 끊김 없음"
        } else {
            val movingLossText = if (optechLossStats.movingLossMs >= 1_000L) {
                ", 이동 중 ${formatDuration(optechLossStats.movingLossMs)}"
            } else {
                ""
            }
            "OPTECH 끊김 ${optechLossStats.lossCount}번 (최장 ${formatDuration(optechLossStats.longestLossMs)}$movingLossText)"
        }
        val tmapText = if (tmapGapCount == 0) {
            "Tmap 끊김 없음"
        } else {
            "Tmap 끊김 ${tmapGapCount}번 (최장 ${formatDuration(longestTmapGapMs)})"
        }
        val carGpsText = if (carGpsFeedMs >= 1_000L) " · 차량 GPS 보조 ${formatDuration(carGpsFeedMs)}" else ""
        return "$departedText ~ $arrivedText · ${formatDuration(arrivedAtMs - departedAtMs)} · $distanceText · " +
            "최고 ${maxSpeedKph.toInt()}km/h\n" +
            "$optechText · $tmapText\n" +
            "지나간 단속 카메라 ${passedCameraCount}개$carGpsText"
    }

    companion object {
        private val DEPARTED_FORMAT = DateTimeFormatter.ofPattern("M/d HH:mm", Locale.KOREA)
        private val ARRIVED_FORMAT = DateTimeFormatter.ofPattern("HH:mm", Locale.KOREA)

        /** 예: 45초 / 3분 8초 / 1시간 5분 */
        fun formatDuration(durationMs: Long): String {
            val totalSeconds = (durationMs / 1000).coerceAtLeast(0L)
            val hours = totalSeconds / 3600
            val minutes = totalSeconds % 3600 / 60
            val seconds = totalSeconds % 60
            return when {
                hours > 0   -> "${hours}시간 ${minutes}분"
                minutes > 0 -> if (seconds > 0) "${minutes}분 ${seconds}초" else "${minutes}분"
                else        -> "${seconds}초"
            }
        }
    }
}

/** 주행 중 값을 모아 끝날 때 DriveSummary 를 만든다. (송신 루프와 메인 스레드에서 부르므로 잠근다) */
class DriveSummaryRecorder {
    private var lastTickMs: Long = 0L
    private var departedAtMs: Long = 0L
    private var arrivedAtMs: Long = 0L
    private var movingMs: Long = 0L
    private var distanceM: Double = 0.0
    private var maxSpeedKph: Double = 0.0
    private var tmapGapCount: Int = 0
    private var longestTmapGapMs: Long = 0L
    private var carGpsFeedMs: Long = 0L

    /** 송신 루프에서 주기적으로 부른다 */
    @Synchronized
    fun tick(nowMs: Long, vehicleSpeedKph: Double?, isFeedingCarGps: Boolean) {
        val elapsedMs = if (lastTickMs == 0L) 0L else (nowMs - lastTickMs).coerceIn(0L, MAX_TICK_GAP_MS)
        lastTickMs = nowMs
        if (isFeedingCarGps) carGpsFeedMs += elapsedMs
        if (vehicleSpeedKph == null) return
        distanceM += vehicleSpeedKph / 3.6 * elapsedMs / 1000.0
        if (vehicleSpeedKph < OptechLinkMonitor.MOVING_SPEED_KPH) return
        maxSpeedKph = maxOf(maxSpeedKph, vehicleSpeedKph)
        movingMs += elapsedMs
        if (departedAtMs == 0L) departedAtMs = nowMs
        arrivedAtMs = nowMs
    }

    /** Tmap 데이터가 눈에 띄게 끊겼다 다시 들어왔을 때 */
    @Synchronized
    fun recordTmapGap(tmapGapMs: Long) {
        tmapGapCount++
        longestTmapGapMs = maxOf(longestTmapGapMs, tmapGapMs)
    }

    /** @return 움직인 시간이 MIN_MOVING_MS 보다 짧으면(집에서 켜 본 경우 등) null */
    @Synchronized
    fun finish(optechLossStats: OptechLinkMonitor.LossStats, passedCameraCount: Int): DriveSummary? {
        if (movingMs < MIN_MOVING_MS) return null
        return DriveSummary(
            departedAtMs      = departedAtMs,
            arrivedAtMs       = arrivedAtMs,
            distanceM         = distanceM,
            maxSpeedKph       = maxSpeedKph,
            optechLossStats   = optechLossStats,
            tmapGapCount      = tmapGapCount,
            longestTmapGapMs  = longestTmapGapMs,
            carGpsFeedMs      = carGpsFeedMs,
            passedCameraCount = passedCameraCount
        )
    }

    companion object {
        /** 10km/h 이상으로 움직인 시간이 이보다 짧으면 주행으로 남기지 않는다 */
        const val MIN_MOVING_MS = 60_000L
        private const val MAX_TICK_GAP_MS = 3_000L
    }
}
