package com.m88.gemini.speech

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.Locale

/**
 * 안드로이드 기본 음성 인식(SpeechRecognizer).
 *
 * Gemini Live 실시간 대화가 막혔을 때 '텍스트 + TTS' 모드에서 사용자의 말을 글자로 받아
 * REST API 로 보내기 위해 쓴다. 결과가 나오면 [Listener.onFinal] 로 넘기고,
 * 계속 듣기 모드면 잠시 뒤 다시 듣기 시작한다.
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
        private const val RESTART_DELAY_MS = 600L
    }

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())

    private var recognizer: SpeechRecognizer? = null
    private var listener: Listener? = null
    private var continuous = true

    @Volatile
    var isListening: Boolean = false
        private set

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(appContext)

    fun start(target: Listener, continuousMode: Boolean = true) {
        if (!isAvailable()) {
            target.onError("이 기기에서 음성 인식을 쓸 수 없습니다. 키보드로 입력해 주세요.")
            return
        }
        listener = target
        continuous = continuousMode
        ensureRecognizer()
        startListeningNow()
    }

    fun stop() {
        continuous = false
        isListening = false
        handler.post {
            runCatching { recognizer?.cancel() }
        }
    }

    fun destroy() {
        continuous = false
        isListening = false
        handler.removeCallbacksAndMessages(null)
        val current = recognizer
        recognizer = null
        runCatching { current?.cancel() }
        runCatching { current?.destroy() }
        listener = null
    }

    private fun ensureRecognizer() {
        if (recognizer != null) return
        recognizer = SpeechRecognizer.createSpeechRecognizer(appContext).apply {
            setRecognitionListener(internalListener)
        }
    }

    private fun startListeningNow() {
        val current = recognizer ?: return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 800L)
        }
        try {
            current.cancel()
            current.startListening(intent)
            isListening = true
        } catch (e: Exception) {
            Log.w(TAG, "음성 인식 시작 실패", e)
            listener?.onError("음성 인식을 시작하지 못했습니다: ${e.message}")
        }
    }

    private fun scheduleRestart() {
        if (!continuous) return
        handler.postDelayed({
            if (continuous) startListeningNow()
        }, RESTART_DELAY_MS)
    }

    private val internalListener = object : RecognitionListener {

        override fun onReadyForSpeech(params: Bundle?) {
            listener?.onReady()
        }

        override fun onBeginningOfSpeech() {}

        override fun onRmsChanged(rmsdB: Float) {
            // 대략 -2 ~ 10 dB 범위를 0~1 로 바꾼다.
            val ratio = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            listener?.onLevel(ratio)
        }

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {}

        override fun onError(error: Int) {
            isListening = false
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                    // 조용했거나 잠깐 바빴던 것 — 다시 듣는다.
                    scheduleRestart()
                }

                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    listener?.onError("마이크 권한이 없어 음성 인식을 할 수 없습니다.")
                }

                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> {
                    listener?.onError("음성 인식 네트워크 오류입니다. 잠시 뒤 다시 시도합니다.")
                    scheduleRestart()
                }

                SpeechRecognizer.ERROR_CLIENT -> {
                    scheduleRestart()
                }

                else -> {
                    listener?.onError("음성 인식 오류 (code=$error)")
                    scheduleRestart()
                }
            }
        }

        override fun onResults(results: Bundle?) {
            isListening = false
            val text = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                .orEmpty()
                .trim()
            if (text.isNotBlank()) {
                listener?.onFinal(text)
            }
            scheduleRestart()
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                .orEmpty()
                .trim()
            if (text.isNotBlank()) listener?.onPartial(text)
        }

        override fun onEvent(eventType: Int, params: Bundle?) {
            // 알 수 없는 이벤트는 무시한다. (권한 부족은 onError 로도 전달된다)
            Log.d(TAG, "음성 인식 이벤트: $eventType")
        }
    }

    /** 디버그용 요약 */
    override fun toString(): String =
        String.format(Locale.KOREA, "SpeechInput(listening=%s)", isListening)
}
