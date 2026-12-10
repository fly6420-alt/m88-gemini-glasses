package com.m88.gemini.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket

/**
 * 가짜 안경 FTP 서버로 목록 → 다운로드 흐름을 끝까지 확인한다.
 *
 * 2026-12-10 실기기에서 서버가 MLSD 에 RFC 3659 사실(fact)을 붙여 답했고,
 * v2.3.4 는 그 줄 전체를 `RETR` 에 넘겨 `501 Unknown error` 가 났다.
 * 여기서는 서버가 받은 `RETR` 인자가 정확히 파일명인지까지 본다.
 */
class GlassesFtpDownloadTest {

    private val photoBytes = ByteArray(2048) { (it % 251).toByte() }
    private val photoName = "19700115235618.jpeg"
    private val mlsdLine =
        "perm=-rwxrwxrwx;modify=20980115235620;size=${photoBytes.size}; $photoName"

    /**
     * 필요한 명령만 흉내 내는 최소 FTP 서버. 받은 명령은 [commands] 에 쌓인다.
     *
     * [mlsdPrelim]·[retrPrelim] 은 데이터 전송 시작 응답이다. 실기기(2026-12-10)는
     * `RETR` 에 `150` 이 아니라 `125 Data connection already open; transfer starting.` 으로 답했다.
     */
    private inner class FakeGlassesServer(
        private val mlsdPrelim: String = "150 opening data connection",
        private val retrPrelim: String = "150 opening data connection"
    ) {
        val commands = mutableListOf<String>()
        private val control = ServerSocket(0)
        val port: Int get() = control.localPort
        private var dataServer: ServerSocket? = null
        @Volatile private var running = true

        fun start(): FakeGlassesServer {
            Thread {
                while (running) {
                    val client = runCatching { control.accept() }.getOrNull() ?: break
                    runCatching { serve(client) }
                }
            }.apply { isDaemon = true }.start()
            return this
        }

        private fun serve(client: Socket) {
            client.use {
                val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
                val out: OutputStream = client.getOutputStream()
                fun reply(text: String) {
                    out.write("$text\r\n".toByteArray(Charsets.UTF_8))
                    out.flush()
                }
                reply("220 fake glasses ftp ready")
                while (true) {
                    val line = reader.readLine() ?: return
                    commands.add(line)
                    val verb = line.substringBefore(' ').uppercase()
                    val arg = line.substringAfter(' ', "")
                    when (verb) {
                        "USER" -> reply("331 password required")
                        "PASS" -> reply("230 logged in")
                        "TYPE", "OPTS" -> reply("200 ok")
                        "PASV" -> {
                            val server = ServerSocket(0)
                            dataServer = server
                            val p = server.localPort
                            reply("227 Entering Passive Mode (127,0,0,1,${p / 256},${p % 256})")
                        }
                        "MLSD" -> {
                            reply(mlsdPrelim)
                            dataServer?.accept()?.use { data ->
                                data.getOutputStream().write(
                                    ("type=file;$mlsdLine\r\ntype=dir;modify=20261210120000;perm=el; DCIM\r\n")
                                        .toByteArray(Charsets.UTF_8)
                                )
                            }
                            dataServer?.close()
                            reply("226 transfer complete")
                        }
                        "RETR" -> {
                            // 이름이 목록 줄 전체면 서버는 501 로 거절한다 (v2.3.4 실기기 동작)
                            if (arg.contains(';') || arg.contains('=')) {
                                reply("501 Unknown error")
                            } else if (arg != photoName) {
                                reply("550 $arg: no such file")
                            } else {
                                reply(retrPrelim)
                                dataServer?.accept()?.use { data ->
                                    data.getOutputStream().write(photoBytes)
                                }
                                dataServer?.close()
                                reply("226 transfer complete")
                            }
                        }
                        "CWD" -> reply("550 not a directory")
                        "CDUP" -> reply("250 ok")
                        "QUIT" -> {
                            reply("221 bye")
                            return
                        }
                        else -> reply("502 not implemented")
                    }
                }
            }
        }

        fun stop() {
            running = false
            runCatching { control.close() }
        }
    }

    @Test
    fun `MLSD 목록 응답만으로 파일명을 얻어 사진을 끝까지 받는다`() {
        val server = FakeGlassesServer().start()
        try {
            val ftp = GlassesFtp.open(
                host = "127.0.0.1",
                port = server.port,
                user = "bk7258",
                password = "123456"
            )
            try {
                val files = ftp.listFiles()
                assertEquals(1, files.size)
                assertEquals(photoName, files[0].name)
                assertEquals(photoBytes.size.toLong(), files[0].size)
                assertFalse(files[0].isDir)

                val bytes = ftp.downloadToBytes(files[0].name)
                assertTrue("받은 바이트가 원본과 다릅니다", bytes.contentEquals(photoBytes))
            } finally {
                ftp.close()
            }
            val retr = server.commands.filter { it.startsWith("RETR ") }
            assertEquals(listOf("RETR $photoName"), retr)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `서버가 125 로 전송 시작을 알려도 목록과 사진을 받는다`() {
        val prelim125 = "125 Data connection already open; transfer starting."
        val server = FakeGlassesServer(mlsdPrelim = prelim125, retrPrelim = prelim125).start()
        try {
            val ftp = GlassesFtp.open(
                host = "127.0.0.1",
                port = server.port,
                user = "bk7258",
                password = "123456"
            )
            try {
                val files = ftp.listFiles()
                assertEquals(1, files.size)
                assertEquals(photoName, files[0].name)

                val bytes = ftp.downloadToBytes(files[0].name)
                assertTrue("125 응답 뒤 받은 바이트가 원본과 다릅니다", bytes.contentEquals(photoBytes))
            } finally {
                ftp.close()
            }
            assertEquals(listOf("RETR $photoName"), server.commands.filter { it.startsWith("RETR ") })
        } finally {
            server.stop()
        }
    }

    @Test
    fun `목록은 150, 사진 요청은 125 로 답해도 받는다`() {
        val server = FakeGlassesServer(
            mlsdPrelim = "150 opening data connection",
            retrPrelim = "125 Data connection already open; transfer starting."
        ).start()
        try {
            val ftp = GlassesFtp.open(
                host = "127.0.0.1",
                port = server.port,
                user = "bk7258",
                password = "123456"
            )
            try {
                val files = ftp.listFiles()
                assertEquals(photoName, files[0].name)
                val bytes = ftp.downloadToBytes(files[0].name)
                assertTrue(bytes.contentEquals(photoBytes))
            } finally {
                ftp.close()
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun `목록 줄을 그대로 넘겨도 파일명만 RETR 로 나간다`() {
        val server = FakeGlassesServer().start()
        try {
            val ftp = GlassesFtp.open(
                host = "127.0.0.1",
                port = server.port,
                user = "bk7258",
                password = "123456"
            )
            try {
                // 예전 버그처럼 목록 줄 전체가 이름으로 들어온 경우를 일부러 재현한다
                val bytes = ftp.downloadToBytes(mlsdLine)
                assertTrue(bytes.contentEquals(photoBytes))
            } finally {
                ftp.close()
            }
            assertEquals(listOf("RETR $photoName"), server.commands.filter { it.startsWith("RETR ") })
        } finally {
            server.stop()
        }
    }
}
