package com.m88.gemini

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.m88.gemini.audio.AudioRouteManager
import com.m88.gemini.audio.PcmPlayer
import com.m88.gemini.audio.PcmRecorder
import com.m88.gemini.ble.BleDeviceItem
import com.m88.gemini.ble.BlePermissions
import com.m88.gemini.ble.BleState
import com.m88.gemini.ble.GlassesBleClient
import com.m88.gemini.gemini.GeminiLiveClient
import com.m88.gemini.media.PhotoPermissions
import com.m88.gemini.media.PhotoWatcher
import com.m88.gemini.util.ImageUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class SessionState { IDLE, CONNECTING, LIVE, ERROR }

/** 대화 목적에 따라 시스템 프롬프트를 바꾸는 모드 프리셋 */
enum class AssistantMode(val label: String, val emoji: String, val hint: String) {
    ASSISTANT("AI 비서", "🤖", "사물·메뉴판·약 성분표·손글씨를 설명하고 이어서 질문"),
    INTERPRETER("실시간 통역", "🌐", "외국어를 들으면 바로 한국어로 통역"),
    QUIZ("문제 풀이", "🧮", "수학·수능·퀴즈를 단계별로 풀이")
}

data class LogEntry(
    val id: Long,
    val tag: String,
    val text: String,
    val partial: Boolean = false
)

data class UiState(
    val apiKey: String = "",
    val model: String = GeminiLiveClient.DEFAULT_MODEL,
    val useBluetooth: Boolean = true,
    val routeLabel: String = "확인 중…",
    val glassesConnected: Boolean = false,
    val session: SessionState = SessionState.IDLE,
    val log: List<LogEntry> = emptyList(),
    val autoPhoto: Boolean = true,
    val photoPermissionText: String = "사진 접근 권한 없음",
    val mode: AssistantMode = AssistantMode.ASSISTANT,
    val voiceTrigger: Boolean = false,
    // ---- BLE 직접 제어
    val bleState: BleState = BleState.DISCONNECTED,
    val bleScanning: Boolean = false,
    val bleDevices: List<BleDeviceItem> = emptyList(),
    val bleStatusText: String = "안경 BLE 연결 안 됨",
    val bleDeviceName: String = "",
    val bleBattery: Int = -1,
    val bleCharging: Boolean = false,
    val bleProtocolSupported: Boolean = false,
    val bleDiagnostics: String = "",
    val blePermissionText: String = ""
)

class MainViewModel(app: Application) : AndroidViewModel(app) {

    companion object {
        private const val PREFS = "m88_gemini"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_MODEL = "model"
        private const val KEY_BLUETOOTH = "use_bluetooth"
        private const val KEY_AUTO_PHOTO = "auto_photo"
        private const val KEY_MODE = "assistant_mode"
        private const val KEY_VOICE_TRIGGER = "voice_trigger"
        private const val MAX_LOG = 300

        private const val AUTO_PHOTO_PROMPT =
            "방금 M88 안경 카메라로 찍은 사진이야. 무엇이 보이는지 한국어로 두세 문장으로 설명해줘. " +
                "글자가 보이면 핵심만 짚어줘."

        private const val GLASSES_PHOTO_PROMPT =
            "방금 안경으로 직접 찍은 사진이야. 지금 내 앞에 무엇이 있는지 한국어로 두세 문장으로 설명해줘. " +
                "간판이나 글자가 보이면 핵심만 짚어줘."

        private const val MANUAL_PHOTO_PROMPT =
            "이 사진을 보고 무엇이 보이는지 한국어로 짧게 설명해줘."

        /** 이 말이 들리면 재생을 멈춘다. */
        private val STOP_PHRASES = listOf("그만", "멈춰", "멈춤", "조용히", "스톱", "스탑")

        /** 음성 촬영 트리거가 반응하는 말. */
        private val CAPTURE_PHRASES = listOf("찍어", "찍을게", "찍어줘", "지금 보고 있는", "이거 봐")
    }

    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val routeManager = AudioRouteManager(app)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var player: PcmPlayer? = null
    private var recorder: PcmRecorder? = null
    private var client: GeminiLiveClient? = null
    private var photoWatcher: PhotoWatcher? = null
    private val bleClient = GlassesBleClient(app, createBleListener())

    private var nextLogId = 1L
    private var lastAutoPhotoAt = 0L

    /** '말 멈추기' 를 누른 뒤 현재 응답이 끝날 때까지 재생을 막는다. */
    @Volatile
    private var suppressPlayback = false

    /** 음성 촬영 트리거가 연속으로 발생하지 않도록 마지막 시각을 기억한다. */
    private var lastVoiceTriggerAt = 0L

    /** 재생을 멈춘 시각 (새로 말을 시작하면 다시 들리게 한다) */
    private var lastStopAtMs = 0L

    var state by mutableStateOf(UiState())
        private set

    init {
        val savedKey = prefs.getString(KEY_API_KEY, "").orEmpty()
        val savedModel = prefs.getString(KEY_MODEL, "").orEmpty()
        state = state.copy(
            apiKey = savedKey,
            model = savedModel.ifBlank { GeminiLiveClient.DEFAULT_MODEL },
            useBluetooth = prefs.getBoolean(KEY_BLUETOOTH, true),
            autoPhoto = prefs.getBoolean(KEY_AUTO_PHOTO, true),
            voiceTrigger = prefs.getBoolean(KEY_VOICE_TRIGGER, false),
            mode = runCatching {
                AssistantMode.valueOf(prefs.getString(KEY_MODE, AssistantMode.ASSISTANT.name)!!)
            }.getOrDefault(AssistantMode.ASSISTANT),
            photoPermissionText = PhotoPermissions.permissionStateText(app),
            blePermissionText = BlePermissions.missingText(app)
        )

        // 안경 연결 상태를 계속 갱신한다.
        viewModelScope.launch {
            while (true) {
                refreshRoute()
                delay(3_000)
            }
        }
    }

    // ---------------------------------------------------------------- 설정

    fun onApiKeyChange(value: String) {
        state = state.copy(apiKey = value)
        prefs.edit().putString(KEY_API_KEY, value).apply()
    }

    fun onModelChange(value: String) {
        state = state.copy(model = value)
        prefs.edit().putString(KEY_MODEL, value).apply()
    }

    fun onUseBluetoothChange(useBluetooth: Boolean) {
        state = state.copy(useBluetooth = useBluetooth)
        prefs.edit().putBoolean(KEY_BLUETOOTH, useBluetooth).apply()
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
            appendLog("안내", "실시간 모델:" + models.joinToString(", "))
            val current = state.model.trim().removePrefix("models/")
            if (models.none { it == current }) {
                val picked = models.firstOrNull { it.contains("native-audio") } ?: models.first()
                onModelChange(picked)
                appendLog("시스템", "지금 모델이 목록에 없어 '$picked' 로 바꿨습니다.")
            }
        }
    }

    fun refreshPhotoPermission() {
        state = state.copy(photoPermissionText = PhotoPermissions.permissionStateText(getApplication()))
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
            if (state.session == SessionState.LIVE) startPhotoWatcher()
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

        if (state.session == SessionState.LIVE || state.session == SessionState.CONNECTING) {
            appendLog("시스템", "모드를 적용하려고 대화를 잠시 다시 연결합니다…")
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

    /** 🔇 말 멈추기: 지금 재생 중인 제미나이 목소리를 즉시 끊는다. */
    fun stopSpeaking() {
        suppressPlayback = true
        lastStopAtMs = System.currentTimeMillis()
        player?.flush()
        appendLog("시스템", "🔇 재생을 멈췄습니다. 이어서 말씀하세요.")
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
                        compareByDescending<BleDeviceItem> { it.likelyGlasses }.thenByDescending { it.rssi }
                    )
                    state = state.copy(bleDevices = merged.take(20))
                }
            }

            override fun onBleState(bleState: BleState, message: String) {
                mainHandler.post {
                    state = state.copy(bleState = bleState, bleStatusText = message)
                    if (bleState == BleState.DISCONNECTED) {
                        state = state.copy(
                            bleProtocolSupported = false,
                            bleBattery = -1,
                            bleCharging = false
                        )
                    }
                }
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
                mainHandler.post {
                    state = state.copy(bleProtocolSupported = supported)
                    if (!supported) {
                        appendLog(
                            "안내",
                            "이 안경에는 HeyCyan/Oudmon 명령 채널(de5bf728)이 없습니다. BK7258/Wheat AI 펌웨어일 " +
                                "가능성이 큽니다. 'BLE UUID 진단 복사'를 눌러 목록을 보내 주시면 다음 버전에서 맞춰 드립니다."
                        )
                    }
                }
            }

            override fun onThumbnail(jpeg: ByteArray) {
                mainHandler.post {
                    val liveClient = client
                    if (liveClient == null || state.session != SessionState.LIVE) {
                        appendLog("안내", "안경 사진을 받았지만 대화가 꺼져 있습니다. 대화를 시작한 뒤 다시 눌러 주세요.")
                        return@post
                    }
                    liveClient.sendImage(jpeg, GLASSES_PHOTO_PROMPT)
                    appendLog("시스템", "안경 사진을 받아 제미나이에게 보냈습니다 (${jpeg.size / 1024}KB).")
                }
            }

            override fun onPhotoFailed(reason: String) {
                mainHandler.post {
                    appendLog("오류", reason)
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

    fun refreshBlePermission() {
        state = state.copy(blePermissionText = BlePermissions.missingText(getApplication()))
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
        if (!state.bleProtocolSupported) {
            appendLog("안내", "이 안경에는 HeyCyan/Oudmon 명령 채널이 없어 배터리를 읽을 수 없습니다.")
            return
        }
        bleClient.queryBattery()
    }

    /** 🕶️ 안경으로 바로 찍어 물어보기 */
    fun captureWithGlasses() {
        if (state.session != SessionState.LIVE) {
            appendLog("안내", "대화를 먼저 시작해야 안경으로 찍은 사진을 물어볼 수 있습니다.")
            return
        }
        if (state.bleState != BleState.CONNECTED) {
            appendLog("안내", "안경 BLE 에 먼저 연결해 주세요. 위의 '안경 BLE 연결' 카드에서 연결할 수 있습니다.")
            return
        }
        if (!state.bleProtocolSupported) {
            appendLog(
                "안내",
                "이 안경(BK7258/Wheat AI)에는 HeyCyan/Oudmon 명령 채널이 없어 BLE 직접 촬영을 할 수 없습니다. " +
                    "대신 안경으로 찍은 사진이 갤러리에 들어오면 '새 사진 자동 설명'이 바로 설명합니다. " +
                    "'BLE UUID 진단 복사'로 목록을 보내 주시면 다음 버전에서 이 안경에 맞춰 드립니다."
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

    // ---------------------------------------------------------------- 상태

    private fun refreshRoute() {
        val info = routeManager.describe()
        val inSession = state.session == SessionState.LIVE || state.session == SessionState.CONNECTING
        state = state.copy(
            glassesConnected = info.isBluetooth,
            routeLabel = if (inSession) state.routeLabel else info.label
        )
    }

    // ---------------------------------------------------------------- 세션

    fun startSession() {
        if (state.session == SessionState.LIVE || state.session == SessionState.CONNECTING) return

        val apiKey = state.apiKey.trim()
        if (apiKey.isEmpty()) {
            appendLog("오류", "Gemini API 키를 먼저 입력하세요. 발급: https://aistudio.google.com/apikey")
            return
        }

        state = state.copy(session = SessionState.CONNECTING)
        suppressPlayback = false
        appendLog("시스템", "Gemini Live에 연결하는 중…")

        val route = routeManager.startVoiceRoute(state.useBluetooth)
        state = state.copy(routeLabel = route.label, glassesConnected = route.isBluetooth)
        appendLog("시스템", "오디오 경로: ${route.label}")

        val newPlayer = PcmPlayer()
        if (!newPlayer.start()) {
            appendLog("오류", "스피커를 열지 못했습니다.")
            shutdown(SessionState.ERROR)
            return
        }
        player = newPlayer

        val newClient = GeminiLiveClient(createGeminiListener())
        client = newClient
        newClient.connect(apiKey, state.model.trim(), buildSystemInstruction())
    }

    fun stopSession() {
        if (state.session == SessionState.IDLE) return
        appendLog("시스템", "대화를 종료합니다.")
        shutdown(SessionState.IDLE)
    }

    private fun createGeminiListener(): GeminiLiveClient.Listener {
        return object : GeminiLiveClient.Listener {

            override fun onSetupComplete() {
                mainHandler.post { startCapture() }
            }

            override fun onAudioChunk(pcm: ByteArray) {
                if (suppressPlayback) return
                player?.enqueue(pcm)
            }

            override fun onInterrupted() {
                player?.flush()
                mainHandler.post { appendLog("시스템", "말소리가 감지되어 재생을 멈췄습니다.") }
            }

            override fun onInputTranscript(text: String) {
                mainHandler.post {
                    appendPartialOnMain("나", text)
                    handleVoiceCommands(text)
                }
            }

            override fun onOutputTranscript(text: String) {
                mainHandler.post { appendPartialOnMain("제미나이", text) }
            }

            override fun onTurnComplete() {
                mainHandler.post {
                    finishAllPartialsOnMain()
                    suppressPlayback = false
                }
            }

            override fun onClosed(reason: String) {
                mainHandler.post {
                    if (state.session != SessionState.IDLE) {
                        appendLog("시스템", reason)
                        shutdown(SessionState.IDLE)
                    }
                }
            }

            override fun onError(message: String) {
                mainHandler.post {
                    appendLog("오류", message)
                    if (state.session != SessionState.IDLE) shutdown(SessionState.ERROR)
                }
            }

            override fun onNotice(message: String) {
                mainHandler.post { appendLog("안내", message) }
            }
        }
    }

    private fun startCapture() {
        val liveClient = client ?: return
        val newRecorder = PcmRecorder(
            onChunk = { chunk -> liveClient.sendAudio(chunk) },
            onError = { message -> appendLog("오류", message) }
        )
        if (!newRecorder.start()) {
            appendLog("오류", "마이크를 열지 못했습니다.")
            shutdown(SessionState.ERROR)
            return
        }
        recorder = newRecorder
        state = state.copy(session = SessionState.LIVE)
        appendLog("시스템", "대화를 시작합니다. 안경에 대고 말해 보세요.")
        if (state.autoPhoto) startPhotoWatcher()
    }

    private fun shutdown(finalState: SessionState) {
        val oldRecorder = recorder
        val oldPlayer = player
        val oldClient = client
        recorder = null
        player = null
        client = null

        stopPhotoWatcher()
        state = state.copy(session = finalState)

        viewModelScope.launch(Dispatchers.Default) {
            runCatching { oldRecorder?.stop() }
            runCatching { oldPlayer?.stop() }
            runCatching { oldClient?.close() }
            runCatching { routeManager.stopVoiceRoute() }
        }
    }

    // ---------------------------------------------------------------- 사진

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

    /** 갤러리에 새 사진이 생겼을 때 (대화 중일 때만 설명한다) */
    private fun handleNewPhoto(uri: Uri) {
        if (!state.autoPhoto) return
        if (state.session != SessionState.LIVE) return

        val liveClient = client ?: return
        val now = System.currentTimeMillis()
        if (now - lastAutoPhotoAt < 4_000L) return // 연속 촬영 시 과도한 전송 방지
        lastAutoPhotoAt = now

        appendLog("시스템", "새 사진을 찾았습니다. 제미나이에게 보내는 중…")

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
        val liveClient = client
        if (liveClient == null || state.session != SessionState.LIVE) {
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

    /** 사용자가 한 말 조각에서 '멈춰'·'찍어' 같은 음성 명령을 찾아 처리한다. */
    private fun handleVoiceCommands(delta: String) {
        val text = delta.lowercase(Locale.KOREA)
        if (text.isBlank()) return

        if (STOP_PHRASES.any { text.contains(it) }) {
            if (!suppressPlayback) {
                suppressPlayback = true
                lastStopAtMs = System.currentTimeMillis()
                player?.flush()
                appendLog("시스템", "🔇 말소리에서 멈춤 요청을 듣고 재생을 멈췄습니다.")
            }
            return
        }

        // 멈춘 뒤에 새로 말을 시작하면 다시 들리게 한다.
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
            appendLog(
                "안내",
                "음성 촬영 트리거: 이 안경(BK7258/Wheat AI)은 BLE 직접 촬영이 되지 않습니다. " +
                    "안경 셔터로 찍으면 갤러리에 들어오는 순간 자동으로 설명합니다."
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

    // ---------------------------------------------------------------- 로그

    fun clearLog() {
        state = state.copy(log = emptyList())
    }

    private fun appendLog(tag: String, text: String) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            appendLogOnMain(tag, text)
        } else {
            mainHandler.post { appendLogOnMain(tag, text) }
        }
    }

    private fun appendLogOnMain(tag: String, text: String) {
        val entry = LogEntry(nextLogId++, tag, text)
        state = state.copy(log = (state.log + entry).takeLast(MAX_LOG))
    }

    private fun appendPartialOnMain(tag: String, delta: String) {
        val log = state.log
        val last = log.lastOrNull()
        if (last != null && last.partial && last.tag == tag) {
            state = state.copy(log = log.dropLast(1) + last.copy(text = last.text + delta))
        } else {
            val entry = LogEntry(nextLogId++, tag, delta, partial = true)
            state = state.copy(log = (log + entry).takeLast(MAX_LOG))
        }
    }

    private fun finishAllPartialsOnMain() {
        if (state.log.none { it.partial }) return
        state = state.copy(log = state.log.map { if (it.partial) it.copy(partial = false) else it })
    }

    // ---------------------------------------------------------------- 기타

    private fun buildSystemInstruction(): String {
        val common = """
            - 항상 자연스러운 한국어 존댓말로, 짧고 분명하게 말한다. 기본은 두세 문장.
            - 사용자는 밖에서 걸으면서 말할 수 있다. 목록은 세 개 이하로 짧게.
            - 화면이 없으므로 글머리표, 이모지, 마크다운 기호를 소리 내어 읽지 말고 자연스러운 말로 전한다.
            - 모르는 것은 모른다고 말하고, 확인이 필요하면 짧게 되묻는다.
        """.trimIndent()

        val role = when (state.mode) {
            AssistantMode.ASSISTANT -> """
                너는 사용자가 쓰는 M88 스마트 안경을 통해 실시간으로 대화하는 한국어 AI 비서다.
                - 사진을 받으면 무엇이 보이는지 먼저 간단히 요약하고, 이어서 사용자가 물은 것에 답한다.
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
        }

        return role + "\n" + common
    }

    fun nowText(): String =
        SimpleDateFormat("HH:mm", Locale.KOREA).format(Date())

    override fun onCleared() {
        super.onCleared()
        stopPhotoWatcher()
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
