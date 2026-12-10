package com.m88.gemini.wifi

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.ScanResult
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import javax.net.SocketFactory
import kotlin.coroutines.resume

/**
 * 안경이 연 Wi-Fi AP 에 **휴대폰이 접속**한다 (공식 앱 `Wheatpro` 와 같은 방식).
 *
 * 2026-12-10 `Wheatpro`(v2.0.20) 디컴파일로 확인한 순서:
 *
 *  1. 앱 → 안경: `54 13 01` (`openWifiApMode(true)`) — 안경이 자기 AP 를 켠다.
 *  2. 안경 → 앱: `54 04 01 c0a83001` — 상태 1 + AP 주소 `192.168.48.1`.
 *  3. **휴대폰이 안경 AP 에 붙는다** — 공식 앱은 `WifiNetworkSpecifier`(안드로이드 10+)
 *     또는 `WifiConfiguration` 으로 SSID `<기기이름>-<MAC 끝4자리>` / 비밀번호 `12345678`,
 *     사진 가져오기 화면에서는 `<기기이름>_P2P_WIFI` / `123456789` 를 쓴다.
 *  4. 안경이 `54 04 02 <안경 IP>` 를 보내면 그 주소의 FTP(21, `bk7258`/`123456`)에서 사진을 받는다.
 *
 * 지금까지 우리 앱은 반대로 **휴대폰 핫스팟을 열고 안경이 붙기를** 기다렸기 때문에
 * `54 04 02` 가 영원히 오지 않았다 (`54 04 01` 만 반복).
 *
 * 그래서 이 클래스는 SSID·비밀번호 후보를 만들어 안경 AP 에 직접 접속하고,
 * 그 네트워크에 묶인 [SocketFactory] 를 돌려준다 — FTP 소켓을 이 팩토리로 열어야
 * 모바일 데이터로 새지 않고 안경(192.168.48.1)에 닿는다.
 */
class GlassesAp(private val context: Context) {

    companion object {
        private const val TAG = "GlassesAp"

        /** 공식 앱(SXR SDK)이 쓰는 안경 AP 기본 비밀번호 */
        const val DEFAULT_PASSWORD = "12345678"

        /** 공식 앱의 사진 가져오기 화면이 쓰는 P2P 계열 비밀번호 */
        const val P2P_PASSWORD = "123456789"

        private const val NEARBY_WIFI = "android.permission.NEARBY_WIFI_DEVICES"

        /** 접속 시도 하나에 주는 시간 */
        private const val ATTEMPT_TIMEOUT_MS = 18_000L

        /** 실패한 접속을 정리한 뒤 다음 후보까지 쉬는 시간 */
        private const val RELEASE_SETTLE_MS = 250L
    }

    data class Candidate(val ssid: String, val password: String, val why: String) {
        /** 화면·로그에 남길 짧은 이름 (비밀번호는 남기지 않는다) */
        val label: String get() = "$ssid ($why)"
    }

    class JoinError(message: String) : Exception(message)

    /** 접속 성공 결과. [factory] 는 이 네트워크에 묶인 소켓 팩토리. */
    data class Joined(
        val ssid: String,
        val gateway: String?,
        val factory: SocketFactory?
    )

    private val appContext = context.applicationContext
    private val wifiManager =
        appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private var activeCallback: ConnectivityManager.NetworkCallback? = null
    private var activeNetwork: Network? = null
    private var legacyNetworkId: Int = -1

    // ------------------------------------------------------------- 권한

    /** 안경 AP 에 붙는 데 필요한 권한 (핫스팟과 같은 목록) */
    fun missingPermissions(): List<String> {
        val missing = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(appContext, NEARBY_WIFI)
                != PackageManager.PERMISSION_GRANTED
            ) {
                missing.add(NEARBY_WIFI)
            }
        } else if (ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return missing
    }

    /** Wi-Fi 가 꺼져 있으면 켜 본다 (안경 AP 접속 전제 조건) */
    @Suppress("DEPRECATION")
    fun ensureWifiEnabled(): Boolean {
        val manager = wifiManager ?: return false
        if (manager.isWifiEnabled) return true
        runCatching { manager.isWifiEnabled = true }
        return manager.isWifiEnabled
    }

    /** 지금 휴대폰 Wi-Fi 가 켜져 있는지 (안드로이드 10+ 에서는 앱이 직접 못 켠다 — 사용자 안내용) */
    fun isWifiEnabled(): Boolean = runCatching { wifiManager?.isWifiEnabled == true }.getOrDefault(false)

    /** 안드로이드 12 이하에서는 위치 서비스가 꺼져 있으면 Wi-Fi 검색·접속이 막힌다. */
    fun isLocationEnabled(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return true
        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return true
        return runCatching {
            LocationManager::class.java.getMethod("isLocationEnabled").invoke(lm) as Boolean
        }.getOrDefault(true)
    }

    // ------------------------------------------------------------- 후보 만들기

    /**
     * 접속 후보를 만든다. 앞쪽 후보부터 시도한다.
     *
     *  - SXR SDK(`com.sxr.sdk.ble.keepfit`) 값: `<기기이름>-<MAC 끝4자리>` / `12345678`
     *  - 공식 앱 사진 화면 값: `<기기이름>_P2P_WIFI` / `123456789`
     *  - 안경이 직접 알려 준 SSID 가 있으면 그것을 가장 앞에 둔다 (가장 확실)
     */
    fun candidates(
        bleName: String?,
        bleAddress: String?,
        deviceReportedSsid: String? = null
    ): List<Candidate> {
        val out = LinkedHashSet<Candidate>()
        val name = bleName?.trim().orEmpty()
        val mac4 = bleAddress
            ?.replace(":", "")
            ?.takeLast(4)
            ?.uppercase(Locale.US)
            .orEmpty()

        fun add(ssid: String?, password: String, why: String) {
            val s = ssid?.trim().orEmpty()
            if (s.isEmpty()) return
            out.add(Candidate(s, password, why))
        }

        // 안경이 스스로 알려 준 SSID (가장 확실)
        add(deviceReportedSsid, DEFAULT_PASSWORD, "안경이 알려 준 SSID")

        if (name.isNotEmpty()) {
            if (mac4.isNotEmpty()) add("$name-$mac4", DEFAULT_PASSWORD, "SXR SDK 방식")
            add("${name}_P2P_WIFI", P2P_PASSWORD, "공식 앱 사진 화면 방식")
            add(name, DEFAULT_PASSWORD, "기기 이름 그대로")
            add("${name}_P2P_WIFI", DEFAULT_PASSWORD, "공식 앱 방식 · 기본 비밀번호")
        }
        if (mac4.isNotEmpty()) add("Wheat-$mac4", DEFAULT_PASSWORD, "Wheat 계열 기본 이름")
        add("Wheat_P2P_WIFI", P2P_PASSWORD, "공식 앱 기본값")

        // 순서를 지키면서 비밀번호만 바꾼 변형도 뒤에 붙인다 (같은 SSID, 다른 비밀번호)
        val extra = ArrayList<Candidate>()
        for (c in out.toList()) {
            val other = if (c.password == DEFAULT_PASSWORD) P2P_PASSWORD else DEFAULT_PASSWORD
            val alt = Candidate(c.ssid, other, "같은 SSID · 다른 비밀번호")
            if (!out.contains(alt)) extra.add(alt)
        }
        out.addAll(extra)
        return out.toList()
    }

    /**
     * 주변 Wi-Fi 를 훑어 안경 AP 로 보이는 SSID 를 찾는다.
     * 기기 이름이 들어 있거나, MAC 끝자리·앞 3바이트(OUI)가 안경 블루투스 주소와 같은 것을 고른다.
     */
    @Suppress("DEPRECATION")
    fun scanForGlassesSsid(bleName: String?, bleAddress: String?): List<Candidate> {
        val manager = wifiManager ?: return emptyList()
        val results: List<ScanResult> = runCatching {
            if (!manager.isWifiEnabled) manager.isWifiEnabled = true
            manager.startScan()
            manager.scanResults
        }.getOrDefault(emptyList())
        if (results.isEmpty()) return emptyList()

        val name = bleName?.trim().orEmpty()
        val mac = bleAddress?.replace(":", "")?.uppercase(Locale.US).orEmpty()
        val mac4 = if (mac.length >= 4) mac.takeLast(4) else ""
        val oui = if (mac.length >= 6) mac.take(6) else ""

        Log.d(TAG, "Wi-Fi 검색 ${results.size}건")
        val found = ArrayList<Candidate>()
        for (r in results) {
            val ssid = r.SSID?.trim().orEmpty()
            if (ssid.isEmpty()) continue
            val upper = ssid.uppercase(Locale.US)
            val bssid = r.BSSID?.replace(":", "")?.uppercase(Locale.US).orEmpty()
            val nameMatch = name.isNotEmpty() && upper.contains(name.uppercase(Locale.US))
            val macMatch = mac4.isNotEmpty() && upper.contains(mac4)
            val ouiMatch = oui.isNotEmpty() && bssid.startsWith(oui)
            if (!nameMatch && !macMatch && !ouiMatch) continue

            val why = when {
                nameMatch -> "검색됨 · 이름 일치"
                macMatch -> "검색됨 · MAC 일치"
                else -> "검색됨 · 제조사 주소 일치"
            }
            found.add(Candidate(ssid, DEFAULT_PASSWORD, why))
            found.add(Candidate(ssid, P2P_PASSWORD, "검색됨 · P2P 비밀번호"))
        }
        return found
    }

    // ------------------------------------------------------------- 접속

    /**
     * 후보를 차례로 시도해 안경 AP 에 접속한다.
     * 성공하면 그 네트워크에 묶인 소켓 팩토리와 게이트웨이 주소를 돌려준다.
     */
    suspend fun join(
        candidates: List<Candidate>,
        onNote: ((String) -> Unit)? = null,
        attemptTimeoutMs: Long = ATTEMPT_TIMEOUT_MS
    ): Joined {
        if (candidates.isEmpty()) throw JoinError("접속할 안경 Wi-Fi 후보가 없습니다")
        val errors = ArrayList<String>()
        // 같은 SSID 를 두 번 접속하지 않는다 (비밀번호만 바꿔 재시도하는 경우는 허용)
        val tried = HashSet<String>()
        for (candidate in candidates) {
            val key = candidate.ssid.lowercase(Locale.US) + "|" + candidate.password
            if (!tried.add(key)) continue
            onNote?.invoke("안경 Wi-Fi '${candidate.ssid}' 접속 시도 (${candidate.why})")
            val result = runCatching { joinOnce(candidate, attemptTimeoutMs) }
            val joined = result.getOrNull()
            if (joined != null) {
                Log.d(TAG, "안경 AP 접속 성공: ${candidate.ssid}")
                onNote?.invoke("안경 Wi-Fi '${candidate.ssid}' 접속됨")
                return joined
            }
            val reason = result.exceptionOrNull()?.message ?: "알 수 없음"
            Log.d(TAG, "안경 AP 접속 실패 (${candidate.ssid}): $reason")
            errors.add("${candidate.ssid}: $reason")
            release()
            // `WifiNetworkSpecifier` 콜백이 시스템에서 정리될 시간을 잠깐 준다.
            // 바로 다음 후보를 요청하면 이전 요청과 부딪혀 "이미 요청 중" 으로 즉시 거절될 수 있다.
            delay(RELEASE_SETTLE_MS)
        }
        throw JoinError(
            "안경 Wi-Fi 에 붙지 못했습니다 (" + errors.take(4).joinToString(" / ") + ")"
        )
    }

    private suspend fun joinOnce(candidate: Candidate, timeoutMs: Long): Joined {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            joinSpecifier(candidate, timeoutMs)
        } else {
            joinLegacy(candidate, timeoutMs)
        }
    }

    /** 안드로이드 10+ : WifiNetworkSpecifier 로 그 SSID 만 요청한다. */
    private suspend fun joinSpecifier(candidate: Candidate, timeoutMs: Long): Joined {
        val cm = connectivityManager ?: throw JoinError("ConnectivityManager 없음")
        val specifier = WifiNetworkSpecifier.Builder()
            .setSsid(candidate.ssid)
            .apply { if (candidate.password.isNotEmpty()) setWpa2Passphrase(candidate.password) }
            .build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()

        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        val gateway = runCatching {
                            cm.getLinkProperties(network)
                                ?.routes
                                ?.firstOrNull { it.isDefaultRoute }
                                ?.gateway?.hostAddress
                        }.getOrNull()
                        activeNetwork = network
                        Log.d(TAG, "onAvailable ${candidate.ssid} gateway=$gateway")
                        if (cont.isActive) {
                            cont.resume(
                                Joined(candidate.ssid, gateway, network.socketFactory)
                            )
                        }
                    }

                    override fun onUnavailable() {
                        Log.d(TAG, "onUnavailable ${candidate.ssid}")
                        if (cont.isActive) {
                            cont.resumeWith(Result.failure(JoinError("안경이 응답하지 않음")))
                        }
                    }

                    override fun onLost(network: Network) {
                        Log.d(TAG, "onLost ${candidate.ssid}")
                    }
                }
                activeCallback = callback
                runCatching { cm.requestNetwork(request, callback, timeoutMs.toInt()) }
                    .onFailure {
                        if (cont.isActive) {
                            cont.resumeWith(Result.failure(JoinError(it.message ?: "요청 실패")))
                        }
                    }
                cont.invokeOnCancellation { release() }
            }
        } ?: throw JoinError("시간 초과")
    }

    /** 안드로이드 9 이하 : WifiConfiguration 으로 등록·활성화한다. */
    @Suppress("DEPRECATION")
    private suspend fun joinLegacy(candidate: Candidate, timeoutMs: Long): Joined {
        val manager = wifiManager ?: throw JoinError("WifiManager 없음")
        if (!manager.isWifiEnabled) manager.isWifiEnabled = true
        val quoted = "\"" + candidate.ssid + "\""
        manager.configuredNetworks?.firstOrNull { it.SSID == quoted }?.let {
            manager.removeNetwork(it.networkId)
        }
        val config = WifiConfiguration().apply {
            SSID = quoted
            preSharedKey = "\"" + candidate.password + "\""
            allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
        }
        val id = manager.addNetwork(config)
        if (id < 0) throw JoinError("네트워크 등록 실패")
        legacyNetworkId = id
        manager.disconnect()
        if (!manager.enableNetwork(id, true)) throw JoinError("네트워크 활성화 실패")
        manager.reconnect()

        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val info = manager.connectionInfo
            @Suppress("DEPRECATION")
            val rawSsid = info?.getSSID()
            val ssid = rawSsid?.replace("\"", "")
            if (ssid == candidate.ssid) {
                val ip = info.ipAddress
                val gateway = String.format(
                    Locale.US,
                    "%d.%d.%d.%d",
                    ip and 0xFF,
                    (ip shr 8) and 0xFF,
                    (ip shr 16) and 0xFF,
                    (ip shr 24) and 0xFF
                )
                return Joined(candidate.ssid, gateway.takeIf { it != "0.0.0.0" }, null)
            }
            delay(800L)
        }
        throw JoinError("시간 초과")
    }

    /** 이 네트워크로 FTP 접속이 되는지 확인한다 (안경 FTP 220 인사). */
    fun probeFtp(host: String, port: Int, factory: SocketFactory?, timeoutMs: Int = 1_500): Boolean {
        return runCatching {
            val socket = (factory?.createSocket() as? Socket) ?: Socket()
            socket.use {
                it.connect(InetSocketAddress(host, port), timeoutMs)
                it.soTimeout = 700
                val line = it.getInputStream().bufferedReader(Charsets.UTF_8).readLine()
                line != null && line.startsWith("220")
            }
        }.getOrDefault(false)
    }

    /** 접속을 끊고 원래 Wi-Fi 로 돌아간다. */
    @Suppress("DEPRECATION")
    fun release() {
        val cm = connectivityManager
        val callback = activeCallback
        if (cm != null && callback != null) {
            runCatching { cm.unregisterNetworkCallback(callback) }
        }
        activeCallback = null
        activeNetwork = null
        if (legacyNetworkId >= 0) {
            runCatching {
                wifiManager?.removeNetwork(legacyNetworkId)
                wifiManager?.saveConfiguration()
            }
            legacyNetworkId = -1
        }
    }
}
