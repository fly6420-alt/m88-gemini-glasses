package com.m88.gemini.audio

import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale

/**
 * 안드로이드 기본 음성 합성(TextToSpeech).
 *
 *  - Live 오디오를 쓸 수 없을 때의 답변 출력 (텍스트 + TTS 모드)
 *  - 대화 기록의 '다시 듣기'
 *  - 목소리·음량·말하기 속도·음높이 설정 반영
 */
class TtsSpeaker(context: Context) {

    interface Listener {
        fun onTtsStart() {}
        fun onTtsDone() {}
        fun onTtsError(message: String) {}
    }

    companion object {
        private const val TAG = "TtsSpeaker"
        private const val UTTERANCE_ID = "m88-tts"
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var volume: Float = 1.0f

    @Volatile
    var rate: Float = 0.85f

    @Volatile
    var pitch: Float = 1.0f

    @Volatile
    private var voiceName: String = ""

    /** 안경(통화 경로)으로 들리게 하려면 STREAM_VOICE_CALL, 아니면 STREAM_MUSIC */
    @Volatile
    var streamType: Int = AudioManager.STREAM_MUSIC

    private var engine: TextToSpeech? = null
    private var initializing = false
    private var pendingText: String? = null
    private var listener: Listener? = null

    @Volatile
    var isSpeaking: Boolean = false
        private set

    @Volatile
    var ready: Boolean = false
        private set

    fun setListener(value: Listener?) {
        listener = value
    }

    /** 목소리·속도·음높이·음량을 적용한다. 이미 말하는 중이면 다음 문장부터 반영된다. */
    fun applySettings(
        volume: Float,
        rate: Float,
        pitch: Float,
        voice: String = voiceName
    ) {
        this.volume = volume.coerceIn(0f, 1f)
        this.rate = rate.coerceIn(0.4f, 2.0f)
        this.pitch = pitch.coerceIn(0.4f, 2.0f)
        if (voice.isNotBlank()) voiceName = voice
        val current = engine ?: return
        if (!ready) return
        runCatching {
            current.setSpeechRate(this.rate)
            current.setPitch(this.pitch)
        }
        if (voiceName.isNotBlank()) {
            runCatching {
                current.voices?.firstOrNull { it.name == voiceName }?.let { current.voice = it }
            }
        }
    }

    /** 음성 엔진을 미리 준비한다(목소리 목록을 읽기 전에 필요). */
    fun prepare() {
        ensureEngine()
    }

    /** 문장을 읽는다. 이전에 읽던 말은 끊는다(interrupt=true). */
    fun speak(text: String, interrupt: Boolean = true) {
        val clean = cleanText(text)
        if (clean.isBlank()) return
        val current = engine
        if (current == null || !ready) {
            pendingText = clean
            ensureEngine()
            return
        }
        current.setSpeechRate(rate)
        current.setPitch(pitch)
        val params = Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, streamType)
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume)
        }
        val mode = if (interrupt) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val result = current.speak(clean, mode, params, UTTERANCE_ID)
        if (result != TextToSpeech.SUCCESS) {
            listener?.onTtsError("음성 합성을 시작하지 못했습니다.")
        }
    }

    fun stop() {
        runCatching { engine?.stop() }
        pendingText = null
        isSpeaking = false
    }

    /** 이 기기에서 쓸 수 있는 한국어 목소리 이름 목록 */
    fun koreanVoices(): List<String> {
        val current = engine ?: return emptyList()
        if (!ready) return emptyList()
        return runCatching {
            current.voices
                ?.filter { it.locale.language == Locale.KOREAN.language }
                ?.map { it.name }
                ?.sorted()
                ?: emptyList()
        }.getOrDefault(emptyList())
    }

    fun shutdown() {
        stop()
        runCatching { engine?.shutdown() }
        engine = null
        ready = false
        initializing = false
    }

    private fun ensureEngine() {
        if (engine != null || initializing) return
        initializing = true
        Log.d(TAG, "TextToSpeech 초기화")
        val created = TextToSpeech(appContext) { status -> onInit(status) }
        engine = created
    }

    private fun onInit(status: Int) {
        initializing = false
        val current = engine
        if (current == null) return
        if (status != TextToSpeech.SUCCESS) {
            listener?.onTtsError("이 기기에서 음성 합성을 쓸 수 없습니다. (status=$status)")
            return
        }
        val language = current.setLanguage(Locale.KOREAN)
        if (language == TextToSpeech.LANG_MISSING_DATA || language == TextToSpeech.LANG_NOT_SUPPORTED) {
            current.setLanguage(Locale.getDefault())
            listener?.onTtsError("한국어 음성 데이터가 없어 기본 언어로 읽습니다.")
        }
        current.setSpeechRate(rate)
        current.setPitch(pitch)
        current.setOnUtteranceProgressListener(progressListener)
        ready = true
        val queued = pendingText
        pendingText = null
        if (queued != null) speak(queued)
    }

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            isSpeaking = true
            mainHandler.post { listener?.onTtsStart() }
        }

        override fun onDone(utteranceId: String?) {
            isSpeaking = false
            mainHandler.post { listener?.onTtsDone() }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            isSpeaking = false
            mainHandler.post { listener?.onTtsError("음성 합성 중 오류가 났습니다.") }
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            isSpeaking = false
            mainHandler.post { listener?.onTtsError("음성 합성 오류 (code=$errorCode)") }
        }
    }

    /** 화면이 없으니 마크다운·이모지·글머리표는 소리 내어 읽지 않게 정리한다. */
    private fun cleanText(text: String): String {
        var value = text
        value = value.replace(Regex("\\*\\*|__|`{1,3}|#{1,6}\\s?"), "")
        value = value.replace(Regex("^\\s*[-•*]\\s*", RegexOption.MULTILINE), "")
        value = value.replace(Regex("[\\uD83C-\\uDBFF\\uDC00-\\uDFFF]+"), "")
        value = value.replace(Regex("\\s+"), " ")
        return value.trim()
    }
}
