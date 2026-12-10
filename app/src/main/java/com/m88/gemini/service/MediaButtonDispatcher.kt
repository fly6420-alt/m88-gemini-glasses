package com.m88.gemini.service

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * 안경(블루투스 이어폰형) 버튼 처리.
 *
 *  - 한 번 누름: 대화 중이면 대화 켜고 끄기, **대기 중이면 방금 사진을 바로 설명**
 *  - 두 번 누름: 즉시 사진 촬영 + 분석
 *
 * 한 번과 두 번을 구분해야 해서, 첫 누름은 [DOUBLE_WINDOW_MS] 만큼 기다렸다가 실행한다.
 * 서비스(미디어 세션)와 액티비티(onKeyDown)가 같은 객체를 써서 어디서 눌러도 동작이 같다.
 */
object MediaButtonDispatcher {

    private const val DOUBLE_WINDOW_MS = 420L

    private val handler = Handler(Looper.getMainLooper())

    private var lastPressAt = 0L
    private var pendingSingle: Runnable? = null

    /** 안경 버튼이 눌렸을 때 (KEY_DOWN 만) */
    fun onPress() {
        val now = SystemClock.elapsedRealtime()
        val isDouble = now - lastPressAt in 1..650L
        lastPressAt = now

        if (isDouble) {
            pendingSingle?.let { handler.removeCallbacks(it) }
            pendingSingle = null
            SessionBridge.actions?.onCapture()
            return
        }

        val single = Runnable {
            pendingSingle = null
            SessionBridge.actions?.onGlassesButton()
        }
        pendingSingle = single
        handler.postDelayed(single, DOUBLE_WINDOW_MS)
    }

    fun cancel() {
        pendingSingle?.let { handler.removeCallbacks(it) }
        pendingSingle = null
    }
}
