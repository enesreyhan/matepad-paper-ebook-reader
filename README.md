# E-Book Reader / E-Kitap Okuyucu — HUAWEI MatePad Paper (E-Ink)

Amazon Kindle-inspired, high-contrast **EPUB, PDF & TXT** reader built specifically for **HUAWEI MatePad Paper (`HMW-W09`, HarmonyOS 2.1.0)** and E-Ink Android devices — with **English, Turkish & Simplified Chinese** UI support and zero Google Play Services dependency.

Amazon Kindle arayüzünden esinlenerek **HUAWEI MatePad Paper (`HMW-W09`, HarmonyOS 2.1.0)** ve E-Ink cihazlar için geliştirilmiş, Google Play Servisleri (GMS) gerektirmeyen, **Türkçe, İngilizce ve Basitleştirilmiş Çince** dil destekli **EPUB, PDF ve TXT** okuyucu.

[**📥 Download Latest APK / Son APK Sürümünü İndir**](https://github.com/enesreyhan/matepad-paper-ebook-reader/releases/latest)

---

## Screenshots / Gerçek Uygulama Ekran Görüntüleri

| Home (English) | Kitaplık — Liste (Türkçe) | EPUB Reader & `Aa` Panel |
| :---: | :---: | :---: |
| ![Home Screen](docs/screenshots/01-home.png) | ![Library Screen](docs/screenshots/02-library.png) | ![EPUB Reader](docs/screenshots/03-epub-reader.png) |

| Quick Settings / Hızlı Ayarlar | Contents / İçindekiler | Sırala ve Görünüm (Türkçe) |
| :---: | :---: | :---: |
| ![Quick Settings](docs/screenshots/07-quick-settings.png) | ![Table of Contents](docs/screenshots/08-contents.png) | ![Sort and View Sheet](docs/screenshots/09-sort-view-tr.png) |

| PDF Highlights & Optional M-Pencil Bar | Kavramlar / Concepts (Flashcards) | All Settings (English) |
| :---: | :---: | :---: |
| ![PDF Reader & Stylus](docs/screenshots/04-pdf-stylus.png) | ![Concepts Screen](docs/screenshots/05-concepts-tr.png) | ![Settings Screen](docs/screenshots/06-settings-en.png) |

*Screenshots show v1.9.0. / Ekran görüntüleri v1.9.0 sürümüne aittir.*

*Sample books and cover illustrations shown in screenshots are public-domain classics from Project Gutenberg.*

---

## Features (English)

- **Multilingual UI (`English`, `Türkçe` & `简体中文`):** Automatically follows your device language out of the box, or switch anytime via *Settings > Languages and dictionaries* (界面语言: *设置 > 语言与词典*).
- **E-Ink Optimized Kindle Reading Experience:** Zero animations, crisp 16-level grayscale contrast, custom `.ttf`/`.otf` font import, font weight, margins, line spacing, orientation lock, saved display themes, Page Flip (`↩ Return to Location`), and configurable full-screen E-Ink page refresh.
- **Kindle Paperwhite-Style Interface (new in v1.9.0):** Pull-down quick settings (brightness, warmth, dark mode, Wi-Fi, Bluetooth, sync), bottom sheets for filters, sorting and contents, a four-tab `Aa` panel (*Themes, Font, Layout, More*), a 3×3 page grid, and grid or list library views.
- **Finger Text Highlighting on EPUB, PDF & TXT:** Long-press and drag across words on both EPUBs and PDFs (powered by `PdfRenderer` + `pdfbox-android` word coordinates) to **Highlight**, **Underline**, **Add Notes (`✎`)**, **Search in Book**, or run **X-Ray**.
- **Optional M-Pencil Stylus Mode for PDFs (Default Off):** Disabled by default for distraction-free reading. Enable per book (`✎ Open with Stylus Mode`) or from the reader top bar (`✎ Stylus`). Even when enabled, **finger touches never draw ink** (finger keeps scrolling and selecting text while only hardware `M-Pencil` draws pen, straight underline, highlighter, or erases). Export annotated PDFs locally or to Google Drive.
- **Dictionary, Translation & Concepts (Flashcards):** Instant lookup card with `+ Add to Concepts`, built-in flashcard review deck, and Markdown export (`Kavramlar.md`) to Google Drive.
- **Huawei Cloud & GMS-Free Google Drive Sync:** Direct shortcut to **Huawei Files / Huawei Cloud (`com.huawei.hidisk`)** + standalone OAuth 2.0 PKCE **Google Drive** client for downloading e-books, exporting book highlights (`Notlar.md`) & `Documents/My Clippings.txt`, and backing up reading positions (*Whispersync*).
- **Dedicated Kindle Boot Auto-Start:** HarmonyOS 2 compatible boot accessibility & overlay launcher so the tablet opens straight into your library (or last-read book page) as soon as it powers on.

---

## Özellikler (Türkçe)

- **Çok Dilli Destek (`Türkçe`, `English` & `简体中文`):** Cihaz dilini otomatik algılar; ayrıca *Ayarlar > Dil ve Sözlükler* satırından tek dokunuşla anında değiştirilebilir.
- **E-Ink Odaklı Kindle Okuma Deneyimi:** Sıfır animasyon, iz bırakmayan yüksek kontrast, özel `.ttf`/`.otf` font yükleme, kayıtlı görünüm temaları (`Aa`), *Page Flip* ve tam ekran E-Ink sayfa yenileme.
- **Kindle Paperwhite Tarzı Arayüz (v1.9.0 ile yeni):** Yukarıdan açılan hızlı ayarlar (parlaklık, sıcak ışık, koyu mod, Wi-Fi, Bluetooth, senkronizasyon), filtre, sıralama ve içindekiler çekmeceleri, dört sekmeli `Aa` paneli (*Temalar, Yazı Tipi, Düzen, Diğer*), 3×3 sayfa ızgarası, ızgara veya liste kitaplık görünümü.
- **EPUB, PDF ve TXT'de Parmakla Metin Vurgulama:** PDF sayfaları dahil kelimelere basılı tutup sürükleyerek **Vurgula**, **Alt Çiz**, **Not Ekle (`✎`)**, **Kitap İçi Arama** ve **X-Ray** araçlarını kullanabilirsiniz. PDF'leri ister sürekli dikey kaydırarak ister sağa/sola dokunarak okuyabilirsiniz.
- **İsteğe Bağlı M-Pencil Kalem Modu (Varsayılan Kapalı):** Varsayılan olarak kapalıdır; isteyen kullanıcılar PDF kitaba basılı tutup **`✎ Kalem Moduyla Aç (M-Pencil)`** diyerek veya okurken üst menüdeki **`✎ Kalem`** butonundan açabilir. Kalem modu açıkken bile parmak çizim yapmaz; yalnızca M-Pencil yazar.
- **Sözlük, Çeviri ve Kavramlar:** Seçilen kelimeler için TDK / İngilizce sözlük ve çeviri kartı, *Kavramlar* sekmesinde çalışma kartları (*Flashcards*) ve Google Drive'a `.md` aktarımı.
- **Huawei Bulut & Google Drive (Play Services Gerektirmez):** Tek dokunuşla *Huawei Dosyalar / Huawei Drive* erişimi, tarayıcı tabanlı Google Drive kitap indirme, Whispersync okuma konumu yedeği ve Kindle uyumlu `Documents/My Clippings.txt` çıktısı.
- **Cihaz Açılışında Otomatik Başlatma:** Tableti tamamen e-kitap okuyucu olarak kullananlar için cihaz açıldığı anda otomatik başlama (*Sistem Ayarları > Uygulama başlatma* manuel izni + uygulama içi *Kesin Açılış Servisi*).

---

## Build from Source / Kaynak Koddan Derleme

Requirements / Gereksinimler: **JDK 17+** & **Android SDK (`compileSdk 34`, `minSdk 26`, `targetSdk 29`)**.

```bash
git clone https://github.com/enesreyhan/matepad-paper-ebook-reader.git
cd matepad-paper-ebook-reader

./gradlew testDebugUnitTest assembleDebug
```

Output APK / Çıktı: `app/build/outputs/apk/debug/app-debug.apk`

## License / Lisans

[MIT License](LICENSE)
