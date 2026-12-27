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
        "← Kitaplık" to "← Library",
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

        // Kindle Paperwhite Filters & Sort Bottom Sheets
        "Filtreler" to "Filters",
        "Durum" to "Status",
        "Tür" to "Type",
        "Sırala" to "Sort by",
        "Son Okunan" to "Most recent",
        "Başlık" to "Title",
        "Yazar (soyadı)" to "Author (surname)",
        "Eklenme Tarihi" to "Date added",
        "Artan" to "Ascending",
        "Azalan" to "Descending",
        "Görünüm Seçenekleri" to "View options",
        "Tümü" to "All",
        "Koleksiyonlar" to "Collections",
        "☷  3'lü Izgara" to "☷  Grid (3)",
        "▦  4'lü Izgara" to "▦  Grid (4)",
        "☰  Liste" to "☰  List",
        "Kitap Ekle" to "Add Book",
        "Cihazdaki Kitapları Tara" to "Scan Device Books",
        "Koleksiyon Oluştur" to "Create Collection",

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

        // Kindle Two-Line Device Options / Settings Rows
        "Kindle Ana Ekran Modu" to "Kindle Home Launcher Mode",
        "Tableti doğrudan e-okuyucu başlangıç ekranı olarak kullanın." to "Use your tablet as a dedicated e-reader home screen.",
        "Cihaz Açılışında Otomatik Başlat" to "Auto-start on device boot",
        "Tablet açıldığında doğrudan kitaplığı getirir." to "Launches your library automatically when the tablet powers on.",
        "Açılışta Son Okunan Kitaptan Devam Et" to "Resume last book on boot",
        "Açılışta kaldığınız sayfayı doğrudan açar." to "Opens the exact page you left off when powered on.",
        "Açılışta Başlatma İzinlerini Yapılandır" to "Configure boot auto-start permissions",
        "Wi-Fi Ayarları" to "Wi-Fi Settings",
        "Huawei Bulut" to "Huawei Cloud",
        "Tablet Ayarları" to "Tablet Settings",
        "Tablet Sistem Ayarları" to "Tablet System Settings",
        "Dil ve Sözlükler" to "Languages and dictionaries",
        "Türkçe / English arayüz ve sözlük seçenekleri." to "Manage language and dictionary options for your reader.",
        "Tam Ekran E-Ink Yenileme" to "Page refresh (E-Ink)",
        "Sayfa çevirirken e-mürekkep hayalet izlerini temizler." to "Refresh the E-Ink display to clear ghosting.",
        "Okurken Saati Göster" to "Show clock while reading",
        "Okuma ekranının alt bilgisinde saati gösterir." to "Display the current time at the top or bottom of the page.",
        "PDF Sürekli Kaydırma Modu" to "PDF continuous scroll",
        "PDF sayfalarını dikey kaydırarak veya sağ/sol dokunuşla okuyun." to "Read PDFs with continuous vertical scroll and side taps.",
        "PDF Kalem Modu (M-Pencil)" to "PDF stylus mode (M-Pencil)",
        "PDF açıldığında M-Pencil araç çubuğunu varsayılan olarak başlat." to "Enable the M-Pencil annotation toolbar by default on PDFs.",
        "Okuma Teması" to "Reading theme",
        "Beyaz, sıcak kâğıt veya koyu gece görünümü." to "Choose between light, warm paper, and dark E-Ink surfaces.",
        "Whispersync ve Not Aktarımı" to "Whispersync & notes export",
        "Okuma konumlarınızı, vurgularınızı ve notlarınızı Google Drive'a veya cihaza aktarın." to "Sync reading positions, highlights, and notes to Google Drive or local storage.",
        "Drive'a Yedekle" to "Backup to Drive",
        "Drive'dan Geri Yükle" to "Restore from Drive",
        "Notları Drive'a Aktar (.md)" to "Export Notes to Drive (.md)",
        "My Clippings.txt Kaydet" to "Save My Clippings.txt",
        "Cihaza Kaydet" to "Save to Device",
        "Cihaza Kaydet (.md / .txt)" to "Save to Device (.md / .txt)",
        "Depolama Yönetimi" to "Storage management",
        "EPUB Önbelleğini Temizle" to "Clear EPUB Cache",
        "Biten/Eski Kitapları Kaldır" to "Archive Finished/Old Books",
        "Gizlilik ve Güvenlik (PIN)" to "Privacy and security",
        "Uygulama açılış şifresi belirleyin." to "Set a device PIN passcode to protect your library.",
        "Kişisel İletişim Bilgisi" to "Personal info",
        "Cihaz sahibi adını ve iletişim notunu düzenleyin." to "Set owner name and contact info displayed on your reader.",
        "Cihaz Bilgisi" to "Device info",

        // Legacy Settings strings (SettingsActivity)
        "BAŞLANGIÇ VE KİNDLE CİHAZ MODU" to "STARTUP & KINDLE DEVICE MODE",
        "OKUMA SEÇENEKLERİ" to "READING OPTIONS",
        "WHISPERSYNC (GOOGLE DRIVE YEDEĞİ)" to "WHISPERSYNC (GOOGLE DRIVE BACKUP)",
        "DEPOLAMA YÖNETİMİ" to "STORAGE MANAGEMENT",
        "CİHAZ SEÇENEKLERİ VE GÜVENLİK" to "DEVICE OPTIONS & SECURITY",

        // Reader Screen, Aa 4-Tab Panel, ToC Sheet, Page Flip & Overflow Menu
        "↩ Kaldığım Yere Dön" to "↩ Return to Location",
        "Sayfa 1 / 1" to "Page 1 / 1",
        "Kitapta Ara" to "Search in Book",
        "Notlar ve İşaretler" to "Notes & Highlights",
        "✎ Kalem" to "✎ Stylus",
        "Alt Çizgi" to "Underline",
        "Fosforlu" to "Highlighter",
        "Silgi" to "Eraser",
        "↶ Geri" to "↶ Undo",
        "Temizle" to "Clear all",
        "PDF Aktar" to "Export PDF",
        "✕ Kapat" to "✕ Close",
        "Vurgula" to "Highlight",
        "Alt Çiz" to "Underline",
        "Not" to "Note",
        "Sözlük/Çeviri" to "Dict/Translate",
        "Paylaş" to "Share",
        "Kapat" to "Close",
        "Temalar" to "Themes",
        "Yazı Tipi" to "Font",
        "Düzen" to "Layout",
        "Diğer" to "More",
        "Özel" to "Custom",
        "Geçerli tema" to "Current theme",
        "Sıkışık" to "Compact",
        "Standart" to "Standard",
        "Büyük" to "Large",
        "Mevcut ayarları kaydet" to "Save current settings",
        "Kayıtlı temaları yönet" to "Manage themes",
        "Yazı tipi ailesi" to "Font family",
        "← Yazı tipi ailesi" to "← Font family",
        "+ Özel Yazı Tipi Yükle (.ttf / .otf)" to "+ Add Custom Font (.ttf / .otf)",
        "Boyut" to "Size",
        "Kalınlık" to "Bold",
        "Yön" to "Orientation",
        "Kenar Boşluğu" to "Margins",
        "Hizalama" to "Alignment",
        "Satır Aralığı" to "Spacing",
        "İlerleme göstergesi" to "Reading progress",
        "Vurgu menüsü" to "Annotation menu",
        "Metin seçildiğinde vurgu menüsünü otomatik göster." to "Automatically show the annotation menu when you select a passage of text.",
        "Bu kitap hakkında" to "About this book",
        "Sayfaya veya konuma git" to "Go to page or location",
        "İçindekiler" to "Contents",
        "Notlar ve Vurgular" to "Notes & Highlights",
        "En Son Okunan Sayfaya Git" to "Sync to Furthest Page Read",
        "Dokunmatik Ekranı Kilitle" to "Disable Touchscreen",
        "Sayfa Görüntüsü Kaydet" to "Save Page Screenshot",
        "En Son Konum" to "Most Recent",

        // Notebook & Google Drive
        "Vurgular" to "Highlights",
        "Notlar" to "Notes",
        "Yer İmleri" to "Bookmarks",
        "Bu filtrede kayıt yok." to "No items match this filter.",
        "Sayfaya Git" to "Go to Page",
        "Notu Düzenle" to "Edit Note",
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
