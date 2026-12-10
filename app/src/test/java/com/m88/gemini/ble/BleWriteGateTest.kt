package com.m88.gemini.ble

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v2.3.8 실기기 버그 고정 테스트.
 *
 * 2026-12-10 22:17 로그: `33f3` 로 `54 05`(사진 개수) → `54 13 01`(안경 Wi-Fi AP 켜기) 을
 * 150ms 간격으로 보냈는데, 안드로이드 13+ BLE 스택이 두 번째 쓰기를
 * `ERROR_GATT_WRITE_REQUEST_BUSY`(201) 로 **즉시** 거절해 안경에는 `54 13 01` 이 닿지 않았다.
 * 이제는 ① 완료 콜백을 기다리고 ② 즉시 거절되면 120/250/400ms 쉬며 최대 4회 다시 보낸다.
 */
class BleWriteGateTest {

    private class Delays {
        val values = ArrayList<Long>()
        val retries = ArrayList<String>()
    }

    private fun gate(delays: Delays) = BleWriteGate(
        sleep = { delays.values += it },
        onRetry = { attempt, status, delayMs -> delays.retries += "$attempt/$status/$delayMs" }
    )

    @Test
    fun `정책 값은 브리프대로 4회 시도와 120-250-400ms 재시도다`() {
        assertEquals(listOf(120L, 250L, 400L), BleWritePolicy.RETRY_DELAYS_MS.toList())
        assertEquals(4, BleWritePolicy.MAX_ATTEMPTS)
        assertEquals(1_500L, BleWritePolicy.ACK_TIMEOUT_MS)
    }

    @Test
    fun `BUSY 로 두 번 거절돼도 세 번째에 나가면 성공이다`() = runBlocking {
        val delays = Delays()
        var calls = 0
        val outcome = gate(delays).write(
            withResponse = true,
            begin = {
                calls++
                if (calls <= 2) WriteStart.Rejected(BleWritePolicy.STATUS_BUSY) else WriteStart.Queued
            },
            awaitAck = { BleWritePolicy.STATUS_SUCCESS }
        )

        assertEquals(WriteOutcome.Ok(attempts = 3, awaited = true), outcome)
        assertEquals(listOf(120L, 250L), delays.values)
        assertEquals(listOf("1/201/120", "2/201/250"), delays.retries)
    }

    @Test
    fun `계속 BUSY 면 4회 시도 후 실패하고 마지막 상태 코드를 남긴다`() = runBlocking {
        val delays = Delays()
        var calls = 0
        val outcome = gate(delays).write(
            withResponse = true,
            begin = {
                calls++
                WriteStart.Rejected(BleWritePolicy.STATUS_BUSY)
            },
            awaitAck = { BleWritePolicy.STATUS_SUCCESS }
        )

        assertEquals(4, calls)
        assertEquals(listOf(120L, 250L, 400L), delays.values)
        val failed = outcome as WriteOutcome.Failed
        assertEquals(WriteOutcome.Failed.Reason.BUSY, failed.reason)
        assertEquals(201, failed.status)
        assertEquals(4, failed.attempts)
        assertTrue(failed.describe().contains("201"))
    }

    @Test
    fun `with-response 는 완료 콜백 시간을 넘겨 기다린다`() = runBlocking {
        val timeouts = ArrayList<Long>()
        val outcome = gate(Delays()).write(
            withResponse = true,
            begin = { WriteStart.Queued },
            awaitAck = { timeoutMs ->
                timeouts += timeoutMs
                null // 콜백이 끝내 오지 않았다
            }
        )

        assertEquals(listOf(1_500L), timeouts)
        val failed = outcome as WriteOutcome.Failed
        assertEquals(WriteOutcome.Failed.Reason.NO_ACK, failed.reason)
        // 시간 초과 뒤에는 다시 보내지 않는다 (같은 프레임이 두 번 닿을 수 있다).
        assertEquals(1, failed.attempts)
    }

    @Test
    fun `안경이 콜백으로 거절하면 실패로 기록한다`() = runBlocking {
        val outcome = gate(Delays()).write(
            withResponse = true,
            begin = { WriteStart.Queued },
            awaitAck = { 133 }
        )

        val failed = outcome as WriteOutcome.Failed
        assertEquals(WriteOutcome.Failed.Reason.ACK_ERROR, failed.reason)
        assertEquals(133, failed.status)
        assertTrue(failed.describe().contains("133"))
    }

    @Test
    fun `WRITE_NO_RESPONSE 는 콜백을 기다리지 않는다`() = runBlocking {
        var asked = false
        val outcome = gate(Delays()).write(
            withResponse = false,
            begin = { WriteStart.Queued },
            awaitAck = {
                asked = true
                BleWritePolicy.STATUS_SUCCESS
            }
        )

        assertEquals(WriteOutcome.Ok(attempts = 1, awaited = false), outcome)
        assertFalse("no-response 쓰기는 콜백을 기다리면 안 된다", asked)
    }

    @Test
    fun `성공한 첫 시도는 재시도 대기가 없다`() = runBlocking {
        val delays = Delays()
        val outcome = gate(delays).write(
            withResponse = true,
            begin = { WriteStart.Queued },
            awaitAck = { BleWritePolicy.STATUS_SUCCESS }
        )

        assertEquals(WriteOutcome.Ok(attempts = 1, awaited = true), outcome)
        assertTrue(delays.values.isEmpty())
        assertTrue(delays.retries.isEmpty())
    }
}
