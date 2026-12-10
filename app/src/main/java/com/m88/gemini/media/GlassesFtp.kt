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
    private val writer: OutputStream,
    /** 안경 AP 에 묶인 소켓 팩토리 (null 이면 기본 라우팅) */
    private val factory: javax.net.SocketFactory? = null
) {

    companion object {
        private const val TAG = "GlassesFtp"

        /**
         * 안드로이드가 테더링/모바일 핫스팟에 쓰는 기본 대역.
         * 사용자가 켜 둔 2.4GHz 핫스팟을 쓸 때는 인터페이스 열거(ownHotspotPrefixes)가
         * ap 인터페이스를 놓치는 기기가 있어 이 대역들을 마지막 수단으로 함께 훑는다.
         */
        val TETHER_PREFIXES: List<String> = listOf(
            "192.168.43",   // AOSP 기본 테더링 (안드로이드 폰 대다수)
            "192.168.48",   // 삼성 등에서 쓰는 대역 (2026-12-10 실물 로그의 게이트웨이)
            "192.168.137",  // 윈도우 인터넷 공유·일부 제조사
            "192.168.165"
        )

        /**
         * 안경이 IP 를 알려 오지 않거나 알려 준 IP 가 쓸 수 없을 때의 마지막 수단.
         *
         * 휴대폰이 방금 연 핫스팟(예: 192.168.48.1/24) 은 안경 한 대만 붙어 있는 우리망이다.
         * 그래서 .2~.254 를 여러 개씩 동시에 접속해 FTP(21) 인사를 `220` 으로 돌려주는 호스트를 찾는다.
         * (한 번에 하나씩 250ms 로 훑으면 1분이 넘게 걸려 실제로는 못 찾던 것을 병렬로 바꿨다)
         *
         * 대역은 **하나씩 차례로** 훑는다 — 힌트 대역에서 찾으면 나머지 대역은 건너뛴다.
         *
         * @param hintPrefix 안경이 `54 04` 로 알려 준 서브넷(예: `192.168.48`).
         *   주어지면 **가장 먼저** 훑는다 — 안드로이드 17·삼성 기기에서 `NetworkInterface` 열거가
         *   핫스팟 인터페이스를 놓쳐도 이 대역은 확실히 훑을 수 있다.
         * @param extraPrefixes 휴대폰 인터페이스에 안 잡히는 테더링 대역([TETHER_PREFIXES]).
         * @param onNote 사용자 화면(대화 기록)에 남길 짧은 진행 문장.
         */
        fun findGlassesHost(
            timeoutMs: Int = 300,
            poolSize: Int = 48,
            hintPrefix: String? = null,
            extraPrefixes: List<String> = emptyList(),
            onNote: ((String) -> Unit)? = null
        ): String? {
            val prefixes = candidatePrefixes(hintPrefix, extraPrefixes)
            if (prefixes.isEmpty()) {
                Log.d(TAG, "FTP 탐색 대역이 없습니다")
                onNote?.invoke("FTP 탐색: 훑을 대역 없음(휴대폰 로컬 주소를 찾지 못함)")
                return null
            }
            Log.d(TAG, "FTP 탐색 대역: " + prefixes.joinToString())
            val scanned = ArrayList<String>()
            for (prefix in prefixes) {
                scanned.add(prefix)
                val host = scanPrefix(prefix, timeoutMs, poolSize)
                if (host != null) {
                    Log.d(TAG, "FTP 호스트 발견: $host")
                    onNote?.invoke("FTP 탐색 ${scanned.joinToString()} → $host 발견")
                    return host
                }
            }
            Log.d(TAG, "FTP 호스트를 찾지 못했습니다")
            onNote?.invoke("FTP 탐색 ${scanned.joinToString()} → 안경 없음")
            return null
        }

        /**
         * 훑을 대역 순서: 안경이 알려 준 힌트 → 휴대폰 인터페이스 주소 → 테더링 기본 대역.
         * 중복은 지우고 등장 순서를 지킨다.
         */
        fun candidatePrefixes(
            hintPrefix: String? = null,
            extraPrefixes: List<String> = emptyList()
        ): List<String> {
            val prefixes = LinkedHashSet<String>()
            hintPrefix?.trim()?.takeIf { it.isNotEmpty() }?.let { prefixes.add(it) }
            prefixes.addAll(ownHotspotPrefixes())
            for (prefix in extraPrefixes) {
                prefix.trim().takeIf { it.isNotEmpty() }?.let { prefixes.add(it) }
            }
            return prefixes.toList()
        }

        /** 한 대역(`prefix`.2~254)을 병렬로 훑어 FTP(21) 인사를 돌려주는 호스트를 찾는다. */
        private fun scanPrefix(prefix: String, timeoutMs: Int, poolSize: Int): String? {
            val found = java.util.concurrent.atomic.AtomicReference<String?>(null)
            val pool = java.util.concurrent.Executors.newFixedThreadPool(poolSize)
            val remaining = java.util.concurrent.atomic.AtomicInteger(253)
            try {
                for (host in 2..254) {
                    val ip = "$prefix.$host"
                    pool.execute {
                        try {
                            if (found.get() == null && probeFtp(ip, timeoutMs)) {
                                found.compareAndSet(null, ip)
                            }
                        } finally {
                            remaining.decrementAndGet()
                        }
                    }
                }
                // 그 대역에서 가장 빠른 응답을 먼저 받기 위해 조금씩 기다린다
                // (.2~.254 / 48개 동시 ≈ 2~4초, 응답이 없으면 8초에서 포기)
                val deadline = System.currentTimeMillis() + 8_000L
                while (System.currentTimeMillis() < deadline && found.get() == null) {
                    if (remaining.get() <= 0) break
                    Thread.sleep(40L)
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                pool.shutdownNow()
            }
            return found.get()
        }

        /** 그 주소가 안경 FTP 서버인지 (220 인사 확인) */
        private fun probeFtp(ip: String, timeoutMs: Int): Boolean {
            return try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(ip, 21), timeoutMs)
                    socket.soTimeout = 700
                    val greeting = socket.getInputStream()
                        .bufferedReader(Charsets.UTF_8).readLine()
                    greeting != null && greeting.startsWith("220")
                }
            } catch (e: Exception) {
                false
            }
        }

        /** 이 주소가 휴대폰 자신의 것인지 (핫스팟 게이트웨이 IP 를 안경 IP 로 착각하지 않게) */
        fun isOwnAddress(ip: String): Boolean {
            return runCatching {
                for (nif in java.net.NetworkInterface.getNetworkInterfaces()) {
                    if (!nif.isUp) continue
                    for (addr in nif.inetAddresses) {
                        if (addr.hostAddress == ip) return true
                    }
                }
                false
            }.getOrDefault(false)
        }

        /**
         * 휴대폰이 가진 사설 주소 앞 세 자리. 핫스팟(ap·wlan) 인터페이스를 먼저 둔다.
         * (모바일 데이터 10.x/172.x 대역을 먼저 훑으면 엉뚱한 호스트를 찾을 수 있다)
         */
        private fun ownHotspotPrefixes(): List<String> = localPrefixesDetailed().map { it.prefix }

        /** 휴대폰의 로컬 주소 하나 — 어느 인터페이스(핫스팟인지)에서 왔는지를 함께 보관한다. */
        data class LocalPrefix(
            val prefix: String,
            val address: String,
            val iface: String,
            val isHotspot: Boolean
        ) {
            /** 화면용 표기: `192.168.43.1(ap0)` */
            val label: String get() = if (iface.isBlank()) address else "$address($iface)"
        }

        /**
         * 휴대폰의 로컬 대역과 인터페이스 이름 목록.
         *
         * 핫스팟 판별: 인터페이스 이름(ap·softap·swlan 등)이거나, 주소가 `…​.1`(게이트웨이)인 경우.
         * 폰이 핫스팟을 열면 그 인터페이스 주소는 항상 x.x.x.1 이다.
         * 이 판별로 "핫스팟이 꺼져 있는데 저장한 핫스팟으로 붙이려 한다" 를 화면에 알려 준다.
         */
        fun localPrefixesDetailed(): List<LocalPrefix> {
            val hotspot = LinkedHashSet<String>()
            val hotspotNamed = HashMap<String, String>()
            val others = LinkedHashSet<String>()
            val otherNamed = HashMap<String, String>()
            val addressOf = HashMap<String, String>()
            runCatching {
                for (nif in java.net.NetworkInterface.getNetworkInterfaces()) {
                    if (!nif.isUp || nif.isLoopback) continue
                    val name = nif.name.lowercase(Locale.US)
                    if (name.startsWith("rmnet") || name.startsWith("ccmni")) continue
                    val hotspotByName = name.startsWith("ap") || name.startsWith("softap") ||
                        name.startsWith("swlan") || name.startsWith("wlan1") ||
                        name.contains("p2p") || name.contains("softap")
                    for (addr in nif.inetAddresses) {
                        val host = addr.hostAddress ?: continue
                        if (!(host.startsWith("192.168.") || host.startsWith("10.") ||
                                host.startsWith("172."))
                        ) {
                            continue
                        }
                        val prefix = host.substringBeforeLast('.')
                        addressOf.putIfAbsent(prefix, host)
                        if (hotspotByName || host.endsWith(".1")) {
                            hotspot.add(prefix)
                            hotspotNamed[prefix] = nif.name
                        } else {
                            others.add(prefix)
                            otherNamed[prefix] = nif.name
                        }
                    }
                }
            }
            val out = ArrayList<LocalPrefix>()
            for (prefix in hotspot + others) {
                val hotspotName = hotspotNamed[prefix]
                out.add(
                    LocalPrefix(
                        prefix = prefix,
                        address = addressOf[prefix].orEmpty(),
                        iface = hotspotName ?: otherNamed[prefix].orEmpty(),
                        isHotspot = hotspotName != null
                    )
                )
            }
            return out
        }

        /** 로컬 대역을 화면용 한 줄로: `192.168.43.1(ap0), 10.1.2.7(wlan0)` */
        fun describeLocalPrefixes(): String =
            localPrefixesDetailed().joinToString(", ") { it.label }

        /** 소켓 팩토리에 묶인 새 소켓 (팩토리가 없으면 기본 소켓) */
        private fun newSocket(factory: javax.net.SocketFactory?): Socket =
            (factory?.createSocket() as? Socket) ?: Socket()

        fun open(
            host: String,
            port: Int = 21,
            user: String,
            password: String,
            timeoutMs: Int = 8_000,
            factory: javax.net.SocketFactory? = null
        ): GlassesFtp {
            val socket = newSocket(factory)
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            socket.soTimeout = timeoutMs
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val writer = socket.getOutputStream()
            val ftp = GlassesFtp(socket, reader, writer, factory)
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

    /** 안경 AP 네트워크에 묶인 소켓을 만든다 (모바일 데이터로 새지 않게). */
    private fun newSocket(): Socket = newSocket(factory)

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
        val socket = newSocket()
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
