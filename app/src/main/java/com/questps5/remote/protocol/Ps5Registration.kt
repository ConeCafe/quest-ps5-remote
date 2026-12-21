package com.questps5.remote.protocol

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64

data class RegisteredConsole(
    val hostAddress: String,
    val nickname: String,
    val macAddress: ByteArray,
    val registKey: ByteArray, // 16-byte buffer (ASCII hex string padded with 0x00)
    val rpKey: ByteArray,     // 16-byte morning key
    val rpKeyType: Int
) {
    val macHex: String get() = macAddress.joinToString(":") { "%02X".format(it) }
    val registKeyHex: String get() = registKey.takeWhile { it != 0.toByte() }.joinToString("") { "%02x".format(it) }
    val rpKeyHex: String get() = rpKey.joinToString("") { "%02x".format(it) }
}

/**
 * PS5 Remote Play local pairing/registration over UDP+TCP 9295 (/sie/ps5/rp/sess/rgst).
 */
object Ps5Registration {
    const val REGIST_PORT = 9295
    private const val INNER_HEADER_OFFSET = 0x1e0
    private const val CLIENT_TYPE_PS5 = "dabfa2ec873de5839bee8d3f4c0239c4282c07c25c6077a2931afcf0adc0d34f"

    /**
     * Parses PSN Account ID from:
     * - Base64 encoding of 8 raw bytes (e.g. "AbCdEfGhIjK=")
     * - 16-char hex string of 8 bytes
     * - Unsigned 64-bit decimal integer (converted to 8-byte little-endian per Sony PSN format)
     */
    fun parseAccountId(input: String): ByteArray {
        val s = input.trim()
        require(s.isNotEmpty()) { "Account ID cannot be empty" }

        val noPrefix = if (s.startsWith("0x", ignoreCase = true)) s.substring(2) else null
        val isHex16 = noPrefix != null ||
            (s.length == 16 && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } &&
                (s.any { it in 'a'..'f' || it in 'A'..'F' } || s.startsWith("0")))

        // 1. 16-char hex (explicit 0x prefix, hex letters a-f, or leading-zero 16-char hex)
        if (isHex16) {
            val hex = noPrefix ?: s
            require(hex.length == 16) { "Hex Account ID must be 16 hex chars (8 bytes)" }
            return ByteArray(8) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }

        // 2. Unsigned 64-bit decimal integer (converted to 8-byte little-endian per Sony PSN format)
        if (s.all { it.isDigit() }) {
            val v = s.toULongOrNull() ?: throw IllegalArgumentException("Invalid numeric Account ID")
            return ByteArray(8) { i -> ((v shr (i * 8)) and 0xffUL).toByte() }
        }

        // 3. Base64 of 8 raw bytes
        val decoded = Base64.getDecoder().decode(s)
        require(decoded.size == 8) { "Decoded PSN Account ID must be exactly 8 bytes (got ${decoded.size})" }
        return decoded
    }

    /**
     * Builds the encrypted registration POST body and returns (body, RpCrypt used to decrypt response).
     */
    fun buildRegistrationPayload(
        accountId8: ByteArray,
        pin: Int,
        ambassador: ByteArray = ByteArray(RpCrypt.KEY_SIZE).also { SecureRandom().nextBytes(it) }
    ): Pair<ByteArray, RpCrypt> {
        require(accountId8.size == 8) { "accountId must be 8 bytes" }
        val prefix = ByteArray(INNER_HEADER_OFFSET) { 'A'.code.toByte() }
        val key0Offset = prefix[0x18D].toInt() and 0x1F
        val key1Offset = (prefix[0].toInt() and 0xff) ushr 3

        val crypt = RpCrypt.forPs5Registration(ambassador, key0Offset, pin)
        val aeropause = RpCrypt.computePs5Aeropause(key1Offset, crypt.ambassador)

        System.arraycopy(aeropause, 8, prefix, 0xc7, 8)
        System.arraycopy(aeropause, 0, prefix, 0x191, 8)

        val accountB64 = Base64.getEncoder().encodeToString(accountId8)
        val innerPlain = (
            "Client-Type: $CLIENT_TYPE_PS5\r\n" +
            "Np-AccountId: $accountB64\r\n"
        ).toByteArray(StandardCharsets.US_ASCII)

        val innerEnc = crypt.encrypt(0L, innerPlain)
        val body = ByteArray(prefix.size + innerEnc.size)
        System.arraycopy(prefix, 0, body, 0, prefix.size)
        System.arraycopy(innerEnc, 0, body, prefix.size, innerEnc.size)
        return body to crypt
    }

    /**
     * Executes full PS5 local pairing against [hostAddress] while the PS5 Link Device PIN screen is open.
     */
    fun register(
        hostAddress: String,
        accountIdInput: String,
        pinString: String,
        timeoutMs: Int = 5000
    ): RegisteredConsole {
        val accountId = parseAccountId(accountIdInput)
        val pin = pinString.replace(" ", "").replace("-", "").toIntOrNull()
            ?: throw IllegalArgumentException("PIN must be an 8-digit number")

        val resolvedAddr = sendRegistSearch(hostAddress, timeoutMs)
        Thread.sleep(100)

        val (payload, crypt) = buildRegistrationPayload(accountId, pin)
        val requestHeader = (
            "POST /sie/ps5/rp/sess/rgst HTTP/1.1\r\n HTTP/1.1\r\n" +
            "HOST: 10.0.2.15\r\n" +
            "User-Agent: remoteplay Windows\r\n" +
            "Connection: close\r\n" +
            "Content-Length: ${payload.size}\r\n" +
            "RP-Version: 1.0\r\n\r\n"
        ).toByteArray(StandardCharsets.US_ASCII)

        Socket().use { sock ->
            sock.soTimeout = timeoutMs
            sock.connect(InetSocketAddress(resolvedAddr, REGIST_PORT), timeoutMs)
            val out = sock.getOutputStream()
            out.write(requestHeader)
            out.write(payload)
            out.flush()

            val (statusCode, headers, body) = HttpWire.readHttpResponse(sock.getInputStream())
            if (statusCode != 200) {
                val reason = headers["rp-application-reason"] ?: "unknown"
                val hint = when (reason.lowercase()) {
                    "80108b09" -> "Invalid PIN or Link Device screen closed"
                    "80108b02" -> "Invalid PSN Account ID"
                    "80108bff" -> "RP-Version mismatch or unauthorized"
                    else -> "PS5 rejected registration"
                }
                throw IllegalStateException("Registration HTTP $statusCode (reason=$reason: $hint)")
            }

            val decrypted = crypt.decrypt(0L, body)
            val decryptedText = String(decrypted, StandardCharsets.UTF_8)
            return parseRegistrationResponse(resolvedAddr.hostAddress ?: hostAddress, decryptedText)
        }
    }

    internal fun parseRegistrationResponse(hostAddress: String, decryptedText: String): RegisteredConsole {
        val map = LinkedHashMap<String, String>()
        for (line in decryptedText.replace("\r\n", "\n").split("\n")) {
            val idx = line.indexOf(':')
            if (idx > 0) {
                map[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
            }
        }

        val registKeyHex = map["PS5-RegistKey"]
            ?: throw IllegalStateException("Missing PS5-RegistKey in registration response")
        val rpKeyHex = map["RP-Key"]
            ?: throw IllegalStateException("Missing RP-Key in registration response")
        val macHex = map["PS5-Mac"]
            ?: throw IllegalStateException("Missing PS5-Mac in registration response")

        val registKeyRaw = ByteArray(16)
        val parsedRegist = hexToBytes(registKeyHex)
        System.arraycopy(parsedRegist, 0, registKeyRaw, 0, minOf(parsedRegist.size, 16))

        val rpKey = hexToBytes(rpKeyHex)
        require(rpKey.size == 16) { "RP-Key must be 16 bytes" }

        val mac = hexToBytes(macHex)
        require(mac.size == 6) { "PS5-Mac must be 6 bytes" }

        return RegisteredConsole(
            hostAddress = hostAddress,
            nickname = map["PS5-Nickname"] ?: "PS5",
            macAddress = mac,
            registKey = registKeyRaw,
            rpKey = rpKey,
            rpKeyType = map["RP-KeyType"]?.toIntOrNull() ?: 0
        )
    }

    private fun sendRegistSearch(hostAddress: String, timeoutMs: Int): InetAddress {
        val target = InetAddress.getByName(hostAddress)
        DatagramSocket().use { udp ->
            udp.soTimeout = timeoutMs
            val msg = "SRC3\u0000".toByteArray(StandardCharsets.US_ASCII)
            udp.send(DatagramPacket(msg, msg.size, target, REGIST_PORT))

            val buf = ByteArray(256)
            val pkt = DatagramPacket(buf, buf.size)
            udp.receive(pkt)
            val resp = String(pkt.data, 0, pkt.length, StandardCharsets.US_ASCII)
            if (!resp.startsWith("RES3")) {
                throw IllegalStateException(
                    "Unexpected registration search response '$resp'. Keep PS5 Settings > System > Remote Play > Link Device screen open."
                )
            }
            return pkt.address
        }
    }

    internal fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Odd hex length: ${clean.length}" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}

/**
 * Minimal HTTP/1.1 response parser for Sony Remote Play TCP 9295 endpoints.
 */
internal object HttpWire {
    data class HttpResponse(
        val statusCode: Int,
        val headers: Map<String, String>,
        val body: ByteArray
    )

    fun readHttpHeaderAndPrefix(input: java.io.InputStream): Triple<Int, Map<String, String>, ByteArray> {
        val raw = ByteArrayOutputStream()
        val buf = ByteArray(1)
        var state = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            val b = buf[0]
            raw.write(b.toInt())
            state = when {
                state == 0 && b == '\r'.code.toByte() -> 1
                state == 1 && b == '\n'.code.toByte() -> 2
                state == 2 && b == '\r'.code.toByte() -> 3
                state == 3 && b == '\n'.code.toByte() -> 4
                b == '\r'.code.toByte() -> 1
                else -> 0
            }
            if (state == 4) break
            if (raw.size() > 8192) throw IllegalStateException("HTTP header too large")
        }
        val headerStr = String(raw.toByteArray(), StandardCharsets.US_ASCII)
        val lines = headerStr.split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) throw IllegalStateException("Empty HTTP response")
        val parts = lines[0].split(" ")
        val statusCode = parts.getOrNull(1)?.toIntOrNull()
            ?: throw IllegalStateException("Malformed HTTP status line: ${lines[0]}")

        val headers = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val idx = lines[i].indexOf(':')
            if (idx > 0) {
                headers[lines[i].substring(0, idx).trim().lowercase()] = lines[i].substring(idx + 1).trim()
            }
        }
        return Triple(statusCode, headers, ByteArray(0))
    }

    fun readHttpResponse(input: java.io.InputStream): HttpResponse {
        val (statusCode, headers, _) = readHttpHeaderAndPrefix(input)
        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        val body = ByteArray(contentLength)
        var read = 0
        while (read < contentLength) {
            val n = input.read(body, read, contentLength - read)
            if (n < 0) break
            read += n
        }
        return HttpResponse(statusCode, headers, if (read == contentLength) body else body.copyOf(read))
    }
}
