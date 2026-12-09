package com.m88.gemini.audio

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * 안경의 **블루투스 오디오(HFP/A2DP)** 연결을 앱에서 한 번 더 밀어 주는 도우미.
 *
 * 안경은 보통 BLE(설정·사진)와 클래식 블루투스 오디오(HFP 통화 + A2DP 미디어)를 따로 맺는다.
 * BLE 만 붙어 있고 오디오가 안 붙어 있으면 앱 화면에는 "연결 안 됨" 으로 보이고
 * 말소리도 안경으로 가지 않는다. 그래서
 *
 *  - 안경 전원이 켜져 ACL 이 붙거나, 폰 블루투스가 켜지거나, BLE 로 안경에 붙는 순간
 *  - 페어링된 안경을 찾아 `BluetoothHeadset` / `BluetoothA2dp` 의 `connect(device)` 를 호출해
 *    오디오 연결을 요청한다.
 *
 * `connect()` 는 Android SDK 에 공개되지 않은 메서드라 리플렉션으로 부른다. Android 12+ 일부
 * 기기에서는 BLUETOOTH_PRIVILEGED 권한이 없어 SecurityException 이 날 수 있으므로,
 * 어떤 경우에도 크래시 없이 결과만 돌려주고 UI 가 "블루투스 설정 열기" 로 안내한다.
 *
 * 권한: Android 12(API 31)+ 에서는 `BLUETOOTH_CONNECT` 가 있어야 동작한다.
 */
@SuppressLint("MissingPermission")
class GlassesAudioLink(
    private val context: Context,
    private val onEvent: (Event) -> Unit
) {

    /** 연결 시도 결과 — UI 문구를 고르는 데 쓴다. */
    enum class Result {
        /** 이미 오디오(HFP 또는 A2DP)가 붙어 있다 */
        ALREADY_CONNECTED,

        /** 프로파일 프록시가 준비되지 않아 요청을 대기시켰다 */
        WAITING_PROXY,

        /** 연결 요청은 보냈다 (곧 붙는지는 기기·안경에 달림) */
        REQUESTED,

        /** 폰에 아직 페어링되어 있지 않다 (설정에서 한 번 페어링 필요) */
        NOT_BONDED,

        /** 페어링 창을 띄웠다 (사용자가 확인해야 함) */
        BONDING,

        /** 근처 기기(BLUETOOTH_CONNECT) 권한 없음 */
        NO_PERMISSION,

        /** 폰 블루투스가 꺼져 있음 */
        ADAPTER_OFF,

        /** 이 폰에서 블루투스를 쓸 수 없음 */
        NO_ADAPTER,

        /** 안드로이드 보안 정책(비공개 API/권한)으로 앱이 직접 연결할 수 없음 */
        BLOCKED,

        /** 요청이 거절되었거나 알 수 없는 실패 */
        FAILED
    }

    /** 브로드캐스트·프로파일에서 올라오는 사건 */
    sealed class Event {
        data class AclConnected(val address: String, val name: String) : Event()
        data class AclDisconnected(val address: String) : Event()
        object AdapterOn : Event()
        object AdapterOff : Event()
        data class BondChanged(val address: String, val state: Int) : Event()
    }

    private data class Request(val address: String, val name: String)

    private val manager: BluetoothManager? =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? = manager?.adapter

    private var headsetProxy: BluetoothHeadset? = null
    private var a2dpProxy: BluetoothA2dp? = null
    private var proxyRequested = false
    private var pending: Request? = null
    private var receiverRegistered = false

    // ------------------------------------------------------------ 프로파일 프록시

    private val serviceListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            when (profile) {
                BluetoothProfile.HEADSET -> headsetProxy = proxy as? BluetoothHeadset
                BluetoothProfile.A2DP -> a2dpProxy = proxy as? BluetoothA2dp
            }
            val request = pending
            if (request != null && (headsetProxy != null || a2dpProxy != null)) {
                pending = null
                runCatching { connectNow(request) }
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            when (profile) {
                BluetoothProfile.HEADSET -> headsetProxy = null
                BluetoothProfile.A2DP -> a2dpProxy = null
            }
        }
    }

    // ------------------------------------------------------------ 브로드캐스트

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent == null) return
            when (intent.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    val device = intent.bluetoothDevice() ?: return
                    onEvent(Event.AclConnected(device.address, deviceName(device)))
                }

                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    val device = intent.bluetoothDevice() ?: return
                    onEvent(Event.AclDisconnected(device.address))
                }

                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                        BluetoothAdapter.STATE_ON -> onEvent(Event.AdapterOn)
                        BluetoothAdapter.STATE_OFF -> onEvent(Event.AdapterOff)
                    }
                }

                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val device = intent.bluetoothDevice() ?: return
                    val bondState = intent.getIntExtra(
                        BluetoothDevice.EXTRA_BOND_STATE,
                        BluetoothDevice.BOND_NONE
                    )
                    onEvent(Event.BondChanged(device.address, bondState))
                }
            }
        }
    }

    // ------------------------------------------------------------ 공개 API

    /** 권한이 있으면 블루투스 방송 수신과 프로파일 프록시 준비를 시작한다. 여러 번 불러도 안전. */
    fun start() {
        if (!hasConnectPermission()) return
        ensureProxies()
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(
                context,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            true
        }.getOrDefault(false)
        receiverRegistered = registered
    }

    fun hasConnectPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * 저장된 안경(주소/이름)을 페어링 목록에서 찾아 오디오 연결을 시도한다.
     * 결과는 [Result] 로 돌려주고, 실제로 붙었는지는 [isAudioConnected] / 시스템 오디오 장치로 확인한다.
     */
    fun connect(address: String, name: String, allowBonding: Boolean = true): Result {
        if (!hasConnectPermission()) return Result.NO_PERMISSION
        val localAdapter = adapter ?: return Result.NO_ADAPTER
        if (!localAdapter.isEnabled) return Result.ADAPTER_OFF

        val device = findBondedDevice(address, name)
            ?: return if (allowBonding) bondOrReport(address) else Result.NOT_BONDED
        if (isAudioConnected(device)) return Result.ALREADY_CONNECTED

        val request = Request(device.address, name)
        if (headsetProxy == null && a2dpProxy == null) {
            pending = request
            ensureProxies()
            return Result.WAITING_PROXY
        }
        return connectNow(request)
    }

    /** 지금 안경(또는 아무 기기든)의 HFP/A2DP 가 붙어 있는지. */
    fun isAnyAudioConnected(): Boolean {
        if (!hasConnectPermission()) return false
        val localAdapter = adapter ?: return false
        return runCatching {
            localAdapter.getProfileConnectionState(BluetoothProfile.A2DP) ==
                BluetoothProfile.STATE_CONNECTED ||
                localAdapter.getProfileConnectionState(BluetoothProfile.HEADSET) ==
                BluetoothProfile.STATE_CONNECTED
        }.getOrDefault(false)
    }

    /** 폰 블루투스 설정 화면을 연다. 앱이 직접 못 붙일 때의 마지막 안내 경로. */
    fun openBluetoothSettings(): Boolean = runCatching {
        context.startActivity(
            Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        true
    }.getOrDefault(false)

    /** 안경이 페어링되어 있는지만 확인한다 (UI 안내 문구용). */
    fun isBonded(address: String, name: String): Boolean =
        runCatching { findBondedDevice(address, name) != null }.getOrDefault(false)

    fun release() {
        pending = null
        val localAdapter = adapter
        if (localAdapter != null) {
            headsetProxy?.let { runCatching { localAdapter.closeProfileProxy(BluetoothProfile.HEADSET, it) } }
            a2dpProxy?.let { runCatching { localAdapter.closeProfileProxy(BluetoothProfile.A2DP, it) } }
        }
        headsetProxy = null
        a2dpProxy = null
        proxyRequested = false
        if (receiverRegistered) {
            runCatching { context.unregisterReceiver(receiver) }
            receiverRegistered = false
        }
    }

    // ------------------------------------------------------------ 내부 구현

    private fun ensureProxies() {
        val localAdapter = adapter ?: return
        if (proxyRequested || !hasConnectPermission()) return
        proxyRequested = true
        runCatching { localAdapter.getProfileProxy(context, serviceListener, BluetoothProfile.HEADSET) }
        runCatching { localAdapter.getProfileProxy(context, serviceListener, BluetoothProfile.A2DP) }
    }

    /** 저장된 주소(MAC)와 이름으로 페어링된 안경을 찾는다. */
    private fun findBondedDevice(address: String, name: String): BluetoothDevice? {
        val localAdapter = adapter ?: return null
        val bonded = runCatching { localAdapter.bondedDevices }.getOrNull().orEmpty()
        if (bonded.isEmpty()) return null

        if (address.isNotBlank()) {
            bonded.firstOrNull { it.address.equals(address, ignoreCase = true) }?.let { return it }
        }
        val wanted = name.trim().lowercase()
        bonded.firstOrNull { device ->
            val label = deviceName(device).lowercase()
            label.isNotBlank() && wanted.isNotBlank() && label == wanted
        }?.let { return it }
        return bonded.firstOrNull { looksLikeGlasses(deviceName(it)) }
    }

    private fun looksLikeGlasses(label: String): Boolean {
        val value = label.lowercase()
        return value.startsWith("m88") ||
            value.contains("m88pro") ||
            value.contains("he ycyan") ||
            value.contains("heycyan") ||
            value.contains("oudmon") ||
            value.contains("w630") ||
            value.contains("w610") ||
            value.contains("wheat")
    }

    /** 페어링되어 있지 않을 때: 주소를 알면 시스템 페어링 창을 띄워 본다. */
    private fun bondOrReport(address: String): Result {
        if (address.isBlank()) return Result.NOT_BONDED
        val localAdapter = adapter ?: return Result.NO_ADAPTER
        val device = runCatching { localAdapter.getRemoteDevice(address) }.getOrNull()
            ?: return Result.NOT_BONDED
        return when (device.bondState) {
            BluetoothDevice.BOND_BONDING -> Result.BONDING
            BluetoothDevice.BOND_BONDED -> Result.NOT_BONDED
            else -> {
                val started = runCatching { device.createBond() }.getOrDefault(false)
                if (started) Result.BONDING else Result.NOT_BONDED
            }
        }
    }

    private fun connectNow(request: Request): Result {
        val localAdapter = adapter ?: return Result.NO_ADAPTER
        val device = runCatching { localAdapter.getRemoteDevice(request.address) }.getOrNull()
            ?: return Result.FAILED
        if (isAudioConnected(device)) return Result.ALREADY_CONNECTED

        var requested = false
        var blocked = false

        val headset = headsetProxy
        if (headset != null && connectionState(headset, device) != BluetoothProfile.STATE_CONNECTED) {
            when (invokeConnect(headset, device)) {
                InvokeOutcome.REQUESTED -> requested = true
                InvokeOutcome.BLOCKED -> blocked = true
                else -> Unit
            }
        }
        val a2dp = a2dpProxy
        if (a2dp != null && connectionState(a2dp, device) != BluetoothProfile.STATE_CONNECTED) {
            when (invokeConnect(a2dp, device)) {
                InvokeOutcome.REQUESTED -> requested = true
                InvokeOutcome.BLOCKED -> blocked = true
                else -> Unit
            }
        }

        return when {
            requested -> Result.REQUESTED
            blocked -> Result.BLOCKED
            else -> Result.FAILED
        }
    }

    private enum class InvokeOutcome { REQUESTED, REJECTED, BLOCKED, FAILED }

    /**
     * `BluetoothHeadset.connect(BluetoothDevice)` / `BluetoothA2dp.connect(BluetoothDevice)` 를 부른다.
     * 공개 SDK 가 아니라 리플렉션이고, 기기에 따라 비공개 API 제한·권한으로 막힐 수 있다.
     */
    private fun invokeConnect(proxy: BluetoothProfile, device: BluetoothDevice): InvokeOutcome {
        val method: Method = try {
            proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
        } catch (e: NoSuchMethodException) {
            return InvokeOutcome.BLOCKED
        } catch (e: SecurityException) {
            return InvokeOutcome.BLOCKED
        } catch (e: Throwable) {
            return InvokeOutcome.FAILED
        }
        return try {
            val result = method.invoke(proxy, device)
            if (result is Boolean && result) InvokeOutcome.REQUESTED else InvokeOutcome.REJECTED
        } catch (e: InvocationTargetException) {
            when (e.targetException) {
                is SecurityException -> InvokeOutcome.BLOCKED
                is UnsupportedOperationException -> InvokeOutcome.BLOCKED
                else -> InvokeOutcome.FAILED
            }
        } catch (e: IllegalAccessException) {
            InvokeOutcome.BLOCKED
        } catch (e: SecurityException) {
            InvokeOutcome.BLOCKED
        } catch (e: Throwable) {
            InvokeOutcome.FAILED
        }
    }

    private fun isAudioConnected(device: BluetoothDevice): Boolean {
        val headset = headsetProxy
        if (headset != null && connectionState(headset, device) == BluetoothProfile.STATE_CONNECTED) {
            return true
        }
        val a2dp = a2dpProxy
        if (a2dp != null && connectionState(a2dp, device) == BluetoothProfile.STATE_CONNECTED) {
            return true
        }
        // 프록시가 아직 없으면 어댑터의 전역 상태로 대신 본다.
        if (headset == null && a2dp == null) return isAnyAudioConnected()
        return false
    }

    private fun connectionState(proxy: BluetoothProfile, device: BluetoothDevice): Int =
        runCatching { proxy.getConnectionState(device) }
            .getOrDefault(BluetoothProfile.STATE_DISCONNECTED)

    private fun deviceName(device: BluetoothDevice): String =
        runCatching { device.name.orEmpty() }.getOrDefault("")

    private fun Intent.bluetoothDevice(): BluetoothDevice? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    }.getOrNull()
}
