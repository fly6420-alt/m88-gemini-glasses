package com.m88.gemini.service

import android.view.KeyEvent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 안경 버튼(블루투스 미디어 키) 처리 정책 테스트.
 *
 * v2.3.6 실기기 증상: 안경 버튼을 누르면 폰의 음악(삼성 뮤직·유튜브 뮤직)이 저절로 재생됐다.
 * 재생 계열 키는 **반드시 소비**하고, 그중 재생 키는 앱 동작(사진 설명/대화)으로 이어져야 한다.
 */
class MediaKeyPolicyTest {

    @Test
    fun `재생 키는 소비하고 앱 동작을 부르는 키다`() {
        for (code in listOf(
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_HEADSETHOOK
        )) {
            assertTrue("code=$code 는 소비해야 한다", MediaKeyPolicy.shouldConsume(code))
            assertTrue("code=$code 는 앱 동작을 불러야 한다", MediaKeyPolicy.isTriggerKey(code))
        }
    }

    @Test
    fun `멈춤 키도 소비하고 앱 동작으로 잇는다`() {
        // 우리 세션이 '재생 중'이면 안경 버튼은 PAUSE 를 보낸다 — 그때도 버튼이 반응해야 한다.
        for (code in listOf(KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP)) {
            assertTrue("code=$code 는 소비해야 한다", MediaKeyPolicy.shouldConsume(code))
            assertTrue("code=$code 도 앱 동작을 불러야 한다", MediaKeyPolicy.isTriggerKey(code))
        }
    }

    @Test
    fun `다음 곡-이전 곡-볼륨 키는 건드리지 않는다`() {
        for (code in listOf(
            KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN
        )) {
            assertFalse("code=$code 는 소비하지 않는다", MediaKeyPolicy.shouldConsume(code))
            assertFalse("code=$code 는 앱 동작을 부르지 않는다", MediaKeyPolicy.isTriggerKey(code))
        }
    }
}
