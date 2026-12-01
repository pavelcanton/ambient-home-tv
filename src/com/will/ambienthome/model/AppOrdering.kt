package com.will.ambienthome.model

import java.util.Locale

/**
 * Детерминированная логика упорядочивания и сдвига плиток приложений (без Android-зависимостей).
 * Поддерживает строгую границу между закреплёнными (★) и обычными приложениями.
 */
object AppOrdering {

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

    /** Применяет операцию удалённого редактора Dock (pin/unpin/hide/unhide/move/reset). */
    fun applyDockOp(
        layout: AppsLayoutState,
        op: String,
        pkg: String,
        direction: String,
        visiblePkgs: List<String>
    ): AppsLayoutState? {
        return when (op) {
            "reset" -> AppsLayoutState()
            "pin" -> if (pkg in layout.pinnedPackages) layout
                else layout.copy(pinnedPackages = layout.pinnedPackages + pkg)
            "unpin" -> layout.copy(pinnedPackages = layout.pinnedPackages.filterNot { it == pkg })
            "hide" -> if (pkg.equals("com.will.ambienthome", ignoreCase = true)) null
                else layout.copy(hiddenPackages = layout.hiddenPackages + pkg)
            "unhide" -> layout.copy(hiddenPackages = layout.hiddenPackages - pkg)
            "move" -> {
                val delta = when (direction) { "up" -> -1; "down" -> 1; else -> return null }
                if (pkg !in visiblePkgs) return null
                val shifted = shiftPackageOrder(visiblePkgs, layout.pinnedPackages, pkg, delta) ?: return layout
                layout.copy(
                    dockOrder = shifted.newDockOrder,
                    pinnedPackages = shifted.newPinnedOrder ?: layout.pinnedPackages
                )
            }
            else -> null
        }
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
