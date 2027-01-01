package com.paperreader.kindle

import com.paperreader.kindle.util.LocaleHelper
import org.junit.Assert.assertEquals
import org.junit.Test

class LocaleHelperTest {

    @Test
    fun normalizesLanguageModes() {
        assertEquals(LocaleHelper.LANG_TR, LocaleHelper.normalizeLanguageMode(LocaleHelper.LANG_TR))
        assertEquals(LocaleHelper.LANG_EN, LocaleHelper.normalizeLanguageMode(LocaleHelper.LANG_EN))
        assertEquals(LocaleHelper.LANG_ZH, LocaleHelper.normalizeLanguageMode(LocaleHelper.LANG_ZH))
        assertEquals(LocaleHelper.LANG_SYSTEM, LocaleHelper.normalizeLanguageMode("fr"))
        assertEquals(LocaleHelper.LANG_SYSTEM, LocaleHelper.normalizeLanguageMode(LocaleHelper.LANG_SYSTEM))
    }

    @Test
    fun resolvesExplicitAndSystemLanguages() {
        assertEquals(LocaleHelper.LANG_ZH, LocaleHelper.resolveEffectiveLanguage(LocaleHelper.LANG_ZH, "tr"))
        assertEquals(LocaleHelper.LANG_EN, LocaleHelper.resolveEffectiveLanguage(LocaleHelper.LANG_EN, "zh"))
        assertEquals(LocaleHelper.LANG_TR, LocaleHelper.resolveEffectiveLanguage(LocaleHelper.LANG_TR, "zh"))

        assertEquals(LocaleHelper.LANG_ZH, LocaleHelper.resolveEffectiveLanguage(LocaleHelper.LANG_SYSTEM, "zh"))
        assertEquals(LocaleHelper.LANG_TR, LocaleHelper.resolveEffectiveLanguage(LocaleHelper.LANG_SYSTEM, "tr"))
        assertEquals(LocaleHelper.LANG_EN, LocaleHelper.resolveEffectiveLanguage(LocaleHelper.LANG_SYSTEM, "de"))
    }

    @Test
    fun selectsChineseTranslationsWithEnglishFallback() {
        assertEquals("书库", LocaleHelper.selectText(LocaleHelper.LANG_ZH, "Kitaplık", "Library"))
        assertEquals("全部设置", LocaleHelper.selectText(LocaleHelper.LANG_ZH, "Tüm Ayarlar", "All Settings"))
        assertEquals("自定义中文", LocaleHelper.selectText(LocaleHelper.LANG_ZH, "tr", "en", "自定义中文"))
        assertEquals("Custom fallback", LocaleHelper.selectText(LocaleHelper.LANG_ZH, "yok", "Custom fallback"))
        assertEquals("Library", LocaleHelper.selectText(LocaleHelper.LANG_EN, "Kitaplık", "Library"))
        assertEquals("Kitaplık", LocaleHelper.selectText(LocaleHelper.LANG_TR, "Kitaplık", "Library"))
    }

    @Test
    fun providesExpectedLocales() {
        assertEquals("zh", LocaleHelper.localeFor(LocaleHelper.LANG_ZH).language)
        assertEquals("CN", LocaleHelper.localeFor(LocaleHelper.LANG_ZH).country)
        assertEquals("tr", LocaleHelper.localeFor(LocaleHelper.LANG_TR).language)
        assertEquals("en", LocaleHelper.localeFor(LocaleHelper.LANG_EN).language)
    }
}
