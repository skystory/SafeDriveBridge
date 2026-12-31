package com.optech.safedrivebridge

/** OPTECH 로 보낼 안전정보 한 칸 (1차 = nSdi*, 2차 = nSdiPlus*) */
data class SdiSlot(
    val type: Int = -1,
    val speedLimit: Int = -1,
    val dist: Int = -1,
    val blockType: Int = -1,
    val blockSpeed: Int = -1,
    val blockDist: Int = -1
) {
    companion object {
        val EMPTY = SdiSlot()
    }
}

/**
 * OPTECH 수신부(road_speed_limiter.py)는 1차(nSdiType)만 보고 감속한다.
 *  - 1차가 단속카메라(0,1,2,3,4,8 + 제한속도)면 카메라로 감속하고 2차는 보지 않는다.
 *  - 1차가 이동식(7)이면 카메라 분기로 들어간 뒤 값을 지워 버려서, 2차의 방지턱·카메라까지 무시된다.
 *  - 1차가 방지턱(22)이면 방지턱으로 감속하고 2차 카메라는 보지 않는다.
 * Tmap 은 가까운 것을 1차로 주므로 위 경우 뒤에 있는 감속 대상이 빠진다. 그래서
 *  1. 1차가 방지턱이고 2차가 단속카메라 → 둘을 바꾼다. (카메라 우선)
 *  2. 1차가 감속 대상이 아니고(없음·이동식·기타 안내) 2차가 단속카메라나 방지턱 → 둘을 바꾼다.
 */
object SdiPriority {
    const val SDI_TYPE_SPEED_BUMP = 22
    private const val SDI_TYPE_FIXED_CAMERA = 1
    private const val SDI_TYPE_SECTION_ONGOING = 4
    private const val SDI_TYPE_MOBILE_CAMERA = 7

    /** 수신부가 감속에 쓰는 단속카메라 종류 (7 이동식은 수신부가 지워 버려서 뺀다) */
    private val ENFORCEMENT_CAMERA_TYPES = setOf(0, 1, 2, 3, 4, 8)

    fun isEnforcementCamera(slot: SdiSlot): Boolean =
        slot.type in ENFORCEMENT_CAMERA_TYPES && slot.speedLimit > 0 && slot.dist > 0

    /** 거리를 아는 과속방지턱 (수신부가 35km/h 감속에 씀) */
    fun isKnownDistanceSpeedBump(slot: SdiSlot): Boolean =
        slot.type == SDI_TYPE_SPEED_BUMP && slot.dist > 0

    /** 수신부가 1차로 받았을 때 실제로 감속하는 안전정보인지 */
    fun isDecelerationTarget(slot: SdiSlot): Boolean =
        isEnforcementCamera(slot) || isKnownDistanceSpeedBump(slot)

    /**
     * 설정 "이동식 카메라도 감속": 수신부는 이동식(7)으로는 감속하지 않으므로 고정식(1)으로 바꾼다.
     *  - 제한속도와 거리를 아는 것만 바꾼다.
     *  - 구간단속 중(4)이고 구간 제한속도가 이동식과 같거나 낮으면 1차 이동식은 그대로 둔다.
     *    바꾸면 이동식이 1차가 되어, 지나갈 때까지 구간단속 속도 유지가 풀린다. (수신부는 1차만 봄)
     * @return (1차, 2차)
     */
    fun convertMobileCameras(first: SdiSlot, second: SdiSlot): Pair<SdiSlot, SdiSlot> {
        val isSectionAlreadyLimiting = second.type == SDI_TYPE_SECTION_ONGOING &&
            isEnforcementCamera(second) && second.speedLimit <= first.speedLimit
        val convertedFirst = if (isSectionAlreadyLimiting) first else asFixedCameraIfMobile(first)
        return convertedFirst to asFixedCameraIfMobile(second)
    }

    private fun asFixedCameraIfMobile(slot: SdiSlot): SdiSlot =
        if (slot.type == SDI_TYPE_MOBILE_CAMERA && slot.speedLimit > 0 && slot.dist > 0) {
            slot.copy(type = SDI_TYPE_FIXED_CAMERA)
        } else {
            slot
        }

    /** @return (1차, 2차) */
    fun prioritizeCameraOverSpeedBump(first: SdiSlot, second: SdiSlot): Pair<SdiSlot, SdiSlot> {
        val shouldSwap = when {
            isEnforcementCamera(first)      -> false
            isKnownDistanceSpeedBump(first) -> isEnforcementCamera(second)
            else                            -> isDecelerationTarget(second)
        }
        return if (shouldSwap) second to first else first to second
    }
}
