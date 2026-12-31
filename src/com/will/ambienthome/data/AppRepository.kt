package com.will.ambienthome.data

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.net.Uri
import android.provider.Settings
import com.will.ambienthome.model.AppEntry
import com.will.ambienthome.model.AppOrdering
import com.will.ambienthome.model.AppsLayoutState
import com.will.ambienthome.model.CustomShortcuts
import com.will.ambienthome.model.MonotonicWindow
import com.will.ambienthome.model.WebRemoteProtocol
import com.will.ambienthome.model.WolTarget

/**
 * Загрузка списка приложений и внеэкранное «запекание» унифицированных плиток.
 * Включает виртуальную плитку Wake-on-LAN «Включить ПК (WOL)», когда задан MAC-адрес.
 */
object AppRepository {

    private const val TAG = "AmbientHome"
    private const val TILE_PX = 192
    private const val CORNER_RATIO = 0.23f
    private const val LIGHT_CACHE_TTL_MS = 30_000L
    private const val MAX_LABEL_LEN = 64
    private const val WOL_TILE_KEY = "${CustomShortcuts.WOL_PACKAGE}:${CustomShortcuts.WOL_CLASS}:1"
    internal const val MAX_TILE_CACHE_ENTRIES = 96

    private val DEFAULT_PRIORITY = listOf(
        "org.smarttube.stable", "ru.kinopoisk.tv", "com.vk.tv", "com.lazycatsoftware.lmd",
        "ru.rt.video.app.mobile", "org.courville.nova", "com.lonelycatgames.Xplore",
        "com.yandex.browser.tv", "com.android.chrome", "com.rockchip.wfd",
        "com.android.tv.settings", CustomShortcuts.WOL_PACKAGE
    )

    private class BakedTile(val bitmap: Bitmap, val accentColor: Int)
    private class LightAppCache(val entries: List<AppEntry>, val loadedElapsedMs: Long)

    private val tileCacheLock = Any()
    private val tileCache = object : LinkedHashMap<String, BakedTile>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, BakedTile>?): Boolean =
            size > MAX_TILE_CACHE_ENTRIES
    }
    private val lightCacheLock = Any()
    private val lightLoadLock = Any()
    private val bakeScratchLock = Any()
    private val scratchHsv = FloatArray(3)
    private val scratchProbes = IntArray(8)
    private var lightCacheNextSeq: Long = 0L
    private var lightCachePublishedSeq: Long = 0L

    @Volatile
    private var lightAppCache: LightAppCache? = null
    @Volatile
    internal var elapsedClockMs: () -> Long = { safeElapsedMs() }
    @Volatile
    internal var bitmapRecycler: (Bitmap) -> Unit = { bmp ->
        try { if (!bmp.isRecycled) bmp.recycle() } catch (_: Throwable) {}
    }

    fun clearTileCache() { synchronized(tileCacheLock) { tileCache.clear() } }
    internal fun tileCacheSize(): Int = synchronized(tileCacheLock) { tileCache.size }
    internal fun tileCacheContains(key: String): Boolean = synchronized(tileCacheLock) { tileCache.containsKey(key) }
    internal fun shouldUpdateLightCache(tvOk: Boolean, stdOk: Boolean): Boolean = tvOk && stdOk

    internal fun beginLightCacheScan(): Long = synchronized(lightCacheLock) { ++lightCacheNextSeq }

    internal fun publishLightCache(seq: Long, entries: List<AppEntry>, publishedElapsedMs: Long = elapsedClockMs()): Boolean =
        synchronized(lightCacheLock) {
            if (seq <= lightCachePublishedSeq) false
            else { lightCachePublishedSeq = seq; lightAppCache = LightAppCache(entries, publishedElapsedMs); true }
        }

    internal fun freshLightCacheEntries(now: Long = elapsedClockMs()): List<AppEntry>? {
        val c = lightAppCache ?: return null
        return if (MonotonicWindow.isWithinHalfOpen(c.loadedElapsedMs, now, LIGHT_CACHE_TTL_MS)) c.entries else null
    }

    internal fun clearLightCacheForTest() {
        synchronized(lightCacheLock) { lightCacheNextSeq++; lightCachePublishedSeq = lightCacheNextSeq; lightAppCache = null }
    }

    internal fun tileCacheKey(entry: AppEntry): String = "${entry.packageName}:${entry.className}:${entry.lastUpdateTime}"

    internal fun retainTileCacheIfPublished(published: Boolean, activeKeys: Set<String>): Boolean {
        if (!published) return false
        synchronized(tileCacheLock) { tileCache.keys.retainAll(activeKeys) }
        return true
    }

    internal fun cacheTileIfAbsent(key: String, bmp: Bitmap, accent: Int): Pair<Bitmap, Int> {
        val fresh = BakedTile(bmp, accent)
        val existing = synchronized(tileCacheLock) {
            val cur = tileCache[key]
            if (cur != null) cur else { tileCache[key] = fresh; null }
        }
        if (existing != null) {
            if (fresh.bitmap !== existing.bitmap) bitmapRecycler(fresh.bitmap)
            return existing.bitmap to existing.accentColor
        }
        return fresh.bitmap to fresh.accentColor
    }

    private fun selectHotCacheKeys(entries: List<AppEntry>, cap: Int): Set<String> {
        val hot = HashSet<String>(cap * 2)
        for (pkg in DEFAULT_PRIORITY) { if (hot.size >= cap) return hot; entries.firstOrNull { it.packageName == pkg }?.let { hot.add(tileCacheKey(it)) } }
        for (e in entries) { if (hot.size >= cap) return hot; if (e.isTvApp) hot.add(tileCacheKey(e)) }
        for (e in entries) { if (hot.size >= cap) return hot; hot.add(tileCacheKey(e)) }
        return hot
    }

    private fun computeHotCacheKeys(rawEntries: List<AppEntry>, reserveWolSlot: Boolean): Set<String>? {
        val cap = if (reserveWolSlot) (MAX_TILE_CACHE_ENTRIES - 1).coerceAtLeast(1) else MAX_TILE_CACHE_ENTRIES
        return if (rawEntries.size <= cap) null else selectHotCacheKeys(rawEntries, cap)
    }

    private fun computeRetainKeys(rawEntries: List<AppEntry>, hotKeys: Set<String>?, reserveWolSlot: Boolean): Set<String> =
        if (hotKeys != null) HashSet<String>(hotKeys.size + 2).apply { addAll(hotKeys); if (reserveWolSlot) add(WOL_TILE_KEY) }
        else HashSet<String>(rawEntries.size * 2 + 4).apply { add(WOL_TILE_KEY); for (e in rawEntries) add(tileCacheKey(e)) }

    internal fun bakeEntriesWithScanResistantCache(rawEntries: List<AppEntry>, reserveWolSlot: Boolean, bakeFn: (AppEntry) -> Pair<Bitmap, Int>?): List<AppEntry> {
        val hotKeys = computeHotCacheKeys(rawEntries, reserveWolSlot)
        if (hotKeys != null) retainTileCacheIfPublished(true, computeRetainKeys(rawEntries, hotKeys, reserveWolSlot))
        return bakeEntriesWithHotKeys(rawEntries, reserveWolSlot, hotKeys, bakeFn)
    }

    private fun bakeEntriesWithHotKeys(rawEntries: List<AppEntry>, reserveWolSlot: Boolean, hotKeys: Set<String>?, bakeFn: (AppEntry) -> Pair<Bitmap, Int>?): List<AppEntry> {
        val out = ArrayList<AppEntry>(rawEntries.size + if (reserveWolSlot) 1 else 0)
        for (entry in rawEntries) {
            val key = tileCacheKey(entry)
            val cached = synchronized(tileCacheLock) { tileCache[key] }
            if (cached != null) { out.add(entry.copy(tileBitmap = cached.bitmap, accentColor = cached.accentColor)); continue }
            val baked = try { bakeFn(entry) } catch (t: Throwable) { safeLogWarn(TAG, "bakeTile for ${entry.packageName} failed", t); null }
            if (baked == null) out.add(entry.copy(tileBitmap = null, accentColor = AppEntry.DEFAULT_ACCENT))
            else if (hotKeys == null || key in hotKeys) {
                val (bmp, accent) = cacheTileIfAbsent(key, baked.first, baked.second)
                out.add(entry.copy(tileBitmap = bmp, accentColor = accent))
            } else out.add(entry.copy(tileBitmap = baked.first, accentColor = baked.second))
        }
        return out
    }

    private fun getOrBakeTile(key: String, label: String, bake: () -> BakedTile): BakedTile? {
        synchronized(tileCacheLock) { tileCache[key] }?.let { return it }
        return try {
            val fresh = bake()
            val (bmp, accent) = cacheTileIfAbsent(key, fresh.bitmap, fresh.accentColor)
            BakedTile(bmp, accent)
        } catch (t: Throwable) { safeLogWarn(TAG, "$label failed", t); null }
    }

    fun hasRealApps(entries: List<AppEntry>): Boolean = entries.any { !it.isVirtual }

    fun loadAll(ctx: Context, wolTarget: WolTarget = WolTarget()): List<AppEntry> =
        loadAllWithStatus(ctx, wolTarget).first

    internal fun loadAllWithStatus(ctx: Context, wolTarget: WolTarget = WolTarget()): Pair<List<AppEntry>, Boolean> {
        val self = ctx.packageName; val pm = ctx.packageManager
        val seq = beginLightCacheScan()
        val updateTimes = buildUpdateTimeMap { pm.getInstalledPackages(0) }
        val byPackage = LinkedHashMap<String, AppEntry>()
        val tvOk = collect(pm, Intent.CATEGORY_LEANBACK_LAUNCHER, true, byPackage, self, readUpdateTime = true, updateTimes = updateTimes)
        val stdOk = collect(pm, Intent.CATEGORY_LAUNCHER, false, byPackage, self, readUpdateTime = true, updateTimes = updateTimes)
        val queryComplete = shouldUpdateLightCache(tvOk, stdOk)
        val rawEntries = byPackage.values.toList()
        val includeWol = wolTarget.isConfigured && (queryComplete || hasRealApps(rawEntries))
        val published = if (queryComplete) publishLightCache(seq, rawEntries, elapsedClockMs()) else false
        val hotKeys = computeHotCacheKeys(rawEntries, includeWol)
        retainTileCacheIfPublished(published, computeRetainKeys(rawEntries, hotKeys, includeWol))
        val entries = ArrayList<AppEntry>(bakeEntriesWithHotKeys(rawEntries, includeWol, hotKeys) { e -> bakeTile(pm, e).let { it.bitmap to it.accentColor } })
        if (includeWol) entries.add(buildWolEntry(wolTarget))
        return entries to queryComplete
    }

    internal fun loadLightweight(ctx: Context, wolTarget: WolTarget = WolTarget()): List<AppEntry> =
        loadLightweightWith(wolTarget) {
            val self = ctx.packageName
            val pm = ctx.packageManager
            val byPackage = LinkedHashMap<String, AppEntry>()
            val tvOk = collect(pm, Intent.CATEGORY_LEANBACK_LAUNCHER, true, byPackage, self, readUpdateTime = false, updateTimes = null)
            val stdOk = collect(pm, Intent.CATEGORY_LAUNCHER, false, byPackage, self, readUpdateTime = false, updateTimes = null)
            Triple(tvOk, stdOk, byPackage.values.toList())
        }

    internal fun loadLightweightWith(
        wolTarget: WolTarget = WolTarget(),
        scanFn: () -> Triple<Boolean, Boolean, List<AppEntry>>
    ): List<AppEntry> {
        freshLightCacheEntries()?.let { return appendWolIfConfigured(it, wolTarget) }
        val base = synchronized(lightLoadLock) {
            freshLightCacheEntries()?.let { return@synchronized it }
            val seq = beginLightCacheScan()
            val (tvOk, stdOk, fetched) = scanFn()
            when {
                shouldUpdateLightCache(tvOk, stdOk) -> fetched.also { publishLightCache(seq, it, elapsedClockMs()) }
                fetched.isNotEmpty() -> fetched
                else -> lightAppCache?.entries ?: emptyList()
            }
        }
        return appendWolIfConfigured(base, wolTarget)
    }

    private fun appendWolIfConfigured(base: List<AppEntry>, wolTarget: WolTarget): List<AppEntry> {
        if (!wolTarget.isConfigured) return base
        val out = ArrayList<AppEntry>(base.size + 1).apply { addAll(base) }
        val safeWolLabel = LauncherStore.sanitizeTextField(wolTarget.name, MAX_LABEL_LEN).ifEmpty { WolTarget.DEFAULT_NAME }
        out.add(AppEntry(CustomShortcuts.WOL_PACKAGE, CustomShortcuts.WOL_CLASS, safeWolLabel, isTvApp = true, lastUpdateTime = 1L, isVirtual = true))
        return out
    }

    fun orderVisible(all: List<AppEntry>, layout: AppsLayoutState): List<AppEntry> {
        val byPkg = HashMap<String, AppEntry>(all.size * 2)
        val pairs = ArrayList<Pair<String, String>>(all.size)
        for (e in all) {
            if (byPkg.putIfAbsent(e.packageName, e) == null) {
                pairs.add(e.packageName to e.label)
            }
        }
        val orderedPkgs = AppOrdering.orderPackageNames(
            installed = pairs,
            hidden = layout.hiddenPackages,
            pinned = layout.pinnedPackages,
            dockOrder = layout.dockOrder,
            defaultPriority = DEFAULT_PRIORITY
        )
        return orderedPkgs.mapNotNull { byPkg[it] }
    }

    fun launch(ctx: Context, entry: AppEntry): Boolean {
        if (entry.isVirtual) return false
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        val primary = Intent(Intent.ACTION_MAIN).apply {
            addCategory(if (entry.isTvApp) Intent.CATEGORY_LEANBACK_LAUNCHER else Intent.CATEGORY_LAUNCHER)
            component = entry.component
            addFlags(flags)
        }
        if (tryStart(ctx, primary)) return true

        val alt = Intent(Intent.ACTION_MAIN).apply {
            addCategory(if (entry.isTvApp) Intent.CATEGORY_LAUNCHER else Intent.CATEGORY_LEANBACK_LAUNCHER)
            component = entry.component
            addFlags(flags)
        }
        if (tryStart(ctx, alt)) return true

        val fallback = safeLaunchIntent(ctx.packageManager, entry.packageName)
        return fallback != null && tryStart(ctx, fallback.addFlags(flags))
    }

    fun launchByPackage(ctx: Context, pkg: String): Boolean =
        launchByPackageWith(pkg, { launch(ctx, it) }) { targetPkg ->
            val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            val intent = safeLaunchIntent(ctx.packageManager, targetPkg) ?: return@launchByPackageWith false
            tryStart(ctx, intent.addFlags(flags))
        }

    internal fun launchByPackageWith(
        pkg: String,
        launchCached: (AppEntry) -> Boolean,
        launchLive: (String) -> Boolean
    ): Boolean {
        if (pkg.isBlank() || CustomShortcuts.isWolShortcut(pkg)) return false
        val cached = freshLightCacheEntries()?.firstOrNull { it.packageName == pkg }
        if (cached != null) return launchCached(cached)
        return launchLive(pkg)
    }

    fun openAppInfo(ctx: Context, packageName: String): Boolean {
        if (!WebRemoteProtocol.isValidPackageName(packageName) || CustomShortcuts.isWolShortcut(packageName)) return false
        try { ctx.packageManager.getApplicationInfo(packageName, 0) } catch (_: Throwable) { return false }
        val pkgUri = Uri.fromParts("package", packageName, null)
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        if (tryStart(ctx, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply { data = pkgUri; addFlags(flags) })) return true
        return tryStart(ctx, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            component = ComponentName("com.android.tv.settings", "com.android.tv.settings.device.apps.AppManagementActivity")
            data = pkgUri; addFlags(flags)
        })
    }

    fun openAndroidSettings(ctx: Context): Boolean {
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_CLEAR_TASK
        if (tryStart(ctx, Intent(Settings.ACTION_SETTINGS).addFlags(flags))) return true
        if (tryStart(ctx, Intent(Intent.ACTION_MAIN).apply { component = ComponentName("com.android.tv.settings", "com.android.tv.settings.MainSettings"); addFlags(flags) })) return true
        return safeLaunchIntent(ctx.packageManager, "com.android.tv.settings")?.let { tryStart(ctx, it.addFlags(flags)) } ?: false
    }

    fun openWifiSettings(ctx: Context): Boolean {
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_CLEAR_TASK
        if (tryStart(ctx, Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(flags))) return true
        if (tryStart(ctx, Intent(Settings.ACTION_WIFI_SETTINGS).apply { component = ComponentName("com.android.tv.settings", "com.android.tv.settings.connectivity.NetworkActivity"); addFlags(flags) })) return true
        return openAndroidSettings(ctx)
    }

    private fun safeLaunchIntent(pm: PackageManager, pkg: String): Intent? = try {
        pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg)
    } catch (t: Throwable) { safeLogWarn(TAG, "getLaunchIntentForPackage failed for $pkg", t); null }

    fun resolveLabels(ctx: Context, packages: List<String>, wolName: String = WolTarget.DEFAULT_NAME): List<Pair<String, String>> {
        val pm = ctx.packageManager
        val cleanWol = LauncherStore.sanitizeTextField(wolName, MAX_LABEL_LEN).ifEmpty { WolTarget.DEFAULT_NAME }
        return packages.map { pkg ->
            val label = if (CustomShortcuts.isWolShortcut(pkg)) cleanWol else try {
                val ai = pm.getApplicationInfo(pkg, 0)
                LauncherStore.sanitizeTextField(pm.getApplicationLabel(ai).toString(), MAX_LABEL_LEN).ifEmpty { pkg }
            } catch (_: Throwable) { pkg }
            pkg to label
        }
    }

    private fun buildWolEntry(wol: WolTarget): AppEntry {
        val baked = getOrBakeTile(WOL_TILE_KEY, "bakeWolTile") { bakeWolTile() }
        val safeLabel = LauncherStore.sanitizeTextField(wol.name, MAX_LABEL_LEN).ifEmpty { WolTarget.DEFAULT_NAME }
        return AppEntry(
            packageName = CustomShortcuts.WOL_PACKAGE, className = CustomShortcuts.WOL_CLASS,
            label = safeLabel, isTvApp = true, lastUpdateTime = 1L,
            tileBitmap = baked?.bitmap, accentColor = baked?.accentColor ?: AppEntry.DEFAULT_ACCENT, isVirtual = true
        )
    }

    private fun bakeWolTile(): BakedTile {
        val content = Bitmap.createBitmap(TILE_PX, TILE_PX, Bitmap.Config.ARGB_8888)
        try {
            val c = Canvas(content); val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            paint.shader = LinearGradient(0f, 0f, TILE_PX.toFloat(), TILE_PX.toFloat(), 0xFF16324A.toInt(), 0xFF0E1B2B.toInt(), Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, TILE_PX.toFloat(), TILE_PX.toFloat(), paint)
            paint.shader = null; paint.style = Paint.Style.STROKE; paint.strokeCap = Paint.Cap.ROUND; paint.strokeWidth = 12f; paint.color = 0xFF7FD8A0.toInt()
            val cx = TILE_PX / 2f; val cy = TILE_PX / 2f + 4f; val r = 44f
            c.drawArc(RectF(cx - r, cy - r, cx + r, cy + r), -52f, 284f, false, paint)
            c.drawLine(cx, cy - r - 12f, cx, cy - 6f, paint)
            return BakedTile(applyRoundedGlassMask(content), 0xFF7FD8A0.toInt())
        } finally {
            content.recycle()
        }
    }

    private fun tryStart(ctx: Context, intent: Intent): Boolean = try {
        ctx.startActivity(intent); true
    } catch (t: Throwable) { safeLogWarn(TAG, "Failed to start $intent", t); false }

    internal fun isEffectiveComponentEnabled(enabledSetting: Int, staticEnabled: Boolean): Boolean = when (enabledSetting) {
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> false
        else -> staticEnabled
    }

    internal fun evaluateComponentEnabledSetting(staticEnabled: Boolean, querySetting: () -> Int): Boolean = try {
        isEffectiveComponentEnabled(querySetting(), staticEnabled)
    } catch (t: Throwable) {
        safeLogWarn(TAG, "getComponentEnabledSetting failed", t)
        staticEnabled
    }

    internal fun buildUpdateTimeMap(packagesProvider: () -> List<PackageInfo?>?): Map<String, Long>? = try {
        val pkgs = packagesProvider() ?: return null
        val map = HashMap<String, Long>(pkgs.size * 2 + 4)
        for (pi in pkgs) {
            val name = pi?.packageName
            if (!name.isNullOrEmpty()) map[name] = pi.lastUpdateTime
        }
        map
    } catch (t: Throwable) {
        safeLogWarn(TAG, "getInstalledPackages(0) failed", t)
        null
    }

    private fun collect(
        pm: PackageManager,
        category: String,
        isTv: Boolean,
        out: LinkedHashMap<String, AppEntry>,
        self: String,
        readUpdateTime: Boolean,
        updateTimes: Map<String, Long>?
    ): Boolean {
        val list = try {
            val intent = try { Intent(Intent.ACTION_MAIN).addCategory(category) } catch (e: RuntimeException) {
                if (e.message != "Stub!") throw e
                val u = Class.forName("sun.misc.Unsafe"); val inst = u.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
                u.getMethod("allocateInstance", Class::class.java).invoke(inst, Intent::class.java) as Intent
            }
            pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        } catch (t: Throwable) {
            safeLogWarn(TAG, "queryIntentActivities failed for $category", t)
            return false
        }
        return collectFromResolveInfos(
            list = list, isTv = isTv, out = out, self = self,
            readUpdateTime = readUpdateTime, updateTimes = updateTimes,
            isEnabledFn = { pkg, cls, staticEnabled ->
                evaluateComponentEnabledSetting(staticEnabled) { pm.getComponentEnabledSetting(ComponentName(pkg, cls)) }
            },
            loadLabelFn = { ri -> ri.loadLabel(pm)?.toString() },
            fallbackUpdateTimeFn = { pkg -> try { pm.getPackageInfo(pkg, 0).lastUpdateTime } catch (_: Throwable) { 0L } }
        )
    }

    internal fun collectFromResolveInfos(
        list: List<ResolveInfo?>?,
        isTv: Boolean,
        out: LinkedHashMap<String, AppEntry>,
        self: String,
        readUpdateTime: Boolean,
        updateTimes: Map<String, Long>?,
        isEnabledFn: (String, String, Boolean) -> Boolean,
        loadLabelFn: (ResolveInfo) -> String?,
        fallbackUpdateTimeFn: (String) -> Long
    ): Boolean {
        if (list == null) return false
        for (ri in list) {
            try {
                if (ri == null) continue
                val ai = ri.activityInfo ?: continue
                val pkg = ai.packageName?.takeIf { it.isNotBlank() } ?: continue
                val cls = ai.name?.takeIf { it.isNotBlank() } ?: continue
                if (pkg == self || CustomShortcuts.isWolShortcut(pkg) || out.containsKey(pkg)) continue
                if (!isEnabledFn(pkg, cls, ai.enabled)) continue
                val label = try {
                    LauncherStore.sanitizeTextField(loadLabelFn(ri).orEmpty(), MAX_LABEL_LEN).ifEmpty { pkg }
                } catch (_: Throwable) { pkg }
                val updated = if (readUpdateTime) updateTimes?.get(pkg) ?: try { fallbackUpdateTimeFn(pkg) } catch (_: Throwable) { 0L } else 0L
                out[pkg] = AppEntry(packageName = pkg, className = cls, label = label, isTvApp = isTv, lastUpdateTime = updated)
            } catch (_: Throwable) {
                continue
            }
        }
        return true
    }

    private fun bakeTile(pm: PackageManager, entry: AppEntry): BakedTile {
        val rawBmp = renderRawIcon(pm, entry)
        val (content, accent) = try {
            val col = extractAccentColor(rawBmp)
            composeTileContent(rawBmp, col, isFullBleed(rawBmp)) to col
        } finally {
            rawBmp.recycle()
        }
        val masked = try {
            applyRoundedGlassMask(content)
        } finally {
            content.recycle()
        }
        return BakedTile(masked, accent)
    }

    private fun renderRawIcon(pm: PackageManager, entry: AppEntry): Bitmap {
        val rawDrawable: Drawable = try { pm.getActivityIcon(entry.component) }
            catch (_: Throwable) { try { pm.getApplicationIcon(entry.packageName) } catch (_: Throwable) { pm.defaultActivityIcon } }
        val drawable = rawDrawable.mutate()
        val iw = drawable.intrinsicWidth; val ih = drawable.intrinsicHeight
        val left: Int; val top: Int; val drawW: Int; val drawH: Int
        if (iw > 0 && ih > 0 && iw != ih) {
            val scale = minOf(TILE_PX.toFloat() / iw, TILE_PX.toFloat() / ih)
            drawW = (iw * scale).toInt().coerceIn(1, TILE_PX); drawH = (ih * scale).toInt().coerceIn(1, TILE_PX)
            left = (TILE_PX - drawW) / 2; top = (TILE_PX - drawH) / 2
        } else { left = 0; top = 0; drawW = TILE_PX; drawH = TILE_PX }
        val rawBmp = Bitmap.createBitmap(TILE_PX, TILE_PX, Bitmap.Config.ARGB_8888)
        try {
            drawable.setBounds(left, top, left + drawW, top + drawH)
            drawable.draw(Canvas(rawBmp))
            return rawBmp
        } catch (t: Throwable) { rawBmp.recycle(); throw t }
    }

    private fun composeTileContent(rawBmp: Bitmap, accent: Int, fullBleed: Boolean): Bitmap {
        val content = Bitmap.createBitmap(TILE_PX, TILE_PX, Bitmap.Config.ARGB_8888)
        try {
            val c = Canvas(content)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            if (fullBleed) {
                c.drawBitmap(rawBmp, 0f, 0f, paint)
            } else {
                val topColor = blendColors(0xFF1A222E.toInt(), accent, 0.22f)
                val botColor = blendColors(0xFF0E131B.toInt(), accent, 0.10f)
                paint.shader = LinearGradient(0f, 0f, 0f, TILE_PX.toFloat(), topColor, botColor, Shader.TileMode.CLAMP)
                c.drawRect(0f, 0f, TILE_PX.toFloat(), TILE_PX.toFloat(), paint)
                paint.shader = null
                val pad = TILE_PX * 0.14f
                c.drawBitmap(rawBmp, null, RectF(pad, pad, TILE_PX - pad, TILE_PX - pad), paint)
            }
            return content
        } catch (t: Throwable) {
            content.recycle()
            throw t
        }
    }

    private fun applyRoundedGlassMask(content: Bitmap): Bitmap {
        val masked = Bitmap.createBitmap(TILE_PX, TILE_PX, Bitmap.Config.ARGB_8888)
        try {
            val c = Canvas(masked)
            val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG)
            val r = TILE_PX * CORNER_RATIO
            c.drawRoundRect(RectF(0f, 0f, TILE_PX.toFloat(), TILE_PX.toFloat()), r, r, maskPaint)
            maskPaint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
            c.drawBitmap(content, 0f, 0f, maskPaint)

            val glossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2f
                color = 0x24FFFFFF
            }
            c.drawRoundRect(RectF(1f, 1f, TILE_PX - 1f, TILE_PX - 1f), r - 1f, r - 1f, glossPaint)
            masked.prepareToDraw()
            return masked
        } catch (t: Throwable) {
            masked.recycle()
            throw t
        }
    }

    internal fun isValidFullBleedSize(w: Int, h: Int): Boolean = w >= 5 && h >= 5

    private fun isFullBleed(bmp: Bitmap): Boolean = synchronized(bakeScratchLock) {
        val w = bmp.width
        val h = bmp.height
        if (!isValidFullBleedSize(w, h)) return false
        val inset = (minOf(w, h) * 0.08f).toInt().coerceAtLeast(2)
        scratchProbes[0] = bmp.getPixel(inset, inset)
        scratchProbes[1] = bmp.getPixel(w - 1 - inset, inset)
        scratchProbes[2] = bmp.getPixel(inset, h - 1 - inset)
        scratchProbes[3] = bmp.getPixel(w - 1 - inset, h - 1 - inset)
        scratchProbes[4] = bmp.getPixel(w / 2, inset)
        scratchProbes[5] = bmp.getPixel(w / 2, h - 1 - inset)
        scratchProbes[6] = bmp.getPixel(inset, h / 2)
        scratchProbes[7] = bmp.getPixel(w - 1 - inset, h / 2)
        var opaqueCount = 0
        for (px in scratchProbes) if (Color.alpha(px) >= 220) opaqueCount++
        opaqueCount >= 7
    }

    private fun extractAccentColor(bmp: Bitmap): Int = synchronized(bakeScratchLock) {
        val step = (bmp.width / 12).coerceAtLeast(1)
        val hsv = scratchHsv
        var bestScore = -1f
        var bestColor = AppEntry.DEFAULT_ACCENT
        var y = step
        while (y < bmp.height - step) {
            var x = step
            while (x < bmp.width - step) {
                val px = bmp.getPixel(x, y)
                if (Color.alpha(px) >= 200) {
                    Color.colorToHSV(px, hsv)
                    if (hsv[1] > 0.25f && hsv[2] > 0.25f) {
                        val score = hsv[1] * 1.4f + hsv[2] * 0.6f
                        if (score > bestScore) {
                            bestScore = score
                            hsv[1] = hsv[1].coerceIn(0.45f, 0.85f)
                            hsv[2] = hsv[2].coerceIn(0.65f, 0.95f)
                            bestColor = Color.HSVToColor(255, hsv)
                        }
                    }
                }
                x += step
            }
            y += step
        }
        bestColor
    }

    private fun blendColors(base: Int, tint: Int, ratio: Float): Int {
        val inv = 1f - ratio
        val r = (Color.red(base) * inv + Color.red(tint) * ratio).toInt().coerceIn(0, 255)
        val g = (Color.green(base) * inv + Color.green(tint) * ratio).toInt().coerceIn(0, 255)
        val b = (Color.blue(base) * inv + Color.blue(tint) * ratio).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }
}
