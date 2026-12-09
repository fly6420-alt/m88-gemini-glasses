package com.m88.gemini.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

/**
 * 안드로이드 오디오 경로를 관리한다.
 *
 * M88 안경은 일반 블루투스 헤드셋(HFP/SCO + A2DP)으로 잡히기 때문에,
 * 마이크와 스피커를 안경으로 보내려면 "통화(communication) 오디오 경로"를
 * 안경으로 바꿔야 한다.
 *
 *  - Android 12(API 31) 이상: AudioManager.setCommunicationDevice()
 *  - Android 11(API 30) 이하: startBluetoothSco() / isBluetoothScoOn
 */
class AudioRouteManager(private val context: Context) {

    data class RouteInfo(
        val label: String,
        val isBluetooth: Boolean
    )

    private val audioManager: AudioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var activeDeviceName: String? = null
    private var deviceCallback: AudioDeviceCallback? = null

    /**
     * 안경 오디오가 붙거나 끊길 때(전원을 켜고 끌 때) 즉시 알려 준다.
     * 3초 주기 갱신을 기다리지 않고 화면 상태를 바로 바꾸기 위한 것.
     */
    fun startDeviceMonitoring(onChanged: () -> Unit) {
        if (deviceCallback != null) return
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>?) {
                onChanged()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>?) {
                onChanged()
            }
        }
        val registered = runCatching {
            audioManager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
            true
        }.getOrDefault(false)
        if (registered) deviceCallback = callback
    }

    fun stopDeviceMonitoring() {
        deviceCallback?.let { runCatching { audioManager.unregisterAudioDeviceCallback(it) } }
        deviceCallback = null
    }

    fun hasBluetoothPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED
    }

    /** 현재 연결된 블루투스 오디오 기기(안경/헤드셋). 없으면 null. */
    fun bluetoothAudioDevice(): AudioDeviceInfo? {
        if (!hasBluetoothPermission()) return null
        val devices = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        } catch (e: SecurityException) {
            return null
        }
        return devices.firstOrNull { isBluetoothAudio(it) }
    }

    private fun isBluetoothAudio(device: AudioDeviceInfo): Boolean = when (device.type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> true

        else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            (device.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                device.type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
    }

    /** 대화를 시작하기 전/중에 보여줄 상태 문구. */
    fun describe(): RouteInfo {
        val device = bluetoothAudioDevice()
        return when {
            device != null -> {
                val name = device.productName?.toString().orEmpty().ifEmpty { "블루투스 오디오" }
                RouteInfo("$name 연결됨", true)
            }

            !hasBluetoothPermission() ->
                RouteInfo("블루투스 권한이 필요합니다", false)

            else ->
                RouteInfo("안경이 연결되어 있지 않습니다 (휴대폰 마이크 사용)", false)
        }
    }

    /**
     * 마이크/스피커를 안경으로 돌린다. 블루투스 기기가 없으면 휴대폰 스피커를 쓴다.
     */
    @Suppress("DEPRECATION")
    fun startVoiceRoute(useBluetooth: Boolean): RouteInfo {
        try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        } catch (e: Exception) {
            // 일부 기기/모드에서는 통화 모드 설정이 실패할 수 있다. 계속 진행한다.
        }

        if (!useBluetooth) {
            setSpeakerphone(true)
            return RouteInfo("휴대폰 스피커/마이크", false)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val target = try {
                audioManager.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
            } catch (e: SecurityException) {
                null
            }

            if (target != null) {
                val name = target.productName?.toString().orEmpty().ifEmpty { "블루투스 안경" }
                val switched = try {
                    audioManager.setCommunicationDevice(target)
                } catch (e: Exception) {
                    false
                }
                if (switched) {
                    activeDeviceName = name
                    setSpeakerphone(false)
                    return RouteInfo("$name (통화 경로)", true)
                }
            }
            activeDeviceName = null
            setSpeakerphone(true)
            return RouteInfo("휴대폰 스피커/마이크", false)
        } else {
            // Android 11 이하: SCO 프로파일 사용
            val name = bluetoothAudioDevice()?.productName?.toString()
                ?.ifEmpty { null } ?: "블루투스 안경"
            val started = try {
                audioManager.startBluetoothSco()
                audioManager.isBluetoothScoOn = true
                true
            } catch (e: SecurityException) {
                false
            } catch (e: Exception) {
                false
            }
            activeDeviceName = if (started) name else null
            setSpeakerphone(!started)
            return if (started) {
                RouteInfo("$name (SCO)", true)
            } else {
                RouteInfo("휴대폰 스피커/마이크", false)
            }
        }
    }

    /**
     * 통화(SCO) 모드를 열지 않는 경로: **폰 마이크**로 듣고, 소리는 **미디어(A2DP)** 로 보낸다.
     *
     * 안경이 "통화 중" 으로 인식하면 본체 촬영 버튼이 잠기는 모델(M88Pro)에서, 대화를 하면서도
     * 안경 촬영 버튼을 쓸 수 있게 하려고 만든 경로다. 블루투스 장치의 모드/경로는 건드리지 않고
     * `MODE_NORMAL` 만 유지하므로 안경은 통화 상태가 되지 않는다.
     */
    @Suppress("DEPRECATION")
    fun startPhoneMicMediaRoute(): RouteInfo {
        try {
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (e: Exception) {
            // 무시
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { audioManager.clearCommunicationDevice() }
        } else {
            runCatching {
                audioManager.stopBluetoothSco()
                audioManager.isBluetoothScoOn = false
            }
        }
        runCatching { audioManager.isSpeakerphoneOn = false }
        activeDeviceName = null

        val device = bluetoothAudioDevice()
        if (device != null) {
            val name = device.productName?.toString().orEmpty().ifEmpty { "블루투스 오디오" }
            return RouteInfo("$name (미디어 · 폰 마이크)", true)
        }
        return RouteInfo("휴대폰 마이크 · 스피커", false)
    }

    @Suppress("DEPRECATION")
    private fun setSpeakerphone(on: Boolean) {
        try {
            audioManager.isSpeakerphoneOn = on
        } catch (e: Exception) {
            // 무시
        }
    }

    @Suppress("DEPRECATION")
    fun stopVoiceRoute() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                audioManager.stopBluetoothSco()
                audioManager.isBluetoothScoOn = false
            }
        } catch (e: Exception) {
            // 무시: 이미 끊어졌을 수 있다.
        }
        activeDeviceName = null
        try {
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (e: Exception) {
            // 무시
        }
    }

    fun activeName(): String? = activeDeviceName

    /**
     * 지금 대화 오디오가 정말 블루투스(안경)로 가고 있는지.
     * 블루투스가 끊겼다가 다시 붙으면 이 값이 false 가 되므로 자동 복구에 쓴다.
     */
    @Suppress("DEPRECATION")
    fun isBluetoothRouteActive(): Boolean {
        if (!hasBluetoothPermission()) return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val current = audioManager.communicationDevice ?: return false
                isBluetoothAudio(current)
            } else {
                audioManager.isBluetoothScoOn
            }
        } catch (e: SecurityException) {
            false
        } catch (e: Exception) {
            false
        }
    }

    /** 설정이 '안경으로 듣기'인데 경로가 휴대폰으로 돌아갔을 때 다시 잡아 준다. */
    fun reapplyVoiceRoute(): RouteInfo = startVoiceRoute(true)
}
