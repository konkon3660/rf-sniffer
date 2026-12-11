// AI 안경 전파 탐지기 — ESP32 펌웨어
//
// 주변 BLE 광고와 2.4GHz Wi-Fi 프레임을 듣기만 하고(수동 스캔, 무차별 모드),
// 기준선(빈 교실 30초)에 없던 기기가 가까이 나타나면 경고한다.
// 경고는 BLE Nordic UART Service(이름 AI-Detector)와 시리얼(115200)로 JSON 한 줄씩 보낸다.
// 통신 규칙은 README.md 참고.
//
// 보드 패키지: esp32 by Espressif Systems 4.0.0 이상 (새 BLE API: BLE.h, BLEStream)
// 파티션: Huge APP (3MB No OTA/1MB SPIFFS)

#include <Arduino.h>
#include <BLE.h>
#include <WiFi.h>
#include <esp_wifi.h>
#include <algorithm>

#if ESP_ARDUINO_VERSION < ESP_ARDUINO_VERSION_VAL(4, 0, 0)
#error "보드 패키지 esp32 4.0.0 이상이 필요합니다 (도구 > 보드 > 보드 매니저)"
#endif

// ======================================================================== 탐지 기준 (실험하며 조정)
int            nearRssi     = -72;    // 이보다 강하면(가까우면) 경고 대상. 실행 중 NEAR 명령으로 바꿈
const int      TX_RATE_FPS  = 40;     // 초당 데이터 프레임이 이 이상이면 '전송중'
const uint32_t BASELINE_MS  = 30000;  // 기준선 기록 시간
const uint32_t LIVE_MS      = 30000;  // 이 시간 안에 들린 기기만 '지금 있음'
const uint32_t HOP_MS       = 200;    // Wi-Fi 채널 하나에 머무는 시간
const int      PIN_LED      = 2;      // 경고 LED (GPIO2 → 220Ω → LED → GND)

// BLE 제조사 회사 ID (Bluetooth SIG Assigned Numbers). 실물로 확인 후 조정.
const uint16_t GLASSES_IDS[]  = {0x01AB, 0x058E, 0x0D53, 0x03C2};  // Meta, Meta Technologies, Luxottica, Snap
const uint16_t PERSONAL_IDS[] = {0x004C, 0x0075, 0x00E0, 0x0006};  // Apple, Samsung, Google, Microsoft

// 사람이 알아볼 기기 종류. 뒤로 갈수록 구체적: 한 기기에서 여러 단서가 나오면 더 구체적인 쪽을 남긴다.
enum Kind : uint8_t {
  K_NONE, K_WIFI, K_BLE, K_WIFI_DEV, K_ROUTER, K_WIFI_MOBILE, K_GOOGLE, K_APPLE, K_SAMSUNG, K_WINDOWS,
  K_COMPUTER, K_TAG, K_EARBUDS, K_WATCH, K_PHONE, K_DIRECT, K_HOTSPOT, K_GLASSES,
};
const char *KIND_STR[] = {
  "알 수 없는 기기", "와이파이 신호", "블루투스 기기", "와이파이 기기", "와이파이 공유기·핫스팟",
  "휴대폰·노트북 (와이파이)", "안드로이드·구글 기기", "애플 기기 (아이폰·맥 등)", "삼성 갤럭시 기기", "윈도우 노트북·PC",
  "노트북·컴퓨터", "분실물 추적 태그", "무선 이어폰", "스마트워치", "휴대폰", "와이파이 다이렉트 (기기끼리 직접 연결)",
  "휴대폰 핫스팟", "스마트 안경 의심",
};
const size_t NAME_LEN = 32;  // 바이트. SSID 최대 길이와 같음 (한글 10자)

#if CONFIG_SOC_WIFI_SUPPORT_5G
const uint8_t CHANNELS[] = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 36, 40, 44, 48, 149, 153, 157, 161};
#else
const uint8_t CHANNELS[] = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13};
#endif

// ======================================================================== 기기 표
const char *FW = "1.0";
const char *NAME = "AI-Detector";

enum Why : uint8_t { W_NONE, W_BLE_NEW, W_WIFI_DEV, W_PERSONAL, W_HOTSPOT, W_TX, W_P2P, W_GLASSES };
const char *WHY_STR[] = {"", "BLE_NEW", "WIFI_DEV", "PERSONAL", "HOTSPOT", "TX", "P2P", "GLASSES"};
const uint8_t WHY_SEV[] = {0, 1, 2, 2, 2, 3, 3, 3};

enum : uint16_t {  // Dev.flags
  F_BASE = 1, F_ALLOWED = 2, F_ALERT = 4, F_ACKED = 8,
  F_AP = 16, F_CLIENT = 32, F_P2P = 64, F_GLASSES = 128, F_PERSONAL = 256,
};

struct Dev {
  uint8_t mac[6];
  uint8_t src;  // 0 ble, 1 wifi
  int8_t rssi;
  uint8_t ch;
  uint8_t why;
  uint16_t flags;
  uint16_t frames;  // 이번 측정 구간의 데이터 프레임 수
  uint16_t rate;    // 초당 데이터 프레임
  uint32_t last, alertAt;
  uint8_t kind;
  char name[NAME_LEN + 1];  // 기기가 스스로 알린 이름 (BLE 이름, 공유기 SSID, WPS 기기 이름)
};
const int MAX_DEV = 300;  // ponytail: 꽉 차면 오래된 것부터 덮어씀. 붐비는 곳이면 늘리거나 PSRAM 보드로
Dev devs[MAX_DEV];
int devCount = 0;

// 콜백(BLE/Wi-Fi 작업)에서 loop로 넘기는 관측 한 건
struct Obs {
  uint8_t src, mac[6], ch;
  int8_t rssi;
  uint16_t flags;
  uint8_t data;  // 1 = 데이터 프레임 (전송률 계산용)
  uint8_t kind;
  char name[NAME_LEN + 1];
};
QueueHandle_t obsQ;
uint32_t obsDropped = 0;  // 대기열이 넘쳐 버린 관측 수 (대략값이면 충분)

// ======================================================================== 상태
BLEStream bleSerial(512);
BLEScan scan;
uint8_t base = 0;  // 0 없음, 1 있음, 2 기록 중
uint32_t baseStart = 0;
int findIdx = -1;
uint8_t chIdx = 0;
uint32_t chSince = 0;

volatile bool peerJoined = false;
uint8_t peerMac[6];
volatile bool peerLeft = false;
volatile uint16_t peerHandle = 0;
volatile uint8_t byeReason = 0;  // 마지막 연결 끊김 이유 (블루투스 오류 코드. 0x08 = 응답 시간 초과)

// 보낼 줄 대기열 (BLE 알림이 밀리면 쌓았다가 loop마다 이어 보냄)
char txq[8192];
size_t txLen = 0;
uint32_t txDropped = 0;

// ======================================================================== 작은 도구
String macStr(const uint8_t *m) {
  char s[18];
  snprintf(s, sizeof s, "%02x:%02x:%02x:%02x:%02x:%02x", m[0], m[1], m[2], m[3], m[4], m[5]);
  return s;
}

bool parseMac(const char *s, uint8_t *m) {
  unsigned v[6];
  if (sscanf(s, "%x:%x:%x:%x:%x:%x", &v[0], &v[1], &v[2], &v[3], &v[4], &v[5]) != 6) return false;
  for (int i = 0; i < 6; i++) m[i] = v[i];
  return true;
}

// JSON 문자열에 넣어도 안전하게 복사 (SSID·BLE 이름은 아무 바이트나 올 수 있음).
// 한글 등 UTF-8은 살리고, 깨진 바이트·제어문자·따옴표는 '_'로, 글자 중간에서는 자르지 않는다.
void cleanName(char *dst, const uint8_t *s, size_t n) {
  size_t i = 0, j = 0;
  while (i < n && s[i]) {
    uint8_t c = s[i];
    size_t k = c < 0x80 ? 1 : (c & 0xE0) == 0xC0 ? 2 : (c & 0xF0) == 0xE0 ? 3 : (c & 0xF8) == 0xF0 ? 4 : 0;
    bool ok = k && i + k <= n;
    for (size_t q = 1; ok && q < k; q++) ok = (s[i + q] & 0xC0) == 0x80;
    if (k == 1 && (c < 0x20 || c == '"' || c == '\\' || c == 0x7F)) ok = false;
    if (!ok) k = 1;
    if (j + k > NAME_LEN) break;
    if (ok) memcpy(dst + j, s + i, k);
    else dst[j] = '_';
    i += k, j += k;
  }
  dst[j] = 0;
}

// 이름에 드러나는 종류 (대소문자 무시)
uint8_t nameKind(const char *n, bool ap) {
  if (!n[0]) return K_NONE;
  if (strcasestr(n, "ray-ban") || strcasestr(n, "rayban") || strcasestr(n, "spectacles")) return K_GLASSES;
  if (ap) {  // 휴대폰 핫스팟 기본 이름: '홍길동의 iPhone', 'Galaxy S23 1A2B', 'AndroidAP_1234'
    const char *hot[] = {"iphone", "ipad", "galaxy", "android", "pixel", "hotspot", "핫스팟"};
    for (auto w : hot)
      if (strcasestr(n, w)) return K_HOTSPOT;
    return K_NONE;
  }
  if (strcasestr(n, "buds") || strcasestr(n, "airpods")) return K_EARBUDS;
  if (strcasestr(n, "watch")) return K_WATCH;
  return K_NONE;
}

bool inList(uint16_t id, const uint16_t *list, size_t n) {
  for (size_t i = 0; i < n; i++)
    if (list[i] == id) return true;
  return false;
}

void emit(const char *line) {
  Serial.println(line);
  if (!bleSerial.isConnected()) return;
  size_t n = strlen(line);
  if (txLen + n + 1 > sizeof txq) {  // 넘치면 줄째로 버린다
    txDropped++;
    return;
  }
  memcpy(txq + txLen, line, n);
  txq[txLen + n] = '\n';
  txLen += n + 1;
}

void flushTx() {
  if (!txLen) return;
  if (!bleSerial.isConnected()) {
    txLen = 0;
    return;
  }
  size_t sent = bleSerial.write((const uint8_t *)txq, min(txLen, (size_t)732));  // 한 번에 3조각(244B)까지
  if (sent) {
    memmove(txq, txq + sent, txLen - sent);
    txLen -= sent;
  }
}

void emitEv(const char *ev) {
  char b[64];
  snprintf(b, sizeof b, "{\"ev\":\"%s\",\"t\":%lu}", ev, millis());
  emit(b);
}

void emitCmd(const char *ev, const char *cmd) {
  char b[96];
  snprintf(b, sizeof b, "{\"ev\":\"%s\",\"cmd\":\"%s\"}", ev, cmd);
  emit(b);
}

// ======================================================================== 표 다루기
int findDev(uint8_t src, const uint8_t *mac) {
  for (int i = 0; i < devCount; i++)
    if (devs[i].src == src && !memcmp(devs[i].mac, mac, 6)) return i;
  return -1;
}

int addDev(uint8_t src, const uint8_t *mac) {
  int i = devCount < MAX_DEV ? devCount++ : -1;
  if (i < 0) {  // 꽉 참: 경고·허용·찾기 중이 아닌 것 중 가장 오래 안 들린 것을 덮어씀
    uint32_t oldest = UINT32_MAX;
    for (int k = 0; k < MAX_DEV; k++) {
      if ((devs[k].flags & (F_ALERT | F_ALLOWED)) || k == findIdx) continue;
      if (devs[k].last < oldest) oldest = devs[k].last, i = k;
    }
    if (i < 0) i = 0;
  }
  memset(&devs[i], 0, sizeof(Dev));
  devs[i].src = src;
  memcpy(devs[i].mac, mac, 6);
  return i;
}

uint8_t classify(const Dev &d) {
  if (d.src == 0) return (d.flags & F_GLASSES) ? W_GLASSES : (d.flags & F_PERSONAL) ? W_PERSONAL : W_BLE_NEW;
  if (d.flags & F_P2P) return W_P2P;
  if (d.rate >= TX_RATE_FPS) return W_TX;
  if (d.flags & F_AP) return W_HOTSPOT;
  if (d.flags & F_CLIENT) return W_PERSONAL;
  return W_WIFI_DEV;
}

void rowJson(char *b, size_t n, const char *ev, int i) {
  const Dev &d = devs[i];
  uint32_t now = millis();
  snprintf(b, n,
           "{\"ev\":\"%s\",\"i\":%d,\"why\":\"%s\",\"sev\":%d,\"src\":\"%s\",\"mac\":\"%s\",\"rssi\":%d,\"ch\":%d,"
           "\"rate\":%d,\"ki\":%d,\"kind\":\"%s\",\"name\":\"%s\",\"acked\":%d,\"live\":%d,\"age\":%lu}",
           ev, i, WHY_STR[d.why], WHY_SEV[d.why], d.src ? "wifi" : "ble", macStr(d.mac).c_str(), d.rssi, d.ch, d.rate,
           d.kind, KIND_STR[d.kind], d.name, (d.flags & F_ACKED) ? 1 : 0, (now - d.last < LIVE_MS) ? 1 : 0, (now - d.last) / 1000);
}

// 기준선에 없던 기기가 가까우면 경고. 이미 경고한 기기는 더 심각해졌을 때만 다시 알림.
void checkAlert(int i) {
  Dev &d = devs[i];
  if (base != 1 || (d.flags & (F_BASE | F_ALLOWED))) return;
  uint8_t w = classify(d);
  if (d.flags & F_ALERT) {
    if (WHY_SEV[w] <= WHY_SEV[d.why]) return;
  } else if (d.rssi < nearRssi) {
    return;
  }
  d.why = w;
  d.flags = (d.flags | F_ALERT) & ~F_ACKED;
  d.alertAt = millis();
  char b[400];
  rowJson(b, sizeof b, "alert", i);
  emit(b);
}

void observe(const Obs &o) {
  int i = findDev(o.src, o.mac);
  if (i < 0) i = addDev(o.src, o.mac);
  Dev &d = devs[i];
  d.rssi = o.rssi;
  d.ch = o.ch;
  d.last = millis();
  d.flags |= o.flags;
  if (o.data) d.frames++;
  if (o.kind > d.kind) d.kind = o.kind;
  if (o.name[0] && !d.name[0]) strcpy(d.name, o.name);
  if (base == 2) d.flags |= F_BASE;
  checkAlert(i);
}

// ======================================================================== BLE 스캔 콜백 (BLE 작업에서 실행)
void onBleResult(const BLEAdvertisedDevice &dev) {
  Obs o = {};
  o.src = 0;
  memcpy(o.mac, dev.getAddress().data(), 6);
  o.rssi = dev.getRSSI();
  o.kind = K_BLE;
  auto up = [&](uint8_t k) { if (k > o.kind) o.kind = k; };

  size_t n = 0;
  const uint8_t *m = dev.getManufacturerData(&n);
  if (n >= 2) {
    uint16_t id = m[0] | m[1] << 8;
    if (inList(id, GLASSES_IDS, sizeof GLASSES_IDS / 2)) o.flags |= F_GLASSES, up(K_GLASSES);
    if (inList(id, PERSONAL_IDS, sizeof PERSONAL_IDS / 2)) o.flags |= F_PERSONAL;
    if (id == 0x0075) up(K_SAMSUNG);
    if (id == 0x00E0) up(K_GOOGLE);
    if (id == 0x0006 && n >= 3 && m[2] == 0x01) up(K_WINDOWS);  // 윈도우 '기기 간 연결' 신호
    if (id == 0x004C) {
      // 애플 신호는 [종류][길이][내용] 묶음이 이어진다 (공개된 역분석 자료 기준)
      for (size_t i = 2; i + 1 < n; i += 2 + m[i + 1]) {
        uint8_t t = m[i];
        if (t == 0x07) {  // 에어팟 페어링 신호: 내용 둘째·셋째 바이트가 모델
          up(K_EARBUDS);
          uint16_t model = i + 4 < n ? m[i + 3] << 8 | m[i + 4] : 0;
          const char *mn = model == 0x0E20 || model == 0x1420 || model == 0x2420 ? "AirPods Pro"
                         : model == 0x0A20 ? "AirPods Max" : "AirPods";
          if (!o.name[0]) strcpy(o.name, mn);
        } else if (t == 0x12) {
          up(K_TAG);  // 나의 찾기 신호 (에어태그, 주인과 떨어진 애플 기기)
        } else if (t != 0x02) {
          up(K_APPLE);  // 0x02 아이비콘은 애플 아닌 비콘도 씀
        }
      }
    }
  }
  if (dev.haveAppearance()) switch (dev.getAppearance() >> 6) {  // 기기가 직접 알린 겉모양 분류
      case 1: up(K_PHONE); break;
      case 2: up(K_COMPUTER); break;
      case 3: up(K_WATCH); break;
      case 7: up(K_GLASSES); break;
      case 0x25: up(K_EARBUDS); break;
    }
  auto byUuid = [&](const BLEUUID &u) {
    if (u.bitSize() != 16) return;
    uint16_t v = u.toUint16();
    if (v == 0xFD5A || v == 0xFEED || v == 0xFEEC) up(K_TAG);  // 삼성 스마트태그, 타일
    if (v == 0xFE2C || v == 0xFEF3 || v == 0xFE9F) up(K_GOOGLE);
  };
  for (size_t i = 0; i < dev.getServiceUUIDCount(); i++) byUuid(dev.getServiceUUID(i));
  for (size_t i = 0; i < dev.getServiceDataCount(); i++) byUuid(dev.getServiceDataUUID(i));

  if (dev.haveName()) {
    String s = dev.getName();
    cleanName(o.name, (const uint8_t *)s.c_str(), s.length());
  }
  up(nameKind(o.name, false));
  if (xQueueSend(obsQ, &o, 0) != pdTRUE) obsDropped++;
}

// ======================================================================== Wi-Fi 무차별 모드 콜백 (Wi-Fi 작업에서 실행)
// WPS(와이파이 보호 설정) 속성: [종류 2][길이 2][값]. 휴대폰이 스스로 붙인 이름과 기기 분류가 들어 있다.
void parseWps(const uint8_t *p, int len, Obs &o) {
  while (len >= 4) {
    uint16_t t = p[0] << 8 | p[1], n = p[2] << 8 | p[3];
    if (n + 4 > len) break;
    if (t == 0x1011 && n) cleanName(o.name, p + 4, n);  // 기기 이름 (예: Galaxy S23)
    if (t == 0x1054 && n >= 2) {                         // 주 기기 분류: 1 컴퓨터, 10 전화기
      uint16_t cat = p[4] << 8 | p[5];
      if (cat == 10 && o.kind < K_PHONE) o.kind = K_PHONE;
      if (cat == 1 && o.kind < K_COMPUTER) o.kind = K_COMPUTER;
    }
    p += n + 4;
    len -= n + 4;
  }
}

// 정보 요소(IE)에서 SSID, Wi-Fi Direct(P2P) 표시, WPS를 찾는다.
// 프로브 요청의 SSID는 '찾고 있는 와이파이' 이름이지 기기 이름이 아니므로 ssidIsName=false.
void parseIEs(const uint8_t *p, int len, Obs &o, bool ssidIsName) {
  while (len >= 2) {
    uint8_t id = p[0], n = p[1];
    if (n + 2 > len) break;
    if (id == 0 && n > 0) {
      if (ssidIsName) cleanName(o.name, p + 2, n);
      if (n >= 7 && !memcmp(p + 2, "DIRECT-", 7)) o.flags |= F_P2P;
    }
    if (id == 221 && n >= 4 && p[2] == 0x50 && p[3] == 0x6F && p[4] == 0x9A && p[5] == 0x09) o.flags |= F_P2P;
    if (id == 221 && n >= 4 && p[2] == 0x00 && p[3] == 0x50 && p[4] == 0xF2 && p[5] == 0x04) parseWps(p + 6, n - 4, o);
    p += n + 2;
    len -= n + 2;
  }
}

void onWifiFrame(void *buf, wifi_promiscuous_pkt_type_t type) {
  const wifi_promiscuous_pkt_t *pkt = (const wifi_promiscuous_pkt_t *)buf;
  const uint8_t *f = pkt->payload;
  int len = pkt->rx_ctrl.sig_len - 4;  // FCS 제외
  if (len < 24) return;
  const uint8_t *ta = f + 10;  // 보낸 기기 주소
  if (ta[0] & 1) return;       // 그룹 주소는 기기가 아님

  Obs o = {};
  o.src = 1;
  memcpy(o.mac, ta, 6);
  o.rssi = pkt->rx_ctrl.rssi;
  o.ch = pkt->rx_ctrl.channel;

  // 주소 첫 바이트의 '임의 주소' 비트: 요즘 휴대폰·노트북은 와이파이 주소를 무작위로 바꿔 쓴다
  uint8_t client = (ta[0] & 2) ? K_WIFI_MOBILE : K_WIFI_DEV;
  o.kind = K_WIFI;
  uint8_t ftype = (f[0] >> 2) & 3, sub = (f[0] >> 4) & 15;
  if (ftype == 0) {               // 관리 프레임
    if (sub == 8 || sub == 5) {   // 비콘, 프로브 응답 → 공유기·핫스팟
      o.flags |= F_AP;
      o.kind = K_ROUTER;
      parseIEs(f + 36, len - 36, o, true);
    } else if (sub == 4) {        // 프로브 요청 → 휴대기기
      o.flags |= F_CLIENT;
      o.kind = client;
      parseIEs(f + 24, len - 24, o, false);
    } else if (sub == 13 && len >= 30 && f[24] == 4 && f[25] == 9 && f[26] == 0x50 && f[27] == 0x6F && f[28] == 0x9A) {
      o.flags |= F_P2P;           // Wi-Fi Direct 연결 협상 (공개 액션 프레임)
    }
  } else if (ftype == 2) {        // 데이터 프레임
    bool toDS = f[1] & 1, fromDS = f[1] & 2;
    if (toDS && !fromDS) o.flags |= F_CLIENT, o.kind = client;
    if (fromDS && !toDS) o.flags |= F_AP, o.kind = K_ROUTER;
    o.data = (sub == 0 || sub == 8);  // 실제 데이터만 (null 프레임 제외)
  } else {
    return;
  }
  uint8_t nk = nameKind(o.name, o.flags & F_AP);
  if (nk > o.kind) o.kind = nk;
  if ((o.flags & F_P2P) && o.kind < K_DIRECT) o.kind = K_DIRECT;
  if (xQueueSend(obsQ, &o, 0) != pdTRUE) obsDropped++;
}

void setChannel(uint8_t ch) {
  esp_wifi_set_channel(ch, WIFI_SECOND_CHAN_NONE);
}

// 채널을 떠나기 직전, 이번에 머무는 동안 들린 Wi-Fi 기기의 초당 프레임을 계산
// (라디오는 한 번에 한 채널만 들으므로 이번 구간의 프레임은 모두 이 채널 것)
void closeDwell(uint8_t ch, uint32_t ms) {
  if (!ms) return;
  for (int i = 0; i < devCount; i++) {
    Dev &d = devs[i];
    if (d.src != 1 || (d.ch != ch && !d.frames)) continue;
    d.rate = (uint32_t)d.frames * 1000 / ms;
    d.frames = 0;
    if (d.rate >= TX_RATE_FPS) checkAlert(i);
  }
}

// ======================================================================== 보내기
void sendStatus() {
  uint32_t now = millis();
  int nb = 0, nw = 0, na = 0;
  for (int i = 0; i < devCount; i++) {
    const Dev &d = devs[i];
    if (now - d.last < LIVE_MS) (d.src ? nw : nb)++;
    if ((d.flags & F_ALERT) && !(d.flags & F_ACKED)) na++;
  }
  int left = base == 2 ? (int)((BASELINE_MS - (now - baseStart) + 999) / 1000) : 0;
  char b[200];
  snprintf(b, sizeof b,
           "{\"ev\":\"status\",\"ble\":%d,\"wifi\":%d,\"alerts\":%d,\"base\":%d,\"left\":%d,\"find\":%d,\"near\":%d,\"drop\":%lu}",
           nb, nw, na, base, left, findIdx >= 0 ? 1 : 0, nearRssi, txDropped + obsDropped);
  emit(b);
}

// 경고 목록: 지금 있는 것 먼저, 심각한 것 먼저, 최근 것 먼저. 최대 10줄.
void sendRows() {
  static int idx[MAX_DEV];
  int total = 0;
  uint32_t now = millis();
  for (int i = 0; i < devCount; i++)
    if (devs[i].flags & F_ALERT) idx[total++] = i;
  std::sort(idx, idx + total, [&](int a, int b) {
    bool la = now - devs[a].last < LIVE_MS, lb = now - devs[b].last < LIVE_MS;
    if (la != lb) return la;
    if (WHY_SEV[devs[a].why] != WHY_SEV[devs[b].why]) return WHY_SEV[devs[a].why] > WHY_SEV[devs[b].why];
    return devs[a].alertAt > devs[b].alertAt;
  });
  int k = min(total, 10);
  char b[400];
  snprintf(b, sizeof b, "{\"ev\":\"rows\",\"n\":%d,\"total\":%d}", k, total);
  emit(b);
  for (int j = 0; j < k; j++) {
    rowJson(b, sizeof b, "row", idx[j]);
    emit(b);
  }
}

void sendFind() {
  if (findIdx < 0) return;
  const Dev &d = devs[findIdx];
  uint32_t age = millis() - d.last;
  char b[260];
  snprintf(b, sizeof b, "{\"ev\":\"find\",\"src\":\"%s\",\"mac\":\"%s\",\"ki\":%d,\"kind\":\"%s\",\"name\":\"%s\",\"seen\":%d,\"rssi\":%d,\"age\":%lu}",
           d.src ? "wifi" : "ble", macStr(d.mac).c_str(), d.kind, KIND_STR[d.kind], d.name, age < 2000 ? 1 : 0, d.rssi, age / 1000);
  emit(b);
}

// 감시 화면용 요약. 경고 중이 아닌, 지금 들리는 기기만 (경고 기기는 rows로 따로 감).
//   k: 종류별 대수 (Kind 순서)
//   d: 점 위치. 기기마다 [rssi+128][주소 해시] 2바이트를 hex로, 최대 160대
void sendSummary() {
  static char b[900];
  uint16_t k[sizeof KIND_STR / sizeof *KIND_STR] = {};
  uint32_t now = millis();
  int n = snprintf(b, sizeof b, "{\"ev\":\"sum\",\"d\":\""), dots = 0;
  for (int i = 0; i < devCount; i++) {
    const Dev &d = devs[i];
    if (now - d.last >= LIVE_MS || (d.flags & F_ALERT)) continue;
    k[d.kind]++;
    if (dots++ >= 160) continue;
    uint8_t h = 0;
    for (int j = 0; j < 6; j++) h = h * 31 + d.mac[j];
    n += snprintf(b + n, sizeof b - n, "%02x%02x", (uint8_t)(d.rssi + 128), h);
  }
  n += snprintf(b + n, sizeof b - n, "\",\"k\":[");
  for (size_t j = 0; j < sizeof k / sizeof *k; j++) n += snprintf(b + n, sizeof b - n, j ? ",%u" : "%u", k[j]);
  snprintf(b + n, sizeof b - n, "]}");
  emit(b);
}

// 지금 주변에 있는 모든 기기 (경고 여부와 무관). 시리얼에서 확인·발표 화면용.
void sendAll() {
  uint32_t now = millis();
  char b[400];
  for (int i = 0; i < devCount; i++) {
    if (now - devs[i].last >= LIVE_MS) continue;
    rowJson(b, sizeof b, "dev", i);
    emit(b);
  }
}

void sendHello() {
  char b[160];
  // up: 켜진 지 몇 초, rst: 마지막 재시작 이유(esp_reset_reason, 9 = 전원 부족), bye: 지난번 연결이 끊긴 이유
  snprintf(b, sizeof b, "{\"ev\":\"hello\",\"fw\":\"%s\",\"name\":\"%s\",\"up\":%lu,\"rst\":%d,\"bye\":%u}",
           FW, NAME, millis() / 1000, (int)esp_reset_reason(), byeReason);
  emit(b);
  sendStatus();
  sendRows();
  sendSummary();
}

// ======================================================================== 명령
void allow(uint8_t src, const uint8_t *mac) {
  int i = findDev(src, mac);
  if (i < 0) i = addDev(src, mac);
  devs[i].flags = (devs[i].flags | F_ALLOWED) & ~F_ALERT;
}

void command(char *line) {
  char *cmd = strtok(line, " \t\r");
  if (!cmd) return;
  for (char *p = cmd; *p; p++) *p = toupper(*p);
  char *a1 = strtok(nullptr, " \t\r"), *a2 = strtok(nullptr, " \t\r");
  uint8_t src = (a1 && !strcasecmp(a1, "wifi")) ? 1 : 0;
  bool srcOk = a1 && (!strcasecmp(a1, "ble") || !strcasecmp(a1, "wifi"));
  uint8_t mac[6];

  if (!strcmp(cmd, "HELLO")) {
    // 알림 켜기 전에 쌓인 줄은 버린다. 반쯤 보낸 줄이 있으면 '\n'으로 끊어 앱이 버리게 한다.
    txq[0] = '\n';
    txLen = 1;
    // 연결 유지 조건 완화: 와이파이 감청과 블루투스 스캔이 안테나를 나눠 쓰느라 앱 신호를 몇 초 못 받아도 끊지 않게
    // 간격 30~60ms, 끊김 판정 10초 (휴대폰 기본값은 보통 5초)
    BLEConnParams cp = {24, 48, 0, 1000};
    BLE.createServer().updateConnParams(peerHandle, cp);
    sendHello();
    return;
  } else if (!strcmp(cmd, "PING")) {
  } else if (!strcmp(cmd, "BASELINE")) {
    for (int i = 0; i < devCount; i++) devs[i].flags &= ~(F_BASE | F_ALERT | F_ACKED);
    base = 2;
    baseStart = millis();
    emitEv("baseline_start");
  } else if (!strcmp(cmd, "ACK")) {  // ACK = 모두 확인, ACK <ble|wifi> <mac> = 그 기기만
    bool one = srcOk && a2 && parseMac(a2, mac);
    int only = one ? findDev(src, mac) : -1;
    for (int i = 0; i < devCount; i++)
      if ((devs[i].flags & F_ALERT) && (!one || i == only)) devs[i].flags |= F_ACKED;
    emitEv("ack");
  } else if (!strcmp(cmd, "ALLOW") && srcOk && a2 && parseMac(a2, mac)) {
    allow(src, mac);
  } else if (!strcmp(cmd, "FIND") && a1 && !strcasecmp(a1, "off")) {
    findIdx = -1;
  } else if (!strcmp(cmd, "FIND") && srcOk && a2 && parseMac(a2, mac)) {
    findIdx = findDev(src, mac);
    if (findIdx < 0) findIdx = addDev(src, mac);
    if (src == 1 && devs[findIdx].ch) setChannel(devs[findIdx].ch);  // 그 기기 채널에 고정
  } else if (!strcmp(cmd, "NEAR") && a1 && atoi(a1) <= -30 && atoi(a1) >= -100) {
    nearRssi = atoi(a1);  // 시연장처럼 붐비는 곳에선 -60 정도로 올려 가까운 기기만 경고
    sendStatus();
  } else if (!strcmp(cmd, "LIST")) {
    sendRows();
  } else if (!strcmp(cmd, "ALL")) {
    sendAll();
  } else if (!strcmp(cmd, "RESET")) {
    devCount = 0;
    base = 0;
    findIdx = -1;
    for (auto &p : bleSerial.peers()) allow(0, p.getAddress().data());  // 연결된 폰은 다시 허용
    emitEv("reset");
  } else {
    emitCmd("err", cmd);
    return;
  }
  emitCmd("ok", cmd);
}

// 시리얼과 BLE 양쪽에서 한 줄씩 모아 명령 처리
void readLines(Stream &s, char *buf, size_t &n) {
  while (s.available()) {
    int c = s.read();
    if (c < 0) break;
    if (c == '\n' || c == '\r') {
      buf[n] = 0;
      if (n) command(buf);
      n = 0;
    } else if (n < 95) {
      buf[n++] = c;
    }
  }
}

// ======================================================================== LED
void setLed(bool on) {
  static int8_t cur = -1;
  if (cur == on) return;
  cur = on;
#ifdef RGB_BUILTIN
  rgbLedWrite(RGB_BUILTIN, on ? 255 : 0, 0, 0);
#else
  digitalWrite(PIN_LED, on);
#endif
}

// ======================================================================== setup / loop
void setup() {
  Serial.begin(115200);
#ifndef RGB_BUILTIN
  pinMode(PIN_LED, OUTPUT);
#endif
  setLed(false);
  obsQ = xQueueCreate(256, sizeof(Obs));

  // BLE: 앱 연결용 NUS 서버 + 주변 광고 수동 스캔
  BTStatus st = BLE.begin(NAME);
  if (!st) Serial.printf("BLE 시작 실패: %s\n", st.toString());
  BLE.setMTU(247);
  bleSerial.onConnect([](const BLEConnInfo &c) {
    memcpy(peerMac, c.getAddress().data(), 6);
    peerHandle = c.getHandle();
    peerJoined = true;
  });
  bleSerial.onDisconnect([](const BLEConnInfo &, uint8_t r) { byeReason = r; peerLeft = true; });
  st = bleSerial.begin(NAME);
  if (!st) Serial.printf("NUS 시작 실패: %s\n", st.toString());

  scan = BLE.getScan();
  scan.setActiveScan(false);  // 듣기만 (스캔 요청을 보내지 않음)
  scan.setInterval(100);
  scan.setWindow(50);         // 나머지 시간은 Wi-Fi와 앱 연결에 양보
  scan.setFilterDuplicates(false);
  scan.onResult(onBleResult);
  scan.start(0);

  // Wi-Fi: 어디에도 접속하지 않고 무차별 모드로 듣기만
  WiFi.persistent(false);
  WiFi.mode(WIFI_STA);
  WiFi.disconnect();
#if CONFIG_SOC_WIFI_SUPPORT_5G
  esp_wifi_set_band_mode(WIFI_BAND_MODE_AUTO);
#endif
  wifi_promiscuous_filter_t filt = {.filter_mask = WIFI_PROMIS_FILTER_MASK_MGMT | WIFI_PROMIS_FILTER_MASK_DATA};
  esp_wifi_set_promiscuous_filter(&filt);
  esp_wifi_set_promiscuous_rx_cb(onWifiFrame);
  esp_wifi_set_promiscuous(true);
  setChannel(CHANNELS[0]);
  chSince = millis();

  emitEv("boot");
}

void loop() {
  static char serBuf[96], bleBuf[96];
  static size_t serN = 0, bleN = 0;
  static uint32_t tStatus = 0, tRows = 0, tFind = 0, tClear = 0, tLock = 0;
  uint32_t now = millis();

  if (peerJoined) {  // 연결된 앱 폰의 BLE 주소는 자동 허용
    peerJoined = false;
    txLen = 0;
    allow(0, peerMac);
  }
  if (peerLeft) {
    peerLeft = false;
    txLen = 0;
  }

  Obs o;
  for (int k = 0; k < 64 && xQueueReceive(obsQ, &o, 0) == pdTRUE; k++) observe(o);

  readLines(Serial, serBuf, serN);
  readLines(bleSerial, bleBuf, bleN);

  if (base == 2 && now - baseStart >= BASELINE_MS) {
    base = 1;
    emitEv("baseline_done");
  }

  bool lockWifi = findIdx >= 0 && devs[findIdx].src == 1;
  if (lockWifi) {  // 찾기 중: 채널 고정, 1초마다 전송률 계산
    if (now - tLock >= 1000) {
      closeDwell(devs[findIdx].ch, now - tLock);
      tLock = now;
    }
  } else if (now - chSince >= HOP_MS) {
    closeDwell(CHANNELS[chIdx], now - chSince);
    chIdx = (chIdx + 1) % sizeof CHANNELS;
    setChannel(CHANNELS[chIdx]);
    chSince = tLock = now;
  }

  if (now - tStatus >= 1000) tStatus = now, sendStatus();
  if (now - tRows >= 3000) tRows = now, sendRows(), sendSummary();
  if (findIdx >= 0 && now - tFind >= 300) tFind = now, sendFind();
  if (now - tClear >= 5000) {  // 스캔 결과는 라이브러리 안에 계속 쌓이므로 주기적으로 비움
    tClear = now;
    scan.clearResults();
    if (!scan.isScanning()) scan.start(0);
  }

  bool unacked = false;
  for (int i = 0; i < devCount && !unacked; i++)
    unacked = (devs[i].flags & F_ALERT) && !(devs[i].flags & F_ACKED) && now - devs[i].last < LIVE_MS;
  setLed(unacked);

  flushTx();
  delay(2);
}
