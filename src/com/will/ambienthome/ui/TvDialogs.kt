package com.will.ambienthome.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.*
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.*
import com.will.ambienthome.R
import com.will.ambienthome.model.AppEntry
import com.will.ambienthome.model.QuickControlState
import com.will.ambienthome.model.UsbVolumeInfo
import kotlin.math.ceil

/**
 * Obsidian Glass TV modal dialogs for Ambient Home 3.2.2:
 * App context menu, Quick Control Sheet, Hidden Apps restore, and Confirm dialog.
 * Responsive viewport clamping via UiDesignSpec, fixed-width 20dp monochrome vector icons (zero emoji),
 * height-capped scrolling, synchronous dismiss/show-failure action sealing, and Activity-safe show().
 */
object TvDialogs {

    private const val TAG = "AmbientHome"
    private const val MEAS_UNSPECIFIED: Int = 0
    private const val MEAS_EXACTLY: Int = 1 shl 30
    private const val MEAS_AT_MOST: Int = 2 shl 30
    internal const val TINT_MINT: Int = 0xFF7FD8A0.toInt()
    internal const val TINT_AMBER: Int = 0xFFF5C451.toInt()
    internal const val TINT_CORAL: Int = 0xFFFCA5A5.toInt()
    internal const val TINT_WHITE: Int = 0xE6FFFFFF.toInt()

    internal class QuickToggleRowState(val label: String, val tint: Int)

    internal class NestedConfirmSlot<D : Any>(private val dismissFn: (D) -> Unit) {
        private val lock = Any()
        @Volatile var activeChild: D? = null; private set
        @Volatile var parentDismissed: Boolean = false; private set

        fun open(factory: (onChildDismiss: () -> Unit) -> D): D? {
            val prev = synchronized(lock) {
                if (parentDismissed) return null
                activeChild.also { activeChild = null }
            }
            if (prev != null) dismissFn(prev)
            var created: D? = null
            var dismissedDuringCreate = false
            val dlg = factory {
                synchronized(lock) {
                    val cur = created
                    if (cur == null) dismissedDuringCreate = true else if (activeChild === cur) activeChild = null
                }
            }
            var displaced: D? = null
            val dismissNew = synchronized(lock) {
                created = dlg
                if (!dismissedDuringCreate && !parentDismissed) { displaced = activeChild; activeChild = dlg; false }
                else parentDismissed && !dismissedDuringCreate
            }
            if (displaced != null && displaced !== dlg) dismissFn(displaced!!)
            if (dismissNew) dismissFn(dlg)
            return dlg
        }

        fun canConfirm(): Boolean = synchronized(lock) { !parentDismissed }
        fun canConfirm(child: D?): Boolean = synchronized(lock) { !parentDismissed && child != null && activeChild === child }

        fun dismissActive() { val child = synchronized(lock) { activeChild.also { activeChild = null } }; if (child != null) dismissFn(child) }
        fun onParentDismiss() {
            val child = synchronized(lock) {
                parentDismissed = true
                activeChild.also { activeChild = null }
            }
            if (child != null) dismissFn(child)
        }
    }

    interface AppMenuListener {
        fun onMoveLeft(entry: AppEntry)
        fun onMoveRight(entry: AppEntry)
        fun onStartReorder(entry: AppEntry) {}
        fun onMoveToStart(entry: AppEntry) {}
        fun onTogglePin(entry: AppEntry)
        fun onOpenAppInfo(entry: AppEntry)
        fun onHideApp(entry: AppEntry)
    }

    interface QuickControlsListener {
        fun onAmbientNow()
        fun onAudioBlackout()
        fun onNextWallpaper()
        fun onToggleWallpaperLock(): Boolean
        fun onSaveDailyToCustom(onResult: (Boolean) -> Unit)
        fun onToggleNight(): Boolean
        fun onOpenSleepTimer()
        fun onOpenWebRemote()
        fun onReconnectWifi()
        fun onEjectUsb(vol: UsbVolumeInfo)
    }

    internal fun tryUnhideRemainingItem(remaining: MutableList<Pair<String, String>>, pkg: String, onUnhide: (String) -> Unit): Boolean {
        val idx = remaining.indexOfFirst { it.first == pkg }; if (idx < 0) return false
        val item = remaining.removeAt(idx)
        return try { onUnhide(pkg); true } catch (e: Exception) {
            remaining.add(idx.coerceIn(0, remaining.size), item); try { Log.w(TAG, "showHiddenApps onUnhide failed for $pkg", e) } catch (_: Throwable) {}; false
        } catch (t: Throwable) { remaining.add(idx.coerceIn(0, remaining.size), item); throw t }
    }

    internal fun formatWallpaperLockToggle(locked: Boolean): QuickToggleRowState =
        QuickToggleRowState(if (locked) "Пауза автосмены обоев · Вкл" else "Пауза автосмены обоев · Выкл", if (locked) TINT_AMBER else TINT_WHITE)

    internal fun inferNightActiveFromLabel(nightLabel: String): Boolean =
        nightLabel.startsWith("Вкл") || nightLabel.contains("(активен)")

    internal fun formatNightToggle(nightActive: Boolean): QuickToggleRowState =
        QuickToggleRowState(if (nightActive) "Ночной кино-режим · Вкл вручную" else "Ночной кино-режим · Выкл", if (nightActive) TINT_AMBER else TINT_WHITE)

    internal fun formatSaveDailyRow(saved: Boolean): QuickToggleRowState =
        QuickToggleRowState(if (saved) "Фото дня сохранено в «Свои» ✓" else "Сохранить фото дня в «Свои»", if (saved) TINT_AMBER else TINT_MINT)

    internal fun formatHideAppConfirmMessage(appLabel: String): String =
        "«$appLabel» исчезнет с главного экрана (избранное и порядок для него сбросятся).\nВернуть: Настройки лаунчера → Скрытые приложения."

    internal fun formatHideAppRestoreHint(appLabel: String): String =
        "«$appLabel» скрыто · вернуть: Настройки → Скрытые приложения"

    internal fun formatUnhideAllConfirmMessage(count: Int): String =
        "На главный экран вернутся все скрытые приложения ($count)."

    internal fun resolveHiddenAppsInitialFocusIndex(itemCount: Int, hasUnhideAll: Boolean): Int =
        if (itemCount > 1 && hasUnhideAll) 1 else 0

    @JvmOverloads
    fun showAppContext(
        ctx: Context, entry: AppEntry, isPinned: Boolean, canMoveLeft: Boolean, canMoveRight: Boolean,
        onDismiss: () -> Unit, listener: AppMenuListener,
        canStartReorder: Boolean = canMoveLeft || canMoveRight, canMoveToStart: Boolean = canMoveLeft
    ): Dialog {
        val padH = 26
        val contentW = contentWidthPx(ctx, 440, padH)
        val nestedConfirm = NestedConfirmSlot<Dialog> { safeDismiss(it) }
        var acted = false
        val dialog = createDialog(ctx, onDismiss, yOffsetDp = -28, onBeforeDismiss = { acted = true; nestedConfirm.onParentDismiss() })
        val card = createCard(ctx, padH = padH, padV = 22, radiusDp = 22)
        val headerViews = listOf<View>(buildAppContextHeader(ctx, entry, contentW), createDivider(ctx, contentW, bottomDp = 14))

        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        var firstFocusable: TextView? = null
        fun addAction(label: String, glyph: UiVectorIcons.DialogGlyph, tint: Int, enabled: Boolean = true, keepOpen: Boolean = false, onClick: () -> Unit) {
            if (!enabled) return
            val row = createActionRowPx(ctx, label, contentW, textSp = 18.5f, padH = 18, padV = 12, glyph = glyph, tint = tint) {
                if (acted) return@createActionRowPx
                if (!keepOpen) { acted = true; safeDismiss(dialog) }
                onClick()
            }
            if (firstFocusable == null) firstFocusable = row
            body.addView(row)
        }

        addAction("Переместить (← / →)", UiVectorIcons.DialogGlyph.CHEVRON_SWAP, TINT_MINT, canStartReorder) { listener.onStartReorder(entry) }
        addAction("В начало", UiVectorIcons.DialogGlyph.ARROW_LEFT, TINT_MINT, canMoveToStart) { listener.onMoveToStart(entry) }
        addAction("Сдвинуть влево", UiVectorIcons.DialogGlyph.ARROW_LEFT, TINT_WHITE, canMoveLeft) { listener.onMoveLeft(entry) }
        addAction("Сдвинуть вправо", UiVectorIcons.DialogGlyph.ARROW_RIGHT, TINT_WHITE, canMoveRight) { listener.onMoveRight(entry) }
        addAction(
            if (isPinned) "Убрать из избранного" else "Закрепить в избранном",
            if (isPinned) UiVectorIcons.DialogGlyph.STAR_OUTLINE else UiVectorIcons.DialogGlyph.STAR_FILLED, TINT_AMBER
        ) { listener.onTogglePin(entry) }
        addAction("О приложении (Android)", UiVectorIcons.DialogGlyph.INFO, TINT_WHITE, !entry.isVirtual) { listener.onOpenAppInfo(entry) }
        addAction("Скрыть с главного экрана", UiVectorIcons.DialogGlyph.HIDE, TINT_CORAL, keepOpen = true) {
            nestedConfirm.open { onChildDismiss ->
                var confirmDlg: Dialog? = null
                confirmDlg = showConfirm(ctx, "Скрыть приложение?", formatHideAppConfirmMessage(entry.label), "Скрыть", onConfirm = {
                    if (acted || !nestedConfirm.canConfirm(confirmDlg)) return@showConfirm
                    acted = true; safeDismiss(dialog); listener.onHideApp(entry); safeToast(ctx, formatHideAppRestoreHint(entry.label))
                }, onDismiss = onChildDismiss); confirmDlg
            }
        }

        trimLastBottomMargin(body)
        assembleScrollableCard(ctx, card, headerViews, body, reservedDp = 140, cardPadVDp = 22)
        dialog.setContentView(card)
        safeShow(ctx, dialog, firstFocusable, onShowFailed = { acted = true; nestedConfirm.onParentDismiss() })
        return dialog
    }

    fun showQuickControls(ctx: Context, state: QuickControlState, onDismiss: () -> Unit, listener: QuickControlsListener): Dialog {
        val padH = 26
        val contentW = contentWidthPx(ctx, 500, padH)
        val nestedConfirm = NestedConfirmSlot<Dialog> { safeDismiss(it) }
        val ctrl = QuickControlsRowController(state.wallpaperLocked, inferNightActiveFromLabel(state.nightLabel))
        var acted = false
        val dialog = createDialog(ctx, onDismiss = onDismiss, yOffsetDp = -10, onBeforeDismiss = { acted = true; ctrl.cancelSave(); nestedConfirm.onParentDismiss() })
        val card = createCard(ctx, padH = padH, padV = 20, radiusDp = 22)
        val headerViews = listOf<View>(createTitleView(ctx, "Быстрые действия", 21.5f, bottomDp = 10, widthPx = contentW), createDivider(ctx, contentW, bottomDp = 12))

        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        var first: TextView? = null
        fun addItem(label: String, glyph: UiVectorIcons.DialogGlyph, tint: Int, keepOpen: Boolean = false, onClick: (TextView) -> Unit): TextView {
            lateinit var row: TextView
            row = createActionRowPx(ctx, label, contentW, textSp = 17.5f, padH = 18, padV = 11, glyph = glyph, tint = tint) {
                if (acted) return@createActionRowPx
                if (!keepOpen) { acted = true; safeDismiss(dialog) }
                onClick(row)
            }
            if (first == null) first = row
            body.addView(row)
            return row
        }

        var saveDailyRow: TextView? = null

        addItem("Заставка сейчас", UiVectorIcons.DialogGlyph.CLOCK, TINT_MINT) { listener.onAmbientNow() }
        addItem("Тёмный экран (аудио)", UiVectorIcons.DialogGlyph.MOON, TINT_WHITE) { listener.onAudioBlackout() }
        addItem("Следующие обои", UiVectorIcons.DialogGlyph.WALLPAPER, TINT_MINT, keepOpen = true) { row ->
            listener.onNextWallpaper()
            if (ctrl.onNextWallpaper()) {
                val st = formatSaveDailyRow(false)
                saveDailyRow?.let { updateActionRow(ctx, it, st.label, UiVectorIcons.DialogGlyph.CHECK, st.tint) }
            }
            row.requestFocus()
        }
        val lockInit = formatWallpaperLockToggle(ctrl.wallpaperLocked)
        addItem(lockInit.label, UiVectorIcons.DialogGlyph.WALLPAPER, lockInit.tint, keepOpen = true) { row ->
            val next = formatWallpaperLockToggle(ctrl.toggleWallpaperLock { listener.onToggleWallpaperLock() })
            updateActionRow(ctx, row, next.label, UiVectorIcons.DialogGlyph.WALLPAPER, next.tint); row.requestFocus()
        }
        if (state.canSaveDailyToCustom) {
            val saveInit = formatSaveDailyRow(false)
            saveDailyRow = addItem(saveInit.label, UiVectorIcons.DialogGlyph.CHECK, saveInit.tint, keepOpen = true) { row ->
                ctrl.saveDaily({ cb -> listener.onSaveDailyToCustom(cb) }) { savedOk ->
                    if (!acted) {
                        val next = formatSaveDailyRow(savedOk)
                        updateActionRow(ctx, row, next.label, UiVectorIcons.DialogGlyph.CHECK, next.tint)
                    }
                }
                row.requestFocus()
            }
        }
        addItem("Ночной кино-режим · ${state.nightLabel}", UiVectorIcons.DialogGlyph.CINEMA, if (ctrl.nightActive) TINT_AMBER else TINT_WHITE, keepOpen = true) { row ->
            val next = formatNightToggle(ctrl.toggleNight { listener.onToggleNight() })
            updateActionRow(ctx, row, next.label, UiVectorIcons.DialogGlyph.CINEMA, next.tint); row.requestFocus()
        }
        addItem("Таймер сна · ${state.sleepLabel}", UiVectorIcons.DialogGlyph.MOON, TINT_AMBER) { listener.onOpenSleepTimer() }
        val remoteErr = state.webRemoteEnabled && state.webRemoteError.isNotBlank()
        val remoteSub = formatQuickWebRemoteSubtitle(state.webRemoteEnabled, state.webRemoteUrl, state.webRemotePin, state.webRemoteError)
        addItem("Web-пульт · $remoteSub", UiVectorIcons.DialogGlyph.PHONE, if (remoteErr) TINT_CORAL else TINT_MINT) { listener.onOpenWebRemote() }
        addItem("Переподключить Wi-Fi", UiVectorIcons.DialogGlyph.WIFI, TINT_MINT) { listener.onReconnectWifi() }
        for (vol in state.usbVolumes) {
            addItem("Безопасно извлечь USB · ${vol.label}", UiVectorIcons.DialogGlyph.EJECT, TINT_WHITE, keepOpen = true) {
                nestedConfirm.open { onChildDismiss ->
                    var confirmDlg: Dialog? = null
                    confirmDlg = showConfirm(
                        ctx, "Безопасно извлечь USB?", "Накопитель «${vol.label}» будет безопасно отключён перед извлечением.", "Извлечь",
                        onConfirm = { if (!acted && nestedConfirm.canConfirm(confirmDlg)) { acted = true; safeDismiss(dialog); listener.onEjectUsb(vol) } },
                        onDismiss = onChildDismiss
                    ); confirmDlg
                }
            }
        }

        trimLastBottomMargin(body)
        assembleScrollableCard(ctx, card, headerViews, body, reservedDp = 120, cardPadVDp = 20)
        dialog.setContentView(card)
        safeShow(ctx, dialog, first, onShowFailed = { acted = true; ctrl.cancelSave(); nestedConfirm.onParentDismiss() })
        return dialog
    }

    internal fun deduplicateHiddenItems(items: List<Pair<String, String>>): List<Pair<String, String>> {
        val seen = HashSet<String>(items.size)
        val out = ArrayList<Pair<String, String>>(items.size)
        for ((rawPkg, label) in items) {
            val pkg = rawPkg.trim()
            if (pkg.isNotEmpty() && seen.add(pkg)) out.add(pkg to label)
        }
        return out
    }

    fun showHiddenApps(
        ctx: Context, hiddenItems: List<Pair<String, String>>, onUnhide: (String) -> Unit,
        onUnhideAll: (() -> Unit)? = null, onDismiss: () -> Unit
    ): Dialog {
        val padH = 26
        val contentW = contentWidthPx(ctx, 500, padH)
        val nestedConfirm = NestedConfirmSlot<Dialog> { safeDismiss(it) }
        var acted = false
        val dialog = createDialog(ctx, onDismiss, onBeforeDismiss = { acted = true; nestedConfirm.onParentDismiss() })
        val card = createCard(ctx, padH = padH, padV = 20, radiusDp = 20)
        val uniqueItems = deduplicateHiddenItems(hiddenItems)
        val remaining = uniqueItems.toMutableList()
        val titleView = createTitleView(ctx, "Скрытые приложения (${remaining.size})", 20.5f, bottomDp = 10, widthPx = contentW)
        val headerViews = listOf<View>(titleView, createDivider(ctx, contentW, bottomDp = 12))

        val listBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        var firstFocusable: TextView? = null
        var unhideAllRow: TextView? = null
        if (remaining.isEmpty()) {
            listBox.addView(TextView(ctx).apply {
                text = "Нет скрытых приложений"; setTextColor(UiDesignSpec.DIALOG_SECONDARY_TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setPadding(dp(ctx, 4), dp(ctx, 4), dp(ctx, 4), dp(ctx, 14))
                layoutParams = LinearLayout.LayoutParams(contentW, ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            val closeRow = createActionRowPx(ctx, "Закрыть", contentW, textSp = 17.5f, padH = 18, padV = 12, glyph = UiVectorIcons.DialogGlyph.CLOSE, tint = TINT_WHITE) {
                if (acted) return@createActionRowPx
                acted = true; safeDismiss(dialog)
            }
            firstFocusable = closeRow; listBox.addView(closeRow)
        } else {
            val hasBulk = remaining.size > 1 && onUnhideAll != null
            if (hasBulk) {
                unhideAllRow = createActionRowPx(ctx, "Вернуть все (${remaining.size})", contentW, textSp = 17f, padH = 18, padV = 11, glyph = UiVectorIcons.DialogGlyph.RETURN_ARROW, tint = TINT_AMBER) {
                    if (acted) return@createActionRowPx
                    val countNow = remaining.size
                    nestedConfirm.open { onChildDismiss ->
                        var confirmDlg: Dialog? = null
                        confirmDlg = showConfirm(
                            ctx, "Вернуть все скрытые?", formatUnhideAllConfirmMessage(countNow), "Вернуть все ($countNow)",
                            onConfirm = { if (!acted && nestedConfirm.canConfirm(confirmDlg)) { acted = true; safeDismiss(dialog); onUnhideAll?.invoke() } },
                            onDismiss = onChildDismiss
                        ); confirmDlg
                    }
                }
                listBox.addView(unhideAllRow)
            }
            for ((pkg, label) in uniqueItems) {
                lateinit var row: TextView
                row = createActionRowPx(ctx, "$label  ($pkg)", contentW, textSp = 17f, padH = 18, padV = 11, glyph = UiVectorIcons.DialogGlyph.RETURN_ARROW, tint = TINT_MINT) {
                    if (acted || !tryUnhideRemainingItem(remaining, pkg, onUnhide)) return@createActionRowPx
                    val idx = listBox.indexOfChild(row)
                    listBox.removeView(row)
                    if (remaining.isEmpty()) { acted = true; safeDismiss(dialog); return@createActionRowPx }
                    titleView.text = "Скрытые приложения (${remaining.size})"
                    unhideAllRow?.let { btn ->
                        if (remaining.size <= 1) { listBox.removeView(btn); unhideAllRow = null }
                        else btn.text = "Вернуть все (${remaining.size})"
                    }
                    listBox.getChildAt(idx.coerceIn(0, (listBox.childCount - 1).coerceAtLeast(0)))?.requestFocus()
                }
                row.maxLines = 1; row.ellipsize = TextUtils.TruncateAt.END
                listBox.addView(row)
            }
            val targetIdx = resolveHiddenAppsInitialFocusIndex(uniqueItems.size, hasBulk)
            firstFocusable = listBox.getChildAt(targetIdx.coerceIn(0, (listBox.childCount - 1).coerceAtLeast(0))) as? TextView
        }
        trimLastBottomMargin(listBox)
        assembleScrollableCard(ctx, card, headerViews, listBox, reservedDp = 120, cardPadVDp = 20)
        dialog.setContentView(card)
        safeShow(ctx, dialog, firstFocusable, onShowFailed = { acted = true; nestedConfirm.onParentDismiss() })
        return dialog
    }

    fun showConfirm(
        ctx: Context, title: String, message: String, confirmLabel: String, cancelLabel: String = "Отмена",
        secondaryLabel: String = "", onSecondary: (() -> Unit)? = null, onConfirm: () -> Unit, onDismiss: () -> Unit = {}
    ): Dialog {
        val padH = 26
        val contentW = contentWidthPx(ctx, 480, padH)
        var acted = false
        val dialog = createDialog(ctx, onDismiss, onBeforeDismiss = { acted = true })
        val card = createCard(ctx, padH = padH, padV = 22, radiusDp = 20)
        val headerViews = listOf<View>(createTitleView(ctx, title, 21f, bottomDp = 10, widthPx = contentW), createDivider(ctx, contentW, bottomDp = 12))
        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        body.addView(TextView(ctx).apply {
            text = message; setTextColor(UiDesignSpec.DIALOG_SECONDARY_TEXT); setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            layoutParams = LinearLayout.LayoutParams(contentW, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(ctx, 16) }
            setPadding(dp(ctx, 4), 0, dp(ctx, 4), 0)
        })
        val cancelRow = createActionRowPx(ctx, cancelLabel, contentW, textSp = 18f, padH = 18, padV = 12, glyph = UiVectorIcons.DialogGlyph.CLOSE, tint = TINT_WHITE) {
            if (acted) return@createActionRowPx
            acted = true; safeDismiss(dialog)
        }
        val confirmRow = createActionRowPx(ctx, confirmLabel, contentW, textSp = 18f, padH = 18, padV = 12, glyph = UiVectorIcons.DialogGlyph.REFRESH, tint = TINT_CORAL) {
            if (acted) return@createActionRowPx
            acted = true; try { onConfirm() } finally { safeDismiss(dialog) }
        }
        body.addView(cancelRow); body.addView(confirmRow)
        if (secondaryLabel.isNotEmpty() && onSecondary != null) {
            body.addView(createActionRowPx(ctx, secondaryLabel, contentW, textSp = 17f, padH = 18, padV = 11, glyph = UiVectorIcons.DialogGlyph.RETURN_ARROW, tint = TINT_AMBER) {
                if (acted) return@createActionRowPx
                acted = true; try { onSecondary() } finally { safeDismiss(dialog) }
            })
        }
        trimLastBottomMargin(body)
        assembleScrollableCard(ctx, card, headerViews, body, reservedDp = 120, cardPadVDp = 22)
        dialog.setContentView(card)
        safeShow(ctx, dialog, cancelRow, onShowFailed = { acted = true })
        return dialog
    }

    // ------------------------------------------------------------ Internal shared builders

    private fun buildAppContextHeader(ctx: Context, entry: AppEntry, contentW: Int): LinearLayout {
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 4), 0, dp(ctx, 4), dp(ctx, 14))
            layoutParams = LinearLayout.LayoutParams(contentW, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val iconView = ImageView(ctx).apply {
            entry.tileBitmap?.takeIf { !it.isRecycled }?.let { setImageBitmap(it) }
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 54), dp(ctx, 54)).apply { marginEnd = dp(ctx, 16) }
        }
        val titleCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(ctx).apply {
            text = entry.label; setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        })
        titleCol.addView(TextView(ctx).apply {
            text = entry.packageName; setTextColor(UiDesignSpec.DIALOG_SECONDARY_TEXT); setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        })
        header.addView(iconView); header.addView(titleCol)
        return header
    }

    internal fun createTitleView(ctx: Context, title: String, sp: Float, bottomDp: Int, widthPx: Int = ViewGroup.LayoutParams.WRAP_CONTENT): TextView =
        TextView(ctx).apply {
            text = title; setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            setPadding(dp(ctx, 4), 0, dp(ctx, 4), dp(ctx, bottomDp))
            layoutParams = LinearLayout.LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

    internal fun createDivider(ctx: Context, widthPx: Int, bottomDp: Int = 12): View =
        View(ctx).apply {
            setBackgroundColor(UiDesignSpec.DIALOG_DIVIDER)
            layoutParams = LinearLayout.LayoutParams(widthPx, dp(ctx, 1).coerceAtLeast(1)).apply { bottomMargin = dp(ctx, bottomDp) }
        }

    internal fun createDialog(ctx: Context, onDismiss: () -> Unit, yOffsetDp: Int = 0, onBeforeDismiss: (() -> Unit)? = null): Dialog {
        return object : Dialog(ctx) {
            override fun dismiss() { onBeforeDismiss?.invoke(); super.dismiss() }
        }.apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.let { win ->
                win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                win.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND); win.setDimAmount(0.68f)
                if (yOffsetDp != 0) {
                    val lp = win.attributes; lp.gravity = Gravity.CENTER
                    lp.y = clampDialogYOffsetPx(ctx.resources.displayMetrics.heightPixels, dp(ctx, yOffsetDp))
                    win.attributes = lp
                }
            }
            setOnDismissListener { onBeforeDismiss?.invoke(); onDismiss() }
        }
    }

    internal fun createCard(ctx: Context, padH: Int, padV: Int, radiusDp: Int): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, padH), dp(ctx, padV), dp(ctx, padH), dp(ctx, padV))
            elevation = dp(ctx, 24).toFloat()
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(UiDesignSpec.DIALOG_CARD_TOP, UiDesignSpec.DIALOG_CARD_BOT)).apply {
                cornerRadius = dp(ctx, radiusDp).toFloat(); setStroke(dp(ctx, 1).coerceAtLeast(1), UiDesignSpec.DIALOG_CARD_RIM)
            }
        }

    internal fun updateActionRow(ctx: Context, row: TextView, label: String, glyph: UiVectorIcons.DialogGlyph?, tint: Int) {
        row.text = label
        if (glyph != null) row.setCompoundDrawablesRelativeWithIntrinsicBounds(UiVectorIcons.dialogDrawable(ctx, glyph, tint, sizeDp = 20), null, null, null)
    }

    private var cachedButtonA11y: View.AccessibilityDelegate? = null
    internal fun buttonA11yDelegate(): View.AccessibilityDelegate = cachedButtonA11y ?: object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info); info.className = Button::class.java.name
        }
    }.also { cachedButtonA11y = it }

    internal fun createActionRowPx(
        ctx: Context, label: String, widthPx: Int, textSp: Float, padH: Int, padV: Int,
        glyph: UiVectorIcons.DialogGlyph? = null, tint: Int = TINT_WHITE, onClick: () -> Unit
    ): TextView = TextView(ctx).apply {
        text = label; setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
        gravity = Gravity.CENTER_VERTICAL; isFocusable = true; isFocusableInTouchMode = false
        setBackgroundResource(R.drawable.row_bg); setPadding(dp(ctx, padH), dp(ctx, padV), dp(ctx, padH), dp(ctx, padV))
        if (glyph != null) {
            setCompoundDrawablesRelativeWithIntrinsicBounds(UiVectorIcons.dialogDrawable(ctx, glyph, tint, sizeDp = 20), null, null, null)
            compoundDrawablePadding = dp(ctx, 14)
        }
        layoutParams = LinearLayout.LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(ctx, 8) }
        accessibilityDelegate = buttonA11yDelegate()
        setOnClickListener { onClick() }
    }

    internal fun contentWidthPx(ctx: Context, desiredDp: Int, padHDp: Int): Int =
        UiDesignSpec.clampDialogContentWidthPx(ctx.resources.displayMetrics.widthPixels, dp(ctx, desiredDp), dp(ctx, padHDp))

    internal fun computeMaxScrollHeightPx(screenHeightPx: Int, reservedPx: Int): Int {
        val maxDialogH = UiDesignSpec.clampDialogMaxHeightPx(screenHeightPx)
        return if (maxDialogH <= 0) 0 else (maxDialogH - reservedPx.coerceAtLeast(0)).coerceAtLeast(0)
    }

    internal fun clampDialogYOffsetPx(screenHeightPx: Int, requestedYOffsetPx: Int): Int {
        if (screenHeightPx <= 0) return 0
        val maxAbs = ((screenHeightPx - UiDesignSpec.clampDialogMaxHeightPx(screenHeightPx)) / 2 - ceil(screenHeightPx * 0.05).toInt()).coerceAtLeast(0)
        return requestedYOffsetPx.coerceIn(-maxAbs, maxAbs)
    }

    internal fun shouldScrollHeaderWithContent(screenHeightPx: Int, reservedPx: Int): Boolean =
        UiDesignSpec.clampDialogMaxHeightPx(screenHeightPx).let { it > 0 && reservedPx.coerceAtLeast(0) > it / 2 }

    internal fun computeUsableScrollHeightPx(screenHeightPx: Int, reservedPx: Int, cardPadVPx: Int): Int {
        val maxDialogH = UiDesignSpec.clampDialogMaxHeightPx(screenHeightPx)
        if (maxDialogH <= 0) return 0
        if (!shouldScrollHeaderWithContent(screenHeightPx, reservedPx)) return computeMaxScrollHeightPx(screenHeightPx, reservedPx)
        return (maxDialogH - minOf(cardPadVPx.coerceAtLeast(0), maxDialogH / 4)).coerceAtLeast(0)
    }

    internal fun assembleScrollableCard(
        ctx: Context, card: LinearLayout, headerViews: List<View>, body: LinearLayout, reservedDp: Int, cardPadVDp: Int
    ): ScrollView {
        val screenH = ctx.resources.displayMetrics.heightPixels; val reservedPx = dp(ctx, reservedDp)
        return if (shouldScrollHeaderWithContent(screenH, reservedPx)) {
            for (i in headerViews.indices) body.addView(headerViews[i], i)
            createScrollView(ctx, body, computeUsableScrollHeightPx(screenH, reservedPx, dp(ctx, cardPadVDp * 2))).also { card.addView(it) }
        } else {
            for (v in headerViews) card.addView(v)
            wrapMaxHeightScroll(ctx, body, reservedDp).also { card.addView(it) }
        }
    }

    internal fun wrapMaxHeightScroll(ctx: Context, content: LinearLayout, reservedDp: Int): ScrollView {
        return createScrollView(ctx, content, computeMaxScrollHeightPx(ctx.resources.displayMetrics.heightPixels, dp(ctx, reservedDp)))
    }

    private fun createScrollView(ctx: Context, content: LinearLayout, maxScrollH: Int): ScrollView =
        MaxHeightScrollView(ctx, maxScrollH).apply {
            isVerticalScrollBarEnabled = true
            addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

    internal fun trimLastBottomMargin(container: LinearLayout) {
        val count = container.childCount
        if (count <= 0) return
        (container.getChildAt(count - 1).layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin = 0
    }

    internal fun safeDismiss(dialog: Dialog) {
        try { if (dialog.isShowing) dialog.dismiss() } catch (_: Exception) {}
    }

    private fun findHostActivity(ctx: Context): Activity? {
        var cur: Context? = ctx; var depth = 0
        while (cur != null && depth < 16) {
            if (cur is Activity) return cur
            val next = try { (cur as? ContextWrapper)?.baseContext } catch (_: Exception) { null } ?: return null
            if (next === cur) return null
            cur = next; depth++
        }
        return null
    }

    internal fun safeShow(ctx: Context, dialog: Dialog, focusTarget: View?, onShowFailed: (() -> Unit)? = null): Boolean {
        val act = findHostActivity(ctx)
        if (act != null && (act.isFinishing || act.isDestroyed)) { onShowFailed?.invoke(); return false }
        try { dialog.show() } catch (e: Exception) {
            try { Log.w(TAG, "Dialog.show failed safely", e) } catch (_: Exception) {}
            safeDismiss(dialog); onShowFailed?.invoke(); return false
        }
        try { focusTarget?.requestFocus() } catch (e: Exception) {
            try { Log.w(TAG, "Dialog focusTarget.requestFocus failed safely", e) } catch (_: Exception) {}
        }
        return true
    }

    private fun safeToast(ctx: Context, msg: String) {
        try { Toast.makeText(ctx.applicationContext, msg, Toast.LENGTH_LONG).show() } catch (_: Exception) {}
    }

    internal fun dp(ctx: Context, v: Int): Int = Math.round(v * ctx.resources.displayMetrics.density)
    internal fun clampMeasureHeightMode(mode: Int): Int = if (mode == MEAS_EXACTLY) MEAS_EXACTLY else MEAS_AT_MOST
    internal fun clampMeasureHeightSize(mode: Int, parentSize: Int, maxHeightPx: Int): Int {
        val cap = maxHeightPx.coerceAtLeast(0)
        return if (mode == MEAS_UNSPECIFIED) cap else minOf(parentSize.coerceAtLeast(0), cap)
    }

    private class MaxHeightScrollView(ctx: Context, private val maxHeightPx: Int) : ScrollView(ctx) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val mode = MeasureSpec.getMode(heightMeasureSpec)
            val size = MeasureSpec.getSize(heightMeasureSpec)
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(clampMeasureHeightSize(mode, size, maxHeightPx), clampMeasureHeightMode(mode)))
        }
    }
}
