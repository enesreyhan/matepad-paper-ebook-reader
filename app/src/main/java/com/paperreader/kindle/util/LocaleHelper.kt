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
    const val LANG_ZH = "zh"

    private const val PREFS = "paper_reader_locale_prefs"
    private const val KEY_LANG_MODE = "app_language_mode"

    fun getLanguageMode(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getString(KEY_LANG_MODE, LANG_SYSTEM) ?: LANG_SYSTEM
    }

    fun setLanguageMode(context: Context, mode: String) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LANG_MODE, normalizeLanguageMode(mode))
            .commit()
    }

    internal fun normalizeLanguageMode(mode: String): String = when (mode) {
        LANG_TR, LANG_EN, LANG_ZH -> mode
        else -> LANG_SYSTEM
    }

    fun resolveEffectiveLanguage(context: Context): String {
        val sysLang = Resources.getSystem().configuration.locales[0]?.language?.lowercase() ?: "en"
        return resolveEffectiveLanguage(getLanguageMode(context), sysLang)
    }

    internal fun resolveEffectiveLanguage(mode: String, systemLanguage: String): String {
        return when (normalizeLanguageMode(mode)) {
            LANG_TR -> LANG_TR
            LANG_EN -> LANG_EN
            LANG_ZH -> LANG_ZH
            else -> when {
                systemLanguage.startsWith("zh") -> LANG_ZH
                systemLanguage.startsWith("tr") -> LANG_TR
                else -> LANG_EN
            }
        }
    }

    fun isEnglish(context: Context): Boolean = resolveEffectiveLanguage(context) == LANG_EN

    fun isTurkish(context: Context): Boolean = resolveEffectiveLanguage(context) == LANG_TR

    fun isChinese(context: Context): Boolean = resolveEffectiveLanguage(context) == LANG_ZH

    fun getLocale(context: Context): Locale = localeFor(resolveEffectiveLanguage(context))

    internal fun localeFor(lang: String): Locale = when (lang) {
        LANG_TR -> Locale("tr", "TR")
        LANG_ZH -> Locale("zh", "CN")
        else -> Locale.ENGLISH
    }

    fun t(context: Context, tr: String, en: String, zh: String? = null): String =
        selectText(resolveEffectiveLanguage(context), tr, en, zh)

    internal fun selectText(lang: String, tr: String, en: String, zh: String? = null): String = when (lang) {
        LANG_TR -> tr
        LANG_ZH -> zh ?: TR_TO_ZH[tr] ?: EN_TO_ZH[en] ?: en
        else -> en
    }

    fun wrapContext(base: Context): Context {
        val locale = localeFor(resolveEffectiveLanguage(base))
        Locale.setDefault(locale)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        config.setLocales(LocaleList(locale))
        return base.createConfigurationContext(config)
    }

    /**
     * Translates static XML labels, hints, and content descriptions to English or Chinese.
     */
    fun localizeViewTree(root: View) {
        val lang = resolveEffectiveLanguage(root.context)
        if (lang != LANG_EN && lang != LANG_ZH) return
        translateNode(root, if (lang == LANG_ZH) STATIC_ZH_LOOKUP else STATIC_TR_TO_EN)
    }

    private fun translateNode(view: View, map: Map<String, String>) {
        view.contentDescription?.toString()?.let { desc ->
            map[desc]?.let { view.contentDescription = it }
        }
        if (view is EditText) {
            view.hint?.toString()?.let { h ->
                map[h]?.let { view.hint = it }
            }
        }
        if (view is TextView) {
            val txt = view.text?.toString()
            if (!txt.isNullOrEmpty()) {
                map[txt]?.let { view.text = it }
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                translateNode(view.getChildAt(i), map)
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

    private val STATIC_ZH_LOOKUP: Map<String, String> by lazy { TR_TO_ZH + EN_TO_ZH }

    private val TR_TO_ZH: Map<String, String> = mapOf(
        "%0 okundu" to "已读 0%",
        "+ Özel Yazı Tipi Yükle (.ttf / .otf)" to "+ 添加自定义字体 (.ttf / .otf)",
        "3'lü" to "3 列",
        "4'lü" to "4 列",
        "Alt Çiz" to "下划线",
        "Alt Çizgi" to "下划线",
        "Ana Sayfa" to "主页",
        "Artan" to "升序",
        "Ayarlar" to "设置",
        "Azalan" to "降序",
        "Açılışta Başlatma İzinlerini Yapılandır" to "配置开机自启权限",
        "Açılışta Son Okunan Kitaptan Devam Et" to "开机后接着上次的书阅读",
        "Açılışta kaldığınız sayfayı doğrudan açar." to "开机后直接打开上次阅读的页面。",
        "BAŞLANGIÇ VE KİNDLE CİHAZ MODU" to "启动与 KINDLE 设备模式",
        "Başlık" to "标题",
        "Beyaz  ›" to "白色  ›",
        "Beyaz, sıcak kâğıt veya koyu gece görünümü." to "选择白色、暖纸色或深色夜间阅读背景。",
        "Biten/Eski Kitapları Kaldır" to "归档已读完/旧书",
        "Bitenler (0)" to "已读完 (0)",
        "Bitirilen" to "已读完",
        "Boyut" to "字号",
        "Bu filtrede kayıt yok." to "此筛选条件下没有记录。",
        "Bu filtreye uygun kitap bulunamadı." to "没有符合此筛选条件的图书。",
        "Bu kitap hakkında" to "关于本书",
        "Büyük" to "宽松",
        "Cihaz Açılışında Otomatik Başlat" to "开机自动启动",
        "Cihaz Bilgisi" to "设备信息",
        "Cihaz sahibi adını ve iletişim notunu düzenleyin." to "设置显示在阅读器上的机主姓名和联系方式。",
        "Cihazdaki Kitapları Tara" to "扫描本机图书",
        "Client Secret (isteğe bağlı / Desktop app için)" to "Client Secret（可选 / 桌面应用客户端专用）",
        "CİHAZ SEÇENEKLERİ VE GÜVENLİK" to "设备选项与安全",
        "DEPOLAMA YÖNETİMİ" to "存储管理",
        "Depolama Yönetimi" to "存储管理",
        "Dil ve Sözlükler" to "语言与词典",
        "Diğer" to "更多",
        "Dokunmatik Ekranı Kilitle" to "锁定触摸屏",
        "Drive'a Aktar" to "导出到 Drive",
        "Drive'a Yedekle" to "备份到 Drive",
        "Drive'daki e-kitaplarda ara…" to "在 Drive 电子书中搜索…",
        "Drive'dan Geri Yükle" to "从 Drive 恢复",
        "Durum" to "状态",
        "Düzen" to "版式",
        "E-Kitap Okuyucu" to "电子书阅读器",
        "EPUB Önbelleğini Temizle" to "清除 EPUB 缓存",
        "Eklenme Tarihi" to "添加日期",
        "En Son Konum" to "最近阅读位置",
        "En Son Okunan Sayfaya Git" to "同步至最远阅读页",
        "Filtreler" to "筛选",
        "Fosforlu" to "荧光笔",
        "Geri" to "返回",
        "Geçerli tema" to "当前主题",
        "Gizlilik ve Güvenlik (PIN)" to "隐私与安全 (PIN)",
        "Google Drive Hesabını Bağla" to "关联 Google Drive 账号",
        "Görünüm Seçenekleri" to "视图选项",
        "Görünümü Değiştir" to "切换视图",
        "Hizalama" to "对齐",
        "Huawei Bulut" to "华为云",
        "Kalınlık" to "字重",
        "Kapalı  ›" to "关闭  ›",
        "Kapat" to "关闭",
        "Kavram" to "生词",
        "Kavramlar" to "生词本",
        "Kavramlar listeniz boş.\nKitap okurken bir kelime veya kavramı seçip 'Sözlük/Çeviri' kartından buraya ekleyebilirsiniz." to "生词本为空。\n阅读时选中单词或短语，在“词典/翻译”卡片中即可添加到这里。",
        "Kayıtlı temaları yönet" to "管理已存主题",
        "Kenar Boşluğu" to "页边距",
        "Kindle Ana Ekran Modu" to "Kindle 主页启动器模式",
        "Kitap" to "图书",
        "Kitap Ekle" to "添加图书",
        "Kitaplık" to "书库",
        "Kitapta Ara" to "书内搜索",
        "Kişisel İletişim Bilgisi" to "个人信息",
        "Koleksiyon Oluştur" to "新建合集",
        "Koleksiyonlar" to "合集",
        "Linkten İndir" to "链接下载",
        "MatePad Paper'da Google Play Servisleri olmadığı için doğrudan OAuth 2.0 kullanıyoruz. Google Cloud Console'da (APIs & Services > Credentials) bir 'Desktop app' OAuth Client ID oluşturup aşağıya girin (tek seferlik):" to "由于 MatePad Paper 没有 Google Play 服务，本应用直接使用 OAuth 2.0 + PKCE。请在 Google Cloud Console（APIs & Services > Credentials）中创建一个“桌面应用 (Desktop app)”类型的 OAuth 客户端 ID，并在此输入一次（仅需配置一次）：",
        "Metin seçildiğinde vurgu menüsünü otomatik göster." to "选中文字段落时自动弹出标注菜单。",
        "Mevcut ayarları kaydet" to "保存当前设置",
        "My Clippings.txt Kaydet" to "保存 My Clippings.txt",
        "Not" to "笔记",
        "Not & İşaret" to "笔记与标注",
        "Notlar" to "笔记",
        "Notlar ve Vurgular" to "笔记与标注",
        "Notlar ve İşaretler" to "笔记与标注",
        "Notları Drive'a Aktar (.md)" to "导出笔记到 Drive (.md)",
        "Notu Düzenle" to "编辑笔记",
        "OKUMA SEÇENEKLERİ" to "阅读选项",
        "Okuma Teması" to "阅读主题",
        "Okuma ekranının alt bilgisinde saati gösterir." to "在页面顶部或底部状态栏显示当前时间。",
        "Okuma konumlarınızı, vurgularınızı ve notlarınızı Google Drive'a veya cihaza aktarın." to "将阅读进度、标注和笔记同步到 Google Drive 或导出到本机存储。",
        "Okumaya Devam Et" to "继续阅读",
        "Okunmamış (0)" to "未读 (0)",
        "Okurken Saati Göster" to "阅读时显示时钟",
        "PDF Aktar" to "导出 PDF",
        "PDF Kalem Modu (M-Pencil)" to "PDF 手写笔模式 (M-Pencil)",
        "PDF Sürekli Kaydırma Modu" to "PDF 连续滚动",
        "PDF açıldığında M-Pencil araç çubuğunu varsayılan olarak başlat." to "打开 PDF 时默认显示 M-Pencil 批注工具栏。",
        "PDF sayfalarını dikey kaydırarak veya sağ/sol dokunuşla okuyun." to "通过上下连续滚动或点击左右两侧阅读 PDF。",
        "Paylaş" to "分享",
        "Paylaşılan Drive linki veya dosya ID…" to "分享的 Drive 链接或文件 ID…",
        "Satır Aralığı" to "行距",
        "Sayfa 1 / 1" to "第 1 / 1 页",
        "Sayfa Görüntüsü Kaydet" to "保存页面截图",
        "Sayfa çevirirken e-mürekkep hayalet izlerini temizler." to "翻页时刷新电子墨水屏以清除残影。",
        "Sayfaya Git" to "跳转至页码",
        "Sayfaya veya konuma git" to "跳转至页码或位置",
        "Sil" to "删除",
        "Silgi" to "橡皮擦",
        "Son Okunan" to "最近阅读",
        "Standart" to "标准",
        "Sözlük/Çeviri" to "词典/翻译",
        "Sıkışık" to "紧凑",
        "Sırala" to "排序方式",
        "Tablet Ayarları" to "平板设置",
        "Tablet Sistem Ayarları" to "平板系统设置",
        "Tablet açıldığında doğrudan kitaplığı getirir." to "平板开机后自动打开书库。",
        "Tableti doğrudan e-okuyucu başlangıç ekranı olarak kullanın." to "将平板用作专用电子书阅读器主屏幕。",
        "Tam Ekran E-Ink Yenileme" to "全屏 E-Ink 刷新",
        "Tarayıcı ile Google'a Giriş Yap" to "通过浏览器登录 Google",
        "Tekrar Öğren" to "重新学习",
        "Temalar" to "主题",
        "Temizle" to "全部清除",
        "Tüm Ayarlar" to "全部设置",
        "Tümü" to "全部",
        "Tümü (0)" to "全部 (0)",
        "Tür" to "类型",
        "Türkçe  ›" to "简体中文  ›",
        "Türkçe / English arayüz ve sözlük seçenekleri." to "管理阅读器的界面语言与词典选项。",
        "Uygulama açılış şifresi belirleyin." to "设置打开应用所需的 PIN 码以保护书库。",
        "Vurgu menüsü" to "标注菜单",
        "Vurgula" to "高亮",
        "Vurgular" to "标注",
        "WHISPERSYNC (GOOGLE DRIVE YEDEĞİ)" to "WHISPERSYNC (GOOGLE DRIVE 备份)",
        "Whispersync ve Not Aktarımı" to "Whispersync 与笔记导出",
        "Wi-Fi Ayarları" to "Wi-Fi 设置",
        "Yazar (soyadı)" to "作者（姓氏）",
        "Yazı Tipi" to "字体",
        "Yazı tipi ailesi" to "字体系列",
        "Yenile" to "刷新",
        "Yer İmleri" to "书签",
        "Yön" to "方向",
        "Çalışma Kartları" to "学习卡片",
        "Çıkış Yap" to "退出登录",
        "Özel" to "自定义",
        "Öğrenildi" to "已掌握",
        "Öğrenildi İşaretle" to "标为已掌握",
        "Öğrenilecek" to "待学习",
        "İlerleme göstergesi" to "阅读进度",
        "İndir" to "下载",
        "İndirilenler (0)" to "已下载 (0)",
        "İçindekiler" to "目录",
        "← Kitaplık" to "← 书库",
        "← Yazı tipi ailesi" to "← 字体系列",
        "↩ Kaldığım Yere Dön" to "↩ 返回原位置",
        "↶ Geri" to "↶ 撤销",
        "▦  4'lü Izgara" to "▦  四列网格",
        "☰  Liste" to "☰  列表",
        "☷  3'lü Izgara" to "☷  三列网格",
        "✎ Kalem" to "✎ 手写笔",
        "✕ Kapat" to "✕ 关闭",
        "🔒 Dokunmatik Kilitli (Açmak için dokunun)" to "🔒 触摸屏已锁定（点击此处解锁）"
    )

    private val EN_TO_ZH: Map<String, String> = mapOf(
        "+ Create New Collection" to "+ 新建合集",
        "+ New Collection" to "+ 新建合集",
        "1% Read" to "已读 1%",
        "5 pages" to "5 页",
        "About This Book" to "关于本书",
        "Active — launches directly as Default Home." to "已启用 — 开机时直接作为默认桌面启动。",
        "Add / Remove Collections" to "添加 / 移出合集",
        "All Books (Clear Collection Filter)" to "全部图书（清除合集筛选）",
        "All Settings" to "全部设置",
        "App Language / Uygulama Dili" to "应用语言",
        "Author" to "作者",
        "Author: " to "作者：",
        "Bookmark added" to "已添加书签",
        "Bookmark removed" to "已移除书签",
        "Bookmarks: " to "书签：",
        "Brightness" to "亮度",
        "Cancel" to "取消",
        "Close" to "关闭",
        "Collections" to "合集",
        "Compact" to "紧凑",
        "Create" to "创建",
        "Current theme" to "当前主题",
        "Custom" to "自定义",
        "Dark" to "深色",
        "Dark  ›" to "深色  ›",
        "Dark Mode" to "深色模式",
        "Date added" to "添加日期",
        "Delete Collection" to "删除合集",
        "Delete Theme" to "删除主题",
        "Device PIN active — tap to change or remove." to "PIN 码锁已启用 — 点击修改或关闭。",
        "Device PIN is currently off." to "PIN 码锁当前未开启。",
        "Document" to "文档",
        "Document · EPUB" to "文档 · EPUB",
        "Download Books from Huawei Cloud" to "从华为云下载图书",
        "EPUB (0)" to "EPUB (0)",
        "Every 5 pages  ›" to "每 5 页  ›",
        "Every page" to "每页",
        "Every page  ›" to "每页  ›",
        "Filters" to "筛选",
        "Free Space" to "可用空间",
        "Go" to "跳转",
        "Go to Page" to "跳转至页码",
        "HIGHLIGHT" to "标注",
        "Highlights & Notes: " to "标注与笔记：",
        "Large" to "宽松",
        "Light" to "白色",
        "Light  ›" to "白色  ›",
        "Manage Saved Themes" to "管理已存主题",
        "Mark as Read" to "标为已读",
        "Mark as Unread" to "标为未读",
        "Most Recent" to "最近阅读位置",
        "Most recent" to "最近阅读",
        "My Kindle Reader" to "我的电子阅读器",
        "NEW" to "新",
        "NOTE" to "笔记",
        "New" to "新",
        "New Collection" to "新建合集",
        "No bookmarks yet" to "暂无书签",
        "None  ›" to "隐藏  ›",
        "Notes & Highlights (Drive / Clippings)" to "笔记与标注（Drive / Clippings）",
        "OAuth Client ID (....apps.googleusercontent.com)" to "OAuth Client ID（....apps.googleusercontent.com）",
        "OK" to "确定",
        "Off" to "关闭",
        "Off  ›" to "关闭  ›",
        "Open Book" to "打开图书",
        "Open Huawei Cloud System Settings" to "打开华为云系统设置",
        "Open Huawei Files & Huawei Drive App" to "打开华为“文件管理”与华为云应用",
        "Open in Browser (cloud.huawei.com)" to "在浏览器中打开 (cloud.huawei.com)",
        "PDF (0)" to "PDF (0)",
        "Page" to "页",
        "Page Flip Grid" to "页面网格",
        "Page in book  ›" to "全书页码  ›",
        "Progress: " to "进度：",
        "Quick Actions" to "快捷操作",
        "Read" to "已读",
        "Reading Progress: " to "阅读进度：",
        "Reading position synced" to "阅读位置已同步",
        "Ready — tap to select as Default Home." to "已就绪 — 点击设为默认主屏幕。",
        "Refresh : 5 pages  ›" to "刷新：每 5 页  ›",
        "Refresh : every page  ›" to "刷新：每页  ›",
        "Refresh : off  ›" to "刷新：关闭  ›",
        "Remove from Library" to "从书库移除",
        "Save" to "保存",
        "Save Current Settings" to "保存当前设置",
        "Search" to "搜索",
        "Search in Book" to "书内搜索",
        "Search word or phrase in book…" to "在书中搜索单词或短语…",
        "Searching…" to "正在搜索…",
        "Set owner name and contact info displayed on your reader." to "设置显示在阅读器上的机主姓名和联系方式。",
        "Sort" to "排序",
        "Standard" to "标准",
        "Sync" to "同步",
        "System (English)" to "跟随系统（中文）",
        "System Default (Sistem Varsayılanı)" to "跟随系统",
        "TXT (0)" to "TXT (0)",
        "Theme deleted" to "已删除主题",
        "Theme name (e.g. Evening Reading)" to "主题名称（例如：夜间阅读）",
        "Time left in book  ›" to "全书剩余时间  ›",
        "Time left in chapter  ›" to "本章剩余时间  ›",
        "Title" to "标题",
        "Title: " to "标题：",
        "Total Chapters: " to "总章节数：",
        "Total Pages: " to "总页数：",
        "Touchscreen disabled. Use volume buttons to turn pages." to "触摸屏已锁定，可使用音量键翻页。",
        "Touchscreen unlocked" to "触摸屏已解锁",
        "UNDERLINE" to "下划线",
        "Unread" to "未读",
        "Use your tablet as a dedicated e-reader home screen." to "将平板用作专用电子书阅读器主屏幕。",
        "Warm" to "暖纸色",
        "Warm  ›" to "暖纸色  ›",
        "Warmth" to "暖光",
        "Wi-Fi" to "Wi-Fi",
        "results found" to "个结果",
        "⚙ Complete Boot Auto-Start Permissions" to "⚙ 完成开机自启权限设置",
        "✎ Open with Stylus Mode (M-Pencil)" to "✎ 以手写笔模式打开 (M-Pencil)",
        "✎ Stylus" to "✎ 手写笔",
        "✎ Stylus: On" to "✎ 手写笔：开启",
        "✓ Boot Service & Permissions Ready" to "✓ 开机启动服务与权限已就绪",
        "🔒 Touchscreen Disabled (Tap here to unlock)" to "🔒 触摸屏已锁定（点击此处解锁）"
    )
}
