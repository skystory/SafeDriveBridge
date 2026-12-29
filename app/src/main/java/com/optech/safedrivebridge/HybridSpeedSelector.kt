package com.optech.safedrivebridge

import kotlin.math.abs

/**
 * 카메라 거리 보정·제한속도 판단에 쓸 차 속도 고르기 (Tmap 속도 + 차량 차속 하이브리드).
 *  1. Tmap 속도가 있고 차량 차속과 차이가 작으면 → Tmap 속도
 *  2. Tmap 속도가 없으면 → 차량 차속 (없으면 폰 GPS 속도)
 *  3. Tmap 속도와 차량 차속이 correctionStartDiffKph(10km/h) 이상 차이 나면 → 차량 차속으로 보정
 *     (차이가 correctionEndDiffKph(7km/h) 이하로 줄면 다시 Tmap. 경계에서 몇 초마다 바뀌지 않게)
 * 차량 차속은 SafeDriveCarSender 에서 받은 최근 값만 쓴다 (받기를 껐거나 끊기면 null).
 */
class HybridSpeedSelector(
    private val correctionStartDiffKph: Double = CORRECTION_START_DIFF_KPH,
    private val correctionEndDiffKph: Double = CORRECTION_END_DIFF_KPH
) {
    enum class SpeedSource(val label: String, val usesCarSpeed: Boolean) {
        TMAP("Tmap", usesCarSpeed = false),
        CAR_NO_TMAP_SPEED("차량(Tmap 속도 없음)", usesCarSpeed = true),
        CAR_CORRECTION("차량(Tmap 과 차이 큼)", usesCarSpeed = true),
        PHONE_GPS("폰 GPS", usesCarSpeed = false),
        NONE("없음", usesCarSpeed = false);

        /** 로그에서 같은 것으로 보는 묶음 이름 (차량 두 가지는 같은 차속을 쓰므로 "차량" 하나로 본다) */
        val logGroupName: String
            get() = if (usesCarSpeed) CAR_LOG_GROUP_NAME else label
    }

    /** @param speedKph 고른 속도 (없으면 null) */
    data class Selection(val speedKph: Double?, val source: SpeedSource)

    /**
     * 차이가 커서 차량 차속으로 보정하는 중인지.
     * 차속이나 Tmap 속도가 한 번 빠져도 지우지 않는다 (잠깐 빠졌다 돌아왔을 때 경계 판단이 흔들리지 않게).
     */
    private var isCorrectingWithCarSpeed = false

    fun select(tmapSpeedKph: Int?, carSpeedKph: Double?, phoneGpsSpeedKph: Double?): Selection {
        if (carSpeedKph == null) {
            return when {
                tmapSpeedKph != null     -> Selection(tmapSpeedKph.toDouble(), SpeedSource.TMAP)
                phoneGpsSpeedKph != null -> Selection(phoneGpsSpeedKph, SpeedSource.PHONE_GPS)
                else                     -> Selection(null, SpeedSource.NONE)
            }
        }
        if (tmapSpeedKph == null) {
            return Selection(carSpeedKph, SpeedSource.CAR_NO_TMAP_SPEED)
        }
        val speedDiffKph = abs(tmapSpeedKph - carSpeedKph)
        isCorrectingWithCarSpeed = if (isCorrectingWithCarSpeed) {
            speedDiffKph > correctionEndDiffKph
        } else {
            speedDiffKph >= correctionStartDiffKph
        }
        return if (isCorrectingWithCarSpeed) {
            Selection(carSpeedKph, SpeedSource.CAR_CORRECTION)
        } else {
            Selection(tmapSpeedKph.toDouble(), SpeedSource.TMAP)
        }
    }

    fun reset() {
        isCorrectingWithCarSpeed = false
    }

    companion object {
        /** Tmap 속도와 차량 차속이 이만큼 차이 나면 차량 차속으로 보정 시작 */
        const val CORRECTION_START_DIFF_KPH = 10.0
        /** 보정 중 차이가 이만큼 이하로 줄면 다시 Tmap 속도 */
        const val CORRECTION_END_DIFF_KPH = 7.0
        private const val CAR_LOG_GROUP_NAME = "차량"
    }
}
