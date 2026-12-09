package com.m88.gemini.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Process
import android.os.SystemClock
import android.util.Log

/**
 * 마이크에서 16kHz / 16bit / 모노 PCM 을 읽어 [onChunk] 로 넘긴다.
 * 40ms(1,280바이트) 단위로 잘라 보낸다. (Gemini Live 권장: 20~100ms)
 *
 *  - [onVoiceActivity]: 말을 시작/멈춤을 알린다 (VAD)
 *  - [onSpeechEnd]: 무음이 [silenceMs] 이상 이어져 말이 끝난 것으로 보일 때 한 번 알린다
 *  - [setMuted]: 안경 버튼으로 마이크만 잠깐 끌 때 쓴다 (무음 PCM 을 보내 스트림은 유지)
 *  - [holdEchoGate]: AI 목소리가 스피커(안경)로 나가는 동안 마이크 입력을 막는다 (에코 방지)
 */
class PcmRecorder(
    private val onChunk: (ByteArray) -> Unit,
    private val onError: (String) -> Unit,
    private val silenceMs: Long = 800L,
    private val onVoiceActivity: ((speaking: Boolean, levelRatio: Float) -> Unit)? = null,
    private val onSpeechEnd: (() -> Unit)? = null,
    /**
     * true 면 통화용 소스(VOICE_COMMUNICATION)를 쓴다 — 안경 마이크(통화모드/SCO)를 쓸 때만.
     *
     * 폰 마이크 + 안경 스피커(A2DP 미디어)로 쓰는 기본 모드에서는 **반드시 MIC** 를 써야 한다.
     * VOICE_COMMUNICATION 은 안드로이드가 안경을 '통화 중' 으로 잡게 만들어 M88Pro 본체
     * 촬영 버튼이 잠기는 원인이 된다. 그 모드의 에코는 [holdEchoGate] 소프트웨어 게이트로 막는다.
     */
    private val useVoiceCommunicationSource: Boolean = false
) {

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val CHUNK_BYTES = 1_280 // 40ms
        private const val CHUNK_MS = 40L
        private const val TAG = "PcmRecorder"

        /**
         * AI 소리가 끝난 뒤에도 이만큼은 더 막는다.
         * 안경 블루투스(A2DP) 소리는 실제로 150~300ms 늦게 들리므로, 마지막 단어가 마이크로
         * 되돌아 들어오지 않도록 꼬리 시간을 넉넉히 둔다.
         */
        const val ECHO_COOLDOWN_MS = 500L
    }

    private var audioRecord: AudioRecord? = null
    private var thread: Thread? = null
    private val detector = VoiceActivityDetector(silenceMs = silenceMs)

    @Volatile
    private var running = false

    @Volatile
    private var muted = false

    /** 이 시각까지는 마이크 소리를 버리고 무음을 보낸다 (에코 방지 게이트) */
    @Volatile
    private var gateUntilMs = 0L

    /** 하드웨어 에코 제거(AEC)가 실제로 켜졌는지 (진단 표시용) */
    @Volatile
    var aecActive: Boolean = false
        private set

    private var echoCanceler: AcousticEchoCanceler? = null

    val isMuted: Boolean get() = muted

    /** 지금 에코 방지 게이트가 닫혀 있는지 (마이크 소리를 버리는 중) */
    val isGated: Boolean get() = SystemClock.elapsedRealtime() < gateUntilMs

    fun setMuted(value: Boolean) {
        muted = value
    }

    /**
     * AI 가 말하는 동안 이 함수를 계속 불러 게이트를 닫아 둔다.
     * 마지막으로 부른 시각에서 [cooldownMs] 뒤에 저절로 열리므로, 재생이 끝나면
     * 꼬리 지연만큼 더 막았다가 풀린다.
     */
    fun holdEchoGate(cooldownMs: Long = ECHO_COOLDOWN_MS) {
        val until = SystemClock.elapsedRealtime() + cooldownMs
        if (until > gateUntilMs) gateUntilMs = until
    }

    /** 게이트를 즉시 연다 (설정을 끄거나 세션을 끝낼 때) */
    fun releaseEchoGate() {
        gateUntilMs = 0L
    }

    fun start(): Boolean {
        if (running) return true

        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            onError("마이크 버퍼 크기를 계산할 수 없습니다. (${minBuffer})")
            return false
        }
        val bufferSize = maxOf(minBuffer * 2, CHUNK_BYTES * 4)

        // 폰 마이크 모드(기본)에서는 MIC — 안경이 '통화 중' 으로 잡혀 촬영 버튼이 잠기는 것을 막는다.
        // 안경 마이크(통화모드)를 켰을 때만 VOICE_COMMUNICATION(SCO + 플랫폼 AEC)을 쓴다.
        val preferred = if (useVoiceCommunicationSource) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.MIC
        }
        val record = createRecord(preferred, bufferSize)
            ?: createRecord(MediaRecorder.AudioSource.MIC, bufferSize)

        if (record == null) {
            onError("마이크를 열 수 없습니다. 마이크 권한과 다른 앱의 마이크 사용 여부를 확인하세요.")
            return false
        }

        try {
            record.startRecording()
        } catch (e: Exception) {
            onError("녹음을 시작할 수 없습니다: ${e.message}")
            record.release()
            return false
        }

        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            onError("녹음 상태가 아닙니다. 다른 앱이 마이크를 쓰고 있는지 확인하세요.")
            record.release()
            return false
        }

        audioRecord = record
        running = true
        muted = false
        detector.reset()
        enableEchoCanceler(record)
        thread = Thread({ readLoop(record) }, "PcmRecorder").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        return true
    }

    @SuppressLint("MissingPermission")
    private fun createRecord(source: Int, bufferSize: Int): AudioRecord? {
        return try {
            val record = AudioRecord.Builder()
                .setAudioSource(source)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)
                .build()
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                null
            } else {
                record
            }
        } catch (e: SecurityException) {
            onError("마이크 권한이 없습니다.")
            null
        } catch (e: Exception) {
            Log.w(TAG, "AudioRecord 생성 실패 (source=$source)", e)
            null
        }
    }

    /**
     * 통화용 소스(VOICE_COMMUNICATION)를 쓰면 대부분 기기에서 플랫폼 AEC 가 함께 켜진다.
     * 한 번 더 AcousticEchoCanceler 를 직접 켜 보고, 없으면 조용히 넘어간다.
     * (A2DP 스피커로 나간 소리는 이 AEC 로 잡히지 않으므로, 소프트웨어 게이트와 함께 쓴다)
     */
    private fun enableEchoCanceler(record: AudioRecord) {
        releaseEchoCanceler()
        if (!useVoiceCommunicationSource) {
            // MIC 소스 세션에는 플랫폼 AEC 기준 신호가 없어 의미가 없다 — 소프트웨어 게이트로 막는다.
            Log.d(TAG, "폰 마이크(MIC) 모드 — 소프트웨어 에코 게이트 사용")
            return
        }
        val available = runCatching { AcousticEchoCanceler.isAvailable() }.getOrDefault(false)
        if (!available) {
            aecActive = false
            Log.d(TAG, "하드웨어 AEC 없음 — 소프트웨어 에코 게이트만 사용")
            return
        }
        try {
            val canceler = AcousticEchoCanceler.create(record.audioSessionId)
            if (canceler != null) {
                canceler.enabled = true
                echoCanceler = canceler
                aecActive = canceler.enabled
                Log.d(TAG, "하드웨어 AEC 활성: $aecActive")
            }
        } catch (e: Exception) {
            aecActive = false
            Log.w(TAG, "AEC 켜기 실패", e)
        }
    }

    private fun releaseEchoCanceler() {
        val canceler = echoCanceler
        echoCanceler = null
        aecActive = false
        if (canceler != null) {
            runCatching { canceler.enabled = false }
            runCatching { canceler.release() }
        }
    }

    private fun readLoop(record: AudioRecord) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val buffer = ByteArray(CHUNK_BYTES)
        val silence = ByteArray(CHUNK_BYTES)
        var wasSpeaking = false
        var wasGated = false
        while (running) {
            val read = try {
                record.read(buffer, 0, buffer.size)
            } catch (e: Exception) {
                Log.w(TAG, "read 실패", e)
                -1
            }
            if (read > 0) {
                // 에코 방지 게이트: AI(또는 TTS) 소리가 스피커로 나가는 동안과 그 직후에는
                // 마이크 소리를 버리고 무음을 보낸다. 들어온 소리로 VAD 를 돌리지도 않는다.
                if (isGated) {
                    if (!wasGated) {
                        wasGated = true
                        detector.reset()
                        if (wasSpeaking) {
                            wasSpeaking = false
                            onVoiceActivity?.invoke(false, 0f)
                        }
                    }
                    onChunk(silence)
                    continue
                }
                if (wasGated) {
                    // 게이트가 열리면 잡음 바닥부터 다시 잡는다.
                    wasGated = false
                    detector.reset()
                }
                val data = if (read == buffer.size) buffer.copyOf() else buffer.copyOf(read)
                val ended = detector.feed(data, CHUNK_MS)
                if (detector.speaking != wasSpeaking) {
                    wasSpeaking = detector.speaking
                    onVoiceActivity?.invoke(wasSpeaking, detector.levelRatio)
                }
                if (ended) onSpeechEnd?.invoke()
                if (muted) {
                    // 스트림은 살려 두되 소리만 보내지 않는다.
                    onChunk(silence)
                } else {
                    onChunk(data)
                }
            } else if (read < 0) {
                if (running) onError("마이크 읽기 오류 (${read})")
                break
            }
        }
    }

    fun stop() {
        running = false
        releaseEchoGate()
        releaseEchoCanceler()
        val record = audioRecord
        audioRecord = null
        try {
            thread?.join(600)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        thread = null
        if (record != null) {
            try {
                record.stop()
            } catch (e: Exception) {
                // 이미 멈췄을 수 있다.
            }
            try {
                record.release()
            } catch (e: Exception) {
                // 무시
            }
        }
    }
}
