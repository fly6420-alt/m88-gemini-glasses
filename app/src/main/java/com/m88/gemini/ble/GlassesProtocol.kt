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
