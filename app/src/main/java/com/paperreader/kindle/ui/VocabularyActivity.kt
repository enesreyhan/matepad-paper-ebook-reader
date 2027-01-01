package com.paperreader.kindle.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.paperreader.kindle.R
import com.paperreader.kindle.data.LibraryDatabase
import com.paperreader.kindle.databinding.ActivityVocabularyBinding
import com.paperreader.kindle.drive.DriveApiClient
import com.paperreader.kindle.drive.DriveAuthManager
import com.paperreader.kindle.drive.DriveFolder
import com.paperreader.kindle.model.VocabularyEntry
import com.paperreader.kindle.util.LocaleHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class VocabularyActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVocabularyBinding
    private lateinit var db: LibraryDatabase
    private lateinit var auth: DriveAuthManager
    private lateinit var adapter: VocabAdapter

    private var allEntries: List<VocabularyEntry> = emptyList()
    private var filterMode = 0 // 0 = Learning, 1 = Mastered, 2 = All

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrapContext(newBase))
    }

    private fun tr(trText: String, enText: String, zhText: String? = null): String =
        LocaleHelper.t(this, trText, enText, zhText)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityVocabularyBinding.inflate(layoutInflater)
        setContentView(binding.root)
        LocaleHelper.localizeViewTree(binding.root)

        db = LibraryDatabase(this)
        auth = DriveAuthManager(this)

        adapter = VocabAdapter(
            onToggleMastered = { entry ->
                db.setVocabularyMastered(entry.id, !entry.mastered)
                reload()
            },
            onDelete = { entry ->
                db.deleteVocabulary(entry.id)
                reload()
            }
        )
        binding.vocabRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.vocabRecyclerView.adapter = adapter
        binding.vocabRecyclerView.itemAnimator = null

        binding.btnVocabBack.setOnClickListener { finish() }
        binding.tabVocabLearning.setOnClickListener { setFilter(0) }
        binding.tabVocabMastered.setOnClickListener { setFilter(1) }
        binding.tabVocabAll.setOnClickListener { setFilter(2) }
        binding.btnFlashcards.setOnClickListener { startFlashcards() }
        binding.btnExportVocabDrive.setOnClickListener { startDriveExportFlow() }

        reload()
    }

    private fun setFilter(mode: Int) {
        filterMode = mode
        val tabs = listOf(binding.tabVocabLearning, binding.tabVocabMastered, binding.tabVocabAll)
        tabs.forEachIndexed { idx, tv ->
            val sel = idx == mode
            tv.setBackgroundResource(if (sel) R.drawable.bg_kindle_pill_selected else R.drawable.bg_kindle_pill_unselected)
            tv.setTextColor(ContextCompat.getColor(this, if (sel) R.color.eink_white else R.color.eink_black))
        }
        applyFilter()
    }

    private fun reload() {
        allEntries = db.getAllVocabulary()
        applyFilter()
    }

    private fun applyFilter() {
        val list = when (filterMode) {
            0 -> allEntries.filter { !it.mastered }
            1 -> allEntries.filter { it.mastered }
            else -> allEntries
        }
        adapter.submitList(list)
        binding.vocabEmptyText.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        binding.vocabRecyclerView.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun startDriveExportFlow() {
        if (allEntries.isEmpty()) {
            Toast.makeText(this, tr("Aktarılacak kavram yok", "No concepts to export", "没有可导出的生词"), Toast.LENGTH_SHORT).show()
            return
        }
        if (!auth.isSignedIn() || !auth.hasDriveWriteScope()) {
            AlertDialog.Builder(this)
                .setTitle(tr("Google Drive İzni Gerekli", "Google Drive Permission Required", "需要 Google Drive 权限"))
                .setMessage(tr("Kavramları Google Drive klasörüne yüklemek için Drive hesabınıza yazma izniyle giriş yapmalısınız.", "You must sign in with write permission to upload concepts to a Drive folder.", "上传到 Drive 文件夹需要以写入权限登录 Drive 账号。"))
                .setPositiveButton(tr("Drive'a Git", "Open Drive", "前往 Drive")) { _, _ ->
                    if (!auth.hasDriveWriteScope()) auth.signOut()
                    startActivity(Intent(this, DriveActivity::class.java))
                }
                .setNegativeButton(tr("İptal", "Cancel", "取消"), null)
                .show()
            return
        }
        openDriveFolderPicker(listOf(DriveFolder("root", tr("Drive Ana Klasör", "Drive Root Folder", "Drive 根目录"))))
    }

    private fun openDriveFolderPicker(pathStack: List<DriveFolder>) {
        val currentFolder = pathStack.last()
        Toast.makeText(this, tr("${currentFolder.name} yükleniyor…", "Uploading to ${currentFolder.name}…", "正在上传到 ${currentFolder.name}…"), Toast.LENGTH_SHORT).show()

        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val token = auth.getValidAccessToken()
                        ?: throw IllegalStateException(tr("Oturum geçersiz, tekrar giriş yapın.", "Session expired. Please sign in again.", "登录状态已失效，请重新登录。"))
                    Result.success(DriveApiClient.listFolders(token, currentFolder.id))
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            if (res.isFailure) {
                Toast.makeText(
                    this@VocabularyActivity,
                    res.exceptionOrNull()?.message ?: tr("Klasörler alınamadı", "Could not load folders", "无法加载文件夹"),
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }

            val subfolders = res.getOrNull().orEmpty()
            val items = mutableListOf<String>()
            if (pathStack.size > 1) items.add(tr("⬆ Üst Klasör", "⬆ Up One Folder", "⬆ 上一级文件夹"))
            subfolders.forEach { items.add("📁 ${it.name}") }

            val titlePath = pathStack.joinToString(" > ") { it.name }
            AlertDialog.Builder(this@VocabularyActivity)
                .setTitle(tr("Klasör Seç: $titlePath", "Choose Folder: $titlePath", "选择文件夹：$titlePath"))
                .setItems(items.toTypedArray()) { _, which ->
                    val hasUp = pathStack.size > 1
                    if (hasUp && which == 0) {
                        openDriveFolderPicker(pathStack.dropLast(1))
                    } else {
                        val folderIdx = if (hasUp) which - 1 else which
                        openDriveFolderPicker(pathStack + subfolders[folderIdx])
                    }
                }
                .setPositiveButton(tr("Bu Klasöre Yükle", "Upload to This Folder", "上传到此文件夹")) { _, _ ->
                    uploadConceptsToFolder(currentFolder)
                }
                .setNeutralButton(tr("+ Yeni Klasör", "+ New Folder", "+ 新建文件夹")) { _, _ ->
                    showCreateFolderDialog(pathStack)
                }
                .setNegativeButton(tr("İptal", "Cancel", "取消"), null)
                .show()
        }
    }

    private fun showCreateFolderDialog(pathStack: List<DriveFolder>) {
        val parent = pathStack.last()
        val input = EditText(this).apply {
            hint = tr("Klasör adı (ör. Kavramlarım)", "Folder name (e.g. My Concepts)", "文件夹名称（例如：我的生词）")
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle(tr("Yeni Drive Klasörü", "New Drive Folder", "新建 Drive 文件夹"))
            .setView(input)
            .setPositiveButton(tr("Oluştur", "Create", "创建")) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                lifecycleScope.launch {
                    val res = withContext(Dispatchers.IO) {
                        try {
                            val token = auth.getValidAccessToken()
                                ?: throw IllegalStateException(tr("Oturum geçersiz", "Session expired", "登录状态已失效"))
                            Result.success(DriveApiClient.createFolder(token, name, parent.id))
                        } catch (e: Exception) {
                            Result.failure(e)
                        }
                    }
                    if (res.isSuccess) {
                        openDriveFolderPicker(pathStack + res.getOrNull()!!)
                    } else {
                        Toast.makeText(
                            this@VocabularyActivity,
                            res.exceptionOrNull()?.message ?: tr("Klasör oluşturulamadı", "Could not create folder", "文件夹创建失败"),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .setNegativeButton(tr("İptal", "Cancel", "取消")) { _, _ -> openDriveFolderPicker(pathStack) }
            .show()
    }

    private fun uploadConceptsToFolder(folder: DriveFolder) {
        val targetList = when (filterMode) {
            0 -> allEntries.filter { !it.mastered }.ifEmpty { allEntries }
            1 -> allEntries.filter { it.mastered }.ifEmpty { allEntries }
            else -> allEntries
        }
        Toast.makeText(this, tr("\"${folder.name}\" klasörüne yükleniyor…", "Uploading to folder \"${folder.name}\"…", "正在上传到文件夹“${folder.name}”…"), Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val token = auth.getValidAccessToken()
                        ?: throw IllegalStateException(tr("Oturum geçersiz", "Session expired", "登录状态已失效"))
                    val md = DriveApiClient.formatVocabularyMarkdown(targetList)
                    val fileName = "Kavramlar.md"
                    DriveApiClient.uploadMarkdownFile(token, folder.id, fileName, md)
                    Result.success(tr("${targetList.size} kavram \"$fileName\" olarak Drive'a yüklendi!", "${targetList.size} concepts uploaded to Drive as \"$fileName\"!", "${targetList.size} 个生词已作为“$fileName”上传到 Drive！"))
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            Toast.makeText(
                this@VocabularyActivity,
                res.getOrNull() ?: (res.exceptionOrNull()?.message ?: tr("Yükleme hatası", "Upload failed", "上传失败")),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun startFlashcards() {
        val deck = allEntries.filter { !it.mastered }.ifEmpty { allEntries }
        if (deck.isEmpty()) {
            Toast.makeText(this, tr("Çalışılacak kavram yok", "No concepts to study", "没有可学习的生词"), Toast.LENGTH_SHORT).show()
            return
        }
        showFlashcardFront(deck, 0)
    }

    private fun showFlashcardFront(deck: List<VocabularyEntry>, index: Int) {
        if (index >= deck.size) {
            Toast.makeText(this, tr("Tüm kartlar tamamlandı!", "All cards completed!", "所有卡片已学习完成！"), Toast.LENGTH_SHORT).show()
            reload()
            return
        }
        val card = deck[index]
        val frontMsg = buildString {
            append(card.word)
            if (card.contextSentence.isNotBlank() && card.contextSentence != card.word) {
                append("\n\n\"").append(card.contextSentence).append("\"")
            }
            if (card.bookTitle.isNotBlank()) {
                append("\n— ").append(card.bookTitle)
            }
        }
        AlertDialog.Builder(this)
            .setTitle(tr("Çalışma Kartı (${index + 1} / ${deck.size})", "Flashcard (${index + 1} / ${deck.size})", "学习卡片（${index + 1} / ${deck.size}）"))
            .setMessage(frontMsg)
            .setPositiveButton(tr("Anlamı Göster", "Show Meaning", "显示释义")) { _, _ ->
                showFlashcardBack(deck, index)
            }
            .setNegativeButton(tr("Kapat", "Close", "关闭"), null)
            .show()
    }

    private fun showFlashcardBack(deck: List<VocabularyEntry>, index: Int) {
        val card = deck[index]
        val backMsg = buildString {
            append(card.word).append("\n\n")
            if (card.translation.isNotBlank()) {
                append(tr("Çeviri: ", "Translation: ", "翻译：")).append(card.translation).append("\n\n")
            }
            if (card.definition.isNotBlank()) {
                append(card.definition)
            }
        }
        AlertDialog.Builder(this)
            .setTitle(tr("Kart (${index + 1} / ${deck.size})", "Card (${index + 1} / ${deck.size})", "卡片（${index + 1} / ${deck.size}）"))
            .setMessage(backMsg)
            .setPositiveButton(tr("Öğrendim", "Got It", "已掌握")) { _, _ ->
                db.setVocabularyMastered(card.id, true)
                showFlashcardFront(deck, index + 1)
            }
            .setNeutralButton(tr("Tekrar Çalış", "Study Again", "再次学习")) { _, _ ->
                showFlashcardFront(deck, index + 1)
            }
            .setNegativeButton(tr("Bitir", "Finish", "完成")) { _, _ -> reload() }
            .show()
    }

    private class VocabAdapter(
        private val onToggleMastered: (VocabularyEntry) -> Unit,
        private val onDelete: (VocabularyEntry) -> Unit
    ) : RecyclerView.Adapter<VocabAdapter.VH>() {

        private val items = mutableListOf<VocabularyEntry>()

        fun submitList(list: List<VocabularyEntry>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_vocabulary, parent, false)
            LocaleHelper.localizeViewTree(v)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(items[position])
        override fun getItemCount(): Int = items.size

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            private val wordText: TextView = v.findViewById(R.id.vocabWord)
            private val bookBadge: TextView = v.findViewById(R.id.vocabBookBadge)
            private val transText: TextView = v.findViewById(R.id.vocabTranslation)
            private val defText: TextView = v.findViewById(R.id.vocabDefinition)
            private val ctxText: TextView = v.findViewById(R.id.vocabContext)
            private val btnMastered: TextView = v.findViewById(R.id.btnVocabToggleMastered)
            private val btnDelete: TextView = v.findViewById(R.id.btnVocabDelete)

            fun bind(item: VocabularyEntry) {
                wordText.text = item.word
                bookBadge.text = item.bookTitle
                transText.text = item.translation
                transText.visibility = if (item.translation.isNotBlank()) View.VISIBLE else View.GONE
                defText.text = item.definition
                defText.visibility = if (item.definition.isNotBlank()) View.VISIBLE else View.GONE
                if (item.contextSentence.isNotBlank() && item.contextSentence != item.word) {
                    ctxText.text = "\"${item.contextSentence}\""
                    ctxText.visibility = View.VISIBLE
                } else {
                    ctxText.visibility = View.GONE
                }
                val ctx = itemView.context
                btnMastered.text = if (item.mastered) {
                    LocaleHelper.t(ctx, "Tekrar Öğren", "Study Again")
                } else {
                    LocaleHelper.t(ctx, "Öğrenildi İşaretle", "Mark Mastered")
                }
                btnMastered.setOnClickListener { onToggleMastered(item) }
                btnDelete.setOnClickListener { onDelete(item) }
            }
        }
    }
}
