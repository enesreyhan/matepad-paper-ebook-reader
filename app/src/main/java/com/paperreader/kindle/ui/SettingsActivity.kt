package com.paperreader.kindle.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.paperreader.kindle.R
import com.paperreader.kindle.data.LibraryDatabase
import com.paperreader.kindle.databinding.ActivitySettingsBinding
import com.paperreader.kindle.drive.DriveApiClient
import com.paperreader.kindle.drive.DriveAuthManager
import com.paperreader.kindle.drive.DriveFolder
import com.paperreader.kindle.model.ReaderSettings
import com.paperreader.kindle.util.LocaleHelper
import com.paperreader.kindle.util.PublicStorageWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var db: LibraryDatabase
    private lateinit var auth: DriveAuthManager
    private lateinit var settings: ReaderSettings

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrapContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        LocaleHelper.localizeViewTree(binding.root)

        db = LibraryDatabase.getInstance(this)
        auth = DriveAuthManager(this)
        settings = ReaderSettings.load(this)

        binding.btnSettingsBack.setOnClickListener { finish() }
        setupListeners()
        refreshUi()
    }

    private fun setupListeners() {
        binding.rowPageRefresh.setOnClickListener {
            val next = when (settings.pageRefreshEvery) {
                0 -> 5
                5 -> 1
                else -> 0
            }
            settings = settings.copy(pageRefreshEvery = next)
            ReaderSettings.save(this, settings)
            refreshUi()
        }

        binding.rowShowClock.setOnClickListener {
            settings = settings.copy(showClock = !settings.showClock)
            ReaderSettings.save(this, settings)
            refreshUi()
        }

        binding.rowDarkThemeQuick.setOnClickListener {
            val next = when (settings.theme) {
                ReaderSettings.THEME_LIGHT -> ReaderSettings.THEME_WARM
                ReaderSettings.THEME_WARM -> ReaderSettings.THEME_DARK
                else -> ReaderSettings.THEME_LIGHT
            }
            settings = settings.copy(theme = next)
            ReaderSettings.save(this, settings)
            refreshUi()
        }

        binding.btnSyncBackupDrive.setOnClickListener { backupWhispersyncToDrive() }
        binding.btnSyncRestoreDrive.setOnClickListener { restoreWhispersyncFromDrive() }
        binding.btnExportAllDriveFolder.setOnClickListener { startExportAllHighlightsToDrive() }
        binding.btnExportAllClippings.setOnClickListener { exportAllBooksMyClippings() }

        binding.btnClearEpubCache.setOnClickListener {
            val cache = File(filesDir, "epub_cache")
            cache.deleteRecursively()
            Toast.makeText(this, "EPUB önbelleği temizlendi", Toast.LENGTH_SHORT).show()
            refreshUi()
        }

        binding.btnQuickArchive.setOnClickListener { showQuickArchiveDialog() }

        binding.rowPasscode.setOnClickListener { showPasscodeDialog() }
        binding.rowPersonalInfo.setOnClickListener { showPersonalInfoDialog() }
    }

    private fun tr(trText: String, enText: String): String = LocaleHelper.t(this, trText, enText)

    private fun refreshUi() {
        val refreshLabel = when (settings.pageRefreshEvery) {
            1 -> tr("Her sayfa", "Every page")
            5 -> tr("5 sayfa", "5 pages")
            else -> tr("Kapalı", "Off")
        }
        binding.valPageRefresh.text = "$refreshLabel  ›"
        binding.switchShowClock.setBackgroundResource(
            if (settings.showClock) R.drawable.bg_kindle_switch_on else R.drawable.bg_kindle_switch_off
        )
        val themeLabel = when (settings.theme) {
            ReaderSettings.THEME_WARM -> tr("Sıcak", "Warm")
            ReaderSettings.THEME_DARK -> tr("Koyu", "Dark")
            else -> tr("Beyaz", "Light")
        }
        binding.valReadingTheme.text = "$themeLabel  ›"

        binding.subPasscode.text = if (ReaderSettings.getAppPin(this).isEmpty()) {
            tr("PIN kilidi kapalı.", "Device PIN is currently off.")
        } else {
            tr("PIN kilidi etkin — değiştirmek veya kaldırmak için dokunun.", "Device PIN active — tap to change or remove.")
        }

        binding.subPersonalInfo.text = ReaderSettings.getOwnerInfo(this).ifBlank {
            tr("Cihaz sahibi adını ve iletişim notunu düzenleyin.", "Set owner name and contact info displayed on your reader.")
        }

        val booksSize = formatSize(dirSizeBytes(File(filesDir, "books")))
        val cacheSize = formatSize(dirSizeBytes(File(filesDir, "epub_cache")))
        val bookCount = db.getAllBooks().size
        binding.txtStorageSummary.text = tr(
            "$bookCount kitap · İndirilenler: $booksSize · Önbellek: $cacheSize",
            "$bookCount books · Downloaded: $booksSize · Cache: $cacheSize"
        )

        val stat = StatFs(filesDir.absolutePath)
        val space = "${formatSize(stat.availableBytes)} / ${formatSize(stat.totalBytes)}"
        val version = packageManager.getPackageInfo(packageName, 0).versionName
        binding.txtDeviceInfo.text =
            "${Build.MANUFACTURER} ${Build.MODEL} (API ${Build.VERSION.SDK_INT}) · " +
            "${tr("Boş Alan", "Free Space")}: $space · ${getString(R.string.app_name)} v$version"
    }

    private fun backupWhispersyncToDrive() {
        if (!auth.isSignedIn() || !auth.hasDriveWriteScope()) {
            Toast.makeText(this, "Önce Drive ekranından yazma izniyle giriş yapın", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, DriveActivity::class.java))
            return
        }
        Toast.makeText(this, "Okuma konumları ve notlar Drive'a yedekleniyor…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val token = auth.getValidAccessToken() ?: throw IllegalStateException("Oturum geçersiz")
                    val json = db.exportSyncSnapshotJson()
                    val tmp = File(cacheDir, DriveApiClient.SYNC_FILE_NAME)
                    tmp.writeText(json, Charsets.UTF_8)
                    DriveApiClient.uploadBinaryFile(
                        accessToken = token,
                        folderId = "root",
                        fileName = DriveApiClient.SYNC_FILE_NAME,
                        mimeType = "application/json",
                        sourceFile = tmp
                    )
                    tmp.delete()
                    Result.success(Unit)
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            Toast.makeText(
                this@SettingsActivity,
                if (res.isSuccess) "Whispersync yedeği Google Drive'a kaydedildi!" else (res.exceptionOrNull()?.message ?: "Hata"),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun restoreWhispersyncFromDrive() {
        if (!auth.isSignedIn()) {
            Toast.makeText(this, "Önce Google Drive'a giriş yapın", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, DriveActivity::class.java))
            return
        }
        Toast.makeText(this, "Drive'daki son yedek aranıyor…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val token = auth.getValidAccessToken() ?: throw IllegalStateException("Oturum geçersiz")
                    val fileId = DriveApiClient.findLatestSyncBackupId(token)
                        ?: throw IllegalStateException("Drive'da henüz yedek dosyası bulunamadı.")
                    val json = DriveApiClient.downloadTextContent(token, fileId)
                    val count = db.importSyncSnapshotJson(json)
                    Result.success(count)
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            Toast.makeText(
                this@SettingsActivity,
                if (res.isSuccess) "${res.getOrNull()} kitabın okuma konumu ve notları geri yüklendi!" else (res.exceptionOrNull()?.message ?: "Hata"),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun startExportAllHighlightsToDrive() {
        val allBooksWithHl = db.getAllBooks().mapNotNull { b ->
            val hls = db.getHighlights(b.id)
            if (hls.isNotEmpty()) b to hls else null
        }
        if (allBooksWithHl.isEmpty()) {
            Toast.makeText(this, "Aktarılacak vurgu veya not bulunamadı", Toast.LENGTH_SHORT).show()
            return
        }
        if (!auth.isSignedIn() || !auth.hasDriveWriteScope()) {
            AlertDialog.Builder(this)
                .setTitle("Google Drive Yazma İzni Gerekli")
                .setMessage("Alıntıları Drive klasörüne yüklemek için Google Drive hesabınıza yazma izniyle giriş yapın.")
                .setPositiveButton("Drive'a Git") { _, _ ->
                    if (!auth.hasDriveWriteScope()) auth.signOut()
                    startActivity(Intent(this, DriveActivity::class.java))
                }
                .setNegativeButton("İptal", null)
                .show()
            return
        }
        pickDriveFolderForAllHighlights(listOf(DriveFolder("root", "Drive Ana Klasör")))
    }

    private fun pickDriveFolderForAllHighlights(pathStack: List<DriveFolder>) {
        val currentFolder = pathStack.last()
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val token = auth.getValidAccessToken() ?: throw IllegalStateException("Oturum geçersiz")
                    Result.success(DriveApiClient.listFolders(token, currentFolder.id))
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            if (res.isFailure) {
                Toast.makeText(this@SettingsActivity, res.exceptionOrNull()?.message ?: "Klasörler alınamadı", Toast.LENGTH_LONG).show()
                return@launch
            }
            val subfolders = res.getOrNull().orEmpty()
            val items = mutableListOf<String>()
            if (pathStack.size > 1) items.add("⬆ Üst Klasör")
            subfolders.forEach { items.add("📁 ${it.name}") }

            AlertDialog.Builder(this@SettingsActivity)
                .setTitle("Klasör Seç: ${pathStack.joinToString(" > ") { it.name }}")
                .setItems(items.toTypedArray()) { _, which ->
                    val hasUp = pathStack.size > 1
                    if (hasUp && which == 0) {
                        pickDriveFolderForAllHighlights(pathStack.dropLast(1))
                    } else {
                        val idx = if (hasUp) which - 1 else which
                        pickDriveFolderForAllHighlights(pathStack + subfolders[idx])
                    }
                }
                .setPositiveButton("Bu Klasöre Yükle") { _, _ ->
                    uploadAllHighlightsToDriveFolder(currentFolder)
                }
                .setNeutralButton("+ Yeni Klasör") { _, _ ->
                    val input = EditText(this@SettingsActivity).apply {
                        hint = "Yeni klasör adı"
                        setPadding(36, 24, 36, 24)
                    }
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("Yeni Drive Klasörü")
                        .setView(input)
                        .setPositiveButton("Oluştur") { _, _ ->
                            val name = input.text.toString().trim()
                            if (name.isEmpty()) return@setPositiveButton
                            lifecycleScope.launch {
                                val cRes = withContext(Dispatchers.IO) {
                                    try {
                                        val token = auth.getValidAccessToken() ?: throw IllegalStateException("Oturum geçersiz")
                                        Result.success(DriveApiClient.createFolder(token, name, currentFolder.id))
                                    } catch (e: Exception) {
                                        Result.failure(e)
                                    }
                                }
                                if (cRes.isSuccess) {
                                    pickDriveFolderForAllHighlights(pathStack + cRes.getOrNull()!!)
                                } else {
                                    Toast.makeText(this@SettingsActivity, cRes.exceptionOrNull()?.message ?: "Hata", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                        .setNegativeButton("İptal", null)
                        .show()
                }
                .setNegativeButton("İptal", null)
                .show()
        }
    }

    private fun uploadAllHighlightsToDriveFolder(folder: DriveFolder) {
        Toast.makeText(this, "\"${folder.name}\" klasörüne yükleniyor…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val token = auth.getValidAccessToken() ?: throw IllegalStateException("Oturum geçersiz")
                    val books = db.getAllBooks()
                    val sb = StringBuilder()
                    var totalHl = 0
                    for (b in books) {
                        val hls = db.getHighlights(b.id)
                        if (hls.isNotEmpty()) {
                            totalHl += hls.size
                            sb.append(DriveApiClient.formatHighlightsMarkdown(b.title, b.author, hls))
                            sb.append("\n\n---\n\n")
                        }
                    }
                    val fileName = "Tum Kitap Alintilari ve Notlar.md"
                    DriveApiClient.uploadMarkdownFile(token, folder.id, fileName, sb.toString())
                    Result.success("$totalHl alıntı \"$fileName\" olarak Drive'a yüklendi!")
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            Toast.makeText(
                this@SettingsActivity,
                res.getOrNull() ?: (res.exceptionOrNull()?.message ?: "Yükleme hatası"),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun exportAllBooksMyClippings() {
        val options = arrayOf(
            tr(
                "Obsidian: Her Kitap Ayrı .md (Documents/ObsidianNotlar/)",
                "Obsidian: Separate .md per Book (Documents/ObsidianNotlar/)"
            ),
            tr(
                "Obsidian: Tek Toplu .md (Documents/Tum Kitap Alintilari ve Notlar.md)",
                "Obsidian: Single Combined .md (Documents/Tum Kitap Alintilari ve Notlar.md)"
            ),
            tr(
                "Kindle Metin (Documents/My Clippings.txt)",
                "Kindle Text (Documents/My Clippings.txt)"
            )
        )
        AlertDialog.Builder(this)
            .setTitle(tr("Cihaza Kaydet", "Save to Device"))
            .setItems(options) { _, which ->
                when (which) {
                    0 -> exportAllBooksPerBookMarkdown()
                    1 -> exportAllBooksCombinedMarkdown()
                    2 -> exportAllBooksLegacyClippings()
                }
            }
            .setNegativeButton(tr("İptal", "Cancel"), null)
            .show()
    }

    private fun exportAllBooksPerBookMarkdown() {
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    var bookCount = 0
                    var hlCount = 0
                    val usedNames = mutableSetOf<String>()
                    for (b in db.getAllBooks()) {
                        val hls = db.getHighlights(b.id)
                        if (hls.isNotEmpty()) {
                            val base = PublicStorageWriter.sanitizeExportFileName(b.title)
                            var fileName = "$base - Notlar.md"
                            var suffix = 2
                            while (!usedNames.add(fileName.lowercase())) {
                                fileName = "$base ($suffix) - Notlar.md"
                                suffix++
                            }
                            val md = DriveApiClient.formatHighlightsMarkdown(b.title, b.author, hls)
                            PublicStorageWriter.writeTextToDocuments(
                                context = this@SettingsActivity,
                                fileName = fileName,
                                content = md,
                                append = false,
                                mimeType = "text/markdown",
                                subFolder = "ObsidianNotlar"
                            )
                            bookCount++
                            hlCount += hls.size
                        }
                    }
                    if (bookCount == 0) throw IllegalStateException("Hiçbir kitapta vurgu veya not bulunamadı.")
                    Result.success("$bookCount kitap ($hlCount vurgu) Documents/ObsidianNotlar/ klasörüne kaydedildi")
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            Toast.makeText(
                this@SettingsActivity,
                res.getOrNull() ?: (res.exceptionOrNull()?.message ?: "Hata"),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun exportAllBooksCombinedMarkdown() {
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val sb = StringBuilder()
                    var count = 0
                    for (b in db.getAllBooks()) {
                        val hls = db.getHighlights(b.id)
                        if (hls.isNotEmpty()) {
                            count += hls.size
                            sb.append(DriveApiClient.formatHighlightsMarkdown(b.title, b.author, hls))
                            sb.append("\n\n---\n\n")
                        }
                    }
                    if (count == 0) throw IllegalStateException("Hiçbir kitapta vurgu veya not bulunamadı.")
                    val savedPath = PublicStorageWriter.writeTextToDocuments(
                        context = this@SettingsActivity,
                        fileName = "Tum Kitap Alintilari ve Notlar.md",
                        content = sb.toString(),
                        append = false,
                        mimeType = "text/markdown"
                    )
                    Result.success("$count vurgu $savedPath dosyasına kaydedildi")
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            Toast.makeText(
                this@SettingsActivity,
                res.getOrNull() ?: (res.exceptionOrNull()?.message ?: "Hata"),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun exportAllBooksLegacyClippings() {
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val books = db.getAllBooks()
                    val sb = StringBuilder()
                    var count = 0
                    for (b in books) {
                        val hls = db.getHighlights(b.id)
                        if (hls.isNotEmpty()) {
                            count += hls.size
                            sb.append(DriveApiClient.formatMyClippingsTxt(b.title, b.author, hls))
                        }
                    }
                    if (count == 0) throw IllegalStateException("Hiçbir kitapta vurgu veya not bulunamadı.")
                    val savedPath = PublicStorageWriter.writeTextToDocuments(
                        context = this@SettingsActivity,
                        fileName = "My Clippings.txt",
                        content = sb.toString(),
                        append = false,
                        mimeType = "text/plain"
                    )
                    Result.success("$count vurgu $savedPath dosyasına kaydedildi")
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            Toast.makeText(
                this@SettingsActivity,
                res.getOrNull() ?: (res.exceptionOrNull()?.message ?: "Hata"),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun showQuickArchiveDialog() {
        val options = arrayOf(
            "Bitirilen Kitapları Kitaplıktan Kaldır",
            "30 Gündür Açılmayan Kitapları Kaldır (Quick Archive)"
        )
        AlertDialog.Builder(this)
            .setTitle("Hızlı Arşiv / Kaldırma")
            .setItems(options) { _, which ->
                val all = db.getAllBooks()
                val cutoff = System.currentTimeMillis() - 30L * 24L * 3600L * 1000L
                val targets = if (which == 0) {
                    all.filter { it.isFinished }
                } else {
                    all.filter { maxOf(it.lastReadAt, it.addedAt) < cutoff }
                }
                for (b in targets) {
                    db.deleteBook(b.id)
                }
                Toast.makeText(this, "${targets.size} kitap kitaplıktan kaldırıldı", Toast.LENGTH_SHORT).show()
                refreshUi()
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun showPasscodeDialog() {
        val existing = ReaderSettings.getAppPin(this)
        val input = EditText(this).apply {
            hint = "4 haneli PIN (kaldırmak için boş bırakın)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle(if (existing.isEmpty()) "PIN Şifresi Belirle" else "PIN Değiştir / Kaldır")
            .setView(input)
            .setPositiveButton("Kaydet") { _, _ ->
                val pin = input.text.toString().trim()
                if (pin.isEmpty()) {
                    ReaderSettings.setAppPin(this, "")
                    Toast.makeText(this, "PIN şifresi kaldırıldı", Toast.LENGTH_SHORT).show()
                } else if (pin.length < 4) {
                    Toast.makeText(this, "En az 4 rakam girin", Toast.LENGTH_SHORT).show()
                } else {
                    ReaderSettings.setAppPin(this, pin)
                    Toast.makeText(this, "PIN şifresi etkinleştirildi", Toast.LENGTH_SHORT).show()
                }
                refreshUi()
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun showPersonalInfoDialog() {
        val input = EditText(this).apply {
            setText(ReaderSettings.getOwnerInfo(this@SettingsActivity))
            hint = "Ad Soyad / E-posta / Telefon"
            minLines = 2
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("Kişisel İletişim Bilgisi")
            .setMessage("Cihaz kaybolursa bulan kişinin göreceği iletişim notu (Ana Sayfa altında gösterilir):")
            .setView(input)
            .setPositiveButton("Kaydet") { _, _ ->
                ReaderSettings.setOwnerInfo(this, input.text.toString())
                refreshUi()
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun dirSizeBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    private fun formatSize(bytes: Long): String {
        return when {
            bytes >= 1024L * 1024L * 1024L -> String.format("%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0))
            bytes >= 1024L * 1024L -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> "${bytes / 1024L} KB"
            else -> "$bytes B"
        }
    }
}
