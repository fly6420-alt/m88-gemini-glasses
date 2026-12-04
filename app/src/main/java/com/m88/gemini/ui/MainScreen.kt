package com.m88.gemini.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.m88.gemini.LogEntry
import com.m88.gemini.MainViewModel
import com.m88.gemini.SessionState
import com.m88.gemini.UiState
import com.m88.gemini.AssistantMode
import com.m88.gemini.ble.BleDeviceItem
import com.m88.gemini.ble.BlePermissions
import com.m88.gemini.ble.BleState
import com.m88.gemini.media.PhotoPermissions
import java.io.File

private const val API_KEY_URL = "https://aistudio.google.com/apikey"

@Composable
fun MainScreen(viewModel: MainViewModel) {
    val state = viewModel.state
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val view = LocalView.current

    var showSettings by rememberSaveable { mutableStateOf(false) }
    var keyVisible by rememberSaveable { mutableStateOf(false) }
    var showBleDiagnostics by rememberSaveable { mutableStateOf(false) }
    var pendingCaptureUri by remember { mutableStateOf<Uri?>(null) }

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
            StatusCard(state)
            Spacer(Modifier.height(12.dp))

            // ---------------------------------------------------------- 모드 프리셋
            ModePicker(
                current = state.mode,
                onSelect = { mode -> viewModel.setMode(mode) }
            )
            Spacer(Modifier.height(12.dp))

            // ---------------------------------------------------------- 설정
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
                            text = "설정 · Gemini API 키",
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

                        Spacer(Modifier.height(10.dp))
                        OutlinedTextField(
                            value = state.model,
                            onValueChange = viewModel::onModelChange,
                            label = { Text("모델 이름") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            text = "기본값: gemini-2.5-flash-native-audio-preview-12-2025",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "이 키로 쓸 수 있는 실시간 모델 확인 →",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .clickable { viewModel.findLiveModels() }
                                .padding(top = 4.dp)
                        )

                        Spacer(Modifier.height(6.dp))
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
            val active = state.session == SessionState.LIVE ||
                state.session == SessionState.CONNECTING
            Button(
                onClick = { if (active) viewModel.stopSession() else requestStart() },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (active) {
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
                    text = if (active) "■  대화 종료" else "●  실시간 대화 시작",
                    fontSize = 19.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Spacer(Modifier.height(10.dp))

            // ---------------------------------------------------------- 말 멈추기
            OutlinedButton(
                onClick = { viewModel.stopSpeaking() },
                enabled = state.session == SessionState.LIVE,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            ) {
                Text("🔇 말 멈추기", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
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
                onCopyDiagnostics = { copyBleDiagnostics() }
            )

            Spacer(Modifier.height(10.dp))

            // ---------------------------------------------------------- 휴대폰 카메라 / 갤러리
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { launchCamera() },
                    modifier = Modifier
                        .weight(1f)
                        .height(46.dp)
                ) {
                    Text("📷 지금 화면 물어보기", fontSize = 13.sp)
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
                        .height(46.dp)
                ) {
                    Text("🖼 갤러리 사진", fontSize = 13.sp)
                }
            }

            Spacer(Modifier.height(6.dp))
            Text(
                text = "안경 칩셋은 BK7258(Wheat AI)입니다. 안경으로 찍은 사진은 갤러리로 동기화되는 순간 " +
                    "자동 설명이 문장으로 설명해 주고, HeyCyan/Oudmon 계열 펌웨어라면 위 BLE 카드에서 직접 촬영할 수도 있습니다.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(10.dp))

            LogPanel(
                log = state.log,
                onClear = viewModel::clearLog,
                modifier = Modifier
                    .height(280.dp)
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
                        text = "이 목록을 그대로 복사해 피클에게 보내 주시면, 이 안경(BK7258/Wheat AI)에 맞는 " +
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
private fun StatusCard(state: UiState) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp)) {
            StatusLine(
                label = "글래스",
                value = if (state.glassesConnected) state.routeLabel else "연결 안 됨",
                dotColor = if (state.glassesConnected) Color(0xFF2E7D32) else Color(0xFF9E9E9E)
            )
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
                value = state.routeLabel,
                dotColor = MaterialTheme.colorScheme.primary
            )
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
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AssistantMode.values().forEach { mode ->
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
    onCopyDiagnostics: () -> Unit
) {
    val connected = state.bleState == BleState.CONNECTED
    val connecting = state.bleState == BleState.CONNECTING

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
                    text = "BK7258 (Wheat AI) 안경 · 어떤 UUID든 자동으로 진단합니다",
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
                Text("🕶️ 안경으로 바로 찍어 물어보기", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
            Text(
                text = if (state.bleProtocolSupported) {
                    "대화 중에 누르면 안경 카메라로 한 장 찍어 제미나이가 안경 스피커로 설명합니다."
                } else {
                    "명령 채널이 없으면 자동 촬영 대신 위의 '새 사진 자동 설명'을 쓰세요. " +
                        "아래 진단 목록을 보내 주시면 이 안경에 맞춰 드립니다."
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp)
            )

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
private fun LogPanel(log: List<LogEntry>, onClear: () -> Unit, modifier: Modifier = Modifier) {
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
                    text = "대화를 시작하면 말한 내용과 제미나이의 답이 여기에 나타납니다.",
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
                        LogRow(entry)
                    }
                }
            }
        }
    }
}

@Composable
private fun LogRow(entry: LogEntry) {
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
        Text(
            text = entry.tag,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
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
