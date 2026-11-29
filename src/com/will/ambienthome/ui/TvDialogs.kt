package com.will.ambienthome.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.will.ambienthome.R
import com.will.ambienthome.model.AppEntry
import com.will.ambienthome.model.QuickControlState
import com.will.ambienthome.model.UsbVolumeInfo

/**
 * Obsidian Glass TV modal dialogs for Ambient Home 3.0.2:
 * App context menu, Quick Control Sheet, Hidden Apps restore, and Confirm dialog.
 * Responsive viewport clamping via UiDesignSpec, fixed-width 20dp monochrome vector icons (zero emoji),
 * height-capped scrolling, single-shot click guard, and Activity-safe show().
 */
object TvDialogs {

    private const val TAG = "AmbientHome"
    internal const val TINT_MINT: Int = 0xFF7FD8A0.toInt()
    internal const val TINT_AMBER: Int = 0xFFF5C451.toInt()
    internal const val TINT_CORAL: Int = 0xFFFCA5A5.toInt()
    internal const val TINT_WHITE: Int = 0xE6FFFFFF.toInt()

    interface AppMenuListener {
        fun onMoveLeft(entry: AppEntry)
        fun onMoveRight(entry: AppEntry)
        fun onTogglePin(entry: AppEntry)
        fun onOpenAppInfo(entry: AppEntry)
        fun onHideApp(entry: AppEntry)
    }

    interface QuickControlsListener {
        fun onAmbientNow()
        fun onNextWallpaper()
        fun onToggleNight()
        fun onOpenSleepTimer()
        fun onOpenWebRemote()
        fun onReconnectWifi()
        fun onEjectUsb(vol: UsbVolumeInfo)
    }

    fun showAppContext(
        ctx: Context,
        entry: AppEntry,
        isPinned: Boolean,
        canMoveLeft: Boolean,
        canMoveRight: Boolean,
        onDismiss: () -> Unit,
        listener: AppMenuListener
    ): Dialog {
        val padH = 26
        val contentW = contentWidthPx(ctx, 440, padH)
        val dialog = createDialog(ctx, onDismiss, yOffsetDp = -28)
        val card = createCard(ctx, padH = padH, padV = 22, radiusDp = 22)
        card.addView(buildAppContextHeader(ctx, entry, contentW))
        card.addView(createDivider(ctx, contentW, bottomDp = 14))

        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        var firstFocusable: TextView? = null
        var acted = false
        fun addAction(
            label: String,
            glyph: UiVectorIcons.DialogGlyph,
            tint: Int,
            enabled: Boolean = true,
            onClick: () -> Unit
        ) {
            if (!enabled) return
            val row = createActionRowPx(ctx, label, contentW, textSp = 18.5f, padH = 18, padV = 12, glyph = glyph, tint = tint) {
                if (acted) return@createActionRowPx
                acted = true
                safeDismiss(dialog)
                onClick()
            }
            if (firstFocusable == null) firstFocusable = row
            body.addView(row)
        }

        addAction("Сдвинуть влево", UiVectorIcons.DialogGlyph.ARROW_LEFT, TINT_WHITE, canMoveLeft) { listener.onMoveLeft(entry) }
        addAction("Сдвинуть вправо", UiVectorIcons.DialogGlyph.ARROW_RIGHT, TINT_WHITE, canMoveRight) { listener.onMoveRight(entry) }
        addAction(
            if (isPinned) "Убрать из избранного" else "Закрепить в избранном",
            if (isPinned) UiVectorIcons.DialogGlyph.STAR_OUTLINE else UiVectorIcons.DialogGlyph.STAR_FILLED,
            TINT_AMBER
        ) { listener.onTogglePin(entry) }
        addAction("О приложении (Android)", UiVectorIcons.DialogGlyph.INFO, TINT_WHITE, !entry.isVirtual) {
            listener.onOpenAppInfo(entry)
        }
        addAction("Скрыть с главного экрана", UiVectorIcons.DialogGlyph.HIDE, TINT_CORAL) { listener.onHideApp(entry) }

        trimLastBottomMargin(body)
        card.addView(wrapMaxHeightScroll(ctx, body, reservedDp = 140))
        dialog.setContentView(card)
        safeShow(ctx, dialog, firstFocusable)
        return dialog
    }

    fun showQuickControls(
        ctx: Context,
        state: QuickControlState,
        onDismiss: () -> Unit,
        listener: QuickControlsListener
    ): Dialog {
        val padH = 26
        val contentW = contentWidthPx(ctx, 500, padH)
        val dialog = createDialog(ctx, onDismiss, yOffsetDp = -10)
        val card = createCard(ctx, padH = padH, padV = 20, radiusDp = 22)
        card.addView(createTitleView(ctx, "Быстрые действия", 21.5f, bottomDp = 10, widthPx = contentW))
        card.addView(createDivider(ctx, contentW, bottomDp = 12))

        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        var first: TextView? = null
        var acted = false
        fun addItem(label: String, glyph: UiVectorIcons.DialogGlyph, tint: Int, onClick: () -> Unit) {
            val row = createActionRowPx(ctx, label, contentW, textSp = 17.5f, padH = 18, padV = 11, glyph = glyph, tint = tint) {
                if (acted) return@createActionRowPx
                acted = true
                safeDismiss(dialog)
                onClick()
            }
            if (first == null) first = row
            body.addView(row)
        }

        addItem("Заставка сейчас", UiVectorIcons.DialogGlyph.CLOCK, TINT_MINT) { listener.onAmbientNow() }
        addItem("Следующие обои", UiVectorIcons.DialogGlyph.WALLPAPER, TINT_MINT) { listener.onNextWallpaper() }
        addItem("Ночной кино-режим · ${state.nightLabel}", UiVectorIcons.DialogGlyph.CINEMA, TINT_AMBER) { listener.onToggleNight() }
        addItem("Таймер сна · ${state.sleepLabel}", UiVectorIcons.DialogGlyph.MOON, TINT_AMBER) { listener.onOpenSleepTimer() }
        val remoteSub = if (state.webRemoteEnabled) {
            "${state.webRemoteUrl} · PIN ${state.webRemotePin}"
        } else {
            "Выключен"
        }
        addItem("Web-пульт · $remoteSub", UiVectorIcons.DialogGlyph.PHONE, TINT_MINT) { listener.onOpenWebRemote() }
        addItem("Переподключить Wi-Fi", UiVectorIcons.DialogGlyph.WIFI, TINT_MINT) { listener.onReconnectWifi() }
        for (vol in state.usbVolumes) {
            addItem("Безопасно извлечь USB · ${vol.label}", UiVectorIcons.DialogGlyph.EJECT, TINT_WHITE) {
                listener.onEjectUsb(vol)
            }
        }

        trimLastBottomMargin(body)
        card.addView(wrapMaxHeightScroll(ctx, body, reservedDp = 120))
        dialog.setContentView(card)
        safeShow(ctx, dialog, first)
        return dialog
    }

    fun showHiddenApps(
        ctx: Context,
        hiddenItems: List<Pair<String, String>>,
        onUnhide: (String) -> Unit,
        onDismiss: () -> Unit
    ): Dialog {
        val padH = 26
        val contentW = contentWidthPx(ctx, 500, padH)
        val dialog = createDialog(ctx, onDismiss)
        val card = createCard(ctx, padH = padH, padV = 20, radiusDp = 20)
        card.addView(createTitleView(ctx, "Вернуть скрытое приложение (${hiddenItems.size})", 20.5f, bottomDp = 10, widthPx = contentW))
        card.addView(createDivider(ctx, contentW, bottomDp = 12))

        val listBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        var firstFocusable: TextView? = null
        var acted = false
        if (hiddenItems.isEmpty()) {
            listBox.addView(TextView(ctx).apply {
                text = "Нет скрытых приложений"
                setTextColor(UiDesignSpec.DIALOG_SECONDARY_TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setPadding(dp(ctx, 4), dp(ctx, 4), dp(ctx, 4), dp(ctx, 14))
                layoutParams = LinearLayout.LayoutParams(contentW, ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            val closeRow = createActionRowPx(
                ctx, "Закрыть", contentW, textSp = 17.5f, padH = 18, padV = 12,
                glyph = UiVectorIcons.DialogGlyph.CLOSE, tint = TINT_WHITE
            ) { safeDismiss(dialog) }
            firstFocusable = closeRow
            listBox.addView(closeRow)
        } else {
            for ((pkg, label) in hiddenItems) {
                val row = createActionRowPx(
                    ctx, "$label  ($pkg)", contentW, textSp = 17f, padH = 18, padV = 11,
                    glyph = UiVectorIcons.DialogGlyph.RETURN_ARROW, tint = TINT_MINT
                ) {
                    if (acted) return@createActionRowPx
                    acted = true
                    safeDismiss(dialog)
                    onUnhide(pkg)
                }
                if (firstFocusable == null) firstFocusable = row
                listBox.addView(row)
            }
        }
        trimLastBottomMargin(listBox)
        card.addView(wrapMaxHeightScroll(ctx, listBox, reservedDp = 120))
        dialog.setContentView(card)
        safeShow(ctx, dialog, firstFocusable)
        return dialog
    }

    fun showConfirm(
        ctx: Context,
        title: String,
        message: String,
        confirmLabel: String,
        cancelLabel: String = "Отмена",
        onConfirm: () -> Unit,
        onDismiss: () -> Unit = {}
    ): Dialog {
        val padH = 26
        val contentW = contentWidthPx(ctx, 480, padH)
        val dialog = createDialog(ctx, onDismiss)
        val card = createCard(ctx, padH = padH, padV = 22, radiusDp = 20)
        card.addView(createTitleView(ctx, title, 21f, bottomDp = 10, widthPx = contentW))
        card.addView(createDivider(ctx, contentW, bottomDp = 12))
        card.addView(TextView(ctx).apply {
            text = message
            setTextColor(UiDesignSpec.DIALOG_SECONDARY_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            layoutParams = LinearLayout.LayoutParams(contentW, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(ctx, 16)
            }
            setPadding(dp(ctx, 4), 0, dp(ctx, 4), 0)
        })
        var acted = false
        val cancelRow = createActionRowPx(
            ctx, cancelLabel, contentW, textSp = 18f, padH = 18, padV = 12,
            glyph = UiVectorIcons.DialogGlyph.CLOSE, tint = TINT_WHITE
        ) {
            if (acted) return@createActionRowPx
            acted = true
            safeDismiss(dialog)
        }
        val confirmRow = createActionRowPx(
            ctx, confirmLabel, contentW, textSp = 18f, padH = 18, padV = 12,
            glyph = UiVectorIcons.DialogGlyph.REFRESH, tint = TINT_CORAL
        ) {
            if (acted) return@createActionRowPx
            acted = true
            safeDismiss(dialog)
            onConfirm()
        }
        card.addView(cancelRow)
        card.addView(confirmRow)
        trimLastBottomMargin(card)
        dialog.setContentView(card)
        safeShow(ctx, dialog, cancelRow)
        return dialog
    }

    // ------------------------------------------------------------ Internal shared builders

    private fun buildAppContextHeader(ctx: Context, entry: AppEntry, contentW: Int): LinearLayout {
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 4), 0, dp(ctx, 4), dp(ctx, 14))
            layoutParams = LinearLayout.LayoutParams(contentW, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val iconView = ImageView(ctx).apply {
            entry.tileBitmap?.let { setImageBitmap(it) }
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 54), dp(ctx, 54)).apply {
                marginEnd = dp(ctx, 16)
            }
        }
        val titleCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(ctx).apply {
            text = entry.label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
        })
        titleCol.addView(TextView(ctx).apply {
            text = entry.packageName
            setTextColor(UiDesignSpec.DIALOG_SECONDARY_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        })
        header.addView(iconView)
        header.addView(titleCol)
        return header
    }

    internal fun createTitleView(ctx: Context, title: String, sp: Float, bottomDp: Int, widthPx: Int = ViewGroup.LayoutParams.WRAP_CONTENT): TextView =
        TextView(ctx).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            setPadding(dp(ctx, 4), 0, dp(ctx, 4), dp(ctx, bottomDp))
            layoutParams = LinearLayout.LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

    internal fun createDivider(ctx: Context, widthPx: Int, bottomDp: Int = 12): View =
        View(ctx).apply {
            setBackgroundColor(UiDesignSpec.DIALOG_DIVIDER)
            layoutParams = LinearLayout.LayoutParams(widthPx, dp(ctx, 1).coerceAtLeast(1)).apply {
                bottomMargin = dp(ctx, bottomDp)
            }
        }

    internal fun createDialog(ctx: Context, onDismiss: () -> Unit, yOffsetDp: Int = 0): Dialog =
        Dialog(ctx).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.let { win ->
                win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                win.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                win.setDimAmount(0.68f)
                if (yOffsetDp != 0) {
                    val lp = win.attributes
                    lp.gravity = Gravity.CENTER
                    lp.y = dp(ctx, yOffsetDp)
                    win.attributes = lp
                }
            }
            setOnDismissListener { onDismiss() }
        }

    internal fun createCard(ctx: Context, padH: Int, padV: Int, radiusDp: Int): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, padH), dp(ctx, padV), dp(ctx, padH), dp(ctx, padV))
            elevation = dp(ctx, 24).toFloat()
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(UiDesignSpec.DIALOG_CARD_TOP, UiDesignSpec.DIALOG_CARD_BOT)
            ).apply {
                cornerRadius = dp(ctx, radiusDp).toFloat()
                setStroke(dp(ctx, 1).coerceAtLeast(1), UiDesignSpec.DIALOG_CARD_RIM)
            }
        }

    internal fun createActionRowPx(
        ctx: Context,
        label: String,
        widthPx: Int,
        textSp: Float,
        padH: Int,
        padV: Int,
        glyph: UiVectorIcons.DialogGlyph? = null,
        tint: Int = TINT_WHITE,
        onClick: () -> Unit
    ): TextView = TextView(ctx).apply {
        text = label
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
        gravity = Gravity.CENTER_VERTICAL
        isFocusable = true
        isFocusableInTouchMode = false
        setBackgroundResource(R.drawable.row_bg)
        setPadding(dp(ctx, padH), dp(ctx, padV), dp(ctx, padH), dp(ctx, padV))
        if (glyph != null) {
            val icon = UiVectorIcons.dialogDrawable(ctx, glyph, tint, sizeDp = 20)
            setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null)
            compoundDrawablePadding = dp(ctx, 14)
        }
        layoutParams = LinearLayout.LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(ctx, 8)
        }
        setOnClickListener { onClick() }
    }

    internal fun contentWidthPx(ctx: Context, desiredDp: Int, padHDp: Int): Int {
        val screenW = ctx.resources.displayMetrics.widthPixels
        return UiDesignSpec.clampDialogContentWidthPx(screenW, dp(ctx, desiredDp), dp(ctx, padHDp))
    }

    internal fun wrapMaxHeightScroll(ctx: Context, content: LinearLayout, reservedDp: Int): ScrollView {
        val maxDialogH = UiDesignSpec.clampDialogMaxHeightPx(ctx.resources.displayMetrics.heightPixels)
        val maxScrollH = (maxDialogH - dp(ctx, reservedDp)).coerceAtLeast(dp(ctx, 120))
        return MaxHeightScrollView(ctx, maxScrollH).apply {
            isVerticalScrollBarEnabled = true
            addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    internal fun trimLastBottomMargin(container: LinearLayout) {
        val count = container.childCount
        if (count <= 0) return
        val lp = container.getChildAt(count - 1).layoutParams as? ViewGroup.MarginLayoutParams ?: return
        lp.bottomMargin = 0
    }

    internal fun safeDismiss(dialog: Dialog) {
        try {
            if (dialog.isShowing) dialog.dismiss()
        } catch (_: Throwable) {
        }
    }

    internal fun safeShow(ctx: Context, dialog: Dialog, focusTarget: View?): Boolean {
        val act = ctx as? Activity
        if (act != null && (act.isFinishing || act.isDestroyed)) return false
        return try {
            dialog.show()
            focusTarget?.requestFocus()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Dialog.show failed safely", t)
            false
        }
    }

    internal fun dp(ctx: Context, v: Int): Int = Math.round(v * ctx.resources.displayMetrics.density)

    private class MaxHeightScrollView(ctx: Context, private val maxHeightPx: Int) : ScrollView(ctx) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val capped = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, capped)
        }
    }
}
