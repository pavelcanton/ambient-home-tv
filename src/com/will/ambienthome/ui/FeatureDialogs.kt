package com.will.ambienthome.ui

import android.app.Dialog
import android.content.Context
import android.graphics.*
import android.graphics.drawable.*
import android.os.*
import android.text.*
import android.util.Log
import android.util.TypedValue
import android.view.*
import android.view.inputmethod.EditorInfo
import android.widget.*
import com.will.ambienthome.model.*
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.WeakHashMap

/**
 * Feature modal dialogs for Ambient Home 3.2.1:
 * City Picker, Sleep Timer, LAN Web Remote (Hero PIN + RLE QR + live rebind),
 * NotificationListener Access, Choice List, and Scroll-Safe Text Input.
 */
object FeatureDialogs {

    private const val TAG = "AmbientHome"
    private const val MAX_TEXT_INPUT_LEN = 64
    private val LOCALE_RU: Locale = Locale.forLanguageTag("ru")
    private val webRemoteLock = Any()
    private val webRemoteRebinders = WeakHashMap<Dialog, (Boolean, String, String, String, String) -> Boolean>()
    private var mainHandler: Handler? = null
    @Volatile internal var isMainThreadCheck: (() -> Boolean)? = null
    @Volatile internal var mainThreadPoster: ((Runnable) -> Boolean)? = null

    internal enum class EditorActionDecision { IGNORE, CONSUME_ONLY, SUBMIT }
    internal enum class InfoDialogInitialFocus { TOP_INFO_CARD, PRIMARY_ACTION }
    internal enum class WebRemoteDisplayState { DISABLED, ERROR, ONLINE, OFFLINE }

    internal fun evaluateEditorAction(
        actionId: Int, hasEvent: Boolean, eventAction: Int = -1, keyCode: Int = 0, isCanceled: Boolean = false
    ): EditorActionDecision = when (actionId) {
        EditorInfo.IME_ACTION_DONE, EditorInfo.IME_ACTION_GO, EditorInfo.IME_ACTION_SEARCH, EditorInfo.IME_ACTION_SEND -> when {
            !hasEvent -> EditorActionDecision.SUBMIT
            eventAction == KeyEvent.ACTION_DOWN -> EditorActionDecision.CONSUME_ONLY
            eventAction == KeyEvent.ACTION_UP && !isCanceled -> EditorActionDecision.SUBMIT
            else -> EditorActionDecision.IGNORE
        }
        EditorInfo.IME_NULL -> when {
            !hasEvent -> EditorActionDecision.SUBMIT
            keyCode != KeyEvent.KEYCODE_ENTER && keyCode != KeyEvent.KEYCODE_NUMPAD_ENTER -> EditorActionDecision.IGNORE
            eventAction == KeyEvent.ACTION_DOWN -> EditorActionDecision.CONSUME_ONLY
            eventAction == KeyEvent.ACTION_UP && !isCanceled -> EditorActionDecision.SUBMIT
            else -> EditorActionDecision.IGNORE
        }
        else -> EditorActionDecision.IGNORE
    }

    internal fun resolveInfoDialogInitialFocus(hasTopInfoCard: Boolean): InfoDialogInitialFocus =
        if (hasTopInfoCard) InfoDialogInitialFocus.TOP_INFO_CARD else InfoDialogInitialFocus.PRIMARY_ACTION

    internal fun isWebRemoteUrlOnline(url: String): Boolean {
        for (i in 0 until url.length) { val c = url[i].code; if (c < 0x20 || c == 0x7F) return false }
        val s = url.trim()
        val schemeEnd = when { s.startsWith("http://") -> 7; s.startsWith("https://") -> 8; else -> return false }
        var authEnd = s.length
        for (i in 0 until s.length) {
            val c = s[i]
            if (c.code < 0x21 || c.code > 0x7E || c == '<' || c == '>') return false
            if (i >= schemeEnd && authEnd == s.length && (c == '/' || c == '?' || c == '#')) authEnd = i
        }
        if (authEnd <= schemeEnd) return false
        var pStart = -1
        if (s[schemeEnd] == '[') {
            val close = s.indexOf(']', schemeEnd + 1); if (close <= schemeEnd + 1 || close >= authEnd) return false
            var hasColon = false
            for (i in schemeEnd + 1 until close) {
                val c = s[i]
                if (c == ':') hasColon = true
                else if (!(c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' || c == '.')) return false
            }
            if (!hasColon) return false
            if (close + 1 < authEnd) { if (s[close + 1] != ':') return false; pStart = close + 2 }
        } else {
            var hEnd = authEnd
            for (i in schemeEnd until authEnd) {
                val c = s[i]
                if (c == '@') return false
                if (c == ':' && hEnd == authEnd) { hEnd = i; pStart = i + 1 }
            }
            if (hEnd <= schemeEnd || s[schemeEnd] == '.' || s[hEnd - 1] == '.') return false
            var prevDot = false
            for (i in schemeEnd until hEnd) {
                val c = s[i]
                if (c == '.') { if (prevDot) return false; prevDot = true }
                else { prevDot = false; if (!(c in '0'..'9' || c in 'a'..'z' || c in 'A'..'Z' || c == '-')) return false }
            }
        }
        if (pStart >= 0) {
            val pLen = authEnd - pStart; if (pLen !in 1..5) return false
            var port = 0
            for (i in pStart until authEnd) { val d = s[i] - '0'; if (d !in 0..9) return false; port = port * 10 + d }
            if (port !in 1..65535) return false
        }
        return true
    }

    internal fun sanitizeWebRemoteDisplayUrl(url: String): String {
        if (!isWebRemoteUrlOnline(url)) return ""
        val s = url.trim()
        for (i in 0 until s.length) { val c = s[i]; if (c == '?' || c == '#') return s.substring(0, i) }
        return s
    }

    internal fun classifyWebRemoteDisplayState(enabled: Boolean, url: String, startError: String): WebRemoteDisplayState = when {
        !enabled -> WebRemoteDisplayState.DISABLED
        startError.isNotBlank() -> WebRemoteDisplayState.ERROR
        isWebRemoteUrlOnline(url) -> WebRemoteDisplayState.ONLINE
        else -> WebRemoteDisplayState.OFFLINE
    }

    internal fun shouldDismissNestedConfirmForState(state: WebRemoteDisplayState): Boolean =
        state == WebRemoteDisplayState.DISABLED || state == WebRemoteDisplayState.ERROR

    internal fun shouldTransferFocusBeforeHiding(wasFocused: Boolean, targetVisible: Boolean): Boolean =
        wasFocused && !targetVisible

    internal fun invokeSettingsOpenerSafely(opener: () -> Boolean): Boolean = try { opener() } catch (e: Exception) {
        try { Log.w(TAG, "Settings opener failed", e) } catch (_: Throwable) {}; false
    }

    internal fun buildWebRemoteQrPayload(enabled: Boolean, url: String, startError: String, pin: String): String? {
        if (classifyWebRemoteDisplayState(enabled, url, startError) != WebRemoteDisplayState.ONLINE) return null
        val cleanUrl = sanitizeWebRemoteDisplayUrl(url)
        if (cleanUrl.isEmpty() || (pin.isNotBlank() && cleanUrl.contains(pin))) return null
        if (cleanUrl.toByteArray(Charsets.UTF_8).size > MiniQr.MAX_UTF8_BYTES) return null
        return if (MiniQr.encodeOrNull(cleanUrl) != null) cleanUrl else null
    }

    internal fun buildWebRemoteDetailsText(url: String, ssid: String, isOnline: Boolean): String =
        buildWebRemoteDetailsText(url, ssid, isOnline, qrRendered = isOnline)

    internal fun buildWebRemoteDetailsText(url: String, ssid: String, isOnline: Boolean, qrRendered: Boolean): String = buildString {
        val cleanUrl = if (isOnline) sanitizeWebRemoteDisplayUrl(url) else ""
        if (cleanUrl.isNotEmpty()) {
            append("Адрес: ").append(cleanUrl)
            if (ssid.isNotBlank()) append("\nWi-Fi: ").append(ssid)
            append("\nТелефон/ПК и ТВ должны быть в одной сети Wi-Fi / LAN.")
            append(if (qrRendered) "\nОтсканируйте QR или откройте адрес (PIN вводится вручную)." else "\nОткройте адрес в браузере (PIN вводится вручную).")
        } else {
            append("Подключите ТВ к Wi-Fi или Ethernet, чтобы получить адрес.")
            append("\nТелефон/ПК и ТВ должны быть в одной сети Wi-Fi / LAN.")
        }
    }

    internal fun webRemoteRebinderCountForTest(): Int = synchronized(webRemoteLock) {
        var n = 0; for (k in webRemoteRebinders.keys) if (k != null) n++; n
    }
    internal fun registerWebRemoteRebinder(dialog: Dialog, rebinder: (Boolean, String, String, String, String) -> Boolean) {
        synchronized(webRemoteLock) { webRemoteRebinders[dialog] = rebinder }
    }
    internal fun unregisterWebRemoteRebinder(dialog: Dialog) { synchronized(webRemoteLock) { webRemoteRebinders.remove(dialog) } }
    private fun lookupWebRemoteRebinder(dialog: Dialog): ((Boolean, String, String, String, String) -> Boolean)? =
        synchronized(webRemoteLock) { webRemoteRebinders[dialog] }
    private fun isDialogShowingForUpdate(dialog: Dialog): Boolean =
        try { dialog.isShowing } catch (e: RuntimeException) { e.message == "Stub!" } catch (_: Throwable) { false }
    private fun isOnMainThread(): Boolean =
        isMainThreadCheck?.invoke() ?: try { Looper.myLooper() === Looper.getMainLooper() } catch (e: RuntimeException) { e.message == "Stub!" } catch (_: Throwable) { true }
    private fun postToMainThread(r: Runnable): Boolean = mainThreadPoster?.invoke(r) ?: try {
        (mainHandler ?: Handler(Looper.getMainLooper()).also { mainHandler = it }).post(r)
    } catch (_: Throwable) { false }

    fun updateWebRemoteInfo(
        dialog: Dialog?, enabled: Boolean, url: String, pin: String, ssid: String = "", startError: String = ""
    ): Boolean {
        if (dialog == null) return false
        val rebinder = lookupWebRemoteRebinder(dialog) ?: return false
        if (isOnMainThread()) return if (isDialogShowingForUpdate(dialog)) rebinder(enabled, url, pin, ssid, startError) else false
        val dlgRef = WeakReference(dialog)
        return postToMainThread(Runnable {
            val d = dlgRef.get() ?: return@Runnable
            if (isDialogShowingForUpdate(d)) lookupWebRemoteRebinder(d)?.invoke(enabled, url, pin, ssid, startError)
        })
    }

    private fun addDialogHeader(ctx: Context, title: String, titleSp: Float, radiusDp: Int, contentW: Int): LinearLayout =
        TvDialogs.createCard(ctx, padH = 26, padV = 20, radiusDp = radiusDp).apply {
            addView(TvDialogs.createTitleView(ctx, title, titleSp, 10, contentW))
            addView(TvDialogs.createDivider(ctx, contentW, bottomDp = 12))
        }

    fun showCityPicker(
        ctx: Context, presets: List<CityPreset>, currentCity: String, onPick: (CityPreset) -> Unit,
        onSearchPrompt: () -> Unit, onDisable: () -> Unit, onDismiss: () -> Unit
    ): Dialog {
        val contentW = TvDialogs.contentWidthPx(ctx, 500, 26); var acted = false
        val dialog = TvDialogs.createDialog(ctx, onDismiss, onBeforeDismiss = { acted = true })
        val card = addDialogHeader(ctx, "Город погоды (сейчас: ${currentCity.ifBlank { "Выключено" }})", 20.5f, 20, contentW)
        val listBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val searchRow = TvDialogs.createActionRowPx(ctx, "Найти другой город…", contentW, 17f, 18, 11, UiVectorIcons.DialogGlyph.SEARCH, TvDialogs.TINT_MINT) {
            if (acted) return@createActionRowPx; acted = true; TvDialogs.safeDismiss(dialog); onSearchPrompt()
        }
        listBox.addView(searchRow)
        for (city in presets) {
            val label = if (city.region.isNotEmpty()) "${city.name}  ·  ${city.region}" else city.name
            listBox.addView(TvDialogs.createActionRowPx(ctx, label, contentW, 17f, 18, 11, UiVectorIcons.DialogGlyph.PIN_LOC, TvDialogs.TINT_WHITE) {
                if (acted) return@createActionRowPx; acted = true; TvDialogs.safeDismiss(dialog); onPick(city)
            })
        }
        listBox.addView(TvDialogs.createActionRowPx(ctx, "Отключить погоду", contentW, 17f, 18, 11, UiVectorIcons.DialogGlyph.HIDE, TvDialogs.TINT_CORAL) {
            if (acted) return@createActionRowPx; acted = true; TvDialogs.safeDismiss(dialog); onDisable()
        })
        TvDialogs.trimLastBottomMargin(listBox); card.addView(TvDialogs.wrapMaxHeightScroll(ctx, listBox, reservedDp = 120))
        dialog.setContentView(card); TvDialogs.safeShow(ctx, dialog, searchRow, onShowFailed = { acted = true })
        return dialog
    }

    fun showSleepTimerPicker(
        ctx: Context, current: SleepTimerState, hdmiOffEnabled: Boolean, bridgeAvailable: Boolean = true,
        onPickMinutes: (Int) -> Unit, onSnooze15: (() -> Unit)? = null, onToggleHdmiOff: () -> Unit, onDismiss: () -> Unit,
        exactAlarmNotice: String = "", onOpenExactAlarmSettings: (() -> Boolean)? = null
    ): Dialog {
        val contentW = TvDialogs.contentWidthPx(ctx, 460, 26)
        var dismissed = false; var acted = false
        val dialog = TvDialogs.createDialog(ctx, onDismiss, onBeforeDismiss = { dismissed = true; acted = true })
        val approx = if (exactAlarmNotice.isNotBlank()) "~" else ""
        val card = addDialogHeader(ctx, if (current.active) "Таймер сна · осталось $approx${current.badgeText}" else "Таймер сна", 21f, 20, contentW)
        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        var focusTarget: TextView? = null
        if (exactAlarmNotice.isNotBlank()) {
            body.addView(infoBox(ctx, "Точность будильника", exactAlarmNotice, contentW, TvDialogs.TINT_AMBER))
            if (onOpenExactAlarmSettings != null) {
                val exactHint = subtitleView(ctx, "Настройка «Точные будильники» недоступна на этом ТВ — используется приближённый таймер.", contentW, 8).apply { setTextColor(TvDialogs.TINT_AMBER); visibility = View.GONE }
                body.addView(exactHint)
                body.addView(TvDialogs.createActionRowPx(ctx, "Настройки «Точные будильники»", contentW, 16f, 18, 11, UiVectorIcons.DialogGlyph.GEAR, TvDialogs.TINT_AMBER) {
                    if (acted) return@createActionRowPx
                    acted = true
                    if (invokeSettingsOpenerSafely(onOpenExactAlarmSettings)) TvDialogs.safeDismiss(dialog)
                    else if (!dismissed) { acted = false; exactHint.visibility = View.VISIBLE }
                })
            }
        }
        if (current.active) {
            body.addView(subtitleView(ctx, "✓ Активен · сработает через $approx${current.badgeText}", contentW, 8))
            if (onSnooze15 != null) {
                val snoozeRow = TvDialogs.createActionRowPx(ctx, "+15 минут к текущему таймеру", contentW, 17.5f, 18, 11, UiVectorIcons.DialogGlyph.CLOCK, TvDialogs.TINT_MINT) {
                    if (acted) return@createActionRowPx; acted = true; TvDialogs.safeDismiss(dialog); onSnooze15()
                }
                focusTarget = snoozeRow; body.addView(snoozeRow)
            }
            body.addView(TvDialogs.createActionRowPx(ctx, "Выключить таймер", contentW, 17.5f, 18, 11, UiVectorIcons.DialogGlyph.STOP, TvDialogs.TINT_CORAL) {
                if (acted) return@createActionRowPx; acted = true; TvDialogs.safeDismiss(dialog); onPickMinutes(0)
            })
        }
        for (min in intArrayOf(15, 30, 45, 60, 90)) {
            val row = TvDialogs.createActionRowPx(ctx, "$min минут", contentW, 17.5f, 18, 11, UiVectorIcons.DialogGlyph.MOON, TvDialogs.TINT_AMBER) {
                if (acted) return@createActionRowPx; acted = true; TvDialogs.safeDismiss(dialog); onPickMinutes(min)
            }
            if (focusTarget == null && min == 30) focusTarget = row; body.addView(row)
        }
        if (bridgeAvailable) {
            body.addView(TvDialogs.createActionRowPx(ctx, if (hdmiOffEnabled) "Выключать экран по HDMI: Вкл" else "Выключать экран по HDMI: Выкл", contentW, 16f, 18, 11, UiVectorIcons.DialogGlyph.GEAR, TvDialogs.TINT_WHITE) {
                if (acted) return@createActionRowPx; acted = true; TvDialogs.safeDismiss(dialog); onToggleHdmiOff()
            })
        } else body.addView(subtitleView(ctx, "При срабатывании: пауза воспроизведения и чёрный экран", contentW, 0))
        TvDialogs.trimLastBottomMargin(body); card.addView(TvDialogs.wrapMaxHeightScroll(ctx, body, reservedDp = 120))
        dialog.setContentView(card); TvDialogs.safeShow(ctx, dialog, focusTarget, onShowFailed = { dismissed = true; acted = true })
        return dialog
    }

    fun showWebRemoteInfo(
        ctx: Context, enabled: Boolean, url: String, pin: String, ssid: String = "", startError: String = "",
        onToggleEnabled: () -> Unit, onRotatePin: () -> Unit, onDismiss: () -> Unit,
        onOpenWifiSettings: (() -> Unit)? = null
    ): Dialog {
        val contentW = TvDialogs.contentWidthPx(ctx, 540, 26)
        val nestedConfirm = TvDialogs.NestedConfirmSlot<Dialog> { TvDialogs.safeDismiss(it) }
        var acted = false
        lateinit var dialog: Dialog
        dialog = TvDialogs.createDialog(ctx, onDismiss = onDismiss, onBeforeDismiss = {
            acted = true; nestedConfirm.onParentDismiss(); unregisterWebRemoteRebinder(dialog)
        })
        val card = addDialogHeader(ctx, "LAN Web-пульт (Телефон / ПК)", 21f, 22, contentW)

        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val infoSlot = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; isFocusable = true; background = buildFocusableInfoBg(ctx)
            layoutParams = LinearLayout.LayoutParams(contentW, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = TvDialogs.dp(ctx, 12) }
        }
        body.addView(infoSlot)

        val wifiRow: TextView? = onOpenWifiSettings?.let { openWifi ->
            TvDialogs.createActionRowPx(ctx, "Настройки Wi-Fi Android", contentW, 17.5f, 18, 11, UiVectorIcons.DialogGlyph.WIFI, TvDialogs.TINT_MINT) {
                if (acted) return@createActionRowPx
                acted = true; TvDialogs.safeDismiss(dialog); openWifi()
            }.also { body.addView(it) }
        }
        val closeRow = TvDialogs.createActionRowPx(ctx, "Закрыть", contentW, 17.5f, 18, 11, UiVectorIcons.DialogGlyph.CLOSE, TvDialogs.TINT_WHITE) {
            if (acted) return@createActionRowPx
            acted = true; TvDialogs.safeDismiss(dialog)
        }
        body.addView(closeRow)
        val toggleRow = TvDialogs.createActionRowPx(
            ctx, if (enabled) "Выключить Web-пульт" else "Включить Web-пульт", contentW, 17.5f, 18, 11,
            if (enabled) UiVectorIcons.DialogGlyph.STOP else UiVectorIcons.DialogGlyph.PLAY,
            if (enabled) TvDialogs.TINT_CORAL else TvDialogs.TINT_MINT
        ) {
            if (acted) return@createActionRowPx
            acted = true; TvDialogs.safeDismiss(dialog); onToggleEnabled()
        }
        body.addView(toggleRow)
        val rotatePinRow = TvDialogs.createActionRowPx(ctx, "Сменить PIN", contentW, 17.5f, 18, 11, UiVectorIcons.DialogGlyph.KEY, TvDialogs.TINT_AMBER) {
            if (acted) return@createActionRowPx
            nestedConfirm.open { onChildDismiss ->
                var confirmDlg: Dialog? = null
                confirmDlg = TvDialogs.showConfirm(
                    ctx = ctx, title = "Сменить PIN Web-пульта?",
                    message = "Старые сессии телефонов и ПК будут сброшены. Потребуется ввести новый 6-значный PIN.", confirmLabel = "Сменить PIN",
                    onConfirm = {
                        if (acted || !nestedConfirm.canConfirm(confirmDlg)) return@showConfirm
                        acted = true; TvDialogs.safeDismiss(dialog); onRotatePin()
                    },
                    onDismiss = onChildDismiss
                ); confirmDlg
            }
        }
        body.addView(rotatePinRow)
        TvDialogs.trimLastBottomMargin(body)

        val scrollView = TvDialogs.wrapMaxHeightScroll(ctx, body, reservedDp = 120)
        val bindFn: (Boolean, String, String, String, String) -> Boolean = { en, u, p, s, err ->
            if (acted) false else {
                val st = classifyWebRemoteDisplayState(en, u, err)
                if (shouldDismissNestedConfirmForState(st)) nestedConfirm.dismissActive()
                infoSlot.removeAllViews()
                val inner = when (st) {
                    WebRemoteDisplayState.ERROR -> infoBox(ctx, "Ошибка запуска сервера", "$err\nВыключите и снова включите Web-пульт или измените порт в бэкапе.", contentW, TvDialogs.TINT_CORAL)
                    WebRemoteDisplayState.ONLINE, WebRemoteDisplayState.OFFLINE -> buildWebRemoteConnectBox(ctx, en, u, p, s, err, contentW)
                    WebRemoteDisplayState.DISABLED -> infoBox(ctx, "Подключение", "Сервер Web-пульта выключен (0% ресурсов).", contentW)
                }.apply { background = null; layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
                infoSlot.addView(inner)
                setRowVisiblePreservingFocus(wifiRow, st == WebRemoteDisplayState.OFFLINE, closeRow)
                TvDialogs.updateActionRow(
                    ctx, toggleRow, if (en) "Выключить Web-пульт" else "Включить Web-пульт",
                    if (en) UiVectorIcons.DialogGlyph.STOP else UiVectorIcons.DialogGlyph.PLAY,
                    if (en) TvDialogs.TINT_CORAL else TvDialogs.TINT_MINT
                )
                setRowVisiblePreservingFocus(rotatePinRow, en, toggleRow)
                scrollView.scrollTo(0, 0); true
            }
        }
        bindFn(enabled, url, pin, ssid, startError)
        card.tag = bindFn; val fnRef = WeakReference(bindFn)

        card.addView(scrollView); dialog.setContentView(card)
        val initialFocus: View = if (resolveInfoDialogInitialFocus(true) == InfoDialogInitialFocus.TOP_INFO_CARD) infoSlot else closeRow
        dialog.setOnShowListener { scrollView.scrollTo(0, 0); scrollView.post { scrollView.scrollTo(0, 0) } }
        TvDialogs.safeShow(ctx, dialog, initialFocus, onShowFailed = { acted = true; nestedConfirm.onParentDismiss(); unregisterWebRemoteRebinder(dialog) })
        if (!acted) registerWebRemoteRebinder(dialog) { en, u, p, s, err -> fnRef.get()?.invoke(en, u, p, s, err) ?: false }
        scrollView.scrollTo(0, 0)
        return dialog
    }

    fun showNotificationAccessInfo(
        ctx: Context, granted: Boolean, adbCommand: String, onOpenSettings: () -> Boolean, onDismiss: () -> Unit
    ): Dialog {
        val contentW = TvDialogs.contentWidthPx(ctx, 560, 26)
        var dismissed = false; var acted = false
        val dialog = TvDialogs.createDialog(ctx, onDismiss, onBeforeDismiss = { dismissed = true; acted = true })
        val card = addDialogHeader(ctx, "Виджет «Сейчас играет»", 21f, 22, contentW)

        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val detail = if (granted) {
            "Доступ к медиасессиям выдан.\nВиджет автоматически появляется на главном экране при воспроизведении."
        } else {
            "Требуется системный доступ к уведомлениям (0% нагрузки в простое).\n\n1. Попробуйте открыть системные настройки ниже.\n2. Если экран недоступен на этой прошивке, выполните с ПК через ADB:\n$adbCommand"
        }
        val infoCard = infoBox(ctx, if (granted) "Статус" else "Как включить", detail, contentW).apply {
            isFocusable = true; background = buildFocusableInfoBg(ctx)
        }
        val statusHint = subtitleView(ctx, "Системный экран недоступен на этом Android TV — выполните команду ADB выше.", contentW, 10).apply {
            setTextColor(TvDialogs.TINT_AMBER); visibility = View.GONE
        }
        body.addView(infoCard); body.addView(statusHint)
        var firstAction: TextView? = null
        if (!granted) {
            val openRow = TvDialogs.createActionRowPx(ctx, "Открыть настройки доступа к уведомлениям", contentW, 17f, 18, 11, UiVectorIcons.DialogGlyph.GEAR, TvDialogs.TINT_MINT) {
                if (acted) return@createActionRowPx
                acted = true
                if (invokeSettingsOpenerSafely(onOpenSettings)) TvDialogs.safeDismiss(dialog)
                else if (!dismissed) { acted = false; statusHint.visibility = View.VISIBLE }
            }
            firstAction = openRow; body.addView(openRow)
        }
        val closeRow = TvDialogs.createActionRowPx(ctx, "Закрыть", contentW, 17.5f, 18, 11, UiVectorIcons.DialogGlyph.CLOSE, TvDialogs.TINT_WHITE) {
            if (acted) return@createActionRowPx
            acted = true; TvDialogs.safeDismiss(dialog)
        }
        if (firstAction == null) firstAction = closeRow
        body.addView(closeRow)
        TvDialogs.trimLastBottomMargin(body)

        val scrollView = TvDialogs.wrapMaxHeightScroll(ctx, body, reservedDp = 120)
        card.addView(scrollView)
        dialog.setContentView(card)
        val initialFocus: View = when (resolveInfoDialogInitialFocus(true)) {
            InfoDialogInitialFocus.TOP_INFO_CARD -> infoCard
            InfoDialogInitialFocus.PRIMARY_ACTION -> firstAction
        }
        dialog.setOnShowListener { scrollView.scrollTo(0, 0); scrollView.post { scrollView.scrollTo(0, 0) } }
        TvDialogs.safeShow(ctx, dialog, initialFocus, onShowFailed = { dismissed = true; acted = true })
        scrollView.scrollTo(0, 0)
        return dialog
    }

    fun showChoiceList(ctx: Context, title: String, items: List<Pair<String, String>>, onPick: (String) -> Unit, onDismiss: () -> Unit): Dialog {
        val contentW = TvDialogs.contentWidthPx(ctx, 500, 26); var acted = false
        val dialog = TvDialogs.createDialog(ctx, onDismiss, onBeforeDismiss = { acted = true })
        val card = addDialogHeader(ctx, title, 20.5f, 20, contentW)
        val listBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }; var first: TextView? = null
        if (items.isEmpty()) {
            listBox.addView(subtitleView(ctx, "Список пуст", contentW, 12))
            first = TvDialogs.createActionRowPx(ctx, "Закрыть", contentW, 17.5f, 18, 11, UiVectorIcons.DialogGlyph.CLOSE, TvDialogs.TINT_WHITE) {
                if (acted) return@createActionRowPx; acted = true; TvDialogs.safeDismiss(dialog)
            }.also { listBox.addView(it) }
        } else {
            for ((key, label) in items) {
                val row = TvDialogs.createActionRowPx(ctx, label, contentW, 17f, 18, 11) {
                    if (acted) return@createActionRowPx; acted = true; TvDialogs.safeDismiss(dialog); onPick(key)
                }
                if (first == null) first = row; listBox.addView(row)
            }
        }
        TvDialogs.trimLastBottomMargin(listBox); card.addView(TvDialogs.wrapMaxHeightScroll(ctx, listBox, reservedDp = 120))
        dialog.setContentView(card); TvDialogs.safeShow(ctx, dialog, first, onShowFailed = { acted = true })
        return dialog
    }

    fun showTextInput(
        ctx: Context, title: String, hint: String, initialValue: String, onSubmit: (String) -> Unit, onDismiss: () -> Unit
    ): Dialog {
        val contentW = TvDialogs.contentWidthPx(ctx, 480, 26); var acted = false
        val dialog = TvDialogs.createDialog(ctx, onDismiss, onBeforeDismiss = { acted = true })
        val card = addDialogHeader(ctx, title, 20.5f, 20, contentW)
        lateinit var input: EditText
        fun submitNow() { if (acted) return; acted = true; val value = input.text?.toString()?.trim().orEmpty(); TvDialogs.safeDismiss(dialog); onSubmit(value) }
        input = EditText(ctx).apply {
            filters = arrayOf(InputFilter.LengthFilter(MAX_TEXT_INPUT_LEN))
            setText(initialValue.take(MAX_TEXT_INPUT_LEN)); setSelection(text?.length ?: 0)
            this.hint = hint; setTextColor(Color.WHITE); setHintTextColor(UiDesignSpec.DIALOG_SECONDARY_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17.5f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI; setSingleLine(true)
            setPadding(TvDialogs.dp(ctx, 16), TvDialogs.dp(ctx, 12), TvDialogs.dp(ctx, 16), TvDialogs.dp(ctx, 12))
            background = buildInputSelector(ctx)
            layoutParams = LinearLayout.LayoutParams(contentW, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = TvDialogs.dp(ctx, 14) }
            setOnEditorActionListener { _, actionId, event ->
                when (evaluateEditorAction(actionId, event != null, event?.action ?: -1, event?.keyCode ?: 0, event?.isCanceled == true)) {
                    EditorActionDecision.SUBMIT -> { submitNow(); true }
                    EditorActionDecision.CONSUME_ONLY -> true
                    EditorActionDecision.IGNORE -> false
                }
            }
        }
        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        body.addView(input)
        body.addView(TvDialogs.createActionRowPx(ctx, "Сохранить", contentW, 17.5f, 18, 11, UiVectorIcons.DialogGlyph.CHECK, TvDialogs.TINT_MINT) { submitNow() })
        body.addView(TvDialogs.createActionRowPx(ctx, "Отмена", contentW, 17.5f, 18, 11, UiVectorIcons.DialogGlyph.CLOSE, TvDialogs.TINT_WHITE) {
            if (acted) return@createActionRowPx; acted = true; TvDialogs.safeDismiss(dialog)
        })
        TvDialogs.trimLastBottomMargin(body); card.addView(TvDialogs.wrapMaxHeightScroll(ctx, body, reservedDp = 120))
        dialog.setContentView(card); TvDialogs.safeShow(ctx, dialog, input, onShowFailed = { acted = true })
        return dialog
    }

    // ------------------------------------------------------------ Shared Helper Views

    internal fun createInfoContainer(ctx: Context, heading: String, widthPx: Int, headingColor: Int = TvDialogs.TINT_MINT): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(TvDialogs.dp(ctx, 16), TvDialogs.dp(ctx, 12), TvDialogs.dp(ctx, 16), TvDialogs.dp(ctx, 12))
            background = GradientDrawable().apply {
                setColor(0xFF141C28.toInt()); cornerRadius = TvDialogs.dp(ctx, 14).toFloat()
                setStroke(TvDialogs.dp(ctx, 1).coerceAtLeast(1), 0x2AFFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = TvDialogs.dp(ctx, 12) }
            addView(TextView(ctx).apply {
                text = heading.uppercase(LOCALE_RU); setTextColor(headingColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f); letterSpacing = 0.06f; setPadding(0, 0, 0, TvDialogs.dp(ctx, 6))
            })
        }

    internal fun buildFocusableInfoBg(ctx: Context): StateListDrawable {
        val rad = TvDialogs.dp(ctx, 14).toFloat()
        val focused = GradientDrawable().apply { setColor(0xFF182436.toInt()); cornerRadius = rad; setStroke(TvDialogs.dp(ctx, 2).coerceAtLeast(2), 0xB8FFFFFF.toInt()) }
        val idle = GradientDrawable().apply { setColor(0xFF141C28.toInt()); cornerRadius = rad; setStroke(TvDialogs.dp(ctx, 1).coerceAtLeast(1), 0x2AFFFFFF) }
        return StateListDrawable().apply { addState(intArrayOf(android.R.attr.state_focused), focused); addState(IntArray(0), idle) }
    }

    internal fun subtitleView(ctx: Context, text: String, widthPx: Int, bottomDp: Int): TextView =
        TextView(ctx).apply {
            this.text = text; setTextColor(UiDesignSpec.DIALOG_SECONDARY_TEXT); setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            layoutParams = LinearLayout.LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = TvDialogs.dp(ctx, bottomDp) }
            setPadding(TvDialogs.dp(ctx, 4), 0, TvDialogs.dp(ctx, 4), 0)
        }

    private fun setRowVisiblePreservingFocus(row: View?, visible: Boolean, fallbackFocus: View) {
        if (row == null) return
        if (shouldTransferFocusBeforeHiding(row.hasFocus(), visible)) fallbackFocus.requestFocus()
        row.visibility = if (visible) View.VISIBLE else View.GONE
    }

    internal class ConnectBoxLayout(val stackVertically: Boolean, val qrPx: Int, val gapPx: Int, val infoMinWidthPx: Int)

    internal fun computeWebRemoteConnectLayout(
        contentWidthPx: Int, innerPadHPx: Int, desiredQrPx: Int, gapPx: Int, minInfoWidthPx: Int, minQrPx: Int
    ): ConnectBoxLayout {
        val safePad = innerPadHPx.coerceAtLeast(0).toLong()
        val innerW = (contentWidthPx.coerceAtLeast(0).toLong() - safePad * 2L).coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val safeDesiredQr = desiredQrPx.coerceAtLeast(0)
        val safeMinInfo = minInfoWidthPx.coerceAtLeast(1); val safeMinQr = minQrPx.coerceAtLeast(1); val safeGap = gapPx.coerceAtLeast(0)
        val maxHorizQr = innerW.toLong() - safeMinInfo.toLong() - safeGap.toLong()
        return if (maxHorizQr >= safeMinQr.toLong()) {
            val qr = if (safeDesiredQr == 0) 0 else safeDesiredQr.coerceIn(safeMinQr, maxHorizQr.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            ConnectBoxLayout(false, qr, safeGap, safeMinInfo)
        } else {
            val qr = if (safeDesiredQr == 0) 0 else safeDesiredQr.coerceAtMost(innerW).coerceAtLeast(minOf(safeMinQr, innerW))
            ConnectBoxLayout(true, qr, safeGap, innerW)
        }
    }

    private fun buildWebRemoteConnectBox(
        ctx: Context, enabled: Boolean, url: String, pin: String, ssid: String, startError: String, widthPx: Int
    ): LinearLayout = createInfoContainer(ctx, "Подключение", widthPx).apply {
        val isOnline = classifyWebRemoteDisplayState(enabled, url, startError) == WebRemoteDisplayState.ONLINE
        val qrPayload = buildWebRemoteQrPayload(enabled, url, startError, pin)
        val box = computeWebRemoteConnectLayout(widthPx, TvDialogs.dp(ctx, 16), TvDialogs.dp(ctx, 148), TvDialogs.dp(ctx, 16), TvDialogs.dp(ctx, 180), TvDialogs.dp(ctx, 96))
        val row = LinearLayout(ctx).apply {
            orientation = if (box.stackVertically) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = if (box.stackVertically) Gravity.CENTER_HORIZONTAL else Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        var qrRendered = false
        if (qrPayload != null && box.qrPx > 0) {
            val qrView = QrCodeView(ctx)
            if (qrView.setPayload(qrPayload)) {
                qrRendered = true
                qrView.layoutParams = LinearLayout.LayoutParams(box.qrPx, box.qrPx).apply { if (box.stackVertically) bottomMargin = box.gapPx else rightMargin = box.gapPx }
                row.addView(qrView)
            }
        }
        val infoCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; minimumWidth = box.infoMinWidthPx
            layoutParams = if (box.stackVertically) LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            else LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        infoCol.addView(TextView(ctx).apply { text = "PIN"; setTextColor(TvDialogs.TINT_AMBER); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f); letterSpacing = 0.12f })
        val formattedPin = if (pin.length == 6) "${pin.substring(0, 3)} ${pin.substring(3)}" else pin.ifEmpty { "—" }
        infoCol.addView(TextView(ctx).apply {
            text = formattedPin; typeface = Typeface.MONOSPACE; setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f); letterSpacing = 0.08f; setPadding(0, TvDialogs.dp(ctx, 2), 0, TvDialogs.dp(ctx, 8))
        })
        infoCol.addView(TextView(ctx).apply { text = buildWebRemoteDetailsText(url, ssid, isOnline, qrRendered); setTextColor(0xDCFFFFFF.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f) })
        row.addView(infoCol); addView(row)
    }

    private fun infoBox(ctx: Context, heading: String, body: String, widthPx: Int, headingColor: Int = TvDialogs.TINT_MINT): LinearLayout =
        createInfoContainer(ctx, heading, widthPx, headingColor).apply {
            addView(TextView(ctx).apply { text = body; setTextColor(0xEBFFFFFF.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f) })
        }

    private fun buildInputSelector(ctx: Context): StateListDrawable {
        val rad = TvDialogs.dp(ctx, 12).toFloat()
        val focused = GradientDrawable().apply { setColor(0xFF223044.toInt()); cornerRadius = rad; setStroke(TvDialogs.dp(ctx, 2).coerceAtLeast(2), Color.WHITE) }
        val idle = GradientDrawable().apply { setColor(UiDesignSpec.DIALOG_INPUT_BG); cornerRadius = rad; setStroke(TvDialogs.dp(ctx, 1).coerceAtLeast(1), 0x667FD8A0) }
        return StateListDrawable().apply { addState(intArrayOf(android.R.attr.state_focused), focused); addState(IntArray(0), idle) }
    }
}
