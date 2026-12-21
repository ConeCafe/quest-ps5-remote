package com.questps5.remote.protocol

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets

enum class ConsoleState { READY, STANDBY, UNKNOWN }

data class DiscoveredConsole(
    val hostAddress: String,
    val hostId: String,
    val hostName: String,
    val hostType: String,
    val systemVersion: String,
    val protocolVersion: String,
    val state: ConsoleState,
    val runningAppTitleId: String? = null,
    val runningAppName: String? = null
)

/**
 * PS5 LAN Discovery and Rest-Mode Wakeup over UDP 9302.
 */
object Ps5Discovery {
    const val PS5_DISCOVERY_PORT = 9302
    const val PS5_PROTOCOL_VERSION = "00030010"

    fun buildSearchPacket(): ByteArray =
        "SRCH * HTTP/1.1\ndevice-discovery-protocol-version:$PS5_PROTOCOL_VERSION\n\u0000"
            .toByteArray(StandardCharsets.UTF_8)

    fun buildWakeupPacket(registKeyRaw: ByteArray): ByteArray {
        val credential = parseUserCredential(registKeyRaw)
        return (
            "WAKEUP * HTTP/1.1\n" +
            "client-type:vr\n" +
            "auth-type:R\n" +
            "model:w\n" +
            "app-type:r\n" +
            "user-credential:$credential\n" +
            "device-discovery-protocol-version:$PS5_PROTOCOL_VERSION\n\u0000"
        ).toByteArray(StandardCharsets.UTF_8)
    }

    /**
     * Converts registered RP-RegistKey (8-byte hex string or raw bytes) to unsigned 64-bit credential.
     */
    fun parseUserCredential(registKeyRaw: ByteArray): ULong {
        val trimmed = registKeyRaw.takeWhile { it != 0.toByte() }.toByteArray()
        val str = String(trimmed, StandardCharsets.US_ASCII).trim()
        return str.toULongOrNull(16) ?: 0UL
    }

    fun parseSearchResponse(hostAddress: String, raw: String): DiscoveredConsole? {
        val lines = raw.replace("\r\n", "\n").split("\n").filter { it.isNotBlank() }
        if (lines.isEmpty()) return null
        val statusParts = lines[0].trim().split(" ")
        if (statusParts.size < 2 || !statusParts[0].startsWith("HTTP/")) return null
        val code = statusParts[1].toIntOrNull() ?: return null
        val state = when (code) {
            200 -> ConsoleState.READY
            620 -> ConsoleState.STANDBY
            else -> ConsoleState.UNKNOWN
        }

        val headers = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val idx = lines[i].indexOf(':')
            if (idx > 0) {
                val k = lines[i].substring(0, idx).trim().lowercase()
                val v = lines[i].substring(idx + 1).trim()
                headers[k] = v
            }
        }

        val hostType = headers["host-type"] ?: return null
        return DiscoveredConsole(
            hostAddress = hostAddress,
            hostId = headers["host-id"] ?: "",
            hostName = headers["host-name"] ?: hostType,
            hostType = hostType,
            systemVersion = headers["system-version"] ?: "",
            protocolVersion = headers["device-discovery-protocol-version"] ?: "",
            state = state,
            runningAppTitleId = headers["running-app-titleid"],
            runningAppName = headers["running-app-name"]
        )
    }

    /**
     * Broadcasts PS5 discovery packets across all active IPv4 interfaces plus 255.255.255.255.
     */
    fun discover(timeoutMs: Int = 2500, directHosts: List<String> = emptyList()): List<DiscoveredConsole> {
        val results = LinkedHashMap<String, DiscoveredConsole>()
        DatagramSocket().use { sock ->
            sock.broadcast = true
            sock.soTimeout = 400
            val payload = buildSearchPacket()

            val targets = LinkedHashSet<InetAddress>()
            targets.add(InetAddress.getByName("255.255.255.255"))
            runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces()
                while (ifaces.hasMoreElements()) {
                    val iface = ifaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    for (ia in iface.interfaceAddresses) {
                        ia.broadcast?.let { targets.add(it) }
                    }
                }
            }
            for (h in directHosts) {
                if (h.isNotBlank()) runCatching { targets.add(InetAddress.getByName(h.trim())) }
            }

            for (target in targets) {
                runCatching {
                    sock.send(DatagramPacket(payload, payload.size, target, PS5_DISCOVERY_PORT))
                }
            }

            val deadline = System.currentTimeMillis() + timeoutMs
            val buf = ByteArray(4096)
            while (System.currentTimeMillis() < deadline) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(pkt)
                    val addr = pkt.address.hostAddress ?: continue
                    val text = String(pkt.data, 0, pkt.length, StandardCharsets.UTF_8)
                    val console = parseSearchResponse(addr, text)
                    if (console != null && console.hostType.equals("PS5", ignoreCase = true)) {
                        results[console.hostId.ifEmpty { addr }] = console
                    }
                } catch (_: SocketTimeoutException) {
                    // Continue until overall deadline
                }
            }
        }
        return results.values.toList()
    }

    /**
     * Sends a WAKEUP UDP datagram to wake a PS5 from Rest Mode.
     */
    fun sendWakeup(hostAddress: String, registKeyRaw: ByteArray) {
        val payload = buildWakeupPacket(registKeyRaw)
        DatagramSocket().use { sock ->
            sock.broadcast = true
            val addr = InetAddress.getByName(hostAddress)
            sock.send(DatagramPacket(payload, payload.size, InetSocketAddress(addr, PS5_DISCOVERY_PORT)))
        }
    }
}
