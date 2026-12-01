package com.will.ambienthome.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.will.ambienthome.model.CityPreset
import com.will.ambienthome.model.DailyForecast
import com.will.ambienthome.model.HourlyForecast
import com.will.ambienthome.model.MiniQr
import com.will.ambienthome.model.SleepTimerState
import com.will.ambienthome.model.WeatherSnapshot
import java.util.Locale

/**
 * Feature modal dialogs for Ambient Home 3.0.2:
 * Structured 24h/3-day Weather Forecast, City Picker, Sleep Timer, LAN Web Remote,
 * NotificationListener Access, Choice List, and Focus-Reactive Text Input.
 * All widths & heights clamped via UiDesignSpec, zero raw emoji, single-shot click guard, safeShow().
 */
object FeatureDialogs {

    private val LOCALE_RU: Locale = Locale.forLanguageTag("ru")

    fun showWeatherForecast(
        ctx: Context,
        snap: WeatherSnapshot,
        onRefresh: () -> Unit,
        onChangeCity: () -> Unit,
        onDismiss: () -> Unit
    ): Dialog {
        val padH = 26
        val contentW = TvDialogs.contentWidthPx(ctx, 540, padH)
        val dialog = TvDialogs.createDialog(ctx, onDismiss)
        val card = TvDialogs.createCard(ctx, padH = padH, padV = 20, radiusDp = 22)
        card.addView(TvDialogs.createTitleView(ctx, "${snap.cityName}  ·  ${snap.pillTempText}  ${snap.condition}", 22f, 4, contentW))
        card.addView(subtitleView(ctx, "Ощущается ${formatTemp(snap.feelsLikeC)}  ·  Ветер ${snap.windKmh} км/ч", contentW, 10))
        card.addView(TvDialogs.createDivider(ctx, contentW, bottomDp = 12))

        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        if (snap.hourly.isNotEmpty()) {
            body.addView(buildHourlyStripBox(ctx, snap.hourly, contentW))
        }
        if (snap.daily.isNotEmpty()) {
            body.addView(buildDailyRowsBox(ctx, snap.daily, contentW))
        }

        var acted = false
        val refreshRow = TvDialogs.createActionRowPx(
            ctx, "Обновить прогноз сейчас", contentW, 17.5f, 18, 11,
            UiVectorIcons.DialogGlyph.REFRESH, TvDialogs.TINT_MINT
        ) {
            if (acted) return@createActionRowPx
            acted = true
            TvDialogs.safeDismiss(dialog)
            onRefresh()
        }
        val cityRow = TvDialogs.createActionRowPx(
            ctx, "Сменить город", contentW, 17.5f, 18, 11,
            UiVectorIcons.DialogGlyph.PIN_LOC, TvDialogs.TINT_WHITE
        ) {
            if (acted) return@createActionRowPx
            acted = true
            TvDialogs.safeDismiss(dialog)
            onChangeCity()
        }
        body.addView(refreshRow)
        body.addView(cityRow)
        TvDialogs.trimLastBottomMargin(body)

        card.addView(TvDialogs.wrapMaxHeightScroll(ctx, body, reservedDp = 136))
        dialog.setContentView(card)
        TvDialogs.safeShow(ctx, dialog, refreshRow)
        return dialog
    }

    fun showCityPicker(
        ctx: Context,
        presets: List<CityPreset>,
        currentCity: String,
        onPick: (CityPreset) -> Unit,
        onSearchPrompt: () -> Unit,
        onDisable: () -> Unit,
        onDismiss: () -> Unit
    ): Dialog {
        val padH = 26
        val contentW = TvDialogs.contentWidthPx(ctx, 500, padH)
        val dialog = TvDialogs.createDialog(ctx, onDismiss)
        val card = TvDialogs.createCard(ctx, padH = padH, padV = 20, radiusDp = 20)
        val cur = currentCity.ifBlank { "Выключено" }
        card.addView(TvDialogs.createTitleView(ctx, "Город погоды (сейчас: $cur)", 20.5f, 10, contentW))
        card.addView(TvDialogs.createDivider(ctx, contentW, bottomDp = 12))

        val listBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        var acted = false
        val searchRow = TvDialogs.createActionRowPx(
            ctx, "Найти любой город (Open-Meteo)…", contentW, 17f, 18, 11,
            UiVectorIcons.DialogGlyph.SEARCH, TvDialogs.TINT_MINT
        ) {
            if (acted) return@createActionRowPx
            acted = true
            TvDialogs.safeDismiss(dialog)
            onSearchPrompt()
        }
        listBox.addView(searchRow)
        for (city in presets) {
            val label = if (city.region.isNotEmpty()) "${city.name}  ·  ${city.region}" else city.name
            listBox.addView(TvDialogs.createActionRowPx(
                ctx, label, contentW, 17f, 18, 11,
                UiVectorIcons.DialogGlyph.PIN_LOC, TvDialogs.TINT_WHITE
            ) {
                if (acted) return@createActionRowPx
                acted = true
                TvDialogs.safeDismiss(dialog)
                onPick(city)
            })
        }
        listBox.addView(TvDialogs.createActionRowPx(
            ctx, "Отключить погоду", contentW, 17f, 18, 11,
            UiVectorIcons.DialogGlyph.HIDE, TvDialogs.TINT_CORAL
        ) {
            if (acted) return@createActionRowPx
            acted = true
            TvDialogs.safeDismiss(dialog)
            onDisable()
        })

        TvDialogs.trimLastBottomMargin(listBox)
        card.addView(TvDialogs.wrapMaxHeightScroll(ctx, listBox, reservedDp = 120))
        dialog.setContentView(card)
        TvDialogs.safeShow(ctx, dialog, searchRow)
        return dialog
    }

    fun showSleepTimerPicker(
        ctx: Context,
        current: SleepTimerState,
        hdmiOffEnabled: Boolean,
        bridgeAvailable: Boolean = true,
        onPickMinutes: (Int) -> Unit,
        onToggleHdmiOff: () -> Unit,
        onDismiss: () -> Unit
    ): Dialog {
        val padH = 26
        val contentW = TvDialogs.contentWidthPx(ctx, 460, padH)
        val dialog = TvDialogs.createDialog(ctx, onDismiss)
        val card = TvDialogs.createCard(ctx, padH = padH, padV = 20, radiusDp = 20)
        val header = if (current.active) "Таймер сна (осталось ${current.badgeText})" else "Таймер сна"
        card.addView(TvDialogs.createTitleView(ctx, header, 21f, 10, contentW))
        card.addView(TvDialogs.createDivider(ctx, contentW, bottomDp = 12))

        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        var first: TextView? = null
        var acted = false
        val options = listOf(0 to "Выключить таймер", 15 to "15 минут", 30 to "30 минут", 60 to "60 минут", 90 to "90 минут")
        for ((min, label) in options) {
            val glyph = if (min == 0) UiVectorIcons.DialogGlyph.STOP else UiVectorIcons.DialogGlyph.MOON
            val tint = if (min == 0) TvDialogs.TINT_CORAL else TvDialogs.TINT_AMBER
            val row = TvDialogs.createActionRowPx(ctx, label, contentW, 17.5f, 18, 11, glyph, tint) {
                if (acted) return@createActionRowPx
                acted = true
                TvDialogs.safeDismiss(dialog)
                onPickMinutes(min)
            }
            if (first == null) first = row
            body.addView(row)
        }
        if (bridgeAvailable) {
            val hdmiLabel = if (hdmiOffEnabled) "Режим HDMI-выкл (через root-мост): Вкл" else "Режим HDMI-выкл (через root-мост): Выкл"
            body.addView(TvDialogs.createActionRowPx(
                ctx, hdmiLabel, contentW, 16f, 18, 11,
                UiVectorIcons.DialogGlyph.GEAR, TvDialogs.TINT_WHITE
            ) {
                if (acted) return@createActionRowPx
                acted = true
                TvDialogs.safeDismiss(dialog)
                onToggleHdmiOff()
            })
        } else {
            body.addView(subtitleView(
                ctx,
                "Режим сна: пауза медиа и чёрный экран (HDMI-выкл требует опциональный root-мост)",
                contentW,
                0
            ))
        }
        TvDialogs.trimLastBottomMargin(body)
        card.addView(TvDialogs.wrapMaxHeightScroll(ctx, body, reservedDp = 120))
        dialog.setContentView(card)
        TvDialogs.safeShow(ctx, dialog, first)
        return dialog
    }

    fun showWebRemoteInfo(
        ctx: Context,
        enabled: Boolean,
        url: String,
        pin: String,
        onToggleEnabled: () -> Unit,
        onRotatePin: () -> Unit,
        onDismiss: () -> Unit
    ): Dialog {
        val padH = 26
        val contentW = TvDialogs.contentWidthPx(ctx, 520, padH)
        val dialog = TvDialogs.createDialog(ctx, onDismiss)
        val card = TvDialogs.createCard(ctx, padH = padH, padV = 20, radiusDp = 22)
        card.addView(TvDialogs.createTitleView(ctx, "LAN Web-пульт (Телефон / ПК)", 21f, 10, contentW))
        card.addView(TvDialogs.createDivider(ctx, contentW, bottomDp = 12))

        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        if (enabled) {
            body.addView(buildWebRemoteConnectBox(ctx, url, pin, contentW))
        } else {
            body.addView(infoBox(ctx, "Подключение", "Сервер Web-пульта выключен (0% ресурсов).", contentW))
        }

        var acted = false
        val toggleRow = TvDialogs.createActionRowPx(
            ctx, if (enabled) "Выключить Web-пульт" else "Включить Web-пульт", contentW, 17.5f, 18, 11,
            if (enabled) UiVectorIcons.DialogGlyph.STOP else UiVectorIcons.DialogGlyph.PLAY,
            if (enabled) TvDialogs.TINT_CORAL else TvDialogs.TINT_MINT
        ) {
            if (acted) return@createActionRowPx
            acted = true; TvDialogs.safeDismiss(dialog); onToggleEnabled()
        }
        body.addView(toggleRow)
        if (enabled) {
            body.addView(TvDialogs.createActionRowPx(
                ctx, "Сгенерировать новый PIN", contentW, 17.5f, 18, 11,
                UiVectorIcons.DialogGlyph.KEY, TvDialogs.TINT_AMBER
            ) {
                if (acted) return@createActionRowPx
                acted = true
                TvDialogs.safeDismiss(dialog)
                onRotatePin()
            })
        }
        TvDialogs.trimLastBottomMargin(body)
        card.addView(TvDialogs.wrapMaxHeightScroll(ctx, body, reservedDp = 120))
        dialog.setContentView(card)
        TvDialogs.safeShow(ctx, dialog, toggleRow)
        return dialog
    }

    fun showNotificationAccessInfo(
        ctx: Context,
        granted: Boolean,
        adbCommand: String,
        onOpenSettings: () -> Unit,
        onDismiss: () -> Unit
    ): Dialog {
        val padH = 26
        val contentW = TvDialogs.contentWidthPx(ctx, 560, padH)
        val dialog = TvDialogs.createDialog(ctx, onDismiss)
        val card = TvDialogs.createCard(ctx, padH = padH, padV = 20, radiusDp = 22)
        card.addView(TvDialogs.createTitleView(ctx, "Пилюля «Сейчас играет»", 21f, 10, contentW))
        card.addView(TvDialogs.createDivider(ctx, contentW, bottomDp = 12))

        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val detail = if (granted) {
            "Доступ к медиасессиям (NotificationListener) выдан.\nПилюля автоматически появится на HOME при воспроизведении."
        } else {
            "Требуется разрешение NotificationListener (0% нагрузки в простое).\n\n1. Попробуйте открыть системные настройки ниже.\n2. Если на Android TV нет этого пункта, выполните через ADB:\n$adbCommand"
        }
        body.addView(infoBox(ctx, if (granted) "Статус" else "Как включить", detail, contentW))
        var first: TextView? = null
        var acted = false
        if (!granted) {
            val openRow = TvDialogs.createActionRowPx(
                ctx, "Открыть настройки доступа к уведомлениям", contentW, 17f, 18, 11,
                UiVectorIcons.DialogGlyph.GEAR, TvDialogs.TINT_MINT
            ) {
                if (acted) return@createActionRowPx
                acted = true
                TvDialogs.safeDismiss(dialog)
                onOpenSettings()
            }
            first = openRow
            body.addView(openRow)
        }
        val closeRow = TvDialogs.createActionRowPx(
            ctx, "Закрыть", contentW, 17.5f, 18, 11,
            UiVectorIcons.DialogGlyph.CLOSE, TvDialogs.TINT_WHITE
        ) {
            if (acted) return@createActionRowPx
            acted = true
            TvDialogs.safeDismiss(dialog)
        }
        if (first == null) first = closeRow
        body.addView(closeRow)
        TvDialogs.trimLastBottomMargin(body)

        card.addView(TvDialogs.wrapMaxHeightScroll(ctx, body, reservedDp = 120))
        dialog.setContentView(card)
        TvDialogs.safeShow(ctx, dialog, first)
        return dialog
    }

    fun showChoiceList(
        ctx: Context,
        title: String,
        items: List<Pair<String, String>>,
        onPick: (String) -> Unit,
        onDismiss: () -> Unit
    ): Dialog {
        val padH = 26
        val contentW = TvDialogs.contentWidthPx(ctx, 500, padH)
        val dialog = TvDialogs.createDialog(ctx, onDismiss)
        val card = TvDialogs.createCard(ctx, padH = padH, padV = 20, radiusDp = 20)
        card.addView(TvDialogs.createTitleView(ctx, title, 20.5f, 10, contentW))
        card.addView(TvDialogs.createDivider(ctx, contentW, bottomDp = 12))

        val listBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        var first: TextView? = null
        var acted = false
        if (items.isEmpty()) {
            listBox.addView(subtitleView(ctx, "Список пуст", contentW, 12))
            val closeRow = TvDialogs.createActionRowPx(
                ctx, "Закрыть", contentW, 17.5f, 18, 11,
                UiVectorIcons.DialogGlyph.CLOSE, TvDialogs.TINT_WHITE
            ) { TvDialogs.safeDismiss(dialog) }
            first = closeRow
            listBox.addView(closeRow)
        } else {
            for ((key, label) in items) {
                val row = TvDialogs.createActionRowPx(ctx, label, contentW, 17f, 18, 11) {
                    if (acted) return@createActionRowPx
                    acted = true
                    TvDialogs.safeDismiss(dialog)
                    onPick(key)
                }
                if (first == null) first = row
                listBox.addView(row)
            }
        }
        TvDialogs.trimLastBottomMargin(listBox)
        card.addView(TvDialogs.wrapMaxHeightScroll(ctx, listBox, reservedDp = 120))
        dialog.setContentView(card)
        TvDialogs.safeShow(ctx, dialog, first)
        return dialog
    }

    fun showTextInput(
        ctx: Context,
        title: String,
        hint: String,
        initialValue: String,
        onSubmit: (String) -> Unit,
        onDismiss: () -> Unit
    ): Dialog {
        val padH = 26
        val contentW = TvDialogs.contentWidthPx(ctx, 480, padH)
        val dialog = TvDialogs.createDialog(ctx, onDismiss)
        val card = TvDialogs.createCard(ctx, padH = padH, padV = 20, radiusDp = 20)
        card.addView(TvDialogs.createTitleView(ctx, title, 20.5f, 10, contentW))
        card.addView(TvDialogs.createDivider(ctx, contentW, bottomDp = 12))

        var acted = false
        lateinit var input: EditText
        fun submitNow() {
            if (acted) return
            acted = true
            val value = input.text?.toString()?.trim().orEmpty()
            TvDialogs.safeDismiss(dialog)
            onSubmit(value)
        }

        input = EditText(ctx).apply {
            setText(initialValue)
            this.hint = hint
            setTextColor(Color.WHITE)
            setHintTextColor(UiDesignSpec.DIALOG_SECONDARY_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17.5f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_DONE
            setSingleLine(true)
            setPadding(TvDialogs.dp(ctx, 16), TvDialogs.dp(ctx, 12), TvDialogs.dp(ctx, 16), TvDialogs.dp(ctx, 12))
            background = buildInputSelector(ctx)
            layoutParams = LinearLayout.LayoutParams(contentW, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = TvDialogs.dp(ctx, 14)
            }
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_DONE ||
                    actionId == EditorInfo.IME_ACTION_GO ||
                    (actionId == EditorInfo.IME_NULL && event?.action == KeyEvent.ACTION_UP)
                ) {
                    submitNow()
                    true
                } else false
            }
        }
        card.addView(input)
        card.addView(TvDialogs.createActionRowPx(
            ctx, "Сохранить", contentW, 17.5f, 18, 11,
            UiVectorIcons.DialogGlyph.CHECK, TvDialogs.TINT_MINT
        ) { submitNow() })
        card.addView(TvDialogs.createActionRowPx(
            ctx, "Отмена", contentW, 17.5f, 18, 11,
            UiVectorIcons.DialogGlyph.CLOSE, TvDialogs.TINT_WHITE
        ) {
            if (acted) return@createActionRowPx
            acted = true
            TvDialogs.safeDismiss(dialog)
        })
        TvDialogs.trimLastBottomMargin(card)
        dialog.setContentView(card)
        TvDialogs.safeShow(ctx, dialog, input)
        return dialog
    }

    // ------------------------------------------------------------ Structured Weather & Helper Views

    private fun buildHourlyStripBox(ctx: Context, hourly: List<HourlyForecast>, widthPx: Int): LinearLayout {
        val box = createInfoContainer(ctx, "Ближайшие 24 ч", widthPx)
        val strip = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val items = hourly.take(6)
        for (h in items) {
            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(TextView(ctx).apply {
                text = h.hourLabel
                setTextColor(UiDesignSpec.DIALOG_SECONDARY_TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                gravity = Gravity.CENTER
            })
            col.addView(TextView(ctx).apply {
                text = formatTemp(h.tempC)
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                fontFeatureSettings = "tnum"
                gravity = Gravity.CENTER
                setPadding(0, TvDialogs.dp(ctx, 4), 0, 0)
            })
            strip.addView(col)
        }
        box.addView(strip)
        return box
    }

    private fun buildDailyRowsBox(ctx: Context, daily: List<DailyForecast>, widthPx: Int): LinearLayout {
        val box = createInfoContainer(ctx, "Прогноз на 3 дня", widthPx)
        val items = daily.take(3)
        for (idx in items.indices) {
            val d = items[idx]
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx < items.lastIndex) bottomMargin = TvDialogs.dp(ctx, 6)
                }
            }
            row.addView(TextView(ctx).apply {
                text = d.dayLabel
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                layoutParams = LinearLayout.LayoutParams(TvDialogs.dp(ctx, 96), ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            row.addView(TextView(ctx).apply {
                text = d.condition
                setTextColor(UiDesignSpec.DIALOG_SECONDARY_TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(TextView(ctx).apply {
                text = "${formatTemp(d.tempMinC)} … ${formatTemp(d.tempMaxC)}"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                fontFeatureSettings = "tnum"
                gravity = Gravity.END
            })
            box.addView(row)
        }
        return box
    }

    private fun createInfoContainer(ctx: Context, heading: String, widthPx: Int): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(TvDialogs.dp(ctx, 16), TvDialogs.dp(ctx, 12), TvDialogs.dp(ctx, 16), TvDialogs.dp(ctx, 12))
            background = GradientDrawable().apply {
                setColor(0xFF141C28.toInt())
                cornerRadius = TvDialogs.dp(ctx, 14).toFloat()
                setStroke(TvDialogs.dp(ctx, 1).coerceAtLeast(1), 0x2AFFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = TvDialogs.dp(ctx, 12)
            }
            addView(TextView(ctx).apply {
                text = heading.uppercase(LOCALE_RU)
                setTextColor(TvDialogs.TINT_MINT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                letterSpacing = 0.06f
                setPadding(0, 0, 0, TvDialogs.dp(ctx, 6))
            })
        }

    private fun subtitleView(ctx: Context, text: String, widthPx: Int, bottomDp: Int): TextView =
        TextView(ctx).apply {
            this.text = text
            setTextColor(UiDesignSpec.DIALOG_SECONDARY_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            layoutParams = LinearLayout.LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = TvDialogs.dp(ctx, bottomDp)
            }
            setPadding(TvDialogs.dp(ctx, 4), 0, TvDialogs.dp(ctx, 4), 0)
        }

    private fun buildWebRemoteConnectBox(ctx: Context, url: String, pin: String, widthPx: Int): LinearLayout =
        createInfoContainer(ctx, "Подключение", widthPx).apply {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            if ((url.startsWith("http://") || url.startsWith("https://")) && !url.contains('<') && MiniQr.encodeOrNull(url) != null) {
                val qrPx = TvDialogs.dp(ctx, 148)
                row.addView(QrCodeView(ctx).apply {
                    setPayload(url) // Строго только URL (никогда PIN!)
                    layoutParams = LinearLayout.LayoutParams(qrPx, qrPx).apply { rightMargin = TvDialogs.dp(ctx, 16) }
                })
            }
            row.addView(TextView(ctx).apply {
                text = "Адрес:  $url\nPIN:  $pin\nОтсканируйте QR или откройте адрес (PIN вводится вручную)."
                setTextColor(0xEBFFFFFF.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(row)
        }

    private fun infoBox(ctx: Context, heading: String, body: String, widthPx: Int): LinearLayout =
        createInfoContainer(ctx, heading, widthPx).apply {
            addView(TextView(ctx).apply {
                text = body
                setTextColor(0xEBFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            })
        }

    private fun buildInputSelector(ctx: Context): StateListDrawable {
        val rad = TvDialogs.dp(ctx, 12).toFloat()
        val focused = GradientDrawable().apply {
            setColor(0xFF223044.toInt())
            cornerRadius = rad
            setStroke(TvDialogs.dp(ctx, 2).coerceAtLeast(2), Color.WHITE)
        }
        val idle = GradientDrawable().apply {
            setColor(UiDesignSpec.DIALOG_INPUT_BG)
            cornerRadius = rad
            setStroke(TvDialogs.dp(ctx, 1).coerceAtLeast(1), 0x667FD8A0)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(IntArray(0), idle)
        }
    }

    private fun formatTemp(t: Int): String = if (t > 0) "+${t}°" else "${t}°"
}
