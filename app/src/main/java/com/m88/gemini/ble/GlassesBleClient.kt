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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
        fun onThumbnail(jpeg: ByteArray)
        fun onPhotoFailed(reason: String)
        fun onLog(tag: String, text: String)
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

    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    private val adapter get() = bluetoothManager?.adapter

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null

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

    val isConnected: Boolean get() = gatt != null && writeChar != null
    val hasCommandChannel: Boolean get() = writeChar != null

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
        connectInternal(address, name)
    }

    /** 자동 재연결 켜기/끄기 (설정 화면) */
    fun setAutoReconnect(enabled: Boolean) {
        autoReconnect = enabled
        if (!enabled) cancelReconnect()
    }

    private fun connectInternal(address: String, name: String) {
        val localAdapter = adapter
        if (localAdapter == null || localAdapter.isEnabled != true) {
            listener.onLog("안내", "블루투스가 꺼져 있습니다.")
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
            device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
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
                        if (wasConnected) "안경 연결이 끊어졌습니다." else "안경에 연결하지 못했습니다 (status=$status)."
                    )
                    try {
                        gatt.close()
                    } catch (e: SecurityException) {
                        // 무시
                    }
                    this@GlassesBleClient.gatt = null
                    writeChar = null
                    notifyChar = null
                    servicesDiscovered = false
                    discoveryStarted = false

                    // 저절로 끊긴 경우에는 스스로 다시 붙어 본다.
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
            servicesDiscovered = true
            if (status != BluetoothGatt.GATT_SUCCESS) {
                discoveryStarted = false
                listener.onLog("오류", "서비스 목록을 받지 못했습니다 (status=$status).")
                return
            }
            mapServices(gatt)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleIncoming(value)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            val value = characteristic.value ?: return
            handleIncoming(value)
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

    /** 끊어진 뒤 스스로 다시 붙어 본다. (2초 → 4초 → … 최대 20초 간격, 6회) */
    private fun scheduleReconnect() {
        val address = lastAddress ?: return
        val name = lastName
        if (reconnectAttempts >= MAX_RECONNECT) {
            listener.onLog(
                "안내",
                "안경 자동 재연결을 $MAX_RECONNECT 회 시도했지만 실패했습니다. '주변 안경 찾기'로 다시 연결해 주세요."
            )
            return
        }
        reconnectAttempts++
        val waitMs = minOf(2_000L * reconnectAttempts, 20_000L)
        listener.onBleState(
            BleState.CONNECTING,
            "안경 재연결 시도 ${reconnectAttempts}/$MAX_RECONNECT · ${waitMs / 1000}초 뒤"
        )
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(waitMs)
            if (manualDisconnect || lastAddress == null) return@launch
            listener.onLog("시스템", "안경에 다시 연결하는 중… (${reconnectAttempts}/$MAX_RECONNECT)")
            connectInternal(address, name)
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

    /** GATT 전체를 훑어 진단 문자열을 만들고, 명령 채널을 찾아 알림을 구독한다. */
    private fun mapServices(gatt: BluetoothGatt) {
        val services = gatt.services
        writeChar = null
        notifyChar = null

        val sb = StringBuilder()
        sb.appendLine("=== M88 안경 BLE GATT 진단 ===")
        sb.appendLine("시각: " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).format(Date()))
        sb.appendLine("이름: " + connectedName.ifBlank { "(이름 없음)" })
        sb.appendLine("MAC: " + gatt.device.address)
        sb.appendLine("MTU: " + mtu)
        sb.appendLine("휴대폰: " + Build.MANUFACTURER + " " + Build.MODEL + " / Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")")
        if (advertisedUuids.isNotBlank()) sb.appendLine("광고 UUID: " + advertisedUuids)
        sb.appendLine()

        var foundSerial = false
        for (service in services) {
            val serviceUuid = service.uuid.toString().lowercase(Locale.ROOT)
            if (serviceUuid == GlassesProtocol.SERVICE_SERIAL_PORT) foundSerial = true
            sb.appendLine("서비스 " + service.uuid)
            for (characteristic in service.characteristics) {
                val properties = describeProperties(characteristic)
                sb.appendLine("  - " + characteristic.uuid + "  [" + properties + "]")
                when (characteristic.uuid.toString().lowercase(Locale.ROOT)) {
                    GlassesProtocol.CHAR_SERIAL_WRITE -> writeChar = characteristic
                    GlassesProtocol.CHAR_SERIAL_NOTIFY -> notifyChar = characteristic
                }
            }
        }

        sb.appendLine()
        sb.appendLine("판정: " + if (foundSerial && writeChar != null) {
            "HeyCyan/Oudmon 명령 채널(de5bf728) 있음 — BLE 직접 촬영을 사용할 수 있습니다."
        } else {
            "HeyCyan/Oudmon 명령 채널(de5bf728) 없음 — BK7258/Wheat AI 펌웨어일 가능성이 큽니다. " +
                "이 목록을 복사해 보내 주시면 정확한 UUID 로 맞춰 드립니다."
        })
        if (firmwareText.isNotBlank()) {
            sb.appendLine("펌웨어: " + firmwareText.replace("\n", " / "))
        }

        diagnosticsText = sb.toString().trimEnd()

        listener.onProtocolSupported(foundSerial && writeChar != null)
        listener.onGattMap(diagnosticsText)

        val notifiable = notifyChar
        if (writeChar != null && notifiable != null) {
            val ok = enableNotify(gatt, notifiable)
            listener.onLog(
                "시스템",
                if (ok) "안경 명령 채널에 연결했습니다. 배터리를 확인합니다."
                else "명령 채널은 찾았지만 알림 구독에 실패했습니다."
            )
            if (ok) {
                listener.onBleState(BleState.CONNECTED, "$connectedName 연결됨")
                reconnectAttempts = 0
                // 알림 구독(CCCD 쓰기)이 끝난 뒤에 명령을 보낸다.
                mainHandler.postDelayed({
                    sendCommand(GlassesProtocol.CMD_BATTERY, ByteArray(0))
                }, 400L)
                mainHandler.postDelayed({ requestVersion() }, 1_200L)
            } else {
                listener.onBleState(BleState.CONNECTED, "$connectedName 연결됨(알림 없음)")
            }
        } else {
            listener.onBleState(
                BleState.CONNECTED,
                "$connectedName 연결됨 · 명령 채널 없음(BK7258 추정)"
            )
        }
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

    private fun handleIncoming(value: ByteArray) {
        val packets = assembler.feed(value)
        for (packet in packets) handlePacket(packet)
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

    /** 배터리 % 조회 (cmd 0x42) */
    fun queryBattery() {
        sendCommand(GlassesProtocol.CMD_BATTERY, ByteArray(0))
    }

    /** 일반 사진 촬영 (cmd 0x41, `02 01 01`) — 썸네일은 오지 않는다. */
    fun takePhoto() {
        listener.onLog("시스템", "안경에 사진 촬영을 요청했습니다.")
        sendCommand(GlassesProtocol.CMD_GLASSES_CONTROL, GlassesProtocol.PAYLOAD_TAKE_PHOTO)
    }

    /** AI 사진 촬영 후 썸네일(JPEG) 수신. 결과는 [Listener.onThumbnail] 로 온다. */
    fun captureAiPhoto(timeoutMs: Long = 15_000L) {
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
