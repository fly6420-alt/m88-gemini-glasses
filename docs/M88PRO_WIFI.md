# M88Pro 사진 Wi-Fi 전송 규격 (역분석 정리)

2026-12-09 M88Pro(`C4:01:01:00:08:BD`, 펌웨어 `0039003DV140`)의 BLE GATT 진단값과
공식 앱들을 역분석해 확인한 내용이다.

- **WheatAi** `com.jaga.ibraceletplus.wheatai` v1.0.36 (2026-12-09 분석)
- **Wheatpro** `com.wheatpro.app` v2.0.20-c (2026-12-10 분석, 사용자가 실제로 쓰는 앱)
  - 배포 API: `https://app.stwl-smart.com/api/app/application/getLastVersion?appCode=wheatpro&clientType=1`
  - 배포 APK: `https://earjoy-file.watchfun.cn/wsm/apk/Wheatpro-china-20261015141726-2.0.20-c-release.apk`
  - 두 앱은 **다른 앱**이지만, Wheatpro 안에 같은 SXR SDK(`com.sxr.sdk.ble.keepfit`)가 들어 있어
    M88Pro 프로토콜은 동일하다. Wheatpro 는 여기에 Bluetrum/DanHai·TuoBu 계열 스택을 더한 통합 앱이다.

## 채널

- `000056ff-…` — iBraceletPlus / SXR "keepfit" 메인 채널
  - `000033f3-…` write (앱 → 안경), `000033f4-…` notify (안경 → 앱)
  - 20바이트 고정 프레임, `byte[0] = opcode`, 나머지는 0 패딩
- `000057ff-…` — 같은 SDK RAW 채널 (`33f5`/`33f6`)
- `0000fa00-…` — Beken BLE Wi-Fi 프로비저닝(`ea01`/`ea02`/`ea05`/`ea06`). 사진 전송에는 쓰지 않는다
- `0000fef5-…` — Dialog/Renesas SUOTA(OTA). **쓰면 안 된다**

## 사진 전송 명령 (`0x54` 계열)

| 프레임 | 뜻 |
|---|---|
| `54 01 <idx> <17바이트>` | 보조 모드: 안경이 붙을 **휴대폰 핫스팟** SSID 조각. `idx` = (마지막 조각이면 `0x80`) \| 조각 번호 |
| `54 02 <idx> <17바이트>` | 보조 모드: 휴대폰 핫스팟 비밀번호 조각 |
| `54 04 <state> <ip0..3>` | (안경 → 앱) Wi-Fi 상태. **`state=1` = 안경 AP 가 열렸고 뒤 4바이트가 그 주소**(`192.168.48.1`), `state=2` = 안경이 네트워크에 붙어 자기 IP 를 받음 |
| `54 05` | 안경에 남은 사진/동영상 개수 조회 |
| `54 06 <n0..n3>` | (안경 → 앱) 남은 개수. **4바이트 리틀엔디언** |
| `54 07` | 사진 다운로드 완료 알림 (안경이 전송 모드를 정리) |
| `54 08` | 안경의 Wi-Fi 스캔 시작 (`54 09` 로 SSID 개수·조각이 온다) |
| `54 13 01` / `54 13 00` | **안경의 Wi-Fi AP 켜기 / 끄기** (`openWifiApMode`) + AP 상태 알림에도 같은 opcode |

프레임은 모두 20바이트로 0 패딩한다. 공식 앱은 `54 13`·`54 01/02` 를 **write with response** 로 보낸다.

### 진짜 진행 순서 (공식 앱 `Wheatpro` 기준, 2026-12-10 규명)

Wheatpro `BluetoothLeService.d(String)` 파서와 `com.wheatpro.app.manager.apwifi.WifiApConnector` 에서 확인:

1. 앱 → 안경: **`54 05`**(개수 조회) + **`54 13 01`** — "안경아, 네 Wi-Fi AP 를 켜라"
2. 안경 → 앱: **`54 04 01 c0a83001`** — "AP 켰고 내 주소는 `192.168.48.1`"
   (2026-12-10 08:54:58 실물 로그와 일치)
3. **휴대폰이 안경 AP 에 접속한다** — 공식 앱은 `WifiNetworkSpecifier`(Android 10+) 또는
   `WifiConfiguration`(9 이하)로 붙는다
   - SXR SDK 가 쓰는 값: SSID `<기기이름>-<MAC 끝4자리>` (예 `M88Pro-08BD`), 비밀번호 `12345678`
   - 사진 가져오기 화면(`connectP2pWifitoReceivePhoto`)이 넘기는 값: SSID `<기기이름>_P2P_WIFI`, 비밀번호 `123456789`
4. 안경 → 앱: **`54 04 02 <안경 IP>`** — 접속 완료 통지 (공식 앱은 이때 FTP 다운로드를 시작한다)
5. 그 IP 의 **FTP(포트 21)** 에 접속해 목록을 받고 파일을 내려받는다
6. `54 07`, `54 13 00` 으로 마무리

> **중요**: `54 04 02` 는 휴대폰이 안경 AP 에 **붙은 뒤에야** 온다. 휴대폰 핫스팟만 열어 두고
> 기다리면 `54 04 01` 만 반복되고 `54 04 02` 는 영원히 오지 않는다 — v2.3.3 까지의 실패 원인이다.

`54 01`/`54 02`(휴대폰 핫스팟 SSID·비밀번호 전송)는 **안경이 휴대폰 핫스팟에 붙는 다른 모드**용으로,
사진 가져오기의 기본 경로가 아니다. 기본 경로는 위의 "안경 AP → 휴대폰 접속" 이다.

## FTP 서버

공식 앱 `FtpDownloadTask` 호출부에 하드코딩된 값 그대로다.

- 호스트: 안경이 `54 04` 로 알려 준 IP (AP 모드에서는 `192.168.48.1`)
- 포트: **21**
- 사용자: **`bk7258`**
- 비밀번호: **`123456`**
- 모드: passive, binary (`TYPE I`), `listFiles()` 로 루트 목록, 파일마다 `retrieveFile`
- 공식 앱은 내려받은 뒤 `deleteFile` 로 안경에서 지운다. 이 앱은 **지우지 않는다**

이 앱은 Apache Commons Net 없이 `USER/PASS/TYPE/PASV/MLSD/LIST/RETR` 만 직접 구현했다
(`app/src/main/java/com/m88/gemini/media/GlassesFtp.kt`).

## 휴대폰 쪽 구현 (v2.3.4)

- **기본 경로**: `wifi/GlassesAp.kt` 가 `WifiNetworkSpecifier`(Android 10+) /
  `WifiConfiguration`(9 이하)로 안경 AP 에 접속하고, 그 네트워크에 묶인 `SocketFactory` 를 돌려준다.
  FTP 제어·패시브 소켓을 모두 이 팩토리로 열어 모바일 데이터로 새지 않게 한다.
  - SSID 후보: `<기기이름>-<MAC4>`/`12345678` → `<기기이름>_P2P_WIFI`/`123456789` → 기기 이름 그대로 →
    `Wheat-<MAC4>` → `Wheat_P2P_WIFI` → 같은 SSID 의 다른 비밀번호
  - 후보가 모두 실패하면 주변 Wi-Fi 를 훑어 **이름·MAC 끝자리·BSSID OUI** 가 안경과 맞는 SSID 를 찾아 시도한다
- **폴백**: 안경 AP 접속이 안 되면 v2.3.3 의 휴대폰 핫스팟 방식(`Wifi/ LocalHotspot`, `54 01`/`54 02`)으로
  자동 재시도한다. 화면의 핫스팟 설정 카드는 이 예비 경로용이다.
- 안드로이드 13+ 는 `NEARBY_WIFI_DEVICES`, 12 이하는 `ACCESS_FINE_LOCATION`(그리고 위치 서비스 켜짐)이 필요하다
- 받은 사진은 MediaStore `DCIM/M88글래스` 에 저장한다

## 이전 버전 기록

### v2.3.8 (2026-12-10) — BLE 연속 전송 BUSY(201) 수정

v2.3.7 실기기(삼성 Z Fold7 / Android 17) 로그: `📥 지금 안경 사진 가져오기` 를 누르면 대화 기록에
`안경 Wi-Fi(AP) 켜기 전송 실패 — 안경 연결을 확인해 주세요.` 가 뜨고 안경에는 `54 13 01` 이 전혀 닿지 않았다.

- 원인: `importViaGlassesAp()` 가 `54 05`(사진 개수) → `54 13 01`(Wi-Fi AP 켜기) 을
  `withResponse = true, gapMs = 150` 으로 보냈다. `WRITE_TYPE_DEFAULT` 쓰기는 스택이 `onCharacteristicWrite()`
  콜백을 줄 때까지 처리 중인데, v2.3.7 까지는 그 콜백을 기다리지 않고 150ms 뒤 다음 쓰기를 넣었다.
  안드로이드 13+ 는 이때 `BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY`(201) 로 **즉시** 실패시킨다.
  (v2.3.6 이전 안드로이드에서도 같은 구조라, 명령이 몰리면 같은 증상이 났다.)
- 수정 (`ble/BleWriteGate.kt`, `ble/GlassesBleClient.kt`):
  - `onCharacteristicWrite(gatt, characteristic, status)` 를 구현해 with-response 쓰기의 **실제 완료**(최대 1,500ms)를
    기다린 뒤 다음 프레임을 보낸다.
  - `gatt.writeCharacteristic()` 이 `BUSY(201)` 등으로 즉시 실패하면 120ms → 250ms → 400ms 쉬며 최대 4회 재시도한다.
  - `sendM88Frame()`·`sendM88Commands()` 모두 같은 `writeMutex` + `BleWriteGate` 경로를 타서 서로 겹치지 않는다.
  - 패킷 로그는 **실제 전송 성공 시에만** `… 보냄 (안경 확인)` 으로 남기고, 실패하면 상태 코드(201·133·시간 초과)를 남긴다.
  - `sendM88Commands()` 가 `Boolean` 을 돌려주고, `importViaGlassesAp()` 는 Wi-Fi 켜기 전송이 실패하면
    `wifiTurnedOn` 을 세우지 않고 바로 실패 처리한다(안 보낸 `54 13 00` 끄기로 안경 Wi-Fi 를 끄지 않게).
- 단위 테스트: `app/src/test/java/com/m88/gemini/ble/BleWriteGateTest.kt` (7개) — BUSY 재시도·4회 제한·
  완료 대기 시간·콜백 거절·`WRITE_NO_RESPONSE` 무대기 검증.

### v2.3.7 (2026-12-10) — 최신 사진 선택과 버튼 음악 재생 차단

v2.3.6 실기기에서 `안경 AP 접속 → FTP 125 전송 → Gemini 3.5 Flash Lite 설명` 파이프라인은 끝까지 동작했고,
사용자가 두 가지 불편을 알려 왔다.

**① "방금 찍은 게 아냐" — 엉뚱한 사진을 설명**

- 안경 RTC 가 맞지 않아 목록이 `perm=…;modify=20980115235620;size=258698; 19700115235618.jpeg` 처럼 **미래 시각(2098년)** 을 준다.
  `fetchNewPhotos()` 가 `modifiedMs` 내림차순으로 정렬한 뒤 `.reversed()` 해서, 앞에 올라온 2098년(예전) 사진이 **마지막 항목**이 되었고
  `describeImportedPhoto()` 의 `lastOrNull()` 이 그 사진을 골랐다.
- 새 `media/PhotoOrder.kt`: ① `modify=` 가 2024~2030년이면 그 값 ② 아니면 파일명의 14자리(`yyyyMMddHHmmss`) ③ 둘 다 아니면 "시각 없음"
  (파일명 큰 순 → 목록 뒤 순). 신뢰 등급(수정시각 > 파일명 > 없음) 순으로 묶어 **최신 먼저** 돌려준다.
- `fetchNewPhotos()` 는 이제 **최신 먼저** `List<ImportedPhoto>` 를 돌려주고 `describeImportedPhoto()` 는 `firstOrNull()` 을 쓴다.
  대화 기록에 `📷 설명할 사진: <파일명> — n장 중 최신, <기준>` 이 남고, Logcat 에는 받은 목록의 정렬 상태가 찍힌다.
- 안경 버튼 자동 가져오기는 `limit = 1`(최신 1장), 수동 '지금 가져오기'는 10장 유지.

**② "안경버튼누르면 노래가 계속 나와" — AVRCP 재생 키**

- 안경 터치 버튼이 `KEYCODE_MEDIA_PLAY`/`PLAY_PAUSE` 를 보내 마지막으로 재생하던 앱(삼성 뮤직·유튜브 뮤직)이 저절로 재생됐다.
- `service/MediaButtonGuard.kt`: 안경 BLE 연결 중(=앱 실행 중) 표준 `MediaSession` 을 `STATE_PLAYING` 으로 활성화하고,
  `PLAY`/`PLAY_PAUSE`/`HEADSETHOOK`/`PAUSE`/`STOP` 을 소비(`return true`)한다. 재생 키는 `MediaButtonDispatcher.onPress()` 로 이어
  앱 동작(대화 토글/사진 설명)을 부른다. 다음 곡·볼륨 키는 통과시킨다. 오디오 포커스·출력 경로는 건드리지 않는다.
- 설정 토글 **🔇 안경 버튼으로 음악이 재생되지 않게 막기**(prefs `block_glasses_media_buttons`, 기본 true).
  대화 중에는 기존 `AssistantService` 세션도 같은 신호를 받는다.
- `service/MediaKeyPolicy.kt`: 어떤 키를 소비/트리거할지 순수 함수로 분리(단위 테스트).

**③ 대화 없이도 버튼으로 사진 설명**

- `captureWithGlasses()`(파란 버튼)는 M88Pro 일 때 대화 여부와 무관하게 `importGlassesPhotos(auto = true)` 로 최신 사진을 가져와 설명한다.
- 안경 버튼 한 번: 대화 중이면 마이크 토글, 대기 중이면 최신 안경 사진을 가져와 `analyzePhotoInStandby()`(REST + TTS)로 설명.
  새 사진이 없으면 10분 내 갤러리 사진으로 대신 설명하고, 없으면 대화를 시작한다.
- 단위 테스트 30개 통과(PhotoOrderTest 7, MediaKeyPolicyTest 3 추가).

### v2.3.6 (2026-12-10) — FTP 125 전송 시작 + REST 기본 모델

- 데이터 전송 시작 응답을 `150` 만 정상으로 보던 것을 RFC 959 1xx 전체(`125 Data connection already open; transfer starting.` 포함)로 확장 (`RETR`·`MLSD`·`LIST`).
- REST 기본 모델을 `gemini-3.5-flash-lite` 로 바꾸고, 404 면 예비 모델로 자동 재시도.

### v2.3.5 (2026-12-10) — MLSD 파일명 파싱 수정 (실기기 사진 가져오기 성공)

실기기에서 안경 AP 접속·`192.168.48.1` FTP 접속·목록 조회까지 성공했고, 사진 요청만 실패했다:

```
안경 Wi-Fi(AP) 가져오기 실패: 사진 요청 거부
(perm=-rwxrwxrwx;modify=20980115235620;size=258698; 19700115235618.jpeg): 501 Unknown error.
```

- **원인**: 안경 FTP 서버는 `MLSD` 에 RFC 3659 형식으로 답한다 — 사실(fact) 구역 `key=value;…;`, 그 뒤 **한 칸 공백**, 그 뒤가 파일명.
  v2.3.4 의 `mlSd()` 는 **첫 번째 `;`** 뒤를 모두 파일명으로 삼아 `RETR` 에 줄 전체를 넘겼고, 서버가 `501 Unknown error` 로 거절했다
- **수정**: `GlassesFtp.parseListLine()` 하나로 `MLSD`·`LIST` 응답을 모두 해석한다
  - 구분자는 **`; `(세미콜론+공백)** — 사실 값에는 공백이 없으므로 파일명에 `;`·공백이 있어도 안전하다
  - `size=` 로 크기, `modify=`(`yyyyMMddHHmmss`, UTC) 로 수정시각을 채운다 (같은 사진 재수신 판단·최신순 정렬에 쓴다)
  - `type=dir`, 없으면 `perm`(디렉터리는 `e` 가 있고 `r` 이 없다) 으로 디렉터리를 구분해 사진 후보에서 뺀다
  - `ls -l` 형식 `LIST` 줄, 파일명만 오는 `NLST` 줄도 같은 함수로 받는다
- **`RETR` 이름 정리**: 목록 줄 전체가 들어와도 `fileNameOnly()` 가 `; ` 뒤 파일명만 남긴다. 개행 문자가 있으면 명령 주입을 막기 위해 거부한다
- **하위 폴더 대비**: 사진이 루트에 없을 때만 `DCIM`·`PHOTO`·`Photos`·`IMG`·`PIC`·`100MEDIA` 를 `CWD` 로 확인하고,
  경로째 `RETR` 을 거절하는 서버에는 그 폴더로 들어가 파일명만으로 다시 시도한다 (`CDUP` 으로 복귀). 루트에 사진이 있으면 예전과 똑같이 루트만 읽는다
- **검증**: 로컬 `./gradlew assembleDebug` 성공, 단위 테스트 12개 통과
  (`GlassesFtpListParseTest` 10개 + 가짜 FTP 서버로 목록→다운로드를 끝까지 돌리는 `GlassesFtpDownloadTest` 2개 —
  서버가 받은 `RETR` 인자가 정확히 `19700115235618.jpeg` 인지까지 확인)

### v2.3.3 (2026-12-10) — 핫스팟 대역 우회

- 임시 핫스팟이 5GHz 로 열리면 안경(2.4GHz 전용)이 못 붙는 문제를 피하려고
  **📶 2.4GHz 모바일 핫스팟 직접 지정** 을 넣었다 (`use_custom_hotspot` 등으로 저장)
- 열린 핫스팟의 대역·채널·휴대폰 주소를 대화 기록에 남기고, 2.4GHz 가 아니면 안내를 띄웠다
- 계기: 08:54:58 로그에서 `54 04 01 c0a83001` 뒤 29초 동안 `54 04 02` 가 오지 않고
  `192.168.48.2~254` 를 4회 훑어도 FTP 를 못 찾았다 → **v2.3.4 에서 원인(안경 AP 에 붙어야 함)을 바로잡았다**

### v2.3.2 (2026-12-10) — 상태 1 조기 종료 수정

- `54 04 01` 만 받고 대기를 끝내던 버그를 고쳤다 (그때는 상태 1 = "접속 중" 으로 해석)
- 핫스팟 reservation 을 닫은 직후 바로 다시 열면 실패할 수 있어 300ms 여유를 둔다

## 아직 확인하지 못한 것

- M88Pro 의 AP SSID 실제 값 — 공식 앱 코드상 두 가지 규칙(`<이름>-<MAC4>`, `<이름>_P2P_WIFI`)이 있어
  앱은 둘 다 시도하고, 실패하면 주변 Wi-Fi 검색으로 찾는다
- 안경 AP 가 2.4GHz 인지 5GHz 인지 (공식 앱은 대역을 지정하지 않는다)
- 안드로이드가 `WifiNetworkSpecifier` 접속 시 띄우는 시스템 확인 창의 기기별 동작
- 파일 이름 규칙과 한 번에 받을 수 있는 개수 제한 (이 앱은 최신 10장까지 받는다)
