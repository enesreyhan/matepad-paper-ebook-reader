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
import com.paperreader.kindle.databinding.ActivityNotebookBinding
import com.paperreader.kindle.drive.DriveApiClient
import com.paperreader.kindle.drive.DriveAuthManager
import com.paperreader.kindle.drive.DriveFolder
import com.paperreader.kindle.model.Book
import com.paperreader.kindle.model.Bookmark
import com.paperreader.kindle.model.Highlight
import com.paperreader.kindle.util.LocaleHelper
import com.paperreader.kindle.util.PublicStorageWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class NotebookActivity : AppCompatActivity() {

    private enum class NbFilter { ALL, HIGHLIGHTS, NOTES, BOOKMARKS }

    private sealed class NotebookEntry {
        data class HlItem(val hl: Highlight) : NotebookEntry()
        data class BmItem(val bm: Bookmark) : NotebookEntry()
    }

    private lateinit var binding: ActivityNotebookBinding
    private lateinit var db: LibraryDatabase
    private lateinit var auth: DriveAuthManager
    private lateinit var adapter: EntryAdapter

    private var book: Book? = null
    private var highlights: List<Highlight> = emptyList()
    private var bookmarks: List<Bookmark> = emptyList()
    private var currentFilter = NbFilter.ALL

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrapContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityNotebookBinding.inflate(layoutInflater)
        setContentView(binding.root)
        LocaleHelper.localizeViewTree(binding.root)

        db = LibraryDatabase.getInstance(this)
        auth = DriveAuthManager(this)

        val bookId = intent.getLongExtra(EXTRA_BOOK_ID, -1L)
        book = db.getBookById(bookId)
        if (book == null) {
            finish()
            return
        }

        binding.notebookSubtitle.text = book!!.title

        adapter = EntryAdapter(
            onJump = { chap, page ->
                val res = Intent().apply {
                    putExtra(EXTRA_JUMP_CHAPTER, chap)
                    putExtra(EXTRA_JUMP_PAGE, page)
                }
                setResult(RESULT_OK, res)
                finish()
            },
            onEditHl = { hl -> showEditNoteDialog(hl) },
            onDeleteEntry = { entry ->
                when (entry) {
                    is NotebookEntry.HlItem -> db.deleteHighlight(entry.hl.id)
                    is NotebookEntry.BmItem -> db.deleteBookmark(entry.bm.id)
                }
                reloadData()
            }
        )
        binding.notebookRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.notebookRecyclerView.adapter = adapter
        binding.notebookRecyclerView.itemAnimator = null

        binding.btnNotebookBack.setOnClickListener { finish() }
        binding.btnExportDrive.setOnClickListener { startDriveExportFlow() }
        binding.btnExportClippings.setOnClickListener { showLocalExportDialog() }

        binding.chipNbAll.setOnClickListener { setFilter(NbFilter.ALL) }
        binding.chipNbHighlights.setOnClickListener { setFilter(NbFilter.HIGHLIGHTS) }
        binding.chipNbNotes.setOnClickListener { setFilter(NbFilter.NOTES) }
        binding.chipNbBookmarks.setOnClickListener { setFilter(NbFilter.BOOKMARKS) }

        reloadData()
    }

    private fun setFilter(filter: NbFilter) {
        currentFilter = filter
        val map = mapOf(
            NbFilter.ALL to binding.chipNbAll,
            NbFilter.HIGHLIGHTS to binding.chipNbHighlights,
            NbFilter.NOTES to binding.chipNbNotes,
            NbFilter.BOOKMARKS to binding.chipNbBookmarks
        )
        map.forEach { (f, tv) ->
            val sel = f == filter
            tv.setBackgroundResource(if (sel) R.drawable.bg_kindle_pill_selected else R.drawable.bg_kindle_pill_unselected)
            tv.setTextColor(ContextCompat.getColor(this, if (sel) R.color.eink_white else R.color.eink_black))
        }
        renderFiltered()
    }

    private fun reloadData() {
        val currentBook = book ?: return
        highlights = db.getHighlights(currentBook.id)
        bookmarks = db.getBookmarks(currentBook.id)
        renderFiltered()
    }

    private fun renderFiltered() {
        val list = mutableListOf<NotebookEntry>()
        when (currentFilter) {
            NbFilter.ALL -> {
                highlights.forEach { list.add(NotebookEntry.HlItem(it)) }
                bookmarks.forEach { list.add(NotebookEntry.BmItem(it)) }
            }
            NbFilter.HIGHLIGHTS -> {
                highlights.filter { it.note.isBlank() }.forEach { list.add(NotebookEntry.HlItem(it)) }
            }
            NbFilter.NOTES -> {
                highlights.filter { it.note.isNotBlank() }.forEach { list.add(NotebookEntry.HlItem(it)) }
            }
            NbFilter.BOOKMARKS -> {
                bookmarks.forEach { list.add(NotebookEntry.BmItem(it)) }
            }
        }
        adapter.submitList(list)
        binding.notebookEmptyText.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        binding.notebookRecyclerView.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun showEditNoteDialog(hl: Highlight) {
        val input = EditText(this).apply {
            setText(hl.note)
            hint = "Notunuz…"
            minLines = 3
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("Notu Düzenle")
            .setView(input)
            .setPositiveButton("Kaydet") { _, _ ->
                db.updateHighlight(hl.id, input.text.toString().trim(), hl.style)
                reloadData()
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun showLocalExportDialog() {
        val currentBook = book ?: return
        if (highlights.isEmpty()) {
            Toast.makeText(
                this,
                LocaleHelper.t(this, "Dışa aktarılacak vurgu veya not yok", "No highlights or notes to export"),
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val safeTitle = PublicStorageWriter.sanitizeExportFileName(currentBook.title)
        val options = arrayOf(
            LocaleHelper.t(
                this,
                "Obsidian Markdown (.md) — Documents/$safeTitle - Notlar.md",
                "Obsidian Markdown (.md) — Documents/$safeTitle - Notlar.md"
            ),
            LocaleHelper.t(
                this,
                "Kindle Metin — Documents/My Clippings.txt",
                "Kindle Text — Documents/My Clippings.txt"
            )
        )
        AlertDialog.Builder(this)
            .setTitle(LocaleHelper.t(this, "Cihaza Kaydet", "Save to Device"))
            .setItems(options) { _, which ->
                if (which == 0) exportBookMarkdownLocal() else exportMyClippingsTxt()
            }
            .setNegativeButton(LocaleHelper.t(this, "İptal", "Cancel"), null)
            .show()
    }

    private fun exportBookMarkdownLocal() {
        val currentBook = book ?: return
        if (highlights.isEmpty()) return
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val safeTitle = PublicStorageWriter.sanitizeExportFileName(currentBook.title)
                    val fileName = "$safeTitle - Notlar.md"
                    val md = DriveApiClient.formatHighlightsMarkdown(currentBook.title, currentBook.author, highlights)
                    val savedPath = PublicStorageWriter.writeTextToDocuments(
                        context = this@NotebookActivity,
                        fileName = fileName,
                        content = md,
                        append = false,
                        mimeType = "text/markdown"
                    )
                    Result.success(savedPath)
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            if (res.isSuccess) {
                Toast.makeText(
                    this@NotebookActivity,
                    "${res.getOrNull()} dosyasına kaydedildi",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                Toast.makeText(
                    this@NotebookActivity,
                    res.exceptionOrNull()?.message ?: "Dışa aktarma hatası",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun exportMyClippingsTxt() {
        val currentBook = book ?: return
        if (highlights.isEmpty()) {
            Toast.makeText(this, "Dışa aktarılacak vurgu veya not yok", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val existing = PublicStorageWriter.readTextFromDocuments(
                        context = this@NotebookActivity,
                        fileName = "My Clippings.txt"
                    )
                    val incoming = DriveApiClient.formatMyClippingsTxt(currentBook.title, currentBook.author, highlights)
                    val merged = DriveApiClient.mergeMyClippingsTxt(existing, incoming)
                    val savedPath = PublicStorageWriter.writeTextToDocuments(
                        context = this@NotebookActivity,
                        fileName = "My Clippings.txt",
                        content = merged,
                        append = false,
                        mimeType = "text/plain"
                    )
                    Result.success(savedPath)
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            if (res.isSuccess) {
                Toast.makeText(
                    this@NotebookActivity,
                    "${res.getOrNull()} dosyasına kaydedildi",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                Toast.makeText(
                    this@NotebookActivity,
                    res.exceptionOrNull()?.message ?: "Dışa aktarma hatası",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun startDriveExportFlow() {
        if (highlights.isEmpty()) {
            Toast.makeText(this, "Aktarılacak not veya vurgu yok", Toast.LENGTH_SHORT).show()
            return
        }
        if (!auth.isSignedIn() || !auth.hasDriveWriteScope()) {
            AlertDialog.Builder(this)
                .setTitle("Google Drive İzni Gerekli")
                .setMessage("Notları Drive klasörüne yüklemek için Google Drive hesabınıza yazma izniyle giriş yapmalısınız.")
                .setPositiveButton("Drive'a Git") { _, _ ->
                    if (!auth.hasDriveWriteScope()) auth.signOut()
                    startActivity(Intent(this, DriveActivity::class.java))
                }
                .setNegativeButton("İptal", null)
                .show()
            return
        }
        openDriveFolderPicker(listOf(DriveFolder("root", "Drive Ana Klasör")))
    }

    private fun openDriveFolderPicker(pathStack: List<DriveFolder>) {
        val currentFolder = pathStack.last()
        Toast.makeText(this, "${currentFolder.name} yükleniyor…", Toast.LENGTH_SHORT).show()

        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val token = auth.getValidAccessToken()
                        ?: throw IllegalStateException("Oturum geçersiz, tekrar giriş yapın.")
                    Result.success(DriveApiClient.listFolders(token, currentFolder.id))
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            if (res.isFailure) {
                Toast.makeText(
                    this@NotebookActivity,
                    res.exceptionOrNull()?.message ?: "Klasörler alınamadı",
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }

            val subfolders = res.getOrNull().orEmpty()
            val items = mutableListOf<String>()
            if (pathStack.size > 1) items.add("⬆ Üst Klasör")
            subfolders.forEach { items.add("📁 ${it.name}") }

            val titlePath = pathStack.joinToString(" > ") { it.name }
            AlertDialog.Builder(this@NotebookActivity)
                .setTitle("Klasör Seç: $titlePath")
                .setItems(items.toTypedArray()) { _, which ->
                    val hasUp = pathStack.size > 1
                    if (hasUp && which == 0) {
                        openDriveFolderPicker(pathStack.dropLast(1))
                    } else {
                        val folderIdx = if (hasUp) which - 1 else which
                        openDriveFolderPicker(pathStack + subfolders[folderIdx])
                    }
                }
                .setPositiveButton("Bu Klasöre Yükle") { _, _ ->
                    uploadToFolder(currentFolder)
                }
                .setNeutralButton("+ Yeni Klasör") { _, _ ->
                    showCreateFolderDialog(pathStack)
                }
                .setNegativeButton("İptal", null)
                .show()
        }
    }

    private fun showCreateFolderDialog(pathStack: List<DriveFolder>) {
        val parent = pathStack.last()
        val input = EditText(this).apply {
            hint = "Klasör adı (ör. Kitap Notlarım)"
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("Yeni Drive Klasörü")
            .setView(input)
            .setPositiveButton("Oluştur") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                lifecycleScope.launch {
                    val res = withContext(Dispatchers.IO) {
                        try {
                            val token = auth.getValidAccessToken()
                                ?: throw IllegalStateException("Oturum geçersiz")
                            Result.success(DriveApiClient.createFolder(token, name, parent.id))
                        } catch (e: Exception) {
                            Result.failure(e)
                        }
                    }
                    if (res.isSuccess) {
                        openDriveFolderPicker(pathStack + res.getOrNull()!!)
                    } else {
                        Toast.makeText(
                            this@NotebookActivity,
                            res.exceptionOrNull()?.message ?: "Klasör oluşturulamadı",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .setNegativeButton("İptal") { _, _ -> openDriveFolderPicker(pathStack) }
            .show()
    }

    private fun uploadToFolder(folder: DriveFolder) {
        val currentBook = book ?: return
        Toast.makeText(this, "\"${folder.name}\" klasörüne yükleniyor…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val token = auth.getValidAccessToken()
                        ?: throw IllegalStateException("Oturum geçersiz")
                    val safeTitle = currentBook.title.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(70)
                    val md = DriveApiClient.formatHighlightsMarkdown(
                        bookTitle = currentBook.title,
                        author = currentBook.author,
                        highlights = highlights
                    )
                    val mdName = "$safeTitle - Notlar.md"
                    DriveApiClient.uploadMarkdownFile(token, folder.id, mdName, md)
                    Result.success(mdName)
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            if (res.isSuccess) {
                Toast.makeText(
                    this@NotebookActivity,
                    "Drive'a yüklendi: ${res.getOrNull()}",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                Toast.makeText(
                    this@NotebookActivity,
                    res.exceptionOrNull()?.message ?: "Yükleme hatası",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private class EntryAdapter(
        private val onJump: (Int, Int) -> Unit,
        private val onEditHl: (Highlight) -> Unit,
        private val onDeleteEntry: (NotebookEntry) -> Unit
    ) : RecyclerView.Adapter<EntryAdapter.VH>() {

        private val items = mutableListOf<NotebookEntry>()

        fun submitList(list: List<NotebookEntry>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_highlight, parent, false)
            LocaleHelper.localizeViewTree(v)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(items[position])
        override fun getItemCount(): Int = items.size

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            private val metaText: TextView = v.findViewById(R.id.hlMetaText)
            private val quoteText: TextView = v.findViewById(R.id.hlQuoteText)
            private val noteText: TextView = v.findViewById(R.id.hlNoteText)
            private val btnJump: TextView = v.findViewById(R.id.btnHlJump)
            private val btnEdit: TextView = v.findViewById(R.id.btnHlEdit)
            private val btnDelete: TextView = v.findViewById(R.id.btnHlDelete)

            fun bind(entry: NotebookEntry) {
                val ctx = itemView.context
                when (entry) {
                    is NotebookEntry.HlItem -> {
                        val hl = entry.hl
                        val chap = hl.chapterTitle.ifBlank {
                            LocaleHelper.t(ctx, "Sayfa ${hl.pageIndex + 1}", "Page ${hl.pageIndex + 1}")
                        }
                        val badge = when {
                            hl.note.isNotBlank() -> LocaleHelper.t(ctx, "NOT", "NOTE")
                            hl.style == Highlight.STYLE_UNDERLINE -> LocaleHelper.t(ctx, "ALT ÇİZGİ", "UNDERLINE")
                            else -> LocaleHelper.t(ctx, "VURGU", "HIGHLIGHT")
                        }
                        metaText.text = "[$badge] $chap"
                        quoteText.text = hl.selectedText
                        if (hl.note.isNotBlank()) {
                            noteText.visibility = View.VISIBLE
                            noteText.text = LocaleHelper.t(ctx, "Not: ${hl.note}", "Note: ${hl.note}")
                        } else {
                            noteText.visibility = View.GONE
                        }
                        btnEdit.visibility = View.VISIBLE
                        btnEdit.setOnClickListener { onEditHl(hl) }
                        btnJump.setOnClickListener { onJump(hl.chapterIndex, hl.pageIndex) }
                        btnDelete.setOnClickListener { onDeleteEntry(entry) }
                    }
                    is NotebookEntry.BmItem -> {
                        val bm = entry.bm
                        metaText.text = LocaleHelper.t(
                            ctx,
                            "[YER İMİ] Sayfa ${bm.pageIndex + 1}",
                            "[BOOKMARK] Page ${bm.pageIndex + 1}"
                        )
                        quoteText.text = bm.label
                        noteText.visibility = View.GONE
                        btnEdit.visibility = View.GONE
                        btnJump.setOnClickListener { onJump(bm.chapterIndex, bm.pageIndex) }
                        btnDelete.setOnClickListener { onDeleteEntry(entry) }
                    }
                }
            }
        }
    }

    companion object {
        const val EXTRA_BOOK_ID = "extra_book_id"
        const val EXTRA_JUMP_CHAPTER = "extra_jump_chapter"
        const val EXTRA_JUMP_PAGE = "extra_jump_page"
    }
}
