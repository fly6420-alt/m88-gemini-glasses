package com.m88.gemini.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v2.3.9 — 화면이 꺼져도 안경 버튼으로 사진 설명을 하려면 서비스가 살아 있어야 한다.
 * (서비스가 없으면 프로세스가 백그라운드가 되어 안경 Wi-Fi(AP) 접속이 즉시 거절된다)
 */
class StandbyPolicyTest {

    @Test
    fun `안경이 붙어 있고 백그라운드 실행이 켜져 있으면 대기 중에도 서비스를 유지한다`() {
        assertTrue(
            StandbyPolicy.keepService(
                backgroundMode = true,
                bleConnected = true,
                sessionActive = false
            )
        )
    }

    @Test
    fun `대화 중에는 대화 쪽에서 서비스를 관리하므로 여기서는 맡지 않는다`() {
        assertFalse(
            StandbyPolicy.keepService(
                backgroundMode = true,
                bleConnected = true,
                sessionActive = true
            )
        )
    }

    @Test
    fun `백그라운드 실행을 껐거나 안경이 끊기면 서비스를 남기지 않는다`() {
        assertFalse(
            StandbyPolicy.keepService(
                backgroundMode = false,
                bleConnected = true,
                sessionActive = false
            )
        )
        assertFalse(
            StandbyPolicy.keepService(
                backgroundMode = true,
                bleConnected = false,
                sessionActive = false
            )
        )
    }

    @Test
    fun `대기 알림 문구는 안경이 붙어 있을 때 버튼 대기 중임을 알려 준다`() {
        assertEquals("안경 연결됨 · 버튼 대기 중", StandbyPolicy.idleNotification(true, true))
        assertEquals("대기 중", StandbyPolicy.idleNotification(true, false))
        assertEquals("대기 중", StandbyPolicy.idleNotification(false, true))
    }
}
