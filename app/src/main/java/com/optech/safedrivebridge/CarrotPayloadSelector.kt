package com.optech.safedrivebridge

/**
 * 송신 루프가 이번 주기에 무엇을 보낼지 결정한다.
 *
 * OPTECH 수신부(road_speed_limiter.py)는 carrotIndex 를 읽지 않고, 패킷이 올 때마다
 * nSdiDist 등의 거리를 패킷 값으로 덮어쓴 뒤 다음 패킷까지 주행거리만큼 차감한다.
 * 따라서
 *  - 같은 Tmap 데이터를 반복 송신하면 거리가 뒤로 되돌아가고(정지), 지나간 카메라 감속이 유지된다.
 *  - 새 Tmap 데이터는 한 번만 보내고, 그 사이는 수신부의 거리 차감에 맡긴다.
 *  - Tmap 데이터가 오래되면 기본값(-1) payload 를 보낸다. (수신부는 이를 "안전정보 없음"으로 보고
 *    남은 거리가 다 되거나 유효 시간(약 10회 루프)이 지나면 해제한다. 오래된 카메라를 다시 보내지 않는 것이 목적)
 */
class CarrotPayloadSelector(
    private val staleLimitMs: Long = STALE_LIMIT_MS
) {
    sealed class Decision {
        /** 새 Tmap 데이터 1회 송신 */
        data class SendFresh(val naviState: OptechNaviState) : Decision()

        /** Tmap 데이터 없음/오래됨 → 기본값 payload 송신 (연결 유지 + 수신부 해제) */
        object SendEmpty : Decision()

        /** 이미 보낸 최신 데이터 → 이번 주기는 건너뜀 (수신부가 거리 차감) */
        object Skip : Decision()
    }

    private var lastSentVersion: Long = -1L

    /**
     * @param latestNaviState  추출된 최신 상태 (없으면 null)
     * @param latestVersion    최신 상태가 갱신될 때마다 증가하는 버전
     * @param nowMs            현재 시각
     */
    fun decide(latestNaviState: OptechNaviState?, latestVersion: Long, nowMs: Long): Decision {
        if (latestNaviState == null) return Decision.SendEmpty

        val dataAgeMs = nowMs - latestNaviState.updatedAtMs
        if (dataAgeMs > staleLimitMs) return Decision.SendEmpty

        if (latestVersion == lastSentVersion) return Decision.Skip

        lastSentVersion = latestVersion
        return Decision.SendFresh(latestNaviState)
    }

    fun reset() {
        lastSentVersion = -1L
    }

    companion object {
        /** 수신부의 2초 리셋보다 짧게 잡아, 앱이 먼저 해제 신호를 보낸다. */
        const val STALE_LIMIT_MS = 1500L
    }
}
