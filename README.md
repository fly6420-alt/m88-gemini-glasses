# M88 × Gemini Live — 안경으로 듣고 말하고 물어보는 한국어 AI

M88 AI 스마트 안경을 **Google Gemini Live API**와 연결해서, 안경 마이크로 말하고 안경 스피커로
제미나이의 대답을 듣는 **실시간 양방향 한국어 음성 대화** 앱입니다.
안경으로 찍은 사진을 제미나이가 **무엇인지 설명**해 주고, HeyCyan/Oudmon 계열 펌웨어라면
**앱에서 안경 카메라 셔터를 직접 눌러** 바로 물어볼 수도 있습니다.

- 언어: Kotlin + Jetpack Compose (Gradle Kotlin DSL)
- 최소 사양: Android 8.0(API 26) 이상
- 대상: 개인용 사이드로드(직접 설치) 앱
- 확인된 안경: **M88 (Beken BK7258 / Wheat AI 계열)**, **M88Pro** (`56ff`/`57ff`/`fa00` 채널) — BLE UUID 자동 진단으로 어떤 펌웨어든 대응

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
| **M88Pro BLE 대응** | `56ff`(33f3/33f4) · `57ff`(33f5/33f6) · `fa00`(ea01/ea02) 채널을 자동 구독하고, 수신 패킷 hex 를 채널별로 기록 |
| **안경 버튼 신호 감지** | 안경의 촬영 버튼 신호(`06 02` 등)를 받으면 바로 알려 주고, 갤러리에 들어온 사진을 자동 설명 |
| **안경 전원 껐다 켜도 자동 연결** | 마지막으로 쓴 안경 주소를 기억해, 앱을 열 때·안경 전원을 켜는 순간 횟수 제한 없이 계속 재연결 |
| **블루투스 오디오 자동 연결 (v2.2)** | 안경 전원을 켜면 BLE 뿐 아니라 **통화(HFP)·미디어(A2DP) 오디오**도 앱이 대신 붙여 봅니다. 안 되면 상단 카드에 **오디오 연결 시도 / 블루투스 설정** 버튼 |
| **새 사진 자동 설명 (기본 켜짐, v2.2 개선)** | 안경으로 찍어 갤러리에 들어온 사진을 자동 감지 → **대화를 시작하지 않은 대기 상태에서도** API 키가 있으면 바로 분석해 안경 스피커로 읽어 줍니다 |
| **시야 질문 안내 (v2.2)** | "앞에 뭐가 있어?"라고 물었는데 앱이 촬영할 수 없는 안경(M88Pro)이면 거절하지 않고 "촬영 버튼을 한 번 눌러 주세요"라고 친절히 안내합니다 |
| 갤러리 사진 질문 | 이미 있는 사진을 골라 "이거 뭐야?" 질문 |
| 지금 화면 물어보기 | 휴대폰 카메라 앱으로 바로 찍어서 질문 |
| 대화 기록 | 사용자가 한 말 / 제미나이가 한 말을 **시각과 함께** 남기고, AI 답변은 **🔊 다시 듣기** |
| **AI 가 스스로 촬영 판단** | "이거 뭐야" 처럼 눈으로 봐야 답할 수 있는 질문이면 AI 가 `take_photo` 함수를 스스로 호출해 사진을 찍고 분석합니다 |
| **안경 버튼으로 비서 호출** | 안경(블루투스) 버튼 한 번 → AI 비서 부르기/마이크 켜고 끄기, 두 번 → 즉시 촬영 |
| **말끝 자동 감지(VAD)** | 무음이 얼마나 이어지면 말이 끝난 것인지 300~2000ms 로 조절 (내 목소리 세기도 화면에 표시) |
| **백그라운드 실행** | 포그라운드 서비스 + 알림 + 절전 방지로 **화면을 꺼도 대화가 계속**됩니다 |
| **블루투스 자동 재연결** | 안경 BLE 가 끊기면 스스로 다시 붙고, 오디오 경로가 휴대폰으로 돌아가도 다시 잡습니다 |
| **텍스트 + TTS 폴백** | 실시간 음성 연결이 막히면 음성 인식 → Gemini REST → 음성 합성으로 자동 전환 |
| **AI 설정** | 실시간/일반 모델 선택, 답변 길이(짧게·보통·길게), 내가 쓴 시스템 프롬프트 |
| **목소리 설정** | Gemini 음성 10종, 음량 슬라이더, 말하기 속도·음높이, 기기 TTS 목소리 |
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
4. 앱은 안경 전원이 켜지는 순간(ACL 연결)에 오디오 연결을 **한 번 더 밀어 줍니다**.
   - 안경이 잡혔는데 오디오가 비어 있으면 글래스 줄이 **주황불 `BLE 연결됨 · 오디오 미연결`** 로 바뀌고
     바로 옆에 **오디오 연결 시도 / 블루투스 설정** 버튼이 나옵니다
   - Android 12 이상에서는 앱이 직접 오디오 연결을 켜는 것이 보안 정책상 막힐 수 있습니다.
     그때는 **블루투스 설정**에서 안경(M88Pro)을 한 번만 눌러 주세요. 한 번 연결해 두면 다음부터는 폰이 먼저 붙습니다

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

### 6-8. AI 설정 (🧠 카드)
- **연결 방식**: `실시간 음성`(Gemini Live) 또는 `텍스트 + TTS`(음성 인식 → REST → 음성 합성)
  - 실시간 연결이 계속 실패하면 **자동으로 텍스트 + TTS 로 넘어갑니다**
- **실시간 음성 모델**: 2.5 Flash 네이티브 오디오(기본) / 2.5 Flash Live / 2.0 Flash Live … 직접 입력도 가능
- **일반(텍스트) 모델**: 2.5 Flash / 2.5 Pro / 2.0 Flash / 2.0 Flash Lite
  - **이 키로 쓸 수 있는 모델 확인 →** 을 누르면 실제 목록을 받아 옵니다
- **답변 길이**: ⚡ 짧게 / 🙂 보통 / 📝 길게 — 시스템 프롬프트와 최대 토큰에 함께 반영
- **말끝 감지(무음)**: 300~2000ms. 짧게 하면 빨리, 길게 하면 천천히 말해도 끊기지 않습니다
- **화면이 꺼져도 계속 실행**, **블루투스 자동 재연결** 스위치

### 6-9. 목소리 · 음량 · 속도 (🎚 카드)
- **AI 목소리**: Aoede(기본) · Kore · Leda · Zephyr · Puck · Charon · Fenrir · Orus · Enceladus · Autonoe
- **음량**: 0~100% (실시간 대화 재생과 '다시 듣기'에 적용)
- **말하기 속도 / 음높이**: 기기 음성 합성(TTS)에 적용
- **TTS 목소리**: 기기에 설치된 한국어 목소리 중에서 선택
- 목소리·답변 길이를 바꾸면 대화 중일 때 약 1초 뒤 자동으로 다시 연결되어 적용됩니다

### 6-10. 안경 버튼과 백그라운드 실행
- **안경 버튼 한 번** → AI 비서 부르기(대화가 꺼져 있으면 시작), 대화 중이면 마이크 켜고 끄기
- **안경 버튼 두 번** → 즉시 촬영해서 분석
- **📞 통화 버튼(KEYCODE_CALL)** → 한 번에 AI 비서 호출
- 화면이 켜져 있을 때는 앱이, 꺼져 있을 때는 **포그라운드 서비스의 MediaSession** 이 버튼을 받습니다
- **화면이 꺼져도 계속 실행** 이 켜져 있으면 상단 알림에 **🔇 멈추기 / 📸 촬영 / ⏹ 종료** 버튼이 생기고,
  화면을 꺼도 `PARTIAL_WAKE_LOCK` 으로 대화가 이어집니다
- 앱을 최근 목록에서 지우면 대화도 함께 끝납니다

### 6-11. 대화 기록과 다시 듣기
- 모든 발화가 **시각(HH:mm:ss)** 과 함께 기록되고 기기에 파일로 남아 앱을 다시 켜도 최근 대화가 보입니다
- AI 답변 아래 **🔊 다시 듣기** — 그 답변을 TTS 로 다시 읽어 줍니다
- 위쪽 **🔊 다시 듣기** 버튼은 가장 최근 AI 답변을 다시 들려줍니다

### 6-12. 원터치 촬영 (📸)
**📸 원터치로 찍고 물어보기** 한 번이면 다음 순서로 알아서 처리합니다.
1. 안경이 BLE 직접 촬영을 지원하면 → 안경으로 촬영
2. 아니면 3분 안에 찍힌 갤러리 사진이 있으면 → 그 사진 분석
3. 둘 다 없으면 → 휴대폰 카메라 앱을 열어 찍고 바로 분석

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
| 포그라운드 서비스 (`FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`) | 화면이 꺼져도 마이크 대화를 계속하기 위해 |
| 절전 방지 (`WAKE_LOCK`) | 화면이 꺼진 동안 CPU 가 잠들지 않게 |
| 알림 (`POST_NOTIFICATIONS`, Android 13+) | 대화 중임을 알리고 멈추기·촬영·종료 버튼을 알림에 표시 |
| 인터넷 | Gemini Live WebSocket·REST 연결 |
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
| 새 사진이 자동 설명되지 않음 | ① 사진 권한이 **모든 사진 허용**인지 ② **새 사진 자동 설명** 스위치가 켜져 있는지 ③ **Gemini API 키**가 저장돼 있는지(대기 중 설명에 필요) ④ 안경과 **BLE 또는 오디오**로 한 번은 연결돼 있는지 ⑤ 스크린샷이 아닌지 |
| 글래스 줄이 `BLE 연결됨 · 오디오 미연결` | BLE 만 붙은 상태입니다. **오디오 연결 시도**를 눌러 보거나, 안 되면 **블루투스 설정**에서 안경을 한 번 눌러 주세요 |
| "앞에 뭐가 있어?"에 "볼 수 없어요" | v2.2 부터는 거절하지 않고 촬영 버튼을 눌러 달라고 안내합니다. 안경의 촬영 버튼을 한 번 누르면 갤러리에 들어온 사진을 바로 설명합니다 |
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
            ├── MainActivity.kt            # Compose 진입점 + 안경 버튼(onKeyDown) + 알림 권한
            ├── MainViewModel.kt           # 세션/모드/설정/로그/BLE/사진/AI 함수호출 상태 관리
            ├── settings/
            │   └── Settings.kt            # 답변 길이·모델·목소리 선택지
            ├── audio/
            │   ├── AudioRouteManager.kt   # 안경(블루투스) 오디오 경로 전환 + 자동 복구 + 장치 변화 감지
            │   ├── GlassesAudioLink.kt    # 안경 전원 켜질 때 HFP/A2DP 오디오 자동 연결 (리플렉션·안전 폴백)
            │   ├── PcmRecorder.kt         # 16kHz 마이크 캡처 + VAD + 음소거
            │   ├── PcmPlayer.kt           # 24kHz 재생 + 끼어들기/말 멈추기 flush + 음량
            │   ├── VoiceActivityDetector.kt # 무음(말끝) 자동 감지
            │   └── TtsSpeaker.kt          # 안드로이드 TTS(폴백 출력·다시 듣기)
            ├── speech/
            │   └── SpeechInput.kt         # 음성 인식(SpeechRecognizer) — 텍스트+TTS 모드
            ├── service/
            │   ├── AssistantService.kt    # 포그라운드 서비스 + 알림 + WakeLock + MediaSession
            │   ├── MediaButtonDispatcher.kt # 안경 버튼 한 번/두 번 구분
            │   └── SessionBridge.kt       # 서비스 ↔ ViewModel 연결
            ├── ble/
            │   ├── GlassesProtocol.kt     # 0xBC 프레임, CRC16-MODBUS, 재조립, JPEG 추출
            │   └── GlassesBleClient.kt    # BLE 스캔·연결·GATT 진단·AI 사진 촬영·자동 재연결
            ├── gemini/
            │   ├── GeminiLiveClient.kt    # BidiGenerateContent WebSocket + 함수 호출
            │   └── GeminiRestClient.kt    # generateContent (텍스트+TTS 폴백)
            ├── media/
            │   ├── PhotoWatcher.kt        # 새 사진 감지 (ContentObserver)
            │   └── PhotoPermissions.kt    # 사진 권한 처리
            ├── util/
            │   ├── ImageUtils.kt          # 사진 축소/회전 → JPEG
            │   ├── MediaStoreUtils.kt     # 갤러리 최신 사진 조회
            │   └── ConversationStore.kt   # 대화 기록 파일 저장/복원
            └── ui/
                ├── MainScreen.kt          # 화면 전체 (모드, AI 설정, 음성 설정, BLE 카드, 기록)
                └── theme/Theme.kt
```

### 통신 요약
- Gemini Live: `wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=…`
  - 보냄: `realtimeInput.audio` (mimeType `audio/pcm;rate=16000`, base64) / 사진은 `clientContent` + `turnComplete`
  - 보냄: `toolResponse` (AI 가 `take_photo` 를 호출하면 촬영 결과를 돌려줌)
  - 설정: `speechConfig`(목소리·ko-KR), `realtimeInputConfig.automaticActivityDetection.silenceDurationMs`(말끝 감지),
    `inputAudioTranscription` / `outputAudioTranscription`, `contextWindowCompression`
  - 받음: `serverContent.modelTurn.parts[].inlineData.data` (24kHz PCM base64), `interrupted`, `inputTranscription` / `outputTranscription`, `turnComplete`, `toolCall`
- Gemini REST(폴백): `POST https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent`
- 안경: BLE `de5bf72a`/`de5bf729` 에 `0xBC` 프레임 (위 7장)

---

## 11. 빌드 확인에 대한 메모

### v2.2 (2026-12-09)
- **블루투스 오디오 자동 연결**: `BluetoothHeadset` / `BluetoothA2dp` 프록시 + `AudioManager.AudioDeviceCallback`
  - 안경 전원 ON(ACL 연결)·BLE 연결·블루투스 ON 순간에 페어링된 안경을 찾아 오디오 연결을 요청
  - `connect()` 는 SDK 비공개 메서드라 **리플렉션 + runCatching**. Android 12+ 에서 권한 정책으로 막히면
    크래시 없이 `BLOCKED` 로 돌려주고 UI 가 **블루투스 설정** 버튼으로 안내합니다
  - 페어링이 아직 없으면 `createBond()` 로 시스템 페어링 창을 띄우거나 설정 화면을 안내
- **상단 글래스 상태**: 오디오/BLE 를 함께 표시 (초록 · 주황 `BLE 연결됨 · 오디오 미연결` · 회색)
- **대기 중에도 사진 바로 설명**: API 키가 있으면 `IDLE` 에서도 `GeminiRestClient` 로 분석 → `TtsSpeaker` 로 읽기
  (안경 오디오가 붙어 있으면 통화 경로로 잠시 잡아 안경 스피커로 출력)
- **시야 질문 안내**: 촬영을 지원하지 않는 안경(M88Pro)에서는 "볼 수 없어요" 대신 "촬영 버튼을 눌러 주세요"
- 빌드: GitHub Actions(`.github/workflows/build-apk.yml`)에서 `assembleDebug` 성공 → Release `latest` 자동 갱신

### v2.1
이전 버전은 **JDK 17 + Android SDK 로컬에서 `./gradlew assembleDebug` 빌드까지 통과**한 뒤 올렸습니다.

- 로컬 빌드: `BUILD SUCCESSFUL`, 경고는 `MediaSession.FLAG_HANDLES_*` deprecation 뿐
- 푸시하면 GitHub Actions(`.github/workflows/build-apk.yml`)가 같은 커밋을 다시 빌드해
  Release `latest` 의 `m88-gemini-glasses.apk` 를 갱신합니다

의존성 버전: AGP 8.7.3 / Gradle 8.9 / Kotlin 2.0.21 / Compose BOM 2024.10.01 / OkHttp 4.12.0
(이번 버전은 **새 라이브러리를 추가하지 않았습니다** — 모두 androidx.core / 표준 Android API 사용)
