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

        /** 사진이 루트에 없을 때 차례대로 들어가 볼 만한 하위 폴더 (안경 펌웨어마다 다르다) */
        val PHOTO_DIRS: List<String> = listOf("DCIM", "PHOTO", "Photos", "photos", "IMG", "PIC", "100MEDIA")

        /** `ls -l` 형식 목록 줄: 권한 + 링크수 + 소유자 + 그룹 + 크기 + 날짜… + 이름 */
        private val UNIX_LIST_REGEX = Regex(
            """^[bcdlps-][rwxStTs-]{9}\S*\s+\d+\s+\S+\s+\S+\s+(\d+)\s+\S+\s+\S+\s+\S+\s+(.+)$"""
        )

        /**
         * 목록 한 줄을 파일 정보로 해석한다. `MLSD`·`LIST` 응답에 함께 쓴다.
         *
         * 안경 서버는 `MLSD` 에 RFC 3659 형식으로 답한다:
         * ```
         * perm=-rwxrwxrwx;modify=20980115235620;size=258698; 19700115235618.jpeg
         * ```
         * 사실(fact) 구역은 **`; `(세미콜론 + 공백) 한 곳**에서 끝나고 그 뒤 전체가 파일명이다.
         * 예전 구현은 **첫 번째 `;`** 뒤를 모두 파일명으로 써서 `RETR` 에 줄 전체를 넘겨
         * `501 Unknown error` 가 났다 (v2.3.4 실기기 오류).
         *
         * 파일명에 `;` 가 들어 있어도 안전하도록 구분자는 첫 번째 `; ` 만 쓰고,
         * 사실 구역에 `=` 가 있는지([looksLikeFacts])를 먼저 확인한다.
         */
        fun parseListLine(line: String): RemoteFile? {
            val raw = line.trimEnd('\r')
            if (raw.isBlank()) return null
            val split = splitFactsAndName(raw)
            if (split != null) {
                val name = split.second
                if (!isPlainName(name)) return null
                val facts = parseFacts(split.first)
                return RemoteFile(
                    name = name,
                    size = facts["size"]?.toLongOrNull() ?: 0L,
                    modifiedMs = parseMlsdTime(facts["modify"]),
                    isDir = isDirectoryFacts(facts)
                )
            }
            val unix = UNIX_LIST_REGEX.find(raw)
            if (unix != null) {
                val name = unix.groupValues[2].trim()
                if (!isPlainName(name)) return null
                return RemoteFile(
                    name = name,
                    size = unix.groupValues[1].toLongOrNull() ?: 0L,
                    modifiedMs = 0L,
                    isDir = raw.startsWith("d")
                )
            }
            // `NLST` 처럼 파일명만 온 경우 (공백이나 숫자로 시작하는 이름도 그대로 둔다)
            val plain = raw.trim()
            if (plain.isEmpty() || plain.contains('=')) return null
            // FTP 응답 줄(`226 Transfer complete.`)이 섞여 들어온 경우만 걸러 낸다
            if (plain.matches(Regex("""^\d{3}[ -].*"""))) return null
            if (!isPlainName(plain)) return null
            return RemoteFile(plain, 0L, 0L, false)
        }

        /**
         * 목록 줄 전체가 이름으로 들어와도 `; ` 뒤의 파일명만 남긴다.
         * (v2.3.4 버그: `perm=…;size=…; 19700115235618.jpeg` 전체를 이름으로 썼다)
         */
        fun fileNameOnly(raw: String): String {
            var clean = raw.trimEnd('\r', '\n')
            splitFactsAndName(clean)?.let { clean = it.second }
            return clean.trim().removePrefix("./")
        }

        /** `사실구역; 파일명` 을 둘로 나눈다. 사실 구역이 없으면 null. */
        private fun splitFactsAndName(raw: String): Pair<String, String>? {
            val withSpace = raw.indexOf("; ")
            if (withSpace > 0 && looksLikeFacts(raw.substring(0, withSpace))) {
                return raw.substring(0, withSpace) to raw.substring(withSpace + 2)
            }
            val lastSemi = raw.lastIndexOf(';')
            if (lastSemi > 0 && looksLikeFacts(raw.substring(0, lastSemi))) {
                return raw.substring(0, lastSemi) to raw.substring(lastSemi + 1)
            }
            return null
        }

        /** `key=value;key=value` 모양인지 (파일명에 `=`·`;` 가 있을 때와 구분한다) */
        private fun looksLikeFacts(text: String): Boolean {
            if (!text.contains('=')) return false
            return text.split(';').all { it.contains('=') }
        }

        private fun parseFacts(text: String): Map<String, String> {
            val facts = HashMap<String, String>()
            for (token in text.split(';')) {
                val eq = token.indexOf('=')
                if (eq <= 0) continue
                val key = token.substring(0, eq).trim().lowercase(Locale.US)
                if (key.isNotEmpty()) facts[key] = token.substring(eq + 1).trim()
            }
            return facts
        }

        /**
         * 디렉터리인지. `type=dir` 이 확실한 신호이고, 없으면 `perm` 으로 본다.
         * 디렉터리 권한에는 `e`(들어가기)·`l`(목록) 이 있고 파일 읽기 권한 `r` 은 없다.
         */
        private fun isDirectoryFacts(facts: Map<String, String>): Boolean {
            val type = facts["type"]
            if (type != null) {
                return type.equals("dir", true) || type.equals("cdir", true) || type.equals("pdir", true)
            }
            val perm = facts["perm"].orEmpty()
            return perm.contains('e') && !perm.contains('r')
        }

        private fun isPlainName(name: String): Boolean =
            name.isNotEmpty() && name != "." && name != ".."

        /** MLSx `modify` 값(`yyyyMMddHHmmss[\.소수]`, UTC)을 밀리초로. 해석 실패는 0. */
        fun parseMlsdTime(value: String?): Long {
            if (value.isNullOrBlank()) return 0L
            val digits = value.takeWhile { it.isDigit() }
            if (digits.length < 14) return 0L
            return runCatching {
                SimpleDateFormat("yyyyMMddHHmmss", Locale.US).parse(digits.substring(0, 14))?.time ?: 0L
            }.getOrDefault(0L)
        }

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
        val modifiedMs: Long,
        /** 서버가 디렉터리로 알려 준 항목 (`type=dir` 또는 `perm` 에 읽기 권한 없음). 사진 후보에서 뺀다. */
        val isDir: Boolean = false
    )

    /** 현재 디렉터리(안경 저장소 루트) 목록을 읽는다. MLSD 를 먼저 시도하고, 안 되면 LIST 로 넘어간다. */
    fun listFiles(): List<RemoteFile> {
        val mlsd = runCatching { mlSd() }.getOrNull()
        if (!mlsd.isNullOrEmpty()) return mlsd
        return list()
    }

    /**
     * 하위 디렉터리([dir])로 들어가 목록을 읽고, 끝나면 `CDUP` 으로 원래 위치로 돌아온다.
     * 안경 펌웨어에 따라 사진이 `DCIM`·`PHOTO` 같은 폴더 안에 있을 때 쓴다.
     */
    fun listFilesIn(dir: String): List<RemoteFile> {
        val clean = usableName(dir)
        if (clean.isEmpty()) return emptyList()
        val reply = command("CWD $clean")
        if (!reply.startsWith("250")) {
            Log.d(TAG, "CWD $clean 거부: $reply")
            return emptyList()
        }
        try {
            return listFiles()
        } finally {
            command("CDUP", ignoreError = true)
        }
    }

    private fun mlSd(): List<RemoteFile> {
        val data = openPassive()
        val reply = command("MLSD")
        if (!isPreliminary(reply)) {
            data.close()
            throw FtpError("MLSD 거부: $reply")
        }
        val files = ArrayList<RemoteFile>()
        data.getInputStream().bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { line ->
                val file = parseListLine(line) ?: return@forEach
                if (!file.isDir) files.add(file)
            }
        }
        data.close()
        val done = readReply()
        Log.d(TAG, "MLSD 목록 ${files.size}개($done): " + files.joinToString { "${it.name}(${it.size}B)" })
        return files
    }

    private fun list(): List<RemoteFile> {
        val data = openPassive()
        val reply = command("LIST")
        if (!isPreliminary(reply)) {
            data.close()
            throw FtpError("목록 요청 거부: $reply")
        }
        val files = ArrayList<RemoteFile>()
        data.getInputStream().bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { line ->
                val file = parseListLine(line) ?: return@forEach
                if (!file.isDir) files.add(file)
            }
        }
        data.close()
        val done = readReply()
        Log.d(TAG, "LIST 목록 ${files.size}개($done): " + files.joinToString { "${it.name}(${it.size}B)" })
        return files
    }

    /**
     * 파일 하나를 받아 [out] 에 쓴다.
     *
     * [name] 은 목록에서 얻은 이름 그대로이거나 `DCIM/x.jpg` 처럼 하위 경로가 붙어 있어도 된다.
     * 경로째 `RETR` 을 거절하는 서버를 위해, 실패하면 그 폴더로 `CWD` 한 뒤 파일명만으로 다시 시도한다.
     */
    fun retrieve(name: String, out: OutputStream): Long {
        val clean = usableName(name)
        if (clean.isEmpty()) throw FtpError("사진 파일 이름이 비어 있습니다.")
        var attempt = tryOpenRetrieve(clean)
        if (attempt.data == null) {
            Log.w(TAG, "RETR 거부($clean): ${attempt.reply}")
            val slash = clean.indexOf('/')
            if (slash in 1 until clean.length - 1) {
                val dir = clean.substring(0, slash)
                val file = usableName(clean.substring(slash + 1))
                val entered = command("CWD $dir").startsWith("250")
                if (entered) {
                    try {
                        attempt = tryOpenRetrieve(file)
                    } finally {
                        command("CDUP", ignoreError = true)
                    }
                }
            }
        }
        val data = attempt.data ?: throw FtpError("사진 요청 거부($clean): ${attempt.reply}")
        var total = 0L
        try {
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
        } finally {
            runCatching { data.close() }
        }
        val done = readReply()
        // 안경은 정상 전송 뒤 `226 Transfer complete.` 를 보낸다. 2xx 가 아니면 데이터가 잘렸을 수 있다.
        if (!done.startsWith("2")) {
            Log.w(TAG, "RETR $clean 완료 응답이 2xx가 아닙니다: $done (${total}B 받음)")
        }
        return total
    }

    /**
     * `RETR` 을 한 번 보내고, 데이터 전송 시작 응답이면 데이터 소켓을, 아니면 거부 응답을 돌려준다.
     *
     * RFC 959 의 1xx 는 **모두** 데이터 전송 시작(Positive Preliminary Reply)이다.
     * 안경은 상황에 따라 `150 Opening data connection` 대신
     * `125 Data connection already open; transfer starting.` 으로 답한다 (v2.3.5 실기기).
     * 예전 구현은 `150` 만 정상으로 보고 `125` 를 `사진 요청 거부` 로 던졌다.
     */
    private fun tryOpenRetrieve(name: String): RetrieveAttempt {
        val data = openPassive()
        val reply = command("RETR $name")
        if (!isPreliminary(reply)) {
            runCatching { data.close() }
            return RetrieveAttempt(null, reply)
        }
        return RetrieveAttempt(data, reply)
    }

    /**
     * 데이터 전송 시작 응답인지 — RFC 959 의 1xx(`120`,`125`,`150` …).
     * `150` 만 보면 `125 Data connection already open` 을 거부로 오해한다.
     */
    private fun isPreliminary(reply: String): Boolean {
        val code = reply.take(3).toIntOrNull() ?: return false
        return code in 100..199
    }

    private class RetrieveAttempt(val data: Socket?, val reply: String)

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

    /**
     * 파일명·디렉터리명을 FTP 명령에 넣어도 되는 형태로 정리한다.
     * - 목록 줄 전체가 들어와도(예전 버그) `; ` 뒤 파일명만 남긴다.
     * - 개행 문자는 명령 주입을 막기 위해 거부한다.
     */
    private fun usableName(name: String): String {
        val clean = fileNameOnly(name)
        if (clean.any { it == '\r' || it == '\n' }) {
            throw FtpError("파일 이름에 쓸 수 없는 문자가 있습니다.")
        }
        return clean
    }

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
        if (!ignoreError && (reply.startsWith("4") || reply.startsWith("5"))) {
            Log.w(TAG, "명령 실패: $text -> $reply")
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
}
