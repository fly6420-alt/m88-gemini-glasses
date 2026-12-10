package com.m88.gemini.gemini

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * REST 모델 이름 처리 — 2026-12-10 실기기에서 `models/gemini-2.5-flash` 가
 * `404 … no longer available to new users … use models/gemini-3.5-flash-lite` 로 거절된 뒤 추가했다.
 */
class GeminiRestModelTest {

    @Test
    fun `기본 REST 모델은 3_5 Flash Lite`() {
        assertEquals("gemini-3.5-flash-lite", GeminiRestClient.DEFAULT_MODEL)
    }

    @Test
    fun `예전에 저장된 2_5 Flash 는 기본 모델로 바뀐다`() {
        assertEquals(GeminiRestClient.DEFAULT_MODEL, GeminiRestClient.normalizeModel("gemini-2.5-flash"))
        assertEquals(GeminiRestClient.DEFAULT_MODEL, GeminiRestClient.normalizeModel("models/gemini-2.5-flash"))
        assertEquals(GeminiRestClient.DEFAULT_MODEL, GeminiRestClient.normalizeModel("  "))
    }

    @Test
    fun `models 접두사는 떼고 다른 모델은 그대로 둔다`() {
        assertEquals("gemini-2.0-flash", GeminiRestClient.normalizeModel("models/gemini-2.0-flash"))
        assertEquals("gemini-2.5-pro", GeminiRestClient.normalizeModel("gemini-2.5-pro"))
    }

    @Test
    fun `첫 후보는 요청한 모델이고 예비 모델이 뒤따른다`() {
        val candidates = GeminiRestClient.candidateModels("gemini-2.0-flash")
        assertEquals("gemini-2.0-flash", candidates.first())
        assertTrue(candidates.contains(GeminiRestClient.DEFAULT_MODEL))
        assertEquals(candidates.size, candidates.distinct().size)
    }

    @Test
    fun `기본 모델을 요청하면 같은 모델을 두 번 시도하지 않는다`() {
        val candidates = GeminiRestClient.candidateModels(GeminiRestClient.DEFAULT_MODEL)
        assertEquals(GeminiRestClient.DEFAULT_MODEL, candidates.first())
        assertEquals(1, candidates.count { it == GeminiRestClient.DEFAULT_MODEL })
    }

    @Test
    fun `2_5 Flash 는 예비 후보로는 남겨 둔다`() {
        // 예전 키(기존 사용자)는 2.5 Flash 가 아직 열려 있어 첫 후보가 404 면 답을 받을 수 있다
        val candidates = GeminiRestClient.candidateModels(GeminiRestClient.DEFAULT_MODEL)
        assertTrue(candidates.contains("gemini-2.5-flash"))
        assertFalse(candidates.first() == "gemini-2.5-flash")
    }
}
