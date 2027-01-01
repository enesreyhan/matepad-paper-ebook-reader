package com.paperreader.kindle.ui

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.paperreader.kindle.R
import com.paperreader.kindle.data.LibraryDatabase
import com.paperreader.kindle.databinding.ActivityDriveBinding
import com.paperreader.kindle.drive.DriveApiClient
import com.paperreader.kindle.drive.DriveAuthManager
import com.paperreader.kindle.drive.DriveFileItem
import com.paperreader.kindle.model.BookFormat
import com.paperreader.kindle.parser.BookImporter
import com.paperreader.kindle.util.LocaleHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class DriveActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDriveBinding
    private lateinit var auth: DriveAuthManager
    private lateinit var db: LibraryDatabase
    private lateinit var adapter: DriveFileAdapter

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrapContext(newBase))
    }

    private fun tr(trText: String, enText: String, zhText: String? = null): String =
        LocaleHelper.t(this, trText, enText, zhText)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDriveBinding.inflate(layoutInflater)
        setContentView(binding.root)
        LocaleHelper.localizeViewTree(binding.root)

        auth = DriveAuthManager(this)
        db = LibraryDatabase(this)

        adapter = DriveFileAdapter { item -> downloadDriveFile(item) }
        binding.driveRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.driveRecyclerView.adapter = adapter
        binding.driveRecyclerView.itemAnimator = null

        binding.editClientId.setText(auth.clientId)
        binding.editClientSecret.setText(auth.clientSecret)

        setupListeners()
        refreshAuthUi()
    }

    private fun setupListeners() {
        binding.btnDriveBack.setOnClickListener { finish() }

        binding.btnDriveSignIn.setOnClickListener {
            auth.clientId = binding.editClientId.text.toString()
            auth.clientSecret = binding.editClientSecret.text.toString()
            if (auth.clientId.isBlank()) {
                Toast.makeText(this, tr("Lütfen OAuth Client ID girin", "Please enter an OAuth Client ID", "请输入 OAuth Client ID"), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!auth.clientId.endsWith(".apps.googleusercontent.com")) {
                binding.txtAuthStatus.text = tr("Client ID '.apps.googleusercontent.com' ile bitmelidir (Client Secret ile karıştırmadığınızdan emin olun).", "Client ID must end with '.apps.googleusercontent.com' (make sure you did not paste the Client Secret).", "Client ID 必须以“.apps.googleusercontent.com”结尾（请确认没有误填 Client Secret）。")
                return@setOnClickListener
            }
            binding.btnDriveSignIn.isEnabled = false
            binding.txtAuthStatus.text = tr("Tarayıcı açılıyor, Google hesabınızla onaylayın…", "Opening browser, please approve with your Google account…", "正在打开浏览器，请使用您的 Google 账号确认…")
            lifecycleScope.launch(Dispatchers.IO) {
                val res = auth.signInWithLoopback { intent ->
                    runOnUiThread { startActivity(intent) }
                }
                withContext(Dispatchers.Main) {
                    binding.btnDriveSignIn.isEnabled = true
                    if (res.isSuccess) {
                        binding.txtAuthStatus.text = ""
                        Toast.makeText(this@DriveActivity, tr("Google Drive bağlandı", "Google Drive connected", "Google Drive 已连接"), Toast.LENGTH_SHORT).show()
                        refreshAuthUi()
                    } else {
                        binding.txtAuthStatus.text = res.exceptionOrNull()?.message ?: tr("Giriş başarısız", "Sign-in failed", "登录失败")
                    }
                }
            }
        }

        binding.btnDriveSignOut.setOnClickListener {
            auth.signOut()
            adapter.submitList(emptyList())
            refreshAuthUi()
        }

        binding.btnDriveRefresh.setOnClickListener {
            loadDriveFiles(binding.editDriveSearch.text.toString())
        }

        binding.editDriveSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                loadDriveFiles(binding.editDriveSearch.text.toString())
                true
            } else false
        }

        binding.btnDownloadLink.setOnClickListener {
            val link = binding.editDirectLink.text.toString().trim()
            if (link.isEmpty()) {
                Toast.makeText(this, tr("Link veya dosya ID girin", "Enter a link or file ID", "请输入链接或文件 ID"), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            binding.btnDownloadLink.isEnabled = false
            binding.btnDownloadLink.text = tr("İndiriliyor…", "Downloading…", "正在下载…")
            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) {
                    try {
                        val booksDir = File(filesDir, "books")
                        val file = DriveApiClient.downloadPublicLink(link, booksDir)
                        val fmt = BookFormat.fromExtension(file.extension) ?: BookFormat.EPUB
                        val imported = BookImporter.importLocalFile(this@DriveActivity, file, fmt, db)
                        Result.success(imported?.title ?: file.name)
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
                }
                binding.btnDownloadLink.isEnabled = true
                binding.btnDownloadLink.text = tr("Linkten İndir", "Download Link", "链接下载")
                if (result.isSuccess) {
                    binding.editDirectLink.setText("")
                    Toast.makeText(this@DriveActivity, tr("\"${result.getOrNull()}\" kitaplığa eklendi", "\"${result.getOrNull()}\" added to library", "《${result.getOrNull()}》已加入书库"), Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this@DriveActivity, result.exceptionOrNull()?.message ?: tr("İndirilemedi", "Download failed", "下载失败"), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun refreshAuthUi() {
        val signedIn = auth.isSignedIn()
        binding.authContainer.visibility = if (signedIn) View.GONE else View.VISIBLE
        binding.browserContainer.visibility = if (signedIn) View.VISIBLE else View.GONE
        binding.btnDriveSignOut.visibility = if (signedIn) View.VISIBLE else View.GONE
        if (signedIn) {
            loadDriveFiles(binding.editDriveSearch.text.toString())
        }
    }

    private fun loadDriveFiles(query: String? = null) {
        binding.txtDriveStatus.visibility = View.VISIBLE
        binding.txtDriveStatus.text = tr("Google Drive taranıyor…", "Scanning Google Drive…", "正在扫描 Google Drive…")
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val token = auth.getValidAccessToken()
                        ?: return@withContext Result.failure<List<DriveFileItem>>(
                            IllegalStateException(tr("Oturum süresi doldu, lütfen tekrar giriş yapın.", "Session expired. Please sign in again.", "登录已过期，请重新登录。"))
                        )
                    Result.success(DriveApiClient.listEbooks(token, query))
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            if (res.isSuccess) {
                val files = res.getOrNull().orEmpty()
                adapter.submitList(files)
                binding.txtDriveStatus.text = if (files.isEmpty()) {
                    tr("Eşleşen EPUB / PDF / TXT dosyası bulunamadı.", "No matching EPUB / PDF / TXT files found.", "未找到匹配的 EPUB / PDF / TXT 文件。")
                } else {
                    tr("${files.size} e-kitap bulundu.", "${files.size} e-books found.", "找到 ${files.size} 本电子书。")
                }
            } else {
                binding.txtDriveStatus.text = res.exceptionOrNull()?.message ?: tr("Liste alınamadı", "Could not load list", "无法加载列表")
            }
        }
    }

    private fun downloadDriveFile(item: DriveFileItem) {
        Toast.makeText(this, tr("\"${item.name}\" indiriliyor…", "Downloading \"${item.name}\"…", "正在下载“${item.name}”…"), Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val token = auth.getValidAccessToken()
                        ?: throw IllegalStateException(tr("Oturum geçersiz, tekrar giriş yapın.", "Session expired. Please sign in again.", "登录状态已失效，请重新登录。"))
                    val booksDir = File(filesDir, "books").apply { mkdirs() }
                    var dest = File(booksDir, item.name)
                    var idx = 1
                    while (dest.exists()) {
                        val base = item.name.substringBeforeLast('.')
                        val ext = item.name.substringAfterLast('.', "")
                        dest = File(booksDir, if (ext.isEmpty()) "${base}_$idx" else "${base}_$idx.$ext")
                        idx++
                    }
                    DriveApiClient.downloadFile(token, item.id, dest)
                    val ext = dest.extension.lowercase()
                    val format = BookFormat.fromExtension(ext) ?: when {
                        item.mimeType.contains("pdf") -> BookFormat.PDF
                        item.mimeType.contains("epub") -> BookFormat.EPUB
                        else -> BookFormat.TXT
                    }
                    val imported = BookImporter.importLocalFile(this@DriveActivity, dest, format, db)
                    Result.success(imported?.title ?: item.name)
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            if (res.isSuccess) {
                Toast.makeText(this@DriveActivity, tr("\"${res.getOrNull()}\" kitaplığa eklendi", "\"${res.getOrNull()}\" added to library", "《${res.getOrNull()}》已加入书库"), Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this@DriveActivity, res.exceptionOrNull()?.message ?: tr("İndirme hatası", "Download error", "下载出错"), Toast.LENGTH_LONG).show()
            }
        }
    }

    private class DriveFileAdapter(
        private val onDownload: (DriveFileItem) -> Unit
    ) : RecyclerView.Adapter<DriveFileAdapter.VH>() {

        private val items = mutableListOf<DriveFileItem>()

        fun submitList(list: List<DriveFileItem>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_drive_file, parent, false)
            LocaleHelper.localizeViewTree(view)
            return VH(view)
        }

        override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(items[position])

        override fun getItemCount(): Int = items.size

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            private val nameText: TextView = v.findViewById(R.id.driveFileName)
            private val metaText: TextView = v.findViewById(R.id.driveFileMeta)
            private val btnDownload: TextView = v.findViewById(R.id.btnDownloadFile)

            fun bind(item: DriveFileItem) {
                nameText.text = item.name
                val sizeStr = if (item.sizeBytes >= 1024 * 1024) {
                    String.format("%.1f MB", item.sizeBytes / (1024.0 * 1024.0))
                } else {
                    "${(item.sizeBytes / 1024).coerceAtLeast(1)} KB"
                }
                val ext = item.name.substringAfterLast('.', "").uppercase().ifEmpty { "DOSYA" }
                metaText.text = "$ext · $sizeStr"
                btnDownload.setOnClickListener { onDownload(item) }
            }
        }
    }
}
