package com.will.ambienthome.data

import android.util.Log
import com.will.ambienthome.model.CustomShortcuts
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

    data class WolResult(
        val success: Boolean,
        val message: String
    )

    fun send(target: WolTarget, localIp: String = ""): WolResult =
        send(target, localIp, CustomShortcuts.WOL_PORT)

    internal fun send(target: WolTarget, localIp: String = "", port: Int): WolResult {
        if (port !in 1..65535) return WolResult(false, "Некорректный порт WOL")
        val packetBytes = CustomShortcuts.buildMagicPacket(target.mac)
            ?: return WolResult(false, "Не задан корректный MAC-адрес ПК")
        val normalizedMac = CustomShortcuts.normalizeMac(target.mac) ?: target.mac
        val destinations = resolveDestinations(target, localIp)
        if (destinations.isEmpty()) {
            return WolResult(false, "Некорректный адрес вещания WOL")
        }

        var sentCount = 0
        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                for (ip in destinations) {
                    val rawBytes = parseAllowedIpv4Bytes(ip) ?: continue
                    try {
                        val addr = InetAddress.getByAddress(rawBytes)
                        val dp = DatagramPacket(packetBytes, packetBytes.size, addr, port)
                        socket.send(dp)
                        sentCount++
                    } catch (t: Throwable) {
                        safeLogWarn("WoL send failed to $ip", t)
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

    internal fun parseAllowedIpv4Bytes(raw: String): ByteArray? {
        if (raw.any { it.code < 0x20 || it.code == 0x7F }) return null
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
        val isLimitedBroadcast =
            (bytes[0].toInt() and 0xFF) == 255 &&
                (bytes[1].toInt() and 0xFF) == 255 &&
                (bytes[2].toInt() and 0xFF) == 255 &&
                (bytes[3].toInt() and 0xFF) == 255
        if (!isLimitedBroadcast && !LanWebRemoteServer.isAllowedLanBytes(bytes)) return null
        return bytes
    }

    internal fun resolveDestinations(
        target: WolTarget,
        localIp: String,
        interfaceBroadcasts: Collection<String> = discoverInterfaceBroadcasts()
    ): List<String> {
        val rawBcast = target.broadcastIp
        if (rawBcast.any { it.code < 0x20 || it.code == 0x7F }) return emptyList()
        val trimmedBcast = rawBcast.trim { it == ' ' }
        val isDefault = trimmedBcast.isEmpty() || trimmedBcast == WolTarget.DEFAULT_BROADCAST
        val destinations = LinkedHashSet<String>()
        if (isDefault) {
            destinations.add(WolTarget.DEFAULT_BROADCAST)
            CustomShortcuts.deriveSubnetBroadcast(localIp)
                ?.takeIf { parseAllowedIpv4Bytes(it) != null }
                ?.let { destinations.add(it) }
            for (bcast in interfaceBroadcasts) {
                val clean = bcast.trim { it == ' ' }
                val bytes = parseAllowedIpv4Bytes(clean) ?: continue
                if ((bytes[0].toInt() and 0xFF) != 127) {
                    destinations.add(clean)
                }
            }
        } else {
            if (parseAllowedIpv4Bytes(trimmedBcast) == null) return emptyList()
            destinations.add(trimmedBcast)
            CustomShortcuts.deriveSubnetBroadcast(localIp)
                ?.takeIf { parseAllowedIpv4Bytes(it) != null }
                ?.let { destinations.add(it) }
        }
        return destinations.toList()
    }

    private fun discoverInterfaceBroadcasts(): List<String> {
        val out = LinkedHashSet<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement() ?: continue
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    val b = ia.broadcast ?: continue
                    val raw = b.address
                    if (raw.size == 4 && LanWebRemoteServer.isAllowedLanBytes(raw) && (raw[0].toInt() and 0xFF) != 127) {
                        out.add(
                            "${raw[0].toInt() and 0xFF}.${raw[1].toInt() and 0xFF}." +
                                "${raw[2].toInt() and 0xFF}.${raw[3].toInt() and 0xFF}"
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            safeLogWarn("WoL interface broadcast scan failed", t)
        }
        return out.toList()
    }

    private fun safeLogWarn(msg: String, t: Throwable) {
        try {
            Log.w(TAG, msg, t)
        } catch (_: Throwable) {
        }
    }
}
