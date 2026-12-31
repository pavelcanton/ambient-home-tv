package com.will.ambienthome.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.will.ambienthome.model.DailyForecast
import com.will.ambienthome.model.HourlyForecast
import com.will.ambienthome.model.WeatherSnapshot
import com.will.ambienthome.model.WeatherTimeCodec

/**
 * Структурированный диалог прогноза погоды (24ч + 3 дня) на векторных глифах без эмодзи.
 * Вынесен из FeatureDialogs, чтобы сохранять все файлы строго < 600 строк и ui ⇸ data.
 */
object WeatherForecastDialog {

    internal const val MAX_HOURLY_SLOTS: Int = 8
    private const val HOURLY_COLS_PER_ROW: Int = 4
    internal const val OPEN_METEO_LICENSE_URI: String = "https://creativecommons.org/licenses/by/4.0/"
    internal const val OPEN_METEO_ATTRIBUTION: String = WeatherSnapshot.OPEN_METEO_ATTRIBUTION

    internal enum class InitialFocusTarget { HOURLY_BOX, DAILY_BOX, REFRESH_ROW }

    internal data class HeaderParts(val city: String, val temp: String, val condition: String)

    internal fun selectHourlySlots(hourly: List<HourlyForecast>): List<HourlyForecast> =
        hourly.take(MAX_HOURLY_SLOTS)

    internal fun chunkHourlyRows(hourly: List<HourlyForecast>): List<List<HourlyForecast>> =
        selectHourlySlots(hourly).chunked(HOURLY_COLS_PER_ROW)

    internal fun resolveInitialFocusTarget(hasHourly: Boolean, hasDaily: Boolean): InitialFocusTarget = when {
        hasHourly -> InitialFocusTarget.HOURLY_BOX
        hasDaily -> InitialFocusTarget.DAILY_BOX
        else -> InitialFocusTarget.REFRESH_ROW
    }

    internal fun splitHeaderParts(snap: WeatherSnapshot): HeaderParts = HeaderParts(
        city = snap.cityName.trim(),
        temp = snap.pillTempText,
        condition = snap.condition.trim()
    )

    internal fun computeDailyLabelWidthPx(contentWidthPx: Int, desiredPx: Int): Int {
        val safeContent = contentWidthPx.coerceAtLeast(0)
        if (safeContent <= 0) return 0
        val safeDesired = desiredPx.coerceAtLeast(1)
        val proportionalCap = (safeContent.toDouble() * 0.28).toInt().coerceAtLeast(1)
        return minOf(safeDesired, proportionalCap)
    }

    internal fun computeDailyInnerWidthPx(outerWidthPx: Int, horizontalPadPx: Int): Int =
        (outerWidthPx.coerceAtLeast(0).toLong() - horizontalPadPx.coerceAtLeast(0).toLong() * 2L).coerceAtLeast(0L).toInt()

    internal fun formatHourlyPrecipLabel(precipProb: Int): String? =
        if (precipProb in 20..100) "$precipProb%" else null

    internal fun formatDailyConditionLabel(condition: String, precipProb: Int): String {
        val clean = condition.trim()
        val precip = if (precipProb in 20..100) "$precipProb%" else ""
        return when {
            clean.isNotEmpty() && precip.isNotEmpty() -> "$clean · $precip"
            clean.isNotEmpty() -> clean
            else -> precip
        }
    }

    internal fun formatDailyHeading(count: Int): String {
        val c = count.coerceAtLeast(0)
        val mod100 = c % 100
        val mod10 = c % 10
        val word = when {
            mod100 in 11..14 -> "дней"
            mod10 == 1 -> "день"
            mod10 in 2..4 -> "дня"
            else -> "дней"
        }
        return "Прогноз на $c $word"
    }

    internal fun resolveForRender(
        snap: WeatherSnapshot,
        nowEpochMs: Long = System.currentTimeMillis()
    ): WeatherSnapshot = WeatherTimeCodec.resolveDynamicSnapshot(snap, nowEpochMs)

    fun show(
        ctx: Context,
        snap: WeatherSnapshot,
        onRefresh: () -> Unit,
        onChangeCity: () -> Unit,
        onDismiss: () -> Unit
    ): Dialog {
        val padH = 26
        val contentW = TvDialogs.contentWidthPx(ctx, 560, padH)
        val viewSnap = resolveForRender(snap)
        var acted = false
        val dialog = TvDialogs.createDialog(ctx, onDismiss, onBeforeDismiss = { acted = true })
        val card = TvDialogs.createCard(ctx, padH = padH, padV = 20, radiusDp = 22)

        val headerViews = ArrayList<View>(4)
        headerViews.add(buildHeaderRow(ctx, viewSnap, contentW))
        headerViews.add(FeatureDialogs.subtitleView(ctx, buildDetailsLine(viewSnap), contentW, 4))
        val metaLine = buildMetaLine(viewSnap)
        if (metaLine.isNotEmpty()) {
            headerViews.add(FeatureDialogs.subtitleView(ctx, metaLine, contentW, 8))
        }
        headerViews.add(TvDialogs.createDivider(ctx, contentW, bottomDp = 12))

        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val hourlyBox = if (viewSnap.hourly.isNotEmpty()) {
            buildHourlyStripBox(ctx, viewSnap.hourly, contentW).also {
                it.isFocusable = true
                it.background = FeatureDialogs.buildFocusableInfoBg(ctx)
                body.addView(it)
            }
        } else null
        val dailyBox = if (viewSnap.daily.isNotEmpty()) {
            buildDailyRowsBox(ctx, viewSnap.daily, contentW).also {
                if (hourlyBox == null) {
                    it.isFocusable = true
                    it.background = FeatureDialogs.buildFocusableInfoBg(ctx)
                }
                body.addView(it)
            }
        } else null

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
        body.addView(TextView(ctx).apply {
            text = OPEN_METEO_ATTRIBUTION
            setTextColor(UiDesignSpec.DIALOG_SECONDARY_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(TvDialogs.dp(ctx, 4), TvDialogs.dp(ctx, 6), TvDialogs.dp(ctx, 4), 0)
            layoutParams = LinearLayout.LayoutParams(contentW, ViewGroup.LayoutParams.WRAP_CONTENT)
        })
        TvDialogs.trimLastBottomMargin(body)

        val scrollView = TvDialogs.assembleScrollableCard(ctx, card, headerViews, body, reservedDp = 164, cardPadVDp = 20)
        dialog.setContentView(card)
        val initialFocus: View = when (resolveInitialFocusTarget(hourlyBox != null, dailyBox != null)) {
            InitialFocusTarget.HOURLY_BOX -> hourlyBox ?: refreshRow
            InitialFocusTarget.DAILY_BOX -> dailyBox ?: refreshRow
            InitialFocusTarget.REFRESH_ROW -> refreshRow
        }
        dialog.setOnShowListener {
            scrollView.scrollTo(0, 0)
            scrollView.post { scrollView.scrollTo(0, 0) }
        }
        if (!TvDialogs.safeShow(ctx, dialog, initialFocus, onShowFailed = { acted = true })) {
            acted = true
        }
        scrollView.scrollTo(0, 0)
        return dialog
    }

    private fun buildHeaderRow(ctx: Context, snap: WeatherSnapshot, contentW: Int): LinearLayout {
        val parts = splitHeaderParts(snap)
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(contentW, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = TvDialogs.dp(ctx, 4)
            }
            val iconSz = TvDialogs.dp(ctx, 32)
            addView(ImageView(ctx).apply {
                setImageDrawable(UiVectorIcons.weatherDrawable(ctx, snap.icon, snap.isDay, sizeDp = 32))
                layoutParams = LinearLayout.LayoutParams(iconSz, iconSz).apply { marginEnd = TvDialogs.dp(ctx, 12) }
            })
            val titleCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = TvDialogs.dp(ctx, 12)
                }
            }
            titleCol.addView(TextView(ctx).apply {
                text = parts.city
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            if (parts.condition.isNotEmpty()) {
                titleCol.addView(TextView(ctx).apply {
                    text = parts.condition
                    setTextColor(UiDesignSpec.DIALOG_SECONDARY_TEXT)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
            }
            addView(titleCol)
            // Dedicated non-shrinking right temperature column: unconditionally visible without truncation
            addView(TextView(ctx).apply {
                text = parts.temp
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                fontFeatureSettings = "tnum"
                maxLines = 1
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            })
        }
    }

    private fun buildDetailsLine(snap: WeatherSnapshot): String {
        val parts = ArrayList<String>(4)
        parts.add("Ощущается ${formatTemp(snap.feelsLikeC)}")
        if (snap.windKmh >= 0) parts.add("Ветер ${snap.windKmh} км/ч")
        if (snap.humidityPct in 0..100) parts.add("Влажность ${snap.humidityPct}%")
        if (snap.precipProb in 1..100) parts.add("Осадки ${snap.precipProb}%")
        return parts.joinToString("  ·  ")
    }

    private fun buildMetaLine(snap: WeatherSnapshot): String {
        val parts = ArrayList<String>(3)
        val sr = snap.sunrise.trim()
        val ss = snap.sunset.trim()
        if (sr.isNotEmpty() && ss.isNotEmpty()) {
            parts.add("Восход $sr  ·  Закат $ss")
        }
        val updated = WeatherTimeCodec.formatUpdatedTime(snap)
        if (updated.isNotEmpty()) {
            parts.add("Обновлено $updated")
        }
        return parts.joinToString("  ·  ")
    }

    private fun buildHourlyStripBox(ctx: Context, hourly: List<HourlyForecast>, widthPx: Int): LinearLayout {
        val box = FeatureDialogs.createInfoContainer(ctx, "Ближайшие 24 ч", widthPx)
        val rows = chunkHourlyRows(hourly)
        val iconSz = TvDialogs.dp(ctx, 22)
        val rowGap = TvDialogs.dp(ctx, 10)
        val colsPerRow = if (rows.size > 1) HOURLY_COLS_PER_ROW else rows.firstOrNull()?.size ?: 1
        for (rIdx in rows.indices) {
            val rowItems = rows[rIdx]
            val strip = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (rIdx < rows.lastIndex) bottomMargin = rowGap
                }
            }
            for (h in rowItems) {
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
                col.addView(ImageView(ctx).apply {
                    setImageDrawable(UiVectorIcons.weatherDrawable(ctx, h.icon, h.isDay, sizeDp = 22))
                    layoutParams = LinearLayout.LayoutParams(iconSz, iconSz).apply {
                        topMargin = TvDialogs.dp(ctx, 4); bottomMargin = TvDialogs.dp(ctx, 2)
                    }
                })
                col.addView(TextView(ctx).apply {
                    text = formatTemp(h.tempC)
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
                    fontFeatureSettings = "tnum"
                    gravity = Gravity.CENTER
                })
                val precipLabel = formatHourlyPrecipLabel(h.precipProb)
                if (precipLabel != null) {
                    col.addView(TextView(ctx).apply {
                        text = precipLabel
                        setTextColor(0xFF93C5FD.toInt())
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        fontFeatureSettings = "tnum"
                        gravity = Gravity.CENTER
                    })
                }
                strip.addView(col)
            }
            for (pad in rowItems.size until colsPerRow) {
                strip.addView(View(ctx).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
            }
            box.addView(strip)
        }
        return box
    }

    private fun buildDailyRowsBox(ctx: Context, daily: List<DailyForecast>, widthPx: Int): LinearLayout {
        val items = daily.take(3)
        val box = FeatureDialogs.createInfoContainer(ctx, formatDailyHeading(items.size), widthPx)
        val iconSz = TvDialogs.dp(ctx, 20)
        val innerW = computeDailyInnerWidthPx(widthPx, TvDialogs.dp(ctx, 16))
        val dayColW = computeDailyLabelWidthPx(innerW, TvDialogs.dp(ctx, 108))
        for (idx in items.indices) {
            val d = items[idx]
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx < items.lastIndex) bottomMargin = TvDialogs.dp(ctx, 7)
                }
            }
            row.addView(TextView(ctx).apply {
                text = d.dayLabel
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(dayColW, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = TvDialogs.dp(ctx, 6)
                }
            })
            row.addView(ImageView(ctx).apply {
                setImageDrawable(UiVectorIcons.weatherDrawable(ctx, d.icon, isDay = true, sizeDp = 20))
                layoutParams = LinearLayout.LayoutParams(iconSz, iconSz).apply { marginEnd = TvDialogs.dp(ctx, 8) }
            })
            val condLabel = formatDailyConditionLabel(d.condition, d.precipProb)
            row.addView(TextView(ctx).apply {
                text = condLabel
                setTextColor(UiDesignSpec.DIALOG_SECONDARY_TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = TvDialogs.dp(ctx, 8)
                }
            })
            row.addView(TextView(ctx).apply {
                text = "${formatTemp(d.tempMinC)} … ${formatTemp(d.tempMaxC)}"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                fontFeatureSettings = "tnum"
                maxLines = 1
                gravity = Gravity.END
            })
            box.addView(row)
        }
        return box
    }

    private fun formatTemp(t: Int): String = if (t > 0) "+${t}°" else "${t}°"
}
