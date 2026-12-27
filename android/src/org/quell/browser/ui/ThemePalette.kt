package org.quell.browser.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import android.view.View
import org.quell.browser.core.ThemeConfig
import java.io.File
import java.io.FileOutputStream

/**
 * Approved Quell Plume design tokens (Dark / OLED / Light), 5 accent options,
 * Android 12+ RenderEffect blur helper, and memory-safe wallpaper downscaler
 * (uses inSampleSize so 12MP photos never allocate a 48 MB JVM Bitmap).
 */
data class ThemePalette(
    val isLight: Boolean,
    val bg: Int,
    val wpCenter: Int,
    val wpMid: Int,
    val wpEdge: Int,
    val chromeBase: Int,
    val sheetBase: Int,
    val cardBase: Int,
    val textPrimary: Int,
    val textMuted: Int,
    val divider: Int,
    val dividerStrong: Int,
    val accent: Int,
    val accentOn: Int,
    val uiAlpha: Float,
    val wpDim: Float
) {
    fun withAlpha(color: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0.25f, 1.0f) * 255f).toInt()
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }

    val chromeFill: Int get() = withAlpha(chromeBase, uiAlpha)
    val sheetFill: Int get() = withAlpha(sheetBase, maxOf(uiAlpha, 0.985f))
    val cardFill: Int get() = withAlpha(cardBase, maxOf(uiAlpha, 0.96f))

    companion object {
        val ACCENTS = listOf(
            "#ffffff" to "Нейтральный",
            "#b8caff" to "Голубой",
            "#b8ecd6" to "Мятный",
            "#dec5ff" to "Сиреневый",
            "#ffbf9d" to "Персиковый"
        )

        fun from(cfg: ThemeConfig): ThemePalette {
            val mode = cfg.theme.lowercase()
            val accentRaw = cfg.accent.lowercase()
            val parsedAccent = try {
                Color.parseColor(accentRaw)
            } catch (_: Exception) {
                Color.WHITE
            }
            val effectiveAccent = if (mode == "light" && (accentRaw == "#ffffff" || accentRaw == "#fff")) {
                Color.parseColor("#FF14161C")
            } else {
                parsedAccent
            }
            val accentOn = if (luminance(effectiveAccent) > 0.55) {
                Color.parseColor("#FF0C0D10")
            } else {
                Color.WHITE
            }
            return when (mode) {
                "oled" -> ThemePalette(
                    isLight = false,
                    bg = Color.parseColor("#FF000000"),
                    wpCenter = Color.parseColor("#FF121317"),
                    wpMid = Color.parseColor("#FF0A0B0E"),
                    wpEdge = Color.parseColor("#FF000000"),
                    chromeBase = Color.parseColor("#FF0C0D10"),
                    sheetBase = Color.parseColor("#FF09090C"),
                    cardBase = Color.parseColor("#FF14161B"),
                    textPrimary = Color.parseColor("#FFEEF0F4"),
                    textMuted = Color.parseColor("#FF9397A3"),
                    divider = Color.parseColor("#1CFFFFFF"),
                    dividerStrong = Color.parseColor("#29FFFFFF"),
                    accent = effectiveAccent,
                    accentOn = accentOn,
                    uiAlpha = cfg.uiAlpha.coerceIn(0.25f, 1.0f),
                    wpDim = cfg.wpDim.coerceIn(0.0f, 0.7f)
                )
                "light" -> ThemePalette(
                    isLight = true,
                    bg = Color.parseColor("#FFF2F3F7"),
                    wpCenter = Color.parseColor("#FFEAECEF"),
                    wpMid = Color.parseColor("#FFE1E4EA"),
                    wpEdge = Color.parseColor("#FFD7DBE2"),
                    chromeBase = Color.parseColor("#FFF2F3F7"),
                    sheetBase = Color.parseColor("#FFFAFBFD"),
                    cardBase = Color.parseColor("#FFE7E9F0"),
                    textPrimary = Color.parseColor("#FF14161C"),
                    textMuted = Color.parseColor("#FF5D6270"),
                    divider = Color.parseColor("#1C14161C"),
                    dividerStrong = Color.parseColor("#2914161C"),
                    accent = effectiveAccent,
                    accentOn = accentOn,
                    uiAlpha = cfg.uiAlpha.coerceIn(0.25f, 1.0f),
                    wpDim = cfg.wpDim.coerceIn(0.0f, 0.7f)
                )
                else -> ThemePalette(
                    isLight = false,
                    bg = Color.parseColor("#FF090A0C"),
                    wpCenter = Color.parseColor("#FF2A2C30"),
                    wpMid = Color.parseColor("#FF212226"),
                    wpEdge = Color.parseColor("#FF1A1B1F"),
                    chromeBase = Color.parseColor("#FF1B1C20"),
                    sheetBase = Color.parseColor("#FF111317"),
                    cardBase = Color.parseColor("#FF1E2026"),
                    textPrimary = Color.parseColor("#FFEEF0F4"),
                    textMuted = Color.parseColor("#FF9397A3"),
                    divider = Color.parseColor("#18FFFFFF"),
                    dividerStrong = Color.parseColor("#24FFFFFF"),
                    accent = effectiveAccent,
                    accentOn = accentOn,
                    uiAlpha = cfg.uiAlpha.coerceIn(0.25f, 1.0f),
                    wpDim = cfg.wpDim.coerceIn(0.0f, 0.7f)
                )
            }
        }

        private fun luminance(color: Int): Double {
            val r = Color.red(color) / 255.0
            val g = Color.green(color) / 255.0
            val b = Color.blue(color) / 255.0
            return 0.2126 * r + 0.7152 * g + 0.0722 * b
        }

        fun applyOptionalBlur(view: View?, enabled: Boolean, radiusPx: Float = 24f) {
            if (view == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
            view.setRenderEffect(
                if (enabled) RenderEffect.createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP) else null
            )
        }

        /**
         * Downscales a user-chosen wallpaper image directly via inSampleSize without allocating
         * the full-resolution photo in JVM memory, writes compressed WebP to filesDir/wallpaper.webp.
         */
        fun saveDownscaledWallpaper(context: Context, sourceUri: Uri): String? {
            return try {
                val dm = context.resources.displayMetrics
                val targetW = dm.widthPixels.coerceIn(720, 1440)
                val targetH = dm.heightPixels.coerceIn(1280, 3200)

                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(sourceUri)?.use { input ->
                    BitmapFactory.decodeStream(input, null, bounds)
                }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

                val maxSide = 4096
                var sample = 1
                while (
                    (bounds.outWidth / (sample * 2) >= targetW && bounds.outHeight / (sample * 2) >= targetH) ||
                    (bounds.outWidth / sample > maxSide || bounds.outHeight / sample > maxSide)
                ) {
                    sample *= 2
                }
                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                val decoded = context.contentResolver.openInputStream(sourceUri)?.use { input ->
                    BitmapFactory.decodeStream(input, null, decodeOpts)
                } ?: return null

                val outFile = File(context.filesDir, "wallpaper.webp")
                val tmpFile = File(context.filesDir, "wallpaper.webp.tmp")
                val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    @Suppress("DEPRECATION")
                    Bitmap.CompressFormat.WEBP
                }
                val ok = FileOutputStream(tmpFile).use { fos ->
                    decoded.compress(fmt, 82, fos)
                }
                decoded.recycle()
                if (!ok || !tmpFile.exists() || tmpFile.length() == 0L) {
                    tmpFile.delete()
                    return null
                }
                if (outFile.exists()) outFile.delete()
                if (!tmpFile.renameTo(outFile)) {
                    tmpFile.copyTo(outFile, overwrite = true)
                    tmpFile.delete()
                }
                outFile.absolutePath
            } catch (e: Exception) {
                android.util.Log.e("QuellDiag", "saveDownscaledWallpaper failed: ${e.message}", e)
                null
            }
        }
    }
}
