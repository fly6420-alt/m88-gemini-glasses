package com.m88.gemini.ble

/**
 * HeyCyan / Oudmon 계열 AI 안경의 BLE "Large Data" 직렬 포트 프로토콜.
 *
 * 프레임 형식 (역공학: oudmon `glasses_sdk` .aar, pepebot-space/nisaetus ARCHITECTURE.md)
 *
 *   offset  size  field
 *   0       1     magic 0xBC
 *   1       1     command id
 *   2       2     payload length (little-endian uint16)
 *   4       2     CRC16/MODBUS(payload) (little-endian uint16). payload 가 비면 0xFF 0xFF
 *   6       N     payload
 *
 * - CRC-16/MODBUS: init 0xFFFF, poly 0xA001(반사), payload 전체에 대해서만 계산
 * - 244 바이트보다 큰 패킷은 조각내어 `de5bf72a` 에 WRITE_NO_RESPONSE 로 쓴다.
 * - 수신은 0xBC 를 찾고 [2..3] 의 길이를 읽어 `length + 6` 바이트가 모일 때까지 이어 붙인다.
 *
 * 이 파일은 안드로이드 API 를 쓰지 않으므로 단위 테스트/검증 스크립트에서 그대로 돌릴 수 있다.
 */
object GlassesProtocol {

    /** HeyCyan/Oudmon Large Data(직렬 포트) 서비스 */
    const val SERVICE_SERIAL_PORT = "de5bf728-d711-4e47-af26-65e3012a5dc7"

    /** 명령/썸네일 쓰기 (WRITE_NO_RESPONSE) */
    const val CHAR_SERIAL_WRITE = "de5bf72a-d711-4e47-af26-65e3012a5dc7"

    /** 응답/알림 받기 (NOTIFY) */
    const val CHAR_SERIAL_NOTIFY = "de5bf729-d711-4e47-af26-65e3012a5dc7"

    /** QCSDK Nordic UART (Small Data, 실제 명령 처리 안 함) */
    const val SERVICE_QCSDK = "6e40fff0-b5a3-f393-e0a9-e50e24dcca9e"
    const val CHAR_QCSDK_WRITE = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"
    const val CHAR_QCSDK_NOTIFY = "6e400003-b5a3-f393-e0a9-e50e24dcca9e"

    /** 표준 Device Information 서비스 (펌웨어/하드웨어 버전 = BK7258 확인용) */
    const val SERVICE_DEVICE_INFO = "0000180a-0000-1000-8000-00805f9b34fb"
    const val CHAR_FIRMWARE_REVISION = "00002a27-0000-1000-8000-00805f9b34fb"
    const val CHAR_HARDWARE_REVISION = "00002a26-0000-1000-8000-00805f9b34fb"
    const val CHAR_SERIAL_NUMBER = "00002a25-0000-1000-8000-00805f9b34fb"

    const val MAGIC = 0xBC
    const val MAX_CHUNK_SIZE = 244

    // 커맨드 ID
    const val CMD_SYNC_TIME = 0x40
    const val CMD_GLASSES_CONTROL = 0x41
    const val CMD_BATTERY = 0x42
    const val CMD_DEVICE_INFO = 0x43
    const val CMD_HEARTBEAT = 0x45
    const val CMD_VOLUME_CONTROL = 0x51
    const val CMD_DATA_REPORTING = 0x73
    const val CMD_PICTURE_THUMBNAILS = 0xFD

    // cmd 0x41(GLASSES_CONTROL) 의 mode 값
    const val MODE_PHOTO = 0x01
    const val MODE_VIDEO = 0x02
    const val MODE_TRANSFER = 0x04
    const val MODE_AI_PHOTO = 0x06
    const val MODE_FIND_DEVICE = 0x0D

    /** 일반 사진 촬영: `02 01 01` */
    val PAYLOAD_TAKE_PHOTO = byteArrayOf(0x02.toByte(), 0x01.toByte(), MODE_PHOTO.toByte())

    /** AI 사진 촬영 + 썸네일: `02 01 06 02 02 02` */
    val PAYLOAD_AI_PHOTO = byteArrayOf(
        0x02.toByte(), 0x01.toByte(), MODE_AI_PHOTO.toByte(),
        0x02.toByte(), 0x02.toByte(), 0x02.toByte()
    )

    /** 기기 찾기(삑): `02 01 0D` */
    val PAYLOAD_FIND_DEVICE = byteArrayOf(0x02.toByte(), 0x01.toByte(), MODE_FIND_DEVICE.toByte())

    /** 사진/동영상/녹음 개수: `02 04` */
    val PAYLOAD_MEDIA_COUNT = byteArrayOf(0x02.toByte(), 0x04.toByte())

    /** 파싱된 패킷 하나 */
    class Packet(val cmd: Int, val payload: ByteArray) {
        fun payloadHex(): String = payload.joinToString("") { "%02x".format(it) }
    }

    /** CRC-16/MODBUS (init 0xFFFF, poly 0xA001) */
    fun crc16Modbus(data: ByteArray, length: Int = data.size): Int {
        var crc = 0xFFFF
        for (i in 0 until length) {
            crc = crc xor (data[i].toInt() and 0xFF)
            for (bit in 0 until 8) {
                crc = if (crc and 0x0001 != 0) {
                    (crc ushr 1) xor 0xA001
                } else {
                    crc ushr 1
                }
            }
        }
        return crc and 0xFFFF
    }

    /** 명령 하나를 0xBC 프레임으로 감싼다. */
    fun buildPacket(cmd: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val out = ByteArray(payload.size + 6)
        out[0] = MAGIC.toByte()
        out[1] = (cmd and 0xFF).toByte()
        out[2] = (payload.size and 0xFF).toByte()
        out[3] = ((payload.size shr 8) and 0xFF).toByte()
        if (payload.isEmpty()) {
            // 길이가 0 인 패킷의 CRC 자리는 0xFF 0xFF 로 채운다(프로토콜 관례).
            out[4] = 0xFF.toByte()
            out[5] = 0xFF.toByte()
        } else {
            val crc = crc16Modbus(payload)
            out[4] = (crc and 0xFF).toByte()
            out[5] = ((crc shr 8) and 0xFF).toByte()
        }
        payload.copyInto(out, 6)
        return out
    }

    /** 완성된 프레임 하나를 (cmd, payload) 로 푼다. CRC 는 검사만 하고 실패해도 payload 는 준다. */
    fun parsePacket(frame: ByteArray): Pair<Packet, Boolean>? {
        if (frame.size < 6) return null
        if ((frame[0].toInt() and 0xFF) != MAGIC) return null
        val cmd = frame[1].toInt() and 0xFF
        val length = (frame[2].toInt() and 0xFF) or ((frame[3].toInt() and 0xFF) shl 8)
        if (frame.size < length + 6) return null
        val payload = ByteArray(length) { frame[6 + it] }
        val crcOk = if (length == 0) {
            (frame[4].toInt() and 0xFF) == 0xFF && (frame[5].toInt() and 0xFF) == 0xFF
        } else {
            val expected = (frame[4].toInt() and 0xFF) or ((frame[5].toInt() and 0xFF) shl 8)
            crc16Modbus(payload) == expected
        }
        return Packet(cmd, payload) to crcOk
    }

    /**
     * BLE 알림 조각들을 이어 붙여 완성된 패킷 목록으로 만든다.
     * 한 알림에 여러 패킷이 들어오거나, 한 패킷이 여러 알림에 걸쳐 오는 경우를 모두 처리한다.
     */
    class PacketAssembler {

        private val buffer = ArrayList<Byte>(512)

        var droppedBytes: Int = 0
            private set

        fun reset() {
            buffer.clear()
        }

        fun feed(chunk: ByteArray): List<Packet> {
            for (byte in chunk) buffer.add(byte)

            val packets = ArrayList<Packet>(2)
            while (true) {
                // 1) 매직 바이트 위치 찾기 (앞의 쓰레기 바이트는 버린다)
                var start = -1
                for (i in buffer.indices) {
                    if ((buffer[i].toInt() and 0xFF) == MAGIC) {
                        start = i
                        break
                    }
                }
                if (start < 0) {
                    droppedBytes += buffer.size
                    buffer.clear()
                    break
                }
                if (start > 0) {
                    droppedBytes += start
                    buffer.subList(0, start).clear()
                }

                // 2) 헤더가 모일 때까지 대기
                if (buffer.size < 6) break

                val length = (buffer[2].toInt() and 0xFF) or ((buffer[3].toInt() and 0xFF) shl 8)
                val total = length + 6
                if (total > 64 * 1024) {
                    // 말이 안 되는 길이 → 매직 바이트를 하나 버리고 다시 찾는다
                    droppedBytes += 1
                    buffer.removeAt(0)
                    continue
                }
                if (buffer.size < total) break

                // 3) 완성된 프레임 꺼내기
                val frame = ByteArray(total) { buffer[it] }
                buffer.subList(0, total).clear()

                val parsed = parsePacket(frame)
                if (parsed != null) packets.add(parsed.first)
            }
            return packets
        }
    }

    /** 바이트 배열을 소문자 hex 문자열로 */
    fun hex(data: ByteArray): String = data.joinToString("") { "%02x".format(it) }

    /** 썸네일 payload 에서 JPEG(FF D8 … FF D9) 만 잘라 낸다. */
    fun extractJpeg(payload: ByteArray): ByteArray? {
        var start = -1
        for (i in 0 until payload.size - 1) {
            if ((payload[i].toInt() and 0xFF) == 0xFF && (payload[i + 1].toInt() and 0xFF) == 0xD8) {
                start = i
                break
            }
        }
        if (start < 0) return null

        var end = -1
        var i = payload.size - 2
        while (i > start) {
            if ((payload[i].toInt() and 0xFF) == 0xFF && (payload[i + 1].toInt() and 0xFF) == 0xD9) {
                end = i + 2
                break
            }
            i--
        }
        val last = if (end > 0) end else payload.size
        return payload.copyOfRange(start, last)
    }
}

/**
 * M88Pro 안경의 BLE 프로토콜 (2026-12-09 실물 GATT 진단 기준).
 *
 * 진단된 GATT 에는 HeyCyan(`de5bf728`) 대신 아래 세 사설 서비스가 있었다.
 *
 * 1) `000056ff` — iBraceletPlus / SXR "keepfit" SDK 계열의 메인 채널
 *    · `33f3` [write] TX (앱 → 안경), `33f4` [notify] RX (안경 → 앱)
 *    · 20바이트 고정 프레임. byte[0] = opcode, 나머지는 payload 뒤 0 패딩, 다중 바이트는 리틀엔디언.
 *    · `06` 은 안경 버튼/동작 알림이다. payload[1] 이 1=휴대폰 찾기, 2=카메라 셔터,
 *      16=재생/멈춤, 32=다음 곡, 64=이전 곡.
 * 2) `000057ff` — 같은 SDK 의 RAW 데이터 채널 (write `33f5`, notify `33f6`)
 * 3) `0000fa00` — AI 카메라 계열의 Wi-Fi 프로비저닝/상태 채널
 *    · `ea01` [notify], `ea02` [write] (opcode u16 LE + status u8 + 길이 u16 LE + payload)
 *    · `ea05` [read,write] Wi-Fi SSID, `ea06` [read,write] Wi-Fi 비밀번호
 * 4) `0000fef5` — Dialog/Renesas SUOTA(OTA). 절대 쓰지 않는다.
 *
 * 촬영 자체는 안경 하드웨어가 하고, 안경은 버튼이 눌렸다는 사실만 BLE 로 알려 준다.
 * 그래서 앱은 `06 02` 같은 버튼 알림을 받으면 "안경 버튼/촬영 신호 수신" 으로 처리하고,
 * 실제 사진은 갤러리(MediaStore)로 들어오는 것을 받아 제미나이에게 넘긴다.
 */
object M88Pro {

    /** iBraceletPlus / SXR keepfit 메인 서비스 */
    const val SERVICE_MAIN = "000056ff-0000-1000-8000-00805f9b34fb"
    const val CHAR_MAIN_WRITE = "000033f3-0000-1000-8000-00805f9b34fb"
    const val CHAR_MAIN_NOTIFY = "000033f4-0000-1000-8000-00805f9b34fb"

    /** RAW 데이터 채널 */
    const val SERVICE_RAW = "000057ff-0000-1000-8000-00805f9b34fb"
    const val CHAR_RAW_WRITE = "000033f5-0000-1000-8000-00805f9b34fb"
    const val CHAR_RAW_NOTIFY = "000033f6-0000-1000-8000-00805f9b34fb"

    /** AI 카메라 / Wi-Fi 프로비저닝 채널 */
    const val SERVICE_AI = "0000fa00-0000-1000-8000-00805f9b34fb"
    const val CHAR_AI_NOTIFY = "0000ea01-0000-1000-8000-00805f9b34fb"
    const val CHAR_AI_WRITE = "0000ea02-0000-1000-8000-00805f9b34fb"
    const val CHAR_AI_WIFI_SSID = "0000ea05-0000-1000-8000-00805f9b34fb"
    const val CHAR_AI_WIFI_PASSWORD = "0000ea06-0000-1000-8000-00805f9b34fb"

    /** Dialog SUOTA (OTA 전용) */
    const val SERVICE_OTA = "0000fef5-0000-1000-8000-00805f9b34fb"

    /** 메인 채널 프레임 길이 (고정) */
    const val PACKET_SIZE = 20

    // opcode
    const val OP_TIME_SYNC = 0x01
    const val OP_FIND_DEVICE = 0x04
    const val OP_BUTTON_EVENT = 0x06
    const val OP_BATTERY = 0x0B
    const val OP_DEVICE_INFO = 0x0C
    const val OP_KEEPALIVE = 0x3A
    const val OP_APP_ID = 0x48
    const val OP_BIND = 0x4B

    // OP_BUTTON_EVENT(0x06) 의 종류
    const val BUTTON_FIND_PHONE = 0x01
    const val BUTTON_CAMERA_SHUTTER = 0x02
    const val BUTTON_MEDIA_PLAY_PAUSE = 0x10
    const val BUTTON_MEDIA_NEXT = 0x20
    const val BUTTON_MEDIA_PREV = 0x40

    // OP_BIND(0x4B) 동작
    const val BIND_APP_START = 0x01
    const val BIND_SUCCESS = 0x04

    /** 20바이트 고정 프레임 하나를 만든다. */
    fun buildFrame(opcode: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val out = ByteArray(PACKET_SIZE)
        out[0] = (opcode and 0xFF).toByte()
        val count = minOf(payload.size, PACKET_SIZE - 1)
        payload.copyInto(out, 1, 0, count)
        return out
    }

    /** 바인딩 알림: `4B 01 00 01` (앱 시작) */
    fun buildBindFrame(action: Int = BIND_APP_START): ByteArray =
        buildFrame(OP_BIND, byteArrayOf(action.toByte(), 0x00, 0x01))

    /** 앱 식별자: `48` + ASCII 앱 패키지명 (최대 18바이트) */
    fun buildAppIdFrame(appId: String = "com.m88.gemini"): ByteArray {
        val ascii = appId.toByteArray(Charsets.US_ASCII)
        val count = minOf(ascii.size, PACKET_SIZE - 1)
        val payload = ByteArray(count)
        ascii.copyInto(payload, 0, 0, count)
        return buildFrame(OP_APP_ID, payload)
    }

    /** 시간 동기화: `01` + 로컬 epoch 초(u32 LE) + UTC 대비 시간 오프셋 */
    fun buildTimeSyncFrame(nowMillis: Long = System.currentTimeMillis()): ByteArray {
        val offsetSeconds = java.util.TimeZone.getDefault().getOffset(nowMillis) / 1000L
        val localEpoch = (nowMillis / 1000L + offsetSeconds).coerceAtLeast(0L)
        val payload = ByteArray(5)
        payload[0] = (localEpoch and 0xFF).toByte()
        payload[1] = ((localEpoch shr 8) and 0xFF).toByte()
        payload[2] = ((localEpoch shr 16) and 0xFF).toByte()
        payload[3] = ((localEpoch shr 24) and 0xFF).toByte()
        payload[4] = ((offsetSeconds / 3600L) and 0xFF).toByte()
        return buildFrame(OP_TIME_SYNC, payload)
    }

    fun buildBatteryQuery(): ByteArray = buildFrame(OP_BATTERY)

    fun buildDeviceInfoQuery(): ByteArray = buildFrame(OP_DEVICE_INFO)

    fun buildKeepalive(): ByteArray = buildFrame(OP_KEEPALIVE)

    fun buildFindFrame(intensity: Int = 0x0A): ByteArray =
        buildFrame(OP_FIND_DEVICE, byteArrayOf(intensity.coerceIn(1, 255).toByte()))

    /** 바이트 배열을 소문자 hex 문자열로 (진단 로그용) */
    fun hex(data: ByteArray): String = data.joinToString("") { "%02x".format(it) }

    /** 프레임을 20바이트로 맞춘다(짧으면 0 패딩, 길면 자른다). */
    fun normalize(data: ByteArray): ByteArray {
        if (data.size == PACKET_SIZE) return data
        val out = ByteArray(PACKET_SIZE)
        val count = minOf(data.size, PACKET_SIZE)
        data.copyInto(out, 0, 0, count)
        return out
    }

    /** 들어온 알림 하나를 해석한 결과 */
    sealed class Event {
        /** 배터리 percent(+충전 여부는 이 채널에서 오지 않는다) */
        data class Battery(val level: Int) : Event()

        /** 기기 정보 (MAC/펌웨어) */
        data class DeviceInfo(val text: String) : Event()

        /** 안경 버튼/동작 알림 */
        data class Button(val action: Int, val label: String, val raw: ByteArray) : Event()

        /** 명령 응답(에코) */
        data class Ack(val opcode: Int) : Event()

        /** 해석하지 못한 알림 */
        data class Unknown(val opcode: Int, val raw: ByteArray) : Event()
    }

    /** 버튼 동작 이름 */
    fun buttonLabel(action: Int): String = when (action) {
        BUTTON_FIND_PHONE -> "휴대폰 찾기 버튼"
        BUTTON_CAMERA_SHUTTER -> "촬영(셔터) 버튼"
        BUTTON_MEDIA_PLAY_PAUSE -> "음악 재생/멈춤 버튼"
        BUTTON_MEDIA_NEXT -> "다음 곡 버튼"
        BUTTON_MEDIA_PREV -> "이전 곡 버튼"
        else -> "버튼 신호 0x%02X".format(action)
    }

    /** 메인/RAW 채널 알림(20바이트)을 해석한다. */
    fun parseEvent(data: ByteArray): Event {
        if (data.isEmpty()) return Event.Unknown(0, data)
        val frame = normalize(data)
        val opcode = frame[0].toInt() and 0xFF
        return when (opcode) {
            OP_BATTERY -> {
                val level = (frame[1].toInt() and 0xFF).coerceIn(0, 100)
                if (level == 0 && frame.drop(1).all { it == 0.toByte() }) Event.Ack(opcode)
                else Event.Battery(level)
            }

            OP_DEVICE_INFO -> {
                val mac = (3..8).joinToString(":") { "%02X".format(frame[it]) }
                val cid = (frame[9].toInt() and 0xFF) or ((frame[10].toInt() and 0xFF) shl 8)
                val did = (frame[11].toInt() and 0xFF) or ((frame[12].toInt() and 0xFF) shl 8)
                val version = (frame[1].toInt() and 0xFF) or ((frame[2].toInt() and 0xFF) shl 8)
                Event.DeviceInfo(
                    "MAC %s · 펌웨어 %04X%04XV%d".format(mac, cid, did, version)
                )
            }

            OP_BUTTON_EVENT -> {
                val action = frame[1].toInt() and 0xFF
                if (action == 0) Event.Ack(opcode)
                else Event.Button(action, buttonLabel(action), frame.copyOf())
            }

            OP_TIME_SYNC, OP_BIND, OP_APP_ID, OP_FIND_DEVICE, OP_KEEPALIVE -> Event.Ack(opcode)

            else -> Event.Unknown(opcode, frame.copyOf())
        }
    }

    /** opcode 이름 (진단 로그용) */
    fun opcodeName(opcode: Int): String = when (opcode) {
        OP_TIME_SYNC -> "시간동기화"
        OP_FIND_DEVICE -> "기기찾기"
        OP_BUTTON_EVENT -> "버튼/동작"
        OP_BATTERY -> "배터리"
        OP_DEVICE_INFO -> "기기정보"
        OP_KEEPALIVE -> "연결유지"
        OP_APP_ID -> "앱ID"
        OP_BIND -> "바인딩"
        else -> "opcode 0x%02X".format(opcode)
    }

    /** `0000fa00` 알림 한 개 */
    data class AiFrame(
        val opcode: Int,
        val status: Int,
        val payload: ByteArray
    ) {
        fun describe(): String {
            val body = payload.joinToString("") { "%02x".format(it) }
            val asText = runCatching {
                String(payload, Charsets.UTF_8).trim { it < ' ' || it == '\u0000' }
            }.getOrDefault("")
            val readable = asText.isNotBlank() && asText.all {
                it.isLetterOrDigit() || it in " .-_:@/"
            }
            val builder = StringBuilder("opcode=$opcode status=$status 길이=${payload.size}")
            if (body.isNotBlank()) builder.append(" · ").append(body)
            if (readable) builder.append(" (").append(asText).append(")")
            return builder.toString()
        }
    }

    /** `0000fa00` 알림(opcode u16 LE + status u8 + 길이 u16 LE + payload)을 푼다. */
    fun parseAiFrame(data: ByteArray): AiFrame? {
        if (data.size < 5) return null
        val opcode = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        val status = data[2].toInt() and 0xFF
        val length = (data[3].toInt() and 0xFF) or ((data[4].toInt() and 0xFF) shl 8)
        val available = data.size - 5
        val count = when {
            length in 0..available -> length
            else -> available
        }
        val payload = ByteArray(count) { data[5 + it] }
        return AiFrame(opcode, status, payload)
    }
}
