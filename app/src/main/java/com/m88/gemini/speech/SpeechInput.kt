package com.m88.gemini.speech

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.Locale

/**
 * 안드로이드 기본 음성 인식(SpeechRecognizer) 래퍼.
 *
 * - 호출어("자비스") 대기와 텍스트+TTS 모드에서 함께 쓴다.
 * - 한 번 듣고 끝나는 인식기를 **끊기지 않게 다시 시작**하는 것이 핵심이라,
 *   아래를 지킨다.
 *   1. start 직전에 `cancel()` 을 부르지 않는다 (삼성 폰에서 ERROR_CLIENT/ BUSY 연쇄의 주범)
 *   2. 오류 종류별로 다시 시작 간격을 다르게 하고, 연속 실패가 쌓이면 인식기를 새로 만든다
 *   3. `onReadyForSpeech` 가 오지 않으면(죽은 인식기) 6초 뒤 스스로 되살린다
 *
 * SpeechRecognizer 는 메인 스레드에서 만들고 다뤄야 한다.
 */
class SpeechInput(context: Context) {

    interface Listener {
        fun onReady() {}
        fun onPartial(text: String) {}
        fun onFinal(text: String) {}
        fun onLevel(ratio: Float) {}
        fun onError(message: String) {}
    }

    companion object {
        private const val TAG = "SpeechInput"

        /** 조용해서 끝났을 때 — 바로 다시 */
        private const val RESTART_QUIET_MS = 250L

        /** 결과를 받은 뒤 — 잠깐 쉬고 다시 */
        private const val RESTART_AFTER_RESULT_MS = 350L

        /** 바쁨/클라이언트 오류 — 조금 더 */
        private const val RESTART_BUSY_MS = 900L

        /** 네트워크 오류 — 넉넉히 */
        private const val RESTART_NETWORK_MS = 2_500L

        /** 시작했는데 아무 응답이 없을 때 되살리는 시간 */
        private const val WATCHDOG_MS = 6_000L

        /** 연속 실패가 이만큼 쌓이면 인식기를 새로 만든다 */
        private const val RECREATE_AFTER_FAILURES = 3
    }

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())

    private var recognizer: SpeechRecognizer? = null
    private var listener: Listener? = null
    private var continuous = false

    /** 연속으로 실패한 횟수 — 인식기 재생성 판단 */
    private var failures = 0

    /** 지금까지 다시 시작한 횟수 (진단 표시용) */
    var restartCount: Int = 0
        private set

    /** 마지막 오류 문구 (진단 표시용) */
    var lastError: String = ""
        private set

    /** 마지막으로 인식이 살아 있던 시각 */
    var lastHeardAt: Long = 0L
        private set

    @Volatile
    var isListening: Boolean = false
        private set

    private var ready = false

    private val watchdog = Runnable {
        if (!continuous) return@Runnable
        if (isListening && !ready) {
            Log.w(TAG, "인식기 응답 없음 — 다시 시작")
            lastError = "인식기 응답 없음 (자동 재시작)"
            restartNow(RESTART_BUSY_MS, recreate = true)
        }
    }

    fun isAvailable(): Boolean = try {
        SpeechRecognizer.isRecognitionAvailable(appContext)
    } catch (e: Exception) {
        false
    }

    /** 쓸 수 있는 인식 서비스가 있는지 + 이유 */
    fun availabilityText(): String = if (isAvailable()) {
        "음성 인식 사용 가능"
    } else {
        "이 휴대폰에 음성 인식 서비스가 없습니다 (Google 앱/음성 인식 설정 확인)"
    }

    fun start(target: Listener, continuousMode: Boolean = true) {
        listener = target
        continuous = continuousMode
        lastError = ""
        if (!isAvailable()) {
            target.onError("이 기기에서 음성 인식을 쓸 수 없습니다. Google 앱의 음성 인식을 켜거나 키보드로 입력해 주세요.")
            return
        }
        ensureRecognizer(recreate = false)
        startListeningNow()
    }

    /** 감시 루프에서 부르는 복구용 — 꺼져 있으면 다시 켠다. */
    fun ensureRunning(target: Listener, continuousMode: Boolean = true) {
        if (continuous && isListening) {
            listener = target
            return
        }
        if (continuous && !isListening) {
            listener = target
            listener?.let { start(it, continuousMode) }
            return
        }
        start(target, continuousMode)
    }

    fun stop() {
        continuous = false
        isListening = false
        ready = false
        handler.removeCallbacks(watchdog)
        handler.post {
            runCatching { recognizer?.cancel() }
        }
    }

    fun destroy() {
        continuous = false
        isListening = false
        ready = false
        handler.removeCallbacksAndMessages(null)
        val current = recognizer
        recognizer = null
        runCatching { current?.cancel() }
        runCatching { current?.destroy() }
        listener = null
    }

    private fun ensureRecognizer(recreate: Boolean) {
        if (recognizer != null && !recreate) return
        if (recreate) {
            val old = recognizer
            recognizer = null
            runCatching { old?.cancel() }
            runCatching { old?.destroy() }
        }
        recognizer = try {
            SpeechRecognizer.createSpeechRecognizer(appContext).apply {
                setRecognitionListener(internalListener)
            }
        } catch (e: Exception) {
            Log.w(TAG, "인식기 생성 실패", e)
            lastError = "인식기 생성 실패: ${e.message}"
            listener?.onError("음성 인식기를 만들지 못했습니다: ${e.message}")
            null
        }
    }

    private fun buildIntent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ko-KR")
        putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
        // 삼성·구글 인식기에서는 무시되는 경우가 많지만, 지원하면 빨리 끝내 준다.
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_000L)
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 500L)
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1_000L)
    }

    private fun startListeningNow() {
        val current = recognizer ?: run {
            ensureRecognizer(recreate = true)
            recognizer
        } ?: return
        ready = false
        isListening = false
        try {
            // cancel() 을 먼저 부르지 않는다 — 인식기가 아직 정리 중이면 start 가 거부된다.
            current.startListening(buildIntent())
            isListening = true
            lastHeardAt = SystemClock.elapsedRealtime()
            handler.removeCallbacks(watchdog)
            handler.postDelayed(watchdog, WATCHDOG_MS)
        } catch (e: Exception) {
            Log.w(TAG, "음성 인식 시작 실패", e)
            lastError = "시작 실패: ${e.message}"
            isListening = false
            restartNow(RESTART_BUSY_MS, recreate = true)
        }
    }

    private fun restartNow(delayMs: Long, recreate: Boolean) {
        if (!continuous) return
        handler.removeCallbacks(watchdog)
        handler.postDelayed({
            if (!continuous) return@postDelayed
            restartCount += 1
            if (recreate) ensureRecognizer(recreate = true)
            startListeningNow()
        }, delayMs)
    }

    private val internalListener = object : RecognitionListener {

        override fun onReadyForSpeech(params: Bundle?) {
            ready = true
            failures = 0
            lastHeardAt = SystemClock.elapsedRealtime()
            lastError = ""
            handler.removeCallbacks(watchdog)
            listener?.onReady()
        }

        override fun onBeginningOfSpeech() {
            lastHeardAt = SystemClock.elapsedRealtime()
        }

        override fun onRmsChanged(rmsdB: Float) {
            val ratio = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            listener?.onLevel(ratio)
        }

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            isListening = false
        }

        override fun onError(error: Int) {
            isListening = false
            ready = false
            handler.removeCallbacks(watchdog)
            failures += 1
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    // 아무 말이 없었을 뿐 — 조용히 다시 듣는다.
                    restartNow(RESTART_QUIET_MS, recreate = false)
                }

                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    continuous = false
                    lastError = "마이크 권한 없음"
                    listener?.onError("마이크 권한이 없어 음성 인식을 할 수 없습니다.")
                }

                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> {
                    lastError = "네트워크 오류"
                    listener?.onError("음성 인식 네트워크 오류입니다. 잠시 뒤 다시 시도합니다.")
                    restartNow(RESTART_NETWORK_MS, recreate = failures >= 2)
                }

                SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                SpeechRecognizer.ERROR_CLIENT -> {
                    lastError = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                        "인식기 사용 중"
                    } else {
                        "인식기 클라이언트 오류"
                    }
                    restartNow(
                        RESTART_BUSY_MS,
                        recreate = failures >= RECREATE_AFTER_FAILURES
                    )
                }

                SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> {
                    lastError = "요청이 너무 많음"
                    restartNow(3_000L, recreate = true)
                }

                SpeechRecognizer.ERROR_SERVER,
                SpeechRecognizer.ERROR_AUDIO -> {
                    lastError = "인식 서버/오디오 오류 ($error)"
                    restartNow(1_200L, recreate = failures >= RECREATE_AFTER_FAILURES)
                }

                else -> {
                    lastError = "음성 인식 오류 (code=$error)"
                    listener?.onError("음성 인식 오류 (code=$error)")
                    restartNow(RESTART_BUSY_MS, recreate = failures >= RECREATE_AFTER_FAILURES)
                }
            }
        }

        override fun onResults(results: Bundle?) {
            isListening = false
            ready = false
            failures = 0
            handler.removeCallbacks(watchdog)
            val text = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                .orEmpty()
                .trim()
            if (text.isNotBlank()) {
                lastHeardAt = SystemClock.elapsedRealtime()
                listener?.onFinal(text)
            }
            restartNow(RESTART_AFTER_RESULT_MS, recreate = false)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                .orEmpty()
                .trim()
            if (text.isNotBlank()) {
                lastHeardAt = SystemClock.elapsedRealtime()
                listener?.onPartial(text)
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {
            Log.d(TAG, "음성 인식 이벤트: $eventType")
        }
    }

    /** 디버그용 요약 */
    override fun toString(): String =
        String.format(
            Locale.KOREA,
            "SpeechInput(listening=%s, restarts=%d, lastError=%s)",
            isListening,
            restartCount,
            lastError
        )
}
