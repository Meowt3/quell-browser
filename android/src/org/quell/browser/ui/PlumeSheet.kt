package org.quell.browser.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.quell.browser.R

/** Native Demo 8 ("Quell · Перо") sheet/popup primitive with asymmetric radii, drag handle, hero & grouped cards. */
internal class PlumeSheet(
    private val context: Context,
    private val pal: ThemePalette,
    title: String,
    private val secure: Boolean,
    private val track: (AlertDialog) -> Unit
) {
    companion object {
        fun styleSwitch(sw: android.widget.Switch, pal: ThemePalette, checked: Boolean) {
            val enabledTrack = if (checked) {
                pal.accent
            } else if (pal.isLight) {
                0xFF727785.toInt()
            } else {
                0xFF9AA5BA.toInt()
            }
            val disabledTrack = pal.withAlpha(enabledTrack, 0.40f)
            // The platform draws the track translucent and the thumb partly over the card.
            val enabledThumb = when {
                checked && !pal.isLight -> pal.accent
                checked -> pal.accentOn
                else -> Color.WHITE
            }
            val disabledThumb = pal.withAlpha(enabledThumb, 0.55f)
            val states = arrayOf(
                intArrayOf(android.R.attr.state_enabled),
                intArrayOf(-android.R.attr.state_enabled)
            )
            sw.trackTintList = android.content.res.ColorStateList(states, intArrayOf(enabledTrack, disabledTrack))
            sw.thumbTintList = android.content.res.ColorStateList(states, intArrayOf(enabledThumb, disabledThumb))
        }
    }

    data class Shortcut(
        val label: String,
        val icon: Int,
        val highlighted: Boolean = false,
        val description: String = label
    )

    private val root = column()
    private val handle = View(context)
    private val scroll = ScrollView(context).apply { isVerticalScrollBarEnabled = false }
    private val body = column()
    private val header = line()
    private val dialog = AlertDialog.Builder(context).setView(root.apply {
        addView(scroll.apply { addView(body) }, LinearLayout.LayoutParams(-1, -2))
    }).create()
    private var insetTop = 0
    private var insetBottom = 0
    private var insetLeft = 0
    private var insetRight = 0
    private var hasBack = false

    private fun dp(value: Int) = (context.resources.displayMetrics.density * value + .5f).toInt()
    private fun dpf(value: Int) = context.resources.displayMetrics.density * value
    private fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private fun line() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun text(label: String, size: Float, color: Int = pal.textPrimary, medium: Boolean = false) = TextView(context).apply {
        text = label
        textSize = size
        setTextColor(color)
        if (medium) paint.isFakeBoldText = true
    }
    private fun icon(res: Int, size: Int = 21, tint: Int = pal.textPrimary) = ImageView(context).apply {
        setImageResource(res)
        setColorFilter(tint)
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
    }
    private fun coloredIcon(res: Int, size: Int = 22) = ImageView(context).apply {
        setImageResource(res)
        scaleType = ImageView.ScaleType.FIT_CENTER
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, dpf(5))
            }
        }
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
    }
    private fun bitmapIcon(bmp: Bitmap, size: Int = 22) = ImageView(context).apply {
        setImageBitmap(bmp)
        scaleType = ImageView.ScaleType.FIT_CENTER
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, dpf(5))
            }
        }
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
    }
    private fun flexible(height: Int = -2) = LinearLayout.LayoutParams(0, height, 1f)
    private fun View.action(block: () -> Unit) {
        setOnClickListener { dialog.dismiss(); block() }
    }

    private fun asymmetricRadii(tl: Int, tr: Int, br: Int, bl: Int): FloatArray = floatArrayOf(
        dpf(tl), dpf(tl), dpf(tr), dpf(tr), dpf(br), dpf(br), dpf(bl), dpf(bl)
    )

    fun insets(top: Int, bottom: Int, left: Int, right: Int) {
        insetTop = top
        insetBottom = bottom
        insetLeft = left
        insetRight = right
    }

    fun backButton(onBack: () -> Unit) {
        hasBack = true
        header.addView(icon(R.drawable.ic_chevron_left, 22).apply {
            contentDescription = "Назад"
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(11), dp(11), dp(11), dp(11))
            action(onBack)
        }, 0, LinearLayout.LayoutParams(dp(44), dp(44)))
        // A system gesture cancels the dialog without sending a KEYCODE_BACK.
        // Explicit actions use dismiss(), which must not reopen the parent.
        dialog.setOnCancelListener { onBack() }
    }

    fun addButton(block: () -> Unit) {
        header.addView(text("＋", 21f, pal.textPrimary).apply {
            contentDescription = "Добавить расширение"
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pal.dividerStrong)
            }
            action(block)
        }, header.childCount - 1, LinearLayout.LayoutParams(dp(38), dp(38)).apply { rightMargin = dp(4) })
    }

    init {
        val isWordmark = title == "Quell"
        handle.background = GradientDrawable().apply {
            setColor(pal.withAlpha(pal.textMuted, 0.38f))
            cornerRadius = dpf(8)
        }
        handle.visibility = View.GONE
        root.addView(handle, 0, LinearLayout.LayoutParams(dp(28), dp(3)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(9)
        })
        body.setPadding(dp(12), dp(2), dp(12), dp(12))
        root.addView(header.apply {
            setPadding(dp(if (isWordmark) 19 else 18), dp(if (isWordmark) 12 else 10), dp(10), dp(6))
            if (isWordmark) addView(icon(R.drawable.ic_quell_mark, 31))
            addView(text(title, if (isWordmark) 23f else 21f, medium = true).apply {
                setPadding(dp(if (isWordmark) 7 else 4), 0, 0, 0)
            }, flexible())
            addView(text("×", 24f, pal.textMuted).apply {
                contentDescription = "Закрыть"
                gravity = Gravity.CENTER
                action {}
            }, dp(48), dp(48))
        }, 1)
    }

    fun divider() {
        body.addView(View(context).apply { setBackgroundColor(pal.divider) },
            LinearLayout.LayoutParams(-1, dp(1)).apply { setMargins(dp(14), dp(6), dp(14), dp(6)) })
    }

    fun caption(label: String) {
        body.addView(text(label, 12.5f, pal.textMuted).apply {
            setPadding(dp(10), dp(4), dp(10), dp(10))
        })
    }

    fun choice(label: String, selected: Boolean, iconRes: Int? = null, click: () -> Unit) {
        body.addView(line().apply {
            minimumHeight = dp(48)
            setPadding(dp(12), 0, dp(12), 0)
            if (iconRes != null) {
                addView(coloredIcon(iconRes, 22).apply {
                    (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(12)
                })
            }
            addView(text(label, 15f, if (selected) pal.textPrimary else pal.textMuted, medium = selected), flexible())
            if (selected) addView(text("✓", 18f, pal.accent))
            isSelected = selected
            action(click)
        })
    }

    fun heroCard(label: String, image: Int, detail: String, click: () -> Unit) {
        body.addView(column().apply {
            setPadding(dp(17), dp(18), dp(17), dp(18))
            background = GradientDrawable().apply {
                setColor(pal.cardBase)
                cornerRadii = asymmetricRadii(24, 24, 24, 10)
                setStroke(dp(1), pal.divider)
            }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(dp(4), dp(6), dp(4), dp(12))
            }
            addView(line().apply {
                addView(icon(image, 22, pal.textPrimary))
                addView(text(label, 17f, pal.textPrimary, medium = true).apply {
                    setPadding(dp(12), 0, 0, 0)
                }, flexible())
                addView(text("›", 21f, pal.textMuted))
            })
            addView(text(detail, 13f, pal.textMuted).apply {
                setPadding(dp(34), dp(4), 0, 0)
            })
            action(click)
        })
    }

    data class GroupRow(
        val label: String,
        val image: Int,
        val detail: String? = null,
        val danger: Boolean = false,
        val tint: Int? = null,
        val rawColor: Boolean = false,
        val onClick: () -> Unit
    )

    fun group(items: List<GroupRow>) {
        val box = column().apply {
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
                box.addView(View(context).apply { setBackgroundColor(pal.divider) },
                    LinearLayout.LayoutParams(-1, dp(1)).apply { setMargins(dp(52), 0, dp(14), 0) })
            }
            val rowTint = item.tint ?: if (item.danger) Color.parseColor("#FFF08181") else pal.textPrimary
            box.addView(line().apply {
                minimumHeight = dp(54)
                setPadding(dp(17), dp(10), dp(15), dp(10))
                addView(if (item.rawColor) coloredIcon(item.image, 21) else icon(item.image, 21, rowTint))
                addView(column().apply {
                    setPadding(dp(14), 0, dp(6), 0)
                    addView(text(item.label, 15f, if (item.danger) Color.parseColor("#FFF08181") else pal.textPrimary))
                    if (!item.detail.isNullOrBlank()) addView(text(item.detail, 12f, pal.textMuted))
                }, flexible())
                addView(text("›", 20f, pal.textMuted))
                action(item.onClick)
            })
        }
        body.addView(box)
    }

    fun row(
        label: String,
        image: Int,
        detail: String? = null,
        danger: Boolean = false,
        showChevron: Boolean = true,
        pillContainer: Boolean = false,
        bitmap: Bitmap? = null,
        click: () -> Unit
    ) {
        val tint = if (danger) Color.parseColor("#FFF08181") else pal.textPrimary
        val r = line().apply {
            minimumHeight = dp(48)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            if (pillContainer) {
                background = GradientDrawable().apply {
                    setColor(pal.divider)
                    cornerRadius = dpf(18)
                }
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                    setMargins(dp(2), dp(6), dp(2), dp(2))
                }
            }
            addView(if (bitmap != null) bitmapIcon(bitmap, 22) else icon(image, 20, tint))
            addView(column().apply {
                setPadding(dp(13), 0, dp(6), 0)
                addView(text(label, 14.5f, tint))
                if (!detail.isNullOrBlank()) addView(text(detail, 12f, pal.textMuted))
            }, flexible())
            if (showChevron) addView(text("›", 20f, pal.textMuted))
            action(click)
        }
        body.addView(r)
    }

    fun switchRow(
        label: String,
        image: Int,
        checked: Boolean,
        detail: String? = null,
        enabled: Boolean = true,
        bitmap: Bitmap? = null,
        onLabelClick: (() -> Unit)? = null,
        onDelete: (() -> Unit)? = null,
        onToggle: (Boolean) -> Unit
    ) {
        body.addView(line().apply {
            minimumHeight = dp(56)
            setPadding(dp(10), dp(8), dp(6), dp(8))
            alpha = if (enabled) 1f else 0.55f
            val leftPart = line().apply {
                addView(if (bitmap != null) bitmapIcon(bitmap, 22) else icon(image))
                addView(column().apply {
                    setPadding(dp(13), 0, dp(6), 0)
                    addView(text(label, 14.5f))
                    if (!detail.isNullOrBlank()) addView(text(detail, 11.5f, pal.textMuted))
                }, flexible())
                if (onLabelClick != null) action(onLabelClick)
            }
            addView(leftPart, flexible())
            if (onDelete != null) {
                addView(icon(R.drawable.ic_trash, 19, Color.parseColor("#FFF08181")).apply {
                    contentDescription = "Удалить $label"
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    setPadding(dp(11), dp(11), dp(11), dp(11))
                    action(onDelete)
                }, LinearLayout.LayoutParams(dp(42), dp(42)))
            }
            addView(android.widget.Switch(context).apply {
                isChecked = checked
                isEnabled = enabled
                // Explicit contrast on dark/OLED/light sheets.
                styleSwitch(this, pal, checked)
                minimumWidth = dp(48)
                contentDescription = label
                minimumHeight = dp(48)
                var reverting = false
                setOnCheckedChangeListener { button, isNowChecked ->
                    if (reverting || isNowChecked == checked) return@setOnCheckedChangeListener
                    reverting = true
                    button.isChecked = checked
                    reverting = false
                    dialog.dismiss()
                    onToggle(isNowChecked)
                }
            })
        })
    }

    fun buttons(normal: () -> Unit, privateTab: () -> Unit) {
        body.addView(line().apply {
            setPadding(dp(2), dp(2), dp(2), dp(4))
            val privTint = if (pal.isLight) Color.parseColor("#FF7954C5") else Color.parseColor("#FFC9B3FF")
            addView(line().apply {
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(pal.accent)
                    cornerRadii = asymmetricRadii(22, 22, 22, 8)
                }
                addView(text("＋  Новая вкладка", 14f, pal.accentOn, medium = true))
                action(normal)
            }, LinearLayout.LayoutParams(0, dp(48), 1.14f).apply { rightMargin = dp(7) })
            addView(line().apply {
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(pal.cardBase)
                    cornerRadii = asymmetricRadii(22, 22, 22, 8)
                    setStroke(dp(1), pal.divider)
                }
                addView(icon(R.drawable.ic_private, 18, privTint))
                addView(text("Приватная", 14f, pal.textPrimary, medium = true).apply {
                    setPadding(dp(7), 0, 0, 0)
                })
                action(privateTab)
            }, LinearLayout.LayoutParams(0, dp(48), 1f))
        })
    }

    fun pageActionStrip(items: List<Shortcut>, onClick: (Int) -> Unit) {
        body.addView(line().apply {
            setPadding(dp(4), dp(2), dp(4), dp(2))
            background = GradientDrawable().apply {
                setColor(pal.divider)
                cornerRadius = dpf(18)
            }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(dp(2), dp(6), dp(2), dp(2))
            }
            for ((index, item) in items.withIndex()) {
                val tint = if (item.highlighted) pal.accent else pal.textPrimary
                addView(column().apply {
                    contentDescription = item.description
                    gravity = Gravity.CENTER
                    setPadding(0, dp(9), 0, dp(8))
                    addView(icon(item.icon, 20, tint))
                    addView(text(item.label, 10.5f, if (item.highlighted) pal.accent else pal.textMuted).apply {
                        gravity = Gravity.CENTER
                        setPadding(0, dp(4), 0, 0)
                    })
                    action { onClick(index) }
                }, flexible())
            }
        })
    }

    fun shortcuts(items: List<Pair<String, Int>>, onClick: (Int) -> Unit) {
        shortcutsDetailed(items.map { Shortcut(it.first, it.second) }, onClick)
    }

    fun shortcutsDetailed(items: List<Shortcut>, onClick: (Int) -> Unit) {
        body.addView(line().apply {
            for ((index, item) in items.withIndex()) {
                val tint = if (item.highlighted) pal.accent else pal.textPrimary
                addView(column().apply {
                    contentDescription = item.description
                    gravity = Gravity.CENTER
                    setPadding(0, dp(12), 0, dp(9))
                    addView(icon(item.icon, 22, tint))
                    addView(text(item.label, 11f, if (item.highlighted) pal.accent else pal.textMuted).apply {
                        gravity = Gravity.CENTER
                        setPadding(0, dp(5), 0, 0)
                    })
                    action { onClick(index) }
                }, flexible())
            }
        })
    }

    fun show(atTop: Boolean = false, full: Boolean = false) {
        val window = dialog.window ?: return
        if (secure) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.setGravity(if (atTop) Gravity.TOP else Gravity.BOTTOM)
        window.setDimAmount(if (full) 0f else .44f)
        dialog.setCanceledOnTouchOutside(!hasBack)
        dialog.show()
        if (full) {
            handle.visibility = View.GONE
            (scroll.layoutParams as? LinearLayout.LayoutParams)?.apply {
                height = 0
                weight = 1f
                scroll.layoutParams = this
            }
            scroll.clipToPadding = true
            root.setPadding(insetLeft, insetTop, insetRight, maxOf(insetBottom, dp(24)) + dp(8))
            root.background = ColorDrawable(pal.bg)
            body.setPadding(dp(12), dp(4), dp(12), dp(16))
            window.setBackgroundDrawable(ColorDrawable(pal.bg))
            window.setLayout(-1, -1)
            window.attributes = window.attributes.apply { y = 0 }
        } else {
            handle.visibility = if (atTop) View.GONE else View.VISIBLE
            root.background = GradientDrawable().apply {
                // Keep page text from showing through the picker.
                setColor(pal.sheetBase)
                cornerRadii = if (atTop) {
                    asymmetricRadii(28, 10, 28, 28)
                } else {
                    asymmetricRadii(30, 30, 30, 12)
                }
                setStroke(dp(1), pal.dividerStrong)
            }
            val w = (context.resources.displayMetrics.widthPixels - dp(20)).coerceIn(dp(220), dp(490))
            window.setLayout(w, -2)
            window.attributes = window.attributes.apply {
                y = if (atTop) insetTop + dp(56) else maxOf(insetBottom, dp(12))
            }
        }
        track(dialog)
    }
}
