# M88Pro 사진 Wi-Fi 전송 규격 (역분석 정리)

2026-12-09, 사용자가 가진 **M88Pro** (`C4:01:01:00:08:BD`, 펌웨어 `0039003DV140`)의
BLE GATT 진단값과 공식 앱 **WheatAi**(`com.jaga.ibraceletplus.wheatai`, SDK `com.sxr.sdk.ble.keepfit`)을
역분석해 확인한 내용이다. 공식 앱의 `BluetoothLeService`·`FtpDownloadTask` 자바 코드를 직접 읽어
프레임 바이트와 FTP 접속 정보를 확인했다.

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
| `54 01 <idx> <17바이트>` | 핫스팟 SSID 조각. `idx` = (마지막 조각이면 `0x80`) \| 조각 번호 |
| `54 02 <idx> <17바이트>` | 핫스팟 비밀번호 조각 |
| `54 04 <state> <ip0..3>` | (안경 → 앱) Wi-Fi 상태. `state=2` 이면 접속 완료, 뒤 4바이트가 안경의 IPv4 |
| `54 05` | 안경에 남은 사진/동영상 개수 조회 |
| `54 06 <count>` | (안경 → 앱) 남은 개수 |
| `54 07` | 사진 다운로드 완료 알림 (안경이 전송 모드를 정리) |
| `54 13 01` / `54 13 00` | 안경 Wi-Fi 켜기 / 끄기 |

프레임은 모두 20바이트로 0 패딩한다. 공식 앱은 `54 13`과 `54 01/02`를 **write with response** 로 보낸다.

### 진행 순서 (공식 앱과 같음)

1. 휴대폰 핫스팟(공식 앱은 사용자가 켠 2.4GHz 핫스팟을 고르게 한다) 준비
2. `54 01…` 로 SSID, `54 02…` 로 비밀번호 전송
3. `54 13 01` 로 안경 Wi-Fi 켜기
4. 안경이 `54 04 02 <ip>` 로 자기 IP 를 알려 준다
5. 그 IP 의 **FTP(포트 21)** 에 접속해 목록을 받고 파일을 내려받는다
   (핫스팟이 막 열려 목록이 비어 있으면 400ms 뒤 최대 2번 더 조회한다)
6. `54 07`, `54 13 00` 으로 마무리

## FTP 서버

공식 앱 `FtpDownloadTask` 호출부에 하드코딩된 값 그대로다.

- 호스트: 안경이 `54 04` 로 알려 준 IP
- 포트: **21**
- 사용자: **`bk7258`**
- 비밀번호: **`123456`**
- 모드: passive, binary (`TYPE I`), `listFiles()` 로 루트 목록, 파일마다 `retrieveFile`
- 공식 앱은 내려받은 뒤 `deleteFile` 로 안경에서 지운다. 이 앱은 **지우지 않는다**

이 앱은 Apache Commons Net 없이 `USER/PASS/TYPE/PASV/MLSD/LIST/RETR` 만 직접 구현했다
(`app/src/main/java/com/m88/gemini/media/GlassesFtp.kt`).

## 휴대폰 쪽 구현

- `WifiManager.startLocalOnlyHotspot()` 으로 앱이 직접 임시 핫스팟을 연다 (2.4GHz 를 선호하지만
  이 SDK 의 컴파일 스텁에는 대역 지정 API 가 없어 안드로이드 기본값을 쓴다)
- 안드로이드 13+ 는 `NEARBY_WIFI_DEVICES`, 12 이하는 `ACCESS_FINE_LOCATION` 권한이 필요하다
- 받은 사진은 MediaStore `DCIM/M88글래스` 에 저장한다

## 아직 확인하지 못한 것

- 이 펌웨어가 `54 04` 를 **자동으로** 보내는지, 아니면 특정 명령 뒤에만 보내는지
  (공식 앱은 `getWifiState()` 가 no-op 이고 `AUTO_DOWNLOAD` 기본값이 true 라, 자동 통지로 보인다)
- 안드로이드가 5GHz 임시 핫스팟을 열면 안경이 붙지 못한다(안경은 2.4GHz 전용). 그 경우
  "안경이 핫스팟에 붙지 않았습니다" 로그가 남는다
- 파일 이름 규칙과 한 번에 받을 수 있는 개수 제한 (이 앱은 최신 12장까지 받는다)
