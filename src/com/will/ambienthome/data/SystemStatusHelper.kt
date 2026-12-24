package com.will.ambienthome.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import com.will.ambienthome.model.DiagnosticsSnapshot
import com.will.ambienthome.model.MonotonicWindow
import com.will.ambienthome.model.RemoteApiHelpers
import com.will.ambienthome.model.SystemStatus
import com.will.ambienthome.model.WifiActionResult
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.Locale

internal fun safeElapsedMs(): Long = try { SystemClock.elapsedRealtime() } catch (_: Throwable) { System.nanoTime() / 1_000_000L }

/**
 * Быстрое чтение статуса сети и системной телеметрии без запуска внешних shell-процессов на HOME.
 */
object SystemStatusHelper {

    private const val TAG = "AmbientHome"
    private const val TORRSERVE_PKG = "ru.yourok.torrserve"
    internal const val TORRSERVE_CACHE_TTL_MS = 10_000L
    private val GPU_DEVFREQ_KEYWORDS = arrayOf("gpu", "mali", "kgsl", "pvrsrv", "panfrost", "adreno")
    private val THERMAL_PREFER_KEYWORDS = arrayOf("soc", "cpu", "tsens", "aml_thermal", "mtktscpu", "rockchip", "gpu")
    private val THERMAL_SKIP_KEYWORDS = arrayOf("battery", "charger", "pmic", "usb", "wifi", "skin")
    private val VPN_IFACE_PREFIXES = arrayOf("tun", "tap", "ppp", "wg", "utun", "ipsec", "tailscale", "nordlynx", "proton")

    data class ExactDisplayMode(val width: Int, val height: Int, val refreshRate: Float, val refreshRateStr: String, val fps: Int)
    internal data class NetworkCandidate(val isActive: Boolean, val hasWifi: Boolean, val hasEthernet: Boolean, val isVpn: Boolean, val hasNotVpn: Boolean, val ipv4Addresses: List<String> = emptyList(), val interfaceName: String = "")
    internal data class LocalIfaceSnapshot(val name: String, val isUp: Boolean, val isLoopback: Boolean, val isPointToPoint: Boolean, val ipv4Addresses: List<String>)

    private val torrCacheLock = Any()
    private val torrProbeLock = Any()
    private var torrCacheValue: Boolean? = null
    private var torrCacheElapsedMs: Long = Long.MIN_VALUE
    private var torrCacheValid: Boolean = false
    private var torrCacheEpoch: Long = 0L
    @Volatile internal var elapsedClockMs: () -> Long = { safeElapsedMs() }

    private data class WifiMeta(val ssid: String = "", val rssi: Int = -127, val linkSpeedMbps: Int = 0)

    @Suppress("DEPRECATION")
    fun readSystemStatus(ctx: Context): SystemStatus {
        val candidates = ArrayList<NetworkCandidate>()
        val capsByIdx = ArrayList<NetworkCapabilities?>()
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                val activeNet = cm.activeNetwork
                val nets = LinkedHashSet<Network>().apply { if (activeNet != null) add(activeNet) }
                val activeCaps = activeNet?.let { cm.getNetworkCapabilities(it) }
                val needAll = activeCaps == null || activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                    !activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                    (!activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
                if (needAll) try { cm.allNetworks?.forEach { if (it != null) nets.add(it) } } catch (_: Throwable) {}
                for (net in nets) {
                    val caps = try { cm.getNetworkCapabilities(net) } catch (_: Throwable) { null } ?: continue
                    val (iface, ips) = readIpv4ListFromLinkProperties(cm, net)
                    candidates.add(NetworkCandidate(net == activeNet, caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI), caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET), caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN), caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN), ips, iface))
                    capsByIdx.add(caps)
                }
            }
        } catch (t: Throwable) { safeLogWarn(TAG, "readSystemStatus network capabilities failed", t) }
        val chosenIdx = selectPhysicalLanNetworkIndex(candidates)
        val chosen = candidates.getOrNull(chosenIdx)
        val fallbackIdx = if (chosen == null) selectVpnFallbackNetworkIndex(candidates) else -1
        val vpnFallback = candidates.getOrNull(fallbackIdx)
        val wifiConn = chosen?.hasWifi ?: vpnFallback?.hasWifi ?: false
        val ethConn = chosen?.hasEthernet ?: vpnFallback?.hasEthernet ?: false
        val meta = if (wifiConn) readWifiMeta(ctx, capsByIdx.getOrNull(if (chosenIdx >= 0) chosenIdx else fallbackIdx)) else WifiMeta()
        val ip = resolveSelectedIp(chosen, vpnFallback, ethConn) { readLocalIpv4(it) }
        return SystemStatus(wifiConnected = wifiConn, ethernetConnected = ethConn, ssid = meta.ssid, ip = ip, rssi = meta.rssi, linkSpeedMbps = meta.linkSpeedMbps)
    }

    internal fun resolveSystemStatusFromSnapshots(
        candidates: List<NetworkCandidate>,
        localIfaces: List<LocalIfaceSnapshot>,
        wifiSsid: String = "",
        wifiRssi: Int = -127,
        wifiLinkSpeed: Int = 0
    ): SystemStatus {
        val chosen = candidates.getOrNull(selectPhysicalLanNetworkIndex(candidates))
        val vpnFallback = if (chosen == null) candidates.getOrNull(selectVpnFallbackNetworkIndex(candidates)) else null
        val wifiConn = chosen?.hasWifi ?: vpnFallback?.hasWifi ?: false
        val ethConn = chosen?.hasEthernet ?: vpnFallback?.hasEthernet ?: false
        val ip = resolveSelectedIp(chosen, vpnFallback, ethConn) { selectLocalIpv4FromInterfaces(localIfaces, it) }
        return SystemStatus(wifiConnected = wifiConn, ethernetConnected = ethConn, ssid = if (wifiConn) wifiSsid else "", ip = ip, rssi = if (wifiConn) wifiRssi else -127, linkSpeedMbps = if (wifiConn) wifiLinkSpeed else 0)
    }

    internal fun selectVpnFallbackNetworkIndex(candidates: List<NetworkCandidate>): Int =
        candidates.indexOfFirst { it.isActive && (it.hasWifi || it.hasEthernet) }

    private inline fun resolveSelectedIp(chosen: NetworkCandidate?, vpnFallback: NetworkCandidate?, ethConn: Boolean, ifaceFallback: (String) -> String): String {
        val pref = if (ethConn) "eth0" else "wlan0"
        return when {
            chosen != null -> (if (isVpnInterfaceName(chosen.interfaceName)) "" else pickBestLanIpv4(chosen.ipv4Addresses)).ifEmpty { ifaceFallback(pref) }
            vpnFallback != null -> ifaceFallback(pref)
            else -> ""
        }
    }

    private fun selectPhysicalLanNetworkIndex(candidates: List<NetworkCandidate>): Int {
        var bestIdx = -1; var bestScore = -1
        for (i in candidates.indices) {
            val c = candidates[i]
            if (c.isVpn || !c.hasNotVpn || (!c.hasWifi && !c.hasEthernet) || isVpnInterfaceName(c.interfaceName)) continue
            val ipTier = ipv4Tier(pickBestLanIpv4(c.ipv4Addresses))
            val score = (if (c.isActive) 100 else 0) + ipTier * 10 + (if (c.hasEthernet) 2 else 1)
            if (score > bestScore) { bestScore = score; bestIdx = i }
        }
        return bestIdx
    }

    fun readDiagnostics(
        ctx: Context,
        preloadedStatus: SystemStatus? = null,
        probeTorrServe: Boolean = false
    ): DiagnosticsSnapshot {
        val tempC = readSocTempCFrom(File("/sys/class/thermal"))
        val (memTotalKb, memAvailKb) = readMemInfoKb()
        val uptimeSec = parseUptimeSec(readFirstLineQuiet(File("/proc/uptime")))
        val cpuGov = cleanCpuGovernor(
            readFirstLineQuiet(File("/sys/devices/system/cpu/cpufreq/policy0/scaling_governor"))
                ?: readFirstLineQuiet(File("/sys/devices/system/cpu/cpu0/cpufreq/scaling_governor"))
        )
        val cpuFreqKhz = readFirstLineQuiet(File("/sys/devices/system/cpu/cpufreq/policy0/scaling_cur_freq"))
            ?: readFirstLineQuiet(File("/sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq"))
        val cpuFreqMhz = ((cpuFreqKhz?.toLongOrNull() ?: 0L) / 1000L)
            .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val gpuFreqMhz = readGpuFreqMhzFrom(File("/sys/class/devfreq"))
        val (storageAvailMb, storageTotalMb) = readStorageMb()
        val torrInstalled = isTorrServeInstalled(ctx)
        if (!torrInstalled) clearTorrServeCacheForTest()
        val torrUp = if (probeTorrServe && torrInstalled) probeTorrServeUpCached(ctx) else null

        return DiagnosticsSnapshot(
            socTempC = tempC,
            memAvailMb = memAvailKb / 1024L,
            memTotalMb = memTotalKb / 1024L,
            uptimeSec = uptimeSec,
            cpuGov = cpuGov,
            cpuFreqMhz = cpuFreqMhz,
            gpuFreqMhz = gpuFreqMhz,
            status = preloadedStatus ?: readSystemStatus(ctx),
            storageAvailMb = storageAvailMb,
            storageTotalMb = storageTotalMb,
            torrServeUp = torrUp,
            torrServeInstalled = torrInstalled
        )
    }

    /** Чтение свободного и общего объёма раздела /data в МБ через StatFs (с безопасным JVM-фолбэком). */
    fun readStorageMb(path: String = "/data"): Pair<Long, Long> = try {
        val stat = StatFs(path)
        storageBytesToMb(stat.availableBytes, stat.totalBytes)
    } catch (_: Throwable) {
        try {
            val f = File(path)
            if (f.exists()) storageBytesToMb(f.usableSpace, f.totalSpace) else (0L to 0L)
        } catch (_: Throwable) {
            0L to 0L
        }
    }

    internal fun storageBytesToMb(availBytes: Long, totalBytes: Long): Pair<Long, Long> {
        if (totalBytes <= 0L) return 0L to 0L
        val totalMb = totalBytes / (1024L * 1024L)
        val availMb = (availBytes.coerceAtLeast(0L) / (1024L * 1024L)).coerceIn(0L, totalMb)
        return availMb to totalMb
    }

    fun isTorrServeInstalled(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo(TORRSERVE_PKG, 0) != null
    } catch (_: Throwable) {
        false
    }

    fun probeTorrServeUpCached(
        ctx: Context? = null,
        force: Boolean = false,
        probeFn: () -> Boolean? = { probeTorrServeUp() }
    ): Boolean? {
        if (ctx != null && !isTorrServeInstalled(ctx)) {
            clearTorrServeCacheForTest()
            return null
        }
        if (Thread.currentThread().isInterrupted) return false
        val now = elapsedClockMs()
        if (!force) {
            synchronized(torrCacheLock) {
                if (torrCacheValid && MonotonicWindow.isWithinHalfOpen(torrCacheElapsedMs, now, TORRSERVE_CACHE_TTL_MS)) return torrCacheValue
            }
        }
        synchronized(torrProbeLock) {
            val startEpoch = synchronized(torrCacheLock) {
                val recheckNow = elapsedClockMs()
                if (!force && torrCacheValid && MonotonicWindow.isWithinHalfOpen(torrCacheElapsedMs, recheckNow, TORRSERVE_CACHE_TTL_MS)) return torrCacheValue
                torrCacheEpoch
            }
            if (Thread.currentThread().isInterrupted) return false
            val fresh = probeFn()
            if (fresh != null && !Thread.currentThread().isInterrupted) {
                synchronized(torrCacheLock) {
                    if (torrCacheEpoch == startEpoch) {
                        torrCacheValue = fresh; torrCacheElapsedMs = elapsedClockMs(); torrCacheValid = true
                    }
                }
            }
            return fresh
        }
    }

    internal fun clearTorrServeCacheForTest() {
        synchronized(torrCacheLock) { torrCacheEpoch++; torrCacheValid = false; torrCacheValue = null; torrCacheElapsedMs = Long.MIN_VALUE }
    }

    fun activeDisplayRefreshRate(ctx: Context): Float = try {
        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? android.hardware.display.DisplayManager
        val rate = dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.mode?.refreshRate ?: 0f
        if (rate.isFinite() && rate > 0f) rate else 0f
    } catch (_: Throwable) { 0f }

    fun activeDisplayRefreshRateStr(ctx: Context): String =
        RemoteApiHelpers.formatRefreshRate(activeDisplayRefreshRate(ctx))

    fun activeDisplayFps(ctx: Context): Int =
        activeDisplayRefreshRate(ctx).let { if (it > 0f) Math.round(it) else 0 }

    /**
     * Быстрая loopback-проверка локального TorrServe (GET /echo, 150ms timeout).
     * Использует raw loopback Socket (не блокируется usesCleartextTraffic=false). Никогда не бросает исключений.
     */
    internal fun formatProbeHostHeader(host: String, port: Int): String {
        val bare = if (host.contains(':')) "[$host]" else host
        return if (port == 80) bare else "$bare:$port"
    }

    fun probeTorrServeUp(
        host: String = "127.0.0.1",
        port: Int = 8090,
        timeoutMs: Int = 150
    ): Boolean? {
        if (host != "127.0.0.1" && host != "::1" && host != "localhost") return null
        if (port !in 1..65535) return null
        if (Thread.currentThread().isInterrupted) return false
        val tMs = timeoutMs.coerceIn(20, 2000)
        val deadlineNs = System.nanoTime() + tMs.toLong() * 1_000_000L
        val hostHdr = formatProbeHostHeader(host, port)
        return try {
            val addr = when (host) {
                "127.0.0.1" -> InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
                "::1" -> InetAddress.getByAddress(ByteArray(16).apply { this[15] = 1 })
                else -> InetAddress.getLoopbackAddress()
            }
            Socket().use { s ->
                s.connect(InetSocketAddress(addr, port), tMs)
                val afterConnectMs = remainingDeadlineMs(deadlineNs, tMs)
                if (afterConnectMs <= 0 || Thread.currentThread().isInterrupted) return false
                s.soTimeout = afterConnectMs
                val out = s.getOutputStream()
                out.write("GET /echo HTTP/1.1\r\nHost: $hostHdr\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                out.flush()
                val inp = s.getInputStream()
                val line = StringBuilder(64)
                var readCount = 0
                var sawLf = false
                while (readCount < 256) {
                    if (Thread.currentThread().isInterrupted) return false
                    val remMs = remainingDeadlineMs(deadlineNs, tMs)
                    if (remMs <= 0) return false
                    if (inp.available() == 0) s.soTimeout = remMs
                    val b = inp.read()
                    if (b < 0) return false
                    if (b == '\n'.code) { sawLf = true; break }
                    if (b != '\r'.code) line.append(b.toChar())
                    readCount++
                }
                if (!sawLf) return false
                val parts = line.toString().split(' ')
                val verOk = parts.size >= 2 && (parts[0] == "HTTP/1.1" || parts[0] == "HTTP/1.0")
                val codeStr = if (parts.size >= 2) parts[1] else ""
                val code = if (codeStr.length == 3 && codeStr.all { it in '0'..'9' }) codeStr.toIntOrNull() else null
                verOk && code != null && code in 200..499
            }
        } catch (_: Throwable) { false }
    }

    private fun remainingDeadlineMs(deadlineNs: Long, capMs: Int): Int {
        val remNs = deadlineNs - System.nanoTime()
        return if (remNs <= 0L) 0 else ((remNs + 999_999L) / 1_000_000L).coerceIn(1L, capMs.toLong()).toInt()
    }

    internal fun cleanWifiSsid(raw: String?): String =
        if (raw.isNullOrEmpty()) "" else LauncherStore.sanitizeTextField(SystemStatus.cleanSsid(LauncherStore.sanitizeTextField(raw, 128)), 64)

    internal fun cleanCpuGovernor(raw: String?): String =
        if (raw.isNullOrEmpty()) "" else LauncherStore.sanitizeTextField(raw, 32)

    internal fun parseUptimeSec(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val token = raw.trim().takeWhile { it != ' ' && it != '\t' && it != '\r' && it != '\n' }
        if (token.isEmpty() || token.startsWith('-')) return 0L
        val dot = token.indexOf('.')
        val whole = if (dot < 0) token else token.substring(0, dot)
        if (whole.isEmpty() || !whole.all { it in '0'..'9' }) return 0L
        if (dot >= 0) {
            val frac = token.substring(dot + 1)
            if (frac.isEmpty() || !frac.all { it in '0'..'9' }) return 0L
        }
        return whole.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
    }

    /**
     * Универсальное чтение частоты GPU из /sys/class/devfreq (Rockchip, Amlogic, Qualcomm, MediaTek).
     */
    internal fun readGpuFreqMhzFrom(devfreqDir: File): Int {
        parseDevfreqMhz(readFirstLineQuiet(File(devfreqDir, "ff700000.gpu/cur_freq"))).let { if (it > 0) return it }
        val entries = try { devfreqDir.listFiles()?.sortedBy { it.name.lowercase(Locale.ROOT) } } catch (_: Throwable) { null } ?: return 0
        for (dir in entries) {
            if (!dir.isDirectory) continue
            val lower = dir.name.lowercase(Locale.ROOT)
            if (GPU_DEVFREQ_KEYWORDS.any { lower.contains(it) }) {
                val mhz = parseDevfreqMhz(readFirstLineQuiet(File(dir, "cur_freq")))
                if (mhz > 0) return mhz
            }
        }
        return 0
    }

    /** Универсальное чтение температуры SoC из /sys/class/thermal/thermal_zone*. */
    internal fun readSocTempCFrom(thermalDir: File): Float? {
        val zones = try {
            thermalDir.listFiles { f -> f.isDirectory && f.name.startsWith("thermal_zone") }
                ?.sortedBy { it.name.removePrefix("thermal_zone").toIntOrNull() ?: Int.MAX_VALUE }
        } catch (_: Throwable) { null }.orEmpty()
        if (zones.isEmpty()) {
            val t = readFirstLineQuiet(File(thermalDir, "thermal_zone0/type"))?.lowercase(Locale.ROOT).orEmpty()
            if (t.isNotEmpty() && THERMAL_SKIP_KEYWORDS.any { t.contains(it) }) return null
            return parseThermalTempC(readFirstLineQuiet(File(thermalDir, "thermal_zone0/temp")))
        }
        var firstValid: Float? = null
        for (zone in zones) {
            val type = readFirstLineQuiet(File(zone, "type"))?.lowercase(Locale.ROOT).orEmpty()
            if (type.isNotEmpty() && THERMAL_SKIP_KEYWORDS.any { type.contains(it) }) continue
            val temp = parseThermalTempC(readFirstLineQuiet(File(zone, "temp"))) ?: continue
            if (type.isNotEmpty() && THERMAL_PREFER_KEYWORDS.any { type.contains(it) }) return temp
            if (firstValid == null) firstValid = temp
        }
        return firstValid
    }

    /** Проверка и запрос сканирования/переподключения через штатный Android WifiManager. */
    @Suppress("DEPRECATION")
    fun softReconnectWifi(ctx: Context): WifiActionResult {
        val wm = try { ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager } catch (t: Throwable) { safeLogWarn(TAG, "wifiAction: getSystemService(WIFI_SERVICE) failed", t); null }
            ?: return WifiActionResult(false, "Служба Wi-Fi недоступна")
        val enabled = try { wm.isWifiEnabled } catch (t: Throwable) { safeLogWarn(TAG, "wifiAction: isWifiEnabled failed", t); false }
        if (!enabled) { safeLogInfo(TAG, "wifiAction: isWifiEnabled=false"); return WifiActionResult(false, "Wi-Fi выключен — откройте Настройки Wi-Fi Android") }
        val scanOk = try { wm.startScan() } catch (t: Throwable) { safeLogWarn(TAG, "wifiAction: startScan failed", t); false }
        val reconnOk = try { wm.reconnect() } catch (t: Throwable) { safeLogWarn(TAG, "wifiAction: reconnect failed", t); false }
        val st = readSystemStatus(ctx)
        safeLogInfo(TAG, "wifiAction: enabled=$enabled startScan=$scanOk reconnect=$reconnOk connected=${st.wifiConnected}")
        return formatWifiActionResult(reconnOk, scanOk, st)
    }

    fun readBootId(): String = readFirstLineQuiet(File("/proc/sys/kernel/random/boot_id")).orEmpty()

    internal fun sanitizeDisplayModes(rawModes: List<Triple<Int, Int, Float>>): List<ExactDisplayMode> {
        val seen = LinkedHashSet<Triple<Int, Int, String>>()
        val out = ArrayList<ExactDisplayMode>(rawModes.size)
        for ((w, h, rate) in rawModes) {
            if (w <= 0 || h <= 0 || !rate.isFinite() || rate <= 0f) continue
            val rateStr = RemoteApiHelpers.formatRefreshRate(rate)
            if (rateStr.isEmpty() || !seen.add(Triple(w, h, rateStr))) continue
            out.add(ExactDisplayMode(w, h, rate, rateStr, Math.round(rate)))
        }
        return out
    }

    fun readExactDisplayModes(ctx: Context): List<ExactDisplayMode> = try {
        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? android.hardware.display.DisplayManager
            ?: return emptyList()
        val display = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY) ?: return emptyList()
        sanitizeDisplayModes(display.supportedModes.map { Triple(it.physicalWidth, it.physicalHeight, it.refreshRate) })
    } catch (t: Throwable) {
        safeLogWarn(TAG, "readExactDisplayModes failed", t)
        emptyList()
    }

    fun readDisplayModesFloat(ctx: Context): List<Triple<Int, Int, Float>> =
        readExactDisplayModes(ctx).map { Triple(it.width, it.height, it.refreshRate) }

    fun readDisplayModes(ctx: Context): List<Triple<Int, Int, Int>> =
        readExactDisplayModes(ctx).map { Triple(it.width, it.height, it.fps) }.distinct()

    internal fun resolveAfrRefreshMode(
        requestedRate: Double,
        supportedModes: List<ExactDisplayMode>,
        curW: Int = 0,
        curH: Int = 0,
        reqW: Int? = null,
        reqH: Int? = null
    ): RemoteApiHelpers.AfrTarget? {
        val params = LinkedHashMap<String, Any?>(2)
        if (reqW != null && reqH != null) { params["w"] = reqW; params["h"] = reqH }
        return RemoteApiHelpers.resolveAfrTarget(
            params, requestedRate, supportedModes.map { Triple(it.width, it.height, it.refreshRate) }, curW, curH
        )
    }

    @Suppress("DEPRECATION")
    private fun readWifiMeta(ctx: Context, caps: NetworkCapabilities?): WifiMeta {
        var ssid = ""; var rssi = -127; var linkSpeed = 0
        try {
            val transportInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) caps?.transportInfo as? WifiInfo else null
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            for (info in listOfNotNull(transportInfo, wm?.connectionInfo)) {
                if (ssid.isEmpty()) cleanWifiSsid(info.ssid).takeIf { it.isNotEmpty() }?.let { ssid = it }
                if (rssi <= -127 && info.rssi > -127) rssi = info.rssi
                if (linkSpeed <= 0 && info.linkSpeed > 0) linkSpeed = info.linkSpeed
            }
        } catch (t: Throwable) { safeLogWarn(TAG, "readSystemStatus wifi info failed", t) }
        return WifiMeta(ssid = ssid, rssi = rssi, linkSpeedMbps = linkSpeed)
    }

    internal fun formatWifiActionResult(reconnOk: Boolean, scanOk: Boolean, st: SystemStatus): WifiActionResult = when {
        reconnOk -> WifiActionResult(true, "Запрошено переподключение к Wi-Fi", st)
        scanOk -> WifiActionResult(true, "Поиск сетей запущен. Если связь не восстановилась, откройте системные настройки Wi-Fi", st)
        st.wifiConnected -> WifiActionResult(false, "Wi-Fi уже подключён (${st.ssid.ifEmpty { st.ip.ifEmpty { "без IP" } }}); для смены сети откройте настройки Wi-Fi", st)
        else -> WifiActionResult(false, "Android ограничил автопереподключение — откройте системные настройки Wi-Fi", st)
    }

    internal fun isVpnInterfaceName(rawName: String): Boolean {
        val lower = rawName.trim().lowercase(Locale.ROOT)
        return lower.isNotEmpty() && VPN_IFACE_PREFIXES.any { lower.startsWith(it) }
    }

    private fun ipv4Tier(ip: String): Int {
        if (ip.isEmpty()) return 0
        val parts = ip.split('.')
        if (parts.size != 4) return 0
        val a = parts[0].toIntOrNull() ?: return 0
        val b = parts[1].toIntOrNull() ?: return 0
        val c = parts[2].toIntOrNull() ?: return 0
        val d = parts[3].toIntOrNull() ?: return 0
        if (a !in 1..223 || b !in 0..255 || c !in 0..255 || d !in 0..255 || a == 127) return 0
        return when {
            a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) -> 3
            a == 169 && b == 254 -> 1
            else -> 2
        }
    }

    internal fun pickBestLanIpv4(addresses: List<String>): String {
        var best = ""; var bestTier = 0
        for (raw in addresses) {
            val t = ipv4Tier(raw)
            if (t > bestTier) { bestTier = t; best = raw; if (t == 3) break }
        }
        return best
    }

    internal fun selectLocalIpv4FromInterfaces(ifaces: List<LocalIfaceSnapshot>, preferredIface: String): String {
        var bestIp = ""; var bestScore = 0
        for (ni in ifaces) {
            if (!ni.isUp || ni.isLoopback || ni.isPointToPoint || isVpnInterfaceName(ni.name)) continue
            val cand = pickBestLanIpv4(ni.ipv4Addresses)
            val tier = ipv4Tier(cand)
            if (tier <= 0) continue
            val score = tier * 2 + if (ni.name == preferredIface) 1 else 0
            if (score > bestScore) { bestScore = score; bestIp = cand }
        }
        return bestIp
    }

    private fun readIpv4ListFromLinkProperties(cm: ConnectivityManager, net: Network): Pair<String, List<String>> = try {
        val lp = cm.getLinkProperties(net)
        if (lp == null) "" to emptyList() else {
            val out = ArrayList<String>(4)
            for (la in lp.linkAddresses) {
                val addr = la.address
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val host = addr.hostAddress
                    if (!host.isNullOrEmpty()) out.add(host)
                }
            }
            lp.interfaceName.orEmpty() to out
        }
    } catch (t: Throwable) {
        safeLogWarn(TAG, "getLinkProperties failed", t)
        "" to emptyList()
    }

    private fun readLocalIpv4(preferredIface: String): String = try {
        val ifaces = NetworkInterface.getNetworkInterfaces() ?: return ""
        val snaps = ArrayList<LocalIfaceSnapshot>()
        while (ifaces.hasMoreElements()) {
            val ni = try { ifaces.nextElement() } catch (_: Throwable) { continue }
            try {
                val ips = ArrayList<String>(2)
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress) a.hostAddress?.let { ips.add(it) }
                }
                snaps.add(LocalIfaceSnapshot(ni.name.orEmpty(), ni.isUp, ni.isLoopback, ni.isPointToPoint, ips))
            } catch (_: Throwable) { continue }
        }
        selectLocalIpv4FromInterfaces(snaps, preferredIface)
    } catch (t: Throwable) {
        safeLogWarn(TAG, "readLocalIpv4 failed", t)
        ""
    }

    private fun readMemInfoKb(): Pair<Long, Long> = readMemInfoKbFrom(File("/proc/meminfo"))

    internal fun readMemInfoKbFrom(file: File): Pair<Long, Long> {
        var memTotalKb = 0L; var memAvailKb = 0L
        try {
            if (file.isFile && file.canRead()) file.bufferedReader().use { br ->
                while (true) {
                    val line = br.readLine() ?: break
                    when {
                        memTotalKb == 0L && line.startsWith("MemTotal:") -> memTotalKb = parseFirstLong(line)
                        memAvailKb == 0L && line.startsWith("MemAvailable:") -> memAvailKb = parseFirstLong(line)
                    }
                    if (memTotalKb > 0L && memAvailKb > 0L) break
                }
            }
        } catch (_: Throwable) {}
        if (memTotalKb <= 0L) return 0L to 0L
        return memTotalKb to memAvailKb.coerceIn(0L, memTotalKb)
    }

    private fun parseDevfreqMhz(raw: String?): Int {
        val v = raw?.trim()?.toLongOrNull() ?: return 0
        if (v <= 0L) return 0
        val mhz = when { v >= 10_000_000L -> v / 1_000_000L; v >= 10_000L -> v / 1_000L; else -> v }
        return mhz.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }

    private fun parseThermalTempC(raw: String?): Float? {
        val v = raw?.trim()?.toFloatOrNull() ?: return null
        val c = if (v > 1000f) v / 1000f else v
        return if (c in 1.0f..125.0f) c else null
    }

    private fun readFirstLineQuiet(file: File): String? = try {
        if (!file.isFile || !file.canRead()) null else file.bufferedReader().use { it.readLine()?.trim() }
    } catch (_: Throwable) { null }

    private fun parseFirstLong(line: String): Long {
        val sb = StringBuilder(); var started = false
        for (i in line.indices) {
            val ch = line[i]
            if (!started && ch == '-' && i + 1 < line.length && line[i + 1] in '0'..'9') return 0L
            if (ch in '0'..'9') { sb.append(ch); started = true } else if (started) break
        }
        return sb.toString().toLongOrNull() ?: 0L
    }
}
