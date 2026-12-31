package com.will.ambienthome.model

import java.util.Locale

/**
 * Детерминированная логика упорядочивания и сдвига плиток приложений (без Android-зависимостей).
 * Поддерживает строгую границу между закреплёнными (★) и обычными приложениями.
 */
object AppOrdering {

    const val MAX_LAYOUT_ITEMS: Int = 512
    private const val SELF_PACKAGE: String = "com.will.ambienthome"

    data class ShiftResult(
        val newDockOrder: List<String>,
        val newPinnedOrder: List<String>?
    )

    data class MoveBounds(
        val canMoveLeft: Boolean,
        val canMoveRight: Boolean
    )

    /**
     * Детерминированная сортировка видимых приложений:
     * 1) Закреплённые (pinned) в строгом порядке пользователя;
     * 2) Сохранённый пользовательский порядок (dockOrder);
     * 3) Дефолтный приоритет ТВ-приложений;
     * 4) Остальные по алфавиту label (case-insensitive).
     */
    fun orderPackageNames(
        installed: List<Pair<String, String>>,
        hidden: Set<String>,
        pinned: List<String>,
        dockOrder: List<String>,
        defaultPriority: List<String>
    ): List<String> {
        val visibleByPkg = collectVisiblePackages(installed, hidden)
        val result = ArrayList<String>(visibleByPkg.size)
        val added = HashSet<String>(visibleByPkg.size)

        appendFromOrder(pinned, visibleByPkg, added, result)
        appendFromOrder(dockOrder, visibleByPkg, added, result)
        appendFromOrder(defaultPriority, visibleByPkg, added, result)
        appendRemainingAlphabetical(visibleByPkg, added, result)
        return result
    }

    /** Доступность сдвига ← / → с соблюдением жёсткой границы между pinned и unpinned. */
    fun computeMoveBounds(
        index: Int,
        visibleSize: Int,
        pinnedCount: Int,
        isPinned: Boolean
    ): MoveBounds {
        val safeSize = visibleSize.coerceAtLeast(0)
        val safePinned = pinnedCount.coerceIn(0, safeSize)
        if (isPinned) {
            if (index !in 0 until safePinned) return MoveBounds(false, false)
            return MoveBounds(canMoveLeft = index > 0, canMoveRight = index < safePinned - 1)
        }
        if (index !in safePinned until safeSize) return MoveBounds(false, false)
        return MoveBounds(canMoveLeft = index > safePinned, canMoveRight = index < safeSize - 1)
    }

    /**
     * Немутирующий расчёт нового порядка после сдвига плитки на delta (-1 или +1).
     * Закреплённые двигаются строго внутри зоны [0, pinnedCount), незакреплённые —
     * строго внутри [pinnedCount, visibleSize). Невидимые закреплённые сохраняются в хвосте.
     */
    fun shiftPackageOrder(
        visiblePkgs: List<String>,
        allPinned: List<String>,
        pkg: String,
        delta: Int
    ): ShiftResult? {
        if (delta == 0 || visiblePkgs.isEmpty()) return null
        val seen = HashSet<String>(visiblePkgs.size)
        for (p in visiblePkgs) {
            if (!seen.add(p)) return null
        }
        val idx = visiblePkgs.indexOf(pkg)
        if (idx < 0) return null

        val pinnedSet = allPinned.toSet()
        val pinnedCount = visiblePkgs.count { it in pinnedSet }
        if (!(0 until pinnedCount).all { visiblePkgs[it] in pinnedSet }) return null
        val isPinned = pkg in pinnedSet
        val targetLong = idx.toLong() + delta.toLong()

        return if (isPinned) {
            if (targetLong !in 0L until pinnedCount.toLong()) return null
            shiftPinned(visiblePkgs, allPinned, idx, targetLong.toInt(), pinnedCount)
        } else {
            if (idx < pinnedCount || targetLong !in pinnedCount.toLong() until visiblePkgs.size.toLong()) return null
            ShiftResult(newDockOrder = moveElement(visiblePkgs, idx, targetLong.toInt()), newPinnedOrder = null)
        }
    }

    /** Мгновенное перемещение плитки в начало её зоны (index 0 для pinned, index pinnedCount для unpinned). */
    fun moveToStart(
        visiblePkgs: List<String>,
        pkg: String,
        allPinned: List<String>
    ): ShiftResult? {
        if (visiblePkgs.isEmpty()) return null
        val seen = HashSet<String>(visiblePkgs.size)
        for (p in visiblePkgs) if (!seen.add(p)) return null
        val idx = visiblePkgs.indexOf(pkg)
        if (idx < 0) return null
        val pinnedSet = allPinned.toSet()
        val pinnedCount = visiblePkgs.count { it in pinnedSet }
        if (!(0 until pinnedCount).all { visiblePkgs[it] in pinnedSet }) return null
        return if (pkg in pinnedSet) {
            if (idx <= 0) null else shiftPinned(visiblePkgs, allPinned, idx, 0, pinnedCount)
        } else {
            if (idx <= pinnedCount) null else ShiftResult(newDockOrder = moveElement(visiblePkgs, idx, pinnedCount), newPinnedOrder = null)
        }
    }

    private fun sanitizeValidPackage(raw: String): String? {
        val clean = BackupSchemaCodec.sanitizePackageName(raw) ?: return null
        return if (clean.equals(SELF_PACKAGE, ignoreCase = true)) null else clean
    }

    private fun sanitizePinnedList(pinned: List<String>): List<String> {
        val seen = LinkedHashSet<String>()
        for (item in pinned) {
            val clean = sanitizeValidPackage(item) ?: continue
            seen.add(clean)
            if (seen.size >= MAX_LAYOUT_ITEMS) break
        }
        return seen.toList()
    }

    /** Единая детерминированная логика закрепления/открепления (append + dedup, TV == Web SSOT). */
    fun togglePinnedPackage(pinned: List<String>, pkg: String): List<String> {
        val clean = sanitizePinnedList(pinned)
        val valid = sanitizeValidPackage(pkg) ?: return clean
        return when {
            valid in clean -> clean - valid
            clean.size >= MAX_LAYOUT_ITEMS -> clean
            else -> clean + valid
        }
    }

    /** Опциональная фильтрация Дока: только закреплённые видимые (с фолбэком на все видимые, если 0 закреплено). */
    fun <T> filterDockApps(
        visibleApps: List<T>,
        pinnedPackages: Set<String>,
        dockPinnedOnly: Boolean,
        packageOf: (T) -> String
    ): List<T> {
        if (!dockPinnedOnly) return visibleApps
        val pinnedVisible = visibleApps.filter { packageOf(it) in pinnedPackages }
        return if (pinnedVisible.isNotEmpty()) pinnedVisible else visibleApps
    }

    fun filterDockPackageNames(
        visiblePkgs: List<String>,
        pinnedPackages: Set<String>,
        dockPinnedOnly: Boolean
    ): List<String> = filterDockApps(visiblePkgs, pinnedPackages, dockPinnedOnly) { it }

    fun filterDockEntries(
        visibleApps: List<AppEntry>,
        pinnedPackages: Set<String>,
        dockPinnedOnly: Boolean
    ): List<AppEntry> = filterDockApps(visibleApps, pinnedPackages, dockPinnedOnly) { it.packageName }

    /** Применяет операцию удалённого редактора Dock (pin/unpin/hide/unhide/move/reset). */
    fun applyDockOp(
        layout: AppsLayoutState,
        op: String,
        pkg: String,
        direction: String,
        visiblePkgs: List<String>,
        includeHidden: Boolean = false
    ): AppsLayoutState? {
        if (op == "reset") {
            return if (includeHidden) AppsLayoutState()
            else layout.copy(dockOrder = emptyList(), pinnedPackages = emptyList())
        }
        val cleanPkg = sanitizeValidPackage(pkg) ?: return null
        return when (op) {
            "pin" -> {
                if (cleanPkg in layout.hiddenPackages) return null
                val dedupPinned = sanitizePinnedList(layout.pinnedPackages)
                when {
                    cleanPkg in dedupPinned ->
                        if (dedupPinned == layout.pinnedPackages) layout else layout.copy(pinnedPackages = dedupPinned)
                    dedupPinned.size >= MAX_LAYOUT_ITEMS -> null
                    else -> layout.copy(pinnedPackages = dedupPinned + cleanPkg)
                }
            }
            "unpin" -> layout.copy(pinnedPackages = layout.pinnedPackages.filterNot { it == cleanPkg })
            "hide" -> when {
                cleanPkg !in layout.hiddenPackages && layout.hiddenPackages.size >= MAX_LAYOUT_ITEMS -> null
                else -> layout.copy(
                    pinnedPackages = layout.pinnedPackages.filterNot { it == cleanPkg },
                    dockOrder = layout.dockOrder.filterNot { it == cleanPkg },
                    hiddenPackages = layout.hiddenPackages + cleanPkg
                )
            }
            "unhide" -> layout.copy(hiddenPackages = layout.hiddenPackages - cleanPkg)
            "move" -> {
                val delta = when (direction) { "up" -> -1; "down" -> 1; else -> return null }
                val cleanPinned = layout.pinnedPackages.filterNot { it.equals(SELF_PACKAGE, ignoreCase = true) }
                if (cleanPkg in layout.hiddenPackages ||
                    !isValidVisibleMoveList(visiblePkgs, cleanPinned, layout.hiddenPackages) ||
                    cleanPkg !in visiblePkgs
                ) {
                    return null
                }
                val shifted = shiftPackageOrder(visiblePkgs, cleanPinned, cleanPkg, delta) ?: return layout
                layout.copy(
                    dockOrder = shifted.newDockOrder,
                    pinnedPackages = shifted.newPinnedOrder ?: cleanPinned
                )
            }
            else -> null
        }
    }

    private fun isValidVisibleMoveList(
        visiblePkgs: List<String>,
        pinned: List<String>,
        hidden: Set<String>
    ): Boolean {
        if (visiblePkgs.isEmpty() || visiblePkgs.size > MAX_LAYOUT_ITEMS) return false
        val seen = HashSet<String>(visiblePkgs.size)
        for (p in visiblePkgs) {
            if (WebRemoteProtocol.hasForbiddenTextChar(p) ||
                p != p.trim { it == ' ' } ||
                !WebRemoteProtocol.isValidPackageName(p) ||
                p.equals(SELF_PACKAGE, ignoreCase = true) ||
                p in hidden ||
                !seen.add(p)
            ) {
                return false
            }
        }
        val pinnedSet = pinned.toSet()
        val pinnedCount = visiblePkgs.count { it in pinnedSet }
        return (0 until pinnedCount).all { visiblePkgs[it] in pinnedSet }
    }

    private fun collectVisiblePackages(
        installed: List<Pair<String, String>>,
        hidden: Set<String>
    ): LinkedHashMap<String, String> {
        val visible = LinkedHashMap<String, String>()
        for ((pkg, label) in installed) {
            if (pkg !in hidden && pkg !in visible) {
                visible[pkg] = label
            }
        }
        return visible
    }

    private fun appendFromOrder(
        order: List<String>,
        visibleByPkg: Map<String, String>,
        added: MutableSet<String>,
        out: MutableList<String>
    ) {
        for (pkg in order) {
            if (pkg in visibleByPkg && added.add(pkg)) out.add(pkg)
        }
    }

    private fun appendRemainingAlphabetical(
        visibleByPkg: Map<String, String>,
        added: Set<String>,
        out: MutableList<String>
    ) {
        val rest = visibleByPkg.entries
            .filter { it.key !in added }
            .sortedWith(compareBy<Map.Entry<String, String>> { it.value.lowercase(Locale.ROOT) }.thenBy { it.key })
        for (entry in rest) {
            out.add(entry.key)
        }
    }

    private fun shiftPinned(
        visiblePkgs: List<String>,
        allPinned: List<String>,
        idx: Int,
        target: Int,
        pinnedCount: Int
    ): ShiftResult? {
        if (idx !in 0 until pinnedCount || target !in 0 until pinnedCount) return null
        val visiblePinned = moveElement(visiblePkgs.subList(0, pinnedCount), idx, target)
        val visiblePinnedSet = visiblePinned.toSet()
        val offscreenPinned = allPinned.filter { it !in visiblePinnedSet }.distinct()
        return ShiftResult(
            newDockOrder = moveElement(visiblePkgs, idx, target),
            newPinnedOrder = visiblePinned + offscreenPinned
        )
    }

    private fun moveElement(source: List<String>, from: Int, to: Int): List<String> {
        val out = source.toMutableList()
        val item = out.removeAt(from)
        out.add(to, item)
        return out
    }
}
