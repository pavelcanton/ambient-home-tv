package com.will.ambienthome.data

import android.util.Log
import com.will.ambienthome.model.CustomShortcuts
import com.will.ambienthome.model.WebRemoteProtocol
import com.will.ambienthome.model.WolTarget
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Отправка Wake-on-LAN Magic Packet (UDP:9, 6x0xFF + 16xMAC) по домашней LAN.
 * Выполняется строго в фоновом IO-потоке; отправляет только на разрешённые LAN-адреса без DNS.
 */
object WolSender {

    private const val TAG = "AmbientHome"

    class WolResult(
        val success: Boolean,
        val message: String
    )

    fun send(target: WolTarget, localIp: String = ""): WolResult =
        send(target, localIp, CustomShortcuts.WOL_PORT, allowLoopback = false)

    internal fun send(
        target: WolTarget,
        localIp: String = "",
        port: Int,
        allowLoopback: Boolean = false
    ): WolResult {
        if (port !in 1..65535) return WolResult(false, "Некорректный порт WOL")
        val normalizedMac = normalizeUnicastMac(target.mac)
            ?: return WolResult(false, "Не задан корректный MAC-адрес ПК")
        val packetBytes = CustomShortcuts.buildMagicPacket(normalizedMac)
            ?: return WolResult(false, "Не задан корректный MAC-адрес ПК")
        val destinations = resolveDestinations(target, localIp, allowLoopback = allowLoopback)
        if (destinations.isEmpty()) {
            return WolResult(false, "Некорректный адрес вещания WOL")
        }

        val resolvedDests = destinations.mapNotNull { ip ->
            parseAllowedIpv4Bytes(ip, allowLoopback)?.let { ip to InetAddress.getByAddress(it) }
        }
        if (resolvedDests.isEmpty()) {
            return WolResult(false, "Некорректный адрес вещания WOL")
        }

        var sentCount = 0
        val (bindAddrs, hasActiveVpn) = if (allowLoopback) emptyList<InetAddress>() to false else discoverEligibleLanBindAddresses()
        try {
            if (bindAddrs.isNotEmpty()) {
                for (bindAddr in bindAddrs) {
                    try {
                        DatagramSocket(java.net.InetSocketAddress(bindAddr, 0)).use { socket ->
                            socket.broadcast = true
                            for ((ip, addr) in resolvedDests) {
                                try {
                                    socket.send(DatagramPacket(packetBytes, packetBytes.size, addr, port))
                                    sentCount++
                                } catch (t: Throwable) { safeLogWarn("WoL send failed to $ip via ${bindAddr.hostAddress}", t) }
                            }
                        }
                    } catch (t: Throwable) { safeLogWarn("WoL bind failed on ${bindAddr.hostAddress}", t) }
                }
            }
            if (sentCount == 0 && (allowLoopback || !hasActiveVpn)) {
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    for ((ip, addr) in resolvedDests) {
                        try {
                            socket.send(DatagramPacket(packetBytes, packetBytes.size, addr, port))
                            sentCount++
                        } catch (t: Throwable) { safeLogWarn("WoL send failed to $ip", t) }
                    }
                }
            }
        } catch (t: Throwable) {
            safeLogWarn("WoL DatagramSocket failed", t)
            return WolResult(false, "Ошибка сети при отправке WOL")
        }
        return if (sentCount > 0) {
            WolResult(true, "WOL отправлен на $normalizedMac")
        } else {
            WolResult(false, "Не удалось отправить WOL-пакет")
        }
    }

    internal fun normalizeUnicastMac(raw: String): String? =
        CustomShortcuts.normalizeMac(raw)

    internal fun normalizeLanBroadcastIpOrNull(raw: String): String? =
        CustomShortcuts.normalizeLanBroadcastIpOrNull(raw)

    internal fun normalizeLanBroadcastIp(raw: String): String =
        CustomShortcuts.normalizeLanBroadcastIp(raw)

    internal fun parseAllowedIpv4Bytes(raw: String, allowLoopback: Boolean = false): ByteArray? {
        if (WebRemoteProtocol.hasForbiddenTextChar(raw)) return null
        val trimmed = raw.trim { it == ' ' }
        if (trimmed.isEmpty()) return null
        val parts = trimmed.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0 until 4) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3 || (p.length > 1 && p[0] == '0')) return null
            if (!p.all { it in '0'..'9' }) return null
            val n = p.toIntOrNull() ?: return null
            if (n !in 0..255) return null
            bytes[i] = n.toByte()
        }
        val a = bytes[0].toInt() and 0xFF
        val b = bytes[1].toInt() and 0xFF
        val c = bytes[2].toInt() and 0xFF
        val d = bytes[3].toInt() and 0xFF
        if (!allowLoopback && a == 127) return null
        val isLimitedBroadcast = a == 255 && b == 255 && c == 255 && d == 255
        if (!isLimitedBroadcast) {
            val isLoopbackOk = allowLoopback && a == 127 && d != 0
            if (!isLoopbackOk && (!WebRemoteProtocol.isAllowedLanBytes(bytes) || d == 0 || isBaseLanNetworkZero(a, b, c, d))) return null
        }
        return bytes
    }

    internal fun collectEligibleLanLocalAddresses(probes: List<() -> Pair<Boolean, List<ByteArray?>>>): List<InetAddress> {
        val seen = LinkedHashSet<String>()
        val out = ArrayList<InetAddress>()
        for (probe in probes) {
            val (eligible, addrs) = try { probe() } catch (_: Throwable) { continue }
            if (!eligible) continue
            for (raw in addrs) {
                if (raw == null || raw.size != 4 || !WebRemoteProtocol.isAllowedLanBytes(raw)) continue
                val a = raw[0].toInt() and 0xFF; val d = raw[3].toInt() and 0xFF
                if (a == 127 || d !in 1..254) continue
                val addr = try { InetAddress.getByAddress(raw) } catch (_: Throwable) { continue }
                if (seen.add(addr.hostAddress.orEmpty())) out.add(addr)
            }
        }
        return out
    }

    private fun discoverEligibleLanBindAddresses(): Pair<List<InetAddress>, Boolean> {
        val probes = ArrayList<() -> Pair<Boolean, List<ByteArray?>>>()
        var hasActiveVpn = false
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList<InetAddress>() to false
            while (ifaces.hasMoreElements()) {
                val ni = try { ifaces.nextElement() } catch (_: Throwable) { null } ?: continue
                val up = try { ni.isUp } catch (_: Throwable) { false }
                val name = ni.name.orEmpty()
                if (up && (SystemStatusHelper.isVpnInterfaceName(name) || (try { ni.isPointToPoint && !ni.isLoopback } catch (_: Throwable) { false }))) {
                    hasActiveVpn = true
                }
                probes.add {
                    val elig = isEligibleLanBroadcastInterface(name, up, ni.isLoopback, ni.isPointToPoint)
                    elig to if (elig) ni.interfaceAddresses.map { it.address?.address } else emptyList()
                }
            }
        } catch (t: Throwable) { safeLogWarn("WoL local bind scan failed", t) }
        return collectEligibleLanLocalAddresses(probes) to hasActiveVpn
    }

    private fun isBaseLanNetworkZero(a: Int, b: Int, c: Int, d: Int): Boolean =
        c == 0 && d == 0 && ((a == 10 && b == 0) || (a == 172 && b == 16) || (a == 192 && b == 168) || (a == 169 && b == 254))

    internal fun isEligibleLanBroadcastInterface(
        name: String,
        isUp: Boolean,
        isLoopback: Boolean,
        isPointToPoint: Boolean
    ): Boolean = isUp && !isLoopback && !isPointToPoint && !SystemStatusHelper.isVpnInterfaceName(name)

    internal fun resolveDestinations(
        target: WolTarget,
        localIp: String,
        interfaceBroadcasts: Collection<String>? = null,
        allowLoopback: Boolean = false
    ): List<String> {
        val rawBcast = target.broadcastIp
        if (WebRemoteProtocol.hasForbiddenTextChar(rawBcast)) return emptyList()
        val trimmedBcast = rawBcast.trim { it == ' ' }
        val isDefault = trimmedBcast.isEmpty() || trimmedBcast == WolTarget.DEFAULT_BROADCAST
        if (!isDefault) {
            return if (parseAllowedIpv4Bytes(trimmedBcast, allowLoopback) != null) listOf(trimmedBcast) else emptyList()
        }
        val destinations = LinkedHashSet<String>()
        destinations.add(WolTarget.DEFAULT_BROADCAST)
        val osBcasts = interfaceBroadcasts ?: discoverInterfaceBroadcasts()
        var addedOsBcast = false
        for (bcast in osBcasts) {
            val clean = bcast.trim { it == ' ' }
            if (clean == WolTarget.DEFAULT_BROADCAST) continue
            val bytes = parseAllowedIpv4Bytes(clean, allowLoopback = false) ?: continue
            if ((bytes[0].toInt() and 0xFF) != 127 && destinations.add(clean)) {
                addedOsBcast = true
            }
        }
        if (!addedOsBcast) {
            deriveLanSubnetBroadcast(localIp, allowLoopback)?.let { destinations.add(it) }
        }
        return destinations.toList()
    }

    private fun deriveLanSubnetBroadcast(localIp: String, allowLoopback: Boolean): String? {
        val raw = parseAllowedIpv4Bytes(localIp, allowLoopback) ?: return null
        val a = raw[0].toInt() and 0xFF
        val b = raw[1].toInt() and 0xFF
        val c = raw[2].toInt() and 0xFF
        val d = raw[3].toInt() and 0xFF
        if (a !in 1..223 || (!allowLoopback && a == 127) || d !in 1..254 || isBaseLanNetworkZero(a, b, c, d)) return null
        val derived = "$a.$b.$c.255"
        return derived.takeIf { parseAllowedIpv4Bytes(it, allowLoopback) != null }
    }

    internal fun collectInterfaceBroadcasts(probes: List<() -> List<ByteArray?>>): List<String> {
        val out = LinkedHashSet<String>()
        for (probe in probes) {
            val addrs = try { probe() } catch (_: Throwable) { continue }
            for (raw in addrs) {
                if (raw != null && raw.size == 4 && WebRemoteProtocol.isAllowedLanBytes(raw) && (raw[0].toInt() and 0xFF) != 127) {
                    out.add("${raw[0].toInt() and 0xFF}.${raw[1].toInt() and 0xFF}.${raw[2].toInt() and 0xFF}.${raw[3].toInt() and 0xFF}")
                }
            }
        }
        return out.toList()
    }

    private fun discoverInterfaceBroadcasts(): List<String> {
        val probes = ArrayList<() -> List<ByteArray?>>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (ifaces.hasMoreElements()) {
                val ni = try { ifaces.nextElement() } catch (_: Throwable) { null } ?: continue
                probes.add {
                    if (!isEligibleLanBroadcastInterface(ni.name.orEmpty(), ni.isUp, ni.isLoopback, ni.isPointToPoint)) emptyList()
                    else ni.interfaceAddresses.map { it.broadcast?.address }
                }
            }
        } catch (t: Throwable) {
            safeLogWarn("WoL interface broadcast scan failed", t)
        }
        return collectInterfaceBroadcasts(probes)
    }

    private fun safeLogWarn(msg: String, t: Throwable) {
        try {
            Log.w(TAG, msg, t)
        } catch (_: Throwable) {
        }
    }
}
