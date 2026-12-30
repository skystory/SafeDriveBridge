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
- 화면 테마: 어둡게(기본) / 밝게 / 휴대폰 설정 따르기 (설정 → 앱 동작). 앱 화면·PIP 창·위젯에 함께 적용, Tmap 지도 색은 그대로
- [홈 화면 위젯](#홈-화면-위젯) (PIP 창과 같은 내용과 버튼)
- 설정: App Key 연동 테스트, 이동식 카메라 제외, 후면 단속 카메라 감속, Tmap 음성 음소거, 자동 PIP/자동 시작
- 차량 연동(선택): 헤드유닛 [SafeDriveCarSender](#차량-연동-safedrivecarsender) 의 차량 GPS·차속을 받아 화면 표시 + 거리 보정
- 로그 기록(선택) 및 로그 파일 다운로드

## 안전 관련 처리
| 처리 | 내용 |
|---|---|
| 새 데이터 1회 송신 | 같은 패킷을 반복하면 수신부 거리가 되돌아가므로, 새 Tmap 데이터만 1회 송신 |
| 데이터 끊김 해제 | Tmap 데이터가 1.5초 이상 없으면 기본값(-1) 송신 → 카메라 감속 해제 |
| 카메라 거리 보정 | 재사용하는 카메라 정보는 속도 × 경과시간만큼 거리 차감 (Tmap 속도 우선, 차량 차속 보정, 폰 GPS 예비) |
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
├─ CarDataReceiver.kt         차량 GPS·차속 받기 (SafeDriveCarSender, UDP 7726)
├─ CarDataPacket.kt           차량 패킷 해석, 중복 패킷 거르기
├─ HybridSpeedSelector.kt     거리 보정 속도 선택 (Tmap / 차량 / 폰 GPS)
├─ CarAckSender.kt            헤드유닛에 수신 확인(ACK)을 차량 Wi-Fi 로 보냄
├─ CarLocationHub.kt          받은 차량 GPS 를 Tmap 위치 제공자에 전달
├─ TmapCarAwareLocationProvider.kt  Tmap 위치 제공자 (폰 GPS, 없으면 차량 GPS)
├─ TmapLocationSourceSelector.kt    폰 GPS / 차량 GPS 선택 판단
├─ BridgeStateStore.kt        화면 공유 상태(StateFlow)
├─ BridgeSummary.kt           PIP 창·위젯이 함께 쓰는 요약 문구
├─ BridgeApplication.kt       앱 시작 때 저장된 테마 적용
├─ AppTheme.kt                화면 테마 (어둡게/밝게/휴대폰 설정), 지도를 다시 켜지 않고 색만 바꾸기
├─ BridgeWidgetProvider.kt    홈 화면 위젯: 시스템 알림, 버튼 누름 처리
├─ WidgetStartActivity.kt     위젯 시작 버튼: 화면 없이 바로 시작 / 앱이 꺼져 있으면 화면 열기
├─ BridgeWidgetUpdater.kt     홈 화면 위젯: 그리기, 갱신 간격, 앱이 죽었을 때 되돌리기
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

## 홈 화면 위젯
홈 화면 빈 곳 길게 누르기 → **위젯** → **safedrive** → 원하는 곳에 놓기

- PIP 창과 같은 내용: 연결 상태 점 · 제한속도 · 카메라 속도와 거리 · 도로명
- 처음 크기는 4×1 이고, 세로로 늘리면 글자가 큰 모양으로 바뀝니다.
- 버튼: 시작/중지, 앱 종료. 위젯의 다른 곳을 누르면 앱이 열립니다.
- 시작: 앱이 백그라운드에 떠 있으면 화면을 열지 않고 바로 시작합니다. 앱이 꺼져 있으면 Tmap 을 켜야 해서 앱 화면이 잠깐 열렸다가 홈 화면으로 돌아갑니다. (그 사이 화면을 만지거나 안내 창이 떠 있으면 앱 화면에 남음)
- 송신 중 최대 1초에 한 번 갱신하고, 화면이 꺼져 있으면 쉬었다가 켜지면 다시 그립니다.
- 앱이 비정상 종료되면 1~2분 안에 "중지됨"으로 바뀝니다. (예전 제한속도가 남지 않게)
- PIP 대신 위젯만 쓰려면 설정의 "앱에서 나갈 때"를 백그라운드로 바꾸세요.

## 차량 연동 (SafeDriveCarSender)
헤드유닛(NEMESIS)에 **SafeDriveCarSender** 패키지를 설치하면
차량 GPS·차속을 0.2초마다 폰으로 받을 수 있습니다.

1. 폰을 **차량 Wi-Fi(헤드유닛 핫스팟)** 에 연결
2. 설정 → 연결 → **"차량 데이터 받기"** 켜기 (기본 꺼짐)
   - 헤드유닛에서 한 번도 받은 적이 없으면 켤 때 **패키지 설치 안내**가 나옵니다. 한 번 받고 나면 더 나오지 않습니다.
3. 메인 화면 안전정보 아래에 차량 칸이 생기고(지도가 그만큼 줄어듦) 🟢 "수신 중" 이면 정상

> 켠 뒤 받기를 시작했는데 헤드유닛에서 **한 번도 받지 못하면**, 다음에 앱을 켤 때 "차량 데이터 받기"가 자동으로 꺼진 채 시작합니다.
> (패키지 미설치·차량 Wi-Fi 미연결 상태로 켜 둔 경우) 한 번이라도 받았으면 계속 켜져 있습니다.

| 표시 | 내용 |
|---|---|
| 1줄 | 수신 상태(수신 중 / 신호 대기 / 끊김 N초 전) + 차속 |
| 2줄 | 차량 GPS 위치 · 고도 · 오차 · GPS 속도 |
| 3줄 | 보정에 쓰는 속도 · Tmap 속도 · 출처 |

**보정 속도 (하이브리드)**
- 평소에는 Tmap 속도를 씁니다.
- Tmap 속도가 없으면 → 차량 차속
- Tmap 속도와 차량 차속이 **10km/h 이상** 차이 나면 → 차량 차속 (7km/h 이하로 줄면 다시 Tmap)
- 차량 데이터가 1초 넘게 안 오면 차속은 쓰지 않고 Tmap → 폰 GPS 순서로 돌아갑니다.

**Tmap 위치 보조 (차량 GPS)**
- 앱을 켤 때 "차량 데이터 받기"가 켜져 있으면, 폰 GPS 가 3초 넘게 쓸 만한 위치(오차 30m 이하)를 못 줄 때 차량 GPS 위치를 1초마다 Tmap 에 넣습니다.
  (지하주차장 출발·주차장 진입·터널 — 폰 GPS 첫 위치까지 1~2분 걸려 Tmap 이 멈추던 문제)
- 폰 GPS 가 다시 잡히면 바로 폰 GPS 로 돌아갑니다. 차량 위치를 넣는 동안 화면 차량 칸에 "Tmap 위치로 사용 중"이 표시됩니다.
- 실행 중에 "차량 데이터 받기"를 켜면 이 보조는 앱을 다시 켤 때부터 적용됩니다.
- 헤드유닛 화면의 "수신 확인"(ACK)은 차량 Wi-Fi 로 보냅니다. (차량 Wi-Fi 에 인터넷이 없어 폰이 모바일 데이터를 기본으로 써도 헤드유닛에 닿게)
- 송신하는 안전정보(카메라 종류·제한속도 값) 자체는 그대로 Tmap 값입니다. 차속은 카메라 거리 차감과 제한속도 변화 판단(분기점 오매칭 방지)에만 씁니다.
- 계기판 속도는 실제 속도보다 조금 높게 나오는 차가 많습니다.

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
