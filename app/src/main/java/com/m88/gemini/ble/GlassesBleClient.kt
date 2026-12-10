package com.m88.gemini.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** 주변에서 찾은 BLE 기기 하나 */
data class BleDeviceItem(
    val name: String,
    val address: String,
    val rssi: Int,
    val likelyGlasses: Boolean,
    val advertisedUuids: String
)

enum class BleState { UNAVAILABLE, DISCONNECTED, SCANNING, CONNECTING, CONNECTED }

/** 연결한 안경의 펌웨어 계열 */
enum class GlassesProfile {
    /** 아직 판단하지 못함 / 모르는 장치 */
    UNKNOWN,

    /** HeyCyan / Oudmon 계열 — `de5bf728` + 0xBC 프레임으로 직접 촬영 */
    HEYCYAN,

    /** M88Pro — `56ff`(33f4) / `57ff`(33f6) / `fa00`(ea01) 채널만 있는 펌웨어 */
    M88PRO;

    val label: String
        get() = when (this) {
            UNKNOWN -> "알 수 없는 안경"
            HEYCYAN -> "HeyCyan/Oudmon 계열 (de5bf728)"
            M88PRO -> "M88Pro (56ff · 57ff · fa00)"
        }
}

/**
 * HeyCyan / Oudmon 계열 BLE 안경 클라이언트.
 *
 * - 스캔 → 연결 → GATT 서비스 탐색 → `de5bf72a`(쓰기) / `de5bf729`(알림) 구독
 * - 0xBC 프레임 + CRC16/MODBUS 로 배터리 조회, AI 사진 촬영, 썸네일 수신
 * - 어떤 기기든 연결하면 **모든 서비스/캐릭터리스틱 UUID 와 속성**을 진단 문자열로 만들어 준다.
 *   (BK7258/Wheat AI 처럼 UUID 가 다른 펌웨어를 만났을 때 이 문자열만 복사해 보내면 된다)
 *
 * 콜백은 BLE 스택 스레드에서 호출될 수 있으므로 UI 쪽에서 메인 스레드로 넘긴다.
 */
@SuppressLint("MissingPermission")
class GlassesBleClient(
    private val context: Context,
    private val listener: Listener
) {

    interface Listener {
        fun onScanState(scanning: Boolean)
        fun onDeviceFound(device: BleDeviceItem)
        fun onBleState(state: BleState, message: String)
        fun onBattery(level: Int, charging: Boolean)
        fun onGattMap(text: String)
        fun onProtocolSupported(supported: Boolean)
        fun onProfile(profile: GlassesProfile, summary: String)

        /** 어떤 notify 채널에서 어떤 바이트가 왔는지 (진단 로그용) */
        fun onPacketLog(channel: String, hex: String, note: String)

        /** 안경 버튼/촬영 신호를 받았을 때 */
        fun onGlassesButton(label: String, hex: String)

        /**
         * 안경이 `54 06` 으로 알려 주는 사진 개수.
         * M88Pro 는 촬영 버튼으로 사진이 저장되면 이 값이 1 늘어난다 (실물 로그로 확인).
         */
        fun onPhotoCount(count: Int) {}
        fun onThumbnail(jpeg: ByteArray)
        fun onPhotoFailed(reason: String)
        fun onLog(tag: String, text: String)

        /** M88Pro 가 Wi-Fi 상태(접속 IP)를 알려 왔을 때 */
        fun onWifiState(state: Int, ip: String?) {}
    }

    companion object {
        private const val TAG = "GlassesBleClient"
        private const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"

        /** 자동 재연결 최대 횟수 */
        private const val MAX_RECONNECT = 6

        /** 이름에 이 조각이 들어 있으면 "안경일 가능성 높음" 으로 표시한다. */
        private val GLASSES_HINTS = listOf(
            "m88", "m02", "a02", "m01", "g6", "glass", "glasses", "eyewear", "smart", "wheat"
        )
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()

    /**
     * 지금 스택이 처리 중인 with-response 쓰기의 `onCharacteristicWrite()` 결과를 받는 자리.
     *
     * 2026-12-10 22:17 실기기: `33f3` 로 `54 05`(사진 개수) → `54 13 01`(Wi-Fi 켜기) 를 150ms 간격으로
     * 보냈더니 안드로이드 13+ 스택이 두 번째를 `ERROR_GATT_WRITE_REQUEST_BUSY`(201) 로 즉시 거절해
     * 안경에는 `54 13 01` 이 전혀 닿지 않았다. 이제 쓰기 완료 콜백까지 기다린 뒤 다음 프레임을 보낸다.
     */
    @Volatile
    private var pendingWriteAck: CompletableDeferred<Int>? = null

    /** `gatt.writeCharacteristic()` 를 호출한 뒤 콜백을 기다리는 중인지 — 늦게 오는 다른 쓰기 콜백을 걸러낸다 */
    @Volatile
    private var writeInFlight = false

    private val writeGate = BleWriteGate(
        onRetry = { attempt, status, delayMs ->
            listener.onLog(
                "시스템",
                "33f3 쓰기 재시도 — " + BleWritePolicy.describe(status) +
                    " → ${delayMs}ms 후 ${attempt + 1}번째 시도"
            )
        }
    )

    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    private val adapter get() = bluetoothManager?.adapter

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null

    // ---- M88Pro (56ff / 57ff / fa00) 채널
    private var m88WriteChar: BluetoothGattCharacteristic? = null
    private var rawWriteChar: BluetoothGattCharacteristic? = null
    private var aiWriteChar: BluetoothGattCharacteristic? = null
    private val notifyChannels = LinkedHashMap<String, BluetoothGattCharacteristic>()
    private val subscribeQueue = ArrayDeque<BluetoothGattCharacteristic>()

    /** 진단한 안경의 펌웨어 계열 */
    @Volatile
    var profile: GlassesProfile = GlassesProfile.UNKNOWN
        private set

    /** 이 시각까지는 해석하지 못한 알림이 와도 '버튼일 수 있음' 으로 알린다. */
    @Volatile
    private var buttonWatchUntil = 0L

    /** 같은 설명불가 신호를 연속으로 알리지 않기 위한 시각 */
    @Volatile
    private var lastUnknownNotifyAt = 0L

    private val assembler = GlassesProtocol.PacketAssembler()
    private val foundDevices = LinkedHashMap<String, BleDeviceItem>()

    @Volatile
    private var scanning = false

    @Volatile
    private var servicesDiscovered = false

    @Volatile
    private var discoveryStarted = false

    @Volatile
    private var chunkSize = 20

    private var mtu = 23
    private var connectedName = ""
    private var advertisedUuids = ""
    private var firmwareText = ""

    private var awaitingThumbnail = false
    private var photoJob: Job? = null

    // ---- 자동 재연결
    private var lastAddress: String? = null
    private var lastName: String = ""

    @Volatile
    private var autoReconnect = true

    @Volatile
    private var manualDisconnect = false

    private var reconnectAttempts = 0
    private var reconnectJob: Job? = null

    var diagnosticsText: String = ""
        private set

    val isConnected: Boolean get() =
        gatt != null && (writeChar != null || m88WriteChar != null || rawWriteChar != null)
    val hasCommandChannel: Boolean get() = writeChar != null || m88WriteChar != null || rawWriteChar != null

    // ------------------------------------------------------------ 스캔

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handleResult(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            for (result in results) handleResult(result)
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            listener.onScanState(false)
            listener.onLog("오류", "BLE 스캔 실패 (code=$errorCode)")
        }
    }

    private fun handleResult(result: ScanResult) {
        val device = result.device ?: return
        val record = result.scanRecord
        val name = (record?.deviceName ?: runCatching { device.name }.getOrNull()).orEmpty()
        val uuids = record?.serviceUuids?.joinToString(" ") { it.uuid.toString() }.orEmpty()
        val address = device.address
        val item = BleDeviceItem(
            name = name,
            address = address,
            rssi = result.rssi,
            likelyGlasses = isLikelyGlasses(name),
            advertisedUuids = uuids
        )
        // 이름이 없는 기기는 목록에서 빼서 화면을 깔끔하게 유지한다(단, 이전에 이름이 있었으면 유지).
        if (name.isBlank() && !foundDevices.containsKey(address)) return
        val previous = foundDevices[address]
        if (previous != null && item.name.isBlank()) {
            foundDevices[address] = previous.copy(rssi = result.rssi)
        } else {
            foundDevices[address] = item
        }
        listener.onDeviceFound(foundDevices[address]!!)
    }

    private fun isLikelyGlasses(name: String): Boolean {
        if (name.isBlank()) return false
        val lower = name.lowercase(Locale.KOREA)
        return GLASSES_HINTS.any { lower.contains(it) }
    }

    fun isBluetoothReady(): Boolean = adapter != null && adapter?.isEnabled == true

    fun startScan(): Boolean {
        if (adapter == null) {
            listener.onLog("안내", "이 휴대폰에서 블루투스를 사용할 수 없습니다.")
            return false
        }
        if (adapter?.isEnabled != true) {
            listener.onLog("안내", "블루투스가 꺼져 있습니다. 설정에서 블루투스를 켜 주세요.")
            return false
        }
        if (!hasScanPermission(context)) {
            listener.onLog("안내", "근처 기기(블루투스 검색) 권한이 필요합니다.")
            return false
        }
        if (scanning) return true

        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            listener.onLog("안내", "BLE 스캐너를 열 수 없습니다. 블루투스를 껐다 켜 보세요.")
            return false
        }
        foundDevices.clear()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        return try {
            scanner.startScan(null, settings, scanCallback)
            scanning = true
            listener.onScanState(true)
            listener.onLog("시스템", "주변 안경을 찾는 중… (10초)")
            mainHandler.postDelayed(stopScanRunnable, 10_000L)
            true
        } catch (e: SecurityException) {
            listener.onLog("오류", "블루투스 검색 권한이 없습니다: ${e.message}")
            false
        }
    }

    private val stopScanRunnable = Runnable { stopScan() }

    fun stopScan() {
        mainHandler.removeCallbacks(stopScanRunnable)
        val scanner = runCatching { adapter?.bluetoothLeScanner }.getOrNull()
        if (scanning && scanner != null) {
            try {
                scanner.stopScan(scanCallback)
            } catch (e: SecurityException) {
                // 권한이 도중에 사라진 경우. 무시한다.
            }
        }
        if (scanning) {
            scanning = false
            listener.onScanState(false)
        }
    }

    // ------------------------------------------------------------ 연결

    fun connect(address: String, name: String) {
        manualDisconnect = false
        reconnectAttempts = 0
        cancelReconnect()
        // 재연결 루프가 다시 붙을 대상이므로 먼저 기억해 둔다.
        lastAddress = address
        lastName = name
        connectInternal(address, name)
        // 블루투스가 꺼져 있는 등 바로 붙지 못했으면 계속 기다린다.
        if (gatt == null) scheduleReconnect()
    }

    /** 마지막으로 연결한 안경 주소 (자동 재연결용) */
    val lastConnectedAddress: String? get() = lastAddress
    val lastConnectedName: String get() = lastName

    /** 지금 GATT 링크가 살아 있는지 (연결 완료 후 true) */
    val isLinkUp: Boolean get() = gatt != null && servicesDiscovered

    /** 자동 재연결 켜기/끄기 (설정 화면) */
    fun setAutoReconnect(enabled: Boolean) {
        autoReconnect = enabled
        if (!enabled) cancelReconnect()
    }

    private fun connectInternal(address: String, name: String, autoConnect: Boolean = false) {
        val localAdapter = adapter
        if (localAdapter == null || localAdapter.isEnabled != true) {
            listener.onLog("안내", "블루투스가 꺼져 있습니다. 켜지면 안경에 자동으로 연결합니다 " +
                "(설정에서 블루투스를 켜 주세요).")
            return
        }
        stopScan()
        closeGatt(notify = false)

        lastAddress = address
        lastName = name
        connectedName = name
        advertisedUuids = foundDevices[address]?.advertisedUuids.orEmpty()
        firmwareText = ""
        servicesDiscovered = false
        discoveryStarted = false
        assembler.reset()

        val device: BluetoothDevice = try {
            localAdapter.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            listener.onLog("오류", "주소를 해석할 수 없습니다: $address")
            return
        }

        listener.onBleState(BleState.CONNECTING, "$name 에 연결하는 중…")
        gatt = try {
            device.connectGatt(context, autoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            listener.onLog("오류", "블루투스 연결 권한이 없습니다: ${e.message}")
            null
        }
    }

    fun disconnect(notify: Boolean = true) {
        manualDisconnect = true
        reconnectAttempts = 0
        cancelReconnect()
        closeGatt(notify)
    }

    private fun closeGatt(notify: Boolean) {
        photoJob?.cancel()
        photoJob = null
        awaitingThumbnail = false
        stopScan()

        val old = gatt
        gatt = null
        writeChar = null
        notifyChar = null
        m88WriteChar = null
        rawWriteChar = null
        aiWriteChar = null
        notifyChannels.clear()
        subscribeQueue.clear()
        pendingWriteAck = null
        mainHandler.removeCallbacks(subscribeRunnable)
        profile = GlassesProfile.UNKNOWN
        buttonWatchUntil = 0L
        servicesDiscovered = false
        discoveryStarted = false
        assembler.reset()
        if (old != null) {
            try {
                old.disconnect()
            } catch (e: SecurityException) {
                // 무시
            }
            try {
                old.close()
            } catch (e: SecurityException) {
                // 무시
            }
        }
        if (notify) listener.onBleState(BleState.DISCONNECTED, "연결을 끊었습니다.")
    }

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    listener.onBleState(BleState.CONNECTING, "연결됨 · 서비스 확인 중…")
                    // 더 큰 MTU 로 244바이트 청크를 한 번에 보낼 수 있게 한다.
                    val requested = try {
                        gatt.requestMtu(247)
                    } catch (e: SecurityException) {
                        false
                    }
                    if (!requested) discoverServicesSoon(gatt)
                    else {
                        // MTU 응답이 오지 않는 기기를 위한 안전장치
                        mainHandler.postDelayed({ discoverServicesSoon(gatt) }, 1_800L)
                    }
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    val wasConnected = servicesDiscovered
                    assemblyCleanup()
                    listener.onBleState(
                        BleState.DISCONNECTED,
                        if (wasConnected) {
                            if (autoReconnect && !manualDisconnect) {
                                "안경 연결이 끊어졌습니다. 전원을 다시 켜면 자동으로 연결합니다."
                            } else {
                                "안경 연결이 끊어졌습니다."
                            }
                        } else {
                            "안경에 연결하지 못했습니다 (status=$status)."
                        }
                    )
                    try {
                        gatt.close()
                    } catch (e: SecurityException) {
                        // 무시
                    }
                    this@GlassesBleClient.gatt = null
                    writeChar = null
                    notifyChar = null
                    m88WriteChar = null
                    rawWriteChar = null
                    aiWriteChar = null
                    notifyChannels.clear()
                    subscribeQueue.clear()
                    pendingWriteAck = null
                    mainHandler.removeCallbacks(subscribeRunnable)
                    servicesDiscovered = false
                    discoveryStarted = false

                    // 저절로 끊긴 경우에는 안경이 다시 켜질 때까지 계속 붙어 본다.
                    if (autoReconnect && !manualDisconnect && lastAddress != null) {
                        scheduleReconnect()
                    }
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, newMtu: Int, status: Int) {
            mtu = newMtu
            chunkSize = (newMtu - 3).coerceIn(20, GlassesProtocol.MAX_CHUNK_SIZE)
            listener.onLog("시스템", "BLE MTU $newMtu (한 번에 ${chunkSize}바이트 전송)")
            discoverServicesSoon(gatt)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                discoveryStarted = false
                listener.onLog("오류", "서비스 목록을 받지 못했습니다 (status=$status).")
                return
            }
            servicesDiscovered = true
            mapServices(gatt)
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            // 지금 스택에 넣어 둔 쓰기의 완료만 받는다.
            // (WRITE_NO_RESPONSE 프레임의 콜백이 늦게 와서 다음 프레임의 완료로 읽히는 것을 막는다.)
            if (!writeInFlight) return
            pendingWriteAck?.complete(status)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleIncoming(characteristic.uuid.toString().lowercase(Locale.ROOT), value)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            val value = characteristic.value ?: return
            handleIncoming(characteristic.uuid.toString().lowercase(Locale.ROOT), value)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                readValueArrived(characteristic.uuid, characteristic.value)
            }
            readNextDeviceInfo(gatt)
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) readValueArrived(characteristic.uuid, value)
            readNextDeviceInfo(gatt)
        }
    }

    /**
     * 끊어진 뒤에는 횟수 제한 없이 계속 다시 붙어 본다.
     *
     * 안경 전원을 꺼 두면 시도가 실패하지만, 다시 켜면 다음 시도(최대 10초 안)에서 바로 연결된다.
     * 2초 → 4초 → … 최대 10초 간격으로 무한히 반복하고, 6번째마다 안내 문구를 남긴다.
     */
    private fun scheduleReconnect() {
        if (!autoReconnect || manualDisconnect) return
        val address = lastAddress ?: return
        val name = lastName
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            while (autoReconnect && !manualDisconnect && lastAddress != null && !isLinkUp) {
                reconnectAttempts++
                val waitMs = minOf(2_000L * reconnectAttempts, 10_000L)
                listener.onBleState(
                    BleState.CONNECTING,
                    "안경을 기다리는 중 · ${reconnectAttempts}번째 시도 (${waitMs / 1000}초 간격)"
                )
                if (reconnectAttempts == MAX_RECONNECT) {
                    listener.onLog(
                        "안내",
                        "안경이 아직 켜지지 않은 것 같습니다. 전원을 켜면 자동으로 연결됩니다. " +
                            "(앱을 끄지 말아 주세요)"
                    )
                }
                delay(waitMs)
                if (manualDisconnect || !autoReconnect || lastAddress == null) break
                if (isLinkUp) break
                listener.onLog("시스템", "안경에 다시 연결하는 중… (${reconnectAttempts}번째 시도)")
                // 처음 몇 번은 빠른 직접 연결, 그 뒤로는 전원이 켜질 때까지 기다리는
                // autoConnect(컨트롤러가 광고를 보면 붙는 방식)로 시도한다.
                val useAutoConnect = reconnectAttempts > 3
                connectInternal(address, name, autoConnect = useAutoConnect)

                // 연결되거나 GATT 가 정리될 때까지 잠시 기다린 뒤 다음 시도로 넘어간다.
                val maxWait = if (useAutoConnect) 30_000L else 8_000L
                var waited = 0L
                while (waited < maxWait && !isLinkUp && !manualDisconnect) {
                    delay(500L)
                    waited += 500L
                }
                if (!isLinkUp && gatt != null) {
                    // 응답 없이 매달려 있는 GATT 를 정리하고 다음 시도로.
                    closeGatt(notify = false)
                }
            }
        }
    }

    private fun cancelReconnect() {
        reconnectJob?.cancel()
        reconnectJob = null
    }

    private fun discoverServicesSoon(gatt: BluetoothGatt) {
        if (servicesDiscovered || discoveryStarted) return
        discoveryStarted = true
        try {
            gatt.discoverServices()
        } catch (e: SecurityException) {
            discoveryStarted = false
            listener.onLog("오류", "서비스 탐색 권한이 없습니다.")
        }
    }

    /** GATT 전체를 훑어 진단 문자열을 만들고, 알림 채널을 모두 구독한 뒤 펌웨어별로 연결을 마무리한다. */
    private fun mapServices(gatt: BluetoothGatt) {
        val services = gatt.services
        writeChar = null
        notifyChar = null
        m88WriteChar = null
        rawWriteChar = null
        aiWriteChar = null
        notifyChannels.clear()
        subscribeQueue.clear()

        var hasSerial = false
        var hasMain = false
        var hasRaw = false
        var hasAi = false
        var hasOta = false

        val sb = StringBuilder()
        sb.appendLine("=== M88 안경 BLE GATT 진단 ===")
        sb.appendLine("시각: " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).format(Date()))
        sb.appendLine("이름: " + connectedName.ifBlank { "(이름 없음)" })
        sb.appendLine("MAC: " + gatt.device.address)
        sb.appendLine("MTU: " + mtu)
        sb.appendLine("휴대폰: " + Build.MANUFACTURER + " " + Build.MODEL + " / Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")")
        if (advertisedUuids.isNotBlank()) sb.appendLine("광고 UUID: " + advertisedUuids)
        sb.appendLine()

        for (service in services) {
            val serviceUuid = service.uuid.toString().lowercase(Locale.ROOT)
            when (serviceUuid) {
                GlassesProtocol.SERVICE_SERIAL_PORT -> hasSerial = true
                M88Pro.SERVICE_MAIN -> hasMain = true
                M88Pro.SERVICE_RAW -> hasRaw = true
                M88Pro.SERVICE_AI -> hasAi = true
                M88Pro.SERVICE_OTA -> hasOta = true
            }
            sb.appendLine("서비스 " + service.uuid)
            for (characteristic in service.characteristics) {
                val properties = describeProperties(characteristic)
                val characteristicUuid = characteristic.uuid.toString().lowercase(Locale.ROOT)
                sb.appendLine("  - " + characteristic.uuid + "  [" + properties + "]")
                when (characteristicUuid) {
                    GlassesProtocol.CHAR_SERIAL_WRITE -> writeChar = characteristic
                    GlassesProtocol.CHAR_SERIAL_NOTIFY -> notifyChar = characteristic
                    M88Pro.CHAR_MAIN_WRITE -> m88WriteChar = characteristic
                    M88Pro.CHAR_RAW_WRITE -> rawWriteChar = characteristic
                    M88Pro.CHAR_AI_WRITE -> aiWriteChar = characteristic
                }
                if (isSubscribable(characteristic)) {
                    val vendorChannel = serviceUuid == M88Pro.SERVICE_MAIN ||
                        serviceUuid == M88Pro.SERVICE_RAW ||
                        serviceUuid == M88Pro.SERVICE_AI
                    if (vendorChannel || characteristicUuid == GlassesProtocol.CHAR_SERIAL_NOTIFY) {
                        notifyChannels[characteristicUuid] = characteristic
                    }
                }
            }
        }

        profile = when {
            hasSerial && writeChar != null -> GlassesProfile.HEYCYAN
            hasMain || hasRaw || hasAi -> GlassesProfile.M88PRO
            else -> GlassesProfile.UNKNOWN
        }

        sb.appendLine()
        sb.appendLine("판정: " + profileSummary(profile))
        if (hasOta) {
            sb.appendLine("OTA: Dialog SUOTA(0000fef5) 있음 — 펌웨어 업데이트 전용이라 건드리지 않습니다.")
        }
        if (notifyChannels.isNotEmpty()) {
            sb.appendLine(
                "구독할 알림 채널: " + notifyChannels.keys.joinToString(", ") { it.substring(4, 8) }
            )
        }
        if (firmwareText.isNotBlank()) {
            sb.appendLine("펌웨어: " + firmwareText.replace("\n", " / "))
        }

        diagnosticsText = sb.toString().trimEnd()

        listener.onProtocolSupported(profile == GlassesProfile.HEYCYAN)
        listener.onProfile(profile, profileSummary(profile))
        listener.onGattMap(diagnosticsText)

        if (notifyChannels.isEmpty()) {
            listener.onBleState(BleState.CONNECTED, "$connectedName 연결됨 · 알림 채널 없음")
            return
        }
        // CCCD 쓰기는 BLE 스택에서 한 번에 하나만 처리되므로 300ms 간격으로 차례로 켠다.
        subscribeQueue.addAll(notifyChannels.values)
        mainHandler.post(subscribeRunnable)
    }

    /** 펌웨어 계열 설명 (진단 문자열·화면용) */
    private fun profileSummary(profile: GlassesProfile): String = when (profile) {
        GlassesProfile.HEYCYAN ->
            "HeyCyan/Oudmon 명령 채널(de5bf728) 있음 — BLE 로 직접 촬영을 요청할 수 있습니다."

        GlassesProfile.M88PRO ->
            "M88Pro 펌웨어입니다 (56ff 33f3/33f4 · 57ff 33f5/33f6 · fa00 ea01/ea02). " +
                "안경 버튼을 누르면 33f4/33f6 채널로 신호가 오고, 사진은 휴대폰 갤러리로 들어옵니다."

        GlassesProfile.UNKNOWN ->
            "알려진 명령 채널이 없습니다. 이 목록과 수신 패킷 로그를 복사해 보내 주시면 정확한 UUID 로 맞춰 드립니다."
    }

    /** notify/indicate 속성이 있는지 */
    private fun isSubscribable(characteristic: BluetoothGattCharacteristic): Boolean {
        val properties = characteristic.properties
        return properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 ||
            properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
    }

    /** 알림 채널을 하나씩 구독하고, 다 끝나면 펌웨어별 handshake 로 넘어간다. */
    private val subscribeRunnable = object : Runnable {
        override fun run() {
            val localGatt = gatt
            if (localGatt == null) {
                subscribeQueue.clear()
                return
            }
            val next = subscribeQueue.removeFirstOrNull()
            if (next == null) {
                startHandshake()
                return
            }
            val shortName = next.uuid.toString().lowercase(Locale.ROOT).substring(4, 8)
            val ok = enableNotify(localGatt, next)
            listener.onLog("시스템", "알림 채널 $shortName 구독 " + if (ok) "완료" else "실패")
            mainHandler.postDelayed(this, 300L)
        }
    }

    private fun startHandshake() {
        if (gatt == null) return
        when (profile) {
            GlassesProfile.HEYCYAN -> startHeyCyanHandshake()
            GlassesProfile.M88PRO -> startM88ProHandshake()
            GlassesProfile.UNKNOWN -> listener.onBleState(
                BleState.CONNECTED,
                "$connectedName 연결됨 · 명령 채널 없음"
            )
        }
    }

    private fun startHeyCyanHandshake() {
        if (writeChar == null || notifyChar == null) {
            listener.onBleState(BleState.CONNECTED, "$connectedName 연결됨 · 명령 채널 없음")
            return
        }
        listener.onLog("시스템", "안경 명령 채널에 연결했습니다. 배터리를 확인합니다.")
        listener.onBleState(BleState.CONNECTED, "$connectedName 연결됨")
        reconnectAttempts = 0
        mainHandler.postDelayed({
            sendCommand(GlassesProtocol.CMD_BATTERY, ByteArray(0))
        }, 300L)
        mainHandler.postDelayed({ requestVersion() }, 1_200L)
    }

    private fun startM88ProHandshake() {
        listener.onBleState(BleState.CONNECTED, "$connectedName 연결됨 · M88Pro 모드")
        reconnectAttempts = 0
        if (m88WriteChar == null) {
            listener.onLog("안내", "M88Pro 쓰기 채널(33f3)이 없어 명령을 보낼 수 없습니다.")
            return
        }
        listener.onLog("시스템", "M88Pro 안경과 연결됐습니다. 버튼 신호와 배터리를 확인합니다.")
        mainHandler.postDelayed({ sendM88Frame(M88Pro.buildBindFrame(), "바인딩") }, 200L)
        mainHandler.postDelayed({ sendM88Frame(M88Pro.buildAppIdFrame(), "앱 ID") }, 600L)
        mainHandler.postDelayed({ sendM88Frame(M88Pro.buildTimeSyncFrame(), "시간 동기화") }, 1_000L)
        mainHandler.postDelayed({ sendM88Frame(M88Pro.buildBatteryQuery(), "배터리 조회") }, 1_400L)
        mainHandler.postDelayed({ sendM88Frame(M88Pro.buildDeviceInfoQuery(), "기기 정보") }, 1_800L)
        // 사진 개수 기준값을 먼저 받아 둔다 — 이후 값이 늘어나면 '촬영 버튼' 으로 판단한다.
        mainHandler.postDelayed({ sendM88Frame(M88Wifi.buildFileCountQuery(), "사진 개수 조회") }, 2_000L)
        mainHandler.postDelayed({
            listener.onLog(
                "안내",
                "이제 안경의 촬영 버튼을 눌러 보세요. 신호가 들어오면 바로 알려 드립니다."
            )
            buttonWatchUntil = System.currentTimeMillis() + 120_000L
        }, 2_200L)
    }

    private fun describeProperties(characteristic: BluetoothGattCharacteristic): String {
        val properties = characteristic.properties
        val list = ArrayList<String>(4)
        if (properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) list.add("read")
        if (properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) list.add("write")
        if (properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) list.add("write-no-resp")
        if (properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) list.add("notify")
        if (properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) list.add("indicate")
        if (list.isEmpty()) list.add("props=0x" + Integer.toHexString(properties))
        return list.joinToString(",")
    }

    @Suppress("DEPRECATION")
    private fun enableNotify(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic): Boolean {
        val local = try {
            gatt.setCharacteristicNotification(characteristic, true)
        } catch (e: SecurityException) {
            false
        }
        val cccd = characteristic.getDescriptor(UUID.fromString(CCCD_UUID))
        val written = if (cccd != null) {
            val value = if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            } else {
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeDescriptor(cccd, value) == BluetoothGatt.GATT_SUCCESS
                } else {
                    cccd.value = value
                    gatt.writeDescriptor(cccd)
                }
            } catch (e: SecurityException) {
                false
            }
        } else {
            local
        }
        return local && written
    }

    // ------------------------------------------------------------ 기기 정보 읽기

    private var pendingReads = 0

    private fun requestVersion() {
        pendingReads = 0
        readNextDeviceInfo(gatt ?: return)
    }

    private fun readNextDeviceInfo(gatt: BluetoothGatt) {
        if (pendingReads > 6) return
        val candidates = listOf(
            GlassesProtocol.CHAR_FIRMWARE_REVISION,
            GlassesProtocol.CHAR_HARDWARE_REVISION,
            GlassesProtocol.CHAR_SERIAL_NUMBER
        )
        val target = candidates.getOrNull(pendingReads)
        if (target == null) return
        pendingReads++
        val characteristic = findCharacteristic(gatt, target) ?: run {
            readNextDeviceInfo(gatt)
            return
        }
        try {
            gatt.readCharacteristic(characteristic)
        } catch (e: SecurityException) {
            // 무시
        }
    }

    private fun findCharacteristic(gatt: BluetoothGatt, uuid: String): BluetoothGattCharacteristic? {
        for (service in gatt.services) {
            for (characteristic in service.characteristics) {
                if (characteristic.uuid.toString().equals(uuid, ignoreCase = true)) return characteristic
            }
        }
        return null
    }

    private fun readValueArrived(uuid: UUID, value: ByteArray?) {
        if (value == null) return
        val text = String(value, Charsets.UTF_8).trim { it <= ' ' || it == '\u0000' }
        if (text.isBlank()) return
        val label = when (uuid.toString().lowercase(Locale.ROOT)) {
            GlassesProtocol.CHAR_FIRMWARE_REVISION -> "펌웨어"
            GlassesProtocol.CHAR_HARDWARE_REVISION -> "하드웨어"
            GlassesProtocol.CHAR_SERIAL_NUMBER -> "시리얼"
            else -> null
        } ?: return
        firmwareText = (firmwareText + if (firmwareText.isBlank()) "" else " / ") + "$label=$text"
        listener.onLog("안경", "$label: $text")
        val current = gatt?.let { buildDiagnosticsRefresh(it) }
        if (current != null) {
            diagnosticsText = current
            listener.onGattMap(current)
        }
    }

    private fun buildDiagnosticsRefresh(gatt: BluetoothGatt): String {
        if (diagnosticsText.isBlank()) return diagnosticsText
        val lines = diagnosticsText.lines().filterNot { it.startsWith("펌웨어:") }.toMutableList()
        if (firmwareText.isNotBlank()) lines.add("펌웨어: " + firmwareText)
        return lines.joinToString("\n")
    }

    // ------------------------------------------------------------ 수신 처리

    /** 채널 이름 (로그용) */
    private fun channelLabel(channel: String): String = when (channel) {
        GlassesProtocol.CHAR_SERIAL_NOTIFY -> "de5bf729"
        M88Pro.CHAR_MAIN_NOTIFY -> "33f4"
        M88Pro.CHAR_RAW_NOTIFY -> "33f6"
        M88Pro.CHAR_AI_NOTIFY -> "ea01"
        else -> channel.substring(4, 8)
    }

    /** 어떤 채널에서 어떤 바이트가 왔는지 먼저 기록하고, 채널별로 해석한다. */
    private fun handleIncoming(channel: String, value: ByteArray) {
        if (value.isEmpty()) return
        val hex = M88Pro.hex(value)
        val label = channelLabel(channel)
        listener.onPacketLog(label, hex, "$label ${value.size}B $hex")

        val first = value[0].toInt() and 0xFF
        when {
            channel == GlassesProtocol.CHAR_SERIAL_NOTIFY -> handleHeyCyanChunk(value)
            channel == M88Pro.CHAR_MAIN_NOTIFY || channel == M88Pro.CHAR_RAW_NOTIFY -> {
                if (first == GlassesProtocol.MAGIC) handleHeyCyanChunk(value)
                else handleM88Frame(label, value)
            }

            channel == M88Pro.CHAR_AI_NOTIFY -> handleAiFrame(value)
            first == GlassesProtocol.MAGIC -> handleHeyCyanChunk(value)
            else -> {
                // 알 수 없는 채널이라도 버튼을 기다리는 중이면 촬영 신호일 수 있다고 알린다.
                val now = System.currentTimeMillis()
                if (value.size <= M88Pro.PACKET_SIZE && now < buttonWatchUntil) {
                    buttonWatchUntil = 0L
                    lastUnknownNotifyAt = now
                    listener.onGlassesButton(
                        "해석하지 못한 신호 — 버튼일 수 있음 ($label, " + M88Pro.opcodeName(first) + ")",
                        hex
                    )
                } else {
                    listener.onLog("안경", "기타 알림($label): $hex")
                }
            }
        }
    }

    private fun handleHeyCyanChunk(value: ByteArray) {
        val packets = assembler.feed(value)
        for (packet in packets) handlePacket(packet)
    }

    /** M88Pro 메인/RAW 채널(20바이트 프레임) 처리 */
    private fun handleM88Frame(label: String, value: ByteArray) {
        // 사진 전송용 Wi-Fi 상태(`54 04`)는 버튼/배터리와 별도로 먼저 알린다.
        val wifi = M88Wifi.parseWifiState(value)
        if (wifi != null) {
            listener.onWifiState(wifi.state, wifi.ip)
            return
        }
        val fileCount = M88Wifi.parseFileCount(value)
        if (fileCount != null) {
            // M88Pro 는 촬영 버튼으로 사진이 저장되면 `54 06 <n>` 의 n 이 1 늘어난다.
            listener.onPhotoCount(fileCount)
            return
        }
        // 나머지 `54 xx`(Wi-Fi 상태 0x12/0x13 에코 등)는 상태 알림이다 — 버튼으로 오인하지 않는다.
        if ((value[0].toInt() and 0xFF) == M88Wifi.CMD) {
            M88Wifi.describeAux(value)?.let { listener.onLog("안경", it) }
            return
        }

        when (val event = M88Pro.parseEvent(value)) {
            is M88Pro.Event.Battery -> listener.onBattery(event.level, false)

            is M88Pro.Event.DeviceInfo -> {
                val text = "M88Pro=" + event.text
                if (!firmwareText.contains(text)) {
                    firmwareText = (firmwareText + if (firmwareText.isBlank()) "" else " / ") + text
                }
                listener.onLog("안경", "기기 정보: " + event.text)
                val current = gatt?.let { buildDiagnosticsRefresh(it) }
                if (current != null) {
                    diagnosticsText = current
                    listener.onGattMap(current)
                }
            }

            is M88Pro.Event.Button -> {
                buttonWatchUntil = 0L
                listener.onGlassesButton(event.label, M88Pro.hex(event.raw))
            }

            is M88Pro.Event.Ack -> Unit

            is M88Pro.Event.Unknown -> {
                val hex = M88Pro.hex(event.raw)
                val now = System.currentTimeMillis()
                if (System.currentTimeMillis() < buttonWatchUntil) {
                    buttonWatchUntil = 0L
                    lastUnknownNotifyAt = now
                    listener.onGlassesButton(
                        "해석하지 못한 신호 — 버튼일 수 있음 (" + M88Pro.opcodeName(event.opcode) + ")",
                        hex
                    )
                } else if (now - lastUnknownNotifyAt > 10_000L) {
                    // 버튼을 누를 때만 오는 종류의 알림일 수 있으므로 잡아서 알려 준다.
                    lastUnknownNotifyAt = now
                    listener.onGlassesButton(
                        "알 수 없는 신호 — 버튼일 수 있음 (" + M88Pro.opcodeName(event.opcode) + ")",
                        hex
                    )
                } else {
                    listener.onLog("안경", "$label 해석하지 못한 알림: $hex")
                }
            }
        }
    }

    /** `0000fa00` AI 채널 응답 */
    private fun handleAiFrame(value: ByteArray) {
        // 카메라(AI) 채널로 촬영 버튼 신호를 보내는 펌웨어도 있다 — 먼저 버튼 이벤트인지 본다.
        if (value.size <= M88Pro.PACKET_SIZE) {
            val event = M88Pro.parseEvent(value)
            if (event is M88Pro.Event.Button) {
                buttonWatchUntil = 0L
                listener.onGlassesButton(event.label, M88Pro.hex(event.raw))
                return
            }
        }

        val frame = M88Pro.parseAiFrame(value)
        if (frame == null) {
            val now = System.currentTimeMillis()
            if (now < buttonWatchUntil) {
                // 방금 버튼을 눌렀다고 보고 있을 때의 신호는 촬영 신호일 가능성이 높다.
                buttonWatchUntil = 0L
                lastUnknownNotifyAt = now
                listener.onGlassesButton(
                    "카메라 채널 신호 — 촬영 버튼일 수 있음",
                    M88Pro.hex(value)
                )
            } else {
                listener.onLog("안경", "AI 채널 알림(${value.size}B): " + M88Pro.hex(value))
            }
            return
        }
        listener.onLog("안경", "AI 채널 응답: " + frame.describe())
    }

    /** 들어오는 알림을 정해진 시간동안 '버튼일 수 있음' 으로 감시한다. */
    fun watchForButton(seconds: Int = 60) {
        buttonWatchUntil = System.currentTimeMillis() + seconds * 1000L
    }

    private fun handlePacket(packet: GlassesProtocol.Packet) {
        when (packet.cmd) {
            GlassesProtocol.CMD_BATTERY -> {
                if (packet.payload.isNotEmpty()) {
                    val level = packet.payload[0].toInt() and 0xFF
                    val charging = packet.payload.size > 1 && (packet.payload[1].toInt() and 0xFF) != 0
                    listener.onBattery(level, charging)
                }
            }

            GlassesProtocol.CMD_DATA_REPORTING -> {
                listener.onLog("안경", "상태 알림 0x73: " + packet.payloadHex())
                // 사진이 준비되었다는 알림이면 썸네일을 요청한다.
                if (isPhotoReady(packet.payload)) requestThumbnail()
            }

            GlassesProtocol.CMD_PICTURE_THUMBNAILS -> {
                val jpeg = GlassesProtocol.extractJpeg(packet.payload)
                if (jpeg != null && jpeg.size > 512) {
                    awaitingThumbnail = false
                    photoJob?.cancel()
                    photoJob = null
                    listener.onThumbnail(jpeg)
                } else {
                    awaitingThumbnail = false
                    listener.onPhotoFailed("썸네일에서 JPEG 를 찾지 못했습니다 (payload ${packet.payload.size}바이트).")
                }
            }

            GlassesProtocol.CMD_GLASSES_CONTROL -> {
                listener.onLog("안경", "제어 응답 0x41: " + packet.payloadHex())
            }

            GlassesProtocol.CMD_DEVICE_INFO -> {
                val text = String(packet.payload, Charsets.UTF_8).trim { it <= ' ' || it == '\u0000' }
                if (text.isNotBlank()) listener.onLog("안경", "기기 정보: $text")
            }

            else -> listener.onLog("안경", "수신 0x%02X: %s".format(packet.cmd, packet.payloadHex()))
        }
    }

    private fun isPhotoReady(payload: ByteArray): Boolean {
        // 관측된 AI 사진 완료 알림: 02 00 / 02 00 0c 01 00
        if (payload.isEmpty()) return true
        return (payload[0].toInt() and 0xFF) == 0x02
    }

    // ------------------------------------------------------------ 명령 보내기

    fun sendCommand(cmd: Int, payload: ByteArray) {
        val localGatt = gatt
        val localWrite = writeChar
        if (localGatt == null || localWrite == null) {
            listener.onLog("안내", "안경 명령 채널이 없습니다. BLE UUID 진단을 복사해 보내 주세요.")
            return
        }
        val packet = GlassesProtocol.buildPacket(cmd, payload)
        scope.launch {
            writeMutex.withLock {
                var index = 0
                while (index < packet.size) {
                    val end = minOf(index + chunkSize, packet.size)
                    val chunk = packet.copyOfRange(index, end)
                    val ok = writeChunk(localGatt, localWrite, chunk)
                    if (!ok) {
                        listener.onLog("오류", "명령 전송에 실패했습니다 (cmd 0x%02X, ${index}/${packet.size}바이트).".format(cmd))
                        return@withLock
                    }
                    index = end
                    delay(12)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun writeChunk(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        chunk: ByteArray
    ): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(
                    characteristic,
                    chunk,
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                ) == BluetoothGatt.GATT_SUCCESS
            } else {
                characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                characteristic.value = chunk
                gatt.writeCharacteristic(characteristic)
            }
        } catch (e: SecurityException) {
            false
        }
    }

    /** M88Pro 메인 채널(33f3)로 20바이트 프레임을 보낸다. */
    fun sendM88Frame(frame: ByteArray, label: String = "명령") {
        val localGatt = gatt
        val target = m88WriteChar
        if (localGatt == null || target == null) {
            listener.onLog("안내", "M88Pro 명령 채널(33f3)이 없습니다. BLE 진단을 확인해 주세요.")
            return
        }
        scope.launch {
            writeMutex.withLock {
                when (val outcome = writeChunkAuto(localGatt, target, frame)) {
                    is WriteOutcome.Ok -> listener.onLog(
                        "시스템",
                        "$label 전송 완료 (" + M88Pro.hex(frame) + ")"
                    )

                    is WriteOutcome.Failed -> listener.onLog(
                        "오류",
                        "$label 전송 실패 — " + outcome.describe() + " (" + M88Pro.hex(frame) + ")"
                    )
                }
            }
        }
    }

    /**
     * M88Pro 명령을 여러 개 순서대로 보낸다 (Wi-Fi SSID·비밀번호는 17바이트씩 여러 프레임).
     *
     * with-response 프레임은 안경의 `onCharacteristicWrite()` 완료를 기다린 뒤 다음 프레임을 보낸다.
     * (v2.3.7 까지는 고정 [gapMs] 만큼만 쉬었는데, 안드로이드 13+ 스택이 BUSY(201) 로 즉시 거절해
     * `54 13 01` 같은 명령이 통째로 사라졌다.) [gapMs] 는 완료를 받은 뒤에 더 두는 여유 시간이다.
     *
     * @return 모든 프레임이 실제로 전송됐으면 true.
     */
    suspend fun sendM88Commands(
        frames: List<Pair<ByteArray, String>>,
        withResponse: Boolean = true,
        gapMs: Long = 120L
    ): Boolean {
        val localGatt = gatt
        val target = m88WriteChar
        if (localGatt == null || target == null) {
            listener.onLog("안내", "M88Pro 명령 채널(33f3)이 없어 보낼 수 없습니다.")
            return false
        }
        return writeMutex.withLock {
            for ((frame, label) in frames) {
                when (val outcome = writeChunkAuto(localGatt, target, frame, withResponse)) {
                    is WriteOutcome.Ok -> {
                        // 실제로 나간 프레임만 '보냄' 으로 기록한다 (v2.3.7 은 실패해도 보냄으로 남았다).
                        listener.onPacketLog(
                            "33f3→",
                            M88Pro.hex(frame),
                            "$label 보냄" + if (outcome.awaited) " (안경 확인)" else ""
                        )
                    }

                    is WriteOutcome.Failed -> {
                        listener.onPacketLog(
                            "33f3→",
                            M88Pro.hex(frame),
                            "$label 실패 — " + outcome.describe()
                        )
                        listener.onLog(
                            "오류",
                            "$label 전송 실패 — " + outcome.describe() +
                                ". 안경 연결을 확인해 주세요."
                        )
                        return@withLock false
                    }
                }
                if (gapMs > 0) delay(gapMs)
            }
            true
        }
    }

    /** M88Pro 펌웨어인지 (사진 전송 명령을 쓸 수 있는지) */
    fun isM88Pro(): Boolean = profile == GlassesProfile.M88PRO

    /**
     * 쓰기 속성에 맞춰 WRITE_NO_RESPONSE / WRITE(with response) 를 골라 쓴다.
     *
     * with-response 는 `onCharacteristicWrite()` 콜백까지 기다리고, BUSY(201) 로 즉시 거절되면
     * 짧게 쉬었다가 최대 4회까지 다시 시도한다 ([BleWriteGate]).
     */
    @Suppress("DEPRECATION")
    private suspend fun writeChunkAuto(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        chunk: ByteArray,
        preferResponse: Boolean = false
    ): WriteOutcome {
        val properties = characteristic.properties
        val supportsResponse = properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0
        val supportsNoResponse =
            properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
        val withResponse = when {
            preferResponse && supportsResponse -> true
            supportsNoResponse -> false
            else -> supportsResponse
        }
        val writeType = if (withResponse) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        // 콜백이 먼저 올 수도 있으므로 쓰기를 넣기 전에 결과를 받을 자리를 마련해 둔다.
        val ack = if (withResponse) CompletableDeferred<Int>() else null
        if (ack != null) pendingWriteAck = ack
        try {
            return writeGate.write(
                withResponse = withResponse,
                begin = { startWrite(gatt, characteristic, chunk, writeType) },
                awaitAck = { timeoutMs -> ack?.let { withTimeoutOrNull(timeoutMs) { it.await() } } }
            )
        } finally {
            writeInFlight = false
            if (ack != null && pendingWriteAck === ack) pendingWriteAck = null
        }
    }

    /** `gatt.writeCharacteristic()` 한 번. 즉시 거절되면 상태 코드를 그대로 돌려준다. */
    @Suppress("DEPRECATION")
    private fun startWrite(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        chunk: ByteArray,
        writeType: Int
    ): WriteStart {
        return try {
            writeInFlight = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val status = gatt.writeCharacteristic(characteristic, chunk, writeType)
                if (status == BluetoothGatt.GATT_SUCCESS) WriteStart.Queued
                else WriteStart.Rejected(status)
            } else {
                characteristic.writeType = writeType
                characteristic.value = chunk
                // 안드로이드 13 이전 API 는 성공/실패만 알려 준다.
                if (gatt.writeCharacteristic(characteristic)) WriteStart.Queued
                else WriteStart.Rejected(BleWritePolicy.STATUS_WRITE_REJECTED)
            }
        } catch (e: SecurityException) {
            WriteStart.Rejected(BleWritePolicy.STATUS_WRITE_REJECTED)
        }
    }

    /** 배터리 % 조회 (HeyCyan: cmd 0x42 / M88Pro: opcode 0x0B) */
    fun queryBattery() {
        when (profile) {
            GlassesProfile.M88PRO -> sendM88Frame(M88Pro.buildBatteryQuery(), "배터리 조회")
            else -> sendCommand(GlassesProtocol.CMD_BATTERY, ByteArray(0))
        }
    }

    /** 일반 사진 촬영 (cmd 0x41, `02 01 01`) — 썸네일은 오지 않는다. */
    fun takePhoto() {
        if (profile == GlassesProfile.M88PRO) {
            listener.onPhotoFailed(
                "M88Pro 안경은 휴대폰에서 촬영을 시작할 수 없습니다. 안경의 촬영 버튼을 직접 눌러 주세요."
            )
            return
        }
        listener.onLog("시스템", "안경에 사진 촬영을 요청했습니다.")
        sendCommand(GlassesProtocol.CMD_GLASSES_CONTROL, GlassesProtocol.PAYLOAD_TAKE_PHOTO)
    }

    /** AI 사진 촬영 후 썸네일(JPEG) 수신. 결과는 [Listener.onThumbnail] 로 온다. */
    fun captureAiPhoto(timeoutMs: Long = 15_000L) {
        if (profile == GlassesProfile.M88PRO) {
            listener.onPhotoFailed(
                "M88Pro 안경은 앱에서 촬영을 시작할 수 없습니다. 안경의 촬영 버튼을 직접 누르면 " +
                    "사진이 갤러리로 들어오고 앱이 바로 설명해 줍니다."
            )
            return
        }
        if (gatt == null || writeChar == null) {
            listener.onPhotoFailed("안경 명령 채널이 없어 BLE 로 직접 찍을 수 없습니다.")
            return
        }
        awaitingThumbnail = false
        listener.onLog("시스템", "안경에 AI 사진 촬영을 요청했습니다…")
        sendCommand(GlassesProtocol.CMD_GLASSES_CONTROL, GlassesProtocol.PAYLOAD_AI_PHOTO)

        photoJob?.cancel()
        photoJob = scope.launch {
            delay(1_200L)
            requestThumbnail()
            delay((timeoutMs - 1_200L).coerceAtLeast(1_000L))
            if (awaitingThumbnail) {
                awaitingThumbnail = false
                listener.onPhotoFailed("안경에서 사진이 오지 않았습니다(응답 시간 초과).")
            }
        }
    }

    private fun requestThumbnail() {
        if (awaitingThumbnail) return
        awaitingThumbnail = true
        listener.onLog("시스템", "사진 썸네일을 요청하는 중…")
        sendCommand(GlassesProtocol.CMD_PICTURE_THUMBNAILS, ByteArray(0))
    }

    /** 기기 찾기(삑) */
    fun findDevice() {
        sendCommand(GlassesProtocol.CMD_GLASSES_CONTROL, GlassesProtocol.PAYLOAD_FIND_DEVICE)
    }

    private fun assemblyCleanup() {
        assembler.reset()
        awaitingThumbnail = false
        photoJob?.cancel()
        photoJob = null
    }

    fun close() {
        manualDisconnect = true
        cancelReconnect()
        mainHandler.removeCallbacks(stopScanRunnable)
        closeGatt(notify = false)
    }
}

/** Android 12+ 는 BLUETOOTH_SCAN, 그 이전은 위치 권한으로 BLE 검색을 한다. */
object BlePermissions {

    fun scanPermissions(): Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.BLUETOOTH, Manifest.permission.BLUETOOTH_ADMIN)
    }

    fun hasScan(context: Context): Boolean = hasScanPermission(context)

    fun hasAll(context: Context): Boolean = scanPermissions().all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

    fun missingText(context: Context): String {
        val missing = scanPermissions().filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) return "권한 있음"
        return "권한 필요: " + missing.joinToString(", ") { it.substringAfterLast('.') }
    }
}

private fun hasScanPermission(context: Context): Boolean {
    val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Manifest.permission.BLUETOOTH_SCAN
    } else {
        Manifest.permission.ACCESS_FINE_LOCATION
    }
    return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}
