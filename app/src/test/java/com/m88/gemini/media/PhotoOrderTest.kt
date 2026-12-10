package com.m88.gemini.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "방금 찍은 사진" 고르기 테스트.
 *
 * v2.3.6 실기기 증상: 방금 찍은 사진이 아니라 안경에 있던 예전 사진을 설명했다.
 * 원인은 안경 RTC 가 `modify=20980115235620`(2098년) 처럼 미래 시각을 주는데,
 * 그 값으로 정렬해 예전 사진이 목록 맨 앞에 오고, 코드가 맨 뒤 항목을 골랐기 때문이다.
 */
class PhotoOrderTest {

    private fun file(name: String, size: Long = 100L, modifyMs: Long = 0L) =
        GlassesFtp.RemoteFile(name = name, size = size, modifiedMs = modifyMs)

    /** 실기기 MLSD 줄 그대로 (RTC 미동기화: 이름 1970년, modify 2098년) */
    private fun deviceFile(name: String = "19700115235618.jpeg", size: Long = 258698L) =
        GlassesFtp.parseListLine("perm=-rwxrwxrwx;modify=20980115235620;size=$size; $name")!!

    /** 기본 시간대(기기 설정)로 그 시각의 밀리초 — 앱도 같은 방식으로 이름·modify 를 읽는다 */
    private fun ms(y: Int, mo: Int, d: Int, h: Int, mi: Int) =
        java.util.Calendar.getInstance().apply {
            clear()
            set(y, mo - 1, d, h, mi, 0)
        }.timeInMillis

    @Test
    fun `실기기 사진처럼 2098년으로 찍힌 항목은 그럴듯한 시각이 아니다`() {
        val device = deviceFile()
        assertTrue("modify 가 해석되어야 한다", device.modifiedMs > 0L)
        assertTrue("2098년은 그럴듯한 시각이 아니다", !PhotoOrder.isPlausible(device.modifiedMs))
    }

    @Test
    fun `2098년 예전 사진보다 방금 찍은 2026년 사진을 먼저 고른다`() {
        // 예전 사진: RTC 오류로 2098년 스탬프. 방금 찍은 사진: 정상 시각.
        val old = deviceFile("19700115235618.jpeg", 100L)
        val justNow = file("20261210151230.jpeg", 200L, ms(2026, 12, 10, 15, 12))

        val ordered = PhotoOrder.newestFirst(listOf(old, justNow))

        assertEquals("방금 찍은 사진이 맨 앞", "20261210151230.jpeg", ordered.first().file.name)
        // 예전처럼 정렬하면 2098년 파일이 맨 앞에 왔다 (이 테스트가 그 회귀를 막는다)
        assertTrue(ordered.first().timeMs < deviceFile().modifiedMs)
    }

    @Test
    fun `둘 다 시계가 이상하면 파일명이 큰 쪽을 최신으로 본다`() {
        val first = deviceFile("19700115235618.jpeg")
        val second = deviceFile("19700115235959.jpeg")

        val ordered = PhotoOrder.newestFirst(listOf(first, second))

        // 둘 다 2098년 modify 지만 파일명 시각이 늦은 쪽이 최신
        assertEquals("19700115235959.jpeg", ordered.first().file.name)
        assertEquals(PhotoOrder.Source.NONE, ordered.first().source)
    }

    @Test
    fun `시각이 모두 같으면 목록에서 뒤에 온 것을 최신으로 본다`() {
        val a = deviceFile("19700115235618.jpeg")
        val b = deviceFile("19700115235618.jpeg")

        val ordered = PhotoOrder.newestFirst(listOf(a, b))

        assertEquals(1, ordered.first().index)
    }

    @Test
    fun `파일명에서 그럴듯한 시각을 읽는다`() {
        assertEquals(ms(2026, 12, 10, 12, 0), PhotoOrder.timeFromName("20261210120000.jpg"))
        assertEquals(ms(2026, 12, 10, 12, 0), PhotoOrder.timeFromName("DCIM/IMG_20261210120000.jpg"))
        // 1970년은 RTC 오류로 본다
        assertNull(PhotoOrder.timeFromName("19700115235618.jpeg"))
        assertNull(PhotoOrder.timeFromName("photo.jpg"))
    }

    @Test
    fun `수정시각이 그럴듯하면 파일명보다 그 값을 먼저 믿는다`() {
        val withTime = file("11111111111111.jpeg", 10L, ms(2026, 12, 10, 15, 0))
        val fromName = file("20261210160000.jpeg", 10L)

        val ordered = PhotoOrder.newestFirst(listOf(fromName, withTime))

        assertEquals(PhotoOrder.Source.MODIFY, ordered.first().source)
        assertEquals("11111111111111.jpeg", ordered.first().file.name)
    }

    @Test
    fun `안경 시계가 2030년을 넘는 미래 값도 걸러 낸다`() {
        assertTrue(PhotoOrder.isPlausible(ms(2030, 6, 1, 0, 0)))
        assertTrue(!PhotoOrder.isPlausible(ms(2031, 6, 1, 0, 0)))
        assertTrue(!PhotoOrder.isPlausible(ms(2098, 1, 15, 23, 56)))
        assertTrue(!PhotoOrder.isPlausible(0L))
        assertTrue(!PhotoOrder.isPlausible(ms(1970, 1, 15, 23, 56)))
    }
}
