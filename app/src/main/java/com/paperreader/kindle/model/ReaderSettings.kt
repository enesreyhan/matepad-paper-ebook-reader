package com.paperreader.kindle.model

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class SavedThemePreset(
    val name: String,
    val fontFamily: String,
    val customFontPath: String,
    val fontSizeSp: Int,
    val fontWeight: Int,
    val lineHeight: Float,
    val marginPx: Int,
    val textAlign: String,
    val theme: String
)

data class ReaderSettings(
    val fontFamily: String = FONT_SERIF,
    val customFontPath: String = "",
    val fontSizeSp: Int = 20,
    val fontWeight: Int = 400,
    val lineHeight: Float = 1.6f,
    val marginPx: Int = 28,
    val textAlign: String = ALIGN_JUSTIFY,
    val theme: String = THEME_LIGHT,
    val orientation: String = ORIENT_AUTO,
    val showClock: Boolean = true,
    val pageRefreshEvery: Int = 0, // 0 = off, 1 = every page, 5 = every 5 pages
    val stylusOnlyPdf: Boolean = true,
    val autoAnnotationMenu: Boolean = true,
    val footerProgressMode: Int = 0 // 0 = page in book, 1 = mins in chapter, 2 = mins in book, 3 = none
) {
    companion object {
        // Kindle Paperwhite Font Family Choices (Photo #8)
        const val FONT_SERIF = "Georgia, 'Times New Roman', serif" // Bookerly
        const val FONT_BASKERVILLE = "Baskerville, 'Libre Baskerville', Georgia, serif"
        const val FONT_PALATINO = "'Palatino Linotype', Palatino, 'Book Antiqua', serif"
        const val FONT_CAECILIA = "' Rockwell', 'Courier New', Georgia, serif"
        const val FONT_SANS = "sans-serif" // Amazon Ember
        const val FONT_HELVETICA = "'Helvetica Neue', Helvetica, Arial, sans-serif"
        const val FONT_FUTURA = "Futura, 'Century Gothic', sans-serif-medium, sans-serif"
        const val FONT_MONO = "monospace" // OpenDyslexic / Mono
        const val FONT_CUSTOM = "custom"

        const val ALIGN_JUSTIFY = "justify"
        const val ALIGN_LEFT = "left"

        const val THEME_LIGHT = "light"
        const val THEME_WARM = "warm"
        const val THEME_DARK = "dark"

        const val ORIENT_AUTO = "auto"
        const val ORIENT_PORTRAIT = "portrait"
        const val ORIENT_LANDSCAPE = "landscape"

        private const val PREFS = "paper_reader_settings"
        private const val KEY_FONT = "font_family"
        private const val KEY_CUSTOM_FONT = "custom_font_path"
        private const val KEY_SIZE = "font_size"
        private const val KEY_WEIGHT = "font_weight"
        private const val KEY_LINE = "line_height"
        private const val KEY_MARGIN = "margin_px"
        private const val KEY_ALIGN = "text_align"
        private const val KEY_THEME = "theme"
        private const val KEY_ORIENT = "orientation"
        private const val KEY_CLOCK = "show_clock"
        private const val KEY_REFRESH = "page_refresh_every"
        private const val KEY_STYLUS_ONLY = "stylus_only_pdf"
        private const val KEY_AUTO_ANNOTATION = "auto_annotation_menu"
        private const val KEY_FOOTER_MODE = "footer_progress_mode"
        private const val KEY_BRIGHTNESS = "kindle_brightness_level"
        private const val KEY_WARMTH = "kindle_warmth_level"
        private const val KEY_PRESETS = "saved_theme_presets"
        private const val KEY_DEVICE_OWNER = "device_owner_info"
        private const val KEY_APP_PIN = "app_pin_code"
        private const val KEY_GRID_COLS = "library_grid_columns"
        private const val KEY_PDF_SCROLL = "pdf_vertical_scroll_mode"
        private const val KEY_PDF_STYLUS_ACTIVE = "pdf_optional_stylus_enabled"

        fun fontDisplayName(fontFamily: String, customFontPath: String = ""): String {
            return when (fontFamily) {
                FONT_SERIF -> "Bookerly"
                FONT_BASKERVILLE -> "Baskerville"
                FONT_PALATINO -> "Palatino"
                FONT_CAECILIA -> "Caecilia"
                FONT_SANS -> "Amazon Ember"
                FONT_HELVETICA -> "Helvetica"
                FONT_FUTURA -> "Futura"
                FONT_MONO -> "OpenDyslexic / Mono"
                FONT_CUSTOM -> {
                    val name = customFontPath.substringAfterLast('/').substringBeforeLast('.')
                    if (name.isNotBlank()) name else "Custom Font"
                }
                else -> "Bookerly"
            }
        }

        fun load(context: Context): ReaderSettings {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return ReaderSettings(
                fontFamily = prefs.getString(KEY_FONT, FONT_SERIF) ?: FONT_SERIF,
                customFontPath = prefs.getString(KEY_CUSTOM_FONT, "") ?: "",
                fontSizeSp = prefs.getInt(KEY_SIZE, 20),
                fontWeight = prefs.getInt(KEY_WEIGHT, 400),
                lineHeight = prefs.getFloat(KEY_LINE, 1.6f),
                marginPx = prefs.getInt(KEY_MARGIN, 28),
                textAlign = prefs.getString(KEY_ALIGN, ALIGN_JUSTIFY) ?: ALIGN_JUSTIFY,
                theme = prefs.getString(KEY_THEME, THEME_LIGHT) ?: THEME_LIGHT,
                orientation = prefs.getString(KEY_ORIENT, ORIENT_AUTO) ?: ORIENT_AUTO,
                showClock = prefs.getBoolean(KEY_CLOCK, true),
                pageRefreshEvery = prefs.getInt(KEY_REFRESH, 0),
                stylusOnlyPdf = prefs.getBoolean(KEY_STYLUS_ONLY, true),
                autoAnnotationMenu = prefs.getBoolean(KEY_AUTO_ANNOTATION, true),
                footerProgressMode = prefs.getInt(KEY_FOOTER_MODE, 0)
            )
        }

        fun save(context: Context, settings: ReaderSettings) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_FONT, settings.fontFamily)
                .putString(KEY_CUSTOM_FONT, settings.customFontPath)
                .putInt(KEY_SIZE, settings.fontSizeSp)
                .putInt(KEY_WEIGHT, settings.fontWeight)
                .putFloat(KEY_LINE, settings.lineHeight)
                .putInt(KEY_MARGIN, settings.marginPx)
                .putString(KEY_ALIGN, settings.textAlign)
                .putString(KEY_THEME, settings.theme)
                .putString(KEY_ORIENT, settings.orientation)
                .putBoolean(KEY_CLOCK, settings.showClock)
                .putInt(KEY_REFRESH, settings.pageRefreshEvery)
                .putBoolean(KEY_STYLUS_ONLY, settings.stylusOnlyPdf)
                .putBoolean(KEY_AUTO_ANNOTATION, settings.autoAnnotationMenu)
                .putInt(KEY_FOOTER_MODE, settings.footerProgressMode)
                .apply()
        }

        fun getBrightnessLevel(context: Context): Int =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_BRIGHTNESS, 14).coerceIn(0, 24)

        fun setBrightnessLevel(context: Context, level: Int) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(KEY_BRIGHTNESS, level.coerceIn(0, 24))
                .apply()
        }

        fun getWarmthLevel(context: Context): Int =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_WARMTH, 0).coerceIn(0, 24)

        fun setWarmthLevel(context: Context, level: Int) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(KEY_WARMTH, level.coerceIn(0, 24))
                .apply()
        }

        fun loadPresets(context: Context): List<SavedThemePreset> {
            val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_PRESETS, null) ?: return defaultPresets()
            return try {
                val arr = JSONArray(raw)
                (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    SavedThemePreset(
                        name = o.getString("name"),
                        fontFamily = o.optString("fontFamily", FONT_SERIF),
                        customFontPath = o.optString("customFontPath", ""),
                        fontSizeSp = o.optInt("fontSizeSp", 20),
                        fontWeight = o.optInt("fontWeight", 400),
                        lineHeight = o.optDouble("lineHeight", 1.6).toFloat(),
                        marginPx = o.optInt("marginPx", 28),
                        textAlign = o.optString("textAlign", ALIGN_JUSTIFY),
                        theme = o.optString("theme", THEME_LIGHT)
                    )
                }
            } catch (_: Exception) {
                defaultPresets()
            }
        }

        fun savePreset(context: Context, name: String, settings: ReaderSettings) {
            val current = loadPresets(context).filterNot { it.name.equals(name, ignoreCase = true) }.toMutableList()
            current.add(
                0,
                SavedThemePreset(
                    name = name.trim(),
                    fontFamily = settings.fontFamily,
                    customFontPath = settings.customFontPath,
                    fontSizeSp = settings.fontSizeSp,
                    fontWeight = settings.fontWeight,
                    lineHeight = settings.lineHeight,
                    marginPx = settings.marginPx,
                    textAlign = settings.textAlign,
                    theme = settings.theme
                )
            )
            val arr = JSONArray()
            for (p in current) {
                arr.put(
                    JSONObject().apply {
                        put("name", p.name)
                        put("fontFamily", p.fontFamily)
                        put("customFontPath", p.customFontPath)
                        put("fontSizeSp", p.fontSizeSp)
                        put("fontWeight", p.fontWeight)
                        put("lineHeight", p.lineHeight.toDouble())
                        put("marginPx", p.marginPx)
                        put("textAlign", p.textAlign)
                        put("theme", p.theme)
                    }
                )
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_PRESETS, arr.toString())
                .apply()
        }

        fun deletePreset(context: Context, name: String) {
            val current = loadPresets(context).filterNot { it.name.equals(name, ignoreCase = true) }
            val arr = JSONArray()
            for (p in current) {
                arr.put(
                    JSONObject().apply {
                        put("name", p.name)
                        put("fontFamily", p.fontFamily)
                        put("customFontPath", p.customFontPath)
                        put("fontSizeSp", p.fontSizeSp)
                        put("fontWeight", p.fontWeight)
                        put("lineHeight", p.lineHeight.toDouble())
                        put("marginPx", p.marginPx)
                        put("textAlign", p.textAlign)
                        put("theme", p.theme)
                    }
                )
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_PRESETS, arr.toString())
                .apply()
        }

        fun getOwnerInfo(context: Context): String =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_DEVICE_OWNER, "") ?: ""

        fun setOwnerInfo(context: Context, info: String) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_DEVICE_OWNER, info.trim())
                .apply()
        }

        fun getAppPin(context: Context): String =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_APP_PIN, "") ?: ""

        fun setAppPin(context: Context, pin: String) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_APP_PIN, pin.trim())
                .apply()
        }

        fun getLibraryGridColumns(context: Context): Int =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_GRID_COLS, 3).coerceIn(3, 4)

        fun setLibraryGridColumns(context: Context, cols: Int) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(KEY_GRID_COLS, cols.coerceIn(3, 4))
                .apply()
        }

        fun isPdfVerticalScroll(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PDF_SCROLL, true)

        fun setPdfVerticalScroll(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_PDF_SCROLL, enabled)
                .apply()
        }

        fun isPdfStylusActive(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PDF_STYLUS_ACTIVE, false)

        fun setPdfStylusActive(context: Context, active: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_PDF_STYLUS_ACTIVE, active)
                .apply()
        }

        private fun defaultPresets() = listOf(
            SavedThemePreset("Compact", FONT_SERIF, "", 17, 400, 1.35f, 16, ALIGN_JUSTIFY, THEME_LIGHT),
            SavedThemePreset("Standard", FONT_SERIF, "", 20, 400, 1.6f, 28, ALIGN_JUSTIFY, THEME_LIGHT),
            SavedThemePreset("Large", FONT_SERIF, "", 25, 500, 1.75f, 36, ALIGN_LEFT, THEME_LIGHT)
        )
    }
}
