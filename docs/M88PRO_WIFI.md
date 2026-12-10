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
