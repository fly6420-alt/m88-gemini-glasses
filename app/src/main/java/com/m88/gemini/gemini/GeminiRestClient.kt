package com.m88.gemini.gemini

import android.util.Base64
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Gemini REST(generateContent) 클라이언트 — 실시간 음성 대화가 막힐 때 쓰는 폴백 경로.
 *
 * 흐름: (음성 인식 or 키보드) 텍스트 → generateContent → 답변 텍스트 → 안드로이드 TTS 로 읽기.
 * 사진을 함께 넣을 수 있어서 폴백에서도 "이거 뭐야?" 가 된다.
 */
object GeminiRestClient {

    private const val TAG = "GeminiRestClient"
    private const val BASE = "https://generativelanguage.googleapis.com/v1beta/models/"

    /**
     * REST(generateContent) 기본 모델 — 사진 분석·글로 묻기·자동 사진 설명이 모두 이걸 쓴다.
     *
     * 2026-12-10 실기기: `models/gemini-2.5-flash` 가 새 API 키에서
     * `404 … is no longer available to new users. Please update your code to use
     * models/gemini-3.5-flash-lite` 로 거절되어 REST 경로가 전부 실패했다.
     */
    const val DEFAULT_MODEL = "gemini-3.5-flash-lite"

    /** 예전 버전이 저장해 둔 모델 이름 → 지금 기본 모델. 설정에 남아 있어도 그대로 쓰지 않는다. */
    private val RETIRED_MODELS = mapOf("gemini-2.5-flash" to DEFAULT_MODEL)

    /**
     * 모델이 없거나(404) 더 이상 제공되지 않을 때 차례로 더 시도할 모델.
     * 오래된 키는 2.5 Flash 가 아직 열려 있어, 첫 후보가 404 여도 답을 받을 수 있다.
     */
    private val FALLBACK_MODELS = listOf(DEFAULT_MODEL, "gemini-2.5-flash", "gemini-2.0-flash")

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    data class Reply(val text: String, val model: String)

    /** 저장된 모델 이름을 지금 열려 있는 이름으로 바꾼다 (`models/` 접두사 제거 포함). */
    fun normalizeModel(model: String): String {
        val clean = model.trim().removePrefix("models/").ifBlank { DEFAULT_MODEL }
        return RETIRED_MODELS[clean] ?: clean
    }

    /** 실제로 시도할 모델 순서 — 요청한 모델 → 기본 → 예비 모델. 중복은 지운다. */
    fun candidateModels(model: String): List<String> =
        (listOf(normalizeModel(model)) + FALLBACK_MODELS).distinct()

    /**
     * 한 번 묻고 답을 받는다. 네트워크를 타므로 IO 스레드에서 호출한다.
     * 실패하면 예외 메시지를 담은 [Result.failure].
     *
     * 404/400(모델 없음·제공 중단) 이면 [FALLBACK_MODELS] 의 다음 모델로 한 번 더 해 본다.
     * (예전 키에서는 2.5 Flash, 새 키에서는 3.5 Flash Lite 가 열려 있다)
     */
    fun generate(
        apiKey: String,
        model: String,
        systemInstruction: String,
        prompt: String,
        jpeg: ByteArray? = null,
        maxOutputTokens: Int = 512,
        temperature: Double = 0.8
    ): Result<Reply> {
        if (apiKey.isBlank()) return Result.failure(IllegalArgumentException("API 키가 없습니다."))
        val body = buildBody(systemInstruction, prompt, jpeg, maxOutputTokens, temperature)

        var lastFailure: Result<Reply>? = null
        for (candidate in candidateModels(model)) {
            val result = requestModel(apiKey, candidate, body)
            if (result.isSuccess) return result
            lastFailure = result
            if (!isModelUnavailable(result)) return result
            Log.w(
                TAG,
                "모델 $candidate 를 쓸 수 없어 다음 후보로 넘어갑니다: ${result.exceptionOrNull()?.message}"
            )
        }
        return lastFailure
            ?: Result.failure(IllegalStateException("Gemini REST 모델을 찾지 못했습니다."))
    }

    /** 요청 본문 — 모델만 바꿔 가며 같은 내용을 보낸다. */
    private fun buildBody(
        systemInstruction: String,
        prompt: String,
        jpeg: ByteArray?,
        maxOutputTokens: Int,
        temperature: Double
    ): JSONObject {
        val parts = JSONArray()
        parts.put(JSONObject().put("text", prompt.ifBlank { "안녕하세요." }))
        if (jpeg != null && jpeg.isNotEmpty()) {
            parts.put(
                JSONObject().put(
                    "inlineData",
                    JSONObject().apply {
                        put("mimeType", "image/jpeg")
                        put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP))
                    }
                )
            )
        }

        return JSONObject().apply {
            if (systemInstruction.isNotBlank()) {
                put(
                    "systemInstruction",
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", systemInstruction))
                    )
                )
            }
            put(
                "contents",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put("parts", parts)
                    }
                )
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", temperature)
                    put("maxOutputTokens", maxOutputTokens)
                }
            )
        }
    }

    /** 모델 하나로 한 번 호출한다. */
    private fun requestModel(apiKey: String, modelName: String, body: JSONObject): Result<Reply> {
        val url = BASE + modelName + ":generateContent?key=" + URLEncoder.encode(apiKey, "UTF-8")
        val request = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody(jsonType))
            .build()

        return try {
            http.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val message = runCatching {
                        JSONObject(text).optJSONObject("error")?.optString("message")
                    }.getOrNull()
                    val detail = message?.takeIf { it.isNotBlank() }
                        ?: text.take(200).ifBlank { "응답 본문 없음" }
                    Result.failure(
                        IllegalStateException("Gemini REST ${response.code} ($modelName): $detail")
                    )
                } else {
                    val parsed = parseReply(text)
                    if (parsed.isNullOrBlank()) {
                        Result.failure(
                            IllegalStateException("Gemini가 빈 답변을 보냈습니다. ($modelName)")
                        )
                    } else {
                        Result.success(Reply(parsed, modelName))
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "REST 호출 실패 ($modelName)", e)
            Result.failure(e)
        }
    }

    /** 모델이 없거나 더 이상 제공되지 않는 응답인지 (다른 모델로 더 시도해 볼 만한 경우) */
    private fun isModelUnavailable(result: Result<Reply>): Boolean {
        val message = result.exceptionOrNull()?.message ?: return false
        if (message.contains("Gemini REST 404")) return true
        return message.contains("Gemini REST 400") &&
            (message.contains("no longer available", ignoreCase = true) ||
                message.contains("not found", ignoreCase = true))
    }

    /** 텍스트 모델 목록(참고용). 네트워크 실패 시 빈 목록. */
    fun listTextModels(apiKey: String): List<String> {
        if (apiKey.isBlank()) return emptyList()
        val url = "https://generativelanguage.googleapis.com/v1beta/models?pageSize=200&key=" +
            URLEncoder.encode(apiKey, "UTF-8")
        return try {
            http.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) return emptyList()
                val body = response.body?.string() ?: return emptyList()
                val models = JSONObject(body).optJSONArray("models") ?: return emptyList()
                val names = mutableListOf<String>()
                for (i in 0 until models.length()) {
                    val model = models.optJSONObject(i) ?: continue
                    val methods = model.optJSONArray("supportedGenerationMethods") ?: continue
                    var supported = false
                    for (j in 0 until methods.length()) {
                        if (methods.optString(j) == "generateContent") supported = true
                    }
                    if (supported) names.add(model.optString("name").removePrefix("models/"))
                }
                names.sorted()
            }
        } catch (e: Exception) {
            Log.w(TAG, "모델 목록 조회 실패", e)
            emptyList()
        }
    }

    private fun parseReply(body: String): String? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val candidates = root.optJSONArray("candidates") ?: return null
        val builder = StringBuilder()
        for (i in 0 until candidates.length()) {
            val candidate = candidates.optJSONObject(i) ?: continue
            val parts = candidate.optJSONObject("content")?.optJSONArray("parts") ?: continue
            for (j in 0 until parts.length()) {
                val part = parts.optJSONObject(j) ?: continue
                val text = part.optString("text")
                if (text.isNotBlank()) builder.append(text)
            }
        }
        return builder.toString().trim().ifBlank { null }
    }
}
