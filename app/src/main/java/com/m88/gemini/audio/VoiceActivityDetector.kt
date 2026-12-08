package com.m88.gemini.audio

import kotlin.math.sqrt

/**
 * 마이크 PCM 조각의 크기(RMS)를 재서 말이 시작되고 끝났는지 판단한다.
 *
 *  - 40ms 조각마다 에너지를 계산한다.
 *  - 말이 없을 때의 잡음 바닥(noiseFloor)을 조금씩 따라가며 조정한다.
 *  - 잡음의 [startFactor]배를 넘는 소리가 [minSpeechMs] 이상 이어지면 '말 시작'
 *  - 말하는 중에 잡음의 [endFactor]배 아래로 [silenceMs] 동안 조용하면 '말 끝'
 *
 * 이 판단은 화면 표시와 턴 종료 처리에 쓰고, Gemini 쪽에는 같은 의미의
 * `silenceDurationMs` 를 설정으로 넘겨 서버도 같은 기준으로 턴을 끊게 한다.
 */
class VoiceActivityDetector(
    private val silenceMs: Long = 800L,
    private val minSpeechMs: Long = 160L,
    private val startFactor: Float = 2.8f,
    private val endFactor: Float = 1.6f
) {

    private var noiseFloor: Double = 90.0
    private var speechRunMs: Long = 0L
    private var silenceRunMs: Long = 0L

    /** 지금 말하는 중인지 */
    var speaking: Boolean = false
        private set

    /** 마지막 조각의 세기(0~32768) */
    var level: Float = 0f
        private set

    /** 0~1 로 정규화한 막대 표시용 값 */
    var levelRatio: Float = 0f
        private set

    fun reset() {
        speechRunMs = 0L
        silenceRunMs = 0L
        speaking = false
        noiseFloor = 90.0
    }

    /**
     * @return 이번 조각에서 '말이 끝났다'고 판정되면 true (한 번만 true)
     */
    fun feed(pcm: ByteArray, chunkMs: Long = 40L): Boolean {
        val rms = rmsOf(pcm)
        level = rms.toFloat()
        levelRatio = (rms / 4000.0).coerceIn(0.0, 1.0).toFloat()

        val startThreshold = maxOf(noiseFloor * startFactor, 220.0)
        val endThreshold = maxOf(noiseFloor * endFactor, 150.0)

        if (!speaking) {
            if (rms > startThreshold) {
                speechRunMs += chunkMs
                if (speechRunMs >= minSpeechMs) {
                    speaking = true
                    silenceRunMs = 0L
                }
            } else {
                speechRunMs = 0L
                // 조용할 때만 잡음 바닥을 갱신한다(말소리가 잡음으로 새지 않게).
                noiseFloor = (noiseFloor * 0.96) + (rms * 0.04)
                noiseFloor = noiseFloor.coerceIn(30.0, 900.0)
            }
            return false
        }

        if (rms > endThreshold) {
            silenceRunMs = 0L
            return false
        }
        silenceRunMs += chunkMs
        if (silenceRunMs >= silenceMs) {
            speaking = false
            speechRunMs = 0L
            silenceRunMs = 0L
            return true
        }
        return false
    }

    private fun rmsOf(pcm: ByteArray): Double {
        if (pcm.size < 2) return 0.0
        var sum = 0.0
        var index = 0
        var count = 0
        while (index + 1 < pcm.size) {
            val sample = ((pcm[index + 1].toInt() shl 8) or (pcm[index].toInt() and 0xFF)).toShort()
            val value = sample.toDouble()
            sum += value * value
            count++
            index += 2
        }
        if (count == 0) return 0.0
        return sqrt(sum / count)
    }
}
