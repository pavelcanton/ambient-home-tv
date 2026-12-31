package com.will.ambienthome.model

/**
 * Чистая логика Wake-on-LAN и виртуальных ярлыков Дока (Ambient Home 3.2.2).
 * Проверяет/нормализует MAC-адрес и собирает стандартный Magic Packet (6x0xFF + 16xMAC = 102 байта).
 */
object CustomShortcuts {

    const val WOL_PACKAGE = "com.will.ambienthome.shortcut.wol"
    const val WOL_CLASS = "com.will.ambienthome.shortcut.WolAction"
    const val WOL_PORT = 9
    const val DEFAULT_BROADCAST = "255.255.255.255"
    private const val MAGIC_PACKET_LEN = 102

    fun isWolShortcut(packageName: String): Boolean = packageName == WOL_PACKAGE

    fun isValidMac(raw: String): Boolean = normalizeMac(raw) != null

    fun normalizeMac(raw: String): String? {
        if (WebRemoteProtocol.hasForbiddenTextChar(raw)) return null
        val trimmed = raw.trim { it == ' ' }
        if (trimmed.isEmpty()) return null
        val hex = extractHexMac(trimmed) ?: return null
        if (hex == "000000000000" || hex == "FFFFFFFFFFFF") return null
        val firstOctet = (hexDigit(hex[0]) shl 4) or hexDigit(hex[1])
        if ((firstOctet and 0x01) != 0) return null
        return buildString(17) {
            for (i in 0 until 12 step 2) {
                if (i > 0) append(':')
                append(hex[i])
                append(hex[i + 1])
            }
        }
    }

    fun buildMagicPacket(mac: String): ByteArray? {
        val normalized = normalizeMac(mac) ?: return null
        val macBytes = ByteArray(6)
        for (i in 0 until 6) {
            val pos = i * 3
            val hi = hexDigit(normalized[pos])
            val lo = hexDigit(normalized[pos + 1])
            if (hi < 0 || lo < 0) return null
            macBytes[i] = ((hi shl 4) or lo).toByte()
        }
        val packet = ByteArray(MAGIC_PACKET_LEN)
        for (i in 0 until 6) packet[i] = 0xFF.toByte()
        for (rep in 0 until 16) {
            System.arraycopy(macBytes, 0, packet, 6 + rep * 6, 6)
        }
        return packet
    }

    fun normalizeBroadcastIp(raw: String): String = normalizeLanBroadcastIp(raw)

    fun deriveSubnetBroadcast(localIp: String): String? {
        val octets = parseCanonicalIpv4Octets(localIp) ?: return null
        val a = octets[0]; val b = octets[1]; val c = octets[2]; val d = octets[3]
        if (a == 127 || d !in 1..254 || isBaseLanNetworkZero(a, b, c, d)) return null
        val bytes = byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte())
        if (!WebRemoteProtocol.isAllowedLanBytes(bytes)) return null
        return "$a.$b.$c.255"
    }

    fun normalizeLanBroadcastIpOrNull(raw: String): String? {
        if (WebRemoteProtocol.hasForbiddenTextChar(raw)) return null
        val trimmed = raw.trim { it == ' ' }
        if (trimmed.isEmpty()) return DEFAULT_BROADCAST
        val octets = parseCanonicalIpv4Octets(trimmed) ?: return null
        val a = octets[0]; val b = octets[1]; val c = octets[2]; val d = octets[3]
        if (a == 127) return null
        val isLimited = a == 255 && b == 255 && c == 255 && d == 255
        if (!isLimited) {
            val bytes = byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte())
            if (!WebRemoteProtocol.isAllowedLanBytes(bytes) || d == 0 || isBaseLanNetworkZero(a, b, c, d)) return null
        }
        return "$a.$b.$c.$d"
    }

    fun normalizeLanBroadcastIp(raw: String): String =
        normalizeLanBroadcastIpOrNull(raw) ?: DEFAULT_BROADCAST

    private fun isBaseLanNetworkZero(a: Int, b: Int, c: Int, d: Int): Boolean =
        c == 0 && d == 0 && ((a == 10 && b == 0) || (a == 172 && b == 16) || (a == 192 && b == 168) || (a == 169 && b == 254))

    private fun parseCanonicalIpv4Octets(raw: String): IntArray? {
        if (WebRemoteProtocol.hasForbiddenTextChar(raw)) return null
        val trimmed = raw.trim { it == ' ' }
        if (trimmed.isEmpty()) return null
        val parts = trimmed.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for (i in 0 until 4) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3) return null
            if (p.length > 1 && p[0] == '0') return null
            for (ch in p) {
                if (ch !in '0'..'9') return null
            }
            val n = p.toInt()
            if (n !in 0..255) return null
            out[i] = n
        }
        return out
    }

    private fun extractHexMac(input: String): String? {
        val hasSep = input.indexOf(':') >= 0 || input.indexOf('-') >= 0
        if (hasSep) {
            val sep = if (input.indexOf(':') >= 0) ':' else '-'
            if (input.indexOf(if (sep == ':') '-' else ':') >= 0) return null
            val groups = input.split(sep)
            if (groups.size != 6) return null
            val sb = StringBuilder(12)
            for (g in groups) {
                if (g.length != 2 || hexDigit(g[0]) < 0 || hexDigit(g[1]) < 0) return null
                sb.append(g[0].uppercaseChar()).append(g[1].uppercaseChar())
            }
            return sb.toString()
        }
        if (input.length != 12) return null
        val sb = StringBuilder(12)
        for (ch in input) {
            if (hexDigit(ch) < 0) return null
            sb.append(ch.uppercaseChar())
        }
        return sb.toString()
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
}
