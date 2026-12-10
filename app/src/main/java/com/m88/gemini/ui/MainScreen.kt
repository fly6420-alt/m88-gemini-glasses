package com.m88.gemini.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.m88.gemini.AssistantMode
import com.m88.gemini.CaptureOutcome
import com.m88.gemini.LogEntry
import com.m88.gemini.MainViewModel
import com.m88.gemini.SessionState
import com.m88.gemini.UiState
import com.m88.gemini.ble.BleDeviceItem
import com.m88.gemini.ble.BlePermissions
import com.m88.gemini.ble.BleState
import com.m88.gemini.media.PhotoPermissions
import com.m88.gemini.settings.AnswerLength
import com.m88.gemini.settings.EngineMode
import com.m88.gemini.settings.LiveVoices
import com.m88.gemini.settings.ModelCatalog
import java.io.File

private const val API_KEY_URL = "https://aistudio.google.com/apikey"

@Composable
fun MainScreen(viewModel: MainViewModel) {
    val state = viewModel.state
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val view = LocalView.current

    var showSettings by rememberSaveable { mutableStateOf(false) }
    var showAiSettings by rememberSaveable { mutableStateOf(false) }
    var showVoiceSettings by rememberSaveable { mutableStateOf(false) }
    var keyVisible by rememberSaveable { mutableStateOf(false) }
    var showBleDiagnostics by rememberSaveable { mutableStateOf(false) }
    var pendingCaptureUri by remember { mutableStateOf<Uri?>(null) }
    var typedQuestion by rememberSaveable { mutableStateOf("") }

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val granted = result[Manifest.permission.RECORD_AUDIO]
            ?: hasPermission(context, Manifest.permission.RECORD_AUDIO)
        if (granted) viewModel.startSession() else viewModel.onMicrophoneDenied()
    }

    val photoPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.refreshPhotoPermission()
        if (PhotoPermissions.hasFullAccess(context)) {
            viewModel.setAutoPhotoEnabled(true)
        } else {
            viewModel.setAutoPhotoEnabled(false)
            viewModel.onPhotoPermissionDenied(PhotoPermissions.hasPartialAccessOnly(context))
        }
    }

    val galleryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) viewModel.sendPhoto(uri)
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success ->
        val uri = pendingCaptureUri
        pendingCaptureUri = null
        if (success && uri != null) {
            viewModel.sendPhoto(uri, "방금 카메라로 찍은 사진이야. 무엇이 보이는지 한국어로 짧게 설명해줘.")
        } else {
            viewModel.notifyCameraCanceled()
        }
    }

    val blePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.refreshBlePermission()
        if (BlePermissions.hasAll(context)) {
            viewModel.startBleScan()
        } else {
            viewModel.onBlePermissionDenied()
        }
    }

    val wifiPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        viewModel.refreshWifiPermission()
        if (result.values.all { it }) {
            viewModel.importGlassesPhotos()
        } else {
            viewModel.onWifiPermissionDenied()
        }
    }

    fun startPhotoImport() {
        val needed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf("android.permission.NEARBY_WIFI_DEVICES")
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            viewModel.importGlassesPhotos()
        } else {
            wifiPermissionLauncher.launch(missing.toTypedArray())
        }
    }

    fun startBleScanWithPermission() {
        if (BlePermissions.hasAll(context)) {
            viewModel.startBleScan()
        } else {
            blePermissionLauncher.launch(BlePermissions.scanPermissions())
        }
    }

    fun copyBleDiagnostics() {
        val text = state.bleDiagnostics
        if (text.isBlank()) {
            viewModel.notifyDiagnosticsEmpty()
            return
        }
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (clipboard == null) {
            viewModel.notifyDiagnosticsEmpty()
            return
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("M88 BLE UUID", text))
        viewModel.markDiagnosticsCopied()
    }

    fun copyPacketLog() {
        val text = state.blePacketLog
        if (text.isBlank()) {
            viewModel.notifyPacketLogEmpty()
            return
        }
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (clipboard == null) {
            viewModel.notifyPacketLogEmpty()
            return
        }
        val body = buildString {
            appendLine("=== 안경 수신 패킷 로그 ===")
            appendLine("안경: ${state.bleDeviceName.ifBlank { "(이름 없음)" }}")
            if (state.bleProfileText.isNotBlank()) appendLine("판정: ${state.bleProfileText}")
            appendLine()
            append(text)
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("M88 BLE 패킷", body))
        viewModel.markPacketLogCopied()
    }

    fun launchCamera() {
        if (viewModel.state.session != SessionState.LIVE) {
            viewModel.notifySessionRequired()
            return
        }
        try {
            val dir = File(context.cacheDir, "captures")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "capture_${System.currentTimeMillis()}.jpg")
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
            pendingCaptureUri = uri
            cameraLauncher.launch(uri)
        } catch (e: Exception) {
            pendingCaptureUri = null
            viewModel.notifyCameraUnavailable()
        }
    }

    fun requestStart() {
        if (hasPermission(context, Manifest.permission.RECORD_AUDIO)) {
            viewModel.startSession()
        } else {
            micLauncher.launch(micPermissions())
        }
    }

    fun oneTouchCapture() {
        when (viewModel.captureOneTouch()) {
            CaptureOutcome.NEEDS_CAMERA -> launchCamera()
            CaptureOutcome.GLASSES -> Toast
                .makeText(context, "안경으로 찍는 중입니다…", Toast.LENGTH_SHORT)
                .show()

            CaptureOutcome.LATEST_GALLERY -> Toast
                .makeText(context, "최근 사진을 분석합니다…", Toast.LENGTH_SHORT)
                .show()

            CaptureOutcome.NOT_READY -> Unit
        }
    }

    LaunchedEffect(Unit) { viewModel.refreshPhotoPermission() }

    LaunchedEffect(state.session) {
        view.keepScreenOn = state.session == SessionState.LIVE ||
            state.session == SessionState.CONNECTING
    }

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
        ) {
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = "M88 × Gemini Live",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "안경으로 듣고 말하는 실시간 한국어 대화",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                SessionBadge(state.session)
            }

            Spacer(Modifier.height(12.dp))
            StatusCard(
                state = state,
                onTryConnectAudio = { viewModel.tryConnectGlassesAudio() },
                onOpenBluetoothSettings = { viewModel.openBluetoothSettings() },
                onToggleWakeWord = { viewModel.setWakeWordEnabled(it) },
                onRestartWake = { viewModel.restartWakeListening() }
            )
            Spacer(Modifier.height(12.dp))

            // ---------------------------------------------------------- 모드 프리셋
            ModePicker(
                current = state.mode,
                onSelect = { mode -> viewModel.setMode(mode) }
            )

            if (state.mode == AssistantMode.CUSTOM) {
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = state.customPrompt,
                    onValueChange = viewModel::onCustomPromptChange,
                    label = { Text("내 시스템 프롬프트") },
                    placeholder = { Text("예) 너는 내 영어 회화 선생님이야. 짧게 질문하고 내 대답을 고쳐 줘.") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = "여기에 쓴 내용이 AI 의 역할 지시가 됩니다. 대화 중에 고치면 자동으로 다시 연결됩니다.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(Modifier.height(10.dp))

            // ---------------------------------------------------------- AI 설정 (모델·길이·VAD·백그라운드)
            CollapsibleCard(
                title = "🧠 AI 설정",
                subtitle = "${ModelCatalog.labelOf(state.model)} · ${state.answerLength.label} 답변 · " +
                    "${state.engine.label}",
                expanded = showAiSettings,
                onToggle = { showAiSettings = !showAiSettings }
            ) {
                Text("연결 방식", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EngineMode.values().forEach { mode ->
                        SelectChip(
                            text = mode.label,
                            selected = state.engine == mode,
                            modifier = Modifier.weight(1f)
                        ) { viewModel.setEngineMode(mode) }
                    }
                }
                Text(
                    text = state.engine.hint,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(Modifier.height(10.dp))
                Text("실시간 음성 모델", style = MaterialTheme.typography.labelMedium)
                ModelCatalog.LIVE.forEach { option ->
                    OptionRow(
                        label = option.label,
                        value = option.id,
                        selected = state.model == option.id
                    ) { viewModel.onModelChange(option.id) }
                }
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(
                    value = state.model,
                    onValueChange = viewModel::onModelChange,
                    label = { Text("실시간 모델 이름 (직접 입력)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = "이 키로 쓸 수 있는 실시간 모델 확인 →",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable { viewModel.findLiveModels() }
                        .padding(top = 4.dp)
                )

                Spacer(Modifier.height(10.dp))
                Text("일반(텍스트) 모델", style = MaterialTheme.typography.labelMedium)
                ModelCatalog.REST.forEach { option ->
                    OptionRow(
                        label = option.label,
                        value = option.id,
                        selected = state.restModel == option.id
                    ) { viewModel.onRestModelChange(option.id) }
                }
                Text(
                    text = "사용 가능한 텍스트 모델 확인 →",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable { viewModel.findRestModels() }
                        .padding(top = 4.dp)
                )

                Spacer(Modifier.height(10.dp))
                Text("답변 길이", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AnswerLength.values().forEach { length ->
                        SelectChip(
                            text = "${length.emoji} ${length.label}",
                            selected = state.answerLength == length,
                            modifier = Modifier.weight(1f)
                        ) { viewModel.setAnswerLength(length) }
                    }
                }

                Spacer(Modifier.height(10.dp))
                Text(
                    text = "말끝 감지(무음) ${state.vadSilenceMs}ms",
                    style = MaterialTheme.typography.labelMedium
                )
                Slider(
                    value = state.vadSilenceMs.toFloat(),
                    onValueChange = { viewModel.setVadSilence(it.toInt()) },
                    valueRange = 300f..2000f,
                    steps = 16
                )
                Text(
                    text = "말을 멈추고 이만큼 조용하면 AI 가 답하기 시작합니다. 짧게 하면 빨리, 길게 하면 " +
                        "천천히 말해도 끊기지 않습니다.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(Modifier.height(8.dp))
                ToggleRow(
                    title = "화면이 꺼져도 계속 실행",
                    subtitle = "알림을 띄우고 화면이 꺼진 상태에서도 대화를 이어 갑니다.",
                    checked = state.backgroundMode,
                    onCheckedChange = viewModel::setBackgroundMode
                )
                ToggleRow(
                    title = "블루투스 자동 재연결",
                    subtitle = "안경 연결이 끊어지면 스스로 다시 붙습니다.",
                    checked = state.autoReconnect,
                    onCheckedChange = viewModel::setAutoReconnect
                )
            }

            Spacer(Modifier.height(10.dp))

            // ---------------------------------------------------------- 음성 설정
            CollapsibleCard(
                title = "🎚 목소리 · 음량 · 속도",
                subtitle = "${LiveVoices.labelOf(state.voiceName)} · 음량 ${(state.volume * 100).toInt()}% · " +
                    "속도 ${String.format("%.2f", state.speechRate)} · 음높이 ${String.format("%.2f", state.pitch)}",
                expanded = showVoiceSettings,
                onToggle = { showVoiceSettings = !showVoiceSettings }
            ) {
                Text("AI 목소리 (Gemini Live)", style = MaterialTheme.typography.labelMedium)
                LiveVoices.ALL.forEach { voice ->
                    OptionRow(
                        label = voice.label,
                        value = voice.id,
                        selected = state.voiceName == voice.id
                    ) { viewModel.setVoiceName(voice.id) }
                }

                Spacer(Modifier.height(8.dp))
                Text(
                    text = "음량 ${(state.volume * 100).toInt()}%",
                    style = MaterialTheme.typography.labelMedium
                )
                Slider(
                    value = state.volume,
                    onValueChange = viewModel::setVolume,
                    valueRange = 0f..1f
                )
                Text(
                    text = "말하기 속도 ${String.format("%.2f", state.speechRate)}배 · 음성 합성(TTS)에 적용",
                    style = MaterialTheme.typography.labelMedium
                )
                Slider(
                    value = state.speechRate,
                    onValueChange = viewModel::setSpeechRate,
                    valueRange = 0.5f..1.6f
                )
                Text(
                    text = "음높이 ${String.format("%.2f", state.pitch)}",
                    style = MaterialTheme.typography.labelMedium
                )
                Slider(
                    value = state.pitch,
                    onValueChange = viewModel::setPitch,
                    valueRange = 0.6f..1.5f
                )
                Text(
                    text = "TTS 목소리: " + state.ttsVoice.ifBlank { "기기 기본" },
                    style = MaterialTheme.typography.labelMedium
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { viewModel.setTtsVoice("") },
                        modifier = Modifier.weight(1f)
                    ) { Text("기본 목소리", fontSize = 12.sp) }
                    OutlinedButton(
                        onClick = { viewModel.refreshTtsVoices() },
                        modifier = Modifier.weight(1f)
                    ) { Text("목소리 목록", fontSize = 12.sp) }
                }
                if (state.ttsVoices.isNotEmpty()) {
                    state.ttsVoices.take(8).forEach { name ->
                        OptionRow(
                            label = name,
                            value = name,
                            selected = state.ttsVoice == name
                        ) { viewModel.setTtsVoice(name) }
                    }
                }
                Text(
                    text = "목소리·음량은 실시간 대화와 '다시 듣기'에 함께 쓰입니다. 속도·음높이는 기기 음성 " +
                        "합성(TTS)에 적용됩니다.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(Modifier.height(10.dp))

            // ---------------------------------------------------------- Gemini API 키
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showSettings = !showSettings },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "🔑 Gemini API 키 · 안경 오디오",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = if (showSettings) "접기" else "열기",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }

                    if (showSettings) {
                        Spacer(Modifier.height(10.dp))
                        OutlinedTextField(
                            value = state.apiKey,
                            onValueChange = viewModel::onApiKeyChange,
                            label = { Text("Gemini API 키") },
                            singleLine = true,
                            visualTransformation = if (keyVisible) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                            trailingIcon = {
                                TextButton(onClick = { keyVisible = !keyVisible }) {
                                    Text(if (keyVisible) "숨김" else "보기")
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Google AI Studio에서 무료로 발급받기 →",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.clickable { uriHandler.openUri(API_KEY_URL) }
                        )
                        Text(
                            text = "입력한 키는 이 기기에만 저장됩니다.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = "안경(블루투스)으로 듣고 말하기",
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                Text(
                                    text = "끄면 휴대폰 마이크와 스피커를 씁니다.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = state.useBluetooth,
                                onCheckedChange = viewModel::onUseBluetoothChange
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            // ---------------------------------------------------------- 시작/종료
            Button(
                onClick = { if (state.active) viewModel.stopSession() else requestStart() },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (state.active) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    }
                ),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(62.dp)
            ) {
                Text(
                    text = if (state.active) "■  대화 종료" else "●  실시간 대화 시작",
                    fontSize = 19.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { viewModel.stopSpeaking() },
                    enabled = state.session == SessionState.LIVE,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(46.dp)
                ) {
                    Text("🔇 말 멈추기", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    onClick = { viewModel.replayLastAnswer() },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(46.dp)
                ) {
                    Text("🔊 다시 듣기", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            Spacer(Modifier.height(10.dp))

            // ---------------------------------------------------------- 원터치 촬영
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                    Text(
                        text = "📸 원터치 촬영 · 분석",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    val m88Pro = state.bleProfileText.startsWith("M88Pro")
                    Text(
                        text = if (m88Pro) {
                            "M88Pro 는 앱에서 셔터를 누를 수 없습니다. 안경 본체 촬영 버튼을 누르면 " +
                                "사진이 갤러리에 들어오는 순간 앱이 바로 설명합니다."
                        } else {
                            "한 번 누르면 안경 카메라 → 최근 사진 → 휴대폰 카메라 순서로 찍어 바로 물어봅니다. " +
                                "안경 버튼을 두 번 눌러도 같은 동작입니다."
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    if (m88Pro) {
                        // M88Pro 는 앱 촬영이 안 되므로 동작하지 않는 버튼을 숨기고 안내로 바꿉니다.
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                                Text(
                                    text = "🕶️ 안경 본체 버튼을 눌러 찍으면 자동 설명",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "대화 중 통화모드(SCO)에서는 안경 버튼이 잠길 수 있습니다. " +
                                        "아래 '안경 마이크'를 끄면 대화 중에도 버튼을 쓸 수 있습니다.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    } else {
                        Button(
                            onClick = { oneTouchCapture() },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(54.dp)
                        ) {
                            Text("📸 원터치로 찍고 물어보기", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { viewModel.analyzeLatestPhoto() },
                            modifier = Modifier
                                .weight(1f)
                                .height(44.dp)
                        ) {
                            Text("🖼 최신 사진", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = { launchCamera() },
                            modifier = Modifier
                                .weight(1f)
                                .height(44.dp)
                        ) {
                            Text("📷 카메라", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = {
                                if (viewModel.state.session != SessionState.LIVE) {
                                    viewModel.notifySessionRequired()
                                } else {
                                    galleryLauncher.launch("image/*")
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(44.dp)
                        ) {
                            Text("🗂 갤러리", fontSize = 12.sp)
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // ---------------------------------------------------------- 안경 마이크(통화모드) 선택
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "🕶️ 안경 마이크 사용 (통화모드)",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = if (state.glassesMic) {
                                "안경 마이크·스피커를 통화(SCO) 경로로 씁니다. 통화 대역폭이라 소리가 작거나 " +
                                    "지지직거리고, 안경 본체 촬영 버튼이 잠깁니다."
                            } else {
                                "폰 마이크로 듣고 소리는 안경 스피커(A2DP 미디어)로 보냅니다. 음질이 좋고 " +
                                    "대화 중에도 안경 촬영 버튼을 쓸 수 있습니다 — 소리가 깨지거나 버튼이 안 눌리면 이 상태로 두세요."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = state.glassesMic,
                        onCheckedChange = { viewModel.setGlassesMic(it) }
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            // ---------------------------------------------------------- 에코(자기 목소리) 방지
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "🔇 AI 말할 때 마이크 자동 차단 (에코 방지)",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = if (state.echoGuard) {
                                "AI 가 안경 스피커로 말하는 동안과 끝난 직후 0.5초는 마이크를 막아, AI 목소리가 " +
                                    "'내 말' 로 다시 들어가지 않습니다. (AI 를 말로 끊으려면 이 스위치를 끄세요)"
                            } else {
                                "꺼져 있으면 AI 목소리를 마이크가 다시 들어 '나' 의 말로 인식할 수 있습니다. " +
                                    "말로 AI 를 끊고 싶으면 끄세요."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = state.echoGuard,
                        onCheckedChange = { viewModel.setEchoGuard(it) }
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            // ---------------------------------------------------------- 안경 촬영 → 자동 설명 (BK7258 기본 경로)
            AutoPhotoCard(
                state = state,
                hasPermission = PhotoPermissions.hasFullAccess(context),
                onToggle = { checked ->
                    if (checked && !PhotoPermissions.hasFullAccess(context)) {
                        photoPermissionLauncher.launch(PhotoPermissions.requestPermissions())
                    } else {
                        viewModel.setAutoPhotoEnabled(checked)
                    }
                },
                onRequestPermission = {
                    photoPermissionLauncher.launch(PhotoPermissions.requestPermissions())
                }
            )

            Spacer(Modifier.height(10.dp))

            // ---------------------------------------------------------- 안경에 저장된 사진을 Wi-Fi 로 가져오기
            PhotoImportCard(
                state = state,
                onImport = { startPhotoImport() },
                onToggleAuto = { viewModel.setAutoImportPhotos(it) },
                onToggleCustomHotspot = { viewModel.setUseCustomHotspot(it) },
                onCustomHotspotSsid = { viewModel.setCustomHotspotSsid(it) },
                onCustomHotspotPassword = { viewModel.setCustomHotspotPassword(it) }
            )

            Spacer(Modifier.height(10.dp))

            VoiceTriggerCard(
                state = state,
                onToggle = { enabled -> viewModel.onVoiceTriggerChange(enabled) }
            )

            Spacer(Modifier.height(10.dp))

            // ---------------------------------------------------------- 안경 BLE 연결 / 진단
            BleCard(
                state = state,
                onScan = { startBleScanWithPermission() },
                onStopScan = { viewModel.stopBleScan() },
                onConnect = { device -> viewModel.connectBle(device) },
                onDisconnect = { viewModel.disconnectBle() },
                onBattery = { viewModel.queryGlassesBattery() },
                onCapture = { viewModel.captureWithGlasses() },
                onShowDiagnostics = { showBleDiagnostics = true },
                onCopyDiagnostics = { copyBleDiagnostics() },
                onCopyPacketLog = { copyPacketLog() },
                onWatchButton = { viewModel.watchGlassesButton() },
                onToggleBlockMedia = { viewModel.setBlockMediaButtons(it) }
            )

            Spacer(Modifier.height(10.dp))

            // ---------------------------------------------------------- 글로 물어보기
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Text(
                        text = "⌨️ 글로 물어보기",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        text = "말하기 어려울 때 여기에 쓰면 됩니다. 시끄러운 곳이나 음성 인식이 막힐 때 편합니다.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = typedQuestion,
                            onValueChange = { typedQuestion = it },
                            placeholder = { Text("예) 이 메뉴판에서 제일 싼 것 알려줘") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(
                                onSend = {
                                    viewModel.askText(typedQuestion)
                                    typedQuestion = ""
                                }
                            ),
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(6.dp))
                        Button(
                            onClick = {
                                viewModel.askText(typedQuestion)
                                typedQuestion = ""
                            },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.height(48.dp)
                        ) {
                            Text("보내기", fontSize = 13.sp)
                        }
                    }
                }
            }

            Spacer(Modifier.height(6.dp))
            Text(
                text = "안경으로 찍은 사진은 갤러리로 동기화되는 순간 자동 설명이 문장으로 설명해 주고, " +
                    "HeyCyan/Oudmon 계열이나 M88Pro(56ff·57ff·fa00) 안경은 BLE 채널까지 자동으로 잡습니다. " +
                    "안경을 한 번 연결해 두면 전원을 껐다 켜도 알아서 다시 붙습니다.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(10.dp))

            LogPanel(
                log = state.log,
                onClear = viewModel::clearLog,
                onReplay = { entry -> viewModel.replayEntry(entry) },
                modifier = Modifier
                    .height(320.dp)
                    .fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
        }
    }

    if (showBleDiagnostics) {
        AlertDialog(
            onDismissRequest = { showBleDiagnostics = false },
            title = { Text("BLE UUID 진단") },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = "이 목록을 그대로 복사해 피클에게 보내 주시면, 이 안경 펌웨어에 맞는 " +
                            "UUID 로 정확히 연결해 드릴 수 있습니다.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = state.bleDiagnostics.ifBlank {
                            "아직 진단 목록이 없습니다. '🔍 주변 안경 찾기'로 안경에 연결하면 " +
                                "서비스/캐릭터리스틱 UUID 가 자동으로 정리됩니다."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        copyBleDiagnostics()
                        showBleDiagnostics = false
                    }
                ) {
                    Text("📋 복사하고 닫기")
                }
            },
            dismissButton = {
                TextButton(onClick = { showBleDiagnostics = false }) {
                    Text("닫기")
                }
            }
        )
    }
}

// ------------------------------------------------------------------ 공통 조각

@Composable
private fun CollapsibleCard(
    title: String,
    subtitle: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggle() },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(text = title, style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = if (expanded) "접기" else "열기",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            if (expanded) {
                Spacer(Modifier.height(8.dp))
                content()
            }
        }
    }
}

@Composable
private fun SelectChip(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
        modifier = modifier.clickable { onClick() }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                color = if (selected) {
                    MaterialTheme.colorScheme.onPrimary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
        }
    }
}

@Composable
private fun OptionRow(
    label: String,
    value: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(14.dp)
                .background(
                    if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                    CircleShape
                )
        )
        Spacer(Modifier.size(8.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            )
            if (value.isNotBlank() && value != label) {
                Text(
                    text = value,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(vertical = 4.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun SessionBadge(session: SessionState) {
    val (text, color) = when (session) {
        SessionState.IDLE -> "대기" to MaterialTheme.colorScheme.onSurfaceVariant
        SessionState.CONNECTING -> "연결 중" to Color(0xFFF9A825)
        SessionState.LIVE -> "대화 중" to Color(0xFF2E7D32)
        SessionState.ERROR -> "오류" to MaterialTheme.colorScheme.error
    }
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        ) {
            Box(Modifier.size(8.dp).background(color, CircleShape))
            Spacer(Modifier.size(6.dp))
            Text(text, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun StatusCard(
    state: UiState,
    onTryConnectAudio: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    onToggleWakeWord: (Boolean) -> Unit,
    onRestartWake: () -> Unit
) {
    // 오디오(HFP/A2DP)와 BLE 를 따로 보여 준다. BLE 만 붙어 있어도 "연결 안 됨" 으로 보이지 않게.
    val audioReady = state.glassesConnected
    val bleReady = state.bleState == BleState.CONNECTED
    val green = Color(0xFF2E7D32)
    val gray = Color(0xFF9E9E9E)
    val amber = Color(0xFFF9A825)
    val glassValue = when {
        audioReady && bleReady -> "${state.routeLabel} (BLE 연결)"
        audioReady -> state.routeLabel
        bleReady -> "BLE 연결됨 · 오디오 미연결"
        else -> "연결 안 됨"
    }
    val glassDot = when {
        audioReady -> green
        bleReady -> amber
        else -> gray
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp)) {
            StatusLine(
                label = "글래스",
                value = glassValue,
                dotColor = glassDot
            )
            if (!audioReady && bleReady) {
                // 안경은 잡혔지만 말소리가 갈 오디오가 없는 상태: 바로 시도할 수 있게 버튼 제공
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(start = 4.dp, top = 2.dp)
                ) {
                    TextButton(
                        onClick = onTryConnectAudio,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text(
                            text = if (state.audioAttempting) "연결 중…" else "오디오 연결 시도",
                            style = MaterialTheme.typography.labelMedium,
                            color = amber
                        )
                    }
                    Text(
                        text = "·",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    TextButton(
                        onClick = onOpenBluetoothSettings,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text(
                            text = "블루투스 설정",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                if (state.audioLinkNote.isNotBlank()) {
                    Text(
                        text = state.audioLinkNote,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 8.dp, bottom = 2.dp)
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            StatusLine(
                label = "제미나이",
                value = when (state.session) {
                    SessionState.IDLE -> "연결 안 됨"
                    SessionState.CONNECTING -> "연결하는 중…"
                    SessionState.LIVE -> "실시간 대화 중"
                    SessionState.ERROR -> "오류 · 다시 시도하세요"
                },
                dotColor = when (state.session) {
                    SessionState.LIVE -> Color(0xFF2E7D32)
                    SessionState.CONNECTING -> Color(0xFFF9A825)
                    SessionState.ERROR -> MaterialTheme.colorScheme.error
                    SessionState.IDLE -> Color(0xFF9E9E9E)
                }
            )
            Spacer(Modifier.height(6.dp))
            StatusLine(
                label = "오디오",
                value = when {
                    state.usingTts -> "음성 합성 출력 중"
                    state.foregroundService -> "${state.routeLabel} · 백그라운드 실행"
                    else -> state.routeLabel
                },
                dotColor = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.height(6.dp))
            StatusLine(
                label = "마이크",
                value = when {
                    state.session != SessionState.LIVE -> "꺼짐"
                    state.engine == EngineMode.REST -> if (state.listening) "듣는 중" else "대기"
                    state.micMuted -> "음소거"
                    state.micGated -> "🔇 AI 말하는 중 · 잠시 쉼"
                    state.vadSpeaking -> "말하는 중…"
                    state.thinking -> "생각하는 중…"
                    else -> "듣고 있음"
                },
                dotColor = when {
                    state.micGated -> Color(0xFFF9A825)
                    state.vadSpeaking -> Color(0xFF1E88E5)
                    state.session == SessionState.LIVE && !state.micMuted -> Color(0xFF2E7D32)
                    else -> Color(0xFF9E9E9E)
                }
            )
            Spacer(Modifier.height(6.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = "🎙️ 호출어 대기 (\"자비스\")",
                        style = MaterialTheme.typography.labelMedium
                    )
                    Text(
                        text = when {
                            state.session != SessionState.IDLE -> "대화 중에는 호출어를 듣지 않습니다"
                            else -> "상태: ${state.wakeStatusText}"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (state.wakeErrorText.isNotBlank() && state.session == SessionState.IDLE) {
                        Text(
                            text = "마지막 오류: ${state.wakeErrorText}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
                Switch(
                    checked = state.wakeWordEnabled,
                    onCheckedChange = onToggleWakeWord
                )
            }
            if (state.wakeWordEnabled && state.session == SessionState.IDLE) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    TextButton(onClick = onRestartWake) {
                        Text("🎙️ 호출어 다시 켜기", fontSize = 12.sp)
                    }
                    if (state.wakeListening) {
                        Text(
                            "듣고 있습니다",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF2E7D32)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PhotoImportCard(
    state: UiState,
    onImport: () -> Unit,
    onToggleAuto: (Boolean) -> Unit,
    onToggleCustomHotspot: (Boolean) -> Unit,
    onCustomHotspotSsid: (String) -> Unit,
    onCustomHotspotPassword: (String) -> Unit
) {
    // 입력 칸은 접어 둔다 (안 쓰는 사람에게 글자·비밀번호 칸이 늘 보이면 목록이 지저분해진다).
    // 켜져 있거나 이름이 저장돼 있으면 펼친 채로 시작한다.
    var hotspotExpanded by rememberSaveable {
        mutableStateOf(state.useCustomHotspot || state.customHotspotSsid.isNotBlank())
    }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(
                text = "📥 안경 사진 가져오기 (Wi-Fi)",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "안경 안에 저장된 사진을 안경 Wi-Fi 로 직접 받아 갤러리(DCIM/M88글래스)에 넣습니다. " +
                    "안경 버튼으로 찍은 사진이 갤러리에 안 보일 때 이 버튼을 누르면 됩니다.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = onImport,
                enabled = !state.photoImporting,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    if (state.photoImporting) "가져오는 중…" else "📥 지금 안경 사진 가져오기",
                    fontSize = 13.sp
                )
            }
            if (state.photoImportStatus.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = state.photoImportStatus,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "안경 버튼으로 찍으면 자동으로 가져오기",
                        style = MaterialTheme.typography.labelMedium
                    )
                    if (state.wifiPermissionText.isNotBlank()) {
                        Text(
                            state.wifiPermissionText +
                                " — 설정 > 앱 > M88 제미나이 > 권한에서 허용해 주세요",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
                Switch(
                    checked = state.autoImportPhotos,
                    onCheckedChange = onToggleAuto
                )
            }

            Spacer(Modifier.height(8.dp))
            HorizontalDivider()
            Spacer(Modifier.height(4.dp))

            // ------------------------------------------------ 저장한 2.4GHz 핫스팟 직접 지정
            TextButton(
                onClick = { hotspotExpanded = !hotspotExpanded },
                contentPadding = PaddingValues(0.dp)
            ) {
                Text(
                    (if (hotspotExpanded) "▾" else "▸") +
                        " 📶 (예비) 2.4GHz 모바일 핫스팟 직접 지정 — 안경 Wi-Fi 접속이 안 될 때",
                    fontSize = 12.sp
                )
            }
            if (hotspotExpanded) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "내 모바일 핫스팟(2.4GHz) 사용",
                            style = MaterialTheme.typography.labelMedium
                        )
                        Text(
                            if (state.useCustomHotspot && state.customHotspotSsid.isNotBlank()) {
                                "저장됨: ${state.customHotspotSsid} — 임시 핫스팟을 열지 않고 이 핫스팟으로 붙입니다"
                            } else {
                                "끄면 안드로이드 기본 임시 핫스팟을 엽니다 (5GHz 로 열리면 안경이 못 붙습니다)"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = state.useCustomHotspot,
                        onCheckedChange = onToggleCustomHotspot
                    )
                }
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = state.customHotspotSsid,
                    onValueChange = onCustomHotspotSsid,
                    label = { Text("핫스팟 이름(SSID)", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = state.customHotspotPassword,
                    onValueChange = onCustomHotspotPassword,
                    label = { Text("핫스팟 비밀번호", fontSize = 12.sp) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "폰 설정 > 모바일 핫스팟에서 대역을 2.4GHz로 켜 두고 이름·비밀번호를 한 번만 저장하면 " +
                        "안경이 바로 붙습니다.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun StatusLine(label: String, value: String, dotColor: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).background(dotColor, CircleShape))
        Spacer(Modifier.size(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.widthIn(min = 46.dp)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontSize = 13.sp
        )
    }
}

@Composable
private fun ModePicker(current: AssistantMode, onSelect: (AssistantMode) -> Unit) {
    Column {
        val modes = AssistantMode.values()
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            modes.take(2).forEach { mode ->
                ModeChip(
                    mode = mode,
                    selected = mode == current,
                    modifier = Modifier.weight(1f)
                ) { onSelect(mode) }
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            modes.drop(2).forEach { mode ->
                ModeChip(
                    mode = mode,
                    selected = mode == current,
                    modifier = Modifier.weight(1f)
                ) { onSelect(mode) }
            }
        }
        Text(
            text = current.hint,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 5.dp)
        )
    }
}

@Composable
private fun ModeChip(
    mode: AssistantMode,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
        modifier = modifier.clickable { onClick() }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(mode.emoji, fontSize = 16.sp)
            Text(
                text = mode.label,
                style = MaterialTheme.typography.labelMedium,
                color = if (selected) {
                    MaterialTheme.colorScheme.onPrimary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
        }
    }
}

@Composable
private fun VoiceTriggerCard(state: UiState, onToggle: (Boolean) -> Unit) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = "🎙 음성 촬영 트리거",
                    style = MaterialTheme.typography.titleSmall
                )
                Text(
                    text = "'찍어' 라고 말하면 안경으로 한 장 찍어 제미나이가 설명합니다.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(checked = state.voiceTrigger, onCheckedChange = onToggle)
        }
    }
}

@Composable
private fun AutoPhotoCard(
    state: UiState,
    hasPermission: Boolean,
    onToggle: (Boolean) -> Unit,
    onRequestPermission: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = "🕶️ 새 사진 자동 설명",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "안경으로 찍어 갤러리에 들어온 사진을 제미나이가 바로 설명합니다. (기본 켜짐)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = state.autoPhoto, onCheckedChange = onToggle)
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = state.photoPermissionText,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (hasPermission) Color(0xFF2E7D32) else MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f)
                )
                if (!hasPermission) {
                    TextButton(onClick = onRequestPermission) {
                        Text("권한 허용", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun BleCard(
    state: UiState,
    onScan: () -> Unit,
    onStopScan: () -> Unit,
    onConnect: (BleDeviceItem) -> Unit,
    onDisconnect: () -> Unit,
    onBattery: () -> Unit,
    onCapture: () -> Unit,
    onShowDiagnostics: () -> Unit,
    onCopyDiagnostics: () -> Unit,
    onCopyPacketLog: () -> Unit,
    onWatchButton: () -> Unit,
    onToggleBlockMedia: (Boolean) -> Unit
) {
    val connected = state.bleState == BleState.CONNECTED
    val connecting = state.bleState == BleState.CONNECTING
    // M88Pro 는 앱이 셔터를 누를 수 없어 '안경의 최신 사진을 가져와 설명' 으로 동작한다.
    val m88pro = state.bleProfileText.startsWith("M88Pro")

    val dotColor = when (state.bleState) {
        BleState.CONNECTED -> Color(0xFF2E7D32)
        BleState.CONNECTING, BleState.SCANNING -> Color(0xFFF9A825)
        BleState.DISCONNECTED -> Color(0xFF9E9E9E)
        BleState.UNAVAILABLE -> MaterialTheme.colorScheme.error
    }

    val batteryText = when {
        state.bleBattery >= 0 ->
            "🔋 ${state.bleBattery}%" + if (state.bleCharging) " ⚡" else ""

        connected -> "🔋 —"
        else -> ""
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(9.dp).background(dotColor, CircleShape))
                Spacer(Modifier.size(8.dp))
                Text(
                    text = "안경 BLE 연결",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                Text(batteryText, style = MaterialTheme.typography.labelMedium)
            }
            Text(
                text = state.bleStatusText,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (state.blePermissionText.isNotBlank() && state.blePermissionText != "권한 있음") {
                Text(
                    text = state.blePermissionText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            Spacer(Modifier.height(6.dp))
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceVariant
            ) {
                Text(
                    text = state.bleProfileText.ifBlank {
                        "M88 안경 · 연결하면 어떤 UUID 든 자동으로 진단합니다"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }

            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { if (state.bleScanning) onStopScan() else onScan() },
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                ) {
                    Text(
                        text = if (state.bleScanning) "찾는 중… (그만)" else "🔍 주변 안경 찾기",
                        fontSize = 12.sp
                    )
                }
                if (connected || connecting) {
                    OutlinedButton(
                        onClick = onDisconnect,
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp)
                    ) {
                        Text("연결 끊기", fontSize = 12.sp)
                    }
                } else {
                    OutlinedButton(
                        onClick = onBattery,
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp)
                    ) {
                        Text("🔋 배터리", fontSize = 12.sp)
                    }
                }
            }

            if (state.bleDevices.isNotEmpty() && (state.bleScanning || !connected)) {
                Spacer(Modifier.height(8.dp))
                state.bleDevices.forEach { device ->
                    val current = connected && state.bleDeviceName == device.name.ifBlank { device.address }
                    BleDeviceRow(device = device, isCurrent = current) { onConnect(device) }
                }
            }

            if (state.bleScanning && state.bleDevices.isEmpty()) {
                Text(
                    text = "가까운 안경을 찾는 중… 안경을 켜고 잠시 기다려 주세요.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 6.dp)
                )
            }

            Spacer(Modifier.height(10.dp))
            Button(
                onClick = onCapture,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
            ) {
                Text(
                    if (m88pro) "🕶️ 안경 최신 사진 가져와 바로 설명" else "🕶️ 안경으로 바로 찍어 물어보기",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Text(
                text = if (state.bleProtocolSupported) {
                    "대화 중에 누르면 안경 카메라로 한 장 찍어 제미나이가 안경 스피커로 설명합니다."
                } else if (m88pro) {
                    "안경 안에 있는 가장 최근 사진을 와이파이(Wi-Fi)로 가져와 바로 설명합니다. " +
                        "대화를 켜지 않아도 되고, 안경 촬영 버튼을 누를 때도 자동으로 이렇게 동작합니다."
                } else {
                    "명령 채널이 없으면 자동 촬영 대신 위의 '새 사진 자동 설명'을 쓰세요. " +
                        "아래 진단 목록을 보내 주시면 이 안경에 맞춰 드립니다."
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp)
            )

            // ------------------------------------------------ 안경 버튼으로 음악이 재생되는 문제 막기
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "🔇 안경 버튼으로 음악이 재생되지 않게 막기",
                        style = MaterialTheme.typography.labelMedium
                    )
                    Text(
                        text = "안경 버튼(블루투스 재생 키)을 눌러도 삼성 뮤직·유튜브 뮤직이 저절로 재생되지 " +
                            "않게 앱이 가로챕니다. 그 대신 버튼을 누르면 방금 사진을 바로 설명합니다.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = state.blockMediaButtons,
                    onCheckedChange = onToggleBlockMedia
                )
            }

            if (connected) {
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onWatchButton,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                ) {
                    Text("🕶️ 안경 버튼 신호 60초 감시", fontSize = 13.sp)
                }
            }

            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = onShowDiagnostics,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
            ) {
                Text("🔎 BLE UUID 진단 보기", fontSize = 13.sp)
            }

            if (state.bleDiagnostics.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Button(
                    onClick = onCopyDiagnostics,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                    ),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                ) {
                    Text("📋 BLE UUID 진단 복사", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            if (state.blePacketLog.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                OutlinedButton(
                    onClick = onCopyPacketLog,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp)
                ) {
                    Text("📋 수신 패킷 로그 복사 (${state.blePacketLog.lines().size}줄)", fontSize = 13.sp)
                }
            }
        }
    }
}

@Composable
private fun BleDeviceRow(device: BleDeviceItem, isCurrent: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = !isCurrent) { onClick() }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = device.name.ifBlank { "이름 없음" },
                    style = MaterialTheme.typography.bodyMedium
                )
                if (device.likelyGlasses) {
                    Spacer(Modifier.size(6.dp))
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Text(
                            text = "안경?",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                        )
                    }
                }
            }
            Text(
                text = device.address + "  ·  " + device.rssi + " dBm",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Text(
            text = if (isCurrent) "연결됨" else "연결",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary
        )
    }
}

@Composable
private fun LogPanel(
    log: List<LogEntry>,
    onClear: () -> Unit,
    onReplay: (LogEntry) -> Unit,
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState()

    LaunchedEffect(log.size, log.lastOrNull()?.text) {
        if (log.isNotEmpty()) {
            listState.animateScrollToItem(log.size - 1)
        }
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = modifier
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "대화 기록",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f)
                )
                if (log.isNotEmpty()) {
                    TextButton(onClick = onClear) {
                        Text("지우기", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            HorizontalDivider()
            if (log.isEmpty()) {
                Text(
                    text = "대화를 시작하면 말한 내용과 제미나이의 답이 시간과 함께 여기에 남습니다. " +
                        "AI 답변은 '다시 듣기'로 다시 들을 수 있습니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp)
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    items(items = log, key = { it.id }) { entry ->
                        LogRow(entry = entry, onReplay = { onReplay(entry) })
                    }
                }
            }
        }
    }
}

@Composable
private fun LogRow(entry: LogEntry, onReplay: () -> Unit) {
    val isUser = entry.tag == "나"
    val isModel = entry.tag == "제미나이"
    val isError = entry.tag == "오류"

    val bubbleColor = when {
        isUser -> MaterialTheme.colorScheme.primaryContainer
        isModel -> MaterialTheme.colorScheme.surfaceVariant
        isError -> MaterialTheme.colorScheme.errorContainer
        else -> Color.Transparent
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = entry.tag,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (entry.time.isNotBlank()) {
                Spacer(Modifier.size(4.dp))
                Text(
                    text = entry.time,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (bubbleColor == Color.Transparent) {
            Text(
                text = entry.text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 2.dp)
            )
        } else {
            Surface(
                color = bubbleColor,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.widthIn(max = 320.dp)
            ) {
                Text(
                    text = entry.text.ifBlank { "…" } + if (entry.partial) " …" else "",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                )
            }
            if (isModel && entry.replayable && !entry.partial) {
                TextButton(
                    onClick = onReplay,
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        horizontal = 4.dp,
                        vertical = 0.dp
                    )
                ) {
                    Text("🔊 다시 듣기", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

private fun hasPermission(context: Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

private fun micPermissions(): Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
    arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.BLUETOOTH_CONNECT)
} else {
    arrayOf(Manifest.permission.RECORD_AUDIO)
}
