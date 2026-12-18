# E-Kitap Okuyucu — HUAWEI MatePad Paper E-Ink Reader

Amazon Kindle arayüzünden esinlenerek **HUAWEI MatePad Paper (`HMW-W09`, HarmonyOS 2.1.0)** ve diğer E-Ink Android/HarmonyOS okuyucular için geliştirilmiş, Google Play Servisleri (GMS) gerektirmeyen yüksek kontrastlı **EPUB, PDF ve TXT** okuyucu.

![E-Ink Arayüz Önizlemesi](docs/ui-preview.jpg)

[**📥 Hazır APK İndir (Releases)**](https://github.com/enesreyhan/matepad-paper-ebook-reader/releases/latest)

---

## Öne Çıkan Özellikler

### 1. E-Ink Odaklı Kindle Okuma Deneyimi
- **Sıfır animasyon, yüksek kontrast:** 16 kademeli gri tonlamalı E-Ink ekranlarda iz (ghosting) bırakmayan net siyah-beyaz tipografi ve isteğe bağlı tam ekran E-Ink yenileme (*Page Refresh*: her sayfada veya 5 sayfada bir).
- **Görünüm (`Aa`) Menüsü:** Yazı tipi (*Serif, Sans, Mono* + cihazdan özel `.ttf` / `.otf` font yükleme), punto, kalınlık, satır aralığı, kenar boşluğu, hizalama, ekran yönü kilidi ve **kayıtlı görünüm temaları**.
- **Alt Bilgi Çubuğu & Page Flip:** Kalan bölüm/kitap okuma süresi, sayfa yüzdesi, saat ve yerinizi kaybetmeden sayfalar arasında gezinip tek dokunuşla kaldığınız sayfaya dönmenizi sağlayan **Page Flip (`↩ Kaldığım Yere Dön`)**.

### 2. EPUB, TXT ve PDF'lerde Gerçek Metin Vurgulama & Not Alma
- **Parmakla Metin Seçimi (EPUB + PDF + TXT):** PDF'ler dahil tüm formatlarda kelimelere parmağınızla basılı tutup sürükleyerek metin seçebilir, **Vurgula** (E-Ink gri ton / halftone), **Alt Çiz**, **Not Ekle (`✎`)**, **Kitap İçi Arama** ve **X-Ray** özelliklerini kullanabilirsiniz.
- **PDF Okuma Modları:** Tek dokunuşla **Sürekli Dikey Kaydırma** veya **Tek Sayfa (Sağa/Sola Dokunarak Sayfa Çevirme)** arasında geçiş.
- **İsteğe Bağlı M-Pencil Kalem Modu (Varsayılan Kapalı):**
  - Kitap okurken kalem kullanmak istemeyenler için varsayılan olarak **kapalıdır**.
  - İsteyen kullanıcılar PDF kitapları kitaplıkta basılı tutup **`✎ Kalem Moduyla Aç (M-Pencil)`** diyerek veya okuma sırasında üst çubuktaki **`✎ Kalem`** düğmesine dokunarak aktif edebilir.
  - **Parmak / Kalem Ayrımı:** Kalem modu açıkken bile **parmak dokunuşları asla çizim yapmaz**; parmağınız sayfa kaydırmaya ve metin seçmeye devam ederken yalnızca donanımsal **M-Pencil** kalem, düz alt çizgi, fosforlu kalem veya silgi olarak yazar. İşaretli PDF'i `Documents/` klasörüne veya Google Drive'a dışa aktarabilirsiniz.

### 3. Sözlük, Çeviri ve Kavramlar (Flashcard Çalışma Kartları)
- Seçtiğiniz kelime veya cümlenin **TDK Türkçe Sözlük**, **İngilizce Sözlük** ve **TR ↔ EN Çeviri** kartını anında açar.
- **`+ Kavramlara Ekle`** ile kaydettiğiniz kelimeleri alt menüdeki **Kavramlar** sekmesinde listeleyebilir, çalışma kartlarıyla (*Flashcards*) tekrar edebilir ve Markdown (`Kavramlar.md`) olarak Google Drive'a aktarabilirsiniz.

### 4. Bulut ve Dışa Aktarım (GMS Gerektirmez)
- **Huawei Bulut & Huawei Dosyalar Kısayolu:** Google hesabı kullanmayanlar için *Ayarlar* içinden tek dokunuşla **Huawei Dosyalar / Huawei Drive (`com.huawei.hidisk`)** veya `cloud.huawei.com` açılır; indirdiğiniz kitaba dokunarak doğrudan kitaplığa ekleyebilirsiniz.
- **Google Drive Entegrasyonu (Play Services olmadan):** Loopback OAuth 2.0 + PKCE ile doğrudan tarayıcı üzerinden giriş yaparak Drive'daki kitaplarınızı indirebilir; kitap alıntılarınızı (`Notlar.md`), tüm kitap özetlerinizi, `Kavramlar.md` dosyanızı ve **Whispersync** okuma konumu yedeğinizi istediğiniz Drive klasörüne yükleyebilirsiniz.
- **Kindle Uyumlu `Documents/My Clippings.txt`:** USB ile bilgisayara bağladığınızda standart Kindle formatında tüm alıntı ve notlarınızı dışa aktarır.

### 5. Cihaz Açılışında Otomatik Başlatma (Dedicated Kindle Cihaz Modu)
Tableti yalnızca e-kitap okuyucu olarak kullananlar için cihaz açıldığı anda uygulamanın otomatik açılmasını sağlar (`Ayarlar > Başlangıç ve Kindle Cihaz Modu`):
1. Tabletin sistem **Ayarlar** arama kutusuna **`Uygulama başlatma`** yazıp **E-Kitap Okuyucu** için *Otomatik yönet*'i kapatın (*Oto-başlatma, İkincil başlatma, Arka planda çalışma* açık kalsın).
2. Uygulama içi **Ayarlar > Açılışta Başlatma İzinlerini Tamamla** menüsünden:
   - **1. Diğer Uygulamaların Üzerinde Göster** iznini verin.
   - **2. Kesin Açılış Servisi — Erişilebilirlik** anahtarını **Açık** yapın.
3. İsteğe bağlı olarak **`Açılışta Son Okunan Kitaptan Devam Et`** seçeneğini açarak tablet açıldığında doğrudan kaldığınız kitabın sayfasıyla başlamasını sağlayabilirsiniz.
4. Aynı karttaki **Wi-Fi Ayarları**, **Huawei Bulut** ve **Tablet Ayarları** butonlarıyla uygulamadan çıkmadan temel sistem kontrollerine ulaşabilirsiniz.

---

## English Summary

**E-Kitap Okuyucu** is an Amazon Kindle-inspired, high-contrast E-Ink e-book reader (`EPUB`, `PDF`, `TXT`) purpose-built for **HUAWEI MatePad Paper (`HMW-W09`, HarmonyOS 2.1.0 / Android 10 API 29)** with zero Google Play Services dependency.

- **Real Finger Text Highlighting & Underlining on both EPUB and PDF** (powered by `PdfRenderer` + `pdfbox-android` word bounding-box extraction).
- **Opt-in M-Pencil Stylus Mode for PDFs** (disabled by default; when enabled, strictly isolates `TOOL_TYPE_STYLUS` / `TOOL_TYPE_ERASER` so finger gestures continue scrolling and selecting text without accidental ink strokes).
- **Cloud & Export:** Native **Huawei Cloud / Files** quick access, GMS-free **Google Drive** OAuth 2.0 PKCE book download & Markdown notes/concepts/Whispersync sync, and Kindle-compatible `Documents/My Clippings.txt`.
- **Dedicated E-Reader Boot Auto-Start:** Built-in HarmonyOS 2 boot accessibility & overlay launcher so the tablet boots straight into your library or last-read book page.

---

## Kaynak Koddan Derleme (Build from Source)

Gereksinimler: **JDK 17+** (veya JDK 21) ve **Android SDK (`compileSdk 34`, `minSdk 26`, `targetSdk 29`)**.

```bash
git clone https://github.com/enesreyhan/matepad-paper-ebook-reader.git
cd matepad-paper-ebook-reader

# Birim testlerini çalıştır ve Debug APK üret
./gradlew testDebugUnitTest assembleDebug
```

Derlenen APK çıktısı: `app/build/outputs/apk/debug/app-debug.apk`

## Lisans

[MIT License](LICENSE)
