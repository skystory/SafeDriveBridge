# SafeDrive Bridge (안전운전 브릿지)

Tmap 의 안전운전 정보(과속카메라·구간단속·과속방지턱·도로 제한속도)를
**OPTECH openpilot** 으로 UDP 전송하는 Android 앱입니다.
(수신부: `OPTECH-KR/openpilot` `optech-hkg-dev` 브랜치의 `selfdrive/road_speed_limiter.py`)

## 주요 기능
- Tmap UI SDK 안전운전 모드의 EDC 데이터를 추출해 **당근(Carrot) 프로토콜**로 송신
  - 7705 비콘으로 OPTECH 자동 탐색, 7706 으로 JSON 송신
- OPTECH **수신 확인** 표시 (수신부가 폰 IP 로 비콘을 직접 보내는지로 판별)
- 송신 네트워크 선택: 자동 / Wi-Fi / 핫스팟 (안드로이드 오토 Wi-Fi + 핫스팟 동시 사용 대응)
- PIP 모드 (시작/중지·종료 버튼), 상태바 겹침 처리
- 설정: App Key 연동 테스트, 이동식 카메라 제외, 후면 단속 카메라 감속, Tmap 음성 음소거, 자동 PIP/자동 시작
- 로그 기록(선택) 및 로그 파일 다운로드

## 안전 관련 처리
| 처리 | 내용 |
|---|---|
| 새 데이터 1회 송신 | 같은 패킷을 반복하면 수신부 거리가 되돌아가므로, 새 Tmap 데이터만 1회 송신 |
| 데이터 끊김 해제 | Tmap 데이터가 1.5초 이상 없으면 기본값(-1) 송신 → 카메라 감속 해제 |
| 카메라 거리 보정 | 재사용하는 카메라 정보는 속도 × 경과시간만큼 거리 차감 (Tmap 속도 우선, GPS 예비) |
| 분기점 오매칭 방지 | 제한속도 하락은 4.5초(큰 폭 7.5초) 유지 시 반영, 진출 250m 이내는 즉시 |
| 터널·GPS 끊김 | 끊김 중과 복귀 후 10초는 제한속도 하락 보류 |
| 제한속도 출처 | 엔진 `nRoadLimitSpeed` 사용. EDC `limitSpeed` 는 카메라 제한속도라 카메라 안내가 없을 때만 예비 사용 |

## 프로젝트 구조
```
app/src/main/java/com/optech/safedrivebridge/
├─ MainActivity.kt            메인 화면, Tmap SDK 초기화, PIP, 앱 종료
├─ SettingsActivity.kt        설정, App Key 연동 테스트, 로그 다운로드
├─ OptechBridgeService.kt     포그라운드 서비스: 비콘 수신 / UDP 송신 / 수신 확인
├─ TmapDataExtractor.kt       EDC Bundle + 엔진 RG 데이터 → OptechNaviState
├─ OptechNaviPayload.kt       OptechNaviState → Carrot JSON
├─ CarrotPayloadSelector.kt   송신 시점 결정 (새 데이터 1회 / 오래되면 해제)
├─ RoadLimitStabilizer.kt     제한속도 분기점 오매칭 방지
├─ TmapPoiSearchClient.kt     App Key 연동 테스트 (TMAP 장소검색 API 1건 호출)
├─ LocalNetworkSockets.kt     Wi-Fi / 핫스팟별 송신 소켓
├─ GpsSpeedTracker.kt         예비 속도(GPS)
├─ BridgeStateStore.kt        화면 공유 상태(StateFlow)
├─ BridgePrefs.kt             설정 저장
├─ BridgeLog.kt               로그 (logcat + 파일)
├─ AppUpdateChecker.kt        GitHub 최신 릴리스 확인, 버전 비교
├─ AppUpdateManager.kt        새 버전 안내 → APK 다운로드 → 설치 화면
└─ SystemBarInsets.kt         상태바/내비게이션바 여백
```

## 빌드
요구 사항: Android Studio(JDK 17 이상 포함), Android SDK Platform 36

```powershell
# JAVA_HOME 이 없으면 Android Studio 내장 JDK 사용
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"

# local.properties 가 없으면 SDK 경로 지정 (git 에 올리지 않는 파일)
"sdk.dir=$($env:LOCALAPPDATA -replace '\\','\\')\\Android\\Sdk" | Out-File -Encoding ascii local.properties

.\gradlew.bat testDebugUnitTest assembleDebug
# 결과: app\build\outputs\apk\debug\app-debug.apk
```
- Tmap SDK 는 `https://devrepo.tmapadmin.com/repository/tmap-sdk-release/` 에서 받습니다.
- `debug.keystore` 는 저장소에 없습니다. 루트에 두면 그 키로, 없으면 안드로이드 기본 debug 키로 서명됩니다.

## Tmap App Key 발급 방법
이 앱은 Tmap 지도·안전운전 정보를 쓰기 위해 **SK open API 의 TMAP App Key** 가 필요합니다. (개인 사용은 무료 요금제로 충분)

1. [SK open API](https://openapi.sk.com/) 에 접속해 **회원가입 / 로그인**
2. 오른쪽 위 **대시보드** → **프로젝트 생성** (이름 예: `SafeDrive`)
3. 상단 상품 메뉴에서 **TMAP** 선택 → 사용할 API 를 고르고 **무료 요금제로 신청(구매)**
   - 최소: 지도·내비게이션(UI SDK) 관련 상품, **장소(POI) 검색** (설정의 "연동 테스트" 가 장소검색 API 로 확인함)
   - 신청할 때 위에서 만든 프로젝트를 선택
4. 대시보드 → 만든 프로젝트 → 왼쪽 메뉴 **Key** 에서 **App Key** 복사
5. 앱 **설정 → Tmap API App Key** 에 붙여넣기 → **연동 테스트** → "정상" 확인 → **저장**

> - App Key 칸이 비어 있으면 설정 화면에 **"App Key 가 없나요? SK open API 에서 발급받기 ›"** 링크가 보이고, 누르면 브라우저로 열립니다.
> - SK open API 화면 구성·메뉴 이름은 바뀔 수 있습니다. 막히면 사이트의 FAQ 나 1:1 문의를 이용하세요.
> - 무료 요금제는 하루 호출 수 제한이 있습니다. 한도를 넘으면 지도·안전운전 정보가 오지 않을 수 있습니다.

## 사용 방법
1. 설정에서 **Tmap App Key** 입력 → "연동 테스트" → 저장 (발급은 위 [Tmap App Key 발급 방법](#tmap-app-key-발급-방법) 참고)
2. OPTECH 기기를 폰 핫스팟 또는 같은 Wi-Fi 에 연결
3. "시작" → 연결 점이 🟢 "수신 확인됨" 이면 정상

## 업데이트
- 앱을 켜면 GitHub 최신 릴리스를 확인해, 더 높은 버전이 있으면 **새 버전 안내 → 다운로드 → 설치** 순서로 안내합니다.
- 설정 화면 오른쪽 아래 버전(예: `v1.0.4`)을 누르면 직접 확인할 수 있습니다.
- 처음 한 번은 이 앱의 "출처를 알 수 없는 앱 설치" 허용이 필요합니다.

## 로그
설정 → "로그 기록 사용" 을 켜면 기록됩니다.
- 앱: 설정 → "로그 파일 다운로드"
- PC: `adb logcat -s SafeDriveBridge`

## 참고
- 수신부: https://github.com/OPTECH-KR/openpilot/tree/optech-hkg-dev
- 참고 구현: https://github.com/Rusiperso/RusiWay
- TMAP 개발자 문서: https://tmapapi.tmapmobility.com
