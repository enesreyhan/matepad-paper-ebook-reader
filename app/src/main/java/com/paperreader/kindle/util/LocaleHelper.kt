package com.paperreader.kindle.util

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.LocaleList
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import java.util.Locale

object LocaleHelper {

    const val LANG_SYSTEM = "system"
    const val LANG_TR = "tr"
    const val LANG_EN = "en"

    private const val PREFS = "paper_reader_locale_prefs"
    private const val KEY_LANG_MODE = "app_language_mode"

    fun getLanguageMode(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getString(KEY_LANG_MODE, LANG_SYSTEM) ?: LANG_SYSTEM
    }

    fun setLanguageMode(context: Context, mode: String) {
        val normalized = when (mode) {
            LANG_TR, LANG_EN -> mode
            else -> LANG_SYSTEM
        }
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LANG_MODE, normalized)
            .commit()
    }

    fun resolveEffectiveLanguage(context: Context): String {
        return when (getLanguageMode(context)) {
            LANG_TR -> LANG_TR
            LANG_EN -> LANG_EN
            else -> {
                val sysLang = Resources.getSystem().configuration.locales[0]?.language?.lowercase() ?: "en"
                if (sysLang.startsWith("tr")) LANG_TR else LANG_EN
            }
        }
    }

    fun isEnglish(context: Context): Boolean = resolveEffectiveLanguage(context) == LANG_EN

    fun t(context: Context, tr: String, en: String): String =
        if (isEnglish(context)) en else tr

    fun wrapContext(base: Context): Context {
        val lang = resolveEffectiveLanguage(base)
        val locale = if (lang == LANG_TR) Locale("tr", "TR") else Locale.ENGLISH
        Locale.setDefault(locale)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        config.setLocales(LocaleList(locale))
        return base.createConfigurationContext(config)
    }

    /**
     * Translates static XML labels, hints, and content descriptions to English when English is active.
     */
    fun localizeViewTree(root: View) {
        if (!isEnglish(root.context)) return
        translateNode(root)
    }

    private fun translateNode(view: View) {
        view.contentDescription?.toString()?.let { desc ->
            STATIC_TR_TO_EN[desc]?.let { view.contentDescription = it }
        }
        if (view is EditText) {
            view.hint?.toString()?.let { h ->
                STATIC_TR_TO_EN[h]?.let { view.hint = it }
            }
        }
        if (view is TextView) {
            val txt = view.text?.toString()
            if (!txt.isNullOrEmpty()) {
                STATIC_TR_TO_EN[txt]?.let { view.text = it }
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                translateNode(view.getChildAt(i))
            }
        }
    }

    private val STATIC_TR_TO_EN: Map<String, String> = mapOf(
        // Bottom Nav & Home
        "Ana Sayfa" to "Home",
        "Kitaplık" to "Library",
        "Kavramlar" to "Concepts",
        "Ayarlar" to "Settings",
        "Tüm Ayarlar" to "All Settings",
        "Okumaya Devam Et" to "Continue Reading",
        "%0 okundu" to "0% read",
        "Kitap" to "Books",
        "Bitirilen" to "Finished",
        "Not & İşaret" to "Highlights",
        "Kavram" to "Concepts",
        "Koleksiyonlar" to "Collections",
        "3'lü" to "3-Col",
        "4'lü" to "4-Col",
        "Görünümü Değiştir" to "Toggle View",
        "Bu filtreye uygun kitap bulunamadı." to "No books match this filter.",
        "Geri" to "Back",

        // Concepts / Vocabulary
        "Çalışma Kartları" to "Flashcards",
        "Drive'a Aktar" to "Export to Drive",
        "Öğrenilecek" to "Learning",
        "Öğrenildi" to "Mastered",
        "Tümü" to "All",
        "Öğrenildi İşaretle" to "Mark Mastered",
        "Tekrar Öğren" to "Study Again",
        "Sil" to "Delete",
        "Kavramlar listeniz boş.\nKitap okurken bir kelime veya kavramı seçip 'Sözlük/Çeviri' kartından buraya ekleyebilirsiniz." to
            "Your concepts list is empty.\nSelect any word or phrase while reading and add it from the 'Dictionary/Translate' card.",

        // Settings Sections & Rows
        "BAŞLANGIÇ VE KİNDLE CİHAZ MODU" to "STARTUP & KINDLE DEVICE MODE",
        "Tableti doğrudan bir Kindle gibi kullanmak için Varsayılan Ana Ekran yapabilir veya cihaz açılışında otomatik başlatabilirsiniz." to
            "Use your tablet like a dedicated Kindle by setting it as Default Home or enabling automatic launch at device startup.",
        "Kindle Ana Ekran (Başlatıcı) Modu: Kapalı" to "Kindle Home Launcher Mode: Off",
        "Cihaz Açılışında Otomatik Başlat: Açık" to "Auto-Start on Device Boot: On",
        "Açılışta Son Okunan Kitaptan Devam Et: Kapalı" to "Resume Last Book on Boot: Off",
        "Açılışta Başlatma İzinlerini Yapılandır (HarmonyOS)" to "Configure Boot Auto-Start Permissions (HarmonyOS)",
        "Wi-Fi Ayarları" to "Wi-Fi Settings",
        "Huawei Bulut" to "Huawei Cloud",
        "Tablet Ayarları" to "Tablet Settings",
        "Tablet Sistem Ayarları" to "Tablet System Settings",
        "OKUMA SEÇENEKLERİ" to "READING OPTIONS",
        "Uygulama Dili: Sistem Varsayılanı" to "App Language: System Default",
        "Tam Ekran E-Ink Yenileme (Page Refresh): Kapalı" to "Full-Screen E-Ink Refresh: Off",
        "Okurken Saati Göster: Açık" to "Show Clock While Reading: On",
        "PDF Okuma Modu: Sürekli Dikey Kaydırma + Sağ/Sol Tık" to "PDF Reading Mode: Continuous Scroll + Side Tap",
        "PDF Kalem Modu (M-Pencil): Varsayılan Kapalı" to "PDF Stylus Mode (M-Pencil): Default Off",
        "Okuma Teması: Beyaz" to "Reading Theme: Light",
        "WHISPERSYNC (GOOGLE DRIVE YEDEĞİ)" to "WHISPERSYNC (GOOGLE DRIVE BACKUP)",
        "Tüm kitaplarınızın kaldığınız sayfa konumlarını ve vurgu/notlarını Google Drive ana dizinine yedekler veya geri yükler." to
            "Backs up or restores reading positions, highlights, and notes for all your books to Google Drive.",
        "Drive'a Yedekle" to "Backup to Drive",
        "Drive'dan Geri Yükle" to "Restore from Drive",
        "Tüm Alıntıları Google Drive Klasörüne Aktar (.md)" to "Export All Highlights to Google Drive Folder (.md)",
        "Cihaza Kaydet: Documents/My Clippings.txt" to "Save to Device: Documents/My Clippings.txt",
        "DEPOLAMA YÖNETİMİ" to "STORAGE MANAGEMENT",
        "EPUB Önbelleğini Temizle" to "Clear EPUB Cache",
        "Biten/Eski Kitapları Kaldır" to "Archive Finished/Old Books",
        "CİHAZ SEÇENEKLERİ VE GÜVENLİK" to "DEVICE OPTIONS & SECURITY",
        "Açılış Şifresi (PIN): Kapalı" to "App Passcode (PIN): Off",
        "Kişisel İletişim Bilgisi (Personal Info): Girilmedi" to "Personal Contact Info: Not Set",

        // Reader Screen, Selection Bar, Stylus Bar, Aa Panel
        "↩ Kaldığım Yere Dön" to "↩ Return to Location",
        "Sayfa 1 / 1" to "Page 1 / 1",
        "Kitapta Ara" to "Search in Book",
        "Notlar ve İşaretler" to "Notes & Highlights",
        "✎ Kalem" to "✎ Stylus",
        "Alt Çizgi" to "Underline",
        "Fosforlu" to "Highlighter",
        "Silgi" to "Eraser",
        "↶ Geri" to "↶ Undo",
        "Temizle" to "Clear",
        "PDF Aktar" to "Export PDF",
        "✕ Kapat" to "✕ Close",
        "Vurgula" to "Highlight",
        "Alt Çiz" to "Underline",
        "Not" to "Note",
        "Sözlük/Çeviri" to "Dict/Translate",
        "Paylaş" to "Share",
        "Kayıtlı Temalar" to "Saved Themes",
        "+ Kaydet" to "+ Save",
        "Kapat" to "Close",
        "Özel Font…" to "Custom Font…",
        "Kalınlık: Normal" to "Weight: Regular",
        "Yön: Otomatik" to "Orient: Auto",
        "Satır: Normal" to "Spacing: Normal",
        "Kenar: Orta" to "Margins: Medium",
        "Hiza: İki Yana" to "Align: Justify",
        "Beyaz" to "Light",
        "Yumuşak" to "Warm",
        "Koyu" to "Dark",
        "Yenile: Kapalı" to "Refresh: Off",

        // Notebook Screen
        "Notlar ve Vurgular" to "Notes & Highlights",
        "Vurgular" to "Highlights",
        "Notlar" to "Notes",
        "Yer İmleri" to "Bookmarks",
        "Bu filtrede kayıt yok." to "No items match this filter.",
        "Sayfaya Git" to "Go to Page",
        "Notu Düzenle" to "Edit Note",

        // Google Drive Screen
        "Çıkış Yap" to "Sign Out",
        "Paylaşılan Drive linki veya dosya ID…" to "Shared Google Drive link or file ID…",
        "Linkten İndir" to "Download Link",
        "Google Drive Hesabını Bağla" to "Connect Google Drive Account",
        "MatePad Paper'da Google Play Servisleri olmadığı için doğrudan OAuth 2.0 kullanıyoruz. Google Cloud Console'da (APIs & Services > Credentials) bir 'Desktop app' OAuth Client ID oluşturup aşağıya girin (tek seferlik):" to
            "Since MatePad Paper runs without Google Play Services, direct OAuth 2.0 + PKCE is used. Create a 'Desktop app' OAuth Client ID in Google Cloud Console (APIs & Services > Credentials) and enter it once below:",
        "Client Secret (isteğe bağlı / Desktop app için)" to "Client Secret (optional / for Desktop app client)",
        "Tarayıcı ile Google'a Giriş Yap" to "Sign in with Google via Browser",
        "Drive'daki e-kitaplarda ara…" to "Search e-books in Drive…",
        "Yenile" to "Refresh",
        "İndir" to "Download"
    )
}
