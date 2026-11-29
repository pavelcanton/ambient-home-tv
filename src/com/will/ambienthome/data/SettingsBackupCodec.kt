package com.will.ambienthome.data

import android.content.Context
import android.util.Log
import com.will.ambienthome.model.AmbientClockStyle
import com.will.ambienthome.model.AppearanceState
import com.will.ambienthome.model.AppsLayoutState
import com.will.ambienthome.model.BootAutoLaunchConfig
import com.will.ambienthome.model.CustomShortcuts
import com.will.ambienthome.model.FeatureState
import com.will.ambienthome.model.HomeMode
import com.will.ambienthome.model.LauncherState
import com.will.ambienthome.model.MiniJson
import com.will.ambienthome.model.NightConfig
import com.will.ambienthome.model.NightMode
import com.will.ambienthome.model.WallpaperSource
import com.will.ambienthome.model.WeatherConfig
import com.will.ambienthome.model.WebRemoteConfig
import com.will.ambienthome.model.WolTarget
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.SyncFailedException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong

private val ATOMIC_TMP_SEQ = AtomicLong(0L)

internal fun safeLogWarn(tag: String, msg: String, t: Throwable? = null) {
    try {
        if (t != null) Log.w(tag, msg, t) else Log.w(tag, msg)
    } catch (_: Throwable) {
    }
}

internal fun safeLogInfo(tag: String, msg: String) {
    try {
        Log.i(tag, msg)
    } catch (_: Throwable) {
    }
}

internal fun atomicMoveReplace(tmp: File, target: File) {
    val src = tmp.toPath()
    val dst = target.toPath()
    var lastErr: Throwable? = null
    for (attempt in 0 until 12) {
        try {
            try {
                Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: UnsupportedOperationException) {
                Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING)
            }
            return
        } catch (e: FileSystemException) {
            lastErr = e
            if (target.isDirectory || attempt == 11) throw e
            try {
                Thread.sleep(2L * (attempt + 1))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw e
            }
        }
    }
    if (lastErr != null) throw lastErr
}

internal fun atomicWriteUtf8(target: File, content: String) {
    val parent = target.parentFile
    if (parent != null && !parent.exists()) parent.mkdirs()
    val tmp = File(parent, ".${target.name}.${ATOMIC_TMP_SEQ.incrementAndGet()}.tmp")
    var moved = false
    try {
        FileOutputStream(tmp).use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
            out.flush()
            try {
                out.fd.sync()
            } catch (_: SyncFailedException) {
            }
        }
        atomicMoveReplace(tmp, target)
        moved = true
    } finally {
        if (!moved) {
            try {
                tmp.delete()
            } catch (_: Throwable) {
            }
        }
    }
}

/**
 * Человекочитаемый JSON экспорт и импорт настроек Ambient Home 3.0.0.
 * Использует чистый MiniJson (0 внешних зависимостей, 100% JVM-тестируемость).
 */
object SettingsBackupCodec {

    private const val TAG = "AmbientHome"
    private const val BACKUP_FILENAME = "ambient_home_backup.json"
    private const val SCHEMA_VERSION = 3
    private const val MIN_BACKUP_BYTES = 10
    internal const val MAX_BACKUP_BYTES = 262_144

    data class BackupResult(
        val success: Boolean,
        val message: String,
        val state: LauncherState? = null
    )

    fun encode(state: LauncherState): String {
        val root = LinkedHashMap<String, Any?>()
        root["schemaVersion"] = SCHEMA_VERSION
        root["appearance"] = encodeAppearance(state.appearance)
        root["layout"] = mapOf(
            "pinnedPackages" to state.layout.pinnedPackages,
            "dockOrder" to state.layout.dockOrder,
            "hiddenPackages" to state.layout.hiddenPackages.sorted()
        )
        encodeFeatures(root, state.features)
        return MiniJson.stringify(root, pretty = true) + "\n"
    }

    private fun encodeAppearance(ap: AppearanceState): Map<String, Any?> = mapOf(
        "homeMode" to ap.homeMode.name,
        "wallpaperSource" to ap.wallpaperSource.name,
        "wallpaperIntervalMin" to ap.wallpaperIntervalMin,
        "dimPercent" to ap.dimPercent,
        "showClock" to ap.showClock,
        "ambientTimeoutMin" to ap.ambientTimeoutMin,
        "clockStyle" to ap.clockStyle.name
    )

    private fun encodeFeatures(root: LinkedHashMap<String, Any?>, ft: FeatureState) {
        root["night"] = mapOf(
            "mode" to ft.night.mode.name,
            "startHour" to ft.night.startHour,
            "endHour" to ft.night.endHour,
            "nightDimPercent" to ft.night.nightDimPercent
        )
        root["sleep"] = mapOf("hdmiOff" to ft.sleepHdmiOff)
        root["weather"] = mapOf(
            "cityName" to ft.weather.cityName,
            "latitude" to if (ft.weather.isConfigured) ft.weather.latitude else null,
            "longitude" to if (ft.weather.isConfigured) ft.weather.longitude else null
        )
        root["bootAutoLaunch"] = mapOf(
            "enabled" to ft.bootAutoLaunch.enabled,
            "packageName" to ft.bootAutoLaunch.packageName
        )
        root["wol"] = mapOf(
            "name" to ft.wol.name,
            "mac" to ft.wol.mac,
            "broadcastIp" to ft.wol.broadcastIp
        )
        root["webRemote"] = mapOf(
            "enabled" to ft.webRemote.enabled,
            "port" to ft.webRemote.port
        )
    }

    fun decode(json: String, fallback: LauncherState = LauncherState()): LauncherState? {
        val root = MiniJson.parseObject(json) ?: return null
        val ver = MiniJson.asInt(root["schemaVersion"]) ?: return null
        if (ver !in 1..SCHEMA_VERSION) return null
        val ap = decodeAppearance(root["appearance"] as? Map<*, *>, fallback.appearance)
        val ly = decodeLayout(root["layout"] as? Map<*, *>, fallback.layout)
        val ft = decodeFeatures(root, fallback.features)
        return LauncherState(appearance = ap, layout = ly, features = ft)
    }

    fun exportToDisk(ctx: Context, state: LauncherState): BackupResult {
        val primary = primaryFile(ctx) ?: return BackupResult(false, "Внешнее хранилище недоступно")
        val downloadDir = File("/sdcard/Download")
        val mirror = if (downloadDir.isDirectory && downloadDir.canWrite()) File(downloadDir, BACKUP_FILENAME) else null
        return exportToFiles(primary, mirror, state)
    }

    internal fun exportToFiles(primary: File, mirror: File?, state: LauncherState): BackupResult {
        val json = encode(state)
        return try {
            atomicWriteUtf8(primary, json)
            val mirrored = mirror != null && tryMirrorToFile(mirror, json)
            val note = if (mirrored) " + Download/$BACKUP_FILENAME" else ""
            BackupResult(true, "Сохранено: ${primary.name}$note", state)
        } catch (t: Throwable) {
            safeLogWarn(TAG, "exportToDisk failed", t)
            BackupResult(false, "Ошибка записи бэкапа")
        }
    }

    fun importFromDisk(ctx: Context, current: LauncherState): BackupResult {
        val candidates = listOfNotNull(primaryFile(ctx), File("/sdcard/Download", BACKUP_FILENAME))
        return importFromFiles(candidates, current)
    }

    internal fun importFromFiles(candidates: List<File>, current: LauncherState): BackupResult {
        val source = candidates.firstOrNull { it.isFile && it.canRead() }
            ?: return BackupResult(false, "Файл $BACKUP_FILENAME не найден")
        return try {
            val raw = readBoundedStrictUtf8(source, MIN_BACKUP_BYTES, MAX_BACKUP_BYTES)
                ?: return BackupResult(false, "Некорректный JSON бэкапа")
            val decoded = decode(raw, current) ?: return BackupResult(false, "Некорректный JSON бэкапа")
            BackupResult(true, "Импортировано из ${source.name}", decoded)
        } catch (t: Throwable) {
            safeLogWarn(TAG, "importFromDisk failed", t)
            BackupResult(false, "Ошибка чтения бэкапа")
        }
    }

    fun applyImportedState(store: LauncherStore, restored: LauncherState): LauncherState =
        store.replaceState { cur ->
            LauncherState(
                appearance = restored.appearance.copy(wallpaperIndices = cur.appearance.wallpaperIndices),
                layout = restored.layout,
                features = restored.features.copy(
                    bootAutoLaunch = restored.features.bootAutoLaunch.copy(
                        lastHandledBootId = cur.features.bootAutoLaunch.lastHandledBootId
                    ),
                    webRemote = restored.features.webRemote.copy(
                        pin = cur.features.webRemote.pin
                    )
                )
            )
        }

    private fun decodeAppearance(map: Map<*, *>?, base: AppearanceState): AppearanceState {
        if (map == null) return base
        val mode = parseEnum(map["homeMode"] as? String, HomeMode.entries) ?: base.homeMode
        val src = parseEnum(map["wallpaperSource"] as? String, WallpaperSource.entries) ?: base.wallpaperSource
        val clk = parseEnum(map["clockStyle"] as? String, AmbientClockStyle.entries) ?: base.clockStyle
        return base.copy(
            homeMode = mode,
            wallpaperSource = src,
            wallpaperIntervalMin = (MiniJson.asInt(map["wallpaperIntervalMin"]) ?: base.wallpaperIntervalMin).coerceAtLeast(0),
            dimPercent = (MiniJson.asInt(map["dimPercent"]) ?: base.dimPercent).coerceIn(0, 70),
            showClock = (map["showClock"] as? Boolean) ?: base.showClock,
            ambientTimeoutMin = (MiniJson.asInt(map["ambientTimeoutMin"]) ?: base.ambientTimeoutMin).coerceAtLeast(0),
            clockStyle = clk
        )
    }

    private fun decodeLayout(map: Map<*, *>?, base: AppsLayoutState): AppsLayoutState {
        if (map == null) return base
        return AppsLayoutState(
            pinnedPackages = readStrList(map["pinnedPackages"]) ?: base.pinnedPackages,
            dockOrder = readStrList(map["dockOrder"]) ?: base.dockOrder,
            hiddenPackages = readStrList(map["hiddenPackages"])?.toSet() ?: base.hiddenPackages
        )
    }

    private fun decodeFeatures(root: Map<String, Any?>, base: FeatureState): FeatureState {
        val sMap = root["sleep"] as? Map<*, *>
        val hdmiOff = (sMap?.get("hdmiOff") as? Boolean) ?: base.sleepHdmiOff
        return FeatureState(
            night = decodeNight(root["night"] as? Map<*, *>, base.night),
            sleepHdmiOff = hdmiOff,
            weather = decodeWeather(root["weather"] as? Map<*, *>, base.weather),
            bootAutoLaunch = decodeBoot(root["bootAutoLaunch"] as? Map<*, *>, base.bootAutoLaunch),
            wol = decodeWol(root["wol"] as? Map<*, *>, base.wol),
            webRemote = decodeWebRemote(root["webRemote"] as? Map<*, *>, base.webRemote)
        )
    }

    private fun decodeNight(map: Map<*, *>?, base: NightConfig): NightConfig {
        if (map == null) return base
        return NightConfig(
            mode = parseEnum(map["mode"] as? String, NightMode.entries) ?: base.mode,
            startHour = (MiniJson.asInt(map["startHour"]) ?: base.startHour).coerceIn(0, 23),
            endHour = (MiniJson.asInt(map["endHour"]) ?: base.endHour).coerceIn(0, 23),
            nightDimPercent = (MiniJson.asInt(map["nightDimPercent"]) ?: base.nightDimPercent).coerceIn(30, 82)
        )
    }

    private fun decodeWeather(map: Map<*, *>?, base: WeatherConfig): WeatherConfig {
        if (map == null) return base
        val city = LauncherStore.sanitizeTextField((map["cityName"] as? String).orEmpty(), 64)
        val lat = MiniJson.asDouble(map["latitude"]) ?: Double.NaN
        val lon = MiniJson.asDouble(map["longitude"]) ?: Double.NaN
        return if (city.isNotEmpty() && lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0) {
            WeatherConfig(city, lat, lon)
        } else {
            WeatherConfig()
        }
    }

    private fun decodeBoot(map: Map<*, *>?, base: BootAutoLaunchConfig): BootAutoLaunchConfig {
        if (map == null) return base
        val rawPkg = map["packageName"] as? String
        val cleanPkg = if (rawPkg != null) LauncherStore.sanitizePackageName(rawPkg).orEmpty() else base.packageName
        return base.copy(
            enabled = (map["enabled"] as? Boolean) ?: base.enabled,
            packageName = cleanPkg
        )
    }

    private fun decodeWol(map: Map<*, *>?, base: WolTarget): WolTarget {
        if (map == null) return base
        val rawName = map["name"] as? String
        val rawMac = map["mac"] as? String
        val rawBcast = map["broadcastIp"] as? String
        return WolTarget(
            name = if (rawName != null) {
                LauncherStore.sanitizeTextField(rawName, 32).ifEmpty { WolTarget.DEFAULT_NAME }
            } else {
                base.name
            },
            mac = if (rawMac != null) {
                CustomShortcuts.normalizeMac(rawMac).orEmpty()
            } else {
                base.mac
            },
            broadcastIp = if (rawBcast != null) {
                CustomShortcuts.normalizeBroadcastIp(rawBcast)
            } else {
                base.broadcastIp
            }
        )
    }

    private fun decodeWebRemote(map: Map<*, *>?, base: WebRemoteConfig): WebRemoteConfig {
        if (map == null) return base
        return WebRemoteConfig(
            enabled = (map["enabled"] as? Boolean) ?: base.enabled,
            port = (MiniJson.asInt(map["port"]) ?: base.port).coerceIn(1024, 65535),
            pin = base.pin
        )
    }

    private fun readStrList(raw: Any?): List<String>? {
        val list = raw as? List<*> ?: return null
        return LauncherStore.sanitizePackageList(list, LauncherStore.MAX_LAYOUT_ITEMS)
    }

    private fun <T : Enum<T>> parseEnum(name: String?, entries: List<T>): T? {
        if (name == null || name.any { it.code < 0x20 || it.code == 0x7F }) return null
        val trimmed = name.trim { it == ' ' }
        return entries.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
    }

    private fun primaryFile(ctx: Context): File? =
        ctx.getExternalFilesDir(null)?.let { File(it, BACKUP_FILENAME) }

    private fun tryMirrorToFile(mirror: File, json: String): Boolean {
        return try {
            val dir = mirror.parentFile
            if (dir == null || !dir.isDirectory || !dir.canWrite()) return false
            atomicWriteUtf8(mirror, json)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun readBoundedStrictUtf8(file: File, minBytes: Int, maxBytes: Int): String? {
        val out = ByteArrayOutputStream(minOf(maxBytes, 8192))
        val buf = ByteArray(8192)
        var total = 0
        Files.newInputStream(file.toPath()).use { stream ->
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                if (n == 0) continue
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
        }
        if (total < minBytes) return null
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(out.toByteArray()))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }
}
