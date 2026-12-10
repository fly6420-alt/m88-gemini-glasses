package com.m88.gemini.service

/**
 * 안경 버튼(블루투스 미디어 버튼) 정책 — 순수 함수만 모아 두어 단위 테스트로 확인한다.
 *
 * 안경의 터치 버튼은 AVRCP 로 `KEYCODE_MEDIA_PLAY` / `KEYCODE_MEDIA_PLAY_PAUSE` 를 폰에 보낸다.
 * 가로채지 않으면 삼성 뮤직·유튜브 뮤직이 그 신호를 받아 **노래를 재생**해 버린다
 * (v2.3.6 실기기 증상 "안경버튼누르면 노래가 계속 나와").
 *
 * 주의: 폰이 "재생 중"이라고 알리면(우리 세션이 STATE_PLAYING) AVRCP 는 같은 버튼에 `PAUSE` 를 보낸다.
 * 그래서 `PLAY` 계열만 처리하면 **버튼이 아무 반응도 없게** 된다. 두 경우를 모두 앱 동작으로 이어 준다.
 */
object MediaKeyPolicy {

    /** 재생을 시작시킬 수 있는 키 — 누르면 앱 동작을 부르고 조용히 소비한다. */
    private val PLAY_KEYS = setOf(
        android.view.KeyEvent.KEYCODE_MEDIA_PLAY,
        android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        android.view.KeyEvent.KEYCODE_HEADSETHOOK
    )

    /**
     * 재생을 멈추는 키.
     * 우리 세션이 '재생 중'으로 보이므로 안경 버튼은 오히려 이 키를 보낸다 — 앱 동작으로 잇는다.
     */
    private val PAUSE_KEYS = setOf(
        android.view.KeyEvent.KEYCODE_MEDIA_PAUSE,
        android.view.KeyEvent.KEYCODE_MEDIA_STOP
    )

    /** 누르면 앱(사진 설명/대화)을 부르는 키 */
    fun isTriggerKey(keyCode: Int): Boolean = keyCode in PLAY_KEYS || keyCode in PAUSE_KEYS

    /** 음악이 재생되지 않게 조용히 먹어야 하는 키 */
    fun shouldConsume(keyCode: Int): Boolean = isTriggerKey(keyCode)
}
