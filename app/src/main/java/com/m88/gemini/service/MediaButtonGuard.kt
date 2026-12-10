package com.m88.gemini.service

import android.content.Context
import android.content.Intent
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.util.Log
import android.view.KeyEvent
import androidx.core.content.IntentCompat

/**
 * 안경 버튼(블루투스 AVRCP)이 폰의 음악 앱을 깨우지 못하게 막는 문지기.
 *
 * 안경의 터치 버튼은 `KEYCODE_MEDIA_PLAY` / `KEYCODE_MEDIA_PLAY_PAUSE` 를 보내는데,
 * 이 신호는 원래 "마지막으로 재생하던 앱"으로 간다. 그래서 안경 버튼을 누르면
 * 삼성 뮤직·유튜브 뮤직이 노래를 틀어 버렸다 (v2.3.6 실기기 증상).
 *
 * 해결: 설정이 켜져 있고 안경이 연결되어 있는 동안 **우리 앱의 [MediaSession] 을 활성**으로 두고,
 * 재생 계열 키를 우리가 받아 소비(`return true`)한다. 외부 라이브러리 없이 표준 API(21+)만 쓴다.
 *
 *  - `STATE_PLAYING` 으로 두는 이유: 안드로이드는 "재생 중"인 세션을 미디어 버튼의 주인으로 고른다.
 *    `STATE_PAUSED`/`STATE_STOPPED` 로 두면 삼성 뮤직 같은 다른 세션이 계속 신호를 받는다.
 *    (우리는 실제로 소리를 내지 않으므로 알림·락스크린에는 "재생 중"으로만 보인다)
 *  - `PLAY`/`PLAY_PAUSE`/`HEADSETHOOK` 은 [MediaButtonDispatcher] 로 넘겨 앱 동작(사진 설명/대화)을 부른다.
 *  - `PAUSE`/`STOP` 도 같이 잇는다 — 우리 세션이 '재생 중'이면 안경은 같은 버튼에 `PAUSE` 를 보낸다.
 *  - 그 밖의 키(다음 곡 등)는 건드리지 않고 넘긴다.
 *
 * Gemini 음성 재생(`AudioTrack`/`TtsSpeaker`, `STREAM_MUSIC`)과는 무관하다 — 재생 상태만 알려 줄 뿐
 * 오디오 포커스나 출력 경로를 건드리지 않는다.
 */
object MediaButtonGuard {

    private const val TAG = "MediaButtonGuard"

    /** 사용자 설정 "안경 버튼으로 음악 재생 막기" (기본 켜짐) */
    @Volatile
    var enabled: Boolean = true
        private set

    private var session: MediaSession? = null

    fun isActive(): Boolean = session != null

    fun setEnabled(enabled: Boolean) {
        this.enabled = enabled
        if (!enabled) stop()
    }

    /** 안경이 연결되어 있는 동안 부른다. 설정이 꺼져 있으면 아무것도 하지 않는다. */
    fun start(context: Context) {
        if (!enabled) return
        if (session != null) return
        val app = context.applicationContext
        runCatching {
            val guard = MediaSession(app, "M88GeminiButtonGuard")
            guard.setFlags(
                MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
            )
            guard.setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val event = IntentCompat.getParcelableExtra(
                        mediaButtonIntent,
                        Intent.EXTRA_KEY_EVENT,
                        KeyEvent::class.java
                    ) ?: return true
                    if (event.action != KeyEvent.ACTION_DOWN) return true
                    if (event.repeatCount > 0) return true
                    if (!MediaKeyPolicy.shouldConsume(event.keyCode)) {
                        return super.onMediaButtonEvent(mediaButtonIntent)
                    }
                    if (MediaKeyPolicy.isTriggerKey(event.keyCode)) {
                        MediaButtonDispatcher.onPress()
                    }
                    // 재생 계열 키는 여기서 끝낸다 — 음악 앱으로 넘어가지 않는다.
                    return true
                }
            })
            guard.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(
                        PlaybackState.ACTION_PLAY or
                            PlaybackState.ACTION_PLAY_PAUSE or
                            PlaybackState.ACTION_PAUSE
                    )
                    .setState(
                        PlaybackState.STATE_PLAYING,
                        PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                        1f
                    )
                    .build()
            )
            guard.isActive = true
            session = guard
            Log.d(TAG, "안경 버튼 음악 재생 차단을 켰습니다.")
        }.onFailure { Log.w(TAG, "미디어 세션을 만들지 못했습니다.", it) }
    }

    fun stop() {
        val guard = session ?: return
        session = null
        runCatching {
            guard.isActive = false
            guard.release()
        }
        Log.d(TAG, "안경 버튼 음악 재생 차단을 껐습니다.")
    }
}
