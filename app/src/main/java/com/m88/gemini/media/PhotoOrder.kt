package com.m88.gemini.media

import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 안경 사진 중 **가장 최근 사진**을 고르는 규칙.
 *
 * 실물 M88Pro(펌웨어 `0039003DV140`)는 RTC 가 맞지 않아 파일 이름과 수정시각이
 * `19700115235618.jpeg` / `modify=20980115235620` 처럼 엉뚱한 해를 담고 있다.
 * 이 값을 그대로 정렬에 쓰면 **예전 사진이 미래 시각(2098년)으로 올라와** 방금 찍은 사진보다
 * 앞서고, 앱이 엉뚱한 사진을 설명한다 (v2.3.6 실기기 증상 "방금 찍은 게 아냐").
 *
 * 그래서 시각을 다음 순서로 고른다.
 *  1. `modify=` 가 그럴듯한 해(2024~2030)면 그 값
 *  2. 아니면 파일명 안의 14자리(`yyyyMMddHHmmss`)가 그럴듯한 해면 그 값
 *  3. 둘 다 아니면 시각 없음 — **파일명이 큰 것**을, 그것도 같으면 **목록 뒤에 온 것**을 최신으로 본다
 */
object PhotoOrder {

    /** 2024-01-01T00:00:00Z — 이보다 이르면 RTC 오류로 본다 (1970 등) */
    private const val MIN_PLAUSIBLE_MS = 1_704_067_200_000L

    /** 2030-12-31T23:59:59Z — 이보다 늦으면 RTC 오류로 본다 (2098 등) */
    private const val MAX_PLAUSIBLE_MS = 1_924_991_999_999L

    /** 파일명 안의 `yyyyMMddHHmmss` 14자리 */
    private val STAMP_REGEX = Regex("""(\d{14})""")

    /** 시각을 어디서 읽었는지 */
    enum class Source(val priority: Int) {
        /** `modify=` 가 그럴듯한 해 — 가장 믿을 만하다 */
        MODIFY(2),
        /** 파일명의 14자리 시각 */
        NAME(1),
        /** 둘 다 안 되어 파일명·목록 순서로만 판단 */
        NONE(0)
    }

    data class Ranked(
        val file: GlassesFtp.RemoteFile,
        /** 정렬에 쓴 시각(ms). [Source.NONE] 이면 0 */
        val timeMs: Long,
        val source: Source,
        /** 서버가 준 목록에서의 순서 (0부터) */
        val index: Int
    ) {
        val label: String
            get() = when (source) {
                Source.MODIFY -> "수정시각"
                Source.NAME -> "파일명"
                Source.NONE -> "시각 없음"
            }
    }

    /** 안경 시계가 그럴듯한가 (1970·2098 같은 값을 걸러 낸다). */
    fun isPlausible(ms: Long): Boolean = ms in MIN_PLAUSIBLE_MS..MAX_PLAUSIBLE_MS

    /**
     * 파일명에서 시각을 읽는다. `19700115235618.jpeg`, `20261210120000.jpg` 처럼
     * 14자리 날짜·시각이 들어 있으면 그 값. 그럴듯한 해가 아니면 null.
     */
    fun timeFromName(name: String): Long? {
        val base = name.substringAfterLast('/')
        val digits = STAMP_REGEX.find(base)?.groupValues?.get(1) ?: return null
        val ms = runCatching {
            SimpleDateFormat("yyyyMMddHHmmss", Locale.US).parse(digits)?.time
        }.getOrNull() ?: return null
        return if (isPlausible(ms)) ms else null
    }

    /** 파일 하나의 최신 정도를 매긴다. */
    fun rank(file: GlassesFtp.RemoteFile, index: Int): Ranked {
        if (isPlausible(file.modifiedMs)) {
            return Ranked(file, file.modifiedMs, Source.MODIFY, index)
        }
        val fromName = timeFromName(file.name)
        if (fromName != null) return Ranked(file, fromName, Source.NAME, index)
        return Ranked(file, 0L, Source.NONE, index)
    }

    /**
     * 목록을 **최신 먼저**로 돌려준다 (index 0 이 방금 찍은 사진).
     *
     * 믿을 만한 시각(수정시각 → 파일명 시각 → 시각 없음) 순으로 묶고, 그 안에서 시각·파일명·목록 순서로 줄을 세운다.
     * 2098년으로 찍힌 예전 사진은 "믿을 수 없는 시각"으로 내려가 2026년 사진보다 앞서지 못한다.
     */
    fun newestFirst(files: List<GlassesFtp.RemoteFile>): List<Ranked> =
        files.mapIndexed { index, file -> rank(file, index) }
            .sortedWith(
                compareByDescending<Ranked> { it.source.priority }
                    .thenByDescending { it.timeMs }
                    .thenByDescending { it.file.name }
                    .thenByDescending { it.index }
            )

    /** 로그 한 줄용: `19700115235618.jpeg(시각 없음)` */
    fun describe(ranked: Ranked): String = "${ranked.file.name}(${ranked.label})"
}
