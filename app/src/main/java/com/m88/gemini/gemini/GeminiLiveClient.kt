package com.m88.gemini.gemini

import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Gemini Live API (BidiGenerateContent) WebSocket 클라이언트.
 *
 *  - 연결: wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent
 *  - 보내기: 16kHz 16bit 모노 PCM, base64 → realtimeInput
 *  - 받기: 24kHz 16bit 모노 PCM (serverContent.modelTurn.parts[].inlineData.data)
 *
 * 콜백은 OkHttp 수신 스레드에서 호출된다. UI 갱신은 호출하는 쪽(ViewModel)에서 메인 스레드로 넘긴다.
 */
class GeminiLiveClient(private val listener: Listener) {

    interface Listener {
        fun onSetupComplete()
        fun onAudioChunk(pcm: ByteArray)
        fun onInterrupted()
        fun onInputTranscript(text: String)
        fun onOutputTranscript(text: String)
        fun onTurnComplete()
        fun onToolCall(id: String, name: String, argsJson: String)
        fun onClosed(reason: String)
        fun onError(message: String)
        fun onNotice(message: String)
    }

    companion object {
        private const val TAG = "GeminiLiveClient"

        private const val WS_BASE =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

        /** Google AI Studio(Gemini Developer API)에서 쓸 수 있는 실시간 음성 모델 */
        const val DEFAULT_MODEL = "gemini-2.5-flash-native-audio-preview-12-2025"

        /**
         * Gemini Live 는 realtimeInput.audio (최신) 와 mediaChunks (예전 방식) 를 모두 받는다.
         * 예전 서버 동작이 필요하면 true 로 바꾼다.
         */
        private const val USE_MEDIA_CHUNKS = false

        private val sharedHttp: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .build()
        }

        /**
         * 이 API 키로 쓸 수 있는 실시간(bidiGenerateContent) 모델 이름 목록을 가져온다.
         * 네트워크를 타므로 IO 스레드에서 호출해야 한다. 실패하면 빈 목록.
         */
        fun fetchLiveModels(apiKey: String): List<String> {
            val url = "https://generativelanguage.googleapis.com/v1beta/models?pageSize=200&key=" +
                URLEncoder.encode(apiKey, "UTF-8")
            val request = Request.Builder().url(url).build()
            return try {
                sharedHttp.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return emptyList()
                    val body = response.body?.string() ?: return emptyList()
                    val models = JSONObject(body).optJSONArray("models") ?: return emptyList()
                    val names = mutableListOf<String>()
                    for (i in 0 until models.length()) {
                        val model = models.optJSONObject(i) ?: continue
                        val methods = model.optJSONArray("supportedGenerationMethods") ?: continue
                        var supportsLive = false
                        for (j in 0 until methods.length()) {
                            if (methods.optString(j) == "bidiGenerateContent") supportsLive = true
                        }
                        if (supportsLive) {
                            names.add(model.optString("name").removePrefix("models/"))
                        }
                    }
                    names
                }
            } catch (e: Exception) {
                Log.w(TAG, "모델 목록 조회 실패", e)
                emptyList()
            }
        }
    }

    private val httpClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // Live 스트림은 계속 열려 있다
        .retryOnConnectionFailure(true)
        .build()

    private var webSocket: WebSocket? = null
    private var pendingSetup: String? = null

    @Volatile
    private var ready = false

    @Volatile
    private var closeNotified = false

    val isReady: Boolean get() = ready

    fun connect(
        apiKey: String,
        model: String,
        systemInstruction: String,
        voiceName: String = "Aoede",
        silenceDurationMs: Int = 450,
        enableToolCalls: Boolean = true,
        disableThinking: Boolean = true
    ) {
        closeNotified = false
        ready = false
        pendingSetup = buildSetup(
            model, systemInstruction, voiceName, silenceDurationMs, enableToolCalls, disableThinking
        ).toString()

        val url = WS_BASE + "?key=" + URLEncoder.encode(apiKey, "UTF-8")
        val request = try {
            Request.Builder().url(url).build()
        } catch (e: IllegalArgumentException) {
            listener.onError("API 키 형식이 올바르지 않습니다.")
            return
        }
        webSocket = httpClient.newWebSocket(request, socketListener)
    }

    private fun buildSetup(
        model: String,
        systemInstruction: String,
        voiceName: String,
        silenceDurationMs: Int,
        enableToolCalls: Boolean,
        disableThinking: Boolean = true
    ): JSONObject {
        val modelName = if (model.startsWith("models/")) model else "models/$model"

        val generationConfig = JSONObject().apply {
            put("responseModalities", JSONArray().put("AUDIO"))
            // 2.5 flash 계열이 매 턴 오래 "생각"하지 않게 한다 (응답이 빨라진다).
            // 모델이 이 항목을 거부하면 ViewModel 의 setupStage 폴백이 이것만 빼고 다시 연결한다.
            if (disableThinking) {
                put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
            }
            put(
                "speechConfig",
                JSONObject().apply {
                    put("languageCode", "ko-KR")
                    put(
                        "voiceConfig",
                        JSONObject().put(
                            "prebuiltVoiceConfig",
                            JSONObject().put("voiceName", voiceName)
                        )
                    )
                }
            )
        }

        val setup = JSONObject().apply {
            put("model", modelName)
            put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemInstruction))
                )
            )
            put("generationConfig", generationConfig)
            put(
                "realtimeInputConfig",
                JSONObject().apply {
                    put("activityHandling", "START_OF_ACTIVITY_INTERRUPTS")
                    // 말끝(무음) 판정 길이 — 앱의 VAD 설정과 같은 값을 서버에 알려 준다.
                    // 0 이면 서버 기본값을 쓰도록 이 블록을 생략한다(모델 호환용).
                    if (silenceDurationMs > 0) {
                        put(
                            "automaticActivityDetection",
                            JSONObject().apply {
                                put("disabled", false)
                                put("silenceDurationMs", silenceDurationMs.coerceIn(300, 3000))
                                put("prefixPaddingMs", 300)
                            }
                        )
                    }
                }
            )
            if (enableToolCalls) {
                put("tools", buildTools())
            }
            // 사용자가 한 말/제미나이가 한 말을 텍스트로도 받아 화면에 보여준다.
            put("inputAudioTranscription", JSONObject())
            put("outputAudioTranscription", JSONObject())
            // 10분이 지나도 대화가 이어지도록 문맥을 압축해서 유지한다.
            put(
                "contextWindowCompression",
                JSONObject().apply {
                    put("triggerTokens", 25_600)
                    put("slidingWindow", JSONObject().put("targetTokens", 12_800))
                }
            )
        }

        return JSONObject().put("setup", setup)
    }

    /**
     * AI 가 스스로 판단해 사진을 찍게 하는 함수 선언.
     * 모델이 "지금 앞에 뭐가 있는지 봐야겠다"고 판단하면 take_photo 를 호출하고,
     * 앱이 실제로 사진을 찍어 toolResponse 로 결과를 돌려준다.
     */
    private fun buildTools(): JSONArray {
        val takePhoto = JSONObject().apply {
            put("name", "take_photo")
            put(
                "description",
                "사용자가 지금 보고 있는 사물, 간판, 메뉴판, 글자 등을 눈으로 확인해야 답할 수 있을 때 " +
                    "스스로 호출한다. 앱이 안경 카메라나 휴대폰 카메라(또는 갤러리 최신 사진)로 한 장 찍어 " +
                    "이미지를 함께 보내 주므로, 호출 뒤에는 잠시 기다렸다가 사진을 보고 답한다. " +
                    "결과가 unavailable·failed·timeout 이면 볼 수 없다고 거절하지 말고, " +
                    "'안경의 촬영 버튼을 한 번 눌러 주시면 바로 보고 설명해 드릴게요'라고 짧고 친절하게 안내한다."
            )
            put(
                "parameters",
                JSONObject().apply {
                    put("type", "OBJECT")
                    put(
                        "properties",
                        JSONObject().apply {
                            put(
                                "reason",
                                JSONObject().apply {
                                    put("type", "STRING")
                                    put("description", "왜 사진이 필요한지 한국어로 짧게")
                                }
                            )
                        }
                    )
                    put("required", JSONArray().put("reason"))
                }
            )
        }

        val latestPhoto = JSONObject().apply {
            put("name", "read_latest_photo")
            put(
                "description",
                "사용자가 방금 안경으로 사진을 찍었거나 갤러리에 새 사진이 있을 때, 새로 찍지 않고 " +
                    "가장 최근 사진을 읽어 설명한다."
            )
            put("parameters", JSONObject().apply { put("type", "OBJECT"); put("properties", JSONObject()) })
        }

        return JSONArray().put(
            JSONObject().put(
                "functionDeclarations",
                JSONArray().put(takePhoto).put(latestPhoto)
            )
        )
    }

    /** 마이크 PCM(16kHz/16bit/모노) 한 조각을 보낸다. */
    fun sendAudio(pcm: ByteArray) {
        if (!ready || pcm.isEmpty()) return

        val blob = JSONObject().apply {
            put("mimeType", "audio/pcm;rate=16000")
            put("data", Base64.encodeToString(pcm, Base64.NO_WRAP))
        }

        val realtimeInput = JSONObject()
        if (USE_MEDIA_CHUNKS) {
            realtimeInput.put("mediaChunks", JSONArray().put(blob))
        } else {
            realtimeInput.put("audio", blob)
        }

        send(JSONObject().put("realtimeInput", realtimeInput).toString())
    }

    /** 갤러리 사진을 대화에 넣고 바로 한 번 응답을 요청한다. */
    fun sendImage(jpeg: ByteArray, prompt: String) {
        val parts = JSONArray().apply {
            put(
                JSONObject().put(
                    "inlineData",
                    JSONObject().apply {
                        put("mimeType", "image/jpeg")
                        put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP))
                    }
                )
            )
            if (prompt.isNotBlank()) put(JSONObject().put("text", prompt))
        }

        val clientContent = JSONObject().apply {
            put(
                "turns",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put("parts", parts)
                    }
                )
            )
            put("turnComplete", true)
        }

        send(JSONObject().put("clientContent", clientContent).toString())
    }

    /** 텍스트만 보내 한 번 응답을 요청한다 (화면 키보드 입력, 폴백 공통). */
    fun sendText(text: String) {
        if (text.isBlank()) return
        val parts = JSONArray().put(JSONObject().put("text", text))
        val clientContent = JSONObject().apply {
            put(
                "turns",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put("parts", parts)
                    }
                )
            )
            put("turnComplete", true)
        }
        send(JSONObject().put("clientContent", clientContent).toString())
    }

    /** AI 의 함수 호출(take_photo 등)에 결과를 돌려준다. */
    fun sendToolResponse(id: String, name: String, response: JSONObject) {
        val functionResponse = JSONObject().apply {
            put("id", id)
            put("name", name)
            put("response", response)
        }
        val payload = JSONObject().put(
            "toolResponse",
            JSONObject().put("functionResponses", JSONArray().put(functionResponse))
        )
        send(payload.toString())
    }

    private fun send(json: String) {
        val socket = webSocket ?: return
        val queued = try {
            socket.send(json)
        } catch (e: Exception) {
            Log.w(TAG, "전송 실패", e)
            false
        }
        if (!queued) {
            Log.w(TAG, "WebSocket 전송 큐가 가득 찼습니다. 메시지를 버립니다.")
        }
    }

    fun close() {
        ready = false
        val socket = webSocket
        webSocket = null
        try {
            socket?.close(1000, "client stop")
        } catch (e: Exception) {
            Log.w(TAG, "close 실패", e)
        }
    }

    private val socketListener = object : WebSocketListener() {

        override fun onOpen(webSocket: WebSocket, response: Response) {
            val setup = pendingSetup
            if (setup == null) {
                listener.onError("세션 설정을 만들지 못했습니다.")
                return
            }
            webSocket.send(setup)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            handleMessage(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            handleMessage(bytes.utf8())
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            ready = false
            notifyClosed(code, reason)
            try {
                webSocket.close(1000, null)
            } catch (e: Exception) {
                // 무시
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            ready = false
            notifyClosed(code, reason)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            ready = false
            if (closeNotified) return
            closeNotified = true
            val detail = when {
                response != null -> "HTTP ${response.code}"
                t.message != null -> t.message
                else -> t.javaClass.simpleName
            }
            listener.onError("Gemini 연결 실패: $detail")
        }
    }

    private fun notifyClosed(code: Int, reason: String) {
        if (closeNotified) return
        closeNotified = true
        listener.onClosed("연결이 끝났습니다 (code=$code${describeReason(reason)})")
    }

    private fun describeReason(reason: String): String {
        if (reason.isBlank()) return ""
        val message = try {
            JSONObject(reason).optJSONObject("error")?.optString("message")
        } catch (e: Exception) {
            null
        }
        val text = message?.takeIf { it.isNotBlank() } ?: reason
        return ": " + text.take(220)
    }

    private fun handleMessage(text: String) {
        val message = try {
            JSONObject(text)
        } catch (e: Exception) {
            Log.w(TAG, "JSON 파싱 실패: ${text.take(120)}")
            return
        }

        if (message.has("setupComplete")) {
            ready = true
            listener.onSetupComplete()
            return
        }

        message.optJSONObject("error")?.let { error ->
            val textMessage = error.optString("message").ifBlank { error.toString() }
            listener.onError("Gemini 오류: $textMessage")
            return
        }

        // 서버 함수 호출: {"toolCall":{"functionCalls":[{"id":..,"name":..,"args":{..}}]}}
        val toolCalls = message.optJSONObject("toolCall")?.optJSONArray("functionCalls")
            ?: message.optJSONArray("toolCall")
        toolCalls?.let { calls ->
            for (i in 0 until calls.length()) {
                val call = calls.optJSONObject(i) ?: continue
                val id = call.optString("id")
                val name = call.optString("name")
                if (name.isBlank()) continue
                val args = call.optJSONObject("args")?.toString() ?: "{}"
                listener.onToolCall(id, name, args)
            }
        }

        message.optJSONObject("goAway")?.let { goAway ->
            val timeLeft = goAway.optString("timeLeft")
            listener.onNotice("세션이 곧 종료됩니다${if (timeLeft.isBlank()) "" else " ($timeLeft)"}.")
            return
        }

        val content = message.optJSONObject("serverContent") ?: return

        if (content.optBoolean("interrupted")) {
            listener.onInterrupted()
        }

        content.optJSONObject("inputTranscription")
            ?.optString("text")
            ?.takeIf { it.isNotEmpty() }
            ?.let { listener.onInputTranscript(it) }

        content.optJSONObject("outputTranscription")
            ?.optString("text")
            ?.takeIf { it.isNotEmpty() }
            ?.let { listener.onOutputTranscript(it) }

        content.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val inline = part.optJSONObject("inlineData") ?: continue
                val data = inline.optString("data")
                if (data.isEmpty()) continue
                val mimeType = inline.optString("mimeType")
                if (mimeType.isEmpty() || mimeType.contains("audio", ignoreCase = true)) {
                    val pcm = try {
                        Base64.decode(data, Base64.DEFAULT)
                    } catch (e: Exception) {
                        Log.w(TAG, "오디오 base64 디코딩 실패", e)
                        null
                    }
                    if (pcm != null && pcm.isNotEmpty()) listener.onAudioChunk(pcm)
                }
            }
        }

        if (content.optBoolean("turnComplete")) {
            listener.onTurnComplete()
        }
    }
}
