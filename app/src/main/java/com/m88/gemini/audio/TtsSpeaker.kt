package com.m88.gemini.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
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

    private val audioManager: AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    /** 이번 발화를 위해 잡아 둔 오디오 포커스 (끝나면 반납한다) */
    private var focusRequest: AudioFocusRequest? = null

    /** 다른 앱(통화 등)이 오디오를 가져가면 읽기를 멈춘다. */
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            mainHandler.post { stop() }
        }
    }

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
        // 스피커·블루투스(안경) 출력을 '음성' 으로 알려 준다 — 미디어 스트림으로 나가도
        // 안경 A2DP 스피커에서 또렷하게 들리고, 다른 앱 음악은 잠깐 줄어든다.
        runCatching { current.setAudioAttributes(audioAttributes()) }
        requestFocus()
        val params = Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, streamType)
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume)
        }
        val mode = if (interrupt) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val result = current.speak(clean, mode, params, UTTERANCE_ID)
        if (result != TextToSpeech.SUCCESS) {
            abandonFocus()
            listener?.onTtsError("음성 합성을 시작하지 못했습니다.")
        }
    }

    fun stop() {
        runCatching { engine?.stop() }
        pendingText = null
        isSpeaking = false
        abandonFocus()
    }

    /** 지금 설정에 맞는 오디오 속성 — 통화 경로면 통화용, 아니면 미디어(음성)용 */
    private fun audioAttributes(): AudioAttributes {
        val usage = if (streamType == AudioManager.STREAM_VOICE_CALL) {
            AudioAttributes.USAGE_VOICE_COMMUNICATION
        } else {
            AudioAttributes.USAGE_MEDIA
        }
        return AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }

    /**
     * 말하는 짧은 동안만 오디오 포커스를 잡는다 (AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).
     * 포커스가 없어도 읽기는 하되, 있으면 안드로이드가 안경(A2DP) 출력을 확실히 잡아 준다.
     */
    private fun requestFocus() {
        val manager = audioManager ?: return
        if (focusRequest != null) return
        val request = AudioFocusRequest.Builder(
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
        )
            .setAudioAttributes(audioAttributes())
            .setOnAudioFocusChangeListener(focusListener, mainHandler)
            .setWillPauseWhenDucked(false)
            .build()
        focusRequest = request
        runCatching { manager.requestAudioFocus(request) }
    }

    private fun abandonFocus() {
        val manager = audioManager
        val request = focusRequest
        focusRequest = null
        if (manager == null || request == null) return
        runCatching { manager.abandonAudioFocusRequest(request) }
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
        runCatching { current.setAudioAttributes(audioAttributes()) }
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
            abandonFocus()
            mainHandler.post { listener?.onTtsDone() }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            isSpeaking = false
            abandonFocus()
            mainHandler.post { listener?.onTtsError("음성 합성 중 오류가 났습니다.") }
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            isSpeaking = false
            abandonFocus()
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
