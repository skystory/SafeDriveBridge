package com.optech.safedrivebridge

import org.junit.Assert.assertEquals
import org.junit.Test

/** 단속카메라와 과속방지턱이 함께 오면 단속카메라가 1차 (OPTECH 수신부는 1차만 감속에 씀) */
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

    @Test
    fun bumpAlone_staysFirst() {
        val (first, second) = SdiPriority.prioritizeCameraOverSpeedBump(speedBump, SdiSlot.EMPTY)
        assertEquals(speedBump, first)
        assertEquals(SdiSlot.EMPTY, second)
    }
}
