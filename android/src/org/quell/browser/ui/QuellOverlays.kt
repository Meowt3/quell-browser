package org.quell.browser.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.quell.browser.core.BrowserCore
import org.quell.browser.core.ShieldState

/**
 * Translucent Panel Overlay (Bookmarks / History) and Shield & RAM Sheet,
 * matching Quell's approved Demo 5 design tokens (pure white #FFFFFF active pills,
 * #FA111317 backdrop, #F21E2026 cards, zero demo data).
 */
class QuellOverlays(
    private val context: Context,
    private val rootContainer: FrameLayout,
    private val core: BrowserCore,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onOpenUrl(url: String)
        fun onShieldStateChanged(state: ShieldState, reloadActivePage: Boolean)
        fun onRamPresetSelected(preset: String)
        fun currentHost(): String?
        fun activeSessionCount(): Int
        fun totalTabCount(): Int
        fun currentPreset(): String
        fun isCoreOpen(): Boolean
        fun onVisibilityChanged(anyVisible: Boolean)
    }

    private var panelOverlay: FrameLayout? = null
    private var panelCol: LinearLayout? = null
    private var panelList: LinearLayout? = null
    private var tabBookmarksBtn: TextView? = null
    private var tabHistoryBtn: TextView? = null
    private var btnClearHistory: TextView? = null
    private var showingHistory: Boolean = false

    private var shieldOverlay: FrameLayout? = null
    private var shieldCol: LinearLayout? = null
    private var shieldBody: LinearLayout? = null

    private var topInset: Int = 0
    private var bottomInset: Int = 0

    fun updateInsets(statusTop: Int, navBottom: Int) {
        topInset = statusTop
        bottomInset = navBottom
        panelCol?.setPadding(dp(16), topInset + dp(16), dp(16), bottomInset + dp(16))
        shieldCol?.setPadding(dp(16), topInset + dp(16), dp(16), bottomInset + dp(16))
    }

    fun isAnyVisible(): Boolean =
        panelOverlay?.visibility == View.VISIBLE || shieldOverlay?.visibility == View.VISIBLE

    fun closeAll() {
        panelOverlay?.visibility = View.GONE
        shieldOverlay?.visibility = View.GONE
        callbacks.onVisibilityChanged(false)
    }

    // --- Bookmarks & History Panel ---

    fun openPanel(startOnHistory: Boolean = false) {
        shieldOverlay?.visibility = View.GONE
        if (panelOverlay == null) {
            buildPanelOverlay()
        }
        showingHistory = startOnHistory
        refreshPanel()
        panelOverlay?.visibility = View.VISIBLE
        callbacks.onVisibilityChanged(true)
    }

    private fun buildPanelOverlay() {
        val overlay = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#FA111317"))
            isClickable = true
            isFocusable = true
            visibility = View.GONE
        }

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), topInset + dp(16), dp(16), bottomInset + dp(16))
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

        val title = TextView(context).apply {
            text = "Панель"
            setTextColor(Color.parseColor("#FFEEF0F4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val clearBtn = TextView(context).apply {
            text = "Очистить"
            contentDescription = "Очистить историю посещений"
            setTextColor(Color.parseColor("#FF9397A3"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            visibility = View.GONE
            setOnClickListener {
                AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Очистить историю?")
                    .setMessage("Все записи истории посещений будут удалены.")
                    .setPositiveButton("Очистить") { _, _ ->
                        if (callbacks.isCoreOpen()) {
                            core.clearHistory()
                            refreshPanel()
                        }
                    }
                    .setNegativeButton("Отмена", null)
                    .show()
            }
        }

        val closeBtn = TextView(context).apply {
            text = "×"
            contentDescription = "Закрыть панель"
            setTextColor(Color.parseColor("#FF9397A3"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            setOnClickListener {
                overlay.visibility = View.GONE
                callbacks.onVisibilityChanged(isAnyVisible())
            }
        }

        header.addView(title)
        header.addView(clearBtn)
        header.addView(closeBtn)
        col.addView(header)

        // Capsule switcher (Bookmarks | History)
        val switcher = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F21E2026"))
                cornerRadius = dp(999).toFloat()
                setStroke(dp(1), Color.parseColor("#24FFFFFF"))
            }
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(44)
            ).apply { bottomMargin = dp(12) }
        }

        val bBtn = TextView(context).apply {
            text = "Закладки"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            setOnClickListener {
                showingHistory = false
                refreshPanel()
            }
        }
        val hBtn = TextView(context).apply {
            text = "История"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            setOnClickListener {
                showingHistory = true
                refreshPanel()
            }
        }
        switcher.addView(bBtn)
        switcher.addView(hBtn)
        col.addView(switcher)

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(list)
        col.addView(scroll)

        overlay.addView(col)
        rootContainer.addView(
            overlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        panelOverlay = overlay
        panelCol = col
        panelList = list
        tabBookmarksBtn = bBtn
        tabHistoryBtn = hBtn
        btnClearHistory = clearBtn
    }

    private fun refreshPanel() {
        val list = panelList ?: return
        styleCapsuleTab(tabBookmarksBtn, !showingHistory)
        styleCapsuleTab(tabHistoryBtn, showingHistory)
        btnClearHistory?.visibility = if (showingHistory) View.VISIBLE else View.GONE

        list.removeAllViews()
        if (!showingHistory) {
            val bookmarks = core.listBookmarks(100)
            if (bookmarks.isEmpty()) {
                list.addView(emptyStateText("Закладок пока нет — добавьте страницу через меню ⋮"))
                return
            }
            for (b in bookmarks) {
                list.addView(
                    buildLinkCard(
                        primary = b.title.ifBlank { b.url },
                        secondary = b.url,
                        onOpen = {
                            panelOverlay?.visibility = View.GONE
                            callbacks.onVisibilityChanged(isAnyVisible())
                            callbacks.onOpenUrl(b.url)
                        },
                        onRemove = {
                            core.toggleBookmark(b.url, b.title)
                            refreshPanel()
                        }
                    )
                )
            }
        } else {
            val history = core.listHistory("", 100)
            if (history.isEmpty()) {
                list.addView(emptyStateText("История посещений пуста"))
                return
            }
            for (h in history) {
                list.addView(
                    buildLinkCard(
                        primary = h.title.ifBlank { h.url },
                        secondary = "${h.url} • ${h.visitCount}×",
                        onOpen = {
                            panelOverlay?.visibility = View.GONE
                            callbacks.onVisibilityChanged(isAnyVisible())
                            callbacks.onOpenUrl(h.url)
                        },
                        onRemove = null
                    )
                )
            }
        }
    }

    // --- Shield & RAM Preset Sheet ---

    fun openShieldSheet() {
        panelOverlay?.visibility = View.GONE
        if (shieldOverlay == null) {
            buildShieldOverlay()
        }
        refreshShieldSheet()
        shieldOverlay?.visibility = View.VISIBLE
        callbacks.onVisibilityChanged(true)
    }

    private fun buildShieldOverlay() {
        val overlay = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#FA111317"))
            isClickable = true
            isFocusable = true
            visibility = View.GONE
        }

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), topInset + dp(16), dp(16), bottomInset + dp(16))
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
        val title = TextView(context).apply {
            text = "Щит Quell и память"
            setTextColor(Color.parseColor("#FFEEF0F4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = TextView(context).apply {
            text = "×"
            contentDescription = "Закрыть окно защиты"
            setTextColor(Color.parseColor("#FF9397A3"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            setOnClickListener {
                overlay.visibility = View.GONE
                callbacks.onVisibilityChanged(isAnyVisible())
            }
        }
        header.addView(title)
        header.addView(closeBtn)
        col.addView(header)

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body)
        col.addView(scroll)

        overlay.addView(col)
        rootContainer.addView(
            overlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        shieldOverlay = overlay
        shieldCol = col
        shieldBody = body
    }

    private fun refreshShieldSheet() {
        val body = shieldBody ?: return
        body.removeAllViews()

        val host = callbacks.currentHost()
        val state = core.getShieldState(host)

        // Stat card
        body.addView(
            buildInfoCard(
                "Заблокировано рекламы и трекеров: ${state.totalBlocked}",
                "Правил в Rust-ядре: ${state.ruleCount} • Вкладок: ${callbacks.totalTabCount()} • Живых сессий: ${callbacks.activeSessionCount()}"
            )
        )

        // Global Shield toggle
        body.addView(
            buildToggleCard(
                title = "Блокировщик рекламы и трекеров",
                subtitle = if (state.enabled) "Активен (EasyList + EasyPrivacy + RuAdList + ETP Strict)" else "Отключён глобально",
                isActive = state.enabled,
                onClick = {
                    val updated = core.toggleShieldGlobal()
                    callbacks.onShieldStateChanged(updated, reloadActivePage = true)
                    refreshShieldSheet()
                }
            )
        )

        // Per-site toggle
        if (!host.isNullOrBlank()) {
            val siteProtected = state.enabled && !state.hostWhitelisted
            val subtitle = when {
                !state.enabled -> "Глобальная защита отключена"
                state.hostWhitelisted -> "Сайт в исключениях"
                else -> "Реклама и трекеры блокируются"
            }
            body.addView(
                buildToggleCard(
                    title = "Защита для $host",
                    subtitle = subtitle,
                    isActive = siteProtected,
                    onClick = {
                        if (!state.enabled) return@buildToggleCard
                        val updated = core.toggleShieldSite(host)
                        callbacks.onShieldStateChanged(updated, reloadActivePage = true)
                        refreshShieldSheet()
                    }
                )
            )
        }

        // RAM / Fission preset toggle
        val isMinRam = callbacks.currentPreset() == "min_ram"
        body.addView(
            buildToggleCard(
                title = "Режим ОЗУ: ${if (isMinRam) "Минимум ОЗУ" else "Баланс"}",
                subtitle = if (isMinRam) {
                    "До 2 живых вкладок, Fission выкл (−100 МБ). Нажмите для «Баланс»"
                } else {
                    "До 3 живых вкладок, Fission вкл (изоляция сайтов). Нажмите для «Минимум ОЗУ»"
                },
                isActive = isMinRam,
                pillLabel = if (isMinRam) "МИН" else "БАЛАНС",
                onClick = {
                    val next = if (isMinRam) "balance" else "min_ram"
                    callbacks.onRamPresetSelected(next)
                    refreshShieldSheet()
                }
            )
        )
    }

    private fun styleCapsuleTab(btn: TextView?, active: Boolean) {
        if (btn == null) return
        if (active) {
            btn.setTextColor(Color.parseColor("#FF0C0D10"))
            btn.background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(999).toFloat()
            }
        } else {
            btn.setTextColor(Color.parseColor("#FF9397A3"))
            btn.background = null
        }
    }

    private fun buildInfoCard(primary: String, secondary: String): View =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = cardDrawable(false)
            layoutParams = cardLayoutParams()
            addView(TextView(context).apply {
                text = primary
                setTextColor(Color.parseColor("#FFEEF0F4"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            })
            addView(TextView(context).apply {
                text = secondary
                setTextColor(Color.parseColor("#FF9397A3"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(4), 0, 0)
            })
        }

    private fun buildToggleCard(
        title: String,
        subtitle: String,
        isActive: Boolean,
        pillLabel: String? = null,
        onClick: () -> Unit
    ): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(12), dp(14), dp(12))
        background = cardDrawable(isActive)
        layoutParams = cardLayoutParams()
        setOnClickListener { onClick() }

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(context).apply {
            text = title
            setTextColor(Color.parseColor("#FFEEF0F4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
        })
        textCol.addView(TextView(context).apply {
            text = subtitle
            setTextColor(Color.parseColor("#FF9397A3"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(2), dp(8), 0)
        })

        val showWhitePill = pillLabel != null || isActive
        val pill = TextView(context).apply {
            text = pillLabel ?: if (isActive) "ВКЛ" else "ВЫКЛ"
            setTextColor(if (showWhitePill) Color.parseColor("#FF0C0D10") else Color.parseColor("#FF9397A3"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                setColor(if (showWhitePill) Color.WHITE else Color.parseColor("#33FFFFFF"))
                cornerRadius = dp(999).toFloat()
            }
        }
        addView(textCol)
        addView(pill)
    }

    private fun buildLinkCard(
        primary: String,
        secondary: String,
        onOpen: () -> Unit,
        onRemove: (() -> Unit)?
    ): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(10), dp(10), dp(10))
        background = cardDrawable(false)
        layoutParams = cardLayoutParams()
        setOnClickListener { onOpen() }

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(context).apply {
            text = primary
            setTextColor(Color.parseColor("#FFEEF0F4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        col.addView(TextView(context).apply {
            text = secondary
            setTextColor(Color.parseColor("#FF9397A3"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        addView(col)

        if (onRemove != null) {
            addView(TextView(context).apply {
                text = "×"
                contentDescription = "Удалить закладку"
                setTextColor(Color.parseColor("#FF9397A3"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                setOnClickListener { onRemove() }
            })
        }
    }

    private fun emptyStateText(msg: String): View = TextView(context).apply {
        text = msg
        setTextColor(Color.parseColor("#FF9397A3"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        gravity = Gravity.CENTER
        setPadding(dp(20), dp(40), dp(20), dp(40))
    }

    private fun cardDrawable(highlighted: Boolean): GradientDrawable = GradientDrawable().apply {
        setColor(Color.parseColor("#F21E2026"))
        cornerRadius = dp(16).toFloat()
        setStroke(dp(1), if (highlighted) Color.WHITE else Color.parseColor("#24FFFFFF"))
    }

    private fun cardLayoutParams(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = dp(8) }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()
}
