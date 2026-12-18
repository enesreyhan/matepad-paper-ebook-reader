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
    val stylusOnlyPdf: Boolean = true
) {
    companion object {
        const val FONT_SERIF = "Georgia, 'Times New Roman', serif"
        const val FONT_SANS = "sans-serif"
        const val FONT_MONO = "monospace"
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
        private const val KEY_PRESETS = "saved_theme_presets"
        private const val KEY_DEVICE_OWNER = "device_owner_info"
        private const val KEY_APP_PIN = "app_pin_code"
        private const val KEY_GRID_COLS = "library_grid_columns"
        private const val KEY_PDF_SCROLL = "pdf_vertical_scroll_mode"
        private const val KEY_PDF_STYLUS_ACTIVE = "pdf_optional_stylus_enabled"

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
                stylusOnlyPdf = prefs.getBoolean(KEY_STYLUS_ONLY, true)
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
            SavedThemePreset("Klasik Kindle", FONT_SERIF, "", 20, 400, 1.6f, 28, ALIGN_JUSTIFY, THEME_LIGHT),
            SavedThemePreset("Büyük & Rahat", FONT_SANS, "", 24, 500, 1.8f, 36, ALIGN_LEFT, THEME_WARM),
            SavedThemePreset("Koyu E-Ink", FONT_SERIF, "", 20, 400, 1.6f, 28, ALIGN_JUSTIFY, THEME_DARK)
        )
    }
}
