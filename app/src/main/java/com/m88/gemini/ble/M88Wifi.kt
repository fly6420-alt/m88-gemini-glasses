package com.m88.gemini.ble

/**
 * M88Pro(iBraceletPlus / SXR "keepfit" SDK) 안경의 Wi-Fi·사진 전송 명령.
 *
 * 2026-12-09 실물 GATT 진단(`56ff`/`33f3`·`33f4`)과 공식 앱(WheatAi,
 * `com.jaga.ibraceletplus.wheatai`, SDK `com.sxr.sdk.ble.keepfit`) 역분석으로 확인한 규격이다.
 *
 * - 명령 프레임: 20바이트 고정, byte0 = `0x54`, byte1 = 명령, 나머지는 0 패딩
 * - `0x54 0x01` SSID 조각: byte2 = (마지막 조각이면 0x80) | 조각 번호, byte3~19 = 17바이트
 * - `0x54 0x02` 비밀번호 조각: 같은 형식
 *   → 이 두 명령은 **안경이 휴대폰 핫스팟에 붙는 별도 모드**용이다. 사진 가져오기의 기본 경로가 아니다.
 * - `0x54 0x13 0x01` **안경의 Wi-Fi AP 켜기** (공식 앱 `openWifiApMode(true)`), `0x00` 끄기
 * - `0x54 0x04` (안경 → 앱) Wi-Fi 상태: byte2 = 상태, byte3~6 = IPv4
 *   · 상태 `1` = 안경 AP 가 열렸고 그 주소가 `192.168.48.1` (2026-12-10 실물 로그 `54 04 01 c0a83001`)
 *   · 상태 `2` = 안경이 네트워크에 붙어 IP 를 받았다 → 공식 앱은 이때 FTP 다운로드를 시작한다
 *   ※ `Wheatpro`(v2.0.20) `BluetoothLeService.d()` 파서에서 확인: `54 13 01` 뒤에 오는 `54 04 01` 은
 *     "AP 준비됨"이고, **휴대폰이 그 AP(SSID `<기기이름>-<MAC4>`, 비밀번호 `12345678`)에 붙은 뒤에야**
 *     `54 04 02` 가 온다. 핫스팟만 열어 두고 기다리면 `54 04 02` 는 오지 않는다.
 * - `0x54 0x05` 남은 사진/동영상 개수 조회, `0x54 0x06` (안경 → 앱) 개수 응답 (4바이트 리틀엔디언)
 *   → **M88Pro 는 촬영 버튼으로 사진이 저장되면 `54 06 <n>` 의 n 이 1 늘어난다.**
 *     (2026-12-09 실물 로그: 0x28 → 0x29 → 0x2a. `06 02` 버튼 이벤트는 오지 않는다)
 * - `0x54 0x07` 사진 다운로드 완료 알림
 * - `0x54 0x08` 안경의 Wi-Fi 스캔 시작 (결과는 `0x54 0x09` 로 SSID 개수·조각이 온다)
 *
 * 사진 자체는 안경 안의 FTP 서버(포트 21, 사용자 `bk7258`, 비밀번호 `123456`)에서 받는다.
 */
object M88Wifi {

    /** 명령 프레임 길이 */
    const val PACKET_SIZE = 20

    /** 공통 명령 바이트 */
    const val CMD = 0x54

    const val SUB_SSID = 0x01
    const val SUB_PASSWORD = 0x02
    const val SUB_WIFI_STATE = 0x04
    const val SUB_FILE_COUNT_QUERY = 0x05
    const val SUB_FILE_COUNT = 0x06
    const val SUB_DOWNLOAD_DONE = 0x07
    const val SUB_WIFI_SCAN = 0x08
    const val SUB_WIFI_SSID = 0x09
    /** `54 13` — 안경 Wi-Fi AP 켜기/끄기 + AP 상태 알림 */
    const val SUB_WIFI_SWITCH = 0x13

    /** 안경 FTP 서버 접속 정보 (공식 앱에 하드코딩된 값) */
    const val FTP_PORT = 21
    const val FTP_USER = "bk7258"
    const val FTP_PASSWORD = "123456"

    /** 한 조각에 실을 수 있는 글자 수 */
    private const val CHUNK = 17

    /** 상태 값: 안경이 핫스팟/네트워크에 붙어 IP 를 받았다 (공식 앱이 FTP 를 시작하는 값) */
    const val STATE_CONNECTED = 2

    /** 상태 값: 안경이 자기 Wi-Fi AP 를 열었다 (`54 04 01 c0a83001`) — 이제 휴대폰이 그 AP 에 붙는다 */
    const val STATE_AP_READY = 1

    private fun frame(sub: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val out = ByteArray(PACKET_SIZE)
        out[0] = CMD.toByte()
        out[1] = sub.toByte()
        val count = minOf(payload.size, PACKET_SIZE - 2)
        payload.copyInto(out, 2, 0, count)
        return out
    }

    /**
     * 핫스팟 SSID·비밀번호를 17바이트씩 나눠 보낼 프레임 목록을 만든다.
     * (SSID 먼저, 그다음 비밀번호 — 공식 앱과 같은 순서)
     */
    fun credentialFrames(ssid: String, password: String): List<Pair<ByteArray, String>> {
        val out = ArrayList<Pair<ByteArray, String>>()
        out += chunkedFrames(ssid.toByteArray(Charsets.UTF_8), SUB_SSID, "SSID")
        out += chunkedFrames(password.toByteArray(Charsets.UTF_8), SUB_PASSWORD, "비밀번호")
        return out
    }

    private fun chunkedFrames(
        data: ByteArray,
        sub: Int,
        label: String
    ): List<Pair<ByteArray, String>> {
        val total = if (data.isEmpty()) 0 else (data.size + CHUNK - 1) / CHUNK
        val frames = ArrayList<Pair<ByteArray, String>>()
        for (index in 0 until total) {
            val start = index * CHUNK
            val count = minOf(CHUNK, data.size - start)
            val body = ByteArray(PACKET_SIZE)
            body[0] = CMD.toByte()
            body[1] = sub.toByte()
            body[2] = (((if (index == total - 1) 1 else 0) shl 7) or index).toByte()
            data.copyInto(body, 3, start, start + count)
            frames.add(body to "$label ${index + 1}/$total")
        }
        return frames
    }

    /** Wi-Fi 켜기/끄기 (`54 13 01` / `54 13 00`) */
    fun buildWifiSwitch(on: Boolean): ByteArray =
        frame(SUB_WIFI_SWITCH, byteArrayOf(if (on) 1 else 0))

    /** 사진 다운로드 완료 알림 (`54 07`) */
    fun buildDownloadDone(): ByteArray = frame(SUB_DOWNLOAD_DONE)

    /** 남은 파일 개수 조회 (`54 05`) */
    fun buildFileCountQuery(): ByteArray = frame(SUB_FILE_COUNT_QUERY)

    /** 안경 → 앱 Wi-Fi 상태 알림 */
    data class WifiState(val state: Int, val ip: String?) {
        val connected: Boolean get() = state == STATE_CONNECTED && ip != null
    }

    /**
     * `54 04` 알림을 해석한다. Wi-Fi 상태가 아니면 null.
     * byte2 = 상태, byte3~6 = IPv4 주소.
     */
    fun parseWifiState(data: ByteArray): WifiState? {
        if (data.size < 7) return null
        if ((data[0].toInt() and 0xFF) != CMD) return null
        if ((data[1].toInt() and 0xFF) != SUB_WIFI_STATE) return null
        val state = data[2].toInt() and 0xFF
        val ip = (3..6).joinToString(".") { (data[it].toInt() and 0xFF).toString() }
        val valid = ip != "0.0.0.0"
        return WifiState(state, if (valid) ip else null)
    }

    /** `54 06` 남은 파일 개수 응답 (촬영 버튼을 누르면 이 값이 1 늘어난다) */
    fun parseFileCount(data: ByteArray): Int? {
        if (data.size < 3) return null
        if ((data[0].toInt() and 0xFF) != CMD) return null
        if ((data[1].toInt() and 0xFF) != SUB_FILE_COUNT) return null
        // 공식 앱 파서: byte2~5 를 리틀엔디언 4바이트로 읽는다
        if (data.size >= 6) {
            return (data[2].toInt() and 0xFF) or
                ((data[3].toInt() and 0xFF) shl 8) or
                ((data[4].toInt() and 0xFF) shl 16) or
                ((data[5].toInt() and 0xFF) shl 24)
        }
        return data[2].toInt() and 0xFF
    }

    /** 나머지 `54 xx` 알림을 사람이 읽을 문장으로 (진단용, 모르면 null). */
    fun describeAux(data: ByteArray): String? {
        if (data.size < 2) return null
        if ((data[0].toInt() and 0xFF) != CMD) return null
        val sub = data[1].toInt() and 0xFF
        val value = if (data.size > 2) data[2].toInt() and 0xFF else -1
        return when (sub) {
            0x12 -> "Wi-Fi 상태 알림 (0x12, 값 $value)"
            SUB_WIFI_SWITCH -> "안경 Wi-Fi AP 상태 알림 (54 13, 값 $value)"
            SUB_WIFI_SCAN -> "안경 Wi-Fi 스캔 응답 (54 08, 값 $value)"
            SUB_SSID, SUB_PASSWORD -> null
            else -> "안경 상태 알림 (54 %02X, 값 %d)".format(sub, value)
        }
    }
}
