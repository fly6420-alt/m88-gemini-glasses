package com.m88.gemini.wifi

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.m88.gemini.media.GlassesFtp
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * 휴대폰에 임시 핫스팟(LocalOnlyHotspot)을 열어 안경이 붙을 수 있게 한다.
 *
 * M88Pro 는 공식 앱과 같은 방식으로 **휴대폰 핫스팟에 접속한 뒤** 자기 IP 로 FTP 서버를 연다.
 * (`com.sxr.sdk.ble.keepfit` — `openWifiApMode`, `setWifiHotSpotInfo`, `54 04` IP 보고)
 * 그래서 사진을 가져오려면 안드로이드가 앱에 허용하는 범위 안에서 핫스팟을 직접 열어 준다.
 */
class LocalHotspot(private val context: Context) {

    companion object {
        private const val TAG = "LocalHotspot"
        private const val NEARBY_WIFI = "android.permission.NEARBY_WIFI_DEVICES"

        /** SoftApConfiguration.BAND_2GHZ */
        private const val BAND_2GHZ = 1
    }

    data class Credentials(val ssid: String, val passphrase: String)

    /**
     * 임시 핫스팟을 연 뒤의 실제 설정 (대화 기록 진단용).
     * 안경은 2.4GHz 만 되므로, 5GHz 로 열렸는지를 화면에서 바로 알 수 있게 한다.
     */
    data class OpenedInfo(
        val summary: String,
        /** 2.4GHz 가 아닌 대역(5GHz 등)으로 열렸는지 — 안경이 붙을 수 없는 상태 */
        val not24Ghz: Boolean
    )

    private val wifiManager =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null

    fun isSupported(): Boolean = wifiManager != null

    /** LocalOnlyHotspot 에 필요한 권한 (안드로이드 13+ 는 근처 Wi-Fi 기기 권한) */
    fun missingPermissions(): List<String> {
        val missing = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(context, NEARBY_WIFI)
                != PackageManager.PERMISSION_GRANTED
            ) {
                missing.add(NEARBY_WIFI)
            }
        } else {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED
            ) {
                missing.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }
        return missing
    }

    /** 위치 서비스가 꺼져 있으면 안드로이드 12 이하에서 핫스팟이 열리지 않는다. */
    fun isLocationEnabled(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return true
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return true
        return runCatching {
            LocationManager::class.java.getMethod("isLocationEnabled").invoke(lm) as Boolean
        }.getOrDefault(true)
    }

    /**
     * 핫스팟을 연다. 성공하면 SSID/비밀번호를 돌려준다.
     * (안드로이드가 정하는 임시 이름을 그대로 쓴다 — 안경은 2.4GHz 를 쓴다)
     */
    suspend fun start(timeoutMs: Long = 25_000L): Result<Credentials> {
        val manager = wifiManager
            ?: return Result.failure(Exception("이 휴대폰에서 핫스팟을 열 수 없습니다."))
        val missing = missingPermissions()
        if (missing.isNotEmpty()) {
            return Result.failure(SecurityException("핫스팟 권한이 없습니다: " + missing.joinToString()))
        }
        // 이전 reservation 을 닫은 직후 바로 startLocalOnlyHotspot() 을 부르면
        // 시스템이 아직 핫스팟을 해제하는 중이라 실패할 수 있다 (08:22:54 연속 촬영 로그).
        // 해제가 끝날 여유를 두고 시작한다.
        stop()
        delay(300L)
        return suspendCancellableCoroutine { cont ->
            val callback = object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(newReservation: WifiManager.LocalOnlyHotspotReservation) {
                    reservation = newReservation
                    @Suppress("DEPRECATION")
                    val config = newReservation.wifiConfiguration
                    val ssid = config?.SSID?.trim('"').orEmpty()
                    val passphrase = config?.preSharedKey?.trim('"').orEmpty()
                    Log.d(TAG, "핫스팟 열림: $ssid")
                    if (cont.isActive) {
                        cont.resume(Result.success(Credentials(ssid, passphrase)))
                    }
                }

                override fun onStopped() {
                    reservation = null
                    if (cont.isActive) cont.resume(Result.failure(Exception("핫스팟이 닫혔습니다.")))
                }

                override fun onFailed(reason: Int) {
                    reservation = null
                    if (cont.isActive) {
                        cont.resume(Result.failure(Exception(failureText(reason))))
                    }
                }
            }

            val registered = try {
                manager.startLocalOnlyHotspot(callback, Handler(Looper.getMainLooper()))
                true
            } catch (e: Exception) {
                if (cont.isActive) cont.resume(Result.failure(e))
                false
            }
            if (!registered) return@suspendCancellableCoroutine

            Handler(Looper.getMainLooper()).postDelayed({
                if (cont.isActive && reservation == null) {
                    cont.resume(Result.failure(Exception("핫스팟 응답이 없습니다(시간 초과).")))
                }
            }, timeoutMs)
        }
    }

    fun stop() {
        runCatching { reservation?.close() }
        reservation = null
    }

    /**
     * 지금 열려 있는 임시 핫스팟의 **실제 대역·채널**과 휴대폰 주소를 한 줄로 만든다.
     *
     * `SoftApConfiguration` 은 API 30 부터 있고 `getBand()`/`getChannels()` 는 버전마다
     * 모양이 달라(채널: API 36 은 SparseIntArray, 그 전은 int) 컴파일 타임에 묶지 않고
     * 리플렉션으로 읽는다. 읽지 못해도 예외를 내지 않고 "미확인" 으로 남긴다.
     */
    fun describeOpenedHotspot(): OpenedInfo {
        val res = reservation
            ?: return OpenedInfo("열린 핫스팟 정보 없음", false)
        val cfg = runCatching {
            res.javaClass.getMethod("getSoftApConfiguration").invoke(res)
        }.getOrNull()
        val bandBits = cfg?.let { config ->
            runCatching {
                config.javaClass.getMethod("getBand").invoke(config) as Int
            }.getOrNull()
        }
        val channelText = cfg?.let { softApChannelText(it) }
        val prefixes = runCatching { GlassesFtp.localPrefixesDetailed() }.getOrDefault(emptyList())
        val hotspotPrefixes = prefixes.filter { it.isHotspot }.map { it.label }
        val shown = if (hotspotPrefixes.isNotEmpty()) hotspotPrefixes else prefixes.map { it.label }

        val parts = ArrayList<String>()
        parts += if (bandBits != null) "대역 ${bandText(bandBits)}" else "대역 미확인(안드로이드 10 이하)"
        channelText?.let { parts += "채널 $it" }
        if (bandBits != null) {
            parts += if (bandBits and BAND_2GHZ != 0) {
                "안경(2.4GHz) 붙을 수 있음"
            } else {
                "안경(2.4GHz) 붙을 수 없음"
            }
        }
        if (shown.isNotEmpty()) parts += "휴대폰 ${shown.joinToString(",")}"
        val not24 = bandBits != null && (bandBits and BAND_2GHZ) == 0
        return OpenedInfo(parts.joinToString(" · "), not24)
    }

    /** SoftApConfiguration.getChannels()/getChannel() 리플렉션 — 채널 표시용 */
    private fun softApChannelText(cfg: Any): String? {
        runCatching {
            val channels = cfg.javaClass.getMethod("getChannels").invoke(cfg)
            when (channels) {
                is android.util.SparseIntArray -> {
                    if (channels.size() > 0) {
                        return (0 until channels.size()).joinToString(",") { i ->
                            val band = bandText(channels.keyAt(i)).substringBefore('(')
                            "$band ${channels.valueAt(i)}"
                        }
                    }
                }
                is IntArray -> if (channels.isNotEmpty()) return channels.joinToString(",")
                is Collection<*> -> if (channels.isNotEmpty()) {
                    return channels.joinToString(",") { it.toString() }
                }
            }
        }
        runCatching {
            val channel = cfg.javaClass.getMethod("getChannel").invoke(cfg) as Int
            if (channel > 0) return channel.toString()
        }
        return null
    }

    /** SoftApConfiguration 의 대역 플래그(1=2.4GHz, 2=5GHz, 4=6GHz, 8=60GHz)를 사람이 읽는 문장으로 */
    private fun bandText(bits: Int): String {
        val names = ArrayList<String>()
        if (bits and 1 != 0) names += "2.4GHz"
        if (bits and 2 != 0) names += "5GHz"
        if (bits and 4 != 0) names += "6GHz"
        if (bits and 8 != 0) names += "60GHz"
        val label = if (names.isEmpty()) "알 수 없음" else names.joinToString("/")
        return "$label($bits)"
    }

    private fun failureText(reason: Int): String = when (reason) {
        WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL ->
            "핫스팟 채널을 잡지 못했습니다. 잠시 뒤 다시 시도해 주세요."

        WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE ->
            "지금 Wi-Fi 상태에서는 핫스팟을 열 수 없습니다. 모바일 핫스팟을 끄고 다시 시도해 주세요."

        WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED ->
            "이 휴대폰 정책이 앱의 핫스팟을 막고 있습니다. 설정 > 모바일 핫스팟을 직접 켜 주세요."

        else -> "핫스팟을 열지 못했습니다 (code=$reason)."
    }
}
