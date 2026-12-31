package com.optech.safedrivebridge

import android.os.Bundle
import com.google.gson.Gson
import org.json.JSONObject
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Locale

/**
 * RusiWay 의 TmapUISDK.observableEDCData + SDKManager.getRecentRGData() 추출 방식을
 * 기반으로 OPTECH 수신부(road_speed_limiter.py)가 필요로 하는 필드만 추출한다.
 */
class TmapDataExtractor {
    private val gson = Gson()

    private var lastSdiJsonStr: String? = null
    private var lastSdiUpdateMs: Long = 0L
    private var lastSdiPlusJsonStr: String? = null
    private var lastSdiPlusUpdateMs: Long = 0L
    private val roadLimitStabilizer = RoadLimitStabilizer()
    /** 거리 보정 속도: Tmap 속도 + 차량 차속 하이브리드 (차량 데이터 받기를 켰을 때) */
    private val hybridSpeedSelector = HybridSpeedSelector()
    /** [속도] 로그: 마지막으로 기록한 거리 보정 속도 출처 (바뀔 때만 기록) */
    /** [속도] 로그에 마지막으로 남긴 출처 묶음 (Tmap / 차량 / 폰 GPS / 없음). 평소 상태인 Tmap 에서 시작 */
    private var loggedSpeedSourceGroup: String = HybridSpeedSelector.SpeedSource.TMAP.logGroupName
    /** 바뀐 출처 묶음이 SPEED_SOURCE_LOG_HOLD_MS 동안 유지되는지 지켜보는 중인 값 */
    private var pendingSpeedSourceGroup: String? = null
    private var pendingSpeedSourceSinceMs: Long = 0L
    private var lastLoggedPendingLimit: Int = -1
    private var lastLoggedPendingRiseLimit: Int = -1

    // Reflection cache for com.skt.tmap.engine.navigation.SDKManager
    private var sdkManagerCompanion: Any? = null
    private var getInstanceMethod: Method? = null
    private var getRecentRGDataMethod: Method? = null
    private var rgDataRoadLimitField: Field? = null
    private var rgDataGuidePointField: Field? = null
    private var rgDataRoadNameField: Field? = null
    private var guideTurnTypeField: Field? = null
    private var guideDistField: Field? = null
    private var reflectionLookupDone = false
    private var bundleKeysLogged = false

    /** 터널·지하차도에서 도로명이 비어 올 때 대신 쓸 마지막 도로명 */
    private var lastKnownRoadName: String = ""
    /** [상세] 로그용: 마지막으로 기록한 EDC gpsState (-1 = 아직 없음) */
    private var lastLoggedGpsState: Int = -1
    /** [위치] 로그: "Tmap GPS 신호 없음"을 기록한 상태인지 */
    private var isGpsLostLogged = false
    /** [위치] 로그: GPS 신호 없음이 시작된 시각 / 다시 잡히기 시작한 시각 (0 = 아님) */
    private var gpsLostSinceMs: Long = 0L
    private var gpsRecoveredSinceMs: Long = 0L

    /** [카메라] 로그: 마지막으로 기록한 1차 안전정보(OPTECH 로 보낸 값). 종류 -1 = 카메라 없음 */
    private var loggedCameraType: Int = -1
    private var loggedCameraSpeedLimit: Int = -1
    private var lastSentCameraDist: Int = -1
    /** [카메라] 로그: 기록 중인 카메라가 Tmap 2차 정보에서 올라온 것인지 (끝 사유를 2차 기준으로 쓰기 위해) */
    private var isLoggedCameraFromSecondSlot = false
    /** [카메라] 로그: 카메라가 사라졌지만 잠깐 끊긴 것일 수 있어 기록을 미룬 "끝" (없으면 null) */
    private var pendingCameraEnd: PendingCameraEnd? = null

    /** 엔진 RG 데이터(리플렉션) 읽기 실패를 이미 기록했는지 (한 번만) */
    private var isRgReadFailureLogged = false
    /** TBT(stGuidePoint) 필드 조회를 이미 했는지 (못 찾은 필드를 매번 다시 찾지 않게) */
    private var guideFieldLookupDone = false

    /** [상세] 안전정보 원본 JSON 은 거리 말고 다른 값이 바뀔 때만 기록하려고 마지막 기록 내용을 둔다 */
    private var lastVerboseFirstSdiKey: String? = null
    private var lastVerboseSecondSdiKey: String? = null
    /** [상세][Tmap] 한 줄 요약을 바뀔 때만 남기기 위한 것 */
    private val tmapInputLogThrottle = VerboseLogThrottle()

    /** 이번 송신에서 지나간 단속 카메라 수 (주행 요약용, 과속방지턱·구간단속 중간은 제외) */
    @Volatile
    var passedCameraCount: Int = 0
        private set

    /** 터널·지하차도 표시 (짧은 깜빡임을 막으려고 몇 초 유지) */
    private val roadAreaTagTracker = RoadAreaTagTracker()
    /** 로그용: OPTECH 로 보내는 중인 구역 표시 (없으면 null) */
    private var lastSentAreaTag: String? = null

    /** 마지막으로 터널·GPS 끊김·맵매칭 실패가 감지된 시각 (복귀 후에도 잠시 제한속도 하락 보류) */
    private var lastUnreliableLocationMs: Long = 0L

    /**
     * Tmap UI SDK 1.0.0.0163 의 EDC Bundle 키는 SDK 클래스(NavigationFragment$initNavigationController$4)에서
     * 직접 확인한 이름을 쓴다. (공개 문서의 secondSdiInfo / nSdiBlockSertion 표기와 실제 키가 다름)
     *
     * @param decelForRearCam 후면 구간단속(86~89)을 구간단속 타입으로 바꿔 보낼지 (75·76 은 그대로 — 수신부가 직접 처리)
     * @param decelForMobileCam 이동식 단속 카메라를 고정식으로 바꿔 보낼지 (ignoreMobileCam 이면 이미 빠져 영향 없음)
     * @param fallbackSpeedMps Bundle 에 speedInKmPerHour 가 없고 차량 차속도 없을 때 쓸 폰 GPS 속도(m/s)
     * @param carSpeedKph SafeDriveCarSender 에서 받은 최근 차량 차속 km/h (받기를 껐거나 끊겼으면 null)
     */
    fun extract(
        bundle: Bundle,
        ignoreMobileCam: Boolean,
        decelForRearCam: Boolean,
        decelForMobileCam: Boolean,
        fallbackSpeedMps: Double?,
        carSpeedKph: Double? = null
    ): OptechNaviState {
        val now = System.currentTimeMillis()
        logBundleKeysOnce(bundle)
        val rgSnapshot = readEngineRgData()

        // 0. 주행 상태 (Tmap 이 계산한 속도, 터널·GPS·맵매칭)
        val tmapSpeedKph = bundle.readInt("speedInKmPerHour")?.takeIf { it >= 0 }
        // 거리 보정 속도: Tmap 속도가 없거나 차량 차속과 10km/h 이상 차이 나면 차량 차속 (HybridSpeedSelector)
        val speedSelection = hybridSpeedSelector.select(
            tmapSpeedKph     = tmapSpeedKph,
            carSpeedKph      = carSpeedKph,
            phoneGpsSpeedKph = fallbackSpeedMps?.let { it * 3.6 }
        )
        logSpeedSourceChange(speedSelection, tmapSpeedKph, carSpeedKph, now)
        val vehicleSpeedMps = speedSelection.speedKph?.let { it / 3.6 }
        val gpsState = bundle.readInt("gpsState")
        val isTunnel = bundle.readBoolean("isShadeArea") == true ||
            gpsState == GPS_STATE_TUNNEL || gpsState == GPS_STATE_UNDERPASS
        val isGpsLost = bundle.readBoolean("noLocationSignal") == true || gpsState == GPS_STATE_NO_SIGNAL
        // 안전운전(경로 없음)에서는 1(경로 매칭 불가)·3·4(이탈)가 정상적으로 나올 수 있어 0(GPS 신뢰 불가)만 실패로 본다
        val isMapMatchFailed = bundle.readInt("currentMapMatchStatus") == MAP_MATCH_GPS_UNTRUSTED
        logGpsStateChange(gpsState)
        logGpsLostChange(isGpsLost, gpsState, bundle.readBoolean("noLocationSignal"), now)
        if (isTunnel || isGpsLost || isMapMatchFailed) {
            lastUnreliableLocationMs = now
        }
        val isLocationRecovering = lastUnreliableLocationMs > 0L &&
            now - lastUnreliableLocationMs < LOCATION_RECOVERY_HOLD_MS

        // 1. 도로 제한속도 (Tmap 엔진 getRecentRGData().nRoadLimitSpeed)
        //    Bundle 의 limitSpeed 는 ObservableSDIData.getLimitSpeed() = "카메라(SDI) 안내 제한속도"라
        //    도로 제한속도로 쓰면 카메라 값이 도로 값으로 들어간다. 카메라 안내가 없을 때만 예비로 쓴다.
        val firstSdiRaw = bundle.get("firstSDIInfo")
        val isSdiShowing = firstSdiRaw != null || bundle.readBoolean("showSDI") == true
        val bundleLimit = bundle.readInt("limitSpeed") ?: 0
        val candidateLimit = when {
            rgSnapshot.roadLimitSpeed >= 30 -> rgSnapshot.roadLimitSpeed
            !isSdiShowing && bundleLimit >= 30 -> bundleLimit
            else -> -1
        }
        val previousConfirmedLimit = roadLimitStabilizer.confirmedLimit
        val confirmedRoadLimit = roadLimitStabilizer.update(
            candidateLimit  = candidateLimit,
            nowMs           = now,
            tbtTurnType     = rgSnapshot.tbtTurnType,
            tbtDist         = rgSnapshot.tbtDist,
            vehicleSpeedKph = vehicleSpeedMps?.let { it * 3.6 },
            holdDrops       = isLocationRecovering
        )
        logRoadLimitDecision(candidateLimit, previousConfirmedLimit, confirmedRoadLimit)

        // 2. 1차 안전정보 (firstSDIInfo)
        val sdiObj = firstSdiRaw
        if (sdiObj != null) {
            lastSdiJsonStr = sdiInfoToJson(sdiObj)
            lastSdiUpdateMs = now
        } else if (now - lastSdiUpdateMs > SDI_EXPIRE_MS) {
            lastSdiJsonStr = null
        }

        // 이번 이벤트에 SDI 가 없어 이전 값을 재사용하는 경우, 그동안 달린 거리만큼 빼서 보낸다.
        // (안 빼면 수신부가 이미 줄여 둔 거리가 이전 값으로 되돌아감 — RusiWay [TBT보정] 방식)
        val firstSdiAgeMs = if (sdiObj != null) 0L else now - lastSdiUpdateMs
        val firstSdiTraveledM = traveledDistanceM(firstSdiAgeMs, vehicleSpeedMps)

        var sdiType = -1
        var sdiSpeedLimit = -1
        var sdiDist = -1
        var sdiBlockType = -1
        var sdiBlockSpeed = -1
        var sdiBlockDist = -1
        // 로그용: 바꾸기 전 Tmap 원본 종류, 보내지 않기로 한 이유
        var tmapOriginalSdiType = -1
        var firstSdiDropReason: String? = null

        lastSdiJsonStr?.let { raw ->
            try {
                val sdiJson = JSONObject(raw)
                var rawType = sdiJson.optInt("nSdiType", -1)
                var rawSpeed = sdiJson.optInt("nSdiSpeedLimit", -1)
                var rawDist = sdiJson.optInt("nSdiDist", -1)
                val bSection = sdiJson.optBoolean("bSdiBlockSection", false)
                tmapOriginalSdiType = rawType

                rawType = mapRearCameraType(rawType, decelForRearCam)
                if (rawType == 0 && rawSpeed > 0 && rawDist > 0) {
                    rawType = 1
                }
                var blockDist = sdiJson.optInt("nSdiBlockDist", -1)
                if (firstSdiTraveledM > 0) {
                    if (rawDist > 0) {
                        rawDist -= firstSdiTraveledM
                        // 보정 결과 이미 지나쳤으면 보내지 않는다.
                        if (rawDist <= 0) {
                            firstSdiDropReason = "Tmap 새 정보 없이 거리 보정하다 지나감(${firstSdiAgeMs}ms 재사용)"
                            rawType = -1
                            rawSpeed = -1
                            rawDist = -1
                        }
                    }
                    if (blockDist > 0) blockDist = (blockDist - firstSdiTraveledM).coerceAtLeast(1)
                }

                // 거리를 모르는 과속방지턱은 보내지 않는다. (수신부는 받은 거리 그대로 35km/h 감속을 건다)
                if (rawType == SDI_TYPE_SPEED_BUMP && rawDist <= 0) {
                    firstSdiDropReason = "거리를 모르는 과속방지턱이라 안 보냄"
                    rawType = -1
                    rawSpeed = -1
                    rawDist = -1
                }
                if (ignoreMobileCam && rawType == 7) {
                    firstSdiDropReason = "이동식 카메라 제외 설정"
                    rawType = -1
                    rawSpeed = -1
                    rawDist = -1
                }

                sdiType = rawType
                sdiSpeedLimit = rawSpeed
                sdiDist = rawDist

                sdiBlockType = when {
                    rawType < 0 -> -1
                    bSection -> if (rawType == 3) 3 else 2
                    rawType == 2 -> 1
                    else -> -1
                }
                // nSdiBlockSpeed = 구간단속 제한(권장) 속도, nSdiBlockAverageSpeed = 내 평균 속도 → 제한 속도를 쓴다
                val blockSpeed = sdiJson.optInt("nSdiBlockSpeed", -1).takeIf { it > 0 }
                    ?: if (rawType in SECTION_CAMERA_TYPES) rawSpeed else -1
                if (rawType >= 0 && blockDist > 0) sdiBlockDist = blockDist
                if (rawType >= 0 && blockSpeed > 0) sdiBlockSpeed = blockSpeed
            } catch (_: Exception) {
            }
        }

        // 3. 2차 안전정보 (secondSDIInfo -> nSdiPlus*)
        val sdiPlusObj = bundle.get("secondSDIInfo")
        if (sdiPlusObj != null) {
            lastSdiPlusJsonStr = sdiInfoToJson(sdiPlusObj)
            lastSdiPlusUpdateMs = now
        } else if (now - lastSdiPlusUpdateMs > SDI_EXPIRE_MS) {
            lastSdiPlusJsonStr = null
        }

        val secondSdiAgeMs = if (sdiPlusObj != null) 0L else now - lastSdiPlusUpdateMs
        val secondSdiTraveledM = traveledDistanceM(secondSdiAgeMs, vehicleSpeedMps)

        var secondSdiSlot = SdiSlot.EMPTY

        lastSdiPlusJsonStr?.let { raw ->
            try {
                val plusJson = JSONObject(raw)
                var secondSdiType = mapRearCameraType(plusJson.optInt("nSdiType", -1), decelForRearCam)
                val secondSdiSpeedLimit = plusJson.optInt("nSdiSpeedLimit", -1)
                val rawSecondSdiDist = plusJson.optInt("nSdiDist", -1)
                val secondSdiDist = if (rawSecondSdiDist > 0 && secondSdiTraveledM > 0) {
                    rawSecondSdiDist - secondSdiTraveledM
                } else {
                    rawSecondSdiDist
                }
                // 1차와 같은 규칙: 제한속도·거리가 있는 신호·과속 카메라(0)는 고정식(1)으로
                if (secondSdiType == 0 && secondSdiSpeedLimit > 0 && secondSdiDist > 0) {
                    secondSdiType = 1
                }
                val isPassedAfterCompensation = rawSecondSdiDist > 0 && secondSdiDist <= 0
                // 거리를 모르는 과속방지턱은 보내지 않는다.
                val isUnknownDistBump = secondSdiType == SDI_TYPE_SPEED_BUMP && secondSdiDist <= 0
                // 1차와 같은 규칙: "이동식 카메라 무시" 설정이면 2차의 이동식도 보내지 않는다.
                val isIgnoredMobileCam = ignoreMobileCam && secondSdiType == 7
                if (!isUnknownDistBump && !isPassedAfterCompensation && !isIgnoredMobileCam) {
                    // 2차 카메라가 1차로 올라갈 수 있어 구간단속 정보도 1차와 같은 방식으로 읽어 둔다
                    val secondBlockSection = plusJson.optBoolean("bSdiBlockSection", false)
                    var secondBlockDist = plusJson.optInt("nSdiBlockDist", -1)
                    if (secondBlockDist > 0 && secondSdiTraveledM > 0) {
                        secondBlockDist = (secondBlockDist - secondSdiTraveledM).coerceAtLeast(1)
                    }
                    val secondBlockSpeed = plusJson.optInt("nSdiBlockSpeed", -1).takeIf { it > 0 }
                        ?: if (secondSdiType in SECTION_CAMERA_TYPES) secondSdiSpeedLimit else -1
                    secondSdiSlot = SdiSlot(
                        type       = secondSdiType,
                        speedLimit = secondSdiSpeedLimit,
                        dist       = secondSdiDist,
                        blockType  = when {
                            secondBlockSection -> if (secondSdiType == 3) 3 else 2
                            secondSdiType == 2 -> 1
                            else -> -1
                        },
                        blockSpeed = secondBlockSpeed,
                        blockDist  = secondBlockDist
                    )
                }
            } catch (_: Exception) {
            }
        }

        // 4. 수신부는 1차만 감속에 쓰므로 감속 대상(단속카메라 > 방지턱)을 1차로 (SdiPriority 참고)
        val firstSdiSlot = SdiSlot(sdiType, sdiSpeedLimit, sdiDist, sdiBlockType, sdiBlockSpeed, sdiBlockDist)
        val (firstSdiForOptech, secondSdiForOptech) = if (decelForMobileCam) {
            SdiPriority.convertMobileCameras(firstSdiSlot, secondSdiSlot)
        } else {
            firstSdiSlot to secondSdiSlot
        }
        val (primarySdi, secondarySdi) = SdiPriority.prioritizeCameraOverSpeedBump(firstSdiForOptech, secondSdiForOptech)
        if (BridgeLog.isVerbose) {
            logVerboseTmapInput(
                tmapSpeedKph       = tmapSpeedKph,
                speedSelection     = speedSelection,
                gpsState           = gpsState,
                engineRoadLimit    = rgSnapshot.roadLimitSpeed,
                bundleLimit        = bundleLimit,
                candidateLimit     = candidateLimit,
                confirmedRoadLimit = confirmedRoadLimit,
                isFreshFirstSdi    = sdiObj != null,
                firstSdiAgeMs      = firstSdiAgeMs,
                isFreshSecondSdi   = sdiPlusObj != null,
                secondSdiAgeMs     = secondSdiAgeMs,
                primarySdi         = primarySdi,
                secondarySdi       = secondarySdi,
                tbtTurnType        = rgSnapshot.tbtTurnType,
                tbtDist            = rgSnapshot.tbtDist,
                nowMs              = now
            )
        }
        logCameraChange(
            sentSdi             = primarySdi,
            tmapFirstSdi        = firstSdiSlot,
            isFromSecondSlot    = primarySdi !== firstSdiForOptech,
            tmapOriginalSdiType = tmapOriginalSdiType,
            dropReason          = firstSdiDropReason,
            tmapSpeedKph        = tmapSpeedKph,
            nowMs               = now
        )

        return OptechNaviState(
            roadLimitSpeed = confirmedRoadLimit,
            sdiType = primarySdi.type,
            sdiDist = primarySdi.dist,
            sdiSpeedLimit = primarySdi.speedLimit,
            sdiPlusType = secondarySdi.type,
            sdiPlusDist = secondarySdi.dist,
            sdiPlusSpeedLimit = secondarySdi.speedLimit,
            sdiBlockType = primarySdi.blockType,
            sdiBlockSpeed = primarySdi.blockSpeed,
            sdiBlockDist = primarySdi.blockDist,
            tbtTurnType = rgSnapshot.tbtTurnType,
            tbtDist = rgSnapshot.tbtDist,
            roadName = buildRoadNameForOptech(bundle.readString("currentRoadName").ifEmpty { rgSnapshot.roadName }, gpsState, now),
            updatedAtMs = now,
            isTunnel = isTunnel,
            isGpsLost = isGpsLost,
            isMapMatchFailed = isMapMatchFailed,
            tmapSpeedKph = tmapSpeedKph ?: -1,
            correctionSpeedKph = speedSelection.speedKph,
            correctionSpeedSourceLabel = speedSelection.source.label
        )
    }

    /**
     * [속도] 보정 속도의 출처가 바뀌어 SPEED_SOURCE_LOG_HOLD_MS 동안 유지되면 한 줄 기록.
     *  - 차량 두 가지(Tmap 속도 없음 / 차이 큼)는 같은 차속을 쓰므로 하나로 본다.
     *  - 차속이나 Tmap 속도가 이벤트마다 들어왔다 빠졌다 해도 유지되지 않으면 남기지 않는다.
     *  - 차량 차속이 끼지 않은 변화(Tmap ↔ 폰 GPS)는 남기지 않는다. (차량 데이터를 꺼 둔 때의 로그는 예전과 같게)
     */
    private fun logSpeedSourceChange(
        speedSelection: HybridSpeedSelector.Selection,
        tmapSpeedKph: Int?,
        carSpeedKph: Double?,
        nowMs: Long
    ) {
        val speedSourceGroup = speedSelection.source.logGroupName
        if (speedSourceGroup == loggedSpeedSourceGroup) {
            pendingSpeedSourceGroup = null
            return
        }
        if (speedSourceGroup != pendingSpeedSourceGroup) {
            pendingSpeedSourceGroup = speedSourceGroup
            pendingSpeedSourceSinceMs = nowMs
            return
        }
        if (nowMs - pendingSpeedSourceSinceMs < SPEED_SOURCE_LOG_HOLD_MS) return

        val previousSpeedSourceGroup = loggedSpeedSourceGroup
        loggedSpeedSourceGroup = speedSourceGroup
        pendingSpeedSourceGroup = null
        val carSpeedGroupName = HybridSpeedSelector.SpeedSource.CAR_CORRECTION.logGroupName
        if (previousSpeedSourceGroup != carSpeedGroupName && speedSourceGroup != carSpeedGroupName) return

        val tmapSpeedText = tmapSpeedKph?.let { "${it}km/h" } ?: "없음"
        val carSpeedText = carSpeedKph?.let { String.format(Locale.US, "%.0fkm/h", it) } ?: "없음"
        BridgeLog.d(
            "[속도] 보정 속도: $previousSpeedSourceGroup → ${speedSelection.source.label} " +
                "(Tmap $tmapSpeedText · 차량 $carSpeedText)"
        )
    }

    fun reset() {
        hybridSpeedSelector.reset()
        loggedSpeedSourceGroup = HybridSpeedSelector.SpeedSource.TMAP.logGroupName
        pendingSpeedSourceGroup = null
        lastSdiJsonStr = null
        lastSdiUpdateMs = 0L
        lastSdiPlusJsonStr = null
        lastSdiPlusUpdateMs = 0L
        roadLimitStabilizer.reset()
        lastLoggedPendingLimit = -1
        lastLoggedPendingRiseLimit = -1
        lastUnreliableLocationMs = 0L
        lastKnownRoadName = ""
        lastLoggedGpsState = -1
        isGpsLostLogged = false
        gpsLostSinceMs = 0L
        gpsRecoveredSinceMs = 0L
        roadAreaTagTracker.reset()
        lastSentAreaTag = null
        isLoggedCameraFromSecondSlot = false
        pendingCameraEnd = null
        loggedCameraType = -1
        loggedCameraSpeedLimit = -1
        lastSentCameraDist = -1
        lastVerboseFirstSdiKey = null
        lastVerboseSecondSdiKey = null
        tmapInputLogThrottle.reset()
        passedCameraCount = 0
    }

    /**
     * OPTECH 화면 하단에 보일 도로명. 터널·지하차도면 "[터널]" / "[지하차도]" 를 붙인다.
     * (OPTECH 수신부에는 터널 필드가 없어 도로명 글자로만 전달할 수 있다. 주행 제어에는 쓰이지 않음)
     *  - 표시는 마지막 감지 뒤 3초 유지한다 (입구·출구에서 1초씩 깜빡이는 것 방지).
     *  - Tmap 도로명이 비어 오면 마지막 도로명을 쓴다. 수신부는 빈 도로명을 받으면 이전 이름을 그대로 두므로,
     *    빈 값을 보내면 "[지하차도]" 표시가 나타나지 않거나, 벗어난 뒤에도 계속 남는다.
     */
    private fun buildRoadNameForOptech(currentRoadName: String, gpsState: Int?, nowMs: Long): String {
        if (currentRoadName.isNotEmpty()) lastKnownRoadName = currentRoadName
        val baseRoadName = currentRoadName.ifEmpty { lastKnownRoadName }
        val areaTag = roadAreaTagTracker.update(gpsState, nowMs)
        // 수신부는 도로명 뒤에 ":..." 를 붙여 쓰므로 도로명 안의 ':' 는 표시 여부와 관계없이 공백으로 바꾼다
        val roadNameForOptech = if (areaTag != null) composeRoadName(baseRoadName, areaTag) else baseRoadName.replace(':', ' ').trim()

        if (areaTag != lastSentAreaTag) {
            if (areaTag != null) {
                BridgeLog.d("[도로명] OPTECH 표시 시작: '$roadNameForOptech'")
            } else {
                BridgeLog.d("[도로명] OPTECH 표시 끝: '${roadNameForOptech.ifEmpty { "(도로명 없음)" }}'")
            }
            lastSentAreaTag = areaTag
        }
        return roadNameForOptech
    }

    /**
     * [상세] Tmap 이벤트(약 1초마다)의 원본 값과 계산 결과를 한 줄로 남긴다. ("상세 로그"를 켰을 때만)
     *  - 카메라를 보내는 중이면 매번, 아니면 속도·거리 말고 다른 값이 바뀔 때와 일정 간격마다만 남긴다. (파일 크기 줄이기)
     *  - 안전정보 원본 JSON 은 거리 말고 다른 값이 바뀔 때만 따로 남긴다.
     *  - 1차/2차 표기: 종류/제한속도/거리, (새) = 이번 이벤트에 Tmap 이 보냄, (Nms) = 이전 값 재사용
     */
    private fun logVerboseTmapInput(
        tmapSpeedKph: Int?,
        speedSelection: HybridSpeedSelector.Selection,
        gpsState: Int?,
        engineRoadLimit: Int,
        bundleLimit: Int,
        candidateLimit: Int,
        confirmedRoadLimit: Int,
        isFreshFirstSdi: Boolean,
        firstSdiAgeMs: Long,
        isFreshSecondSdi: Boolean,
        secondSdiAgeMs: Long,
        primarySdi: SdiSlot,
        secondarySdi: SdiSlot,
        tbtTurnType: Int,
        tbtDist: Int,
        nowMs: Long
    ) {
        val firstSdiKey = lastSdiJsonStr?.let { VerboseLogThrottle.jsonContentKey(it) }
        if (firstSdiKey != lastVerboseFirstSdiKey) {
            lastVerboseFirstSdiKey = firstSdiKey
            BridgeLog.v("[상세][Tmap] 1차 원본 JSON: ${lastSdiJsonStr?.take(CAMERA_RAW_LOG_MAX_LENGTH) ?: "없음"}")
        }
        val secondSdiKey = lastSdiPlusJsonStr?.let { VerboseLogThrottle.jsonContentKey(it) }
        if (secondSdiKey != lastVerboseSecondSdiKey) {
            lastVerboseSecondSdiKey = secondSdiKey
            BridgeLog.v("[상세][Tmap] 2차 원본 JSON: ${lastSdiPlusJsonStr?.take(CAMERA_RAW_LOG_MAX_LENGTH) ?: "없음"}")
        }
        val tmapInputKey = listOf(
            speedSelection.source.label, gpsState, engineRoadLimit, bundleLimit, candidateLimit, confirmedRoadLimit,
            firstSdiKey, secondSdiKey,
            primarySdi.type, primarySdi.speedLimit, secondarySdi.type, secondarySdi.speedLimit,
            primarySdi.blockType, primarySdi.blockSpeed, tbtTurnType
        ).joinToString("|")
        val repeatIntervalMs = when {
            (tmapSpeedKph ?: 0) < VERBOSE_MOVING_SPEED_KPH -> VERBOSE_STOPPED_REPEAT_MS
            primarySdi.type >= 0                           -> 0L
            else                                           -> VERBOSE_NO_CAMERA_REPEAT_MS
        }
        if (!tmapInputLogThrottle.shouldLog(tmapInputKey, nowMs, repeatIntervalMs)) return

        val firstRawText = describeRawSdi(lastSdiJsonStr, isFreshFirstSdi, firstSdiAgeMs)
        val secondRawText = describeRawSdi(lastSdiPlusJsonStr, isFreshSecondSdi, secondSdiAgeMs)
        val sectionText = if (primarySdi.blockDist > 0) {
            "구간 ${primarySdi.blockType}/${primarySdi.blockSpeed}/${primarySdi.blockDist}m"
        } else {
            "구간 없음"
        }
        BridgeLog.v(
            "[상세][Tmap] 속도 ${tmapSpeedKph ?: "?"} · 보정 ${speedSelection.speedKph?.let { String.format(Locale.US, "%.0f", it) } ?: "?"}(${speedSelection.source.label})" +
                " · GPS $gpsState" +
                " | 제한속도 엔진 $engineRoadLimit · 번들 $bundleLimit · 후보 $candidateLimit → $confirmedRoadLimit" +
                " | 원본 1차 $firstRawText · 2차 $secondRawText" +
                " | 보냄 1차 ${describeSdiSlot(primarySdi)} · 2차 ${describeSdiSlot(secondarySdi)} · $sectionText" +
                " | TBT $tbtTurnType/${tbtDist}m"
        )
    }

    /** 원본 안전정보 JSON → "종류/제한속도/거리m(새)" 또는 "(1200ms)" — 재사용 중이면 경과 시간 */
    private fun describeRawSdi(sdiJsonText: String?, isFresh: Boolean, ageMs: Long): String {
        if (sdiJsonText == null) return "없음"
        return try {
            val sdiJson = JSONObject(sdiJsonText)
            val freshnessText = if (isFresh) "새" else "${ageMs}ms"
            "${sdiJson.optInt("nSdiType", -1)}/${sdiJson.optInt("nSdiSpeedLimit", -1)}/" +
                "${sdiJson.optInt("nSdiDist", -1)}m($freshnessText)"
        } catch (_: Exception) {
            "해석 실패"
        }
    }

    private fun describeSdiSlot(sdiSlot: SdiSlot): String =
        if (sdiSlot.type < 0) "없음" else "${sdiSlot.type}/${sdiSlot.speedLimit}/${sdiSlot.dist}m"

    /** 카메라가 사라졌을 때 바로 기록하지 않고 CAMERA_END_CONFIRM_MS 동안 미뤄 둔 "끝" 기록 */
    private data class PendingCameraEnd(val endReason: String, val mySpeedText: String, val disappearedAtMs: Long)

    /**
     * OPTECH 로 보내는 1차 안전정보(단속카메라·방지턱)가 생기거나, 바뀌거나, 없어질 때 기록한다.
     * (OPTECH 화면의 카메라 종류·표시 시점이 Tmap 과 다를 때 원인을 찾기 위한 로그. 거리만 줄어드는 건 기록 안 함)
     *  - 수신부가 감속에 쓰는 종류(CAMERA_LOG_TYPES)만 기록한다. CCTV·교통정보수집 같은 안내는 기록하지 않는다.
     *  - 카메라가 사라져도 CAMERA_END_CONFIRM_MS 안에 같은 카메라가 다시 오면 이어진 것으로 보고 "끝/시작"을 남기지 않는다.
     *    (거리 보정으로 잠깐 빠졌다가 Tmap 이 같은 카메라를 다시 보내는 경우 끝·시작이 반복되던 문제)
     */
    private fun logCameraChange(
        sentSdi: SdiSlot,
        tmapFirstSdi: SdiSlot,
        isFromSecondSlot: Boolean,
        tmapOriginalSdiType: Int,
        dropReason: String?,
        tmapSpeedKph: Int?,
        nowMs: Long
    ) {
        val mySpeedText = tmapSpeedKph?.let { "${it}km/h" } ?: "?"
        val isLoggableCamera = sentSdi.type in CAMERA_LOG_TYPES

        if (isLoggableCamera) {
            val isSameCamera = sentSdi.type == loggedCameraType && sentSdi.speedLimit == loggedCameraSpeedLimit
            // 같은 종류·제한속도라도 거리가 크게 늘면 다음 카메라로 넘어간 것
            val isNextSameKindCamera = isSameCamera && lastSentCameraDist >= 0 &&
                sentSdi.dist > lastSentCameraDist + NEXT_CAMERA_DIST_JUMP_M
            if (isSameCamera && !isNextSameKindCamera) {
                // 미뤄 둔 "끝"이 있었으면 잠깐 끊겼다 이어진 것 → 기록하지 않고 버린다
                pendingCameraEnd = null
                lastSentCameraDist = sentSdi.dist
                isLoggedCameraFromSecondSlot = isFromSecondSlot
                return
            }
            // 다른 카메라가 나타났으면 미뤄 둔 "끝"을 먼저 기록한다
            flushPendingCameraEnd()
            countPassedCamera()

            val changeLabel = when {
                loggedCameraType < 0 -> "시작"
                isNextSameKindCamera -> "다음 카메라"
                else                 -> "바뀜"
            }
            val originText = when {
                isFromSecondSlot -> "Tmap 2차 정보를 1차로 보냄 (Tmap 1차: ${describeLogSlot(tmapFirstSdi)})"
                tmapOriginalSdiType != sentSdi.type ->
                    "Tmap 원본 종류 $tmapOriginalSdiType(${OptechNaviState.sdiTypeLabel(tmapOriginalSdiType)})를 바꿔 보냄"
                else -> "Tmap 원본 그대로"
            }
            val sectionText = if (sentSdi.blockDist > 0) " · 구간 ${sentSdi.blockDist}m" else ""
            BridgeLog.d(
                "[카메라] $changeLabel: 종류 ${sentSdi.type}(${OptechNaviState.sdiTypeLabel(sentSdi.type)}) · " +
                    "${sentSdi.speedLimit}km/h · ${sentSdi.dist}m$sectionText | $originText | 내 속도 $mySpeedText"
            )
            // 상세 로그를 켰으면 [상세][Tmap] 원본 JSON 이 이미 남으므로 여기서는 생략
            if (!isFromSecondSlot && !BridgeLog.isVerbose) {
                lastSdiJsonStr?.let { BridgeLog.d("[카메라] Tmap 원본: ${it.take(CAMERA_RAW_LOG_MAX_LENGTH)}") }
            }
            loggedCameraType = sentSdi.type
            loggedCameraSpeedLimit = sentSdi.speedLimit
            lastSentCameraDist = sentSdi.dist
            isLoggedCameraFromSecondSlot = isFromSecondSlot
            return
        }

        // 카메라 없음: 미뤄 둔 "끝"이 있으면 충분히 지났을 때 기록
        val waitingCameraEnd = pendingCameraEnd
        if (waitingCameraEnd != null) {
            if (nowMs - waitingCameraEnd.disappearedAtMs >= CAMERA_END_CONFIRM_MS) flushPendingCameraEnd()
            return
        }
        if (loggedCameraType < 0) return
        val endReason = if (isLoggedCameraFromSecondSlot) {
            when {
                lastSdiPlusJsonStr == null -> "Tmap 2차 안전정보가 ${SDI_EXPIRE_MS / 1000}초 넘게 안 옴"
                lastSentCameraDist in 0..PASSED_CAMERA_DIST_M -> "통과"
                else -> "Tmap 이 2차 안전정보를 해제함"
            }
        } else {
            when {
                dropReason != null           -> dropReason
                lastSdiJsonStr == null       -> "Tmap 안전정보가 ${SDI_EXPIRE_MS / 1000}초 넘게 안 옴"
                lastSentCameraDist in 0..PASSED_CAMERA_DIST_M -> "통과"
                else                         -> "Tmap 이 안전정보를 해제함"
            }
        }
        pendingCameraEnd = PendingCameraEnd(endReason, mySpeedText, nowMs)
    }

    /** 미뤄 둔 [카메라] 끝 기록을 남기고 기록 상태를 비운다 */
    private fun flushPendingCameraEnd() {
        val cameraEnd = pendingCameraEnd ?: return
        pendingCameraEnd = null
        if (loggedCameraType < 0) return
        countPassedCamera()
        BridgeLog.d(
            "[카메라] 끝: 종류 $loggedCameraType(${OptechNaviState.sdiTypeLabel(loggedCameraType)}) · " +
                "마지막 거리 ${lastSentCameraDist}m · 사유: ${cameraEnd.endReason} | 내 속도 ${cameraEnd.mySpeedText}"
        )
        loggedCameraType = -1
        loggedCameraSpeedLimit = -1
        lastSentCameraDist = -1
        isLoggedCameraFromSecondSlot = false
    }

    /** 기록 중이던 카메라가 가까이에서 사라지거나 다음 카메라로 바뀌었으면 지나간 것으로 센다 */
    private fun countPassedCamera() {
        if (loggedCameraType in PASS_COUNT_CAMERA_TYPES && lastSentCameraDist in 0..PASSED_CAMERA_DIST_M) {
            passedCameraCount++
        }
    }

    /** [카메라] 로그용 안전정보 한 칸 설명: "종류(이름)/제한속도/거리m" 또는 "없음" */
    private fun describeLogSlot(sdiSlot: SdiSlot): String =
        if (sdiSlot.type < 0) "없음"
        else "${sdiSlot.type}(${OptechNaviState.sdiTypeLabel(sdiSlot.type)})/${sdiSlot.speedLimit}/${sdiSlot.dist}m"

    /**
     * Tmap 이 GPS 신호를 잃었다고 판단한 시점 / 다시 잡은 시점 기록.
     * (EDC noLocationSignal 또는 gpsState 0 — 둘이 함께 와도 한 줄만 남긴다)
     *  - 다시 잡힘은 GPS_RECOVER_CONFIRM_MS 동안 이어져야 기록한다. 0 ↔ 1 이 몇 초마다 바뀌어도 줄이 늘지 않게.
     * 끊김 감시 로그([상세][감시])와 함께 보면 폰 GPS 문제인지 Tmap 판단인지 구분할 수 있다.
     */
    private fun logGpsLostChange(isGpsLost: Boolean, gpsState: Int?, noLocationSignal: Boolean?, nowMs: Long) {
        if (isGpsLost) {
            gpsRecoveredSinceMs = 0L
            if (isGpsLostLogged) return
            isGpsLostLogged = true
            gpsLostSinceMs = nowMs
            BridgeLog.d("[위치] Tmap: GPS 신호 없음 (gpsState=${gpsState ?: "?"}, noLocationSignal=${noLocationSignal ?: "?"})")
            return
        }
        if (!isGpsLostLogged) return
        if (gpsRecoveredSinceMs == 0L) gpsRecoveredSinceMs = nowMs
        if (nowMs - gpsRecoveredSinceMs < GPS_RECOVER_CONFIRM_MS) return
        val lostSeconds = (gpsRecoveredSinceMs - gpsLostSinceMs) / 1000
        BridgeLog.d("[위치] Tmap: GPS 신호 다시 잡힘 (약 ${lostSeconds}초 끊김, gpsState=${gpsState ?: "?"})")
        isGpsLostLogged = false
        gpsLostSinceMs = 0L
        gpsRecoveredSinceMs = 0L
    }

    /**
     * [상세] gpsState 변화 기록. 1(약함) ↔ 2(양호)는 실내·도심에서 몇 초마다 바뀌어 기록하지 않고,
     * 0(신호 없음)·3(터널)·4(지하차도)로 들어가거나 나올 때만 남긴다.
     * (일반 로그에는 GPS 끊김은 [위치], 터널·지하차도는 [도로명] 로그가 같은 사건을 한 줄로 남긴다)
     */
    private fun logGpsStateChange(gpsState: Int?) {
        val gpsStateValue = gpsState ?: -1
        if (gpsStateValue == lastLoggedGpsState) return
        val isNotableChange = gpsStateValue in NOTABLE_GPS_STATES || lastLoggedGpsState in NOTABLE_GPS_STATES
        if (lastLoggedGpsState != -1 && isNotableChange) {
            BridgeLog.v("[상세][위치] gpsState $lastLoggedGpsState -> $gpsStateValue (${gpsStateLabel(gpsStateValue)})")
        }
        lastLoggedGpsState = gpsStateValue
    }

    private fun Bundle.readInt(key: String): Int? = (get(key) as? Number)?.toInt()

    private fun Bundle.readBoolean(key: String): Boolean? = get(key) as? Boolean

    private fun Bundle.readString(key: String): String = (get(key) as? String)?.trim().orEmpty()

    /**
     * [제한속도] 로그. 보류는 시작·취소될 때 한 줄씩만 남긴다.
     * (보류 중 후보 값이 60 ↔ 70 처럼 바뀌는 것은 같은 보류라서 상세 로그로만 남긴다)
     */
    private fun logRoadLimitDecision(candidateLimit: Int, previousLimit: Int, confirmedLimit: Int) {
        val isLimitChanged = confirmedLimit != previousLimit
        if (isLimitChanged) {
            BridgeLog.d("[제한속도] 반영 $previousLimit -> $confirmedLimit (후보=$candidateLimit)")
        }
        val pendingLimit = roadLimitStabilizer.pendingLimit
        if (pendingLimit != lastLoggedPendingLimit) {
            when {
                lastLoggedPendingLimit < 0 ->
                    BridgeLog.d("[제한속도] 하락 보류 시작: 현재=$confirmedLimit 후보=$pendingLimit (분기점 오매칭 방지)")
                pendingLimit < 0 && !isLimitChanged ->
                    BridgeLog.d("[제한속도] 하락 보류 취소: 후보 $lastLoggedPendingLimit 무시, 현재=$confirmedLimit 유지")
                pendingLimit > 0 ->
                    BridgeLog.v("[상세][제한속도] 하락 보류 후보 바뀜: $lastLoggedPendingLimit -> $pendingLimit")
            }
            lastLoggedPendingLimit = pendingLimit
        }
        val pendingRiseLimit = roadLimitStabilizer.pendingRiseLimit
        if (pendingRiseLimit != lastLoggedPendingRiseLimit) {
            when {
                lastLoggedPendingRiseLimit < 0 && confirmedLimit < 0 ->
                    BridgeLog.d("[제한속도] 처음 값 확인 중: 후보=$pendingRiseLimit (확인 전까지 표시·전송 안 함)")
                lastLoggedPendingRiseLimit < 0 ->
                    BridgeLog.d("[제한속도] 큰 상승 보류 시작: 현재=$confirmedLimit 후보=$pendingRiseLimit (옆 도로·고가 오매칭 방지)")
                pendingRiseLimit < 0 && !isLimitChanged ->
                    BridgeLog.d("[제한속도] 상승 보류 취소: 후보 $lastLoggedPendingRiseLimit 무시, 현재=$confirmedLimit 유지")
                pendingRiseLimit > 0 ->
                    BridgeLog.v("[상세][제한속도] 상승 보류 후보 바뀜: $lastLoggedPendingRiseLimit -> $pendingRiseLimit")
            }
            lastLoggedPendingRiseLimit = pendingRiseLimit
        }
    }

    /**
     * Tmap 안전정보 객체 → JSON 문자열. 변환에 실패해도 앱이 죽지 않게 null 로 둔다.
     * (SDK 가 바뀌어 Gson 이 다루지 못하는 객체가 오는 경우 대비)
     */
    private fun sdiInfoToJson(sdiInfo: Any): String? {
        if (sdiInfo is String) return sdiInfo
        return try {
            gson.toJson(sdiInfo)
        } catch (e: Throwable) {
            BridgeLog.d("[EDC] 안전정보 변환 실패: ${e.javaClass.simpleName} ${e.message.orEmpty()}")
            null
        }
    }

    /** 실차 검증용: EDC Bundle 에 어떤 키가 오는지 세션당 1회 기록 */
    private fun logBundleKeysOnce(bundle: Bundle) {
        if (bundleKeysLogged) return
        bundleKeysLogged = true
        try {
            val keyDescriptions = bundle.keySet().sorted().joinToString(", ") { key ->
                val value = bundle.get(key)
                val valuePreview = value?.toString()?.take(60).orEmpty()
                "$key(${value?.javaClass?.simpleName ?: "null"})=$valuePreview"
            }
            BridgeLog.d("[EDC] Bundle 키: $keyDescriptions")
        } catch (e: Exception) {
            BridgeLog.d("[EDC] Bundle 키 기록 실패: ${e.message}")
        }
    }

    private data class EngineRgSnapshot(
        val roadLimitSpeed: Int = -1,
        val tbtTurnType: Int = -1,
        val tbtDist: Int = -1,
        val roadName: String = ""
    )

    private fun readEngineRgData(): EngineRgSnapshot {
        return try {
            if (sdkManagerCompanion == null) {
                val cls = Class.forName("com.skt.tmap.engine.navigation.SDKManager")
                sdkManagerCompanion = cls.getField("Companion").get(null)
                getInstanceMethod = sdkManagerCompanion?.javaClass?.getMethod("getInstance")
            }
            val sdkManager = getInstanceMethod?.invoke(sdkManagerCompanion) ?: return EngineRgSnapshot()
            if (getRecentRGDataMethod == null) {
                getRecentRGDataMethod = sdkManager.javaClass.getMethod("getRecentRGData")
            }
            val rgData = getRecentRGDataMethod?.invoke(sdkManager) ?: return EngineRgSnapshot()

            if (!reflectionLookupDone) {
                reflectionLookupDone = true
                rgDataRoadLimitField = findField(rgData.javaClass, "nRoadLimitSpeed")
                rgDataGuidePointField = findField(rgData.javaClass, "stGuidePoint")
                rgDataRoadNameField = findField(rgData.javaClass, "szPosRoadName", "szRoadName", "roadName")
                logRgFieldLookup(rgData)
            }

            val rawLimit = rgDataRoadLimitField?.getInt(rgData) ?: 0
            val roadLimit = decodeEngineRoadLimit(rawLimit)

            var tbtTurn = -1
            var tbtDist = -1
            val guidePoint = rgDataGuidePointField?.get(rgData)
            if (guidePoint != null) {
                if (!guideFieldLookupDone) {
                    guideFieldLookupDone = true
                    guideTurnTypeField = findField(guidePoint.javaClass, "nTBTTurnType")
                    guideDistField = findField(guidePoint.javaClass, "nTBTDist")
                    if (guideTurnTypeField == null || guideDistField == null) {
                        BridgeLog.d("[RG] TBT 필드 확인: nTBTTurnType=${guideTurnTypeField != null}, nTBTDist=${guideDistField != null}")
                    }
                }
                val rawTurn = guideTurnTypeField?.get(guidePoint)
                val turnVal = when (rawTurn) {
                    is Short -> rawTurn.toInt()
                    is Number -> rawTurn.toInt()
                    else -> -1
                }
                val distVal = (guideDistField?.get(guidePoint) as? Number)?.toInt() ?: -1
                if (turnVal > 0 && distVal > 0) {
                    tbtTurn = turnVal
                    tbtDist = distVal
                }
            }

            val roadName = (rgDataRoadNameField?.get(rgData) as? String)?.trim().orEmpty()
            EngineRgSnapshot(
                roadLimitSpeed = roadLimit,
                tbtTurnType = tbtTurn,
                tbtDist = tbtDist,
                roadName = roadName
            )
        } catch (e: Throwable) {
            // SDK 가 바뀌어 클래스·메서드·필드를 못 찾는 경우: 제한속도·TBT·도로명이 비게 되므로 원인을 한 번 남긴다
            if (!isRgReadFailureLogged) {
                isRgReadFailureLogged = true
                BridgeLog.d("[RG] Tmap 엔진 데이터 읽기 실패: ${e.javaClass.simpleName} ${e.message.orEmpty()}")
            }
            EngineRgSnapshot()
        }
    }

    /**
     * 실차 검증용: 엔진 RG 데이터에서 필드를 찾았는지 1회 기록.
     * 도로명 필드를 못 찾았으면 이름에 road/name 이 들어간 public 필드 목록과 현재 값을 남겨,
     * 실제 필드 이름을 확인할 수 있게 한다. (RusiWay 는 도로명을 Tmap 엔진에서 읽지 않아 참고할 이름이 없음)
     */
    private fun logRgFieldLookup(rgData: Any) {
        BridgeLog.d(
            "[RG] ${rgData.javaClass.name} 필드 확인: " +
                "nRoadLimitSpeed=${rgDataRoadLimitField != null}, " +
                "stGuidePoint=${rgDataGuidePointField != null}, " +
                "도로명=${rgDataRoadNameField?.name ?: "못 찾음"}"
        )
        if (rgDataRoadNameField != null) return
        try {
            val roadNameCandidates = rgData.javaClass.fields
                .filter { field ->
                    val lowerName = field.name.lowercase()
                    lowerName.contains("road") || lowerName.contains("name")
                }
                .joinToString(", ") { field ->
                    val valuePreview = try { field.get(rgData)?.toString()?.take(40) } catch (_: Exception) { "?" }
                    "${field.name}:${field.type.simpleName}=$valuePreview"
                }
            BridgeLog.d("[RG] 도로명 후보 필드: ${roadNameCandidates.ifEmpty { "없음" }}")
        } catch (e: Exception) {
            BridgeLog.d("[RG] 도로명 후보 조회 실패: ${e.message}")
        }
    }

    private fun findField(cls: Class<*>, vararg names: String): Field? {
        for (name in names) {
            try {
                return cls.getField(name).apply { isAccessible = true }
            } catch (_: NoSuchFieldException) {
            }
        }
        return null
    }

    companion object {
        private const val SDI_EXPIRE_MS = 2000L

        /** [카메라] 로그: 같은 종류인데 거리가 이만큼 늘면 다음 카메라로 본다 */
        private const val NEXT_CAMERA_DIST_JUMP_M = 100
        /** [카메라] 로그: 마지막 거리가 이 안이면 "통과"로 본다 */
        private const val PASSED_CAMERA_DIST_M = 80
        /** [카메라] 로그: Tmap 원본(JSON)은 이 길이까지만 남긴다 */
        private const val CAMERA_RAW_LOG_MAX_LENGTH = 400
        /** [카메라] 로그: 카메라가 사라진 뒤 이 시간 안에 같은 카메라가 다시 오면 이어진 것으로 본다 */
        private const val CAMERA_END_CONFIRM_MS = 2_000L
        /** [카메라] 로그를 남길 종류: 단속카메라(0,1,2,3,4,8)·이동식(7)·과속방지턱(22) */
        private val CAMERA_LOG_TYPES = setOf(0, 1, 2, 3, 4, 7, 8, 22)

        /** 지나간 카메라로 셀 종류: 신호과속·고정식·구간단속 종료·이동식·박스형 (구간단속은 종료에서 한 번만) */
        private val PASS_COUNT_CAMERA_TYPES = setOf(0, 1, 3, 7, 8)

        /** [상세][Tmap]: 이 속도보다 느리면 정차로 보고 VERBOSE_STOPPED_REPEAT_MS 간격으로만 반복 기록 */
        private const val VERBOSE_MOVING_SPEED_KPH = 10
        private const val VERBOSE_STOPPED_REPEAT_MS = 60_000L
        private const val VERBOSE_NO_CAMERA_REPEAT_MS = 10_000L

        /** [위치] 로그: GPS 가 다시 잡힌 상태가 이만큼 이어져야 "다시 잡힘"으로 기록 */
        private const val GPS_RECOVER_CONFIRM_MS = 3_000L

        /** [속도] 로그: 보정 속도의 출처가 바뀐 상태가 이만큼 이어져야 기록 */
        private const val SPEED_SOURCE_LOG_HOLD_MS = 3_000L

        /** 터널·GPS 끊김 복귀 후에도 제한속도 하락을 보류하는 시간 (RusiWay GpsLossState 와 같은 10초) */
        private const val LOCATION_RECOVERY_HOLD_MS = 10_000L

        // EDC gpsState (TMAP 문서: 0 NO_SIGNAL, 1 BAD, 2 GOOD, 3 TUNNEL, 4 UNDERPASS)
        private const val GPS_STATE_NO_SIGNAL = 0
        private const val GPS_STATE_TUNNEL = 3
        private const val GPS_STATE_UNDERPASS = 4
        /** [상세] 로그로 남길 gpsState (신호 없음·터널·지하차도) */
        private val NOTABLE_GPS_STATES = setOf(GPS_STATE_NO_SIGNAL, GPS_STATE_TUNNEL, GPS_STATE_UNDERPASS)
        private const val TUNNEL_TAG = "[터널]"
        private const val UNDERPASS_TAG = "[지하차도]"

        /** 터널·지하차도 표시 (해당 없으면 null) */
        fun roadAreaTag(gpsState: Int?): String? = when (gpsState) {
            GPS_STATE_TUNNEL    -> TUNNEL_TAG
            GPS_STATE_UNDERPASS -> UNDERPASS_TAG
            else                -> null
        }

        /**
         * 도로명 + 구역 표시. OPTECH 화면·블랙박스는 ':' 앞까지만 도로명으로 쓰므로 도로명 안의 ':' 는 공백으로 바꾼다.
         * 예) ("경인로", "[터널]") → "경인로 [터널]",  ("", "[지하차도]") → "[지하차도]"
         */
        fun composeRoadName(roadName: String, areaTag: String): String {
            val safeRoadName = roadName.replace(':', ' ').trim()
            return if (safeRoadName.isEmpty()) areaTag else "$safeRoadName $areaTag"
        }

        fun gpsStateLabel(gpsState: Int): String = when (gpsState) {
            GPS_STATE_NO_SIGNAL -> "신호 없음"
            1                   -> "약함"
            2                   -> "양호"
            GPS_STATE_TUNNEL    -> "터널"
            GPS_STATE_UNDERPASS -> "지하차도"
            else                -> "알 수 없음"
        }

        // EDC currentMapMatchStatus 0 = 수신한 GPS 데이터를 신뢰할 수 없음
        private const val MAP_MATCH_GPS_UNTRUSTED = 0

        /** 구간단속 관련 카메라 타입 (2 시작, 3 끝, 4 구간 중) */
        private val SECTION_CAMERA_TYPES = setOf(2, 3, 4)

        /**
         * 후면 구간단속 카메라 → OPTECH 수신부가 감속에 쓰는 구간단속 타입으로 변환.
         * 86/88 후면 (신호과속)구간단속 시점 → 2 구간 시작, 87/89 종점 → 3 구간 끝.
         * 75 후면 과속·76 후면 신호과속은 바꾸지 않고 그대로 보낸다 — OPTECH 최신 수신부(2026-12-31~)가
         * 75·76 을 직접 받아 감속하고 지나서 100m 까지 유지하므로, 바꾸면 그 처리가 안 쓰인다.
         */
        private val REAR_CAMERA_TYPE_MAP = mapOf(
            86 to 2,
            87 to 3,
            88 to 2,
            89 to 3
        )

        fun mapRearCameraType(sdiType: Int, decelForRearCam: Boolean): Int {
            if (!decelForRearCam) return sdiType
            return REAR_CAMERA_TYPE_MAP[sdiType] ?: sdiType
        }

        /** 재사용 SDI 의 경과 시간 동안 달린 거리(m). 속도를 모르거나 경과 0 이면 0. */
        fun traveledDistanceM(elapsedMs: Long, vehicleSpeedMps: Double?): Int {
            if (vehicleSpeedMps == null || elapsedMs <= 0) return 0
            val boundedElapsedMs = elapsedMs.coerceAtMost(SDI_EXPIRE_MS)
            return (vehicleSpeedMps * boundedElapsedMs / 1000.0).toInt()
        }
        private const val SDI_TYPE_SPEED_BUMP = 22
        private const val ENCODED_ROAD_LIMIT_MIN = 200

        /**
         * Tmap 엔진 nRoadLimitSpeed 디코딩. OPTECH road_speed_limiter.py 와 같은 규칙:
         * 200 이상이면 인코딩 값((x - 20) / 10, 예: 820 → 80), 그 미만 양수는 평문 km/h.
         */
        fun decodeEngineRoadLimit(rawLimit: Int): Int = when {
            rawLimit >= ENCODED_ROAD_LIMIT_MIN -> (rawLimit - 20) / 10
            rawLimit > 0                       -> rawLimit
            else                               -> -1
        }
    }
}
