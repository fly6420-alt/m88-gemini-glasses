package com.m88.gemini.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Gemini 가 보내준 24kHz / 16bit / 모노 PCM 을 이어서 재생한다.
 * 사용자가 말을 시작하면(interrupted) [flush] 로 버퍼를 비워 바로 끊는다.
 *
 * @param useMediaUsage true 면 통화(USAGE_VOICE_COMMUNICATION) 대신 미디어(USAGE_MEDIA) 로 재생한다.
 *   통화모드(SCO)를 열지 않고 A2DP 로 안경 스피커에만 소리를 보내고 싶을 때 쓴다.
 *   (M88Pro 는 통화 중에 안경 촬영 버튼이 잠기기 때문에 필요한 옵션)
 */
class PcmPlayer(private val useMediaUsage: Boolean = false) {

    companion object {
        const val SAMPLE_RATE = 24_000
        private const val TAG = "PcmPlayer"
        private const val MAX_QUEUED_CHUNKS = 80 // 약 3초 분량까지만 대기
    }

    private var audioTrack: AudioTrack? = null
    private var writer: Thread? = null
    private val queue = LinkedBlockingQueue<ByteArray>()
    private val lock = Any()

    @Volatile
    private var running = false

    /** 0.0 ~ 1.0 재생 음량 (설정 화면 슬라이더) */
    @Volatile
    private var volume: Float = 1.0f

    fun setVolume(value: Float) {
        volume = value.coerceIn(0f, 1f)
        runCatching { audioTrack?.setVolume(volume) }
    }

    fun currentVolume(): Float = volume

    /** 재생 큐에 남은 소리가 있는지 */
    val pending: Boolean get() = running && queue.isNotEmpty()

    fun start(): Boolean {
        if (running) return true

        val minBuffer = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            Log.w(TAG, "AudioTrack 최소 버퍼 계산 실패: $minBuffer")
            return false
        }
        val bufferSize = maxOf(minBuffer * 2, SAMPLE_RATE * 2 / 5) // 약 200ms

        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(
                            if (useMediaUsage) AudioAttributes.USAGE_MEDIA
                            else AudioAttributes.USAGE_VOICE_COMMUNICATION
                        )
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            Log.w(TAG, "AudioTrack 생성 실패", e)
            return false
        }

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            return false
        }

        audioTrack = track
        running = true
        try {
            track.play()
            runCatching { track.setVolume(volume) }
        } catch (e: Exception) {
            Log.w(TAG, "AudioTrack play 실패", e)
            stop()
            return false
        }

        writer = Thread({ writeLoop() }, "PcmPlayer").apply { start() }
        return true
    }

    /** 서버에서 받은 PCM 조각을 재생 큐에 넣는다. */
    fun enqueue(pcm: ByteArray) {
        if (!running || pcm.isEmpty()) return
        while (queue.size > MAX_QUEUED_CHUNKS) {
            queue.poll()
        }
        queue.offer(pcm)
    }

    /** 사용자가 말을 시작했을 때: 대기 중인 소리와 재생 버퍼를 모두 버린다. */
    fun flush() {
        synchronized(lock) {
            queue.clear()
            val track = audioTrack ?: return
            try {
                track.pause()
                track.flush()
                if (running) track.play()
            } catch (e: Exception) {
                Log.w(TAG, "flush 실패", e)
            }
        }
    }

    private fun writeLoop() {
        while (running) {
            val chunk = try {
                queue.poll(120, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            if (chunk == null) continue
            val written = synchronized(lock) {
                val track = audioTrack
                if (track == null || !running) {
                    false
                } else {
                    try {
                        track.write(chunk, 0, chunk.size)
                        true
                    } catch (e: Exception) {
                        Log.w(TAG, "write 실패", e)
                        false
                    }
                }
            }
            if (!written) break
        }
    }

    fun stop() {
        running = false
        queue.clear()
        try {
            writer?.join(800)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        writer = null
        synchronized(lock) {
            val track = audioTrack
            audioTrack = null
            if (track != null) {
                try {
                    track.pause()
                    track.flush()
                    track.stop()
                } catch (e: Exception) {
                    // 이미 멈췄을 수 있다.
                }
                try {
                    track.release()
                } catch (e: Exception) {
                    // 무시
                }
            }
        }
    }
}
