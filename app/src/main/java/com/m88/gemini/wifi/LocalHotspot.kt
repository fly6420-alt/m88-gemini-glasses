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
    }

    data class Credentials(val ssid: String, val passphrase: String)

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
