# SafeDriveBridge (안전운전 브릿지)

Tmap의 안전운전 정보(과속카메라, 구간단속, 과속방지턱, 도로 제한속도)를 **OPTECH openpilot**으로 보내는 Android 앱입니다. 받는 쪽은 [OPTECH-KR/openpilot](https://github.com/OPTECH-KR/openpilot/tree/optech-hkg-dev)의 `optech-hkg-dev` 브랜치입니다.

설치 파일(APK)은 [릴리스](https://github.com/skystory/SafeDriveBridge/releases)에 있습니다.

## 주요 기능

- Tmap 안전운전 데이터를 당근(Carrot) 프로토콜로 전송하고, OPTECH의 **수신 확인** 표시
- 보내는 네트워크 선택: 자동 / Wi-Fi(Wi-Fi Direct 포함) / 핫스팟 (무선 안드로이드 오토와 핫스팟을 함께 쓸 때)
- 화면 테마 선택: 어둡게 / 밝게 / 휴대폰 설정 따르기
- PIP 창과 [홈 화면 위젯](docs/GUIDE.md#홈-화면-위젯)
- 이동식 카메라 제외 또는 감속, 후면 단속 카메라 감속, Tmap 음성 음소거, 자동 시작
- 주행 중 OPTECH 연결이 끊기면 소리·진동 알림, [최근 주행 요약](docs/GUIDE.md#주행-요약)
- 차량 연동(선택): 헤드유닛의 [SafeDriveCarSender](https://github.com/skystory/SafeDriveCarSender)에서 차량 GPS·차속을 받아 거리 보정과 Tmap 위치 보조
- 앱 안에서 새 버전 확인과 설치

## 필요한 것

| 대상 | 조건 |
| --- | --- |
| 휴대폰 | Android 8.0 이상 |
| Tmap App Key | SK open API에서 무료로 발급 — [발급 방법](docs/GUIDE.md#tmap-app-key-발급-방법). 앱에 기본 키를 넣어 두는 방법은 [기본 키 넣기](docs/GUIDE.md#기본-키-넣어-배포하기) |
| OPTECH 기기 | 휴대폰 핫스팟 또는 같은 Wi-Fi에 연결 |

## 설치와 사용

1. `SafeDriveBridge-v<버전>.apk`를 설치합니다.
2. **설정**에 Tmap App Key를 넣고 **연동 테스트**가 "정상"이면 저장합니다.
3. OPTECH 기기를 휴대폰 핫스팟 또는 같은 Wi-Fi에 연결합니다.
4. **시작**을 누릅니다. 연결 점이 초록색 "수신 확인됨"이면 정상입니다.

위젯, 차량 연동, 로그, 업데이트는 [사용 안내](docs/GUIDE.md)에 있습니다.

## 안전을 위한 처리

| 처리 | 내용 |
| --- | --- |
| 새 데이터만 전송 | 같은 정보를 반복해 보내면 받는 쪽의 거리가 되돌아가므로 새 Tmap 데이터만 한 번 보냄 |
| 데이터 끊김 해제 | Tmap 데이터가 1.5초 이상 없으면 카메라 감속을 해제 |
| 카메라 거리 보정 | 재사용하는 카메라 정보는 속도 × 지난 시간만큼 거리를 줄임 |
| 분기점 오매칭 방지 | 제한속도가 낮아지면 4.5초(큰 폭은 7.5초) 이어질 때 반영, 진출 250m 이내는 바로 반영 |
| 터널·GPS 끊김 | 끊긴 동안과 돌아온 뒤 10초는 제한속도 하락을 보류 |
| 제한속도 출처 | 엔진의 `nRoadLimitSpeed`를 씀. EDC의 `limitSpeed`는 카메라 제한속도라 카메라 안내가 없을 때만 예비로 씀 |

## 폴더 구조

| 폴더 | 내용 |
| --- | --- |
| `app/` | 앱 소스와 단위 시험 |
| `gradle/`, `gradlew*`, `*.gradle.kts`, `gradle.properties` | Gradle 빌드 설정 |
| `tools/` | 빌드·배포 스크립트 |
| `docs/` | [사용 안내](docs/GUIDE.md), [소스 구성](docs/SOURCE.md) |
| `dist/` | 만들어진 설치 파일(저장소에 없음) |

## 빌드와 배포

Windows에서 Android Studio(JDK 17 이상)와 Android SDK Platform 36이 필요합니다.

| 명령 | 하는 일 |
| --- | --- |
| `build.bat` | 시험하고 빌드해 `dist/`에 `SafeDriveBridge-v<버전>.apk` 만들기 |
| `build.bat -Version 1.0.15` | 버전을 올리고 빌드 |
| `release.bat` | 작업 메모의 새 작업을 읽어 커밋·푸시하고, 새 버전이면 GitHub 릴리스까지 만들기 (관리자용) |
| `release.bat -DryRun` | 무엇을 올릴지 미리보기 |

서명 키 `keystore/debug.keystore`는 저장소에 없습니다. 직접 빌드할 때는 `.\gradlew.bat assembleDebug`를 쓰면 안드로이드 기본 디버그 키로 서명합니다.

## 저장소에 올리지 않는 것

서명 키, 작업 메모(`WORKLOG.md`), 빌드 결과(`dist/`, `build/`, `out/`), PC 설정, 로그는 올리지 않습니다. 규칙은 [`.gitignore`](.gitignore)에 있습니다. 설치 파일은 릴리스에서 받을 수 있습니다.

## 참고

- 참고 구현: https://github.com/Rusiperso/RusiWay
- TMAP 개발자 문서: https://tmapapi.tmapmobility.com
