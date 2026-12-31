package com.optech.safedrivebridge

import org.junit.Assert.assertEquals
import org.junit.Test

/** OPTECH 수신부는 1차만 감속에 쓰므로, 감속 대상(단속카메라 > 방지턱)이 1차로 가야 한다 */
class SdiPriorityTest {
    private val speedBump = SdiSlot(type = 22, speedLimit = -1, dist = 80)
    private val fixedCamera = SdiSlot(type = 1, speedLimit = 50, dist = 300)

    @Test
    fun bumpFirstCameraSecond_cameraGoesFirst() {
        val (first, second) = SdiPriority.prioritizeCameraOverSpeedBump(speedBump, fixedCamera)
        assertEquals(fixedCamera, first)
        assertEquals(speedBump, second)
    }

    @Test
    fun cameraFirstBumpSecond_staysAsIs() {
        val (first, second) = SdiPriority.prioritizeCameraOverSpeedBump(fixedCamera, speedBump)
        assertEquals(fixedCamera, first)
        assertEquals(speedBump, second)
    }

    @Test
    fun sectionCameraKeepsItsBlockInfoWhenMovedUp() {
        val sectionStart = SdiSlot(type = 2, speedLimit = 80, dist = 500, blockType = 1, blockSpeed = 80, blockDist = 3000)
        val (first, _) = SdiPriority.prioritizeCameraOverSpeedBump(speedBump, sectionStart)
        assertEquals(sectionStart, first)
    }

    @Test
    fun mobileCameraOrNoSpeedLimit_doesNotJumpAheadOfBump() {
        val mobileCamera = SdiSlot(type = 7, speedLimit = 60, dist = 300)
        val cameraWithoutLimit = SdiSlot(type = 1, speedLimit = -1, dist = 300)
        assertEquals(speedBump, SdiPriority.prioritizeCameraOverSpeedBump(speedBump, mobileCamera).first)
        assertEquals(speedBump, SdiPriority.prioritizeCameraOverSpeedBump(speedBump, cameraWithoutLimit).first)
    }

    /** 1차 이동식(7)은 수신부가 지워 버려 2차 방지턱까지 무시되므로, 방지턱을 1차로 올린다 */
    @Test
    fun mobileCameraFirstBumpSecond_bumpGoesFirst() {
        val mobileCamera = SdiSlot(type = 7, speedLimit = 60, dist = 120)
        val (first, second) = SdiPriority.prioritizeCameraOverSpeedBump(mobileCamera, speedBump)
        assertEquals(speedBump, first)
        assertEquals(mobileCamera, second)
    }

    /** 1차가 비었거나(앱이 뺀 경우) 감속 대상이 아닌 안내면 2차 단속카메라를 1차로 올린다 */
    @Test
    fun emptyOrNonDecelerationFirst_cameraGoesFirst() {
        val schoolZone = SdiSlot(type = 20, speedLimit = 30, dist = 100)
        assertEquals(fixedCamera, SdiPriority.prioritizeCameraOverSpeedBump(SdiSlot.EMPTY, fixedCamera).first)
        assertEquals(fixedCamera, SdiPriority.prioritizeCameraOverSpeedBump(schoolZone, fixedCamera).first)
    }

    @Test
    fun mobileCameraBoth_staysAsIs() {
        val firstMobile = SdiSlot(type = 7, speedLimit = 60, dist = 120)
        val secondMobile = SdiSlot(type = 7, speedLimit = 60, dist = 600)
        assertEquals(firstMobile, SdiPriority.prioritizeCameraOverSpeedBump(firstMobile, secondMobile).first)
    }

    @Test
    fun bumpAlone_staysFirst() {
        val (first, second) = SdiPriority.prioritizeCameraOverSpeedBump(speedBump, SdiSlot.EMPTY)
        assertEquals(speedBump, first)
        assertEquals(SdiSlot.EMPTY, second)
    }

    /** 설정 "이동식 카메라도 감속": 수신부가 감속하는 고정식(1)으로 바꿔 1차로 보낸다 */
    @Test
    fun mobileCameraDecel_convertsToFixedCamera() {
        val mobileCamera = SdiSlot(type = 7, speedLimit = 90, dist = 500)
        val (first, second) = SdiPriority.convertMobileCameras(mobileCamera, SdiSlot.EMPTY)
        assertEquals(mobileCamera.copy(type = 1), first)
        assertEquals(SdiSlot.EMPTY, second)
        val (_, convertedSecond) = SdiPriority.convertMobileCameras(speedBump, mobileCamera)
        assertEquals(1, convertedSecond.type)
    }

    @Test
    fun mobileCameraDecel_keepsUnknownLimitOrDistance() {
        val mobileWithoutLimit = SdiSlot(type = 7, speedLimit = 0, dist = 500)
        val mobileWithoutDist = SdiSlot(type = 7, speedLimit = 90, dist = -1)
        assertEquals(mobileWithoutLimit, SdiPriority.convertMobileCameras(mobileWithoutLimit, SdiSlot.EMPTY).first)
        assertEquals(mobileWithoutDist, SdiPriority.convertMobileCameras(mobileWithoutDist, SdiSlot.EMPTY).first)
    }

    /** 구간단속 중에는 구간 속도 유지가 풀리지 않게 구간단속이 1차로 남아야 한다. 이동식 제한이 더 낮으면 이동식이 먼저 */
    @Test
    fun mobileCameraDecel_doesNotReleaseSectionControl() {
        val sectionOngoing = SdiSlot(type = 4, speedLimit = 90, dist = 8183, blockType = 2, blockSpeed = 90, blockDist = 8183)
        fun primaryWith(mobileLimit: Int): SdiSlot {
            val mobileCamera = SdiSlot(type = 7, speedLimit = mobileLimit, dist = 977)
            val (first, second) = SdiPriority.convertMobileCameras(mobileCamera, sectionOngoing)
            return SdiPriority.prioritizeCameraOverSpeedBump(first, second).first
        }
        assertEquals(sectionOngoing, primaryWith(mobileLimit = 90))
        assertEquals(1, primaryWith(mobileLimit = 80).type)
    }
}
