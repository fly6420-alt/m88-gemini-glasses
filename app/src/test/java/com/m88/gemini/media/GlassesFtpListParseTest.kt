package com.m88.gemini.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 안경 FTP 목록 줄 해석 테스트.
 *
 * v2.3.4 실기기 오류: 서버가 MLSD 로 `perm=-rwxrwxrwx;modify=20980115235620;size=258698; 19700115235618.jpeg`
 * 를 주는데, 첫 번째 `;` 뒤를 모두 파일명으로 써서 `RETR` 에 줄 전체가 들어가 `501 Unknown error` 가 났다.
 */
class GlassesFtpListParseTest {

    // 2026-12-10 실물 오류 메시지에 찍힌 그 줄
    private val deviceLine =
        "perm=-rwxrwxrwx;modify=20980115235620;size=258698; 19700115235618.jpeg"

    @Test
    fun `실기기 MLSD 줄에서 파일명-크기만 뽑는다`() {
        val file = GlassesFtp.parseListLine(deviceLine)
        assertNotNull(file)
        file!!
        assertEquals("19700115235618.jpeg", file.name)
        assertEquals(258698L, file.size)
        assertFalse(file.isDir)
        assertTrue("modify 값이 해석되지 않았다", file.modifiedMs > 0L)
    }

    @Test
    fun `RETR 로 넘길 이름은 목록 줄 전체가 아니다`() {
        val name = GlassesFtp.fileNameOnly(deviceLine)
        assertEquals("19700115235618.jpeg", name)
        assertFalse(name.contains("perm="))
        assertFalse(name.contains(";"))
        assertFalse(name.contains("size="))
    }

    @Test
    fun `실사실 순서가 달라도 같은 결과`() {
        val file = GlassesFtp.parseListLine("size=258698;modify=20261210120000;perm=rw; 19700115235618.jpeg")
        assertNotNull(file)
        assertEquals("19700115235618.jpeg", file!!.name)
        assertEquals(258698L, file.size)
    }

    @Test
    fun `파일명에 세미콜론과 공백이 있어도 이름 전체를 지킨다`() {
        val file = GlassesFtp.parseListLine("size=10;modify=20261210120000; my; photo 2.jpg")
        assertNotNull(file)
        assertEquals("my; photo 2.jpg", file!!.name)
        assertEquals(10L, file.size)
    }

    @Test
    fun `type=dir 는 디렉터리로 본다`() {
        val file = GlassesFtp.parseListLine("type=dir;modify=20261210120000;perm=flcdmpe; DCIM")
        assertNotNull(file)
        assertTrue(file!!.isDir)
    }

    @Test
    fun `type 이 없어도 perm 에 읽기 권한이 없으면 디렉터리`() {
        val dir = GlassesFtp.parseListLine("perm=el; PHOTO")
        assertNotNull(dir)
        assertTrue(dir!!.isDir)

        val photo = GlassesFtp.parseListLine("perm=r; 19700115235618.jpeg")
        assertNotNull(photo)
        assertFalse(photo!!.isDir)
    }

    @Test
    fun `ls -l 형식 LIST 줄도 해석한다`() {
        val file = GlassesFtp.parseListLine(
            "-rw-r--r-- 1 bk7258 bk7258 258698 Jan 15 23:56 19700115235618.jpeg"
        )
        assertNotNull(file)
        assertEquals("19700115235618.jpeg", file!!.name)
        assertEquals(258698L, file.size)
        assertFalse(file.isDir)

        val dir = GlassesFtp.parseListLine("drwxrwxrwx 1 bk7258 bk7258 0 Jan 15 23:56 DCIM")
        assertNotNull(dir)
        assertTrue(dir!!.isDir)
    }

    @Test
    fun `파일명만 온 NLST 줄도 받아들인다`() {
        val file = GlassesFtp.parseListLine("20261210_120000.jpg")
        assertNotNull(file)
        assertEquals("20261210_120000.jpg", file!!.name)
    }

    @Test
    fun `빈 줄-점-점-응답 줄은 버린다`() {
        assertNull(GlassesFtp.parseListLine(""))
        assertNull(GlassesFtp.parseListLine("   "))
        assertNull(GlassesFtp.parseListLine("."))
        assertNull(GlassesFtp.parseListLine(".."))
        assertNull(GlassesFtp.parseListLine("226 Transfer complete."))
    }

    @Test
    fun `하위 폴더 이름이 붙어도 경로는 그대로 두고 앞의 점슬래시만 막는다`() {
        assertEquals("DCIM/x.jpg", GlassesFtp.fileNameOnly("DCIM/x.jpg"))
        assertEquals("x.jpg", GlassesFtp.fileNameOnly("./x.jpg"))
    }
}
