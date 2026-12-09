package com.m88.gemini.media

import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * M88Pro 안경의 FTP 서버에서 사진을 받아 오는 최소 구현.
 *
 * 안경은 Wi-Fi(휴대폰 핫스팟)에 붙으면 자기 IP 로 FTP 서버를 연다.
 * 접속 정보는 공식 앱에 하드코딩된 값 그대로다 — 포트 21, 사용자 `bk7258`, 비밀번호 `123456`.
 * (근거: `com.sxr.sdk.ble.keepfit.service.BluetoothLeService` 의 `FtpDownloadTask` 호출부)
 *
 * Apache Commons Net 을 쓰지 않고 필요한 명령(USER/PASS/TYPE/PASV/MLSD/LIST/RETR)만 직접 다룬다.
 */
class GlassesFtp private constructor(
    private val control: Socket,
    private val reader: BufferedReader,
    private val writer: OutputStream
) {

    companion object {
        private const val TAG = "GlassesFtp"

        /**
         * 안경이 IP 를 알려 오지 않을 때를 대비한 마지막 수단.
         * 휴대폰이 방금 연 핫스팟(192.168.x.0/24) 안에서 FTP(21)가 열린 호스트를 찾는다.
         * 우리가 만든 임시망 안에서만, .2~.12 만 순서대로 확인한다.
         */
        fun findGlassesHost(timeoutMs: Int = 250): String? {
            val prefixes = ownHotspotPrefixes()
            for (prefix in prefixes) {
                for (host in 2..12) {
                    val ip = "$prefix.$host"
                    try {
                        Socket().use { socket ->
                            socket.connect(InetSocketAddress(ip, 21), timeoutMs)
                            socket.soTimeout = 800
                            val greeting = socket.getInputStream()
                                .bufferedReader(Charsets.UTF_8).readLine()
                            if (greeting != null && greeting.startsWith("220")) {
                                Log.d(TAG, "FTP 호스트 발견: $ip")
                                return ip
                            }
                        }
                    } catch (e: Exception) {
                        // 닫혀 있거나 안경이 아님 — 다음 주소로
                    }
                }
            }
            return null
        }

        /** 휴대폰이 가진 192.168.x 형태의 사설 주소 앞 세 자리 */
        private fun ownHotspotPrefixes(): List<String> {
            val out = LinkedHashSet<String>()
            runCatching {
                for (nif in java.net.NetworkInterface.getNetworkInterfaces()) {
                    if (!nif.isUp) continue
                    for (addr in nif.inetAddresses) {
                        val host = addr.hostAddress ?: continue
                        if (host.startsWith("192.168.")) {
                            out.add(host.substringBeforeLast('.'))
                        }
                    }
                }
            }
            return out.toList()
        }

        fun open(
            host: String,
            port: Int = 21,
            user: String,
            password: String,
            timeoutMs: Int = 8_000
        ): GlassesFtp {
            val socket = Socket()
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            socket.soTimeout = timeoutMs
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val writer = socket.getOutputStream()
            val ftp = GlassesFtp(socket, reader, writer)
            ftp.readReply() // 220
            val userReply = ftp.command("USER $user")
            val pass = if (userReply.startsWith("230")) {
                userReply
            } else {
                ftp.command("PASS $password")
            }
            if (!pass.startsWith("230")) {
                ftp.close()
                throw FtpError("안경 FTP 로그인이 거부되었습니다: $pass")
            }
            ftp.command("TYPE I")
            ftp.command("OPTS UTF8 ON", ignoreError = true)
            return ftp
        }
    }

    class FtpError(message: String) : Exception(message)

    data class RemoteFile(
        val name: String,
        val size: Long,
        val modifiedMs: Long
    )

    /** 목록을 읽는다. MLSD 를 먼저 시도하고, 안 되면 LIST 로 넘어간다. */
    fun listFiles(): List<RemoteFile> {
        val mlsd = runCatching { mlSd() }.getOrNull()
        if (!mlsd.isNullOrEmpty()) return mlsd
        return list()
    }

    private fun mlSd(): List<RemoteFile> {
        val data = openPassive()
        val reply = command("MLSD")
        if (!reply.startsWith("150")) {
            data.close()
            throw FtpError("MLSD 거부: $reply")
        }
        val files = ArrayList<RemoteFile>()
        data.getInputStream().bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { line ->
                val semi = line.indexOf(';')
                if (semi <= 0) return@forEach
                val head = line.substring(0, semi)
                val name = line.substring(semi + 1).trim()
                if (name.isEmpty() || name == "." || name == "..") return@forEach
                val attrs = head.split(";")
                var size = 0L
                var modified = 0L
                var isDir = false
                for (attr in attrs) {
                    val eq = attr.indexOf('=').let { if (it < 0) attr.length else it }
                    val key = attr.substring(0, eq).trim().lowercase(Locale.US)
                    val value = if (eq + 1 <= attr.length - 1) attr.substring(eq + 1) else ""
                    when (key) {
                        "type" -> isDir = value.equals("dir", true)
                        "size" -> size = value.toLongOrNull() ?: 0L
                        "modify" -> modified = parseMlsdTime(value)
                    }
                }
                if (!isDir) files.add(RemoteFile(name, size, modified))
            }
        }
        data.close()
        readReply()
        return files
    }

    private fun list(): List<RemoteFile> {
        val data = openPassive()
        val reply = command("LIST")
        if (!reply.startsWith("150")) {
            data.close()
            throw FtpError("목록 요청 거부: $reply")
        }
        val files = ArrayList<RemoteFile>()
        val regex = Regex("""^[bcdlps-][rwxStTs-]{9}\S*\s+\d+\s+\S+\s+\S+\s+(\d+)\s+\S+\s+\S+\s+\S+\s+(.+)$""")
        data.getInputStream().bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { line ->
                if (line.startsWith("d")) return@forEach
                val m = regex.find(line)
                if (m != null) {
                    val name = m.groupValues[2].trim()
                    if (name.isNotEmpty() && name != "." && name != "..") {
                        files.add(RemoteFile(name, m.groupValues[1].toLongOrNull() ?: 0L, 0L))
                    }
                } else {
                    val parts = line.trim().split(Regex("\\s+"))
                    if (parts.size >= 9) {
                        files.add(RemoteFile(parts.last(), parts[4].toLongOrNull() ?: 0L, 0L))
                    }
                }
            }
        }
        data.close()
        readReply()
        return files
    }

    /** 파일 하나를 받아 [out] 에 쓴다. */
    fun retrieve(name: String, out: OutputStream): Long {
        val data = openPassive()
        val reply = command("RETR $name")
        if (!reply.startsWith("150")) {
            data.close()
            throw FtpError("사진 요청 거부($name): $reply")
        }
        var total = 0L
        BufferedInputStream(data.getInputStream()).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                out.write(buffer, 0, read)
                total += read
            }
        }
        out.flush()
        data.close()
        readReply()
        return total
    }

    fun downloadToBytes(name: String): ByteArray {
        val out = ByteArrayOutputStream()
        retrieve(name, out)
        return out.toByteArray()
    }

    fun close() {
        runCatching { command("QUIT", ignoreError = true) }
        runCatching { reader.close() }
        runCatching { writer.close() }
        runCatching { control.close() }
        Log.d(TAG, "FTP 연결 종료")
    }

    // ------------------------------------------------------------ 내부

    private fun openPassive(): Socket {
        val reply = command("PASV")
        if (!reply.startsWith("227")) throw FtpError("PASV 거부: $reply")
        val start = reply.indexOf('(')
        val end = reply.indexOf(')', start + 1)
        if (start < 0 || end < 0) throw FtpError("PASV 응답을 해석하지 못했습니다: $reply")
        val numbers = reply.substring(start + 1, end)
            .split(',')
            .mapNotNull { it.trim().toIntOrNull() }
        if (numbers.size < 6) throw FtpError("PASV 주소가 이상합니다: $reply")
        val host = numbers.take(4).joinToString(".")
        val port = numbers[4] * 256 + numbers[5]
        val socket = Socket()
        socket.connect(InetSocketAddress(host, port), 8_000)
        socket.soTimeout = 15_000
        return socket
    }

    private fun command(text: String, ignoreError: Boolean = false): String {
        writer.write((text + "\r\n").toByteArray(Charsets.UTF_8))
        writer.flush()
        val reply = readReply()
        if (!ignoreError && reply.startsWith("4") || reply.startsWith("5")) {
            if (!ignoreError) Log.w(TAG, "명령 실패: $text -> $reply")
        }
        return reply
    }

    /** 여러 줄 응답(`123-...` … `123 ...`)도 한 번에 읽는다. */
    private fun readReply(): String {
        val first = reader.readLine() ?: throw FtpError("안경 FTP 응답이 없습니다.")
        if (first.length >= 4 && first[3] == '-') {
            val code = first.substring(0, 3)
            while (true) {
                val line = reader.readLine() ?: break
                if (line.startsWith("$code ")) return line
            }
        }
        return first
    }

    private fun parseMlsdTime(value: String): Long {
        return runCatching {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
            fmt.parse(value.substring(0, 14))?.time ?: 0L
        }.getOrDefault(0L)
    }
}
