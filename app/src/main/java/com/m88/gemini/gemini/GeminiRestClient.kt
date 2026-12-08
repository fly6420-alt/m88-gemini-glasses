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

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    data class Reply(val text: String, val model: String)

    /**
     * 한 번 묻고 답을 받는다. 네트워크를 타므로 IO 스레드에서 호출한다.
     * 실패하면 예외 메시지를 담은 [Result.failure].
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
        val modelName = model.trim().removePrefix("models/").ifBlank { "gemini-2.5-flash" }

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

        val body = JSONObject().apply {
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
                    return Result.failure(
                        IllegalStateException("Gemini REST ${response.code}: $detail")
                    )
                }
                val parsed = parseReply(text)
                if (parsed.isNullOrBlank()) {
                    Result.failure(IllegalStateException("Gemini가 빈 답변을 보냈습니다."))
                } else {
                    Result.success(Reply(parsed, modelName))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "REST 호출 실패", e)
            Result.failure(e)
        }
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
