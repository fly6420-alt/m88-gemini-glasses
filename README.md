# M88 × Gemini Live — 안경으로 듣고 말하고 물어보는 한국어 AI

M88 AI 스마트 안경을 **Google Gemini Live API**와 연결해서, 안경 마이크로 말하고 안경 스피커로
제미나이의 대답을 듣는 **실시간 양방향 한국어 음성 대화** 앱입니다.
안경으로 찍은 사진을 제미나이가 **무엇인지 설명**해 주고, HeyCyan/Oudmon 계열 펌웨어라면
**앱에서 안경 카메라 셔터를 직접 눌러** 바로 물어볼 수도 있습니다.

- 언어: Kotlin + Jetpack Compose (Gradle Kotlin DSL)
- 최소 사양: Android 8.0(API 26) 이상
- 대상: 개인용 사이드로드(직접 설치) 앱
- 확인된 안경: **M88 (Beken BK7258 / Wheat AI 계열)** — BLE UUID 자동 진단으로 어떤 펌웨어든 대응

---

## 1. 무엇이 되나요?

| 기능 | 설명 |
|---|---|
| 실시간 음성 대화 | 안경 마이크 → Gemini Live(16kHz PCM) → 24kHz 음성 응답 → 안경 스피커 |
| **모드 프리셋** | 🤖 AI 비서 / 🌐 실시간 통역 / 🧮 문제 풀이 — 시스템 프롬프트가 바뀝니다 |
| **🔇 말 멈추기** | 제미나이가 말하는 중에 눌러 즉시 끊기 (`AudioTrack` flush). "그만", "멈춰", "조용히"라고 말해도 멈춥니다 |
| **🎙 음성 촬영 트리거** | "찍어" 라고 말하면 안경으로 한 장 찍어 설명 (BLE 직접 촬영이 되는 안경에서) |
| **🕶️ 안경으로 바로 찍어 물어보기** | 앱 버튼 → BLE 로 안경 카메라 촬영 → 썸네일 수신 → 제미나이가 안경 스피커로 설명 |
| **BLE UUID 진단** | 어떤 안경이든 연결하면 모든 GATT 서비스/캐릭터리스틱 UUID 를 모아 **한 번에 복사** |
| **새 사진 자동 설명 (기본 켜짐)** | 안경으로 찍어 갤러리에 들어온 사진을 자동 감지 → 제미나이가 바로 설명 |
| 갤러리 사진 질문 | 이미 있는 사진을 골라 "이거 뭐야?" 질문 |
| 지금 화면 물어보기 | 휴대폰 카메라 앱으로 바로 찍어서 질문 |
| 대화 기록 | 사용자가 한 말 / 제미나이가 한 말을 화면에 자막처럼 표시 |
| API 키 저장 | SharedPreferences에 저장(이 기기에만) |

---

## 2. 준비물

1. **M88 안경** — 휴대폰과 블루투스로 페어링 (BLE 연결을 위해 앱에서 한 번 더 연결합니다)
2. **Android 휴대폰** (Android 8.0 이상)
3. **Gemini API 키** — [Google AI Studio](https://aistudio.google.com/apikey)에서 무료 발급
4. **Android Studio** (Ladybug 이상 권장, JDK 17 포함)

---

## 3. Android Studio에서 열고 실행하기

1. Android Studio → **File → Open** → 이 폴더(`m88-gemini-glasses`) 선택
2. 처음 열면 **Gradle Sync**가 자동으로 실행됩니다. (인터넷 필요, 라이브러리 다운로드)
   - JDK가 맞지 않다는 메시지가 나오면 **File → Settings → Build, Execution, Deployment → Build Tools → Gradle → Gradle JDK**를 **17**로 지정
3. 휴대폰을 USB로 연결하고 **개발자 옵션 → USB 디버깅**을 켭니다
4. 상단 기기 목록에서 휴대폰 선택 → **Run ▶**
5. APK만 필요하면 **Build → Build Bundle(s)/APK(s) → Build APK(s)**
   결과물: `app/build/outputs/apk/debug/app-debug.apk`

> 이 폴더에는 Gradle Wrapper(`gradlew`, `gradle-wrapper.jar`)가 포함되어 있어
> 터미널에서 `./gradlew assembleDebug` 로도 빌드할 수 있습니다.

---

## 4. M88 안경 연결 (두 갈래)

M88 안경은 두 가지 방식으로 앱과 연결됩니다. **둘 다 켜 두는 것이 가장 좋습니다.**

### 4-1. 소리(통화) 연결 — 대화용
1. 안경을 켜고 휴대폰 **설정 → 연결된 기기 → 새 기기 페어링**에서 M88을 선택
2. 페어링 후 M88 항목을 눌러 **통화 오디오 / 미디어 오디오**가 모두 켜져 있는지 확인
   - 안경은 헤드셋(HFP) 프로파일로 잡혀야 마이크와 스피커를 앱이 가져갈 수 있습니다
3. 앱 상단 **글래스** 줄에 연결된 기기 이름과 **오디오** 경로가 표시됩니다

### 4-2. BLE 연결 — 카메라 제어·진단용
1. 앱의 **안경 BLE 연결** 카드에서 **🔍 주변 안경 찾기** 를 누릅니다
2. 목록에서 `M88…`, `M02S…` 처럼 **안경?** 표시가 붙은 기기를 눌러 연결합니다
3. 연결되면 상태 줄에 `M88 … 연결됨` 이 표시되고, 명령 채널이 있으면 **배터리 %** 가 나옵니다
4. **BLE UUID 진단 보기** 를 누르면 이 안경의 모든 서비스/캐릭터리스틱 UUID 가 정리되어 나옵니다

> Android 12 이상에서는 첫 연결 때 **근처 기기** 권한을 허용해야 합니다.
> 위치 권한은 요구하지 않습니다(`neverForLocation`).

---

## 5. Gemini API 키 넣기

1. [Google AI Studio → API keys](https://aistudio.google.com/apikey) 에서 키 생성
2. 앱 → **설정 · Gemini API 키** 를 펼치고 키를 붙여넣기 (자동 저장)
3. 모델 이름은 기본값 그대로 두면 됩니다:
   `gemini-2.5-flash-native-audio-preview-12-2025`
   - 확실하지 않을 때는 **이 키로 쓸 수 있는 실시간 모델 확인 →** 을 누르면 목록을 가져와
     지금 모델이 없을 경우 자동으로 쓸 수 있는 모델로 바꿔 줍니다
4. **● 실시간 대화 시작** → 첫 실행 시 **마이크** 권한 허용

> 키는 휴대폰 안(SharedPreferences)에만 저장되며 외부로 전송되지 않습니다.
> 다만 APK를 남에게 건네면 키도 함께 보이므로, 나눠 줄 때는 키를 지우고 주세요.

---

## 6. 사용법

### 6-1. 모드 프리셋 (🤖 / 🌐 / 🧮)

화면 위쪽 칩으로 대화 목적을 바꿉니다. 모드를 바꾸면 시스템 프롬프트가 새로 적용되며,
대화 중이었다면 **자동으로 잠깐 다시 연결**됩니다(1초 내외).

| 모드 | 하는 일 |
|---|---|
| 🤖 **AI 비서** (기본) | 사물, 메뉴판, 약 봉투·성분표, 손글씨 메모를 읽어 설명하고, 이어서 환율·영업시간 같은 추가 질문에 답합니다 |
| 🌐 **실시간 통역** | 상대의 외국어를 들으면 바로 자연스러운 한국어로 통역합니다. 내가 한국어로 말하면 상대 언어로 통역합니다 |
| 🧮 **문제 풀이** | 수학·수능·퀴즈 문제를 "첫째, 둘째" 식으로 단계별로 풀고 마지막에 정답을 말합니다 |

### 6-2. 실시간 대화 + 말 멈추기
- **● 실시간 대화 시작** → **대화 중** 표시가 되면 안경에 대고 말하세요
- 제미나이가 말하는 중에 말을 시작하면 자동으로 끊고 듣습니다(끼어들기)
- **🔇 말 멈추기** 버튼을 누르면 재생 중인 목소리가 즉시 멈춥니다
- 말로도 멈출 수 있습니다: **"그만", "멈춰", "조용히", "스톱"** 이라고 하면 재생이 끊깁니다
  (멈춘 뒤 새로 말을 시작하면 다시 들립니다)

### 6-3. 안경으로 바로 찍어 물어보기 (BLE 직접 촬영)
1. **안경 BLE 연결** 카드에서 안경을 연결합니다
2. **● 실시간 대화 시작** 으로 대화를 켭니다
3. **🕶️ 안경으로 바로 찍어 물어보기** 를 누릅니다
4. 안경이 한 장 찍고, 앱이 BLE 로 썸네일(JPEG)을 받아 제미나이에게 보냅니다
5. **안경 스피커로** 무엇이 보이는지 설명이 들려옵니다

이 기능은 안경이 **HeyCyan/Oudmon 계열 BLE 명령 채널**(`de5bf728…`)을 가진 펌웨어일 때 동작합니다.
**BK7258(Wheat AI)** 펌웨어는 이 채널이 없을 수 있습니다. 그때는 아래 6-5 의 자동 설명을 쓰세요.

### 6-4. 음성 촬영 트리거 (🎙)
- **🎙 음성 촬영 트리거** 스위치를 켭니다
- 대화 중에 **"찍어", "찍을게", "지금 보고 있는"** 같은 말을 하면 자동으로 한 장 찍어 설명합니다
- BLE 직접 촬영이 안 되는 안경이면, 기록에 "안경 셔터로 찍으면 자동 설명됩니다" 안내만 남깁니다
- 연속 오작동을 막기 위해 8초에 한 번만 동작합니다

### 6-5. 새 사진 자동 설명 (BK7258의 기본 경로, 기본 켜짐)
1. **🕶️ 새 사진 자동 설명** 은 처음부터 **켜져 있습니다**. 사진 권한만 허용하면 됩니다
2. 카드의 **권한 허용** 을 누르고 → **모든 사진 허용** 선택
   - Android 14에서 "일부 사진만 허용"을 고르면 **새로 추가되는 사진은 볼 수 없습니다.**
     설정 → 앱 → M88 제미나이 → 사진 및 동영상 → **모든 사진 허용**으로 바꿔 주세요
3. 대화를 시작한 뒤 **안경 셔터로 사진을 찍습니다**
4. 사진이 휴대폰 갤러리(DCIM)로 동기화되면 앱이 1~2초 안에 감지해서
   자동으로 제미나이에게 보내고, **안경 스피커로 설명이 들려옵니다**

동작 방식:
- `MediaStore`의 이미지 목록에 `ContentObserver`를 등록해 **새로 추가된 사진 ID**를 감지
- 사진은 최대 1024px / JPEG 80%로 줄여 전송 (전송량·지연 최소화)
- 스크린샷은 자동 설명에서 제외, 4초 이내 연속 촬영은 한 장만 전송
- 대화가 켜져 있을 때만 동작합니다 (대화를 시작하는 순간 이미 있던 사진은 설명하지 않음)

### 6-6. BLE UUID 진단 (BK7258 안경용)
중국산 AI 안경은 같은 이름이라도 칩/펌웨어에 따라 BLE UUID 가 다릅니다.
이 앱은 **어떤 안경이든 연결만 하면** GATT 전체 목록을 정리해서 보여 줍니다.

1. **🔍 주변 안경 찾기** → 안경 연결
2. **🔎 BLE UUID 진단 보기** 로 내용 확인
3. **📋 BLE UUID 진단 복사** (큰 버튼) → 피클에게 붙여넣어 보내기

복사되는 내용에는 이런 것들이 들어 있습니다.

```
=== M88 안경 BLE GATT 진단 ===
시각 / 이름 / MAC / MTU / 휴대폰·Android 버전 / 광고 UUID
서비스 0000xxxx-0000-1000-8000-00805f9b34fb
  - 0000xxxx-…  [read,write,notify]
  …
판정: HeyCyan/Oudmon 명령 채널(de5bf728) 없음 — BK7258/Wheat AI 펌웨어일 가능성이 큽니다.
펌웨어: 펌웨어=… / 하드웨어=…
```

이 목록을 받으면 이 안경에 맞는 쓰기/알림 UUID 로 정확히 연결해 드릴 수 있습니다.

### 6-7. 갤러리 사진 / 지금 화면 물어보기
- **🖼 갤러리 사진** — 저장된 사진을 골라 질문
- **📷 지금 화면 물어보기** — 휴대폰 카메라 앱이 열리고, 찍은 사진을 바로 전송

---

## 7. BLE 직접 촬영 프로토콜 (개발 메모)

HeyCyan/Oudmon 계열 안경의 Large Data(직렬 포트) 채널을 역공학한 공개 자료
([pepebot-space/nisaetus](https://github.com/pepebot-space/nisaetus),
[FerSaiyan/Alternative-HeyCyan-App-and-SDK](https://github.com/FerSaiyan/Alternative-HeyCyan-App-and-SDK))를 따랐습니다.

| 항목 | 값 |
|---|---|
| 서비스 | `de5bf728-d711-4e47-af26-65e3012a5dc7` |
| 쓰기 (WRITE_NO_RESPONSE) | `de5bf72a-d711-4e47-af26-65e3012a5dc7` |
| 알림 (NOTIFY) | `de5bf729-d711-4e47-af26-65e3012a5dc7` |
| 프레임 | `BC | cmd | len(LE16) | crc16(LE16) | payload` |
| CRC | CRC-16/MODBUS (init `0xFFFF`, poly `0xA001`), payload 에 대해서만 |
| 빈 payload | CRC 자리를 `FF FF` 로 채움 |
| 조각내기 | 244바이트 초과 시 분할, MTU-3 만큼씩 WRITE_NO_RESPONSE |

| 동작 | 명령 |
|---|---|
| 배터리 | `cmd 0x42`, payload 없음 → 응답 `[레벨, 충전중]` |
| AI 사진 | `cmd 0x41`, `02 01 06 02 02 02` → `0x73` 알림 대기 → `cmd 0xFD` 썸네일 요청 → `FF D8` 부터 JPEG |
| 일반 사진 | `cmd 0x41`, `02 01 01` |

수신 쪽은 `0xBC` 를 찾고 길이를 읽어 `length + 6` 바이트가 모일 때까지 이어 붙입니다
(`GlassesProtocol.PacketAssembler`).

---

## 8. 권한 설명

| 권한 | 왜 필요한가 |
|---|---|
| 마이크 (`RECORD_AUDIO`) | 실시간 대화의 음성 입력 |
| 근처 기기 — 검색 (`BLUETOOTH_SCAN`, Android 12+) | 주변 안경 찾기 (`neverForLocation`) |
| 근처 기기 — 연결 (`BLUETOOTH_CONNECT`, Android 12+) | 연결된 안경 이름 확인, BLE 연결, 통화(SCO) 경로 전환 |
| 위치 (`ACCESS_FINE_LOCATION`, Android 11 이하만) | 그 버전에서 BLE 검색에 필요 |
| 사진 (`READ_MEDIA_IMAGES` / `READ_EXTERNAL_STORAGE`) | 새 사진 자동 설명 — 갤러리에 새로 추가된 사진 읽기 |
| 인터넷 | Gemini Live WebSocket 연결 |
| 오디오 설정 변경 (`MODIFY_AUDIO_SETTINGS`) | 통화 모드/SCO 전환 |

---

## 9. 문제 해결

| 증상 | 확인할 것 |
|---|---|
| 소리가 안경이 아니라 휴대폰에서 남 | 안경이 **통화(HFP)** 프로파일로 연결됐는지. 설정에서 M88 tap → 통화 오디오 켜기. **오디오** 줄이 `(통화 경로)`인지 확인 |
| 안경 마이크가 아니라 폰 마이크로 들림 | 위와 동일. 일부 기기는 SCO 연결에 1~2초 걸리므로 대화 시작 후 잠깐 기다리기 |
| `Gemini 연결 실패: HTTP 400/403` | API 키 오타/만료, 또는 키에 Live API 사용 권한이 없음. 새 키 발급 |
| `모델을 찾을 수 없습니다` | 모델 이름 확인 (`models/` 없이 이름만) 또는 키가 지원하지 않는 모델 |
| 대화가 10분쯤에 끊김 | Live 세션 길이 제한. 앱은 문맥 압축을 켜 두었지만, 서버가 `goAway`를 보내면 다시 시작 |
| **🕶️ 버튼을 눌러도 "명령 채널이 없습니다"** | 이 안경이 BK7258/Wheat AI 펌웨어입니다. **새 사진 자동 설명**을 쓰고, **BLE UUID 진단 복사**로 목록을 보내 주세요 |
| **BLE 목록에 안경이 안 보임** | ① 블루투스 켜짐 ② 근처 기기 권한 허용 ③ 안경이 다른 폰에 연결되어 있지 않은지 ④ 안경을 껐다 켜기 |
| **연결은 되는데 배터리가 안 나옴** | 그 펌웨어에 `de5bf728` 명령 채널이 없는 경우입니다(정상). UUID 진단을 보내 주세요 |
| 새 사진이 자동 설명되지 않음 | ① 사진 권한이 **모든 사진 허용**인지 ② 대화가 **대화 중** 상태인지 ③ 스크린샷이 아닌지 ④ **새 사진 자동 설명** 스위치가 켜져 있는지 |
| "그만"이라고 했는데 안 멈춤 | 한국어 인식 결과가 화면 기록에 나타나는지 확인. 안 되면 **🔇 말 멈추기** 버튼 사용 |
| 모드를 바꿨더니 대화가 끊김 | 정상입니다. 시스템 프롬프트를 바꾸려고 1초 내외로 자동 재연결합니다 |
| 카메라 버튼이 안 열림 | 휴대폰에 카메라 앱이 없거나 기본 카메라가 비활성. 갤러리 버튼 사용 |
| 소리가 끊기거나 지연 | 블루투스 SCO는 원래 통화 음질(모노)입니다. 가까이 두고, 다른 블루투스 기기 연결 해제 |

---

## 10. 프로젝트 구조

```
m88-gemini-glasses/
├── settings.gradle.kts / build.gradle.kts / gradle.properties
├── gradlew, gradlew.bat, gradle/wrapper/…
└── app/
    ├── build.gradle.kts
    └── src/main/
        ├── AndroidManifest.xml
        ├── res/… (테마, 아이콘, file_paths.xml)
        └── java/com/m88/gemini/
            ├── MainActivity.kt            # Compose 진입점
            ├── MainViewModel.kt           # 세션/모드/권한/로그/BLE/사진 상태 관리
            ├── audio/
            │   ├── AudioRouteManager.kt   # 안경(블루투스) 오디오 경로 전환
            │   ├── PcmRecorder.kt         # 16kHz 마이크 캡처
            │   └── PcmPlayer.kt           # 24kHz 재생 + 끼어들기/말 멈추기 flush
            ├── ble/
            │   ├── GlassesProtocol.kt     # 0xBC 프레임, CRC16-MODBUS, 재조립, JPEG 추출
            │   └── GlassesBleClient.kt    # BLE 스캔·연결·GATT 진단·AI 사진 촬영
            ├── gemini/
            │   └── GeminiLiveClient.kt    # BidiGenerateContent WebSocket
            ├── media/
            │   ├── PhotoWatcher.kt        # 새 사진 감지 (ContentObserver)
            │   └── PhotoPermissions.kt    # 사진 권한 처리
            ├── util/
            │   └── ImageUtils.kt          # 사진 축소/회전 → JPEG
            └── ui/
                ├── MainScreen.kt          # 화면 전체 (모드 칩, 말 멈추기, BLE 카드, 진단 창)
                └── theme/Theme.kt
```

### 통신 요약
- Gemini: `wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=…`
  - 보냄: `realtimeInput.audio` (mimeType `audio/pcm;rate=16000`, base64) / 사진은 `clientContent` + `turnComplete`
  - 받음: `serverContent.modelTurn.parts[].inlineData.data` (24kHz PCM base64), `interrupted`, `inputTranscription` / `outputTranscription`, `turnComplete`
- 안경: BLE `de5bf72a`/`de5bf729` 에 `0xBC` 프레임 (위 7장)

---

## 11. 빌드 확인에 대한 메모

이 프로젝트를 만든 작업 환경에는 **JDK/Android SDK가 설치되어 있지 않아 여기서 컴파일(APK 빌드)을 돌리지 못했습니다.**
대신 다음을 스크립트로 확인했습니다.

- Kotlin 파일별 괄호·문자열 균형 검사 (주석/문자열 제외 카운트)
- `AndroidManifest.xml` 및 `res/**/*.xml` XML 파싱
- `MainScreen` ↔ `MainViewModel` ↔ `UiState` ↔ `GlassesBleClient.Listener` 심볼 교차 검사
- `0xBC` 프레임/CRC16/재조립/JPEG 추출 로직을 같은 알고리즘으로 포팅해 자체 테스트
  (CRC-16/MODBUS 표준 체크값 `"123456789" → 0x4B37`, 20바이트씩 쪼갠 썸네일 재조립, 쓰레기 바이트 건너뛰기 등)

APK는 들어 있지 않습니다. Android Studio에서 처음 여는 시점에 Gradle 동기화와 빌드가 이루어지며,
만약 빌드 오류가 나면 메시지를 알려 주시면 바로 고쳐 드리겠습니다.

의존성 버전: AGP 8.7.3 / Gradle 8.9 / Kotlin 2.0.21 / Compose BOM 2024.10.01 / OkHttp 4.12.0
