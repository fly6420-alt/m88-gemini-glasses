package com.m88.gemini.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.util.Log

/**
 * 마이크에서 16kHz / 16bit / 모노 PCM 을 읽어 [onChunk] 로 넘긴다.
 * 40ms(1,280바이트) 단위로 잘라 보낸다. (Gemini Live 권장: 20~100ms)
 *
 *  - [onVoiceActivity]: 말을 시작/멈춤을 알린다 (VAD)
 *  - [onSpeechEnd]: 무음이 [silenceMs] 이상 이어져 말이 끝난 것으로 보일 때 한 번 알린다
 *  - [setMuted]: 안경 버튼으로 마이크만 잠깐 끌 때 쓴다 (무음 PCM 을 보내 스트림은 유지)
 */
class PcmRecorder(
    private val onChunk: (ByteArray) -> Unit,
    private val onError: (String) -> Unit,
    private val silenceMs: Long = 800L,
    private val onVoiceActivity: ((speaking: Boolean, levelRatio: Float) -> Unit)? = null,
    private val onSpeechEnd: (() -> Unit)? = null
) {

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val CHUNK_BYTES = 1_280 // 40ms
        private const val CHUNK_MS = 40L
        private const val TAG = "PcmRecorder"
    }

    private var audioRecord: AudioRecord? = null
    private var thread: Thread? = null
    private val detector = VoiceActivityDetector(silenceMs = silenceMs)

    @Volatile
    private var running = false

    @Volatile
    private var muted = false

    val isMuted: Boolean get() = muted

    fun setMuted(value: Boolean) {
        muted = value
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

        // 통화용 소스가 가장 좋다(블루투스 SCO + 에코 캔슬). 실패하면 일반 마이크로 재시도.
        val record = createRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, bufferSize)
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

    private fun readLoop(record: AudioRecord) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val buffer = ByteArray(CHUNK_BYTES)
        val silence = ByteArray(CHUNK_BYTES)
        var wasSpeaking = false
        while (running) {
            val read = try {
                record.read(buffer, 0, buffer.size)
            } catch (e: Exception) {
                Log.w(TAG, "read 실패", e)
                -1
            }
            if (read > 0) {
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
