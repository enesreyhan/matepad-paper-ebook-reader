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

        db = LibraryDatabase(this)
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
            Toast.makeText(this, tr("EPUB önbelleği temizlendi", "EPUB cache cleared", "EPUB 缓存已清除"), Toast.LENGTH_SHORT).show()
            refreshUi()
        }

        binding.btnQuickArchive.setOnClickListener { showQuickArchiveDialog() }

        binding.rowPasscode.setOnClickListener { showPasscodeDialog() }
        binding.rowPersonalInfo.setOnClickListener { showPersonalInfoDialog() }
    }

    private fun tr(trText: String, enText: String, zhText: String? = null): String =
        LocaleHelper.t(this, trText, enText, zhText)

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
            "$bookCount books · Downloaded: $booksSize · Cache: $cacheSize",
            "$bookCount 本书 · 已下载：$booksSize · 缓存：$cacheSize"
        )

        val stat = StatFs(filesDir.absolutePath)
        val space = "${formatSize(stat.availableBytes)} / ${formatSize(stat.totalBytes)}"
        val version = packageManager.getPackageInfo(packageName, 0).versionName
        binding.txtDeviceInfo.text =
            "${Build.MANUFACTURER} ${Build.MODEL} (API ${Build.VERSION.SDK_INT}) · " +
            "${tr("Boş Alan", "Free Space", "可用空间")}: $space · ${getString(R.string.app_name)} v$version"
    }

    private fun backupWhispersyncToDrive() {
        if (!auth.isSignedIn() || !auth.hasDriveWriteScope()) {
            Toast.makeText(this, tr("Önce Drive ekranından yazma izniyle giriş yapın", "Sign in with write permission from the Drive screen first", "请先在 Drive 页面以写入权限登录"), Toast.LENGTH_LONG).show()
            startActivity(Intent(this, DriveActivity::class.java))
            return
        }
        Toast.makeText(this, tr("Okuma konumları ve notlar Drive'a yedekleniyor…", "Backing up reading positions and notes to Drive…", "正在将阅读进度和笔记备份到 Drive…"), Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val token = auth.getValidAccessToken() ?: throw IllegalStateException(tr("Oturum geçersiz", "Session expired", "登录状态已失效"))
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
                if (res.isSuccess) tr("Whispersync yedeği Google Drive'a kaydedildi!", "Whispersync backup saved to Google Drive!", "Whispersync 备份已保存到 Google Drive！") else (res.exceptionOrNull()?.message ?: tr("Hata", "Error", "错误")),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun restoreWhispersyncFromDrive() {
        if (!auth.isSignedIn()) {
            Toast.makeText(this, tr("Önce Google Drive'a giriş yapın", "Sign in to Google Drive first", "请先登录 Google Drive"), Toast.LENGTH_LONG).show()
            startActivity(Intent(this, DriveActivity::class.java))
            return
        }
        Toast.makeText(this, tr("Drive'daki son yedek aranıyor…", "Searching for latest Drive backup…", "正在查找 Drive 上的最新备份…"), Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val token = auth.getValidAccessToken() ?: throw IllegalStateException(tr("Oturum geçersiz", "Session expired", "登录状态已失效"))
                    val fileId = DriveApiClient.findLatestSyncBackupId(token)
                        ?: throw IllegalStateException(tr("Drive'da henüz yedek dosyası bulunamadı.", "No backup file found on Drive yet.", "Drive 上尚未找到备份文件。"))
                    val json = DriveApiClient.downloadTextContent(token, fileId)
                    val count = db.importSyncSnapshotJson(json)
                    Result.success(count)
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            Toast.makeText(
                this@SettingsActivity,
                if (res.isSuccess) tr("${res.getOrNull()} kitabın okuma konumu ve notları geri yüklendi!", "Reading positions and notes restored for ${res.getOrNull()} books!", "已恢复 ${res.getOrNull()} 本图书的阅读进度和笔记！") else (res.exceptionOrNull()?.message ?: tr("Hata", "Error", "错误")),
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
            Toast.makeText(this, tr("Aktarılacak vurgu veya not bulunamadı", "No highlights or notes found to export", "未找到可导出的标注或笔记"), Toast.LENGTH_SHORT).show()
            return
        }
        if (!auth.isSignedIn() || !auth.hasDriveWriteScope()) {
            AlertDialog.Builder(this)
                .setTitle(tr("Google Drive Yazma İzni Gerekli", "Google Drive Write Permission Required", "需要 Google Drive 写入权限"))
                .setMessage(tr("Alıntıları Drive klasörüne yüklemek için Google Drive hesabınıza yazma izniyle giriş yapın.", "Sign in to your Google Drive account with write permission to upload highlights to a Drive folder.", "上传标注到 Drive 文件夹需要以写入权限登录 Google Drive 账号。"))
                .setPositiveButton(tr("Drive'a Git", "Open Drive", "前往 Drive")) { _, _ ->
                    if (!auth.hasDriveWriteScope()) auth.signOut()
                    startActivity(Intent(this, DriveActivity::class.java))
                }
                .setNegativeButton(tr("İptal", "Cancel", "取消"), null)
                .show()
            return
        }
        pickDriveFolderForAllHighlights(listOf(DriveFolder("root", tr("Drive Ana Klasör", "Drive Root Folder", "Drive 根目录"))))
    }

    private fun pickDriveFolderForAllHighlights(pathStack: List<DriveFolder>) {
        val currentFolder = pathStack.last()
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val token = auth.getValidAccessToken() ?: throw IllegalStateException(tr("Oturum geçersiz", "Session expired", "登录状态已失效"))
                    Result.success(DriveApiClient.listFolders(token, currentFolder.id))
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            if (res.isFailure) {
                Toast.makeText(this@SettingsActivity, res.exceptionOrNull()?.message ?: tr("Klasörler alınamadı", "Could not load folders", "无法加载文件夹"), Toast.LENGTH_LONG).show()
                return@launch
            }
            val subfolders = res.getOrNull().orEmpty()
            val items = mutableListOf<String>()
            if (pathStack.size > 1) items.add(tr("⬆ Üst Klasör", "⬆ Up One Folder", "⬆ 上一级文件夹"))
            subfolders.forEach { items.add("📁 ${it.name}") }

            AlertDialog.Builder(this@SettingsActivity)
                .setTitle(tr("Klasör Seç: ${pathStack.joinToString(" > ") { it.name }}", "Choose Folder: ${pathStack.joinToString(" > ") { it.name }}", "选择文件夹：${pathStack.joinToString(" > ") { it.name }}"))
                .setItems(items.toTypedArray()) { _, which ->
                    val hasUp = pathStack.size > 1
                    if (hasUp && which == 0) {
                        pickDriveFolderForAllHighlights(pathStack.dropLast(1))
                    } else {
                        val idx = if (hasUp) which - 1 else which
                        pickDriveFolderForAllHighlights(pathStack + subfolders[idx])
                    }
                }
                .setPositiveButton(tr("Bu Klasöre Yükle", "Upload to This Folder", "上传到此文件夹")) { _, _ ->
                    uploadAllHighlightsToDriveFolder(currentFolder)
                }
                .setNeutralButton(tr("+ Yeni Klasör", "+ New Folder", "+ 新建文件夹")) { _, _ ->
                    val input = EditText(this@SettingsActivity).apply {
                        hint = tr("Yeni klasör adı", "New folder name", "新建文件夹名称")
                        setPadding(36, 24, 36, 24)
                    }
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle(tr("Yeni Drive Klasörü", "New Drive Folder", "新建 Drive 文件夹"))
                        .setView(input)
                        .setPositiveButton(tr("Oluştur", "Create", "创建")) { _, _ ->
                            val name = input.text.toString().trim()
                            if (name.isEmpty()) return@setPositiveButton
                            lifecycleScope.launch {
                                val cRes = withContext(Dispatchers.IO) {
                                    try {
                                        val token = auth.getValidAccessToken() ?: throw IllegalStateException(tr("Oturum geçersiz", "Session expired", "登录状态已失效"))
                                        Result.success(DriveApiClient.createFolder(token, name, currentFolder.id))
                                    } catch (e: Exception) {
                                        Result.failure(e)
                                    }
                                }
                                if (cRes.isSuccess) {
                                    pickDriveFolderForAllHighlights(pathStack + cRes.getOrNull()!!)
                                } else {
                                    Toast.makeText(this@SettingsActivity, cRes.exceptionOrNull()?.message ?: tr("Hata", "Error", "错误"), Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                        .setNegativeButton(tr("İptal", "Cancel", "取消"), null)
                        .show()
                }
                .setNegativeButton(tr("İptal", "Cancel", "取消"), null)
                .show()
        }
    }

    private fun uploadAllHighlightsToDriveFolder(folder: DriveFolder) {
        Toast.makeText(this, tr("\"${folder.name}\" klasörüne yükleniyor…", "Uploading to folder \"${folder.name}\"…", "正在上传到文件夹“${folder.name}”…"), Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val token = auth.getValidAccessToken() ?: throw IllegalStateException(tr("Oturum geçersiz", "Session expired", "登录状态已失效"))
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
                    Result.success(tr("$totalHl alıntı \"$fileName\" olarak Drive'a yüklendi!", "$totalHl highlights uploaded to Drive as \"$fileName\"!", "$totalHl 条标注已作为“$fileName”上传到 Drive！"))
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            Toast.makeText(
                this@SettingsActivity,
                res.getOrNull() ?: (res.exceptionOrNull()?.message ?: tr("Yükleme hatası", "Upload failed", "上传失败")),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun exportAllBooksMyClippings() {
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
                    if (count == 0) throw IllegalStateException(tr("Hiçbir kitapta vurgu veya not bulunamadı.", "No highlights or notes found in any book.", "所有图书中都没有标注或笔记。"))
                    val savedPath = PublicStorageWriter.writeTextToDocuments(
                        context = this@SettingsActivity,
                        fileName = "My Clippings.txt",
                        content = sb.toString(),
                        append = false
                    )
                    Result.success("$count vurgu $savedPath dosyasına kaydedildi")
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            Toast.makeText(
                this@SettingsActivity,
                res.getOrNull() ?: (res.exceptionOrNull()?.message ?: tr("Hata", "Error", "错误")),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun showQuickArchiveDialog() {
        val options = arrayOf(
            tr("Bitirilen Kitapları Kitaplıktan Kaldır", "Remove Finished Books from Library", "从书库移除已读完的图书"),
            tr("30 Gündür Açılmayan Kitapları Kaldır (Quick Archive)", "Remove Books Not Opened in 30 Days (Quick Archive)", "移除 30 天未打开的图书（快速归档）")
        )
        AlertDialog.Builder(this)
            .setTitle(tr("Hızlı Arşiv / Kaldırma", "Quick Archive / Remove", "快速归档 / 移除"))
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
                Toast.makeText(this, tr("${targets.size} kitap kitaplıktan kaldırıldı", "${targets.size} books removed from library", "已从书库移除 ${targets.size} 本图书"), Toast.LENGTH_SHORT).show()
                refreshUi()
            }
            .setNegativeButton(tr("İptal", "Cancel", "取消"), null)
            .show()
    }

    private fun showPasscodeDialog() {
        val existing = ReaderSettings.getAppPin(this)
        val input = EditText(this).apply {
            hint = tr("4 haneli PIN (kaldırmak için boş bırakın)", "4-digit PIN (leave blank to remove)", "4 位 PIN 码（留空则关闭）")
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle(if (existing.isEmpty()) tr("PIN Şifresi Belirle", "Set PIN Code", "设置 PIN 码") else tr("PIN Değiştir / Kaldır", "Change / Remove PIN", "修改 / 关闭 PIN 码"))
            .setView(input)
            .setPositiveButton(tr("Kaydet", "Save", "保存")) { _, _ ->
                val pin = input.text.toString().trim()
                if (pin.isEmpty()) {
                    ReaderSettings.setAppPin(this, "")
                    Toast.makeText(this, tr("PIN şifresi kaldırıldı", "PIN removed", "PIN 码已关闭"), Toast.LENGTH_SHORT).show()
                } else if (pin.length < 4) {
                    Toast.makeText(this, tr("En az 4 rakam girin", "Enter at least 4 digits", "请至少输入 4 位数字"), Toast.LENGTH_SHORT).show()
                } else {
                    ReaderSettings.setAppPin(this, pin)
                    Toast.makeText(this, tr("PIN şifresi etkinleştirildi", "PIN enabled", "PIN 码已启用"), Toast.LENGTH_SHORT).show()
                }
                refreshUi()
            }
            .setNegativeButton(tr("İptal", "Cancel", "取消"), null)
            .show()
    }

    private fun showPersonalInfoDialog() {
        val input = EditText(this).apply {
            setText(ReaderSettings.getOwnerInfo(this@SettingsActivity))
            hint = tr("Ad Soyad / E-posta / Telefon", "Name / Email / Phone", "姓名 / 邮箱 / 电话")
            minLines = 2
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle(tr("Kişisel İletişim Bilgisi", "Personal Info", "个人信息"))
            .setMessage(tr("Cihaz kaybolursa bulan kişinin göreceği iletişim notu (Ana Sayfa altında gösterilir):", "Contact note shown to anyone who finds this device (displayed below Home):", "设备丢失时拾到者可见的联系信息（显示在主页下方）："))
            .setView(input)
            .setPositiveButton(tr("Kaydet", "Save", "保存")) { _, _ ->
                ReaderSettings.setOwnerInfo(this, input.text.toString())
                refreshUi()
            }
            .setNegativeButton(tr("İptal", "Cancel", "取消"), null)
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
