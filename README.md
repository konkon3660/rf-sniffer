# AI 안경 전파 탐지기

ESP32가 주변 블루투스(BLE)·Wi-Fi(2.4GHz) 신호를 듣고 시험장에 새로 나타난 무선 기기를 찾아, BLE로 감독관의 안드로이드 앱에 알리는 프로토타입.

시험 전 빈 교실에서 30초 동안 기준선(원래 있던 신호)을 기록하고, 그 뒤 새로 생긴 신호만 경고한다. 주변 신호는 듣기만 하고, 장치가 내보내는 전파는 앱 연결용 BLE뿐이다.

## 구조

```
android/                       Android Studio 프로젝트 (감독관 앱)
firmware/radio_detector_app/   ESP32 Arduino 스케치 (radio_detector_app.ino)
```

## 앱 (`android/`)

- AGP 9.5.1 (내장 Kotlin, `kotlin-android` 플러그인 없음), Gradle 9.7.1
- compileSdk 37 (이 PC에 설치된 SDK), targetSdk 36, minSdk 26, 패키지 `com.example.aidetector`
- 외부 라이브러리 없음 (안드로이드 기본 BLE API와 `org.json`만 사용)

| 파일 | 역할 |
|---|---|
| `DetectorBle.kt` | 장치 검색·연결, MTU 247 요청, 알림 켜기, 명령 쓰기 대기열, 알림 조각을 JSON 줄로 조립. 끊기면 2초 뒤 재연결 |
| `MainActivity.kt` | 화면(레이아웃 XML 없이 코드로 생성)과 상태. 하단 탭 4개(감시·기기·기록·설정), 전체 화면 4개(탐지기 연결·빈 교실 기억·경고·찾기), 허용 되돌리기(4초), 기록 저장(`log.jsonl`)·공유, 알림 방식(화면·진동·소리) 설정, 권한 요청 |
| `Widgets.kt` | 직접 그리는 부품: 색(`C`), 스코프(거리 고리·기기 점·파동·훑기·맥동), 찾기 원형 게이지, 소리 막대, 감지 범위 그림 |
| `res/drawable/ic_*.xml` | 선 아이콘 (디자인 시안의 SVG를 옮긴 것) |
| `res/font/` | IBM Plex Sans KR, IBM Plex Sans Condensed (SIL OFL 1.1, `android/FONT-LICENSE-OFL.txt`) |
| `AndroidManifest.xml` | Android 12+ `BLUETOOTH_SCAN`(neverForLocation)·`BLUETOOTH_CONNECT`, 11 이하 `ACCESS_FINE_LOCATION` |

빌드: `android/`를 Android Studio로 열고 Run, 또는 `android/`에서 `gradlew assembleDebug`.

발표 때 폰 화면 띄우기: 폰을 USB로 연결하고 [scrcpy](https://github.com/Genymobile/scrcpy)를 실행하면 노트북에 폰 화면과 소리가 나온다 (Android 11+).

## 펌웨어 (`firmware/radio_detector_app/`)

- 보드: ESP32 DevKitC (ESP32-WROOM-32). ESP32-C5도 같은 코드로 컴파일됨 (C5는 5GHz도 감시, 내장 RGB LED 사용)
- Arduino IDE 2 + 보드 패키지 `esp32 by Espressif Systems` **4.0.0 이상** (3.x면 `#error`로 멈춤)
- 보드 `ESP32 Dev Module`, Partition Scheme **Huge APP (3MB No OTA/1MB SPIFFS)** (기본값이면 Sketch too big)
- 추가 라이브러리 없음
- arduino-cli FQBN: `esp32:esp32:esp32:PartitionScheme=huge_app` (C5는 `esp32:esp32:esp32c5:PartitionScheme=huge_app`)
- 경고 LED(선택): GPIO2 → 220Ω → LED → GND. 핀은 코드 위쪽 `PIN_LED`
- 실험하며 조정할 값(가까움 기준 -72dBm, 전송 판정 초당 40프레임, 기준선 30초 등)은 코드 위쪽 '탐지 기준' 상수에 모여 있음
- 업로드가 `Connecting...`에서 멈추면 BOOT 버튼을 누른 채 다시 업로드. USB 칩은 CP2102(CP210x 드라이버) 또는 CH9102

## 장치 ↔ 앱 통신

Nordic UART Service, BLE 이름 `AI-Detector`. 같은 내용이 시리얼(115200)에도 나오고, 시리얼로 명령을 보내도 똑같이 동작한다.

| UUID | 방향 |
|---|---|
| `6E400001-B5A3-F393-E0A9-E50E24DCCA9E` | 서비스 |
| `6E400002-B5A3-F393-E0A9-E50E24DCCA9E` | RX: 앱 → 장치, 글자 명령 한 줄 (쓰기) |
| `6E400003-B5A3-F393-E0A9-E50E24DCCA9E` | TX: 장치 → 앱, JSON 한 줄 (알림) |

연결 순서: 연결 → MTU 247 → 서비스 찾기 → 알림 켜기(CCCD) → `HELLO` 전송. 알림을 켜기 전에 장치가 보낸 내용은 버려지므로 `HELLO`를 받은 뒤 장치가 hello·status·rows를 다시 보낸다.

**명령 (앱 → 장치, 대소문자 무관)**

| 명령 | 동작 |
|---|---|
| `HELLO` | hello·status·rows 바로 보내기 |
| `BASELINE` | 기준선 30초 기록 |
| `ACK` / `ACK <ble\|wifi> <mac>` | 지금 경고 모두 확인 처리 (LED 끔) / 그 기기만 확인 |
| `ALLOW <ble\|wifi> <mac>` | 허용 등록 (이후 경고 안 함) |
| `FIND <ble\|wifi> <mac>` / `FIND OFF` | 그 기기만 집중해서 듣기 / 끝 |
| `LIST` | 경고 목록 바로 보내기 |
| `ALL` | 지금 들리는 모든 기기를 `dev` 줄로 보내기 (경고 여부 무관, 시리얼 확인용) |
| `RESET` | 기준선·허용 목록·기록 모두 지우기 |
| `PING` | 연결 확인 → `{"ev":"ok","cmd":"PING"}` |
| `NEAR <dBm>` | 감지 범위 변경 (-100~-30, 기본 -72). 붐비는 곳에선 -60 정도로 올려 가까운 기기만 경고. 재부팅하면 기본값 |

**이벤트 (장치 → 앱, `ev` 필드)**

| `ev` | 언제 | 주요 필드 |
|---|---|---|
| `boot` | 부팅 | `t` |
| `hello` | 연결·`HELLO` | `fw`, `name` |
| `status` | 1초마다 | `ble`, `wifi`, `alerts`, `base`(0 없음/1 있음/2 기록 중), `left`, `find`, `near`, `drop` |
| `rows` + `row` × n | 3초마다, 최대 10줄 | `rows`: `n`, `total` |
| `alert` | 새 경고 순간 | `row`와 같음 |
| `find` | 찾기 중 0.3초마다 | `src`, `mac`, `seen`, `rssi`, `age` |
| `baseline_start` / `baseline_done` / `ack` / `reset` | 해당 명령·상태 변화 | `t` |
| `ok` / `err` | 명령 처리 후 | `cmd` |

`sum` (3초마다): 경고 중이 아닌, 지금 들리는 기기의 요약. `k` = 종류별 대수 배열(펌웨어 `Kind` 순서, 앱의 `ICON_OF`·`GROUP_OF`와 맞춰야 함), `d` = 기기마다 `[rssi+128][주소 해시]` 2바이트를 이은 hex (최대 160대, 스코프 점 위치).

`row`·`alert` 필드: `i`, `why`, `sev`, `src`(`ble`/`wifi`), `mac`, `rssi`, `ch`, `rate`(초당 프레임), `ki`(종류 번호, `Kind` 순서), `kind`(사람이 읽는 기기 종류, 예: "무선 이어폰", "휴대폰 핫스팟"), `name`(기기가 알린 이름: BLE 이름·공유기 SSID·WPS 기기 이름, UTF-8), `acked`, `live`, `age`(초).

| `why` | 앱 표시 | `sev` |
|---|---|---|
| `GLASSES` | AI안경? (스마트안경 제조사 BLE 회사 ID) | 3 |
| `P2P` | 직접연결 (Wi-Fi Direct) | 3 |
| `TX` | 전송중 (초당 프레임 급증) | 3 |
| `PERSONAL` | 휴대기기 | 2 |
| `HOTSPOT` | 핫스팟 | 2 |
| `WIFI_DEV` | 와이파이 | 2 |
| `BLE_NEW` | 블루투스 | 1 |

앱은 `sev` 3이면 0.6초, 2면 0.25초 진동하고 1은 목록에만 표시한다. 장치는 연결된 앱 폰의 BLE 주소를 자동으로 허용한다.

장치 쪽 송신: 못 보낸 알림은 4KB 대기열에 쌓아 `loop()`마다 이어 보내고, 넘치면 줄 단위로 버린다(`status`의 `drop`).

## 실물 확인 (2026-12-09, ESP32-WROOM-32 + Galaxy S24 Android 17, 집)

- 확인됨: `neverForLocation` 설정으로 폰이 장치를 찾아 연결. 앱 연결을 유지한 채 BLE 스캔·Wi-Fi 감시 동시 동작 (약 2분, `drop` 0)
- 확인됨: 기준선 → 새 기기 경고 → 앱 목록 표시
- 오탐 많음: 아파트에서 기준선 뒤 35초에 경고 6건. 휴대기기가 BLE·Wi-Fi 주소를 주기적으로 바꿔 같은 기기가 새 기기로 보임. 교실에서 `NEAR_RSSI`를 올려 가며 조정 필요

## 실물에서 아직 확인 안 한 것

- 오래 켜 두었을 때 안정성, 실제 탐지 거리, 여러 폰 기종에서의 연결
- AI안경 회사 ID(`GLASSES_IDS`)가 실제 Ray-Ban Meta 등에서 잡히는지
- 기본 ESP32는 2.4GHz만 들음. 시연용 핫스팟은 2.4GHz로 (iPhone은 '호환성 최대화')
- 감독관 폰은 Wi-Fi를 끌 것 (BLE 주소만 자동 허용됨)
