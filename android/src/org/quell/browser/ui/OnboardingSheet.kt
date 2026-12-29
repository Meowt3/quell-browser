package org.quell.browser.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import java.io.File
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.quell.browser.R
import org.quell.browser.core.AppLocale
import org.quell.browser.core.AppLocale.t
import org.quell.browser.core.ThemeConfig

/**
 * First-run 6-step Onboarding Wizard styled identically to Quell's Plume ("Перо") UI:
 * sheetFill surface, asymmetric (24/24/24/10) hero cards, 22dp grouped containers with
 * hairline inset dividers, checkmark indicators, and full-pill capsule actions.
 */
class OnboardingSheet(
    private val context: Context,
    private val rootContainer: FrameLayout,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun currentTheme(): ThemeConfig
        fun onThemeChanged(next: ThemeConfig)
        fun onPickWallpaper()
        fun onResetWallpaper()
        fun currentSearchEngine(): String
        fun onSelectSearchEngine(engineId: String)
        fun onLanguageChanged(mode: String)
        fun isDefaultBrowser(): Boolean
        fun onRequestDefaultBrowser()
        fun isDarkReaderEnabled(): Boolean
        fun onToggleDarkReader(enabled: Boolean)
        fun onFinishOnboarding()
        fun onVisibilityChanged()
    }

    private val totalSteps = 6
    private var step = 0
    private var overlay: FrameLayout? = null
    private var shell: LinearLayout? = null
    private var brandTitle: TextView? = null
    private var brandIcon: ImageView? = null
    private var progressRow: LinearLayout? = null
    private var skipBtn: TextView? = null
    private var contentBox: LinearLayout? = null
    private var backBtn: TextView? = null
    private var nextBtn: TextView? = null

    private var topInset = 0
    private var bottomInset = 0
    private var leftInset = 0
    private var rightInset = 0

    fun isVisible(): Boolean = overlay?.visibility == View.VISIBLE

    fun updateInsets(statusTop: Int, navBottom: Int, insetLeft: Int = 0, insetRight: Int = 0) {
        topInset = statusTop
        bottomInset = navBottom
        leftInset = insetLeft
        rightInset = insetRight
        shell?.setPadding(leftInset + dp(16), topInset + dp(14), rightInset + dp(16), bottomInset + dp(24))
    }

    fun open() {
        step = 0
        if (overlay == null) build()
        render()
        overlay?.visibility = View.VISIBLE
        callbacks.onVisibilityChanged()
    }

    fun close() {
        if (overlay?.visibility == View.VISIBLE) {
            overlay?.visibility = View.GONE
            callbacks.onVisibilityChanged()
        }
    }

    fun refreshIfVisible() {
        if (isVisible()) render()
    }

    fun navigateBack(): Boolean {
        if (!isVisible()) return false
        if (step > 0) {
            step--
            render()
        } else {
            finish()
        }
        return true
    }

    private fun finish() {
        close()
        callbacks.onFinishOnboarding()
    }

    private fun build() {
        val ov = FrameLayout(context).apply {
            isClickable = true
            isFocusable = true
            visibility = View.GONE
        }
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(leftInset + dp(16), topInset + dp(14), rightInset + dp(16), bottomInset + dp(24))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // Plume header row: Feather mark + "Quell" wordmark + Skip pill
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(2), dp(12))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        val mark = ImageView(context).apply {
            setImageResource(R.drawable.ic_quell_mark)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
        }
        val wordmark = TextView(context).apply {
            text = "Quell"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
            paint.isFakeBoldText = true
            setPadding(dp(8), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val skip = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(14), dp(7), dp(14), dp(7))
            setOnClickListener { finish() }
        }
        headerRow.addView(mark)
        headerRow.addView(wordmark)
        headerRow.addView(skip)
        col.addView(headerRow)

        // Slim hairline step progress pills
        val prog = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, dp(3)).apply {
                setMargins(dp(4), 0, dp(4), dp(16))
            }
        }
        col.addView(prog)

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            scrollBarStyle = View.SCROLLBARS_OUTSIDE_OVERLAY
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, dp(5), 0)
            layoutParams = FrameLayout.LayoutParams(-1, -2)
        }
        scroll.addView(body)
        col.addView(scroll)

        // Bottom Plume capsule bar
        val navRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(dp(4), dp(14), dp(4), dp(2))
            }
        }
        val back = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(13), dp(20), dp(13))
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(10) }
            setOnClickListener {
                if (step > 0) {
                    step--
                    render()
                }
            }
        }
        val next = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            paint.isFakeBoldText = true
            gravity = Gravity.CENTER
            setPadding(dp(22), dp(14), dp(22), dp(14))
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            setOnClickListener {
                if (step < totalSteps - 1) {
                    step++
                    render()
                } else {
                    finish()
                }
            }
        }
        navRow.addView(back)
        navRow.addView(next)
        col.addView(navRow)

        ov.addView(col)
        rootContainer.addView(ov, FrameLayout.LayoutParams(-1, -1))
        overlay = ov
        shell = col
        brandIcon = mark
        brandTitle = wordmark
        progressRow = prog
        skipBtn = skip
        contentBox = body
        backBtn = back
        nextBtn = next
    }

    private fun render() {
        val cfg = callbacks.currentTheme()
        val pal = ThemePalette.from(cfg)
        overlay?.setBackgroundColor(pal.sheetBase)
        brandIcon?.setColorFilter(pal.textPrimary)
        brandTitle?.setTextColor(pal.textPrimary)

        progressRow?.let { prog ->
            prog.removeAllViews()
            for (i in 0 until totalSteps) {
                val pill = View(context).apply {
                    background = GradientDrawable().apply {
                        cornerRadius = dpf(4)
                        setColor(if (i <= step) pal.accent else pal.dividerStrong)
                    }
                    layoutParams = LinearLayout.LayoutParams(0, dp(3), 1f).apply {
                        if (i < totalSteps - 1) marginEnd = dp(5)
                    }
                }
                prog.addView(pill)
            }
        }

        skipBtn?.apply {
            text = t("Пропустить", "Skip")
            setTextColor(pal.textMuted)
            background = GradientDrawable().apply {
                cornerRadius = dpf(999)
                setColor(pal.withAlpha(pal.cardBase, 0.72f))
                setStroke(dp(1), pal.divider)
            }
            visibility = if (step < totalSteps - 1) View.VISIBLE else View.INVISIBLE
        }

        backBtn?.apply {
            text = t("Назад", "Back")
            setTextColor(pal.textPrimary)
            background = GradientDrawable().apply {
                cornerRadius = dpf(999)
                setColor(pal.withAlpha(pal.cardBase, 0.72f))
                setStroke(dp(1), pal.divider)
            }
            visibility = if (step > 0) View.VISIBLE else View.GONE
        }

        nextBtn?.apply {
            text = if (step < totalSteps - 1) t("Далее", "Continue") else t("Начать работу", "Start Browsing")
            setTextColor(pal.accentOn)
            background = GradientDrawable().apply {
                cornerRadius = dpf(999)
                setColor(pal.accent)
            }
        }

        val box = contentBox ?: return
        box.removeAllViews()
        when (step) {
            0 -> renderLanguageStep(box, pal)
            1 -> renderThemeAccentStep(box, cfg, pal)
            2 -> renderToolbarStep(box, cfg, pal)
            3 -> renderWallpaperStep(box, cfg, pal)
            4 -> renderSearchStep(box, pal)
            else -> renderDefaultBrowserStep(box, pal)
        }
    }

    /** Plume signature asymmetric hero card (24/24/24/10dp), matching Settings & Appearance sheets. */
    private fun addPlumeHero(box: LinearLayout, pal: ThemePalette, iconRes: Int, title: String, subtitle: String) {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = GradientDrawable().apply {
                setColor(pal.cardBase)
                cornerRadii = asymmetricRadii(24, 24, 24, 10)
                setStroke(dp(1), pal.divider)
            }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(dp(4), 0, dp(4), dp(14))
            }
        }
        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(ImageView(context).apply {
            setImageResource(iconRes)
            setColorFilter(pal.accent)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
        })
        titleRow.addView(TextView(context).apply {
            text = title
            setTextColor(pal.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            paint.isFakeBoldText = true
            setPadding(dp(12), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        })
        card.addView(titleRow)
        card.addView(TextView(context).apply {
            text = subtitle
            setTextColor(pal.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setLineSpacing(dpf(3), 1f)
            setPadding(0, dp(8), 0, 0)
        })
        box.addView(card)
    }

    private data class ChoiceEntry(
        val title: String,
        val subtitle: String? = null,
        val selected: Boolean,
        val iconRes: Int? = null,
        val rawIcon: Boolean = false,
        val onClick: () -> Unit
    )

    /** Plume 22dp grouped card container with hairline inset dividers and accent ✓ checkmarks. */
    private fun addPlumeGroup(box: LinearLayout, pal: ThemePalette, items: List<ChoiceEntry>) {
        val group = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(pal.withAlpha(pal.cardBase, 0.72f))
                cornerRadius = dpf(22)
                setStroke(dp(1), pal.divider)
            }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(dp(4), 0, dp(4), dp(12))
            }
        }
        items.forEachIndexed { idx, item ->
            if (idx > 0) {
                val insetStart = if (item.iconRes != null) dp(52) else dp(17)
                group.addView(View(context).apply { setBackgroundColor(pal.divider) },
                    LinearLayout.LayoutParams(-1, dp(1)).apply { setMargins(insetStart, 0, dp(14), 0) })
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(54)
                setPadding(dp(17), dp(11), dp(16), dp(11))
                setOnClickListener { item.onClick() }
            }
            if (item.iconRes != null) {
                val iv = ImageView(context).apply {
                    setImageResource(item.iconRes)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    if (item.rawIcon) {
                        clipToOutline = true
                        outlineProvider = object : ViewOutlineProvider() {
                            override fun getOutline(v: View, outline: Outline) {
                                outline.setRoundRect(0, 0, v.width, v.height, dpf(5))
                            }
                        }
                    } else {
                        setColorFilter(if (item.selected) pal.accent else pal.textPrimary)
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(13) }
                }
                row.addView(iv)
            }
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            textCol.addView(TextView(context).apply {
                text = item.title
                setTextColor(if (item.selected) pal.textPrimary else pal.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                paint.isFakeBoldText = item.selected
            })
            if (!item.subtitle.isNullOrBlank()) {
                textCol.addView(TextView(context).apply {
                    text = item.subtitle
                    setTextColor(pal.textMuted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(0, dp(2), 0, 0)
                })
            }
            row.addView(textCol)
            if (item.selected) {
                row.addView(TextView(context).apply {
                    text = "✓"
                    setTextColor(pal.accent)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                    paint.isFakeBoldText = true
                    setPadding(dp(10), 0, 0, 0)
                })
            }
            group.addView(row)
        }
        box.addView(group)
    }

    private fun renderLanguageStep(box: LinearLayout, pal: ThemePalette) {
        addPlumeHero(
            box, pal, R.drawable.ic_globe,
            t("Добро пожаловать в Quell", "Welcome to Quell"),
            t(
                "Быстрый и лёгкий браузер на GeckoView + Rust с расширениями Chrome/Firefox, встроенным Adblock и переводчиком. Выберите язык интерфейса:",
                "Fast, lightweight browser built on GeckoView + Rust with Chrome & Firefox extensions, built-in Adblock, and inline translator. Choose your language:"
            )
        )
        val cur = AppLocale.currentMode
        addPlumeGroup(
            box, pal,
            listOf(
                ChoiceEntry(
                    title = AppLocale.systemLanguageLabel(),
                    subtitle = t("Определяется автоматически по настройкам Android", "Automatically follows your Android language"),
                    selected = cur == AppLocale.MODE_SYSTEM,
                    iconRes = R.drawable.ic_globe
                ) {
                    callbacks.onLanguageChanged(AppLocale.MODE_SYSTEM)
                    render()
                }
            )
        )
        addPlumeGroup(
            box, pal,
            AppLocale.SUPPORTED_LANGUAGES.map { opt ->
                ChoiceEntry(
                    title = opt.nativeName,
                    subtitle = opt.subtitle,
                    selected = cur == opt.code
                ) {
                    callbacks.onLanguageChanged(opt.code)
                    render()
                }
            }
        )
    }

    private fun renderThemeAccentStep(box: LinearLayout, cfg: ThemeConfig, pal: ThemePalette) {
        addPlumeHero(
            box, pal, R.drawable.ic_palette,
            t("Тема и акцент", "Theme & Accent"),
            t(
                "Подберите комфортную тему и цвет акцентов. Все изменения применяются сразу.",
                "Choose a comfortable theme and accent color. Changes apply instantly."
            )
        )
        addPlumeGroup(
            box, pal,
            listOf(
                ChoiceEntry(t("Тёмная", "Dark"), t("Спокойный графитовый фон", "Balanced dark graphite"), cfg.theme.equals("dark", true)) {
                    callbacks.onThemeChanged(cfg.copy(theme = "dark"))
                    render()
                },
                ChoiceEntry("AMOLED", t("Чистый чёрный для экономии батареи", "Pure black for OLED screens"), cfg.theme.equals("oled", true)) {
                    callbacks.onThemeChanged(cfg.copy(theme = "oled"))
                    render()
                },
                ChoiceEntry(t("Светлая", "Light"), t("Светлая минималистичная тема", "Crisp minimalist light UI"), cfg.theme.equals("light", true)) {
                    callbacks.onThemeChanged(cfg.copy(theme = "light"))
                    render()
                }
            )
        )

        val accentCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(17), dp(14), dp(17), dp(16))
            background = GradientDrawable().apply {
                setColor(pal.withAlpha(pal.cardBase, 0.72f))
                cornerRadius = dpf(22)
                setStroke(dp(1), pal.divider)
            }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(dp(4), 0, dp(4), dp(12))
            }
        }
        accentCard.addView(TextView(context).apply {
            text = t("Цвет акцента", "Accent Color")
            setTextColor(pal.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            paint.isFakeBoldText = true
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }
        })

        val swatchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        val accentsRuShort = mapOf(
            "#ffffff" to "Белый",
            "#b8caff" to "Небо",
            "#b8ecd6" to "Мята",
            "#dec5ff" to "Сирень",
            "#ffbf9d" to "Персик"
        )
        val accentsEn = mapOf(
            "#ffffff" to "White",
            "#b8caff" to "Sky",
            "#b8ecd6" to "Mint",
            "#dec5ff" to "Lilac",
            "#ffbf9d" to "Peach"
        )
        for ((hex, ruName) in ThemePalette.ACCENTS) {
            val isSel = cfg.accent.equals(hex, true)
            val colorInt = runCatching { Color.parseColor(hex) }.getOrDefault(Color.WHITE)
            val item = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                setOnClickListener {
                    callbacks.onThemeChanged(cfg.copy(accent = hex))
                    render()
                }
            }
            item.addView(View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (pal.isLight && hex == "#ffffff") Color.parseColor("#FF14161C") else colorInt)
                    setStroke(dp(if (isSel) 3 else 1), if (isSel) pal.textPrimary else pal.dividerStrong)
                }
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply { bottomMargin = dp(6) }
            })
            item.addView(TextView(context).apply {
                text = if (AppLocale.isRu) (accentsRuShort[hex] ?: ruName) else (accentsEn[hex] ?: ruName)
                setTextColor(if (isSel) pal.textPrimary else pal.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                paint.isFakeBoldText = isSel
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
            })
            swatchRow.addView(item)
        }
        accentCard.addView(swatchRow)
        box.addView(accentCard)

        val darkOn = callbacks.isDarkReaderEnabled()
        val drCard = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(17), dp(12), dp(12), dp(12))
            background = GradientDrawable().apply {
                setColor(pal.withAlpha(pal.cardBase, 0.72f))
                cornerRadius = dpf(22)
                setStroke(dp(1), if (darkOn) pal.accent else pal.divider)
            }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(dp(4), 0, dp(4), dp(12))
            }
            setOnClickListener {
                callbacks.onToggleDarkReader(!darkOn)
                render()
            }
        }
        drCard.addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_palette)
            setColorFilter(if (darkOn) pal.accent else pal.textPrimary)
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(13) }
        })
        drCard.addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            addView(TextView(context).apply {
                text = t("Тёмная тема сайтов (Dark Reader)", "Dark mode for websites (Dark Reader)")
                setTextColor(pal.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                paint.isFakeBoldText = darkOn
            })
            addView(TextView(context).apply {
                text = t("Перекрашивает светлые сайты без нагрузки расширениями", "Darkens light sites built-in with zero extension overhead")
                setTextColor(pal.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(2), 0, 0)
            })
        })
        drCard.addView(android.widget.Switch(context).apply {
            isChecked = darkOn
            PlumeSheet.styleSwitch(this, pal, darkOn)
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            contentDescription = t("Тёмная тема сайтов (Dark Reader)", "Dark mode for websites (Dark Reader)")
            setOnCheckedChangeListener { _, checked ->
                if (checked != darkOn) {
                    callbacks.onToggleDarkReader(checked)
                    render()
                }
            }
        })
        box.addView(drCard)
    }

    private fun renderToolbarStep(box: LinearLayout, cfg: ThemeConfig, pal: ThemePalette) {
        addPlumeHero(
            box, pal, R.drawable.ic_prefs,
            t("Расположение панели", "Toolbar Position"),
            t(
                "Выберите, где удобнее держать адресную строку — классически сверху или снизу под большой палец.",
                "Pick where you prefer the address bar — classic top or bottom for easy one-handed reach."
            )
        )
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(dp(4), 0, dp(4), dp(12))
            }
        }
        val isBottom = cfg.barPosition == "bottom"
        row.addView(buildPositionCard(pal, t("Сверху", "Top"), !isBottom, bottomBar = false) {
            callbacks.onThemeChanged(cfg.copy(barPosition = "top"))
            render()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) }
        })
        row.addView(buildPositionCard(pal, t("Снизу", "Bottom"), isBottom, bottomBar = true) {
            callbacks.onThemeChanged(cfg.copy(barPosition = "bottom"))
            render()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        })
        box.addView(row)
    }

    private fun buildPositionCard(
        pal: ThemePalette,
        label: String,
        selected: Boolean,
        bottomBar: Boolean,
        onClick: () -> Unit
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(14), dp(18), dp(14), dp(16))
        background = GradientDrawable().apply {
            setColor(pal.withAlpha(pal.cardBase, if (selected) 1f else 0.72f))
            cornerRadii = asymmetricRadii(22, 22, 22, 10)
            setStroke(dp(if (selected) 2 else 1), if (selected) pal.accent else pal.divider)
        }
        setOnClickListener { onClick() }

        val phone = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(9), dp(11), dp(9), dp(11))
            background = GradientDrawable().apply {
                setColor(pal.bg)
                cornerRadius = dpf(16)
                setStroke(dp(1), pal.dividerStrong)
            }
            layoutParams = LinearLayout.LayoutParams(dp(96), dp(156)).apply { bottomMargin = dp(12) }
        }
        val urlPill = View(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = dpf(999)
                setColor(pal.accent)
            }
            layoutParams = LinearLayout.LayoutParams(-1, dp(13))
        }
        val spacer = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        val dockBar = View(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = dpf(999)
                setColor(pal.dividerStrong)
            }
            layoutParams = LinearLayout.LayoutParams(-1, dp(9)).apply { topMargin = dp(6) }
        }
        if (bottomBar) {
            phone.addView(spacer)
            phone.addView(urlPill)
            phone.addView(dockBar)
        } else {
            phone.addView(urlPill)
            phone.addView(spacer)
            phone.addView(dockBar)
        }
        addView(phone)
        addView(TextView(context).apply {
            text = if (selected) "$label ✓" else label
            setTextColor(if (selected) pal.textPrimary else pal.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            paint.isFakeBoldText = selected
        })
    }

    private var cachedAbbeyThumb: Bitmap? = null
    private var cachedCustomPath: String? = null
    private var cachedCustomMtime: Long = -1L
    private var cachedCustomThumb: Bitmap? = null

    private fun decodeThumbResource(resId: Int, targetPx: Int): Bitmap? = try {
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeResource(context.resources, resId, b)
        var s = 1
        while (b.outWidth / (s * 2) >= targetPx && b.outHeight / (s * 2) >= targetPx) s *= 2
        BitmapFactory.decodeResource(context.resources, resId, BitmapFactory.Options().apply {
            inSampleSize = s
            inPreferredConfig = Bitmap.Config.RGB_565
        })
    } catch (_: Throwable) { null }

    private fun decodeThumbFile(path: String, targetPx: Int): Bitmap? = try {
        val f = File(path)
        if (!f.isFile) null else {
            val mtime = f.lastModified()
            if (cachedCustomPath == path && cachedCustomMtime == mtime && cachedCustomThumb?.isRecycled == false) {
                cachedCustomThumb
            } else {
                val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, b)
                var s = 1
                while (b.outWidth / (s * 2) >= targetPx && b.outHeight / (s * 2) >= targetPx) s *= 2
                BitmapFactory.decodeFile(path, BitmapFactory.Options().apply {
                    inSampleSize = s
                    inPreferredConfig = Bitmap.Config.RGB_565
                })?.also {
                    cachedCustomPath = path
                    cachedCustomMtime = mtime
                    cachedCustomThumb = it
                }
            }
        }
    } catch (_: Throwable) { null }

    private fun renderWallpaperStep(box: LinearLayout, cfg: ThemeConfig, pal: ThemePalette) {
        addPlumeHero(
            box, pal, R.drawable.ic_home,
            t("Обои стартовой страницы", "Home Wallpaper"),
            t(
                "Выберите встроенный стиль или поставьте своё фото на главную страницу.",
                "Choose a built-in wallpaper style or pick your own photo for the home screen."
            )
        )
        if (cachedAbbeyThumb == null || cachedAbbeyThumb?.isRecycled == true) {
            cachedAbbeyThumb = decodeThumbResource(R.drawable.wp_abbey, dp(120))
        }
        val current = cfg.wallpaperPath ?: "default"
        val isCustom = cfg.wallpaperPath != null &&
            cfg.wallpaperPath != "builtin:abbey" &&
            cfg.wallpaperPath != "builtin:logo"

        val strip = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(dp(4), 0, dp(4), dp(14))
            }
        }
        val presets = listOf(
            Triple("default", t("Перо", "Plume"), "plume"),
            Triple("builtin:abbey", t("Собор", "Abbey"), "abbey"),
            Triple("builtin:logo", t("Логотип", "Logo"), "logo")
        )
        presets.forEachIndexed { idx, (value, label, kind) ->
            val selected = current == value
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(5), dp(5), dp(5), dp(8))
                background = GradientDrawable().apply {
                    setColor(pal.withAlpha(pal.cardBase, if (selected) 1f else 0.72f))
                    cornerRadii = asymmetricRadii(20, 20, 20, 10)
                    setStroke(dp(if (selected) 2 else 1), if (selected) pal.accent else pal.divider)
                }
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (idx < presets.lastIndex) marginEnd = dp(9)
                }
                setOnClickListener {
                    callbacks.onThemeChanged(cfg.copy(wallpaperPath = value.takeUnless { it == "default" }))
                    render()
                }
            }
            val thumbBox = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    setColor(pal.bg)
                    cornerRadius = dpf(14)
                }
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, outline: Outline) {
                        outline.setRoundRect(0, 0, v.width, v.height, dpf(14))
                    }
                }
                layoutParams = LinearLayout.LayoutParams(-1, dp(122)).apply { bottomMargin = dp(7) }
            }
            when (kind) {
                "plume" -> thumbBox.addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_plume)
                    setColorFilter(pal.textPrimary)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    alpha = 0.85f
                }, FrameLayout.LayoutParams(-1, -1))
                "abbey" -> thumbBox.addView(ImageView(context).apply {
                    val bmp = cachedAbbeyThumb
                    if (bmp != null) setImageBitmap(bmp) else setImageResource(R.drawable.wp_abbey)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                }, FrameLayout.LayoutParams(-1, -1))
                "logo" -> thumbBox.addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_quell_mark)
                    setColorFilter(pal.textPrimary)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    alpha = 0.85f
                }, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER))
            }
            if (selected) {
                thumbBox.addView(TextView(context).apply {
                    text = "✓"
                    setTextColor(pal.accentOn)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(pal.accent)
                    }
                }, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.TOP or Gravity.END).apply {
                    topMargin = dp(6)
                    marginEnd = dp(6)
                })
            }
            card.addView(thumbBox)
            card.addView(TextView(context).apply {
                text = label
                setTextColor(if (selected) pal.textPrimary else pal.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                paint.isFakeBoldText = selected
                gravity = Gravity.CENTER
            })
            strip.addView(card)
        }
        box.addView(strip)

        if (isCustom && !cfg.wallpaperPath.isNullOrBlank()) {
            val bmp = decodeThumbFile(cfg.wallpaperPath, dp(160))
            if (bmp != null) {
                val previewCard = FrameLayout(context).apply {
                    background = GradientDrawable().apply {
                        setColor(pal.cardBase)
                        cornerRadius = dpf(18)
                        setStroke(dp(2), pal.accent)
                    }
                    clipToOutline = true
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(v: View, outline: Outline) {
                            outline.setRoundRect(0, 0, v.width, v.height, dpf(18))
                        }
                    }
                    layoutParams = LinearLayout.LayoutParams(-1, dp(110)).apply {
                        setMargins(dp(4), 0, dp(4), dp(12))
                    }
                }
                previewCard.addView(ImageView(context).apply {
                    setImageBitmap(bmp)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                }, FrameLayout.LayoutParams(-1, -1))
                box.addView(previewCard)
            }
        }

        addPlumeGroup(
            box, pal,
            listOf(
                ChoiceEntry(
                    if (isCustom) t("Выбрано своё фото (заменить)", "Custom photo selected (change)")
                    else t("Выбрать фото из галереи", "Choose photo from gallery"),
                    t("Автоматически сжимается под экран телефона", "Automatically downscaled to screen size"),
                    isCustom,
                    R.drawable.ic_file
                ) {
                    callbacks.onPickWallpaper()
                }
            )
        )
    }

    private fun renderSearchStep(box: LinearLayout, pal: ThemePalette) {
        addPlumeHero(
            box, pal, R.drawable.ic_globe,
            t("Поисковая система", "Search Engine"),
            t(
                "Выберите поиск по умолчанию. Для приватных вкладок его можно задать отдельно в настройках.",
                "Pick your default search engine. Private tabs can use a separate search engine in Settings."
            )
        )
        val current = callbacks.currentSearchEngine()
        val engines = listOf(
            Triple("google", "Google", R.drawable.ic_engine_google),
            Triple("duck_duck_go", "DuckDuckGo", R.drawable.ic_engine_duckduckgo),
            Triple("yandex", t("Яндекс", "Yandex"), R.drawable.ic_engine_yandex),
            Triple("brave", "Brave Search", R.drawable.ic_engine_brave),
            Triple("startpage", "Startpage", R.drawable.ic_engine_startpage),
            Triple("bing", "Bing", R.drawable.ic_engine_bing)
        )
        addPlumeGroup(
            box, pal,
            engines.map { (id, name, icon) ->
                ChoiceEntry(name, null, id == current, iconRes = icon, rawIcon = true) {
                    callbacks.onSelectSearchEngine(id)
                    render()
                }
            }
        )
    }

    private fun renderDefaultBrowserStep(box: LinearLayout, pal: ThemePalette) {
        val isDef = callbacks.isDefaultBrowser()
        addPlumeHero(
            box, pal, R.drawable.ic_shield,
            t("Браузер по умолчанию", "Set as Default Browser"),
            t(
                "Открывайте ссылки из мессенджеров и приложений сразу в Quell — с защитой от рекламы, попапов и встроенным переводчиком.",
                "Open links from apps and messengers directly in Quell — with built-in ad/popup blocking and inline translation."
            )
        )

        val statusCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(17), dp(16), dp(17), dp(16))
            background = GradientDrawable().apply {
                setColor(pal.withAlpha(pal.cardBase, 0.72f))
                cornerRadius = dpf(22)
                setStroke(dp(1), if (isDef) pal.accent else pal.divider)
            }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(dp(4), 0, dp(4), dp(14))
            }
        }
        statusCard.addView(TextView(context).apply {
            text = if (isDef) {
                t("✓ Quell уже установлен браузером по умолчанию", "✓ Quell is set as your default browser")
            } else {
                t("Готово к работе", "Ready to go")
            }
            setTextColor(pal.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            paint.isFakeBoldText = true
        })
        statusCard.addView(TextView(context).apply {
            text = t(
                "• Блокировщик Quell Shield v2 (39 000+ правил, автообновление)\n• Расширения Chrome Web Store, Firefox AMO и UserScripts\n• Встроенный Rust-переводчик страниц без редиректов",
                "• Quell Shield v2 (39,000+ auto-updating ad & popup rules)\n• Chrome Web Store, Firefox AMO extensions & UserScripts\n• Built-in Rust inline page translator (0 MB idle RAM)"
            )
            setTextColor(pal.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setLineSpacing(dpf(4), 1f)
            setPadding(0, dp(8), 0, 0)
        })
        box.addView(statusCard)

        if (!isDef) {
            box.addView(TextView(context).apply {
                text = t("Сделать браузером по умолчанию", "Set as Default Browser")
                setTextColor(pal.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                paint.isFakeBoldText = true
                gravity = Gravity.CENTER
                setPadding(dp(18), dp(14), dp(18), dp(14))
                background = GradientDrawable().apply {
                    cornerRadius = dpf(999)
                    setColor(pal.cardBase)
                    setStroke(dp(1), pal.accent)
                }
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                    setMargins(dp(4), 0, dp(4), dp(4))
                }
                setOnClickListener { callbacks.onRequestDefaultBrowser() }
            })
        }
    }

    private fun asymmetricRadii(tl: Int, tr: Int, br: Int, bl: Int): FloatArray = floatArrayOf(
        dpf(tl), dpf(tl), dpf(tr), dpf(tr), dpf(br), dpf(br), dpf(bl), dpf(bl)
    )

    private fun dpf(v: Int): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics)

    private fun dp(v: Int): Int = (dpf(v) + 0.5f).toInt()
}
