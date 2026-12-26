package org.quell.browser.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import org.quell.browser.core.ThemeConfig

/**
 * Full Appearance customization sheet (Demo 5 spec):
 * wallpaper picker/reset, wpDim & uiAlpha sliders, Dark/OLED/Light themes,
 * 5 accent swatches (#FFFFFF default), address bar Top/Bottom, Speed Dial Off/Row/Grid,
 * and Tabs View List (0 MB) / Cards 2x2.
 */
class AppearanceSheet(
    private val context: Context,
    private val rootContainer: FrameLayout,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun currentTheme(): ThemeConfig
        fun onThemeChanged(next: ThemeConfig)
        fun onPickWallpaper()
        fun onResetWallpaper()
        fun onVisibilityChanged()
    }

    private var overlay: FrameLayout? = null
    private var col: LinearLayout? = null
    private var body: LinearLayout? = null
    private var titleView: TextView? = null
    private var closeView: TextView? = null
    private var topInset: Int = 0
    private var bottomInset: Int = 0
    private var leftInset: Int = 0
    private var rightInset: Int = 0

    fun isVisible(): Boolean = overlay?.visibility == View.VISIBLE

    fun close() {
        if (overlay?.visibility == View.VISIBLE) {
            overlay?.visibility = View.GONE
            callbacks.onVisibilityChanged()
        }
    }

    fun updateInsets(statusTop: Int, navBottom: Int, insetLeft: Int = 0, insetRight: Int = 0) {
        topInset = statusTop
        bottomInset = navBottom
        leftInset = insetLeft
        rightInset = insetRight
        col?.setPadding(leftInset + dp(16), topInset + dp(16), rightInset + dp(16), bottomInset + dp(16))
    }

    fun open() {
        if (overlay == null) build()
        render()
        overlay?.visibility = View.VISIBLE
        callbacks.onVisibilityChanged()
    }

    fun refreshIfVisible() {
        if (isVisible()) render()
    }

    private fun build() {
        val ov = FrameLayout(context).apply {
            isClickable = true
            isFocusable = true
            visibility = View.GONE
        }
        val c = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(leftInset + dp(16), topInset + dp(16), rightInset + dp(16), bottomInset + dp(16))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val tv = TextView(context).apply {
            text = "Внешний вид"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = TextView(context).apply {
            text = "×"
            contentDescription = "Закрыть внешний вид"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            setOnClickListener { close() }
        }
        header.addView(tv)
        header.addView(closeBtn)
        c.addView(header)

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val b = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(b)
        c.addView(scroll)
        ov.addView(c)

        rootContainer.addView(
            ov,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        overlay = ov
        col = c
        body = b
        titleView = tv
        closeView = closeBtn
    }

    private fun render() {
        val cfg = callbacks.currentTheme()
        val pal = ThemePalette.from(cfg)
        overlay?.setBackgroundColor(pal.sheetFill)
        titleView?.setTextColor(pal.textPrimary)
        closeView?.setTextColor(pal.textMuted)

        val b = body ?: return
        b.removeAllViews()

        // 1. Wallpaper
        b.addView(sectionCard(pal, "Обои").apply {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            row.addView(outlinedActionButton(pal, "Выбрать из галереи", ModifierWeight(1f)) {
                callbacks.onPickWallpaper()
            })
            val resetBtn = outlinedActionButton(
                pal,
                "По умолчанию",
                ModifierWeight(1f),
                enabled = cfg.wallpaperPath != null
            ) {
                callbacks.onResetWallpaper()
            }
            (resetBtn.layoutParams as LinearLayout.LayoutParams).marginStart = dp(8)
            row.addView(resetBtn)
            addView(row)
            val status = when {
                cfg.wallpaperPath != null -> "Установлены свои обои (логотип скрыт)"
                pal.isLight -> "Светло-серый градиент + логотип Orbit Plume"
                else -> "Тёмно-серый градиент + логотип Orbit Plume"
            }
            addView(caption(pal, status))
        })

        // 2. Sliders: wpDim & uiAlpha (always read fresh currentTheme() so sliders never overwrite each other!)
        b.addView(sectionCard(pal, "Затемнение обоев: ${kotlin.math.round(cfg.wpDim * 100f).toInt()}%").apply {
            val label = getChildAt(0) as TextView
            addView(makeSlider(pal, max = 70, progress = kotlin.math.round(cfg.wpDim * 100f).toInt()) { p, done ->
                label.text = "Затемнение обоев: $p%"
                if (done) callbacks.onThemeChanged(callbacks.currentTheme().copy(wpDim = p / 100f))
            })
        })
        b.addView(sectionCard(pal, "Прозрачность UI: ${kotlin.math.round(cfg.uiAlpha * 100f).toInt()}%").apply {
            val label = getChildAt(0) as TextView
            addView(makeSlider(pal, max = 75, progress = kotlin.math.round((cfg.uiAlpha - 0.25f) * 100f).toInt().coerceIn(0, 75)) { p, done ->
                val pct = 25 + p
                label.text = "Прозрачность UI: $pct%"
                if (done) callbacks.onThemeChanged(callbacks.currentTheme().copy(uiAlpha = pct / 100f))
            })
        })

        // 3. Theme mode
        b.addView(sectionCard(pal, "Тема").apply {
            addView(optionRow(pal, listOf("dark" to "Тёмная", "oled" to "OLED", "light" to "Светлая"), cfg.theme) { v ->
                callbacks.onThemeChanged(callbacks.currentTheme().copy(theme = v))
                render()
            })
        })

        // 4. Accent swatches (with crisp selection ring + checkmark)
        b.addView(sectionCard(pal, "Акцент").apply {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10), 0, dp(2))
            }
            for ((hex, name) in ThemePalette.ACCENTS) {
                val active = cfg.accent.equals(hex, ignoreCase = true)
                val cInt = Color.parseColor(hex)
                val ring = FrameLayout(context).apply {
                    contentDescription = name
                    layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(10) }
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.TRANSPARENT)
                        setStroke(dp(if (active) 2 else 0), if (active) pal.accent else Color.TRANSPARENT)
                    }
                    setOnClickListener {
                        callbacks.onThemeChanged(callbacks.currentTheme().copy(accent = hex))
                        render()
                    }
                    val dot = TextView(context).apply {
                        text = if (active) "✓" else ""
                        gravity = Gravity.CENTER
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                        setTextColor(ThemePalette.from(cfg.copy(theme = "dark", accent = hex)).accentOn)
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(cInt)
                            setStroke(dp(1), pal.dividerStrong)
                        }
                        layoutParams = FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER)
                    }
                    addView(dot)
                }
                row.addView(ring)
            }
            addView(row)
        })

        // 5. Address bar position
        b.addView(sectionCard(pal, "Позиция строки ввода").apply {
            addView(optionRow(pal, listOf("top" to "Сверху", "bottom" to "Снизу"), cfg.barPosition) { v ->
                callbacks.onThemeChanged(callbacks.currentTheme().copy(barPosition = v))
                render()
            })
        })

        // 6. Speed dial
        b.addView(sectionCard(pal, "Экспресс-панель (из закладок)").apply {
            addView(optionRow(pal, listOf("off" to "Чисто", "row" to "Ряд", "grid" to "Сетка"), cfg.speedDialMode) { v ->
                callbacks.onThemeChanged(callbacks.currentTheme().copy(speedDialMode = v))
                render()
            })
        })

        // 7. Tabs view
        b.addView(sectionCard(pal, "Вид списка вкладок").apply {
            addView(optionRow(pal, listOf("list" to "Список 0 МБ", "grid" to "Карточки 2×2"), cfg.tabsView) { v ->
                callbacks.onThemeChanged(callbacks.currentTheme().copy(tabsView = v))
                render()
            })
        })
    }

    private data class ModifierWeight(val weight: Float)

    private fun sectionCard(pal: ThemePalette, heading: String): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                setColor(pal.cardFill)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), pal.dividerStrong)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            addView(TextView(context).apply {
                text = heading
                setTextColor(pal.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            })
        }

    private fun caption(pal: ThemePalette, msg: String): TextView = TextView(context).apply {
        text = msg
        setTextColor(pal.textMuted)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        setPadding(0, dp(8), 0, 0)
    }

    private fun optionRow(
        pal: ThemePalette,
        options: List<Pair<String, String>>,
        selected: String,
        onSelect: (String) -> Unit
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(10), 0, 0)
        options.forEachIndexed { idx, (key, label) ->
            val btn = pillButton(pal, label, key == selected, ModifierWeight(1f)) { onSelect(key) }
            if (idx > 0) (btn.layoutParams as LinearLayout.LayoutParams).marginStart = dp(8)
            addView(btn)
        }
    }

    private fun pillButton(
        pal: ThemePalette,
        label: String,
        active: Boolean,
        w: ModifierWeight,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        text = label
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setTextColor(if (active) pal.accentOn else pal.textMuted)
        setPadding(dp(10), dp(9), dp(10), dp(9))
        background = GradientDrawable().apply {
            setColor(if (active) pal.accent else Color.TRANSPARENT)
            cornerRadius = dp(999).toFloat()
            if (!active) setStroke(dp(1), pal.dividerStrong)
        }
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, w.weight)
        setOnClickListener { onClick() }
    }

    private fun outlinedActionButton(
        pal: ThemePalette,
        label: String,
        w: ModifierWeight,
        enabled: Boolean = true,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        text = label
        gravity = Gravity.CENTER
        alpha = if (enabled) 1f else 0.42f
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setTextColor(pal.textPrimary)
        setPadding(dp(10), dp(9), dp(10), dp(9))
        background = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = dp(999).toFloat()
            setStroke(dp(1), pal.dividerStrong)
        }
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, w.weight)
        isEnabled = enabled
        setOnClickListener { onClick() }
    }

    private fun makeSlider(pal: ThemePalette, max: Int, progress: Int, onChange: (Int, Boolean) -> Unit): SeekBar =
        SeekBar(context).apply {
            this.max = max
            this.progress = progress
            val accentList = android.content.res.ColorStateList.valueOf(pal.accent)
            progressTintList = accentList
            thumbTintList = accentList
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(pal.dividerStrong)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) onChange(p, false)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    onChange(sb?.progress ?: progress, true)
                }
            })
        }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()
}
