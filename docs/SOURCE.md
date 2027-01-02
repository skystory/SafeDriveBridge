# SafeDriveBridge 소스 구성

```
app/src/main/java/com/optech/safedrivebridge/
├─ MainActivity.kt            메인 화면, Tmap SDK 초기화, PIP, 앱 종료
├─ SettingsActivity.kt        설정, App Key 연동 테스트, 로그 다운로드
├─ OptechBridgeService.kt     포그라운드 서비스: 비콘 수신 / UDP 송신 / 수신 확인
├─ TmapDataExtractor.kt       EDC Bundle + 엔진 RG 데이터 → OptechNaviState
├─ OptechNaviPayload.kt       OptechNaviState → Carrot JSON
├─ CarrotPayloadSelector.kt   송신 시점 결정 (새 데이터 1회 / 오래되면 해제)
├─ SdiPriority.kt             1차·2차 안전정보 순서, 이동식 카메라를 고정식으로 바꾸기
├─ RoadLimitStabilizer.kt     제한속도 분기점 오매칭 방지
├─ TmapPoiSearchClient.kt     App Key 연동 테스트 (TMAP 장소검색 API 1건 호출)
├─ DefaultTmapKey.kt          숨긴 기본 Tmap 키(XOR+Base64)를 되돌려 옴
├─ BuiltInKeyUsageGuard.kt    기본 키 하루 사용량(인증·장소검색) 집계·경고·한도 판단
├─ LocalNetworkSockets.kt     Wi-Fi / 핫스팟별 송신 소켓
├─ GpsSpeedTracker.kt         예비 속도(GPS)
├─ CarDataReceiver.kt         차량 GPS·차속 받기 (SafeDriveCarSender, UDP 7726)
├─ CarDataPacket.kt           차량 패킷 해석, 중복 패킷 거르기
├─ HybridSpeedSelector.kt     거리 보정 속도 선택 (Tmap / 차량 / 폰 GPS)
├─ CarAckSender.kt            헤드유닛에 수신 확인(ACK)을 차량 Wi-Fi 로 보냄
├─ CarLocationHub.kt          받은 차량 GPS 를 Tmap 위치 제공자에 전달
├─ TmapCarAwareLocationProvider.kt  Tmap 위치 제공자 (폰 GPS, 없으면 차량 GPS)
├─ TmapLocationSourceSelector.kt    폰 GPS / 차량 GPS 선택 판단
├─ OptechLinkMonitor.kt       OPTECH 끊김 감시 (이동 중 알림 판단, 끊김 통계)
├─ OptechLossNotifier.kt      주행 중 연결 끊김 알림 (소리·진동)
├─ CarDisconnectExitTimer.kt  차량 연결이 끊긴 뒤 자동 종료할 때 판단
├─ DriveSummaryRecorder.kt    주행 요약 모으기·글 만들기
├─ BridgeStateStore.kt        화면 공유 상태(StateFlow)
├─ BridgeSummary.kt           PIP 창·위젯이 함께 쓰는 요약 문구
├─ BridgeApplication.kt       앱 시작 때 저장된 테마 적용, 휴대폰 다크 모드 변경 감지
├─ AppTheme.kt                화면 테마 (어둡게/밝게/휴대폰 설정), 지도를 다시 켜지 않고 색만 바꾸기
├─ BridgeWidgetProvider.kt    홈 화면 위젯: 시스템 알림, 버튼 누름 처리
├─ WidgetStartActivity.kt     위젯 시작 버튼: 화면 없이 바로 시작 / 앱이 꺼져 있으면 화면 열기
├─ BridgeWidgetUpdater.kt     홈 화면 위젯: 그리기, 갱신 간격, 앱이 죽었을 때 되돌리기
├─ BridgePrefs.kt             설정 저장
├─ BridgeLog.kt               로그 (logcat + 파일)
├─ VerboseLogThrottle.kt      같은 내용의 상세 로그 줄이기
├─ AppUpdateChecker.kt        GitHub 최신 릴리스 확인, 버전 비교
├─ AppUpdateManager.kt        새 버전 안내 → APK 다운로드 → 설치 화면
└─ SystemBarInsets.kt         상태바/내비게이션바 여백
```

## 기본 키 숨김

기본 Tmap 키를 APK 평문에 두지 않으려고 XOR 로 섞어 Base64 로 넣습니다.

| 파일 | 내용 |
| --- | --- |
| `app/build.gradle.kts` | `local.properties` 의 `tmap.default.key` 를 읽어, XOR 로 섞고 Base64 로 만들어 `BuildConfig.TMAP_DEFAULT_KEY_ENC` 에 넣음 |
| `DefaultTmapKey.kt` | 위 값을 되돌려(Base64→XOR) 기본 키를 한 번만 만든다 |

- 키는 `local.properties` 에서 **빌드할 때만** 읽습니다. 소스·git 에는 없습니다.
- 키가 없으면 빈 값이 들어가 빈 키가 됩니다. (앱은 개인 키 입력을 받음)
- NDK·CMake 는 필요 없습니다. `app/src/main/cpp` 폴더는 더는 쓰지 않으니 지워도 됩니다.

## 화면 디자인

색·크기·모양은 아래 파일에 모아 둡니다. 화면(layout)에는 색 값이나 모서리 크기를 직접 적지 않고 여기 이름을 씁니다.

| 파일 (`app/src/main/res/`) | 내용 |
| --- | --- |
| `values/palette.xml` | 테마별 실제 색 값 |
| `values/colors.xml`, `values-night/colors.xml` | 화면에서 쓰는 색 이름 (밝게 / 어둡게) |
| `values/dimens.xml` | 모서리, 여백, 버튼 높이 |
| `values/styles.xml` | 글자 5단계, 카드, 버튼(주요·보조), 입력칸, 선택 상자, 스위치, 탭, 안내 창 |

- 화면 테마는 실행 중에 색만 바꿉니다. 새 화면을 만들면 `MainActivity`·`SettingsActivity` 처럼 `onConfigurationChanged` 에서 `AppTheme.copyThemeColors` 를 부릅니다.
- 버튼 바탕색은 `app:backgroundTint`(또는 스타일)로 지정합니다. `android:backgroundTint` 로 적으면 실행 중 테마를 바꿀 때 색이 잘못 옮겨집니다.
- 새 안내 창은 `MaterialAlertDialogBuilder` 로 만듭니다.
