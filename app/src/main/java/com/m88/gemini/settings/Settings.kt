package com.m88.gemini.settings

/** AI 답변 길이 — 시스템 프롬프트와 REST 최대 토큰에 함께 반영한다. */
enum class AnswerLength(
    val label: String,
    val emoji: String,
    val instruction: String,
    val maxTokens: Int
) {
    SHORT("짧게", "⚡", "답변은 한두 문장, 20초 안에 끝나는 아주 짧은 말로 한다.", 220),
    NORMAL("보통", "🙂", "답변은 두세 문장으로 간결하게 한다.", 420),
    LONG("길게", "📝", "답변은 필요한 만큼 자세히, 네다섯 문장까지 설명해도 된다.", 900)
}

/** 실시간 음성(Live) 대화인지, 텍스트+TTS 대체 모드인지. */
enum class EngineMode(val label: String, val hint: String) {
    LIVE("실시간 음성", "Gemini Live로 바로 듣고 말합니다."),
    REST("텍스트 + TTS", "음성 대화가 막힐 때 쓰는 대체 경로입니다. 음성 인식 → Gemini → 음성 합성.")
}

/** Gemini Live 의 미리 만들어진 목소리. */
data class LiveVoice(val id: String, val label: String) {
    val display: String get() = "$label ($id)"
}

object LiveVoices {
    val ALL: List<LiveVoice> = listOf(
        LiveVoice("Aoede", "Aoede · 밝고 부드러움(기본)"),
        LiveVoice("Kore", "Kore · 차분한 여성"),
        LiveVoice("Leda", "Leda · 젊은 여성"),
        LiveVoice("Zephyr", "Zephyr · 맑은 여성"),
        LiveVoice("Puck", "Puck · 활기찬 남성"),
        LiveVoice("Charon", "Charon · 낮고 안정적"),
        LiveVoice("Fenrir", "Fenrir · 힘있는 남성"),
        LiveVoice("Orus", "Orus · 또렷한 남성"),
        LiveVoice("Enceladus", "Enceladus · 조용한 남성"),
        LiveVoice("Autonoe", "Autonoe · 따뜻한 여성")
    )

    fun labelOf(id: String): String =
        ALL.firstOrNull { it.id.equals(id, ignoreCase = true) }?.label ?: id
}

/** 설정 화면에 보여줄 모델 후보. 직접 입력도 허용한다. */
data class ModelOption(val id: String, val label: String, val live: Boolean)

object ModelCatalog {

    /** Gemini Live(bidiGenerateContent) 실시간 음성 모델 */
    val LIVE: List<ModelOption> = listOf(
        ModelOption(
            "gemini-2.5-flash-native-audio-preview-12-2025",
            "2.5 Flash 네이티브 오디오 (기본)",
            true
        ),
        ModelOption("gemini-live-2.5-flash-preview", "2.5 Flash Live", true),
        ModelOption("gemini-2.0-flash-live-001", "2.0 Flash Live", true),
        ModelOption("gemini-2.0-flash-live-preview-04-09", "2.0 Flash Live (preview)", true)
    )

    /** REST(generateContent) 텍스트 모델 — 폴백·텍스트 질문에 쓴다. */
    val REST: List<ModelOption> = listOf(
        // 2.5 Flash 는 새 API 키에서 "no longer available to new users" 404 → 3.5 Flash Lite 가 기본
        ModelOption("gemini-3.5-flash-lite", "3.5 Flash Lite (기본·빠름)", false),
        ModelOption("gemini-2.5-pro", "2.5 Pro (정확·느림)", false),
        ModelOption("gemini-2.0-flash", "2.0 Flash (가벼움)", false),
        ModelOption("gemini-2.0-flash-lite", "2.0 Flash Lite (가장 가벼움)", false)
    )

    fun labelOf(id: String): String {
        val found = (LIVE + REST).firstOrNull { it.id.equals(id, ignoreCase = true) }
        return found?.label ?: id
    }
}
