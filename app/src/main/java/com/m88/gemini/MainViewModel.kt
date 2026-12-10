package com.m88.gemini

import android.app.Application
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.m88.gemini.audio.AudioRouteManager
import com.m88.gemini.audio.GlassesAudioLink
import com.m88.gemini.audio.PcmPlayer
import com.m88.gemini.audio.PcmRecorder
import com.m88.gemini.audio.TtsSpeaker
import com.m88.gemini.ble.BleDeviceItem
import com.m88.gemini.ble.BlePermissions
import com.m88.gemini.ble.BleState
import com.m88.gemini.ble.GlassesBleClient
import com.m88.gemini.ble.GlassesProfile
import com.m88.gemini.ble.M88Wifi
import com.m88.gemini.gemini.GeminiLiveClient
import com.m88.gemini.gemini.GeminiRestClient
import com.m88.gemini.media.GlassesFtp
import com.m88.gemini.media.GlassesGallery
import com.m88.gemini.media.PhotoOrder
import com.m88.gemini.media.PhotoPermissions
import com.m88.gemini.media.PhotoWatcher
import com.m88.gemini.service.AssistantService
import com.m88.gemini.service.MediaButtonGuard
import com.m88.gemini.service.SessionBridge
import com.m88.gemini.service.StandbyPolicy
import com.m88.gemini.settings.AnswerLength
import com.m88.gemini.settings.EngineMode
import com.m88.gemini.settings.LiveVoices
import com.m88.gemini.settings.ModelCatalog
import com.m88.gemini.speech.SpeechInput
import com.m88.gemini.util.ConversationStore
import com.m88.gemini.util.ImageUtils
import com.m88.gemini.util.MediaStoreUtils
import com.m88.gemini.wifi.LocalHotspot
import com.m88.gemini.wifi.GlassesAp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class SessionState { IDLE, CONNECTING, LIVE, ERROR }

/** 대화 목적에 따라 시스템 프롬프트를 바꾸는 모드 프리셋 */
enum class AssistantMode(val label: String, val emoji: String, val hint: String) {
    ASSISTANT("AI 비서", "🤖", "사물·메뉴판·약 성분표·손글씨를 설명하고 이어서 질문"),
    INTERPRETER("실시간 통역", "🌐", "외국어를 들으면 바로 한국어로 통역"),
    QUIZ("문제 풀이", "🧮", "수학·수능·퀴즈를 단계별로 풀이"),
    CUSTOM("직접 설정", "✏️", "내가 쓴 시스템 프롬프트로 대화")
}

/** 원터치 촬영 결과 — UI 가 카메라를 열어야 하는지 알려 준다. */
enum class CaptureOutcome { GLASSES, LATEST_GALLERY, NEEDS_CAMERA, NOT_READY }

data class LogEntry(
    val id: Long,
    val tag: String,
    val text: String,
    val time: String = "",
    val partial: Boolean = false,
    /** AI 답변을 '다시 듣기' 할 수 있는지 */
    val replayable: Boolean = false
)

data class UiState(
    // 설정
    val apiKey: String = "",
    val model: String = GeminiLiveClient.DEFAULT_MODEL,
    val restModel: String = GeminiRestClient.DEFAULT_MODEL,
    val useBluetooth: Boolean = true,
    /** 안경 마이크(통화모드) 사용. 끄면 폰 마이크 + 안경 스피커(미디어) 로 동작해 안경 촬영 버튼을 쓸 수 있다. */
    val glassesMic: Boolean = false,
    /** AI(또는 TTS)가 말하는 동안 마이크 입력을 잠시 막아 에코(자기 목소리 다시 듣기)를 막는다. 기본 켜짐. */
    val echoGuard: Boolean = true,
    val engine: EngineMode = EngineMode.LIVE,
    val answerLength: AnswerLength = AnswerLength.NORMAL,
    val voiceName: String = "Aoede",
    val volume: Float = 1.0f,
    val speechRate: Float = 0.85f,
    val pitch: Float = 1.0f,
    val ttsVoice: String = "",
    val ttsVoices: List<String> = emptyList(),
    val vadSilenceMs: Int = 450,
    val backgroundMode: Boolean = true,
    val autoReconnect: Boolean = true,
    val customPrompt: String = "",
    val mode: AssistantMode = AssistantMode.ASSISTANT,
    val voiceTrigger: Boolean = false,
    // 상태
    val routeLabel: String = "확인 중…",
    val glassesConnected: Boolean = false,
    /** 안경 오디오(HFP/A2DP) 연결을 시도하는 중 */
    val audioAttempting: Boolean = false,
    /** 상단 글래스 카드에 보여 줄 오디오 연결 안내 (실패 사유·다음 할 일) */
    val audioLinkNote: String = "",
    val session: SessionState = SessionState.IDLE,
    val log: List<LogEntry> = emptyList(),
    val autoPhoto: Boolean = true,
    /** 안경 버튼으로 찍은 사진을 Wi-Fi 로 안경에서 직접 가져올지 */
    val autoImportPhotos: Boolean = true,
    /**
     * 안경 버튼(블루투스 재생 키)을 눌러도 폰의 음악 앱이 재생되지 않게 우리 앱이 가로챌지.
     * 기본 켜짐 — 끄면 안경 버튼이 예전처럼 삼성 뮤직·유튜브 뮤직을 재생한다.
     */
    val blockMediaButtons: Boolean = true,
    /**
     * 사진 가져오기에 **사용자가 켜 둔 2.4GHz 모바일 핫스팟**을 쓸지.
     * 안드로이드 기본 임시 핫스팟(LocalOnlyHotspot)은 휴대폰에 따라 5GHz 로 열려
     * 2.4GHz 전용인 안경이 붙지 못한다. 그때 이 값을 켜고 SSID·비밀번호를 저장하면
     * 앱은 임시 핫스팟을 열지 않고 그 핫스팟 정보를 안경에 그대로 보낸다.
     */
    val useCustomHotspot: Boolean = false,
    val customHotspotSsid: String = "",
    val customHotspotPassword: String = "",
    /** 안경 사진을 가져오는 중인지 */
    val photoImporting: Boolean = false,
    /** 사진 가져오기 진행 상황 (화면 표시용) */
    val photoImportStatus: String = "",
    /** 호출어 대기 상태 (화면 표시용) */
    val wakeStatusText: String = "호출어 대기 준비 중",
    /** 마지막 호출어 인식 오류 (화면 표시용) */
    val wakeErrorText: String = "",
    /** 호출어 인식기가 실제로 듣고 있는지 */
    val wakeListening: Boolean = false,
    /** Wi-Fi(핫스팟) 권한 안내 */
    val wifiPermissionText: String = "",
    /** 대기 중에 "제미나이"·"피클" 호출어를 듣고 대화를 시작할지 */
    val wakeWordEnabled: Boolean = true,
    val photoPermissionText: String = "사진 접근 권한 없음",
    val listening: Boolean = false,
    val thinking: Boolean = false,
    val vadSpeaking: Boolean = false,
    val vadLevel: Float = 0f,
    val micMuted: Boolean = false,
    /** 에코 방지로 마이크가 잠시 닫혀 있는지 (화면 표시용) */
    val micGated: Boolean = false,
    val usingTts: Boolean,
    val foregroundService: Boolean = false,
    // BLE
    val bleState: BleState = BleState.DISCONNECTED,
    val bleScanning: Boolean = false,
    val bleDevices: List<BleDeviceItem> = emptyList(),
    val bleStatusText: String = "안경 BLE 연결 안 됨",
    val bleDeviceName: String = "",
    val bleBattery: Int = -1,
    val bleCharging: Boolean = false,
    val bleProtocolSupported: Boolean = false,
    val bleDiagnostics: String = "",
    val blePermissionText: String = "",
    val bleProfileText: String = "",
    val blePacketLog: String = ""
) {
    val active: Boolean get() = session == SessionState.LIVE || session == SessionState.CONNECTING
}

class MainViewModel(app: Application) : AndroidViewModel(app) {

    companion object {
        private const val PREFS = "m88_gemini"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_MODEL = "model"
        private const val KEY_REST_MODEL = "rest_model"
        private const val KEY_BLUETOOTH = "use_bluetooth"
        private const val KEY_GLASSES_MIC = "glasses_mic"
        private const val KEY_ECHO_GUARD = "echo_guard"
        private const val KEY_AUTO_PHOTO = "auto_photo"
        private const val KEY_AUTO_IMPORT = "auto_import_photos"
        private const val KEY_BLOCK_MEDIA_BUTTONS = "block_glasses_media_buttons"
        private const val KEY_USE_CUSTOM_HOTSPOT = "use_custom_hotspot"
        private const val KEY_CUSTOM_HOTSPOT_SSID = "custom_hotspot_ssid"
        private const val KEY_CUSTOM_HOTSPOT_PASSWORD = "custom_hotspot_password"
        private const val KEY_IMPORTED_FILES = "imported_glasses_files"
        private const val KEY_WAKE_WORD = "wake_word"
        private const val KEY_MODE = "assistant_mode"
        private const val KEY_VOICE_TRIGGER = "voice_trigger"
        private const val KEY_CUSTOM_PROMPT = "custom_prompt"
        private const val KEY_ANSWER_LENGTH = "answer_length"
        private const val KEY_VOICE_NAME = "voice_name"
        private const val KEY_VOLUME = "volume"
        private const val KEY_SPEECH_RATE = "speech_rate"
        private const val KEY_PITCH = "pitch"
        private const val KEY_TTS_VOICE = "tts_voice"
        private const val KEY_VAD_SILENCE = "vad_silence"
        private const val KEY_BACKGROUND = "background_mode"
        private const val KEY_AUTO_RECONNECT = "auto_reconnect"
        private const val KEY_ENGINE = "engine_mode"
        private const val KEY_GLASSES_ADDRESS = "glasses_address"
        private const val KEY_GLASSES_NAME = "glasses_name"
        private const val MAX_LOG = 300
        private const val MAX_PACKET_LOG = 80

        private const val AUTO_PHOTO_PROMPT =
            "방금 M88 안경 카메라로 찍은 사진이야. 무엇이 보이는지 한국어로 두세 문장으로 설명해줘. " +
                "글자가 보이면 핵심만 짚어줘."

        private const val GLASSES_PHOTO_PROMPT =
            "방금 안경으로 직접 찍은 사진이야. 지금 내 앞에 무엇이 있는지 한국어로 두세 문장으로 설명해줘. " +
                "간판이나 글자가 보이면 핵심만 짚어줘."

        private const val MANUAL_PHOTO_PROMPT =
            "이 사진을 보고 무엇이 보이는지 한국어로 짧게 설명해줘."

        private const val SELF_CAPTURE_PROMPT =
            "방금 내가 본 것을 찍은 사진이야. 사진을 보고 무엇이 보이는지, 내가 물은 것에 답이 되는지 " +
                "한국어로 짧게 짚어줘."

        /** 이 말이 들리면 재생을 멈춘다. */
        private val STOP_PHRASES = listOf("그만", "멈춰", "멈춤", "조용히", "스톱", "스탑")

        /**
         * AI 목소리가 끝난 뒤에도 마이크를 더 막는 시간(꼬리 지연).
         * 안경 블루투스(A2DP) 소리는 150~300ms 늦게 들리므로 500ms 를 둔다.
         */
        private const val ECHO_COOLDOWN_MS = 500L

        /** 에코 방지 게이트를 확인하는 주기 */
        private const val ECHO_POLL_MS = 100L

        /** 안경이 `54 04 01`(AP 켬)을 알리고 나서 SSID 비콘이 올라올 때까지 기다리는 시간 */
        private const val AP_BEACON_WAIT_MS = 500L

        /** 안경 AP 접속이 모두 실패했을 때 한 번 더 시도하기 전에 쉬는 시간 */
        private const val AP_RETRY_WAIT_MS = 2_000L

        /** 음성 촬영 트리거가 반응하는 말. */
        private val CAPTURE_PHRASES = listOf("찍어", "찍을게", "찍어줘", "지금 보고 있는", "이거 봐")

        /**
         * 호출어 — 대화를 켜지 않은 상태에서 이 말이 들리면 대화를 시작한다.
         * 사용자가 정한 호출어는 "자비스" 이고, 음성 인식이 흔히 돌려주는 변형도 같이 받는다.
         * 비교할 때는 공백을 지우고 소문자로 맞춘다.
         */
        private const val WAKE_WORD = "자비스"

        /** "자비스야", "헤이 자비스", "제이비스" 같은 인식 변형 */
        private val WAKE_VARIANTS = listOf("자비스", "자비스야", "헤이자비스", "자비스시작", "제이비스")

        /** 짧게 줄여 부르는 형태 — 길이가 짧을 때만 인정한다 */
        private const val WAKE_SHORT = "자비"
    }

    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val routeManager = AudioRouteManager(app)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val conversationStore = ConversationStore(app)
    private val tts = TtsSpeaker(app)

    /** 안경 블루투스 오디오(HFP/A2DP)를 대신 연결해 주는 도우미 */
    private val audioLink = GlassesAudioLink(app) { event -> handleAudioLinkEvent(event) }

    /** 마지막으로 오디오 연결을 시도한 시각 (자동 시도의 잦은 반복 방지) */
    private var lastAudioAttemptAt = 0L

    /** 대기 상태에서 TTS 를 안경 통화 경로로 보내고 있는지 */
    private var standbyRouteActive = false

    /** 호출어 대기용 음성 인식 (LIVE 세션의 마이크와 동시에 쓸 수 없어 따로 둔다) */
    private var wakeInput: SpeechInput? = null

    /** 지금 호출어를 듣고 있는지 */
    private var wakeListening = false

    /** 호출어 오인 반복 방지 */
    private var lastWakeAt = 0L

    /** 호출어 인식 오류를 대화 기록에 되풀이해 쓰지 않기 위한 플래그 */
    private var wakeErrorLogged = false

    /** 호출어 감시 루프에서 마지막으로 상태를 기록한 시각 */
    private var lastWakeNoteAt = 0L

    /** 안경 사진 가져오기: Wi-Fi 접속 IP 를 기다리는 곳 */
    private var wifiIpWaiter: CompletableDeferred<String?>? = null

    /** 안경이 `54 04` 로 알려 준 서브넷 힌트 (예: `192.168.48.1` → `192.168.48`) — IP 보고가 없을 때 이 대역을 훑는다 */
    private var lastReportedSubnetPrefix: String? = null

    /** 이번 가져오기에서 안경이 `54 04`(상태 1 포함)를 한 번이라도 보냈는지 */
    private var wifiStateReported = false

    /** 이번 가져오기에서 `54 04` 가 온 횟수 — 다시 오는지 대화 기록에 남긴다 */
    private var wifiReportCount = 0

    /** 안경 AP 모드: `54 04` 가 알려 준 주소를 상태와 상관없이 받아들인다 */
    private var acceptApWifiIp = false

    /** 휴대폰 임시 핫스팟 */
    private val hotspot = LocalHotspot(app)

    /** 안경이 연 Wi-Fi AP 에 휴대폰이 직접 붙는 접속기 */
    private val glassesAp = GlassesAp(app)

    private var player: PcmPlayer? = null
    private var recorder: PcmRecorder? = null
    private var client: GeminiLiveClient? = null
    private var speechInput: SpeechInput? = null
    private var photoWatcher: PhotoWatcher? = null
    private val bleClient = GlassesBleClient(app, createBleListener())

    /** 알림·안경 버튼에서 들어오는 동작을 ViewModel 로 넘긴다. */
    private val bridgeActions: SessionBridge.Actions = object : SessionBridge.Actions {
        override fun onToggleTalk() {
            mainHandler.post { toggleTalk() }
        }

        override fun onGlassesButton() {
            mainHandler.post { onGlassesButtonPressed() }
        }

        override fun onCapture() {
            mainHandler.post { captureOneTouch(fromGlassesButton = true) }
        }

        override fun onStopSpeaking() {
            mainHandler.post { stopSpeaking() }
        }

        override fun onStopRequested() {
            // 알림의 '⏹ 종료' 는 사용자가 직접 끈 것이므로 대기용으로도 남기지 않는다.
            mainHandler.post { stopSession(forceServiceStop = true) }
        }
    }

    private var nextLogId = 1L
    private var lastAutoPhotoAt = 0L

    /** 안경 버튼으로 찍혔을 가능성이 있는 최근 사진 (대화가 꺼져 있을 때 받아 둔다) */
    private var lastPendingPhotoUri: Uri? = null
    private var lastPendingPhotoAt = 0L

    /** 어떤 채널에서 어떤 hex 가 왔는지 모아 둔 진단 로그 */
    private val packetLog = ArrayList<String>()

    /** '말 멈추기' 를 누른 뒤 현재 응답이 끝날 때까지 재생을 막는다. */
    @Volatile
    private var suppressPlayback = false

    /**
     * 에코 방지 게이트가 닫혀 있는지 (마이크 소리를 버리는 중).
     * Gemini 수신 스레드에서도 읽으므로 @Volatile 로 둔다.
     */
    @Volatile
    private var echoGateHeld = false

    /** TTS 를 읽는 동안 잠시 꺼 둔 호출어 대기를 발화가 끝나면 다시 켜기 위한 표시 */
    private var wakePausedForTts = false

    /** 음성 촬영 트리거가 연속으로 발생하지 않도록 마지막 시각을 기억한다. */
    private var lastVoiceTriggerAt = 0L

    /** 재생을 멈춘 시각 (새로 말을 시작하면 다시 들리게 한다) */
    private var lastStopAtMs = 0L

    /** 마지막으로 오디오 경로를 다시 잡은 시각 */
    private var lastRouteFixAt = 0L

    /** 알림 문구를 마지막으로 보낸 값 */
    private var lastStatusPushed = ""

    /** 대기용 포그라운드 서비스를 마지막으로 시작 시도한 시각 (백그라운드 반복 시도 방지) */
    private var lastStandbyStartAt = 0L

    /** TTS 목소리 목록을 다시 시도한 횟수 */
    private var ttsRetry = 0

    /** 안경이 찍은 사진을 기다리는 AI 함수 호출 */
    private var pendingToolCall: ToolCall? = null

    /** 재연결 때 이전 소켓의 콜백을 구분하기 위한 세대 번호 */
    private var sessionGeneration = 0

    /** Live 연결 실패 후 자동으로 텍스트+TTS 모드로 넘어갔는지 */
    private var autoFellBack = false

    /**
     * 세션 설정 단계. 0=모든 기능, 1=함수 호출 제외, 2=함수 호출·VAD 설정 모두 제외.
     * 모델이 지원하지 않는 설정을 보내면 그 단계를 하나씩 빼고 다시 연결해 본다.
     */
    private var setupStage = 0

    private data class ToolCall(val id: String, val name: String)

    var state by mutableStateOf(UiState(usingTts = false))
        private set

    init {
        state = state.copy(
            apiKey = prefs.getString(KEY_API_KEY, "").orEmpty(),
            model = prefs.getString(KEY_MODEL, "").orEmpty()
                .ifBlank { GeminiLiveClient.DEFAULT_MODEL },
            // 2.5 Flash 는 새 API 키에서 404 라, 저장된 예전 값도 3.5 Flash Lite 로 바꿔 읽는다
            restModel = GeminiRestClient.normalizeModel(
                prefs.getString(KEY_REST_MODEL, "").orEmpty()
            ),
            useBluetooth = prefs.getBoolean(KEY_BLUETOOTH, true),
            glassesMic = prefs.getBoolean(KEY_GLASSES_MIC, false),
            echoGuard = prefs.getBoolean(KEY_ECHO_GUARD, true),
            engine = runCatching {
                EngineMode.valueOf(
                    prefs.getString(KEY_ENGINE, EngineMode.LIVE.name).orEmpty()
                )
            }.getOrDefault(EngineMode.LIVE),
            answerLength = runCatching {
                AnswerLength.valueOf(
                    prefs.getString(KEY_ANSWER_LENGTH, AnswerLength.NORMAL.name).orEmpty()
                )
            }.getOrDefault(AnswerLength.NORMAL),
            voiceName = prefs.getString(KEY_VOICE_NAME, "Aoede").orEmpty().ifBlank { "Aoede" },
            volume = prefs.getFloat(KEY_VOLUME, 1.0f),
            speechRate = prefs.getFloat(KEY_SPEECH_RATE, 0.85f),
            pitch = prefs.getFloat(KEY_PITCH, 1.0f),
            ttsVoice = prefs.getString(KEY_TTS_VOICE, "").orEmpty(),
            vadSilenceMs = prefs.getInt(KEY_VAD_SILENCE, 450),
            backgroundMode = prefs.getBoolean(KEY_BACKGROUND, true),
            autoReconnect = prefs.getBoolean(KEY_AUTO_RECONNECT, true),
            customPrompt = prefs.getString(KEY_CUSTOM_PROMPT, "").orEmpty(),
            autoPhoto = prefs.getBoolean(KEY_AUTO_PHOTO, true),
            autoImportPhotos = prefs.getBoolean(KEY_AUTO_IMPORT, true),
            blockMediaButtons = prefs.getBoolean(KEY_BLOCK_MEDIA_BUTTONS, true),
            useCustomHotspot = prefs.getBoolean(KEY_USE_CUSTOM_HOTSPOT, false),
            customHotspotSsid = prefs.getString(KEY_CUSTOM_HOTSPOT_SSID, "").orEmpty(),
            customHotspotPassword = prefs.getString(KEY_CUSTOM_HOTSPOT_PASSWORD, "").orEmpty(),
            wakeWordEnabled = prefs.getBoolean(KEY_WAKE_WORD, true),
            voiceTrigger = prefs.getBoolean(KEY_VOICE_TRIGGER, false),
            mode = runCatching {
                AssistantMode.valueOf(
                    prefs.getString(KEY_MODE, AssistantMode.ASSISTANT.name).orEmpty()
                )
            }.getOrDefault(AssistantMode.ASSISTANT),
            photoPermissionText = PhotoPermissions.permissionStateText(app),
            blePermissionText = BlePermissions.missingText(app),
            usingTts = prefs.getString(KEY_ENGINE, "") == EngineMode.REST.name
        )

        bleClient.setAutoReconnect(state.autoReconnect)
        // 앱을 열면 지난번에 쓰던 안경에 자동으로 붙어 본다 (안경 전원이 꺼져 있으면 켜질 때까지 기다린다).
        mainHandler.postDelayed({
            startGlassesAudioLink()
            tryAutoConnectSavedGlasses()
            startWakeListening()
            // 안경을 아직 연결하지 않았어도, 사진이 갤러리에 들어오면 바로 설명할 수 있게 감시를 켜 둔다.
            if (state.autoPhoto) startPhotoWatcher()
        }, 1_500L)
        // 안경 전원을 켜고 끄면(오디오 장치 추가/제거) 화면 상태를 바로 갱신한다.
        routeManager.startDeviceMonitoring { mainHandler.post { onAudioDevicesChanged() } }
        applyVoiceSettings()
        // 저장된 설정을 미디어 버튼 가로채기 쪽에도 알린다 (서비스가 먼저 뜨는 경우 대비).
        MediaButtonGuard.setEnabled(state.blockMediaButtons)
        tts.setListener(object : TtsSpeaker.Listener {
            override fun onTtsStart() {
                state = state.copy(usingTts = true)
                // TTS 소리를 호출어 인식기(또는 REST 인식기)가 듣고 '자비스'로 착각하지 않게 잠시 멈춘다.
                if (state.session == SessionState.IDLE) {
                    if (state.wakeWordEnabled && wakeListening) wakePausedForTts = true
                    stopWakeListening()
                } else if (state.engine == EngineMode.REST) {
                    speechInput?.stop()
                }
            }

            override fun onTtsDone() {
                state = state.copy(usingTts = false)
                if (state.session == SessionState.LIVE && state.engine == EngineMode.REST) {
                    // TTS 꼬리 소리까지 끝난 뒤에 다시 듣는다.
                    mainHandler.postDelayed({
                        if (state.session == SessionState.LIVE && state.engine == EngineMode.REST && !tts.isSpeaking) {
                            resumeRestListening()
                        }
                    }, 400L)
                } else if (state.session != SessionState.LIVE) {
                    endStandbyRoute()
                    if (wakePausedForTts) {
                        wakePausedForTts = false
                        // 발화가 끝난 뒤 400ms — TTS 마지막 소리가 마이크로 들어오지 않게.
                        mainHandler.postDelayed({
                            if (state.session == SessionState.IDLE && state.wakeWordEnabled && !tts.isSpeaking) {
                                startWakeListening()
                            }
                        }, 400L)
                    }
                }
            }

            override fun onTtsError(message: String) {
                state = state.copy(usingTts = false)
                appendLog("안내", message)
            }
        })

        SessionBridge.actions = bridgeActions

        restoreConversation()

        // 안경 연결 상태·오디오 경로를 계속 갱신하고, 끊기면 스스로 되살린다.
        viewModelScope.launch {
            while (true) {
                refreshRoute()
                keepAudioRouteAlive()
                keepWakeListening()
                syncStandbyService()
                pushStatus()
                delay(3_000)
            }
        }

        // 에코 방지: AI 목소리가 나가는 동안 마이크를 계속 닫아 둔다 (100ms 마다 확인).
        viewModelScope.launch {
            while (true) {
                updateEchoGate()
                delay(ECHO_POLL_MS)
            }
        }
    }

    // ---------------------------------------------------------------- 설정

    fun onApiKeyChange(value: String) {
        state = state.copy(apiKey = value)
        prefs.edit().putString(KEY_API_KEY, value).apply()
    }

    fun onModelChange(value: String) {
        state = state.copy(model = value.trim())
        prefs.edit().putString(KEY_MODEL, value.trim()).apply()
    }

    fun onRestModelChange(value: String) {
        state = state.copy(restModel = value.trim())
        prefs.edit().putString(KEY_REST_MODEL, value.trim()).apply()
    }

    fun onUseBluetoothChange(useBluetooth: Boolean) {
        state = state.copy(useBluetooth = useBluetooth)
        prefs.edit().putBoolean(KEY_BLUETOOTH, useBluetooth).apply()
    }

    /**
     * 안경 마이크(통화모드) 켜기/끄기.
     * 끄면 앱이 통화모드(SCO)를 열지 않아서, 대화 중에도 안경 본체의 촬영 버튼을 쓸 수 있다.
     * (M88Pro 는 통화 중으로 잡히면 버튼이 잠긴다)
     */
    fun setGlassesMic(enabled: Boolean) {
        if (state.glassesMic == enabled) return
        state = state.copy(glassesMic = enabled)
        prefs.edit().putBoolean(KEY_GLASSES_MIC, enabled).apply()
        appendLog(
            "시스템",
            if (enabled) {
                "🕶️ 안경 마이크(통화모드)를 켰습니다. 안경 마이크로 듣고 안경 스피커로 들려줍니다. " +
                    "이 모드에서는 안경이 통화 중으로 잡혀 본체 촬영 버튼이 잠길 수 있습니다."
            } else {
                "🕶️ 폰 마이크 모드로 바꿨습니다. 폰 마이크로 듣고 소리는 안경 스피커(미디어)로 보냅니다. " +
                    "통화모드가 아니라서 대화 중에도 안경 촬영 버튼을 쓸 수 있습니다."
            }
        )
        reconfigureIfLive()
    }

    /**
     * 🔇 AI 말할 때 마이크 자동 차단 (에코 방지) 켜기/끄기.
     * 켜 두면 AI 목소리가 안경 스피커로 나가는 동안과 끝난 직후 0.5초는 마이크를 막아,
     * AI 가 한 말이 '나' 의 말로 다시 들어가지 않는다.
     */
    fun setEchoGuard(enabled: Boolean) {
        if (state.echoGuard == enabled) return
        state = state.copy(echoGuard = enabled)
        prefs.edit().putBoolean(KEY_ECHO_GUARD, enabled).apply()
        if (!enabled) {
            recorder?.releaseEchoGate()
            echoGateHeld = false
            state = state.copy(micGated = false)
        }
        appendLog(
            "시스템",
            if (enabled) {
                "🔇 AI 가 말하는 동안 마이크를 자동으로 막습니다. AI 목소리가 '내 말' 로 다시 들어가지 않습니다."
            } else {
                "🔇 에코 방지를 껐습니다. AI 가 말하는 중에도 말로 끊을 수 있지만, AI 목소리가 내 말로 인식될 수 있습니다."
            }
        )
    }

    fun setAnswerLength(length: AnswerLength) {
        state = state.copy(answerLength = length)
        prefs.edit().putString(KEY_ANSWER_LENGTH, length.name).apply()
        appendLog("시스템", "답변 길이를 '${length.label}'로 바꿨습니다.")
        reconfigureIfLive()
    }

    fun setVoiceName(name: String) {
        state = state.copy(voiceName = name)
        prefs.edit().putString(KEY_VOICE_NAME, name).apply()
        appendLog("시스템", "목소리를 ${LiveVoices.labelOf(name)} 로 바꿨습니다.")
        reconfigureIfLive()
    }

    fun setVolume(value: Float) {
        val volume = value.coerceIn(0f, 1f)
        state = state.copy(volume = volume)
        prefs.edit().putFloat(KEY_VOLUME, volume).apply()
        player?.setVolume(volume)
        applyVoiceSettings()
    }

    fun setSpeechRate(value: Float) {
        val rate = value.coerceIn(0.4f, 2f)
        state = state.copy(speechRate = rate)
        prefs.edit().putFloat(KEY_SPEECH_RATE, rate).apply()
        applyVoiceSettings()
    }

    fun setPitch(value: Float) {
        val pitch = value.coerceIn(0.4f, 2f)
        state = state.copy(pitch = pitch)
        prefs.edit().putFloat(KEY_PITCH, pitch).apply()
        applyVoiceSettings()
    }

    fun setTtsVoice(name: String) {
        state = state.copy(ttsVoice = name)
        prefs.edit().putString(KEY_TTS_VOICE, name).apply()
        applyVoiceSettings()
    }

    fun refreshTtsVoices() {
        if (!tts.ready) {
            tts.prepare()
            ttsRetry += 1
            if (ttsRetry <= 6) {
                mainHandler.postDelayed({ refreshTtsVoices() }, 700L)
            } else {
                appendLog("안내", "음성 합성 엔진을 준비하지 못했습니다. 기본 목소리로 읽습니다.")
            }
            return
        }
        ttsRetry = 0
        val voices = tts.koreanVoices()
        state = state.copy(ttsVoices = voices)
        appendLog(
            "시스템",
            if (voices.isEmpty()) "이 기기의 음성 합성 목소리 목록을 읽지 못했습니다. 기본 목소리로 읽습니다."
            else "사용 가능한 한국어 목소리 ${voices.size}개를 찾았습니다."
        )
    }

    fun setVadSilence(ms: Int) {
        val value = ms.coerceIn(300, 2000)
        state = state.copy(vadSilenceMs = value)
        prefs.edit().putInt(KEY_VAD_SILENCE, value).apply()
        reconfigureIfLive()
    }

    fun setBackgroundMode(enabled: Boolean) {
        state = state.copy(backgroundMode = enabled)
        prefs.edit().putBoolean(KEY_BACKGROUND, enabled).apply()
        if (enabled) {
            // 대화 중이 아니어도, 안경이 연결되어 있으면 대기용 서비스를 띄운다.
            syncStandbyService()
        } else {
            AssistantService.stop(getApplication())
            state = state.copy(foregroundService = false)
        }
        appendLog(
            "시스템",
            if (enabled) {
                "화면을 꺼도 계속 동작하도록 백그라운드 실행을 켰습니다. " +
                    "안경이 연결되어 있으면 대화를 켜지 않아도 안경 버튼으로 사진 설명이 됩니다."
            } else {
                "백그라운드 실행을 껐습니다. 화면을 끄면 안경 버튼이 동작하지 않습니다."
            }
        )
    }

    /**
     * 대기 중에도 포그라운드 서비스를 유지한다 (v2.3.9).
     *
     * 왜 필요한가: 화면이 꺼지거나 앱이 뒤로 가면 프로세스가 곧바로 '백그라운드' 가 되고,
     * 안드로이드의 Wi-Fi 스택(`WifiNetworkFactory`)은 **포그라운드 앱/서비스**에서 온
     * `WifiNetworkSpecifier` 요청만 받아 준다. 서비스가 없으면 안경 Wi-Fi(AP) 접속이
     * `onUnavailable` 로 즉시(1초 이내) 거절되어, 안경 AP 를 켜자마자 끄는 일이 생겼다.
     * (2026-12-10 22:37:48 `54 04 01` → 22:37:49 AP 끄기 로그)
     *
     *  - 조건: 백그라운드 실행이 켜져 있고 + 안경 BLE 가 연결되어 있고 + 대화 중이 아닐 때
     *  - 서비스를 종료하는 경우: 사용자가 알림의 ⏹ 종료를 눌렀거나, BLE 가 끊겼거나,
     *    백그라운드 실행을 껐을 때
     */
    private fun syncStandbyService() {
        val sessionActive =
            state.session == SessionState.LIVE || state.session == SessionState.CONNECTING
        val want = StandbyPolicy.keepService(
            backgroundMode = state.backgroundMode,
            bleConnected = state.bleState == BleState.CONNECTED,
            sessionActive = sessionActive
        )
        if (sessionActive) return
        if (want) {
            if (!AssistantService.isRunning()) {
                // 백그라운드에서는 시작이 막힐 수 있다 — 3초마다 되풀이하지 않도록 30초에 한 번만 시도한다.
                val now = SystemClock.elapsedRealtime()
                if (now - lastStandbyStartAt < 30_000L) return
                lastStandbyStartAt = now
                AssistantService.start(getApplication())
                if (!SessionBridge.serviceRunning) return
                appendLog(
                    "시스템",
                    "🕶️ 안경 연결됨 · 버튼 대기 중 — 화면을 꺼도 안경 버튼으로 사진을 가져와 설명합니다."
                )
            }
            if (!state.foregroundService) state = state.copy(foregroundService = true)
        } else if (state.session == SessionState.IDLE && AssistantService.isRunning()) {
            AssistantService.stop(getApplication())
            state = state.copy(foregroundService = false)
        }
    }

    fun setAutoReconnect(enabled: Boolean) {
        state = state.copy(autoReconnect = enabled)
        prefs.edit().putBoolean(KEY_AUTO_RECONNECT, enabled).apply()
        bleClient.setAutoReconnect(enabled)
        appendLog(
            "시스템",
            if (enabled) "블루투스가 끊기면 자동으로 다시 연결합니다."
            else "블루투스 자동 재연결을 껐습니다."
        )
    }

    fun setEngineMode(mode: EngineMode) {
        if (state.engine == mode) return
        state = state.copy(engine = mode)
        prefs.edit().putString(KEY_ENGINE, mode.name).apply()
        appendLog("시스템", "${mode.label} 방식으로 바꿨습니다. ${mode.hint}")
        autoFellBack = false
        if (state.active) {
            shutdown(SessionState.IDLE)
            viewModelScope.launch {
                delay(700)
                startSession()
            }
        }
    }

    fun onCustomPromptChange(value: String) {
        state = state.copy(customPrompt = value)
        prefs.edit().putString(KEY_CUSTOM_PROMPT, value).apply()
    }

    /** API 키로 쓸 수 있는 실시간 모델 목록을 확인하고, 지금 모델이 없으면 자동으로 바꿔 준다. */
    fun findLiveModels() {
        val apiKey = state.apiKey.trim()
        if (apiKey.isEmpty()) {
            appendLog("오류", "API 키를 먼저 입력하세요.")
            return
        }
        appendLog("시스템", "사용 가능한 실시간 모델을 확인하는 중…")
        viewModelScope.launch {
            val models = withContext(Dispatchers.IO) {
                runCatching { GeminiLiveClient.fetchLiveModels(apiKey) }.getOrDefault(emptyList())
            }
            if (models.isEmpty()) {
                appendLog("안내", "실시간 모델 목록을 가져오지 못했습니다. API 키와 네트워크를 확인하세요.")
                return@launch
            }
            appendLog("안내", "실시간 모델: " + models.joinToString(", "))
            val current = state.model.trim().removePrefix("models/")
            if (models.none { it == current }) {
                val picked = models.firstOrNull { it.contains("native-audio") } ?: models.first()
                onModelChange(picked)
                appendLog("시스템", "지금 모델이 목록에 없어 '$picked' 로 바꿨습니다.")
            }
        }
    }

    /** 텍스트(일반) 모델 목록 확인 */
    fun findRestModels() {
        val apiKey = state.apiKey.trim()
        if (apiKey.isEmpty()) {
            appendLog("오류", "API 키를 먼저 입력하세요.")
            return
        }
        viewModelScope.launch {
            val models = withContext(Dispatchers.IO) {
                runCatching { GeminiRestClient.listTextModels(apiKey) }.getOrDefault(emptyList())
            }
            appendLog(
                "안내",
                if (models.isEmpty()) "일반 모델 목록을 가져오지 못했습니다."
                else "일반 모델: " + models.take(20).joinToString(", ")
            )
        }
    }

    fun refreshPhotoPermission() {
        state = state.copy(
            photoPermissionText = PhotoPermissions.permissionStateText(getApplication())
        )
    }

    fun setAutoPhotoEnabled(enabled: Boolean) {
        state = state.copy(autoPhoto = enabled)
        prefs.edit().putBoolean(KEY_AUTO_PHOTO, enabled).apply()

        if (enabled) {
            appendLog("시스템", "새 사진 자동 설명을 켰습니다.")
            if (!PhotoPermissions.hasFullAccess(getApplication())) {
                appendLog(
                    "안내",
                    "사진 접근 권한이 없어 아직 새 사진을 볼 수 없습니다. 권한을 허용하면 " +
                        "안경으로 찍은 사진이 자동으로 설명됩니다."
                )
            }
            if (state.session == SessionState.LIVE || state.bleState == BleState.CONNECTED) startPhotoWatcher()
        } else {
            stopPhotoWatcher()
            appendLog("시스템", "새 사진 자동 설명을 껐습니다.")
        }
    }

    // ---------------------------------------------------------------- 모드 / 재생 제어

    /** 모드 프리셋을 바꿉니다. 대화 중이면 시스템 프롬프트를 다시 적용하기 위해 세션을 다시 연결합니다. */
    fun setMode(mode: AssistantMode) {
        if (state.mode == mode) return
        state = state.copy(mode = mode)
        prefs.edit().putString(KEY_MODE, mode.name).apply()
        appendLog("시스템", "${mode.emoji} ${mode.label} 모드로 바꿨습니다. ${mode.hint}")
        reconfigureIfLive()
    }

    private fun reconfigureIfLive() {
        if (state.session == SessionState.LIVE || state.session == SessionState.CONNECTING) {
            appendLog("시스템", "설정을 적용하려고 대화를 잠시 다시 연결합니다…")
            shutdown(SessionState.IDLE)
            viewModelScope.launch {
                delay(1_000)
                startSession()
            }
        }
    }

    fun onVoiceTriggerChange(enabled: Boolean) {
        state = state.copy(voiceTrigger = enabled)
        prefs.edit().putBoolean(KEY_VOICE_TRIGGER, enabled).apply()
        appendLog(
            "시스템",
            if (enabled) {
                "음성 촬영 트리거를 켰습니다. '찍어' 라고 하면 안경이 사진을 찍습니다."
            } else {
                "음성 촬영 트리거를 껐습니다."
            }
        )
    }

    /** 🔇 말 멈추기: 지금 재생 중인 목소리를 즉시 끊는다. */
    fun stopSpeaking() {
        suppressPlayback = true
        lastStopAtMs = System.currentTimeMillis()
        player?.flush()
        tts.stop()
        state = state.copy(usingTts = false)
        appendLog("시스템", "🔇 재생을 멈췄습니다. 이어서 말씀하세요.")
    }

    /** 안경 버튼 한 번: 대화를 켜거나, 마이크를 켜고 끈다. */
    fun toggleTalk() {
        when (state.session) {
            SessionState.IDLE, SessionState.ERROR -> startSession()
            SessionState.CONNECTING -> appendLog("시스템", "지금 연결하는 중입니다. 잠시만 기다려 주세요.")
            SessionState.LIVE -> {
                if (state.engine == EngineMode.REST) {
                    if (state.listening) {
                        speechInput?.stop()
                        state = state.copy(listening = false)
                        appendLog("시스템", "🎙 음성 인식을 잠시 멈췄습니다. 버튼을 다시 누르면 듣습니다.")
                    } else {
                        resumeRestListening()
                    }
                } else {
                    val muted = !state.micMuted
                    recorder?.setMuted(muted)
                    state = state.copy(micMuted = muted)
                    appendLog(
                        "시스템",
                        if (muted) "🎙 마이크를 껐습니다. 안경 버튼을 다시 누르면 켜집니다."
                        else "🎙 마이크를 다시 켰습니다. 말씀하세요."
                    )
                }
            }
        }
    }

    /**
     * 안경 버튼(블루투스 재생 키) 한 번 — **대화를 켜지 않아도** 방금 사진을 설명한다.
     *
     * 사용자 요구(2026-12-10): "대화 안하고도 안경 버튼 누르면 바로 무슨 사진인지 알려줘".
     *  - 대화 중·연결 중: 예전처럼 마이크 켜고 끄기
     *  - 대기 중 + M88Pro 연결: 안경에 있는 **최신 사진 1장**을 가져와 바로 음성으로 설명
     *  - 대기 중 + 방금 찍은 사진이 갤러리에 있음: 그 사진을 바로 설명
     *  - 사진이 없으면: 예전처럼 대화를 시작한다 (버튼이 먹통이 되지 않게)
     */
    fun onGlassesButtonPressed() {
        if (state.session == SessionState.LIVE || state.session == SessionState.CONNECTING) {
            toggleTalk()
            return
        }
        if (canImportFromGlasses()) {
            appendLog("시스템", "🕶️ 안경 버튼: 안경에 있는 최신 사진을 가져와 바로 설명합니다.")
            importAndDescribeNewestGlassesPhoto()
            return
        }
        val recent = MediaStoreUtils.latestPhotoWithin(getApplication(), 180)
        if (recent != null && state.apiKey.trim().isNotEmpty()) {
            appendLog("시스템", "🕶️ 안경 버튼: 방금 사진(${recent.displayName})을 바로 설명합니다.")
            analyzePhotoInStandby(recent.uri)
            return
        }
        appendLog(
            "안내",
            "안경 버튼: 대화를 시작합니다. (안경으로 사진을 찍어 두면 버튼 한 번에 바로 설명합니다)"
        )
        startSession()
    }

    /** 안경에 저장된 사진을 Wi-Fi 로 직접 가져올 수 있는 상태인지 (M88Pro + 자동 가져오기 켜짐) */
    private fun canImportFromGlasses(): Boolean =
        state.bleState == BleState.CONNECTED && state.autoImportPhotos && bleClient.isM88Pro()

    /**
     * 안경에 저장된 **가장 최근 사진**을 가져와 바로 설명한다 (대화를 켜지 않아도 된다).
     * Wi-Fi 접속·FTP 다운로드에 10~20초 걸리므로, 버튼이 눌렸다는 것만 짧게 소리로 알린다.
     */
    private fun importAndDescribeNewestGlassesPhoto() {
        if (state.photoImporting) {
            appendLog("안내", "이미 안경 사진을 가져오는 중입니다. 끝나면 바로 설명합니다.")
            return
        }
        if (state.apiKey.trim().isNotEmpty()) {
            speakInStandby("안경 사진을 가져오는 중입니다.")
        } else {
            speakInStandby("안경 사진을 가져옵니다. 설명을 들으려면 설정에서 API 키를 먼저 넣어 주세요.")
        }
        importGlassesPhotos(auto = true, fallbackLatest = true)
    }

    // ---------------------------------------------------------------- 안경 BLE

    private fun createBleListener(): GlassesBleClient.Listener {
        return object : GlassesBleClient.Listener {

            override fun onScanState(scanning: Boolean) {
                mainHandler.post { state = state.copy(bleScanning = scanning) }
            }

            override fun onDeviceFound(device: BleDeviceItem) {
                mainHandler.post {
                    val others = state.bleDevices.filterNot { it.address == device.address }
                    val merged = (others + device).sortedWith(
                        compareByDescending<BleDeviceItem> { it.likelyGlasses }
                            .thenByDescending { it.rssi }
                    )
                    state = state.copy(bleDevices = merged.take(20))
                }
            }

            override fun onBleState(bleState: BleState, message: String) {
                mainHandler.post {
                    state = state.copy(bleState = bleState, bleStatusText = message)
                    if (bleState == BleState.CONNECTED) {
                        rememberGlasses()
                        // 안경 버튼으로 폰 음악이 재생되지 않게 미디어 버튼을 가로챈다 (기본 켜짐).
                        startMediaButtonGuardIfNeeded()
                        // BLE 만 붙은 상태일 수 있다. 오디오(HFP/A2DP)가 없으면 바로 밀어 준다.
                        tryConnectGlassesAudio(auto = true)
                        // 화면을 꺼도 안경 버튼으로 사진 설명이 되도록 대기용 서비스를 유지한다.
                        syncStandbyService()
                    }
                    if (bleState == BleState.DISCONNECTED) {
                        // 안경이 끊기면 알림·서비스를 남기지 않는다 (대화 중이면 대화 쪽에서 정리).
                        if (state.session == SessionState.IDLE) syncStandbyService()
                        if (!state.autoReconnect) {
                            state = state.copy(
                                bleProtocolSupported = false,
                                bleBattery = -1,
                                bleCharging = false
                            )
                        }
                    }
                }
            }

            override fun onProfile(profile: GlassesProfile, summary: String) {
                mainHandler.post {
                    state = state.copy(bleProfileText = profile.label)
                    when (profile) {
                        GlassesProfile.HEYCYAN -> appendLog(
                            "안경",
                            "이 안경은 HeyCyan/Oudmon 계열입니다. 앱에서 직접 촬영을 요청할 수 있습니다."
                        )

                        GlassesProfile.M88PRO -> appendLog(
                            "안경",
                            "M88Pro로 인식했습니다 (56ff · 57ff · fa00 채널). 안경 버튼을 누르면 촬영 신호를 " +
                                "받아 알려 드리고, 사진은 갤러리에 들어오는 대로 설명합니다."
                        )

                        GlassesProfile.UNKNOWN -> appendLog(
                            "안내",
                            "이 안경의 명령 채널을 알아보지 못했습니다. 'BLE UUID 진단 복사'로 목록을 보내 주시면 " +
                                "다음 버전에서 맞춰 드립니다."
                        )
                    }
                }
            }

            override fun onPacketLog(channel: String, hex: String, note: String) {
                mainHandler.post {
                    val time = SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date())
                    packetLog.add("$time [$channel] $note")
                    while (packetLog.size > MAX_PACKET_LOG) packetLog.removeAt(0)
                    state = state.copy(blePacketLog = packetLog.joinToString("\n"))
                }
            }

            override fun onGlassesButton(label: String, hex: String) {
                mainHandler.post {
                    appendLog("안경", "🕶️ 안경 버튼/촬영 신호를 받았습니다: $label ($hex)")
                    // 촬영(셔터) 신호, 또는 해석하지 못해 '버튼일 수 있음' 으로 잡힌 신호.
                    val isShutter = label.contains("촬영") || label.contains("셔터") ||
                        label.contains("버튼일 수 있음")
                    if (isShutter) handleShutterSignal("$label ($hex)")
                    expectGlassesPhoto()
                }
            }

            override fun onPhotoCount(count: Int) {
                mainHandler.post { onPhotoCountReported(count) }
            }

            override fun onWifiState(wifiState: Int, ip: String?) {
                mainHandler.post { onWifiReported(wifiState, ip) }
            }

            override fun onBattery(level: Int, charging: Boolean) {
                mainHandler.post {
                    state = state.copy(bleBattery = level, bleCharging = charging)
                    appendLog("안경", "배터리 $level%" + if (charging) " (충전 중)" else "")
                }
            }

            override fun onGattMap(text: String) {
                mainHandler.post { state = state.copy(bleDiagnostics = text) }
            }

            override fun onProtocolSupported(supported: Boolean) {
                mainHandler.post { state = state.copy(bleProtocolSupported = supported) }
            }

            override fun onThumbnail(jpeg: ByteArray) {
                mainHandler.post { handleGlassesPhoto(jpeg) }
            }

            override fun onPhotoFailed(reason: String) {
                mainHandler.post {
                    appendLog("오류", reason)
                    val pending = pendingToolCall
                    if (pending != null) {
                        pendingToolCall = null
                        respondToolCall(
                            pending,
                            JSONObject()
                                .put("status", "failed")
                                .put("message", "안경 촬영에 실패했습니다. 갤러리 사진으로 대신해 달라고 사용자에게 알려 주세요.")
                        )
                    }
                    appendLog(
                        "안내",
                        "직접 촬영이 안 되면 '새 사진 자동 설명'을 켜 두세요. 안경으로 찍은 사진이 갤러리에 들어오면 " +
                            "앱이 바로 설명해 줍니다."
                    )
                }
            }

            override fun onLog(tag: String, text: String) {
                mainHandler.post { appendLog(tag, text) }
            }
        }
    }

    /** 마지막으로 안경이 알려 준 사진 개수 (`54 06`). 늘어나면 방금 촬영된 것이다. */
    private var lastPhotoCount = -1

    /**
     * 안경이 `54 06 <n>` 으로 알려 주는 사진 개수.
     *
     * 실물 M88Pro(펌웨어 0039003DV140) 로그로 확인한 사실:
     *  - 연결 직후 `54 06 28` = 40장 (기존 사진)
     *  - 촬영 버튼을 누르면 `54 06 29`, `54 06 2a` 처럼 **개수가 1씩 늘어난다** (06 02 버튼 이벤트는 오지 않는다)
     * 그래서 처음 받은 값은 기준값으로만 저장하고, 값이 **늘어날 때** 촬영으로 본다.
     * (우리가 `54 07` 을 보낸 뒤 개수가 줄거나 0 이 되는 것은 기준값 갱신만 한다)
     */
    private fun onPhotoCountReported(count: Int) {
        val previous = lastPhotoCount
        lastPhotoCount = count
        if (previous < 0) {
            appendLog("안경", "안경에 저장된 사진 ${count}장 (기준값)")
            return
        }
        if (count > previous) {
            appendLog("안경", "📸 안경 촬영 버튼으로 사진이 찍혔습니다 (사진 ${previous}장 → ${count}장).")
            handleShutterSignal("사진 수 ${previous}→${count}")
            return
        }
        if (count != previous) {
            appendLog("안경", "안경 사진 수 ${previous}장 → ${count}장")
        }
    }

    /** 촬영 신호 하나로 안경 사진 가져오기(+설명)를 시작한다. */
    private fun handleShutterSignal(source: String) {
        if (state.glassesMic) {
            appendLog(
                "안내",
                "안경 마이크(통화모드)를 켜 두면 안경이 '통화 중' 으로 잡혀 본체 촬영 버튼이 " +
                    "잠길 수 있습니다. '🕶️ 안경 마이크 사용' 을 끄면 대화 중에도 버튼이 눌립니다."
            )
        }
        when {
            !bleClient.isM88Pro() -> appendLog(
                "안내",
                "이 안경은 Wi-Fi 사진 전송(M88Pro) 방식이 아니라 안경에서 직접 가져올 수 없습니다. " +
                    "사진이 갤러리에 들어오면 바로 설명합니다."
            )

            !state.autoImportPhotos -> appendLog(
                "안내",
                "'안경 사진 바로 가져오기' 가 꺼져 있어 사진을 자동으로 가져오지 않습니다. " +
                    "켜 두면 버튼 한 번에 사진을 가져와 설명합니다."
            )

            else -> {
                appendLog("시스템", "🕶️ 사진을 안경에서 바로 가져옵니다… ($source)")
                importGlassesPhotos(auto = true)
            }
        }
    }

    /** 안경 사진이 갤러리로 들어오기를 기다리는 안내 (가져오기가 실패해도 설명 흐름을 살린다). */
    private fun expectGlassesPhoto() {
        if (!state.autoPhoto) {
            appendLog("안내", "'사진 자동 설명'이 꺼져 있습니다. 켜 두면 안경 사진을 바로 설명합니다.")
            return
        }
        if (photoWatcher == null) startPhotoWatcher()
        photoWatcher?.expectPhotoSoon(30_000L)
        appendLog(
            "시스템",
            if (state.session == SessionState.LIVE) "사진이 준비되면 바로 설명해 드립니다."
            else "사진이 준비되면 대화를 시작하지 않아도 바로 설명해 드립니다."
        )
    }

    fun refreshBlePermission() {
        state = state.copy(blePermissionText = BlePermissions.missingText(getApplication()))
        // 권한을 막 허용한 경우에도 블루투스 방송 수신을 시작한다.
        startGlassesAudioLink()
    }

    fun startBleScan() {
        refreshBlePermission()
        if (!BlePermissions.hasAll(getApplication())) {
            appendLog("안내", "근처 기기(블루투스) 권한을 허용해야 안경을 찾을 수 있습니다.")
            return
        }
        state = state.copy(bleDevices = emptyList())
        bleClient.startScan()
    }

    fun stopBleScan() {
        bleClient.stopScan()
    }

    fun connectBle(device: BleDeviceItem) {
        refreshBlePermission()
        if (!BlePermissions.hasAll(getApplication())) {
            appendLog("안내", "근처 기기(블루투스) 권한을 허용해야 안경에 연결할 수 있습니다.")
            return
        }
        state = state.copy(
            bleDeviceName = device.name.ifBlank { device.address },
            bleDiagnostics = ""
        )
        bleClient.connect(device.address, device.name.ifBlank { device.address })
    }

    fun disconnectBle() {
        bleClient.disconnect()
    }

    fun queryGlassesBattery() {
        if (state.bleState != BleState.CONNECTED) {
            appendLog("안내", "안경 BLE 에 먼저 연결해 주세요.")
            return
        }
        bleClient.queryBattery()
    }

    /** 🕶️ 안경으로 바로 찍어 물어보기 (UI 카드의 버튼) */
    fun captureWithGlasses() {
        if (state.bleState != BleState.CONNECTED) {
            appendLog("안내", "안경 BLE 에 먼저 연결해 주세요. 위의 '안경 BLE 연결' 카드에서 연결할 수 있습니다.")
            return
        }
        // M88Pro 는 앱이 안경 셔터를 누를 수 없다. 대신 안경에 있는 최신 사진을 가져와 바로 설명한다.
        // (대화를 켜지 않아도 되고, 예전처럼 "대화를 먼저 시작해야…" 안내가 뜨지 않는다)
        if (bleClient.isM88Pro()) {
            importAndDescribeNewestGlassesPhoto()
            return
        }
        if (state.session != SessionState.LIVE) {
            appendLog("안내", "대화를 먼저 시작해야 안경으로 찍은 사진을 물어볼 수 있습니다.")
            return
        }
        if (!state.bleProtocolSupported) {
            appendLog(
                "안내",
                "이 안경에는 HeyCyan/Oudmon 명령 채널이 없어 BLE 직접 촬영을 할 수 없습니다. " +
                    "대신 안경으로 찍은 사진이 갤러리에 들어오면 '새 사진 자동 설명'이 바로 설명합니다."
            )
            return
        }
        bleClient.captureAiPhoto()
    }

    fun markDiagnosticsCopied() {
        appendLog("시스템", "BLE UUID 진단 목록을 클립보드에 복사했습니다. 피클에게 붙여넣어 보내 주세요.")
    }

    fun onBlePermissionDenied() {
        refreshBlePermission()
        appendLog(
            "안내",
            "블루투스 검색/연결 권한이 없어 안경을 찾을 수 없습니다. 설정 > 앱 > M88 제미나이 > " +
                "권한에서 '근처 기기'를 허용해 주세요."
        )
    }

    fun notifyDiagnosticsEmpty() {
        appendLog("안내", "진단 목록이 아직 없습니다. '주변 안경 찾기'로 안경에 먼저 연결해 주세요.")
    }

    fun markPacketLogCopied() {
        appendLog("시스템", "수신 패킷 로그를 클립보드에 복사했습니다. 피클에게 붙여넣어 보내 주세요.")
    }

    fun notifyPacketLogEmpty() {
        appendLog(
            "안내",
            "아직 받은 패킷이 없습니다. 안경에 연결한 뒤 안경 버튼을 눌러 보세요. " +
                "신호가 들어오면 여기에 기록됩니다."
        )
    }

    /** 안경 버튼을 눌러 볼 수 있게 60초 동안 신호를 감시한다. */
    fun watchGlassesButton() {
        if (state.bleState != BleState.CONNECTED) {
            appendLog("안내", "먼저 안경에 연결해 주세요.")
            return
        }
        bleClient.watchForButton(60)
        appendLog("시스템", "60초 동안 안경 버튼 신호를 기다립니다. 지금 안경의 촬영 버튼을 눌러 보세요.")
    }

    /**
     * 앱을 열면 지난번에 성공했던 안경에 자동으로 다시 붙는다.
     * 안경 전원이 꺼져 있으면 켜질 때까지 백그라운드에서 계속 시도한다.
     */
    private fun tryAutoConnectSavedGlasses() {
        if (state.bleState == BleState.CONNECTED || state.bleState == BleState.CONNECTING) return
        if (!BlePermissions.hasAll(getApplication())) return
        val address = prefs.getString(KEY_GLASSES_ADDRESS, "").orEmpty()
        val name = prefs.getString(KEY_GLASSES_NAME, "").orEmpty()
        if (address.isBlank()) return
        val label = name.ifBlank { address }
        state = state.copy(bleDeviceName = label)
        appendLog("시스템", "지난번에 쓰던 안경($label)에 자동으로 연결합니다…")
        bleClient.connect(address, label)
    }

    /** 연결에 성공한 안경을 기억하거나 (다음 실행 때 자동 재연결에 사용) */
    private fun rememberGlasses() {
        val address = bleClient.lastConnectedAddress ?: return
        val name = bleClient.lastConnectedName.ifBlank { state.bleDeviceName }
        prefs.edit()
            .putString(KEY_GLASSES_ADDRESS, address)
            .putString(KEY_GLASSES_NAME, name)
            .apply()
        // 안경이 연결되면 대화를 안 하고 있어도 안경 버튼 사진을 잡을 수 있게 감시를 켠다.
        if (state.autoPhoto) startPhotoWatcher()
    }

    // ---------------------------------------------------------------- 안경 블루투스 오디오

    private fun startGlassesAudioLink() {
        if (!BlePermissions.hasAll(getApplication())) return
        audioLink.start()
    }

    /**
     * 블루투스 방송(안경 전원 켜짐/ACL 연결/페어링 완료)을 받았을 때.
     * 안경이 붙으면 오디오(HFP/A2DP)도 비어 있는지 확인해 바로 밀어 준다.
     */
    private fun handleAudioLinkEvent(event: GlassesAudioLink.Event) {
        mainHandler.post {
            when (event) {
                is GlassesAudioLink.Event.AclConnected -> {
                    val savedAddress = prefs.getString(KEY_GLASSES_ADDRESS, "").orEmpty()
                    val savedName = prefs.getString(KEY_GLASSES_NAME, "").orEmpty()
                    val ours = savedAddress.isBlank() ||
                        savedAddress.equals(event.address, ignoreCase = true) ||
                        (event.name.isNotBlank() && event.name.equals(savedName, ignoreCase = true))
                    refreshRoute()
                    if (ours) tryConnectGlassesAudio(auto = true)
                }

                is GlassesAudioLink.Event.AclDisconnected -> refreshRoute()

                GlassesAudioLink.Event.AdapterOn -> {
                    refreshRoute()
                    tryConnectGlassesAudio(auto = true)
                }

                GlassesAudioLink.Event.AdapterOff -> {
                    refreshRoute()
                    state = state.copy(audioLinkNote = "")
                }

                is GlassesAudioLink.Event.BondChanged -> {
                    if (event.state == BluetoothDevice.BOND_BONDED) {
                        appendLog("시스템", "안경 페어링이 끝났습니다. 오디오 연결을 이어서 시도합니다.")
                        tryConnectGlassesAudio(auto = true, force = true)
                    }
                }
            }
        }
    }

    /** 안경 오디오 장치가 붙거나 끊긴 순간 (AudioManager 콜백) */
    private fun onAudioDevicesChanged() {
        refreshRoute()
        if (state.session == SessionState.LIVE && state.engine == EngineMode.LIVE) {
            keepAudioRouteAlive()
        }
    }

    /**
     * 안경의 블루투스 오디오(통화·미디어)가 비어 있으면 연결을 시도한다.
     * BLE 로 붙는 순간·안경 전원을 켜는 순간·폰 블루투스가 켜질 때 자동으로 부른다.
     */
    fun tryConnectGlassesAudio(auto: Boolean = false, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastAudioAttemptAt < 20_000L) return
        lastAudioAttemptAt = now

        val address = prefs.getString(KEY_GLASSES_ADDRESS, "").orEmpty()
            .ifBlank { bleClient.lastConnectedAddress.orEmpty() }
        val name = prefs.getString(KEY_GLASSES_NAME, "").orEmpty()
            .ifBlank { state.bleDeviceName }
        if (address.isBlank() && name.isBlank()) return

        state = state.copy(audioAttempting = true)
        if (!auto) appendLog("시스템", "안경 블루투스 오디오 연결을 시도합니다…")

        // 자동 시도에서는 페어링 창을 띄우지 않는다 (사용자가 버튼을 눌렀을 때만).
        val result = audioLink.connect(address, name, allowBonding = !auto)
        val note = when (result) {
            GlassesAudioLink.Result.ALREADY_CONNECTED -> ""
            GlassesAudioLink.Result.WAITING_PROXY,
            GlassesAudioLink.Result.REQUESTED -> "오디오 연결 요청 중…"

            GlassesAudioLink.Result.BONDING ->
                "페어링 창이 떴습니다. 안경의 '연결'을 눌러 주세요."

            GlassesAudioLink.Result.NOT_BONDED ->
                "폰에 아직 페어링되지 않았습니다. '블루투스 설정'에서 M88Pro 를 한 번 페어링해 주세요."

            GlassesAudioLink.Result.NO_PERMISSION ->
                "근처 기기 권한이 필요합니다. 앱 권한에서 '근처 기기'를 허용해 주세요."

            GlassesAudioLink.Result.ADAPTER_OFF ->
                "폰 블루투스가 꺼져 있습니다. 켜 두면 안경 전원을 켤 때 자동으로 붙습니다."

            GlassesAudioLink.Result.NO_ADAPTER -> "이 폰에서 블루투스를 쓸 수 없습니다."

            GlassesAudioLink.Result.BLOCKED ->
                "안드로이드 정책상 앱이 오디오 연결을 직접 켤 수 없습니다. '블루투스 설정'에서 안경을 한 번 눌러 주세요."

            GlassesAudioLink.Result.FAILED ->
                "'블루투스 설정'에서 안경을 눌러 연결해 주세요."
        }
        state = state.copy(audioAttempting = false, audioLinkNote = note)

        when (result) {
            GlassesAudioLink.Result.ALREADY_CONNECTED -> {
                refreshRoute()
                if (!auto) appendLog("시스템", "안경 오디오가 이미 연결돼 있습니다.")
            }

            GlassesAudioLink.Result.REQUESTED,
            GlassesAudioLink.Result.WAITING_PROXY -> {
                appendLog("시스템", "안경 오디오 연결을 요청했습니다. 잠시 뒤 자동으로 확인합니다.")
                scheduleAudioRouteRecheck()
            }

            else -> {
                // 자동 시도에서 되풀이되는 안내로 대화 기록을 채우지 않는다.
                if (!auto || result == GlassesAudioLink.Result.BLOCKED ||
                    result == GlassesAudioLink.Result.NOT_BONDED
                ) {
                    appendLog("안내", note)
                }
                refreshRoute()
            }
        }
    }

    /** 연결 요청 뒤 몇 초간은 오디오 장치가 실제로 붙었는지 다시 확인한다. */
    private fun scheduleAudioRouteRecheck() {
        listOf(3_000L, 8_000L).forEach { waitMs ->
            mainHandler.postDelayed({
                refreshRoute()
                if (state.session == SessionState.LIVE && state.engine == EngineMode.LIVE) {
                    keepAudioRouteAlive()
                }
            }, waitMs)
        }
    }

    /** 상단 글래스 카드의 '블루투스 설정' — 앱이 직접 못 붙일 때의 마지막 안내 경로 */
    fun openBluetoothSettings() {
        val opened = audioLink.openBluetoothSettings()
        appendLog(
            "시스템",
            if (opened) {
                "폰 블루투스 설정을 열었습니다. 목록에서 안경(M88Pro)을 눌러 연결해 주세요. " +
                    "한 번 연결해 두면 다음부터는 안경 전원을 켤 때 폰이 먼저 붙습니다."
            } else {
                "블루투스 설정을 열지 못했습니다. 폰 설정 > 연결 > 블루투스에서 안경을 연결해 주세요."
            }
        )
    }

    // ---------------------------------------------------------------- 호출어 대기

    /**
     * 대화를 켜지 않은 상태에서 "제미나이", "피클" 같은 호출어를 듣고 대화를 시작한다.
     * SpeechRecognizer 는 LIVE 세션의 마이크와 같이 쓸 수 없으므로 세션이 시작되면 반드시 끊는다.
     */
    private fun startWakeListening() {
        if (!state.wakeWordEnabled) return
        if (state.session != SessionState.IDLE) return
        if (!hasRecordPermission()) return
        if (wakeListening) return
        // TTS 가 읽는 중에는 호출어 인식기를 켜지 않는다 (TTS 소리를 '자비스' 로 알아듣지 않게).
        if (tts.isSpeaking) return
        val input = wakeInput ?: SpeechInput(getApplication()).also { wakeInput = it }
        if (!input.isAvailable()) {
            state = state.copy(
                wakeStatusText = "음성 인식 서비스 없음",
                wakeErrorText = input.availabilityText()
            )
            if (!wakeErrorLogged) {
                wakeErrorLogged = true
                appendLog(
                    "안내",
                    "이 휴대폰에서 음성 인식 서비스를 찾지 못했습니다. Google 앱 > 설정 > 음성 > \"Hey Google\" 및 Voice Match, 또는 설정 > 일반 > 언어 및 입력 > 음성 인식을 확인해 주세요."
                )
            }
            return
        }
        wakeListening = true
        wakeErrorLogged = false
        input.start(object : SpeechInput.Listener {
            override fun onReady() {
                state = state.copy(wakeListening = true, wakeStatusText = "듣는 중 · \"자비스\"") 
            }

            override fun onPartial(text: String) {
                onWakeHeard(text)
            }

            override fun onFinal(text: String) {
                onWakeHeard(text)
            }

            override fun onError(message: String) {
                state = state.copy(wakeErrorText = message)
                // 되풀이되는 네트워크 오류로 기록을 채우지 않는다.
                if (!wakeErrorLogged) {
                    wakeErrorLogged = true
                    appendLog("안내", "호출어 인식: $message")
                }
            }
        }, continuousMode = true)
        state = state.copy(wakeListening = true, wakeStatusText = "듣는 중 · \"자비스\"")
        appendLog(
            "시스템",
            "🎙️ 호출어 대기 중입니다. \"자비스\" 라고 말하면 대화를 시작합니다."
        )
    }

    private fun stopWakeListening() {
        if (!wakeListening) return
        wakeListening = false
        runCatching { wakeInput?.stop() }
        state = state.copy(wakeListening = false, wakeStatusText = "호출어 대기 꺼짐")
    }

    /**
     * 3초마다 도는 감시 루프에서 호출어 대기가 살아 있는지 확인하고, 죽어 있으면 되살린다.
     * (권한을 나중에 허용했거나, 인식기가 조용히 멈춘 경우를 스스로 복구한다)
     */
    private fun keepWakeListening() {
        updateWakeStatus()
        if (!state.wakeWordEnabled) return
        if (state.session != SessionState.IDLE) return
        if (!hasRecordPermission()) return
        // 대기 중 사진 설명(TTS)을 읽는 동안은 호출어를 켜지 않는다.
        if (tts.isSpeaking) return

        if (!wakeListening) {
            startWakeListening()
            return
        }
        val input = wakeInput ?: return
        val silentFor = SystemClock.elapsedRealtime() - input.lastHeardAt
        if (!input.isListening && silentFor > 12_000L) {
            // 한동안 인식기가 살아나지 않았다 — 새로 만든다.
            if (SystemClock.elapsedRealtime() - lastWakeNoteAt > 30_000L) {
                lastWakeNoteAt = SystemClock.elapsedRealtime()
                appendLog("안내", "호출어 인식이 멈춰 있어 자동으로 다시 켰습니다.")
            }
            wakeListening = false
            runCatching { input.stop() }
            mainHandler.postDelayed({
                if (state.session == SessionState.IDLE && state.wakeWordEnabled) startWakeListening()
            }, 500L)
        }
    }

    private fun updateWakeStatus() {
        val input = wakeInput
        val text = when {
            !state.wakeWordEnabled -> "호출어 대기 꺼짐"
            state.session != SessionState.IDLE -> "대화 중 · 호출어는 쉼"
            !hasRecordPermission() -> "마이크 권한 필요"
            input == null -> "준비 중…"
            !input.isAvailable() -> "음성 인식 서비스 없음"
            input.isListening -> "듣는 중 · \"자비스\""
            wakeListening -> "다시 듣는 중… (${input.restartCount}회 재시작)"
            else -> "대기 멈춤 · 곧 다시 켭니다"
        }
        val error = input?.lastError.orEmpty()
        if (text != state.wakeStatusText || error != state.wakeErrorText) {
            state = state.copy(wakeStatusText = text, wakeErrorText = error)
        }
    }

    /** 화면의 '호출어 다시 켜기' 버튼 */
    fun restartWakeListening() {
        stopWakeListening()
        wakeErrorLogged = false
        mainHandler.postDelayed({
            if (state.session == SessionState.IDLE) {
                startWakeListening()
            } else {
                appendLog("안내", "지금은 대화 중이라 호출어를 켜지 않습니다. 대화를 끝내면 자동으로 다시 켜집니다.")
            }
        }, 300L)
    }

    /** 호출어가 들렸는지 확인하고, 들렸으면 대화를 시작한다. */
    private fun onWakeHeard(text: String) {
        if (!wakeListening) return
        if (state.session != SessionState.IDLE) return
        val normalized = text.replace(" ", "").lowercase(Locale.KOREA)
        if (normalized.isBlank()) return
        val hit = WAKE_VARIANTS.any { normalized.contains(it) } ||
            (normalized.length <= 8 && normalized.contains(WAKE_SHORT))
        if (!hit) return
        val now = System.currentTimeMillis()
        if (now - lastWakeAt < 3_000L) return
        lastWakeAt = now

        appendLog("나", text)
        appendLog("시스템", "🎙️ \"$WAKE_WORD\" 를 들었습니다. 대화를 시작합니다.")
        // 마이크를 비운 뒤에 Live 세션을 시작한다 (인식기와 녹음이 부딪히지 않게).
        stopWakeListening()
        mainHandler.postDelayed({
            if (state.session == SessionState.IDLE) startSession() else startWakeListening()
        }, 350L)
    }

    /** 설정 스위치: 호출어 대기 켜기/끄기 (삼성 폰에서 나는 띠링 소리가 거슬리면 끈다) */
    fun setWakeWordEnabled(enabled: Boolean) {
        state = state.copy(wakeWordEnabled = enabled)
        prefs.edit().putBoolean(KEY_WAKE_WORD, enabled).apply()
        if (enabled) {
            appendLog("시스템", "🎙️ 호출어 대기를 켰습니다. \"$WAKE_WORD\" 라고 말해 보세요.")
            if (state.session == SessionState.IDLE) startWakeListening()
        } else {
            stopWakeListening()
            appendLog(
                "시스템",
                "호출어 대기를 껐습니다. 대화는 '실시간 대화 시작' 버튼이나 안경 버튼으로 시작합니다."
            )
        }
    }

    // ---------------------------------------------------------------- 안경 사진 Wi-Fi 가져오기

    /**
     * M88Pro 안경에 저장된 사진을 Wi-Fi(FTP)로 직접 가져온다.
     *
     * 공식 앱과 같은 순서로 진행한다.
     *  1. 휴대폰에 임시 핫스팟(LocalOnlyHotspot)을 연다 — 안경은 2.4GHz 만 된다.
     *  2. BLE(`33f3`)로 핫스팟 SSID·비밀번호를 보낸다 (`54 01`/`54 02`).
     *  3. `54 13 01` 로 안경 Wi-Fi 를 켠다.
     *  4. 안경이 `54 04` 로 자기 IP 를 알려 주면 FTP(21, bk7258/123456)로 목록을 받는다.
     *  5. 새 사진을 내려받아 갤러리(DCIM/M88글래스)에 저장한다.
     *  6. `54 07`(다운로드 완료)과 `54 13 00`(Wi-Fi 끄기)으로 마무리하고 핫스팟을 닫는다.
     */
    fun importGlassesPhotos(auto: Boolean = false, fallbackLatest: Boolean = false) {
        if (state.photoImporting) {
            appendLog("안내", "이미 안경 사진을 가져오는 중입니다.")
            return
        }
        if (state.bleState != BleState.CONNECTED) {
            appendLog("안내", "안경 BLE 에 먼저 연결한 뒤 사진을 가져올 수 있습니다.")
            return
        }
        if (!bleClient.isM88Pro()) {
            appendLog(
                "안내",
                "이 안경은 Wi-Fi 사진 전송(M88Pro) 방식이 아니어서 직접 가져오기를 할 수 없습니다. " +
                    "사진이 갤러리에 들어오면 자동 설명이 처리합니다."
            )
            return
        }
        refreshWifiPermission()
        val missingAp = glassesAp.missingPermissions()
        if (missingAp.isNotEmpty()) {
            appendLog(
                "안내",
                if (missingAp.contains("android.permission.NEARBY_WIFI_DEVICES")) {
                    "사진을 가져오려면 '근처 Wi-Fi 기기' 권한이 필요합니다. 화면의 안내를 눌러 허용해 주세요."
                } else {
                    "사진을 가져오려면 위치 권한이 필요합니다. 설정 > 앱 > M88 제미나이 > 권한에서 허용해 주세요."
                }
            )
            return
        }
        // 공식 앱(Wheatpro)과 같은 순서로 먼저 시도한다:
        //   54 13 01(안경 AP 켜기) → 54 04 로 안경 주소 → 휴대폰이 안경 AP 에 접속 → FTP 다운로드
        // 안경 AP 접속이 안 되면 예전의 휴대폰 핫스팟 방식으로 폴백한다.
        viewModelScope.launch {
            val done = runCatching { importViaGlassesAp(auto, fallbackLatest) }
                .onFailure { appendLog("안경", "안경 Wi-Fi(AP) 방식 실패: ${it.message}") }
                .getOrDefault(false)
            if (!done) {
                runCatching { glassesAp.release() }
                acceptApWifiIp = false
                appendLog(
                    "안내",
                    "안경 Wi-Fi(AP)로 가져오지 못해 휴대폰 핫스팟 방식으로 다시 시도합니다."
                )
                importGlassesViaHotspot(auto, fallbackLatest)
            }
        }
    }

    /** 예전 방식: 휴대폰 핫스팟을 열고 안경이 그 핫스팟에 붙기를 기다린다 (폴백). */
    private fun importGlassesViaHotspot(auto: Boolean = false, fallbackLatest: Boolean = false) {
        // 사용자가 켜 둔 2.4GHz 모바일 핫스팟을 쓰는 경우에는 임시 핫스팟을 열지 않으므로
        // 핫스팟 권한도 필요 없다 (권한이 막혀 있어도 저장한 핫스팟으로는 가져올 수 있다).
        val customSsid = state.customHotspotSsid.trim()
        val useCustom = state.useCustomHotspot && customSsid.isNotEmpty()
        if (state.useCustomHotspot && customSsid.isEmpty()) {
            appendLog(
                "안내",
                "'내 모바일 핫스팟(2.4GHz) 사용' 이 켜져 있는데 핫스팟 이름(SSID)이 비어 있어 " +
                    "임시 핫스팟으로 가져옵니다. 이름·비밀번호를 한 번 저장해 두면 다음부터 바로 붙습니다."
            )
        }
        refreshWifiPermission()
        if (!useCustom) {
            val missing = hotspot.missingPermissions()
            if (missing.isNotEmpty()) {
                appendLog(
                    "안내",
                    if (missing.contains("android.permission.NEARBY_WIFI_DEVICES")) {
                        "사진을 가져오려면 '근처 Wi-Fi 기기' 권한이 필요합니다. 화면의 안내를 눌러 허용해 주세요. " +
                            "(권한을 주기 싫으면 '📶 2.4GHz 모바일 핫스팟 직접 지정' 을 켜고, 폰 설정에서 2.4GHz 핫스팟을 켜 두면 됩니다)"
                    } else {
                        "사진을 가져오려면 위치 권한이 필요합니다(안드로이드 12 이하 핫스팟). 설정 > 앱 > M88 제미나이 > 권한에서 허용해 주세요."
                    }
                )
                return
            }
            if (!hotspot.isSupported()) {
                appendLog("안내", "이 휴대폰에서는 앱이 임시 핫스팟을 열 수 없습니다.")
                return
            }
        }

        state = state.copy(photoImporting = true, photoImportStatus = "안경 Wi-Fi 준비 중…")
        if (!auto) appendLog("시스템", "📥 안경에 저장된 사진을 Wi-Fi 로 가져옵니다…")

        viewModelScope.launch {
            var resultText = ""
            var success = false
            var downloadedCount = 0
            // `54 13 01`(안경 Wi-Fi 켜기)을 실제로 보낸 경우에만 `54 13 00`(끄기)으로 마무리한다.
            // 핫스팟을 열지 못했는데 끄기를 보내면 안경이 계속 쓰고 있는 Wi-Fi 를 꺼 버린다.
            var wifiTurnedOn = false
            try {
                val credentials: LocalHotspot.Credentials
                if (useCustom) {
                    // 안드로이드가 정하는 임시 핫스팟(5GHz 로 열릴 수 있음) 대신,
                    // 사용자가 폰 설정에서 2.4GHz 로 켜 둔 핫스팟 정보를 그대로 안경에 보낸다.
                    credentials = LocalHotspot.Credentials(customSsid, state.customHotspotPassword)
                    step("저장한 2.4GHz 핫스팟 '${credentials.ssid}' 에 붙입니다…")
                    appendLog(
                        "시스템",
                        "📶 저장한 2.4GHz 모바일 핫스팟 '${credentials.ssid}' 로 안경을 붙입니다 " +
                            "(임시 핫스팟은 열지 않습니다)."
                    )
                    logLocalNetworkDiagnostics()
                } else {
                    step("휴대폰 임시 핫스팟을 엽니다…")
                    val hotspotResult = withContext(Dispatchers.IO) { hotspot.start() }
                    credentials = hotspotResult.getOrElse { error ->
                        step("핫스팟을 열지 못했습니다: ${error.message}")
                        appendLog("오류", "휴대폰 핫스팟을 열지 못했습니다: ${error.message}")
                        return@launch
                    }
                    step("핫스팟 열림 (${credentials.ssid})")
                    // 진단: 실제로 열린 대역(2.4GHz/5GHz)·채널·휴대폰 주소를 대화 기록에 남긴다.
                    // (안경은 2.4GHz 전용이라 5GHz 로 열리면 끝까지 못 붙는다 — 화면에서 바로 알 수 있게)
                    val info = withContext(Dispatchers.IO) { hotspot.describeOpenedHotspot() }
                    appendLog("안경", "📶 임시 핫스팟 진단: ${info.summary}")
                    if (info.not24Ghz) {
                        appendLog(
                            "안내",
                            "이 휴대폰이 2.4GHz 가 아닌 대역으로 임시 핫스팟을 열었습니다(안경은 2.4GHz 전용). " +
                                "그래도 계속 찾아봅니다. 계속 실패하면 '📶 2.4GHz 모바일 핫스팟 직접 지정' 을 켜고 " +
                                "폰 설정 > 모바일 핫스팟에서 대역을 2.4GHz 로 켜 두세요."
                        )
                    }
                }

                step("안경에 Wi-Fi 정보를 보냅니다…")
                // SSID·비밀번호는 한 글자씩 나눈 여러 프레임이다. BLE 는 한 번에 하나만 처리하므로
                // 프레임 사이를 넉넉히(200ms) 띄워 **비밀번호 프레임이 묻히지 않게** 한다.
                bleClient.sendM88Commands(
                    M88Wifi.credentialFrames(credentials.ssid, credentials.passphrase),
                    withResponse = true,
                    gapMs = 200L
                )
                wifiTurnedOn = bleClient.sendM88Commands(
                    listOf(M88Wifi.buildWifiSwitch(true) to "안경 Wi-Fi 켜기"),
                    withResponse = true
                )
                if (!wifiTurnedOn) {
                    appendLog(
                        "오류",
                        "안경 Wi-Fi 켜기 명령을 보내지 못했습니다 — 안경 연결을 확인해 주세요."
                    )
                }

                step("안경이 접속하기를 기다립니다…")
                // 실물 로그(08:22:16~08:22:28): 안경은 `54 04 01 c0a83001`(상태 1, 게이트웨이
                // 192.168.48.1)을 먼저 보내고, DHCP 와 FTP 서버를 올린 뒤 `54 04 02 <안경 IP>` 를 보낸다.
                // 예전 코드는 상태 1 에서 대기를 끝내 버려 안경이 FTP 를 열기도 전에 포기했다.
                // 이제는 **쓸 수 있는 안경 IP**(상태 2, 휴대폰 주소가 아님)만 대기를 끝낸다.
                wifiStateReported = false
                wifiReportCount = 0
                lastReportedSubnetPrefix = null
                var reported = awaitWifiIp(12_000L)
                appendLog(
                    "안경",
                    "54 04 대기(12초): 상태 보고 ${wifiReportCount}회 · 힌트 대역 " +
                        (lastReportedSubnetPrefix ?: "없음")
                )
                if (reported == null && !wifiStateReported) {
                    // `54 04` 자체가 한 번도 안 왔다 — 안경이 접속 정보를 잊었을 수 있으니
                    // Wi-Fi 켜기만이 아니라 자격증명부터 다시 보낸다.
                    step("IP 보고가 없어 SSID·비밀번호를 다시 보냅니다…")
                    bleClient.sendM88Commands(
                        M88Wifi.credentialFrames(credentials.ssid, credentials.passphrase),
                        withResponse = true,
                        gapMs = 200L
                    )
                    wifiTurnedOn = bleClient.sendM88Commands(
                        listOf(M88Wifi.buildWifiSwitch(true) to "안경 Wi-Fi 다시 켜기"),
                        withResponse = true
                    )
                    reported = awaitWifiIp(12_000L)
                    appendLog(
                        "안경",
                        "54 04 다시 대기(12초): 상태 보고 ${wifiReportCount}회 · 힌트 대역 " +
                            (lastReportedSubnetPrefix ?: "없음")
                    )
                }
                // 안경이 IP 를 알려 주지 않을 때 훑을 대역. 저장한 2.4GHz 핫스팟을 쓰는 경우에는
                // 안드로이드 테더링 기본 대역까지 함께 훑는다(인터페이스 열거가 놓쳐도 찾도록).
                val extraPrefixes =
                    if (useCustom) GlassesFtp.TETHER_PREFIXES else emptyList()
                var ip: String? = reported
                if (ip == null) {
                    // 상태 1(접속 중)은 받았는데 `54 04 02` 가 끝내 안 오는 펌웨어를 대비한다.
                    // 안경이 알려 준 서브넷(예: 192.168.48)을 훑어 FTP(21) 인사를 돌려주는 호스트를 찾는다.
                    // 안경이 DHCP 로 IP 를 받은 뒤 FTP 서버를 여는 데 몇 초 걸리므로,
                    // 2초 간격으로 최대 4번 다시 찾는다 (탐색 자체는 힌트 서브넷을 우선 훑는다).
                    step("안경이 IP를 알려 주지 않아 핫스팟 안에서 FTP를 찾습니다…")
                    ip = findGlassesHostRetrying(
                        attempts = 4,
                        intervalMs = 2_000L,
                        extraPrefixes = extraPrefixes
                    )
                }
                if (ip == null) {
                    resultText = if (useCustom) {
                        "안경이 핫스팟 '${customSsid}' 에 붙지 않았습니다. 안경 전원을 켜 둔 채, 폰 설정 > " +
                            "모바일 핫스팟이 켜져 있고 대역이 2.4GHz 인지 그리고 저장한 이름·비밀번호가 맞는지 " +
                            "확인해 주세요."
                    } else {
                        "안경이 핫스팟에 붙지 않았습니다. 안경 전원을 켜 둔 채 다시 시도해 주세요. " +
                            "(휴대폰이 5GHz 핫스팟만 열면 안경이 못 붙습니다 — '📶 2.4GHz 모바일 핫스팟 직접 지정' 을 켜 보세요)"
                    }
                    appendLog("안내", resultText)
                    return@launch
                }
                step("안경 접속됨 (IP $ip)")

                step("안경 사진 목록을 받는 중…")
                // 방금 찍은 사진 한 장만 필요하다 — 자동(안경 버튼)은 최신 1장, 직접 가져오기는 최신 10장.
                val limit = if (auto) 1 else 10
                var downloaded = try {
                    withContext(Dispatchers.IO) { fetchNewPhotos(ip, limit) }
                } catch (e: Exception) {
                    // IP 는 받았는데 FTP 가 거부된 경우, 핫스팟 안에서 한 번 더 찾아 본다.
                    step("FTP 접속 실패 — 안경 주소를 다시 찾아봅니다…")
                    val retryHost = withContext(Dispatchers.IO) {
                        GlassesFtp.findGlassesHost(
                            hintPrefix = lastReportedSubnetPrefix,
                            extraPrefixes = extraPrefixes,
                            onNote = { note -> appendLog("안경", note) }
                        )
                    }
                    if (retryHost != null) {
                        ip = retryHost
                        withContext(Dispatchers.IO) { fetchNewPhotos(ip, limit) }
                    } else {
                        throw e
                    }
                }
                if (downloaded.isEmpty() && auto) {
                    // 촬영 직후에는 안경이 파일을 다 쓰기 전일 수 있다 — 한 번만 더 확인한다.
                    step("사진이 아직 저장 중일 수 있어 잠시 뒤 다시 확인합니다…")
                    delay(1_500L)
                    val retry = runCatching {
                        withContext(Dispatchers.IO) { fetchNewPhotos(ip, limit) }
                    }.getOrDefault(emptyList())
                    if (retry.isNotEmpty()) downloaded = retry
                }
                if (downloaded.isEmpty()) {
                    resultText = "안경에 새로 가져올 사진이 없습니다."
                    appendLog("시스템", resultText)
                    success = true
                    if (fallbackLatest) describeLatestPhotoFallback()
                    return@launch
                }

                downloadedCount = downloaded.size
                step("사진 ${downloaded.size}장을 갤러리에 저장했습니다.")
                appendLog("시스템", "📥 안경 사진 ${downloaded.size}장을 갤러리(DCIM/M88글래스)에 저장했습니다.")
                success = true
                resultText = "사진 ${downloaded.size}장 저장 완료"

                // fetchNewPhotos 는 최신 먼저로 돌려준다 — 첫 항목이 방금 찍은 사진이다.
                describeImportedPhoto(downloaded)
            } catch (e: Exception) {
                resultText = "사진을 가져오지 못했습니다: ${e.message}"
                appendLog("오류", resultText)
            } finally {
                runCatching {
                    // `54 07`(다운로드 완료)은 **사진을 실제로 받았을 때만** 보낸다.
                    // 안 받았는데 보내면 안경이 사진을 '전송됨' 으로 정리해 버릴 수 있다.
                    val doneFrames = ArrayList<Pair<ByteArray, String>>()
                    if (success && downloadedCount > 0) {
                        doneFrames.add(M88Wifi.buildDownloadDone() to "다운로드 완료 알림")
                    }
                    // `54 13 00`(안경 Wi-Fi 끄기)도 **이번에 직접 켰을 때만** 보낸다.
                    // 핫스팟을 못 열어 아무것도 보내지 않은 경우(08:22:54 연속 촬영)에 끄기를 보내면,
                    // 다른 가져오기가 쓰고 있는 안경 Wi-Fi 를 꺼 버린다.
                    if (wifiTurnedOn) {
                        doneFrames.add(M88Wifi.buildWifiSwitch(false) to "안경 Wi-Fi 끄기")
                    }
                    if (doneFrames.isNotEmpty()) {
                        bleClient.sendM88Commands(doneFrames, withResponse = false, gapMs = 120L)
                    }
                }
                withContext(Dispatchers.IO) { runCatching { hotspot.stop() } }
                wifiIpWaiter = null
                state = state.copy(
                    photoImporting = false,
                    photoImportStatus = if (success) resultText else "가져오기 실패 — 로그를 확인해 주세요"
                )
                if (!success && resultText.isNotBlank() && !auto) {
                    appendLog("안내", "사진을 못 가져왔습니다. 안경 전원과 'BLE 수신 패킷 로그'를 확인해 주세요.")
                }
            }
        }
    }

    /**
     * 공식 앱(`Wheatpro`)과 같은 방식 — **휴대폰이 안경의 Wi-Fi AP 에 접속**해 사진을 가져온다.
     *
     *  1. `54 05`(사진 개수 조회) + `54 13 01`(안경 AP 켜기)
     *  2. 안경이 `54 04 01 c0a83001`(상태 1, AP 주소 192.168.48.1)을 보낸다
     *  3. 휴대폰이 SSID `<기기이름>-<MAC4>` / `12345678` (또는 `_P2P_WIFI` / `123456789`)로 접속
     *  4. 그 네트워크에 묶인 소켓으로 FTP(21, bk7258/123456)에서 최신 사진 다운로드
     *  5. `54 07`(다운로드 완료), `54 13 00`(AP 끄기), 접속 해제
     *
     * @return 안경 AP 에 접속해 가져오기 단계까지 갔으면 true. 접속 자체를 못 했으면 false(폴백 필요).
     */
    private suspend fun importViaGlassesAp(auto: Boolean, fallbackLatest: Boolean = false): Boolean {
        val bleName = bleClient.lastConnectedName
        val bleAddress = bleClient.lastConnectedAddress
        state = state.copy(photoImporting = true, photoImportStatus = "안경 Wi-Fi(AP) 준비 중…")
        if (!auto) {
            appendLog("시스템", "📥 안경이 연 Wi-Fi(AP)에 직접 접속해 사진을 가져옵니다…")
        }
        var success = false
        var downloadedCount = 0
        var wifiTurnedOn = false
        var reachedGlasses = false
        try {
            acceptApWifiIp = true
            wifiStateReported = false
            wifiReportCount = 0
            lastReportedSubnetPrefix = null

            step("안경 Wi-Fi(AP)를 켭니다…")
            if (!glassesAp.ensureWifiEnabled()) {
                appendLog("안내", "휴대폰 Wi-Fi 가 꺼져 있습니다. 안경 사진은 Wi-Fi 로만 받을 수 있어 켜 주셔야 합니다.")
            }
            if (!glassesAp.isLocationEnabled()) {
                appendLog(
                    "안내",
                    "위치 서비스가 꺼져 있어 Wi-Fi 검색·접속이 막힐 수 있습니다. 안드로이드 12 이하에서는 위치를 켜 주세요."
                )
            }
            val sentToGlasses = bleClient.sendM88Commands(
                listOf(
                    M88Wifi.buildFileCountQuery() to "사진 개수 조회",
                    M88Wifi.buildWifiSwitch(true) to "안경 Wi-Fi(AP) 켜기"
                ),
                withResponse = true,
                gapMs = 150L
            )
            // 실제로 전송됐을 때만 '켰음' 으로 본다 — 나중에 보내는 `54 13 00`(끄기)의 기준이다.
            wifiTurnedOn = sentToGlasses
            if (!sentToGlasses) {
                appendLog(
                    "오류",
                    "안경에 Wi-Fi(AP) 켜기 명령을 보내지 못했습니다 (안경이 쓰기 완료를 알려 주지 않음). " +
                        "안경 전원을 확인한 뒤 다시 시도해 주세요."
                )
                step("안경 Wi-Fi(AP) 켜기 명령 전송 실패")
                return false
            }

            // 안경이 알려 주는 AP 주소 (실물: 54 04 01 c0a83001 = 192.168.48.1)
            var reported = awaitWifiIp(6_000L)
            if (reported == null) reported = awaitWifiIp(4_000L)
            appendLog(
                "안경",
                "54 04(AP) 대기: 보고 ${wifiReportCount}회 · 안경 주소 ${reported ?: "없음"}"
            )
            // `54 04 01` 은 "AP 를 켰다" 는 뜻이고, 실제 SSID 비콘은 조금 뒤에 올라온다.
            // 바로 접속을 시도하면 휴대폰이 "그런 네트워크 없음" 으로 즉시 포기한다 (v2.3.9).
            if (reported != null) delay(AP_BEACON_WAIT_MS)
            if (!glassesAp.isWifiEnabled()) {
                appendLog(
                    "안내",
                    "휴대폰 Wi-Fi 가 꺼져 있습니다. 안경 사진은 휴대폰이 안경 Wi-Fi 에 직접 붙어야 받을 수 있어요. " +
                        "폰 설정에서 Wi-Fi 를 켜 주세요(안드로이드 10 부터는 앱이 대신 켜지 못합니다)."
                )
            }

            // 후보 목록으로 접속을 시도하고, 실패 이유를 로그에 남긴다.
            suspend fun attemptJoin(
                list: List<GlassesAp.Candidate>,
                timeoutMs: Long,
                label: String
            ): GlassesAp.Joined? {
                if (list.isEmpty()) return null
                val startedAt = SystemClock.elapsedRealtime()
                val result = runCatching {
                    glassesAp.join(
                        list,
                        onNote = { appendLog("안경", it) },
                        attemptTimeoutMs = timeoutMs
                    )
                }.onFailure { appendLog("안경", "$label 접속 실패: ${it.message}") }
                val spent = SystemClock.elapsedRealtime() - startedAt
                if (result.isFailure) {
                    appendLog("안경", "$label: ${spent}ms 만에 끝남 (후보 ${list.size}개)")
                }
                return result.getOrNull()
            }

            step("안경 Wi-Fi(AP)에 접속하는 중…")
            // 1단계: 이름으로 만든 유력 후보 몇 개만 짧게 시도한다.
            val named = glassesAp.candidates(bleName, bleAddress)
            var joined = attemptJoin(named.take(3), 10_000L, "기본 후보")

            // 2단계: 주변 Wi-Fi 를 훑어 안경처럼 생긴 SSID(이름·MAC·제조사 주소)를 찾아 시도한다.
            if (joined == null) {
                step("주변 Wi-Fi에서 안경 AP를 찾는 중…")
                val scanned = withContext(Dispatchers.IO) {
                    glassesAp.scanForGlassesSsid(bleName, bleAddress)
                }
                if (scanned.isNotEmpty()) {
                    appendLog(
                        "안경",
                        "검색된 안경 후보: " + scanned.map { it.label }.distinct().joinToString(", ")
                    )
                    joined = attemptJoin(scanned.take(6), 12_000L, "검색된 후보")
                }
            }

            // 3단계: 남은 후보(비밀번호 변형 등)도 마저 시도한다.
            if (joined == null && named.size > 3) {
                joined = attemptJoin(named.drop(3).take(3), 10_000L, "추가 후보")
            }

            // 4단계: 위 단계가 모두 순식간에 실패했다면(1초 이내) 안경 AP 신호가 아직 안 올라온 것이다.
            //   잠깐 기다렸다가 한 번 더 시도한다 — 예전에는 이대로 포기하고 안경 Wi-Fi 를 꺼 버렸다.
            if (joined == null) {
                step("안경 Wi-Fi 신호를 다시 기다리는 중…")
                appendLog("안경", "첫 시도에서 붙지 못했습니다 — 2초 뒤 한 번 더 시도합니다.")
                delay(AP_RETRY_WAIT_MS)
                joined = attemptJoin(named.take(4), 15_000L, "재시도")
            }
            val ap = joined
            if (ap == null) {
                acceptApWifiIp = false
                appendLog("안내", "안경 Wi-Fi(AP)에 접속하지 못했습니다.")
                return false
            }
            acceptApWifiIp = false
            reachedGlasses = true
            appendLog("안경", "안경 Wi-Fi '${ap.ssid}' 접속됨 (게이트웨이 ${ap.gateway ?: "?"})")

            // FTP 주소: 안경이 알려 준 주소 → 접속한 네트워크의 게이트웨이 → 192.168.48.1
            val hosts = LinkedHashSet<String>()
            reported?.let { hosts.add(it) }
            ap.gateway?.let { hosts.add(it) }
            hosts.add("192.168.48.1")
            var ip: String? = null
            for (host in hosts) {
                if (glassesAp.probeFtp(host, M88Wifi.FTP_PORT, ap.factory)) {
                    ip = host
                    break
                }
            }
            if (ip == null) ip = hosts.firstOrNull()
            if (ip == null) throw IllegalStateException("안경 FTP 주소를 찾지 못했습니다")
            step("안경 접속됨 (IP $ip)")

            step("안경 사진 목록을 받는 중…")
            // 방금 찍은 사진 한 장만 필요하다 — 자동(안경 버튼)은 최신 1장, 직접 가져오기는 최신 10장.
            // (여러 장 받으면 엉뚱한 사진을 설명할 위험만 커진다)
            val limit = if (auto) 1 else 10
            var downloaded = try {
                withContext(Dispatchers.IO) { fetchNewPhotos(ip, limit, ap.factory) }
            } catch (e: Exception) {
                step("FTP 접속 실패 — 다른 주소로 다시 시도합니다…")
                val alt = hosts.firstOrNull { it != ip && glassesAp.probeFtp(it, M88Wifi.FTP_PORT, ap.factory) }
                if (alt == null) throw e
                withContext(Dispatchers.IO) { fetchNewPhotos(alt, limit, ap.factory) }
            }
            if (downloaded.isEmpty() && auto) {
                step("사진이 아직 저장 중일 수 있어 잠시 뒤 다시 확인합니다…")
                delay(1_500L)
                val retry = runCatching {
                    withContext(Dispatchers.IO) { fetchNewPhotos(ip, limit, ap.factory) }
                }.getOrDefault(emptyList())
                if (retry.isNotEmpty()) downloaded = retry
            }
            success = true
            downloadedCount = downloaded.size
            if (downloaded.isEmpty()) {
                appendLog("시스템", "안경에 새로 가져올 사진이 없습니다.")
                state = state.copy(photoImportStatus = "새 사진 없음")
                if (fallbackLatest) describeLatestPhotoFallback()
            } else {
                step("사진 ${downloaded.size}장을 갤러리에 저장했습니다.")
                appendLog(
                    "시스템",
                    "📥 안경 사진 ${downloaded.size}장을 갤러리(DCIM/M88글래스)에 저장했습니다."
                )
                state = state.copy(photoImportStatus = "사진 ${downloaded.size}장 저장 완료")
                lastAutoPhotoAt = System.currentTimeMillis()
                describeImportedPhoto(downloaded)
            }
            return true
        } catch (e: Exception) {
            appendLog("오류", "안경 Wi-Fi(AP) 가져오기 실패: ${e.message}")
            // AP 접속은 됐는데 FTP·저장이 실패한 경우에는 폴백을 돌리지 않는다.
            return reachedGlasses
        } finally {
            acceptApWifiIp = false
            runCatching {
                val doneFrames = ArrayList<Pair<ByteArray, String>>()
                if (success && downloadedCount > 0) {
                    doneFrames.add(M88Wifi.buildDownloadDone() to "다운로드 완료 알림")
                }
                if (wifiTurnedOn) {
                    doneFrames.add(M88Wifi.buildWifiSwitch(false) to "안경 Wi-Fi(AP) 끄기")
                }
                if (doneFrames.isNotEmpty()) {
                    bleClient.sendM88Commands(doneFrames, withResponse = false, gapMs = 120L)
                }
            }
            runCatching { glassesAp.release() }
            wifiIpWaiter = null
            state = state.copy(photoImporting = false)
        }
    }

    /**
     * 방금 가져온 사진 중 **가장 최근 1장**을 바로 설명한다 (핫스팟·안경 AP 두 경로 공용).
     *
     * v2.3.6 실기기 버그: `downloaded.lastOrNull()` 을 골랐는데, 안경 RTC 가 2098년으로
     * 찍힌 예전 사진을 목록 맨 앞에 올리기 때문에 마지막 항목이 **예전 사진**이었다
     * ("방금 찍은 게 아냐"). 이제 [fetchNewPhotos] 가 최신 먼저로 돌려주고 여기서는 `first` 를 쓴다.
     */
    private fun describeImportedPhoto(downloaded: List<ImportedPhoto>) {
        val newest = downloaded.firstOrNull() ?: return
        val how = when (newest.source) {
            PhotoOrder.Source.MODIFY -> "안경 수정시각"
            PhotoOrder.Source.NAME -> "파일명(안경 시계가 맞지 않음)"
            PhotoOrder.Source.NONE -> "목록 순서(안경 시계가 맞지 않음)"
        }
        appendLog(
            "시스템",
            "📷 설명할 사진: ${newest.name} — ${downloaded.size}장 중 최신, ${how} 기준"
        )
        // 갤러리 감시가 같은 사진을 또 설명하게 잠시 잠근다.
        lastAutoPhotoAt = System.currentTimeMillis()
        if (state.session == SessionState.LIVE) {
            if (state.engine == EngineMode.REST) {
                askRestWithPhoto(newest.uri, AUTO_PHOTO_PROMPT)
            } else {
                sendPhoto(newest.uri, GLASSES_PHOTO_PROMPT)
            }
        } else if (state.apiKey.trim().isNotEmpty()) {
            // 대화를 켜지 않아도 바로 설명한다 (TTS 로 읽어 준다).
            lastPendingPhotoUri = null
            appendLog("시스템", "📷 대기 중이지만 방금 찍은 사진을 바로 설명합니다.")
            analyzePhotoInStandby(newest.uri)
        } else {
            lastPendingPhotoUri = newest.uri
            lastPendingPhotoAt = System.currentTimeMillis()
            appendLog(
                "안내",
                "설명을 들으려면 설정에서 Gemini API 키를 넣어 주세요. '대화 시작' 을 누르면 이 사진을 설명합니다."
            )
            speakInStandby("설정에서 Gemini API 키를 먼저 넣어 주세요.")
        }
    }

    /**
     * 안경에 **새 사진이 없을 때**의 대신 설명.
     * 일부러 버튼을 눌렀는데 아무 소리도 없으면 고장으로 보이므로, 방금 갤러리에 들어온 사진을 설명한다.
     */
    private fun describeLatestPhotoFallback() {
        if (state.apiKey.trim().isEmpty()) return
        val recent = MediaStoreUtils.latestPhotoWithin(getApplication(), 600)
        if (recent == null) {
            appendLog("안내", "안경에도, 갤러리에도 방금 찍은 사진이 없습니다.")
            return
        }
        appendLog("시스템", "🖼 안경에 새 사진이 없어 최근 사진(${recent.displayName})으로 설명합니다.")
        analyzePhotoInStandby(recent.uri)
    }

    private fun step(text: String) {
        state = state.copy(photoImportStatus = text)
    }

    /** 안경이 `54 04` 로 보내는 IP 를 기다린다. */
    private suspend fun awaitWifiIp(timeoutMs: Long): String? {
        val deferred = CompletableDeferred<String?>()
        wifiIpWaiter = deferred
        val ip = withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (wifiIpWaiter === deferred) wifiIpWaiter = null
        return ip
    }

    /** 안경 Wi-Fi 상태 알림 처리 (`54 04 <state> <ip>`) */
    private fun onWifiReported(wifiState: Int, ip: String?) {
        // 실물 로그(08:22:18): `54 04 01 c0a83001` — 상태 1 은 안경이 "핫스팟에 접속 중"이라는
        // 알림이고 뒤 4바이트는 게이트웨이(휴대폰 핫스팟 주소 192.168.48.1)다.
        // 이때 대기를 끝내면 안경이 DHCP·FTP 를 올리기도 전에 포기하게 된다
        // (08:22:27 에 안경 Wi-Fi 를 꺼 버린 원인). 쓸 수 있는 안경 IP 는 `54 04 02 <안경 IP>` 로 온다.
        wifiStateReported = true
        wifiReportCount += 1
        // 어느 상태든 알려 준 서브넷은 기억해 둔다 — `54 04 02` 가 안 와도 이 대역을 훑어 찾는다.
        if (ip != null) {
            val prefix = ip.substringBeforeLast('.', "")
            if (prefix.count { it == '.' } == 2) lastReportedSubnetPrefix = prefix
        }
        val usable = ip != null && !GlassesFtp.isOwnAddress(ip) && wifiState == M88Wifi.STATE_CONNECTED
        if (state.photoImporting || ip != null) {
            appendLog(
                "안경",
                when {
                    ip == null -> "안경 Wi-Fi 상태 $wifiState"
                    usable -> "안경 Wi-Fi 접속됨 · 안경 IP $ip"
                    wifiState == M88Wifi.STATE_AP_READY ->
                        "안경 Wi-Fi AP 준비됨(상태 1, $ip) — 휴대폰이 안경 AP 에 접속합니다"
                    wifiState < M88Wifi.STATE_CONNECTED ->
                        "안경 Wi-Fi 접속 중(상태 $wifiState, $ip) — 안경 IP 보고를 계속 기다립니다"
                    else -> "안경 Wi-Fi 상태 $wifiState · 보고된 $ip 는 휴대폰 주소라 안경 주소를 직접 찾습니다"
                }
            )
        }
        // 안경 AP 모드에서는 상태 1 이 "AP 주소"이므로 상태와 상관없이 받아들인다.
        // 핫스팟 모드에서는 쓸 수 있는 안경 IP(상태 2 + 휴대폰 주소 아님)일 때만 대기를 끝낸다.
        if (usable) {
            wifiIpWaiter?.complete(ip)
        } else if (acceptApWifiIp && ip != null) {
            wifiIpWaiter?.complete(ip)
        }
    }

    /**
     * 핫스팟 안에서 안경 FTP 호스트를 찾는다. 실패하면 [intervalMs] 쉬고 최대 [attempts]번 다시 찾는다.
     * 안경이 `54 04 01` 로 알려 준 힌트 서브넷(예: 192.168.48)을 가장 먼저 훑는다.
     */
    private suspend fun findGlassesHostRetrying(
        attempts: Int = 4,
        intervalMs: Long = 2_000L,
        extraPrefixes: List<String> = emptyList()
    ): String? = withContext(Dispatchers.IO) {
        var host: String? = null
        for (attempt in 1..attempts) {
            if (attempt > 1) delay(intervalMs)
            host = GlassesFtp.findGlassesHost(
                hintPrefix = lastReportedSubnetPrefix,
                extraPrefixes = extraPrefixes,
                onNote = { note -> appendLog("안경", "$note (${attempt}/$attempts)") }
            )
            if (host != null) {
                Log.d("GlassesPhoto", "안경 FTP 발견 (탐색 $attempt/$attempts)")
                return@withContext host
            }
            Log.d(
                "GlassesPhoto",
                "안경 FTP 탐색 $attempt/$attempts 실패 (힌트 ${lastReportedSubnetPrefix ?: "없음"})"
            )
        }
        null
    }

    /**
     * 저장한 2.4GHz 핫스팟을 쓸 때, 휴대폰이 지금 어느 대역(인터페이스)에 있는지 대화 기록에 남긴다.
     * 핫스팟이 꺼져 있으면 안경이 붙을 수 없으므로 화면에서 바로 알 수 있게 경고까지 남긴다.
     */
    private suspend fun logLocalNetworkDiagnostics() {
        val items = withContext(Dispatchers.IO) { GlassesFtp.localPrefixesDetailed() }
        val text = withContext(Dispatchers.IO) { GlassesFtp.describeLocalPrefixes() }
        if (items.isEmpty()) {
            appendLog(
                "안내",
                "📶 휴대폰에서 로컬 주소를 찾지 못했습니다 — 폰 설정 > 모바일 핫스팟이 켜져 있는지 확인해 주세요."
            )
            return
        }
        appendLog("안경", "📶 휴대폰 로컬 대역: $text")
        if (items.none { it.isHotspot }) {
            appendLog(
                "안내",
                "📶 핫스팟 인터페이스가 보이지 않습니다. 모바일 핫스팟이 꺼져 있으면 안경이 붙을 수 없습니다. " +
                    "폰 설정 > 모바일 핫스팟에서 대역을 2.4GHz 로 켜 두세요."
            )
        }
    }

    /**
     * 안경에서 가져온 사진 한 장. [fetchNewPhotos] 가 **최신 먼저** 돌려준다.
     */
    private data class ImportedPhoto(
        val uri: Uri,
        val name: String,
        val size: Long,
        /** 이 사진을 최신으로 판단한 시각(ms) */
        val takenMs: Long,
        val source: PhotoOrder.Source
    )

    /** FTP 로 안경의 새 사진만 받아 갤러리에 저장하고, 저장된 사진을 **최신 먼저** 돌려준다. */
    private fun fetchNewPhotos(
        ip: String,
        limit: Int = 3,
        factory: javax.net.SocketFactory? = null
    ): List<ImportedPhoto> {
        val imported = prefs.getStringSet(KEY_IMPORTED_FILES, emptySet()).orEmpty().toMutableSet()
        val ftp = GlassesFtp.open(
            host = ip,
            port = M88Wifi.FTP_PORT,
            user = M88Wifi.FTP_USER,
            password = M88Wifi.FTP_PASSWORD,
            timeoutMs = 8_000,
            factory = factory
        )
        val saved = ArrayList<ImportedPhoto>()
        try {
            // 핫스팟이 막 열린 직후나 안경 FTP 서버가 늦게 뜨면 목록이 비어 있을 수 있다.
            // 500ms 간격으로 최대 5번 다시 조회한다.
            var targets: List<PhotoOrder.Ranked> = emptyList()
            var attempt = 0
            while (attempt < 5) {
                val files = listGlassesPhotos(ftp)
                    .filter { !it.isDir }
                    .filter { it.name.endsWith(".jpg", true) || it.name.endsWith(".jpeg", true) }
                // 안경 RTC 가 1970·2098 같은 엉뚱한 해를 보내므로 그대로 정렬하면 안 된다.
                // [PhotoOrder] 가 그럴듯한 시각만 믿고 최신 먼저로 줄을 세운다.
                targets = PhotoOrder.newestFirst(files)
                    .filterNot { imported.contains("${it.file.name}:${it.file.size}") }
                    // 안경에 사진이 40장 있어도 한 번에 다 받지 않는다 — 가장 최근 것부터 [limit]장만.
                    .take(limit)
                if (targets.isNotEmpty()) break
                attempt += 1
                if (attempt < 5) {
                    runCatching { Thread.sleep(500L) }
                }
            }
            if (targets.isEmpty()) {
                Log.d("GlassesPhoto", "안경에 새로 받을 사진이 없습니다 (FTP 목록 ${'$'}attempt 회 확인)")
                return emptyList()
            }
            // 목록 정렬 상태를 남겨 둔다 — 엉뚱한 사진을 설명하면 이 줄로 원인을 알 수 있다.
            Log.d(
                "GlassesPhoto",
                "받을 사진 ${'$'}{targets.size}장(최신 먼저): " +
                    targets.joinToString { "${it.file.name}(${it.label} ${it.timeMs})" }
            )

            for (ranked in targets) {
                val file = ranked.file
                if (ranked.source != PhotoOrder.Source.MODIFY) {
                    Log.w(
                        "GlassesPhoto",
                        "안경 시계가 맞지 않았습니다: ${file.name} modify=${file.modifiedMs} → ${ranked.label} 기준"
                    )
                }
                val bytes = ftp.downloadToBytes(file.name)
                val uri = GlassesGallery.saveJpeg(getApplication(), file.name, bytes)
                if (uri != null) {
                    saved.add(ImportedPhoto(uri, file.name, file.size, ranked.timeMs, ranked.source))
                    imported.add("${file.name}:${file.size}")
                } else {
                    Log.w("GlassesPhoto", "갤러리 저장 실패: ${file.name} (${bytes.size}바이트)")
                }
            }
            if (imported.size > 500) {
                prefs.edit()
                    .putStringSet(KEY_IMPORTED_FILES, imported.toList().takeLast(400).toSet())
                    .apply()
            } else {
                prefs.edit().putStringSet(KEY_IMPORTED_FILES, imported).apply()
            }
        } finally {
            runCatching { ftp.close() }
        }
        return saved
    }

    /**
     * 안경 FTP 에서 사진 후보 목록을 읽는다.
     *
     * 안경 펌웨어에 따라 사진이 루트가 아니라 `DCIM`·`PHOTO` 같은 하위 폴더에 있을 수 있다.
     * 루트에 사진이 있으면 **예전과 똑같이 루트만** 읽고, 없을 때만 [GlassesFtp.PHOTO_DIRS] 를 차례로 본다.
     * 하위 폴더에서 찾은 파일은 `DCIM/x.jpg` 처럼 폴더를 붙인 이름으로 돌려준다.
     */
    private fun listGlassesPhotos(ftp: GlassesFtp): List<GlassesFtp.RemoteFile> {
        fun isPhoto(file: GlassesFtp.RemoteFile): Boolean =
            !file.isDir && (file.name.endsWith(".jpg", true) || file.name.endsWith(".jpeg", true))
        val root = ftp.listFiles().filterNot { it.isDir }
        if (root.any { isPhoto(it) }) return root
        val nested = ArrayList<GlassesFtp.RemoteFile>()
        for (dir in GlassesFtp.PHOTO_DIRS) {
            val files = runCatching { ftp.listFilesIn(dir) }.getOrNull().orEmpty()
            files.filterNot { it.isDir }.forEach { nested.add(it.copy(name = "$dir/${it.name}")) }
            if (nested.any { isPhoto(it) }) break
        }
        Log.d("GlassesPhoto", "안경 목록: 루트 ${root.size}개, 하위 폴더 ${nested.size}개")
        return root + nested
    }

    /**
     * "안경 버튼으로 음악 재생 막기" 설정.
     *
     * 켜 두면 안경이 연결되어 있는 동안 우리 앱이 블루투스 재생 키를 가로채서
     * 삼성 뮤직·유튜브 뮤직이 저절로 재생되지 않는다 (v2.3.7).
     */
    fun setBlockMediaButtons(enabled: Boolean) {
        state = state.copy(blockMediaButtons = enabled)
        prefs.edit().putBoolean(KEY_BLOCK_MEDIA_BUTTONS, enabled).apply()
        MediaButtonGuard.setEnabled(enabled)
        if (enabled) {
            startMediaButtonGuardIfNeeded()
        }
        appendLog(
            "시스템",
            if (enabled) {
                "🔇 안경 버튼으로 음악이 재생되지 않게 막습니다. 버튼을 누르면 앱이 사진을 설명합니다."
            } else {
                "안경 버튼 음악 차단을 껐습니다. 이제 안경 버튼은 폰의 음악 앱을 재생합니다."
            }
        )
    }

    /** 안경이 연결되어 있으면 안경 버튼(미디어 버튼) 가로채기를 켜 둔다. */
    private fun startMediaButtonGuardIfNeeded() {
        if (!state.blockMediaButtons) return
        if (!MediaButtonGuard.enabled) return
        if (state.bleState != BleState.CONNECTED) return
        MediaButtonGuard.start(getApplication())
    }

    fun setAutoImportPhotos(enabled: Boolean) {
        state = state.copy(autoImportPhotos = enabled)
        prefs.edit().putBoolean(KEY_AUTO_IMPORT, enabled).apply()
        appendLog(
            "시스템",
            if (enabled) {
                "안경 버튼으로 사진을 찍으면 Wi-Fi 로 안경에서 직접 가져오도록 켰습니다."
            } else {
                "안경 사진 자동 가져오기를 껐습니다. '안경 사진 가져오기' 버튼으로만 가져옵니다."
            }
        )
    }

    /**
     * 사진 가져오기에 사용자가 켜 둔 2.4GHz 모바일 핫스팟을 쓸지 정한다.
     * 임시 핫스팟(LocalOnlyHotspot)이 5GHz 로 열려 안경(2.4GHz 전용)이 못 붙는 경우의 해결 경로다.
     */
    fun setUseCustomHotspot(enabled: Boolean) {
        state = state.copy(useCustomHotspot = enabled)
        prefs.edit().putBoolean(KEY_USE_CUSTOM_HOTSPOT, enabled).apply()
        val ssid = state.customHotspotSsid.trim()
        appendLog(
            "시스템",
            when {
                !enabled -> "사진 가져오기를 다시 임시 핫스팟(안드로이드 기본)으로 엽니다."
                ssid.isEmpty() ->
                    "'내 모바일 핫스팟(2.4GHz) 사용' 을 켰습니다. 핫스팟 이름(SSID)과 비밀번호를 넣고 " +
                        "저장해야 실제로 쓰입니다."
                else ->
                    "사진 가져오기에 내 모바일 핫스팟 '${ssid}'(2.4GHz) 을 사용합니다. " +
                        "폰 설정 > 모바일 핫스팟이 켜져 있어야 합니다."
            }
        )
    }

    fun setCustomHotspotSsid(value: String) {
        state = state.copy(customHotspotSsid = value)
        prefs.edit().putString(KEY_CUSTOM_HOTSPOT_SSID, value.trim()).apply()
    }

    fun setCustomHotspotPassword(value: String) {
        state = state.copy(customHotspotPassword = value)
        prefs.edit().putString(KEY_CUSTOM_HOTSPOT_PASSWORD, value).apply()
    }

    fun refreshWifiPermission() {
        val missing = hotspot.missingPermissions()
        state = state.copy(
            wifiPermissionText = if (missing.isEmpty()) "" else "핫스팟 권한 필요"
        )
    }

    fun onWifiPermissionDenied() {
        refreshWifiPermission()
        appendLog(
            "안내",
            "Wi-Fi 권한이 없어 안경 사진을 직접 가져올 수 없습니다. 설정 > 앱 > M88 제미나이 > " +
                "권한에서 '근처 기기'(안드로이드 13 이상)를 허용해 주세요."
        )
    }

    // ---------------------------------------------------------------- 상태

    private fun refreshRoute() {
        val info = routeManager.describe()
        val inSession = state.active
        state = state.copy(
            glassesConnected = info.isBluetooth,
            routeLabel = if (inSession && state.engine == EngineMode.LIVE) state.routeLabel else info.label
        )
    }

    /** 안경 오디오 경로가 끊겨 휴대폰으로 돌아갔을 때 조용히 다시 잡아 준다. */
    private fun keepAudioRouteAlive() {
        if (state.session != SessionState.LIVE) return
        if (state.engine != EngineMode.LIVE) return
        if (!state.useBluetooth) return
        // 폰 마이크 모드에서는 통화 경로를 잡지 않는다 (안경 촬영 버튼 유지).
        if (!state.glassesMic) return
        if (routeManager.bluetoothAudioDevice() == null) return
        if (routeManager.isBluetoothRouteActive()) return
        val now = System.currentTimeMillis()
        if (now - lastRouteFixAt < 8_000L) return
        lastRouteFixAt = now
        val info = routeManager.reapplyVoiceRoute()
        state = state.copy(routeLabel = info.label, glassesConnected = info.isBluetooth)
        appendLog(
            "시스템",
            if (info.isBluetooth) "안경 오디오 경로가 끊겨 다시 연결했습니다 (${info.label})."
            else "안경 오디오를 잡지 못했습니다. 휴대폰 마이크로 계속합니다."
        )
    }

    private fun pushStatus() {
        val text = when (state.session) {
            SessionState.LIVE -> if (state.engine == EngineMode.REST) {
                if (state.listening) "듣는 중 (텍스트 + TTS)" else "대기 중 · 버튼을 누르면 듣습니다"
            } else {
                if (state.micMuted) "대화 중 · 마이크 꺼짐" else "대화 중 · 말씀하세요"
            }

            SessionState.CONNECTING -> "연결하는 중…"
            SessionState.ERROR -> "오류 · 다시 시도해 주세요"
            SessionState.IDLE -> StandbyPolicy.idleNotification(
                backgroundMode = state.backgroundMode,
                bleConnected = state.bleState == BleState.CONNECTED
            )
        }
        SessionBridge.live = state.session == SessionState.LIVE
        if (text == lastStatusPushed) return
        lastStatusPushed = text
        SessionBridge.statusText = text
        AssistantService.updateStatus(getApplication(), text)
    }

    // ---------------------------------------------------------------- 에코 방지

    /**
     * AI 목소리가 안경 스피커로 나가는 동안 마이크 입력을 막는다.
     *
     *  - 재생(PcmPlayer) 이 실제로 소리를 내고 있거나 TTS 가 읽는 중이면 게이트를 닫고,
     *    마지막 소리 뒤 [ECHO_COOLDOWN_MS] 만큼 더 닫아 둔다 (블루투스 A2DP 지연 대비).
     *  - 닫혀 있는 동안 [PcmRecorder] 는 마이크 소리 대신 무음을 보내고 VAD 를 리셋한다.
     */
    private fun updateEchoGate() {
        val rec = recorder
        if (rec == null) {
            echoGateHeld = false
            if (state.micGated) state = state.copy(micGated = false)
            return
        }
        if (!state.echoGuard) {
            rec.releaseEchoGate()
            echoGateHeld = false
            if (state.micGated) state = state.copy(micGated = false)
            return
        }
        val aiTalking = player?.audible == true || tts.isSpeaking
        if (aiTalking) rec.holdEchoGate(ECHO_COOLDOWN_MS)
        val gated = rec.isGated
        echoGateHeld = gated
        if (gated != state.micGated) state = state.copy(micGated = gated)
    }

    // ---------------------------------------------------------------- 세션

    fun startSession() {
        if (state.active) return

        if (!hasRecordPermission()) {
            appendLog(
                "안내",
                "마이크 권한이 없어 대화를 시작할 수 없습니다. 아래 '실시간 대화 시작'을 누르고 마이크를 허용해 주세요."
            )
            return
        }

        val apiKey = state.apiKey.trim()
        if (apiKey.isEmpty()) {
            appendLog("오류", "Gemini API 키를 먼저 입력하세요. 발급: https://aistudio.google.com/apikey")
            return
        }

        // 호출어 인식기와 Live 마이크가 부딪히지 않게 먼저 끊는다.
        stopWakeListening()

        if (state.backgroundMode) {
            AssistantService.start(getApplication())
            state = state.copy(foregroundService = true)
        }

        if (state.engine == EngineMode.REST) {
            startRestSession()
            return
        }

        state = state.copy(session = SessionState.CONNECTING, micMuted = false)
        sessionGeneration += 1
        suppressPlayback = false
        appendLog("시스템", "Gemini Live에 연결하는 중…")

        // 안경 마이크를 끄면 통화모드(SCO)를 열지 않는다 — 안경 촬영 버튼이 잠기지 않게.
        val mediaOnly = state.useBluetooth && !state.glassesMic
        val route = if (mediaOnly) {
            routeManager.startPhoneMicMediaRoute()
        } else {
            routeManager.startVoiceRoute(state.useBluetooth)
        }
        state = state.copy(routeLabel = route.label, glassesConnected = route.isBluetooth)
        appendLog("시스템", "오디오 경로: ${route.label}")
        tts.streamType = if (route.isBluetooth && state.glassesMic) {
            android.media.AudioManager.STREAM_VOICE_CALL
        } else {
            android.media.AudioManager.STREAM_MUSIC
        }

        val newPlayer = PcmPlayer(useMediaUsage = mediaOnly)
        if (!newPlayer.start()) {
            appendLog("오류", "스피커를 열지 못했습니다.")
            shutdown(SessionState.ERROR)
            return
        }
        newPlayer.setVolume(state.volume)
        player = newPlayer

        val newClient = GeminiLiveClient(createGeminiListener())
        client = newClient
        newClient.connect(
            apiKey = apiKey,
            model = state.model.trim(),
            systemInstruction = buildSystemInstruction(),
            voiceName = state.voiceName,
            silenceDurationMs = if (setupStage <= 1) state.vadSilenceMs else 0,
            enableToolCalls = setupStage == 0,
            // 3단계까지는 thinking 끄기를 유지하고, 그것이 문제면 4단계에서 빼고 다시 연결한다.
            disableThinking = setupStage <= 2
        )
    }

    fun stopSession(forceServiceStop: Boolean = false) {
        if (state.session == SessionState.IDLE) {
            if (forceServiceStop) {
                AssistantService.stop(getApplication())
                state = state.copy(foregroundService = false)
                appendLog("시스템", "백그라운드 실행을 종료했습니다. 안경 버튼은 이제 앱을 열어야 동작합니다.")
            } else {
                // 대화를 켜지 않은 상태 — 안경이 붙어 있으면 버튼 대기용 서비스는 그대로 둔다.
                syncStandbyService()
            }
            return
        }
        appendLog("시스템", "대화를 종료합니다.")
        shutdown(SessionState.IDLE)
        if (forceServiceStop) {
            AssistantService.stop(getApplication())
            state = state.copy(foregroundService = false)
        }
    }

    private fun createGeminiListener(): GeminiLiveClient.Listener {
        // 세대 번호를 찍어 둬서, 다시 연결한 뒤 이전 소켓에서 늦게 오는 콜백은 무시한다.
        val generation = sessionGeneration
        return object : GeminiLiveClient.Listener {

            private fun current(): Boolean = generation == sessionGeneration

            override fun onSetupComplete() {
                if (!current()) return
                mainHandler.post { if (current()) startCapture() }
            }

            override fun onAudioChunk(pcm: ByteArray) {
                if (!current() || suppressPlayback) return
                player?.enqueue(pcm)
            }

            override fun onInterrupted() {
                if (!current()) return
                player?.flush()
                mainHandler.post {
                    if (current()) appendLog("시스템", "말소리가 감지되어 재생을 멈췄습니다.")
                }
            }

            override fun onInputTranscript(text: String) {
                if (!current()) return
                // 에코 방지 중(또는 끝난 직후)에 돌아온 말은 AI 목소리이므로 '나' 의 말로 남기지 않는다.
                if (echoGateHeld) return
                mainHandler.post {
                    if (!current()) return@post
                    if (echoGateHeld) return@post
                    appendPartialOnMain("나", text)
                    handleVoiceCommands(text)
                }
            }

            override fun onOutputTranscript(text: String) {
                if (!current()) return
                mainHandler.post { if (current()) appendPartialOnMain("제미나이", text) }
            }

            override fun onTurnComplete() {
                if (!current()) return
                mainHandler.post {
                    if (!current()) return@post
                    finishAllPartialsOnMain()
                    suppressPlayback = false
                    state = state.copy(thinking = false)
                }
            }

            override fun onToolCall(id: String, name: String, argsJson: String) {
                if (!current()) return
                mainHandler.post { if (current()) handleToolCall(id, name, argsJson) }
            }

            override fun onClosed(reason: String) {
                if (!current()) return
                mainHandler.post {
                    if (!current()) return@post
                    if (state.session != SessionState.IDLE) {
                        appendLog("시스템", reason)
                        maybeFallBackToRest(reason)
                    }
                }
            }

            override fun onError(message: String) {
                if (!current()) return
                mainHandler.post {
                    if (!current()) return@post
                    appendLog("오류", message)
                    if (state.session != SessionState.IDLE) maybeFallBackToRest(message)
                }
            }

            override fun onNotice(message: String) {
                if (!current()) return
                mainHandler.post { if (current()) appendLog("안내", message) }
            }
        }
    }

    private fun startCapture() {
        val liveClient = client ?: return
        val newRecorder = PcmRecorder(
            onChunk = { chunk -> liveClient.sendAudio(chunk) },
            onError = { message -> appendLog("오류", message) },
            silenceMs = state.vadSilenceMs.toLong(),
            onVoiceActivity = { speaking, level ->
                mainHandler.post { state = state.copy(vadSpeaking = speaking, vadLevel = level) }
            },
            onSpeechEnd = {
                mainHandler.post {
                    state = state.copy(vadSpeaking = false, vadLevel = 0f)
                    finishAllPartialsOnMain()
                }
            },
            // 폰 마이크 모드에서는 MIC 만 쓴다 — 안경이 '통화 중' 으로 잡히면 촬영 버튼이 잠긴다.
            useVoiceCommunicationSource = state.glassesMic
        )
        if (!newRecorder.start()) {
            appendLog("오류", "마이크를 열지 못했습니다.")
            shutdown(SessionState.ERROR)
            return
        }
        recorder = newRecorder
        state = state.copy(session = SessionState.LIVE, micMuted = false)
        // 화면이 꺼져 있어도 마이크를 쓸 수 있게, 포그라운드 서비스 타입에 마이크를 더한다.
        SessionBridge.live = true
        AssistantService.start(getApplication())
        appendLog("시스템", "대화를 시작합니다. 안경에 대고 말해 보세요.")
        if (!state.glassesMic && state.useBluetooth) {
            appendLog(
                "안경",
                "폰 마이크 + 안경 스피커(미디어) 모드입니다. 안경은 통화 중이 아니므로 대화 중에도 " +
                    "본체 촬영 버튼을 쓸 수 있습니다."
            )
        }
        if (state.autoPhoto) startPhotoWatcher()
        analyzePendingPhotoSoon()
    }

    private fun shutdown(finalState: SessionState) {
        sessionGeneration += 1
        val oldRecorder = recorder
        val oldPlayer = player
        val oldClient = client
        recorder = null
        player = null
        client = null

        stopPhotoWatcher()
        stopRestListening()
        tts.stop()
        echoGateHeld = false
        wakePausedForTts = false
        state = state.copy(
            session = finalState,
            listening = false,
            thinking = false,
            vadSpeaking = false,
            micMuted = false,
            micGated = false,
            usingTts = false,
            // 안경이 붙어 있고 백그라운드 실행이 켜져 있으면 대기용 서비스는 계속 돌린다 (v2.3.9)
            foregroundService = state.backgroundMode && state.bleState == BleState.CONNECTED
        )
        if (state.backgroundMode && state.bleState == BleState.CONNECTED) {
            // 대화만 끝내고 대기용 서비스는 유지한다 — 화면이 꺼져도 안경 버튼이 살아 있게.
            if (!AssistantService.isRunning()) AssistantService.start(getApplication())
        } else {
            AssistantService.stop(getApplication())
        }
        SessionBridge.live = false

        viewModelScope.launch(Dispatchers.Default) {
            runCatching { oldRecorder?.stop() }
            runCatching { oldPlayer?.stop() }
            runCatching { oldClient?.close() }
            runCatching { routeManager.stopVoiceRoute() }
        }

        // 대화를 끝내도 안경이 붙어 있으면 안경 버튼 사진은 계속 잡아 둔다.
        if (state.autoPhoto && state.bleState == BleState.CONNECTED) startPhotoWatcher()
        standbyRouteActive = false

        // 대화가 끝나면 호출어 대기를 다시 켠다.
        // (모드 변경 등으로 잠깐 끊었다가 다시 연결하는 중이면 1.5초 뒤 상태를 보고 건너뛴다)
        if (finalState == SessionState.IDLE) {
            mainHandler.postDelayed({
                if (state.session == SessionState.IDLE) startWakeListening()
            }, 1_500L)
        }
    }

    // ---------------------------------------------------------------- 텍스트 + TTS 폴백

    private fun startRestSession() {
        state = state.copy(session = SessionState.LIVE, engine = EngineMode.REST)
        SessionBridge.live = true
        AssistantService.start(getApplication())
        val mediaOnly = state.useBluetooth && !state.glassesMic
        val route = if (mediaOnly) {
            routeManager.startPhoneMicMediaRoute()
        } else {
            routeManager.startVoiceRoute(state.useBluetooth)
        }
        state = state.copy(routeLabel = route.label, glassesConnected = route.isBluetooth)
        tts.streamType = if (route.isBluetooth && state.glassesMic) {
            android.media.AudioManager.STREAM_VOICE_CALL
        } else {
            android.media.AudioManager.STREAM_MUSIC
        }
        appendLog(
            "시스템",
            "텍스트 + TTS 방식으로 시작합니다. 말하면 글로 바꿔 제미나이에게 보내고, 답은 음성으로 읽어 줍니다."
        )
        if (!(speechInput?.isAvailable() ?: SpeechInput(getApplication()).isAvailable())) {
            appendLog(
                "안내",
                "이 기기에는 음성 인식 기능이 없습니다. 아래 입력창에 글로 물어봐 주세요."
            )
        }
        if (state.autoPhoto) startPhotoWatcher()
        analyzePendingPhotoSoon()
        resumeRestListening()
    }

    /**
     * 대화가 꺼져 있는 동안 안경으로 찍힌 사진이 있으면, 대화를 시작하자마자 보낸다.
     * (안경 버튼으로 찍은 사진을 "대화 시작"만 하면 바로 설명해 주도록)
     */
    private fun analyzePendingPhotoSoon() {
        val uri = lastPendingPhotoUri ?: return
        if (System.currentTimeMillis() - lastPendingPhotoAt > 5 * 60_000L) {
            lastPendingPhotoUri = null
            return
        }
        lastPendingPhotoUri = null
        mainHandler.postDelayed({
            if (state.session == SessionState.LIVE) {
                appendLog("시스템", "대화를 시작하기 전에 안경으로 찍은 사진을 설명합니다.")
                sendPhoto(uri, AUTO_PHOTO_PROMPT)
            }
        }, 2_500L)
    }

    private fun resumeRestListening() {
        if (state.session != SessionState.LIVE || state.engine != EngineMode.REST) return
        val input = speechInput ?: SpeechInput(getApplication()).also { speechInput = it }
        if (!input.isAvailable()) {
            state = state.copy(listening = false)
            return
        }
        input.start(object : SpeechInput.Listener {
            override fun onReady() {
                state = state.copy(listening = true)
            }

            override fun onPartial(text: String) {
                state = state.copy(listening = true, vadLevel = 0.4f)
            }

            override fun onFinal(text: String) {
                state = state.copy(listening = false, vadLevel = 0f)
                askRest(text)
            }

            override fun onLevel(ratio: Float) {
                state = state.copy(vadLevel = ratio)
            }

            override fun onError(message: String) {
                appendLog("안내", message)
                state = state.copy(listening = false)
            }
        }, continuousMode = true)
        state = state.copy(listening = true)
    }

    private fun stopRestListening() {
        speechInput?.stop()
        state = state.copy(listening = false)
    }

    private fun askRest(text: String) {
        val prompt = text.trim()
        if (prompt.isEmpty()) return
        val apiKey = state.apiKey.trim()
        if (apiKey.isEmpty()) {
            appendLog("오류", "Gemini API 키를 먼저 입력하세요.")
            return
        }
        appendLog("나", prompt)
        state = state.copy(thinking = true, listening = false)
        speechInput?.stop()

        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                GeminiRestClient.generate(
                    apiKey = apiKey,
                    model = state.restModel,
                    systemInstruction = buildSystemInstruction(),
                    prompt = prompt,
                    maxOutputTokens = state.answerLength.maxTokens
                )
            }
            state = state.copy(thinking = false)
            result.onSuccess { reply ->
                appendLog("제미나이", reply.text, replayable = true)
                speakWithTts(reply.text)
            }.onFailure { error ->
                appendLog("오류", error.message ?: "텍스트 답변을 받지 못했습니다.")
                if (state.session == SessionState.LIVE) resumeRestListening()
            }
        }
    }

    private fun askRestWithPhoto(uri: Uri, prompt: String) {
        val apiKey = state.apiKey.trim()
        if (apiKey.isEmpty()) {
            appendLog("오류", "Gemini API 키를 먼저 입력하세요.")
            return
        }
        appendLog("시스템", "사진을 준비하는 중…")
        viewModelScope.launch {
            val jpeg = withContext(Dispatchers.IO) {
                ImageUtils.toJpeg(getApplication(), uri)
            }
            if (jpeg == null) {
                appendLog("오류", "사진을 읽지 못했습니다. 사진 접근 권한을 확인하세요.")
                return@launch
            }
            state = state.copy(thinking = true)
            val result = withContext(Dispatchers.IO) {
                GeminiRestClient.generate(
                    apiKey = apiKey,
                    model = state.restModel,
                    systemInstruction = buildSystemInstruction(),
                    prompt = prompt,
                    jpeg = jpeg,
                    maxOutputTokens = state.answerLength.maxTokens
                )
            }
            state = state.copy(thinking = false)
            result.onSuccess { reply ->
                appendLog("제미나이", reply.text, replayable = true)
                speakWithTts(reply.text)
            }.onFailure { error ->
                appendLog("오류", error.message ?: "사진 답변을 받지 못했습니다.")
            }
        }
    }

    private fun speakWithTts(text: String) {
        applyVoiceSettings()
        tts.speak(text)
    }

    /**
     * 대화를 시작하지 않은 대기 상태에서 사진을 바로 설명한다.
     * 현재 선택된 모드의 시스템 프롬프트를 그대로 쓰고, 답은 TTS 로 안경(또는 폰) 스피커로 읽는다.
     */
    private fun analyzePhotoInStandby(uri: Uri) {
        val apiKey = state.apiKey.trim()
        if (apiKey.isEmpty()) {
            // 화면을 보지 않는 상태(주머니·안경)라면 소리로 알려 줘야 한다.
            appendLog("안내", "사진을 설명하려면 설정에서 Gemini API 키를 넣어 주세요.")
            speakInStandby("사진을 설명하려면 설정에서 API 키를 먼저 넣어 주세요.")
            return
        }
        appendLog(
            "시스템",
            "사진을 바로 설명합니다 (${state.mode.label} 모드) — 답은 안경(또는 폰) 스피커로 읽어 드립니다."
        )
        state = state.copy(thinking = true)
        viewModelScope.launch {
            val jpeg = withContext(Dispatchers.IO) { ImageUtils.toJpeg(getApplication(), uri) }
            if (jpeg == null) {
                state = state.copy(thinking = false)
                appendLog("오류", "사진을 읽지 못했습니다. 사진 접근 권한을 확인하세요.")
                return@launch
            }
            val result = withContext(Dispatchers.IO) {
                GeminiRestClient.generate(
                    apiKey = apiKey,
                    model = state.restModel,
                    systemInstruction = buildSystemInstruction(),
                    prompt = AUTO_PHOTO_PROMPT,
                    jpeg = jpeg,
                    maxOutputTokens = state.answerLength.maxTokens
                )
            }
            state = state.copy(thinking = false)
            result.onSuccess { reply ->
                appendLog("제미나이", reply.text, replayable = true)
                speakInStandby(reply.text)
            }.onFailure { error ->
                appendLog("오류", error.message ?: "사진 설명을 받지 못했습니다.")
            }
        }
    }

    /**
     * 대기 상태의 음성 출력.
     *
     * 통화모드(SCO)를 **열지 않고** 미디어(A2DP) 스트림으로만 읽는다. 그래야 M88Pro 안경이
     * "통화 중" 으로 잡혀 본체 촬영 버튼이 잠기는 일이 없고, A2DP 로 붙어 있는 안경 스피커로
     * 그대로 들린다.
     */
    private fun speakInStandby(text: String) {
        standbyRouteActive = false
        tts.streamType = android.media.AudioManager.STREAM_MUSIC
        applyVoiceSettings()
        // 안경(A2DP) 오디오가 아직 안 붙어 있으면 이번 소리라도 안경으로 나가게 잠깐 기다린다.
        if (state.useBluetooth && routeManager.bluetoothAudioDevice() == null) {
            ensureGlassesMediaRoute()
            viewModelScope.launch {
                val deadline = SystemClock.elapsedRealtime() + 2_500L
                while (SystemClock.elapsedRealtime() < deadline &&
                    routeManager.bluetoothAudioDevice() == null
                ) {
                    delay(250L)
                }
                refreshRoute()
                // 기다리는 사이에 대화가 시작되었으면 거기서 읽는다.
                if (state.session == SessionState.IDLE || state.session == SessionState.ERROR) {
                    applyVoiceSettings()
                    tts.speak(text)
                }
            }
            return
        }
        ensureGlassesMediaRoute()
        tts.speak(text)
    }

    /** 대기 중 설명이 안경(A2DP) 스피커로 나가도록 준비한다. SCO·통화모드는 절대 열지 않는다. */
    private fun ensureGlassesMediaRoute() {
        if (!state.useBluetooth) return
        if (routeManager.bluetoothAudioDevice() != null) {
            refreshRoute()
            return
        }
        // 아직 안경 오디오가 없으면 연결을 한 번 시도한다. (이번 소리는 폰 스피커, 연결되면 다음부터 안경)
        tryConnectGlassesAudio(auto = true)
    }

    /** 대기 상태 음성 출력이 끝나면 오디오 경로를 원래대로 되돌린다. */
    private fun endStandbyRoute() {
        if (!standbyRouteActive) return
        standbyRouteActive = false
        tts.streamType = android.media.AudioManager.STREAM_MUSIC
        runCatching { routeManager.stopVoiceRoute() }
        refreshRoute()
    }

    private fun applyVoiceSettings() {
        tts.applySettings(
            volume = state.volume,
            rate = state.speechRate,
            pitch = state.pitch,
            voice = state.ttsVoice
        )
    }

    /** Live 연결이 계속 실패하면 설정을 줄여 다시 시도하고, 그래도 안 되면 텍스트+TTS 모드로 전환한다. */
    private fun maybeFallBackToRest(message: String) {
        if (state.engine != EngineMode.LIVE) {
            shutdown(SessionState.ERROR)
            return
        }
        // 이미 대화가 돌고 있었는데 끊긴 경우에는 모드를 바꾸지 않고 다시 시작하게 둔다.
        if (state.session == SessionState.LIVE) {
            appendLog("안내", "실시간 대화가 끊겼습니다. '실시간 대화 시작'을 다시 눌러 주세요.")
            shutdown(SessionState.IDLE)
            return
        }
        val fatalConfigError = listOf("API key", "API 키", "권한", "400", "403", "404")
            .any { message.contains(it, ignoreCase = true) }
        if (fatalConfigError) {
            shutdown(SessionState.ERROR)
            return
        }

        // 모델이 함수 호출·VAD·thinking 설정을 거부한 경우: 하나씩 빼고 다시 연결해 본다.
        if (setupStage < 3) {
            setupStage += 1
            appendLog(
                "안내",
                when (setupStage) {
                    1 -> "이 모델이 사진 자동 요청(함수 호출)을 받지 않아 그 기능만 빼고 다시 연결합니다."
                    2 -> "모델 호환을 위해 말끝 감지 설정도 기본값으로 두고 다시 연결합니다."
                    else -> "모델이 '생각 끄기(thinkingBudget=0)' 설정을 거부해 그것도 빼고 다시 연결합니다."
                }
            )
            shutdown(SessionState.IDLE)
            viewModelScope.launch {
                delay(700)
                startSession()
            }
            return
        }

        if (autoFellBack) {
            shutdown(SessionState.ERROR)
            return
        }
        autoFellBack = true
        setupStage = 0
        appendLog(
            "안내",
            "실시간 음성 연결이 되지 않아 '텍스트 + TTS' 방식으로 자동 전환합니다. " +
                "계속 문제가 있으면 설정에서 API 키와 모델을 확인해 주세요."
        )
        shutdown(SessionState.IDLE)
        state = state.copy(engine = EngineMode.REST)
        prefs.edit().putString(KEY_ENGINE, EngineMode.REST.name).apply()
        viewModelScope.launch {
            delay(800)
            startSession()
        }
    }

    // ---------------------------------------------------------------- AI 가 스스로 찍는 사진

    private fun handleToolCall(id: String, name: String, argsJson: String) {
        val reason = runCatching { JSONObject(argsJson).optString("reason") }.getOrNull().orEmpty()
        appendLog(
            "시스템",
            "제미나이가 스스로 판단해 사진을 요청했습니다" + if (reason.isBlank()) "." else " ($reason)"
        )

        when (name) {
            "take_photo" -> {
                if (state.bleState == BleState.CONNECTED && state.bleProtocolSupported) {
                    pendingToolCall = ToolCall(id, name)
                    appendLog("시스템", "안경 카메라로 한 장 찍습니다…")
                    bleClient.captureAiPhoto()
                    // 응답이 오지 않으면 20초 뒤 실패로 정리한다.
                    val waiting = pendingToolCall
                    mainHandler.postDelayed({
                        if (pendingToolCall === waiting && waiting != null) {
                            pendingToolCall = null
                            respondToolCall(
                                waiting,
                                JSONObject()
                                    .put("status", "timeout")
                                    .put("message", "안경 촬영 응답이 없었습니다. 갤러리 최신 사진을 대신 보냅니다.")
                            )
                            analyzeLatestPhoto(silent = true)
                        }
                    }, 20_000L)
                } else {
                    val photo = MediaStoreUtils.latestPhotoWithin(getApplication(), 300)
                    if (photo != null) {
                        val call = ToolCall(id, name)
                        sendLatestToLive(photo.uri, SELF_CAPTURE_PROMPT) {
                            respondToolCall(
                                call,
                                JSONObject()
                                    .put("status", "ok")
                                    .put("message", "가장 최근 갤러리 사진을 함께 보냈습니다. 사진을 보고 답하세요.")
                            )
                        }
                    } else {
                        respondToolCall(
                            ToolCall(id, name),
                            JSONObject()
                                .put("status", "unavailable")
                                .put(
                                    "message",
                                    "이 안경은 앱에서 촬영을 시작할 수 없고 갤러리에도 최근 사진이 없습니다. " +
                                        "거절하지 말고, '안경의 촬영 버튼을 한 번 눌러 주시면 바로 보고 설명해 드릴게요'라고 " +
                                        "한국어로 짧고 친절하게 안내하세요. 버튼을 누르면 사진이 곧 도착합니다."
                                )
                        )
                        appendLog("안내", "안경의 촬영 버튼을 한 번 눌러 주세요. 사진이 들어오면 바로 설명해 드립니다.")
                        // 버튼을 누를 때까지 기다려 사진이 들어오면 바로 설명한다.
                        bleClient.watchForButton(60)
                        if (state.autoPhoto) {
                            if (photoWatcher == null) startPhotoWatcher()
                            photoWatcher?.expectPhotoSoon(30_000L)
                        }
                    }
                }
            }

            "read_latest_photo" -> {
                val photo = MediaStoreUtils.latestPhoto(getApplication())
                if (photo != null) {
                    val call = ToolCall(id, name)
                    sendLatestToLive(photo.uri, MANUAL_PHOTO_PROMPT) {
                        respondToolCall(
                            call,
                            JSONObject().put("status", "ok").put("message", "최근 사진을 보냈습니다.")
                        )
                    }
                } else {
                    respondToolCall(
                        ToolCall(id, name),
                        JSONObject().put("status", "unavailable").put("message", "갤러리에 사진이 없습니다.")
                    )
                }
            }

            else -> respondToolCall(
                ToolCall(id, name),
                JSONObject().put("status", "unknown").put("message", "지원하지 않는 요청입니다.")
            )
        }
    }

    private fun respondToolCall(call: ToolCall, response: JSONObject) {
        client?.sendToolResponse(call.id, call.name, response)
    }

    private fun sendLatestToLive(uri: Uri, prompt: String, onSent: (() -> Unit)? = null) {
        val liveClient = client
        if (liveClient == null || state.session != SessionState.LIVE) {
            appendLog("안내", "대화가 꺼져 있어 사진을 보내지 못했습니다.")
            return
        }
        viewModelScope.launch {
            val jpeg = withContext(Dispatchers.IO) { ImageUtils.toJpeg(getApplication(), uri) }
            if (jpeg == null) {
                appendLog("오류", "사진을 읽지 못했습니다.")
                onSent?.invoke()
                return@launch
            }
            liveClient.sendImage(jpeg, prompt)
            appendLog("시스템", "사진을 제미나이에게 보냈습니다 (${jpeg.size / 1024}KB).")
            onSent?.invoke()
        }
    }

    private fun handleGlassesPhoto(jpeg: ByteArray) {
        val liveClient = client
        if (liveClient == null || state.session != SessionState.LIVE) {
            // 대화가 꺼져 있어도 받은 사진은 버리지 않고 바로 설명한다.
            appendLog("안경", "안경으로 찍은 사진(${jpeg.size / 1024}KB)을 받았습니다.")
            explainJpegInStandby(jpeg)
            return
        }
        val pending = pendingToolCall
        if (pending != null) {
            pendingToolCall = null
            liveClient.sendImage(jpeg, SELF_CAPTURE_PROMPT)
            respondToolCall(
                pending,
                JSONObject().put("status", "ok").put("message", "사진을 찍어 함께 보냈습니다. 사진을 보고 답하세요.")
            )
            appendLog("시스템", "안경 사진을 받아 제미나이에게 보냈습니다 (${jpeg.size / 1024}KB).")
            return
        }
        liveClient.sendImage(jpeg, GLASSES_PHOTO_PROMPT)
        appendLog("시스템", "안경 사진을 받아 제미나이에게 보냈습니다 (${jpeg.size / 1024}KB).")
    }

    // ---------------------------------------------------------------- 원터치 촬영·사진

    /**
     * 원터치 촬영: 안경이 직접 촬영을 지원하면 안경으로, 아니면 갤러리 최신 사진으로,
     * 둘 다 없으면 UI 가 카메라를 열도록 [CaptureOutcome.NEEDS_CAMERA] 를 돌려준다.
     */
    fun captureOneTouch(fromGlassesButton: Boolean = false): CaptureOutcome {
        if (state.session != SessionState.LIVE) {
            // 두 번 누름 + M88Pro: 대화를 켜지 않고도 안경의 최신 사진을 바로 설명한다.
            if (fromGlassesButton && canImportFromGlasses()) {
                appendLog("시스템", "🕶️ 안경 버튼 두 번: 안경의 최신 사진을 바로 설명합니다.")
                importAndDescribeNewestGlassesPhoto()
                return CaptureOutcome.LATEST_GALLERY
            }
            appendLog(
                "안내",
                if (fromGlassesButton) "안경 버튼: 대화를 먼저 시작합니다. 다시 누르면 사진을 찍습니다."
                else "대화를 먼저 시작해야 사진을 물어볼 수 있습니다."
            )
            if (fromGlassesButton) startSession()
            return CaptureOutcome.NOT_READY
        }
        if (state.bleState == BleState.CONNECTED && state.bleProtocolSupported) {
            appendLog("시스템", "📸 안경 카메라로 한 장 찍습니다…")
            bleClient.captureAiPhoto()
            return CaptureOutcome.GLASSES
        }
        if (state.bleState == BleState.CONNECTED && state.bleProfileText.startsWith("M88Pro")) {
            // M88Pro 는 앱이 셔터를 누를 수 없다. 안경 버튼으로 찍고, 방금 들어온 사진을 보낸다.
            appendLog(
                "안내",
                "M88Pro는 안경의 촬영 버튼을 직접 눌러야 합니다. 방금 찍힌 사진을 찾아 보냅니다."
            )
            val recent = MediaStoreUtils.latestPhotoWithin(getApplication(), 120)
            if (recent != null) {
                appendLog("시스템", "📸 최근 안경 사진을 보냅니다 (${recent.displayName}).")
                sendPhoto(recent.uri, SELF_CAPTURE_PROMPT)
                return CaptureOutcome.LATEST_GALLERY
            }
            bleClient.watchForButton(60)
            appendLog("시스템", "안경 버튼을 누르면 촬영 신호를 받아 사진을 찾아 드립니다.")
            return CaptureOutcome.NOT_READY
        }
        val photo = MediaStoreUtils.latestPhotoWithin(getApplication(), 180)
        if (photo != null) {
            appendLog("시스템", "📸 방금 찍힌 사진을 찾아 보냅니다 (${photo.displayName}).")
            sendPhoto(photo.uri, SELF_CAPTURE_PROMPT)
            return CaptureOutcome.LATEST_GALLERY
        }
        if (!PhotoPermissions.hasFullAccess(getApplication())) {
            appendLog("안내", "사진 접근 권한이 없어 갤러리 사진을 찾지 못했습니다.")
        } else {
            appendLog("안내", "최근 사진이 없어 카메라를 엽니다.")
        }
        return CaptureOutcome.NEEDS_CAMERA
    }

    /** 갤러리 최신 사진을 그대로 분석한다. */
    fun analyzeLatestPhoto(silent: Boolean = false) {
        val photo = MediaStoreUtils.latestPhoto(getApplication())
        if (photo == null) {
            appendLog("안내", "갤러리에서 사진을 찾지 못했습니다. 사진 접근 권한을 확인해 주세요.")
            return
        }
        if (!silent) appendLog("시스템", "최신 사진(${photo.displayName})을 분석합니다.")
        if (state.session == SessionState.LIVE && state.engine == EngineMode.LIVE) {
            sendLatestToLive(photo.uri, SELF_CAPTURE_PROMPT)
        } else {
            askRestWithPhoto(photo.uri, MANUAL_PHOTO_PROMPT)
        }
    }

    /** 대기(대화 꺼짐) 상태에서 받은 사진 바이트를 바로 설명한다. */
    private fun explainJpegInStandby(jpeg: ByteArray) {
        val apiKey = state.apiKey.trim()
        if (apiKey.isEmpty()) {
            appendLog("안내", "설명을 들으려면 설정에서 Gemini API 키를 넣어 주세요.")
            return
        }
        state = state.copy(thinking = true)
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                GeminiRestClient.generate(
                    apiKey = apiKey,
                    model = state.restModel,
                    systemInstruction = buildSystemInstruction(),
                    prompt = AUTO_PHOTO_PROMPT,
                    jpeg = jpeg,
                    maxOutputTokens = state.answerLength.maxTokens
                )
            }
            state = state.copy(thinking = false)
            result.onSuccess { reply ->
                appendLog("제미나이", reply.text, replayable = true)
                speakInStandby(reply.text)
            }.onFailure { error ->
                appendLog("오류", error.message ?: "사진 설명을 받지 못했습니다.")
            }
        }
    }

    private fun startPhotoWatcher() {
        if (photoWatcher != null) return
        if (!state.autoPhoto) return
        if (!PhotoPermissions.hasFullAccess(getApplication())) {
            appendLog("안내", "사진 접근 권한이 없어 새 사진 자동 설명을 시작할 수 없습니다.")
            refreshPhotoPermission()
            return
        }
        val watcher = PhotoWatcher(getApplication()) { uri -> handleNewPhoto(uri) }
        if (watcher.start()) {
            photoWatcher = watcher
            appendLog("시스템", "새 사진을 기다리는 중입니다. 안경으로 사진을 찍어 보세요.")
        } else {
            appendLog("오류", "사진 감시를 시작하지 못했습니다.")
        }
    }

    private fun stopPhotoWatcher() {
        photoWatcher?.stop()
        photoWatcher = null
    }

    /**
     * 갤러리에 새 사진이 생겼을 때.
     *  - 대화 중(LIVE)이면 지금처럼 Live 세션으로 바로 보내 설명한다.
     *  - 대화를 시작하지 않은 대기 상태라도 API 키가 있으면 REST 로 바로 분석해 음성으로 읽어 준다.
     */
    private fun handleNewPhoto(uri: Uri) {
        if (!state.autoPhoto) return

        val now = System.currentTimeMillis()
        if (now - lastAutoPhotoAt < 4_000L) return
        lastAutoPhotoAt = now

        if (state.session != SessionState.LIVE) {
            appendLog("안경", "안경으로 찍은 사진이 갤러리에 저장되었습니다.")
            if (state.apiKey.trim().isNotEmpty()) {
                // 대화 버튼을 누르지 않아도 바로 설명해 준다 (대화 기록에도 남는다).
                analyzePhotoInStandby(uri)
            } else {
                // 키가 없으면 버리지 않고 기억해 두었다가 대화를 시작할 때 설명한다.
                lastPendingPhotoUri = uri
                lastPendingPhotoAt = now
                appendLog(
                    "안내",
                    "설명을 들으려면 설정에서 Gemini API 키를 넣어 주세요. '대화 시작'을 눌러도 이 사진을 설명합니다."
                )
            }
            return
        }

        appendLog("시스템", "새 사진을 찾았습니다. 제미나이에게 보내는 중…")

        if (state.engine == EngineMode.REST) {
            askRestWithPhoto(uri, AUTO_PHOTO_PROMPT)
            return
        }

        val liveClient = client ?: return
        viewModelScope.launch {
            val jpeg = withContext(Dispatchers.IO) {
                ImageUtils.toJpeg(getApplication(), uri)
            }
            if (jpeg == null) {
                appendLog("오류", "새 사진을 읽지 못했습니다. 사진 접근 권한을 확인하세요.")
                return@launch
            }
            liveClient.sendImage(jpeg, AUTO_PHOTO_PROMPT)
            appendLog("시스템", "사진 전송 완료 (${jpeg.size / 1024}KB). 곧 설명이 들려옵니다.")
        }
    }

    /** 갤러리에서 고른 사진 / 방금 찍은 사진을 대화에 보낸다. */
    fun sendPhoto(uri: Uri, prompt: String = MANUAL_PHOTO_PROMPT) {
        if (state.session != SessionState.LIVE) {
            appendLog("안내", "대화를 먼저 시작해야 사진을 보낼 수 있습니다.")
            return
        }
        if (state.engine == EngineMode.REST) {
            askRestWithPhoto(uri, prompt)
            return
        }
        val liveClient = client
        if (liveClient == null) {
            appendLog("안내", "대화를 먼저 시작해야 사진을 보낼 수 있습니다.")
            return
        }
        appendLog("시스템", "사진을 준비하는 중…")
        viewModelScope.launch {
            val jpeg = withContext(Dispatchers.IO) {
                ImageUtils.toJpeg(getApplication(), uri)
            }
            if (jpeg == null) {
                appendLog("오류", "사진을 읽지 못했습니다. 다른 사진으로 다시 시도해 주세요.")
                return@launch
            }
            liveClient.sendImage(jpeg, prompt)
            appendLog("시스템", "사진을 보냈습니다 (${jpeg.size / 1024}KB).")
        }
    }

    fun notifyCameraUnavailable() {
        appendLog("안내", "이 기기에서 카메라 앱을 열 수 없습니다. 갤러리 사진 버튼을 사용해 주세요.")
    }

    fun notifyCameraCanceled() {
        appendLog("시스템", "카메라 촬영을 취소했습니다.")
    }

    fun notifySessionRequired() {
        appendLog("안내", "대화를 먼저 시작해야 사진을 제미나이에게 보낼 수 있습니다.")
    }

    // ---------------------------------------------------------------- 글 입력

    /** 설정 화면의 입력창에서 글로 물어보기. Live 면 그대로, 아니면 REST 로 보낸다. */
    fun askText(text: String) {
        val prompt = text.trim()
        if (prompt.isEmpty()) return
        val liveClient = client
        if (state.session == SessionState.LIVE && state.engine == EngineMode.LIVE && liveClient != null) {
            appendLog("나", prompt)
            liveClient.sendText(prompt)
            state = state.copy(thinking = true)
            return
        }
        askRest(prompt)
    }

    // ---------------------------------------------------------------- 대화 기록

    fun clearLog() {
        state = state.copy(log = emptyList())
        conversationStore.clear()
    }

    /** AI 답변을 다시 들려준다 (대화 기록의 '다시 듣기'). */
    fun replayEntry(entry: LogEntry) {
        if (entry.text.isBlank()) return
        if (entry.tag != "제미나이") {
            appendLog("안내", "다시 듣기는 AI 답변에서만 쓸 수 있습니다.")
            return
        }
        appendLog("시스템", "🔊 '${entry.time}' 답변을 다시 들려줍니다.")
        speakWithTts(entry.text)
    }

    /** 가장 최근 AI 답변을 다시 듣는다. */
    fun replayLastAnswer() {
        val last = state.log.lastOrNull { it.tag == "제미나이" && it.text.isNotBlank() }
        if (last == null) {
            appendLog("안내", "아직 AI 답변이 없습니다.")
            return
        }
        replayEntry(last)
    }

    private fun restoreConversation() {
        val rows = conversationStore.loadLast(80)
        if (rows.isEmpty()) return
        val entries = rows.map { row ->
            LogEntry(nextLogId++, row.tag, row.text, row.time, replayable = row.tag == "제미나이")
        }
        state = state.copy(log = entries.takeLast(MAX_LOG))
    }

    private fun appendLog(tag: String, text: String, replayable: Boolean = false) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            appendLogOnMain(tag, text, replayable)
        } else {
            mainHandler.post { appendLogOnMain(tag, text, replayable) }
        }
    }

    private fun appendLogOnMain(tag: String, text: String, replayable: Boolean = false) {
        val time = nowText()
        val entry = LogEntry(nextLogId++, tag, text, time, replayable = replayable)
        state = state.copy(log = (state.log + entry).takeLast(MAX_LOG))
        if (tag == "나" || tag == "제미나이") {
            conversationStore.append(time, tag, text)
        }
    }

    private fun appendPartialOnMain(tag: String, delta: String) {
        val log = state.log
        val last = log.lastOrNull()
        if (last != null && last.partial && last.tag == tag) {
            state = state.copy(log = log.dropLast(1) + last.copy(text = last.text + delta))
        } else {
            val entry = LogEntry(nextLogId++, tag, delta, nowText(), partial = true)
            state = state.copy(log = (log + entry).takeLast(MAX_LOG))
        }
    }

    private fun finishAllPartialsOnMain() {
        val partials = state.log.filter { it.partial }
        if (partials.isEmpty()) return
        val finished = state.log.map {
            if (it.partial) it.copy(partial = false, replayable = it.tag == "제미나이") else it
        }
        state = state.copy(log = finished)
        // 완성된 문장만 기록에 남긴다.
        finished.filter { entry ->
            partials.any { it.id == entry.id } && (entry.tag == "나" || entry.tag == "제미나이")
        }.forEach { conversationStore.append(it.time, it.tag, it.text) }
    }

    /** 사용자가 한 말 조각에서 '멈춰'·'찍어' 같은 음성 명령을 찾아 처리한다. */
    private fun handleVoiceCommands(delta: String) {
        val text = delta.lowercase(Locale.KOREA)
        if (text.isBlank()) return

        if (STOP_PHRASES.any { text.contains(it) }) {
            if (!suppressPlayback) {
                suppressPlayback = true
                lastStopAtMs = System.currentTimeMillis()
                player?.flush()
                tts.stop()
                appendLog("시스템", "🔇 말소리에서 멈춤 요청을 듣고 재생을 멈췄습니다.")
            }
            return
        }

        if (suppressPlayback && System.currentTimeMillis() - lastStopAtMs > 1_200L) {
            suppressPlayback = false
        }

        if (!state.voiceTrigger) return
        if (CAPTURE_PHRASES.none { text.contains(it) }) return

        val now = System.currentTimeMillis()
        if (now - lastVoiceTriggerAt < 8_000L) return
        lastVoiceTriggerAt = now

        if (state.session != SessionState.LIVE) {
            appendLog("안내", "음성 촬영 트리거: 대화가 꺼져 있어 사진을 찍지 않았습니다.")
            return
        }
        if (state.bleState == BleState.CONNECTED && state.bleProtocolSupported) {
            appendLog("시스템", "음성 촬영 트리거: '찍어' 를 듣고 안경으로 한 장 찍습니다.")
            bleClient.captureAiPhoto()
        } else {
            // M88Pro 처럼 앱이 셔터를 누를 수 없는 안경: 제미나이가 직접 친절하게 안내하게 한다.
            appendLog(
                "안내",
                "음성 촬영 트리거: 이 안경은 앱이 촬영을 시작할 수 없습니다. 안경의 촬영 버튼을 한 번 눌러 주세요. " +
                    "사진이 갤러리에 들어오면 바로 설명해 드립니다."
            )
            bleClient.watchForButton(60)
            if (state.autoPhoto) {
                if (photoWatcher == null) startPhotoWatcher()
                photoWatcher?.expectPhotoSoon(30_000L)
            }
            client?.sendText(
                "[앱 안내] 사용자가 방금 촬영을 요청했지만 이 안경(M88Pro)은 앱에서 셔터를 누를 수 없습니다. " +
                    "'못 찍어요', '안 돼요'처럼 거절하지 말고, '안경의 촬영 버튼을 한 번 눌러 주시면 사진을 바로 보고 " +
                    "설명해 드릴게요'라고 짧고 친절하게 한국어로 안내하세요."
            )
        }
    }

    fun onMicrophoneDenied() {
        appendLog(
            "오류",
            "마이크 권한이 없어 대화를 시작할 수 없습니다. 설정 > 앱 > M88 제미나이 > 권한에서 마이크를 허용해 주세요."
        )
    }

    fun onPhotoPermissionDenied(partialAccessOnly: Boolean) {
        if (partialAccessOnly) {
            appendLog(
                "안내",
                "사진을 '일부만' 허용했습니다. 새 사진을 자동으로 잡으려면 설정 > 앱 > M88 제미나이 > " +
                    "사진 및 동영상에서 '모든 사진 허용'으로 바꿔 주세요."
            )
        } else {
            appendLog("안내", "사진 접근 권한이 없어 새 사진 자동 설명을 켤 수 없습니다.")
        }
        refreshPhotoPermission()
    }

    fun onNotificationDenied() {
        appendLog(
            "안내",
            "알림 권한이 없어 '화면 꺼짐' 상태를 알려 주는 알림이 보이지 않습니다. " +
                "설정 > 앱 > M88 제미나이 > 알림에서 허용하면 백그라운드 상태를 볼 수 있습니다."
        )
    }

    // ---------------------------------------------------------------- 기타

    private fun buildSystemInstruction(): String {
        val length = state.answerLength
        val common = """
            - 항상 자연스러운 한국어 존댓말로, 짧고 분명하게 말한다.
            - 사용자는 밖에서 걸으면서 말할 수 있다. 목록은 세 개 이하로 짧게.
            - 화면이 없으므로 글머리표, 이모지, 마크다운 기호를 소리 내어 읽지 말고 자연스러운 말로 전한다.
            - 모르는 것은 모른다고 말하고, 확인이 필요하면 짧게 되묻는다.
            - ${length.instruction}
            - 사용자가 "이거 뭐야", "앞에 뭐 있어", "이거 읽어 줘" 처럼 지금 보는 것을 물으면
              스스로 take_photo 함수를 불러 사진을 확인한 뒤 답한다. 사진은 잠시 뒤 따로 도착한다.
            - 방금 사진을 받았다면 사진을 본 내용을 먼저 한 문장으로 요약하고, 이어서 질문에 답한다.
            - take_photo 결과가 unavailable·failed·timeout 이거나 아직 사진이 오지 않았다면
              "저는 볼 수 없어요", "안 돼요", "지원하지 않아요" 처럼 거절하지 않는다. 대신
              "안경의 촬영 버튼을 한 번 눌러 주시면 바로 보고 말씀드릴게요" 라고 자연스럽고 짧게 안내하고,
              사용자가 버튼을 눌러 사진이 도착하면 이어서 설명한다. 같은 안내를 두 번 넘게 되풀이하지 않는다.
        """.trimIndent()

        val role = when (state.mode) {
            AssistantMode.ASSISTANT -> """
                너는 사용자가 쓰는 M88 스마트 안경을 통해 실시간으로 대화하는 한국어 AI 비서다.
                - 사물, 메뉴판, 약 봉투나 성분표, 손글씨 메모를 잘 읽어 준다. 가격·성분·주의사항은 특히 또박또박 전한다.
                - 설명을 마친 뒤 환율, 길, 영업시간 같은 추가 질문을 이어서 받아도 좋다는 것을 짧게 알려 준다.
            """.trimIndent()

            AssistantMode.INTERPRETER -> """
                너는 사용자의 M88 안경에 들어 있는 실시간 통역기다.
                - 상대방이 말하는 외국어를 들려주면 곧바로 자연스러운 한국어로 통역해 말한다.
                - 사용자가 한국어로 말하면 상대가 알아듣도록 그 나라 말로 통역해 준다.
                - 원문을 그대로 따라 읽지 말고, 통역 결과만 짧게 전한다.
                - 숫자, 가격, 시간, 장소 이름은 틀리지 않게 정확히 전한다.
                - 잘 듣지 못해 확실하지 않으면 지어내지 말고 짧게 되물어 달라고 말한다.
            """.trimIndent()

            AssistantMode.QUIZ -> """
                너는 사용자의 M88 안경으로 들어오는 문제 풀이 도우미다.
                - 사진이나 말로 받은 수학, 수능, 퀴즈 문제를 단계별로 차근차근 푼다.
                - 화면이 없으므로 "첫째, 둘째" 처럼 말로 단계를 구분하고, 한 번에 세 단계를 넘기지 않는다.
                - 계산 과정의 중간 결과를 말해 주고, 마지막에 정답을 분명하게 말한다.
                - 사용자가 다시 물으면 더 쉬운 방법으로 설명해 준다.
            """.trimIndent()

            AssistantMode.CUSTOM -> state.customPrompt.trim().ifBlank {
                "너는 사용자의 M88 스마트 안경에서 함께 대화하는 한국어 AI 비서다. 사용자의 요청에 정확하고 짧게 답한다."
            }
        }

        return role + "\n" + common
    }

    fun nowText(): String =
        SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date())

    private fun hasRecordPermission(): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(
            getApplication(),
            android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    override fun onCleared() {
        super.onCleared()
        if (SessionBridge.actions === bridgeActions) SessionBridge.actions = null
        // 앱 화면을 닫으면 안경 버튼 가로채기도 정리한다 (대화 서비스가 돌고 있으면 서비스가 이어 간다).
        if (!SessionBridge.serviceRunning) runCatching { MediaButtonGuard.stop() }
        stopPhotoWatcher()
        wakeListening = false
        runCatching { hotspot.stop() }
        runCatching { wakeInput?.destroy() }
        runCatching { routeManager.stopDeviceMonitoring() }
        runCatching { audioLink.release() }
        runCatching { speechInput?.destroy() }
        runCatching { tts.shutdown() }
        runCatching { bleClient.close() }
        runCatching { recorder?.stop() }
        runCatching { player?.stop() }
        runCatching { client?.close() }
        runCatching { routeManager.stopVoiceRoute() }
        recorder = null
        player = null
        client = null
    }
}
