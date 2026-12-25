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
 * 단속카메라와 과속방지턱이 함께 오면 단속카메라를 1차로 보낸다.
 *
 * OPTECH 수신부(road_speed_limiter.py)는 1차(nSdiType)가 단속카메라면 카메라로 감속하고,
 * 1차가 방지턱이면 방지턱으로 감속하며 2차(nSdiPlus)의 카메라는 보지 않는다.
 * Tmap 은 가까운 것을 1차로 주므로, 방지턱 뒤에 카메라가 있으면 카메라 감속이 빠진다.
 * → 1차가 방지턱이고 2차가 단속카메라면 둘을 바꾼다. (수신부는 카메라가 1차일 때 방지턱을 무시함)
 */
object SdiPriority {
    const val SDI_TYPE_SPEED_BUMP = 22

    /** 수신부가 감속에 쓰는 단속카메라 종류 (7 이동식은 수신부가 무시해서 뺀다) */
    private val ENFORCEMENT_CAMERA_TYPES = setOf(0, 1, 2, 3, 4, 8)

    fun isEnforcementCamera(slot: SdiSlot): Boolean =
        slot.type in ENFORCEMENT_CAMERA_TYPES && slot.speedLimit > 0 && slot.dist > 0

    /** @return (1차, 2차) */
    fun prioritizeCameraOverSpeedBump(first: SdiSlot, second: SdiSlot): Pair<SdiSlot, SdiSlot> {
        val shouldSwap = first.type == SDI_TYPE_SPEED_BUMP && isEnforcementCamera(second)
        return if (shouldSwap) second to first else first to second
    }
}
