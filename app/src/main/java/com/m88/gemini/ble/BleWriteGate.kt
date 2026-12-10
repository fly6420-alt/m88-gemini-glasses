package com.m88.gemini.ble

import kotlinx.coroutines.delay

/**
 * M88Pro 명령 채널(33f3) BLE 쓰기 정책.
 *
 * 안드로이드 13+ BLE 스택은 이전 `WRITE_TYPE_DEFAULT` 쓰기의 `onCharacteristicWrite()` 가
 * 끝나기 전에 또 쓰면 `ERROR_GATT_WRITE_REQUEST_BUSY`(201) 로 **즉시** 실패한다.
 * v2.3.7 까지는 프레임 사이를 150ms 쉬는 것만으로 다음 프레임을 보내서
 * `54 13 01`(안경 Wi-Fi 켜기) 이 통째로 사라졌다 (2026-12-10 22:17 실기기 로그).
 */
object BleWritePolicy {

    /** `BluetoothGatt.GATT_SUCCESS` */
    const val STATUS_SUCCESS = 0

    /** `BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY` */
    const val STATUS_BUSY = 201

    /** 콜백이 시간 안에 오지 않았다는 표시(실제 안드로이드 상태 코드가 아니다) */
    const val STATUS_NO_ACK = -3

    /** 상태 코드를 돌려주지 않는 API(안드로이드 13 이전 `writeCharacteristic() == false`)의 대체 코드 */
    const val STATUS_WRITE_REJECTED = -1

    /** with-response 쓰기의 `onCharacteristicWrite()` 콜백을 기다리는 최대 시간 */
    const val ACK_TIMEOUT_MS = 1_500L

    /** BUSY 로 즉시 거절됐을 때 다시 시도하기 전 대기 시간 (첫 시도 + 3회 재시도 = 최대 4회) */
    val RETRY_DELAYS_MS = longArrayOf(120L, 250L, 400L)

    /** 한 프레임을 보내기 위해 시도하는 최대 횟수 */
    val MAX_ATTEMPTS: Int get() = RETRY_DELAYS_MS.size + 1

    /** 로그에 쓰는 상태 코드 설명 */
    fun describe(status: Int): String = when (status) {
        STATUS_SUCCESS -> "성공"
        STATUS_BUSY -> "쓰기 대기(BUSY, 201)"
        STATUS_NO_ACK -> "응답 없음"
        STATUS_WRITE_REJECTED -> "쓰기 요청 거부"
        8 -> "GATT 인증 부족(8)"
        133 -> "GATT 오류(133)"
        else -> "status=$status"
    }
}

/** `gatt.writeCharacteristic()` 를 호출한 직후의 결과 */
sealed class WriteStart {
    /** 스택이 받아들였다 (GATT_SUCCESS) */
    object Queued : WriteStart()

    /** 지금 다른 쓰기가 처리 중이라 즉시 거절됐다 (201 BUSY 등) */
    data class Rejected(val status: Int) : WriteStart()
}

/** 한 프레임 쓰기의 최종 결과 */
sealed class WriteOutcome {

    /** 전송 성공. [awaited] 는 안경의 `onCharacteristicWrite()` 확인까지 받았는지 여부 */
    data class Ok(val attempts: Int, val awaited: Boolean) : WriteOutcome()

    /** 전송 실패 */
    data class Failed(
        val attempts: Int,
        val status: Int,
        val reason: Reason
    ) : WriteOutcome() {

        enum class Reason {
            /** 재시도해도 계속 BUSY 로 즉시 거절됐다 */
            BUSY,

            /** 스택에 들어갔지만 안경이 정해진 시간 안에 쓰기 완료를 알려 주지 않았다 */
            NO_ACK,

            /** 안경이 쓰기를 받아들이지 않았다 (status != GATT_SUCCESS) */
            ACK_ERROR
        }

        /** 로그에 남길 실패 사유 */
        fun describe(): String = when (reason) {
            Reason.BUSY ->
                "BLE 쓰기가 계속 대기 중이라 " + attempts + "회 시도 후 포기 (" +
                    BleWritePolicy.describe(status) + ")"

            Reason.NO_ACK ->
                "안경이 쓰기 완료를 알려 주지 않음 (" + attempts + "회 시도, " +
                    BleWritePolicy.ACK_TIMEOUT_MS + "ms 대기)"

            Reason.ACK_ERROR ->
                "안경이 쓰기를 거절 (" + BleWritePolicy.describe(status) + ", " +
                    attempts + "회 시도)"
        }
    }
}

/**
 * BLE 쓰기 하나를 "즉시 실패면 잠깐 쉬었다 재시도, with-response 면 콜백까지 대기" 규칙으로 처리한다.
 *
 * 안드로이드 프레임워크에 붙지 않은 순수 코틀린이라 단위 테스트로 규칙을 검증한다
 * (`BleWriteGateTest`).
 */
class BleWriteGate(
    private val ackTimeoutMs: Long = BleWritePolicy.ACK_TIMEOUT_MS,
    private val retryDelaysMs: LongArray = BleWritePolicy.RETRY_DELAYS_MS,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val onRetry: (attempt: Int, status: Int, delayMs: Long) -> Unit = { _, _, _ -> }
) {

    /**
     * [begin] 으로 쓰기를 시작하고, 필요하면 [awaitAck] 로 완료 콜백을 기다린다.
     *
     * @param withResponse true 면 `WRITE_TYPE_DEFAULT` — [awaitAck] 가 돌려주는 status 가
     *   `GATT_SUCCESS` 여야 성공으로 본다. false 면 `WRITE_TYPE_NO_RESPONSE` 라 콜백을 기다리지 않는다.
     * @param begin 스택에 쓰기를 넣는다. BUSY 로 거절되면 [WriteStart.Rejected] 를 돌려준다.
     * @param awaitAck 콜백 status 를 기다린다. 시간 안에 오지 않으면 null.
     */
    suspend fun write(
        withResponse: Boolean,
        begin: () -> WriteStart,
        awaitAck: suspend (Long) -> Int?
    ): WriteOutcome {
        var attempts = 0
        while (true) {
            attempts++
            val start = begin()
            if (start is WriteStart.Rejected) {
                // 스택이 다른 쓰기를 처리 중이다 — 조금 쉬었다 다시 넣는다.
                val delayMs = retryDelaysMs.getOrNull(attempts - 1)
                    ?: return WriteOutcome.Failed(
                        attempts,
                        start.status,
                        WriteOutcome.Failed.Reason.BUSY
                    )
                onRetry(attempts, start.status, delayMs)
                sleep(delayMs)
                continue
            }

            // WRITE_NO_RESPONSE 는 콜백이 오지 않으므로 스택이 받아들인 것으로 끝낸다.
            if (!withResponse) return WriteOutcome.Ok(attempts, awaited = false)

            val status = awaitAck(ackTimeoutMs)
                ?: return WriteOutcome.Failed(
                    attempts,
                    BleWritePolicy.STATUS_NO_ACK,
                    WriteOutcome.Failed.Reason.NO_ACK
                )
            if (status == BleWritePolicy.STATUS_SUCCESS) {
                return WriteOutcome.Ok(attempts, awaited = true)
            }
            // 콜백이 왔는데 실패 — 프레임이 이미 안경에 닿았을 수 있어 다시 보내지 않는다
            // (같은 명령을 두 번 보내면 Wi-Fi 켜기·끄기가 뒤집힐 수 있다).
            return WriteOutcome.Failed(
                attempts,
                status,
                WriteOutcome.Failed.Reason.ACK_ERROR
            )
        }
    }
}
