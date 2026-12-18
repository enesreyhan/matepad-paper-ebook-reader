package com.paperreader.kindle.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.LruCache
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.paperreader.kindle.R
import com.paperreader.kindle.data.LibraryDatabase
import com.paperreader.kindle.databinding.ActivityReaderBinding
import com.paperreader.kindle.drive.DriveApiClient
import com.paperreader.kindle.drive.DriveAuthManager
import com.paperreader.kindle.drive.DriveFolder
import com.paperreader.kindle.model.Book
import com.paperreader.kindle.model.BookFormat
import com.paperreader.kindle.model.Bookmark
import com.paperreader.kindle.model.Highlight
import com.paperreader.kindle.model.NormalizedRect
import com.paperreader.kindle.model.ReaderSettings
import com.paperreader.kindle.model.VocabularyEntry
import com.paperreader.kindle.parser.BookImporter
import com.paperreader.kindle.parser.CustomFontManager
import com.paperreader.kindle.parser.DictionaryClient
import com.paperreader.kindle.parser.EpubChapter
import com.paperreader.kindle.parser.EpubParser
import com.paperreader.kindle.parser.PdfAnnotationExporter
import com.paperreader.kindle.parser.PdfTextExtractor
import com.paperreader.kindle.parser.PdfWordBox
import com.paperreader.kindle.util.LocaleHelper
import com.paperreader.kindle.util.PublicStorageWriter
import com.tom_roush.pdfbox.pdmodel.PDDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class ReaderActivity : AppCompatActivity() {

    private lateinit var binding: ActivityReaderBinding
    private lateinit var db: LibraryDatabase
    private lateinit var settings: ReaderSettings

    private var book: Book? = null
    private var epubDir: File? = null
    private var chapters: List<EpubChapter> = emptyList()
    private var txtHtmlCache: String? = null

    private var currentChapterIndex = 0
    private var currentPageIndex = 0
    private var currentChapterPageCount = 1
    private var chapterWordCount = 0
    private var pendingGoToLastPage = false
    private var pageTurnCounter = 0

    // Kindle Page Flip origin (chapterIndex to pageIndex)
    private var pageFlipOrigin: Pair<Int, Int>? = null

    // PDF state (rendering + selectable word coordinates)
    private var pdfPfd: ParcelFileDescriptor? = null
    private var pdfRenderer: PdfRenderer? = null
    private var pdfDocument: PDDocument? = null
    private val pdfDocLock = Any()
    private var pdfPageCount = 0
    private var currentPdfBitmap: Bitmap? = null
    private var isPdfScrollMode = true
    private val pdfBitmapCache = LruCache<Int, Bitmap>(6)
    private val pdfWordCache = LruCache<Int, List<PdfWordBox>>(24)
    private var pdfScrollAdapter: PdfScrollAdapter? = null

    private var activePdfOverlay: PdfTextSelectionOverlayView? = null
    private var selectedPdfPageIndex = 0
    private var selectedPdfLineRects: List<NormalizedRect> = emptyList()
    private var lastValidPdfLineRects: List<NormalizedRect> = emptyList()

    // Optional M-Pencil Stylus state (OFF by default; finger never draws ink)
    private var isStylusModeActive = false
    private var activeInkTool = PdfInkOverlayView.ActiveTool.PEN
    private var lastEditedInkOverlay: PdfInkOverlayView? = null

    private var isHudVisible = false
    private var isSettingsVisible = false
    private var selectedText = ""
    private var lastNonEmptySelectedText = ""
    private var footerMode = 0 // 0 = Page/Progress, 1 = Chapter time, 2 = Book time, 3 = Hidden

    private val clockFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

    private val notebookLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val chap = result.data!!.getIntExtra(NotebookActivity.EXTRA_JUMP_CHAPTER, -1)
            val page = result.data!!.getIntExtra(NotebookActivity.EXTRA_JUMP_PAGE, 0)
            if (chap >= 0) {
                if (book?.format == BookFormat.PDF) {
                    goToPdfPage(page)
                } else {
                    currentPageIndex = page
                    pendingGoToLastPage = false
                    if (chap == currentChapterIndex) {
                        jumpToWebViewPage(page)
                    } else {
                        loadEpubChapter(chap)
                    }
                }
            }
        } else {
            if (book?.format == BookFormat.PDF) {
                if (isPdfScrollMode) {
                    pdfScrollAdapter?.notifyDataSetChanged()
                } else {
                    refreshPdfPageHighlights(currentPageIndex)
                }
            } else {
                applyChapterHighlightsToWebView()
            }
        }
    }

    private val importFontLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val imported = CustomFontManager.importFontFromUri(this, uri)
            if (imported != null) {
                Toast.makeText(this, "\"${imported.name}\" fontu eklendi", Toast.LENGTH_SHORT).show()
                updateSettings {
                    copy(
                        fontFamily = ReaderSettings.FONT_CUSTOM,
                        customFontPath = imported.file.absolutePath
                    )
                }
            } else {
                Toast.makeText(this, "Lütfen geçerli bir .ttf veya .otf dosyası seçin", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrapContext(newBase))
    }

    private fun tr(trText: String, enText: String): String = LocaleHelper.t(this, trText, enText)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityReaderBinding.inflate(layoutInflater)
        setContentView(binding.root)
        LocaleHelper.localizeViewTree(binding.root)

        db = LibraryDatabase(this)
        settings = ReaderSettings.load(this)
        isPdfScrollMode = ReaderSettings.isPdfVerticalScroll(this)
        isStylusModeActive = intent.getBooleanExtra(EXTRA_FORCE_STYLUS_MODE, false) ||
            ReaderSettings.isPdfStylusActive(this)

        applyOrientationSetting()
        setupWebView()
        setupSinglePagePdfOverlay()
        setupStylusToolbar()
        setupPdfScrollView()
        setupListeners()
        applyThemeToChrome()
        loadTargetBook()
    }

    override fun onResume() {
        super.onResume()
        settings = ReaderSettings.load(this)
        applyOrientationSetting()
        updateHudInfo()
    }

    override fun onDestroy() {
        super.onDestroy()
        saveCurrentProgress()
        closePdf()
        binding.readerWebView.destroy()
    }

    override fun onPause() {
        super.onPause()
        saveCurrentProgress()
    }

    private fun applyOrientationSetting() {
        requestedOrientation = when (settings.orientation) {
            ReaderSettings.ORIENT_PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            ReaderSettings.ORIENT_LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private fun setupWebView() {
        binding.readerWebView.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = true
            cacheMode = WebSettings.LOAD_NO_CACHE
            builtInZoomControls = false
            displayZoomControls = false
        }
        binding.readerWebView.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        binding.readerWebView.isVerticalScrollBarEnabled = false
        binding.readerWebView.isHorizontalScrollBarEnabled = false
        binding.readerWebView.addJavascriptInterface(PaperReaderBridge(), "PaperReaderBridge")

        binding.readerWebView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                view?.postDelayed({
                    applyChapterHighlightsToWebView()
                    view.evaluateJavascript("window.__prGetWordCount()") { wc ->
                        chapterWordCount = wc?.trim('"')?.toIntOrNull() ?: 0
                    }
                    view.evaluateJavascript("window.__prGetPageCount()") { res ->
                        val count = res?.trim('"')?.toIntOrNull()?.coerceAtLeast(1) ?: 1
                        currentChapterPageCount = count
                        if (pendingGoToLastPage) {
                            currentPageIndex = (count - 1).coerceAtLeast(0)
                            pendingGoToLastPage = false
                        } else {
                            currentPageIndex = currentPageIndex.coerceIn(0, count - 1)
                        }
                        jumpToWebViewPage(currentPageIndex)
                    }
                }, 90)
            }
        }
    }

    private fun setupSinglePagePdfOverlay() {
        bindPdfOverlayCallbacks(binding.pdfTextOverlay, pageIdxProvider = { currentPageIndex }, singlePageMode = true)
        binding.pdfInkOverlay.onStrokesChanged = { updated ->
            book?.let { b ->
                lastEditedInkOverlay = binding.pdfInkOverlay
                db.replacePdfStrokesForPage(b.id, currentPageIndex, updated)
            }
        }
    }

    private fun setupStylusToolbar() {
        binding.btnToggleStylusMode.setOnClickListener {
            setStylusMode(!isStylusModeActive)
        }
        binding.btnInkClose.setOnClickListener {
            setStylusMode(false)
        }
        binding.btnInkPen.setOnClickListener {
            selectInkTool(PdfInkOverlayView.ActiveTool.PEN)
        }
        binding.btnInkUnderline.setOnClickListener {
            selectInkTool(PdfInkOverlayView.ActiveTool.UNDERLINE)
        }
        binding.btnInkHighlighter.setOnClickListener {
            selectInkTool(PdfInkOverlayView.ActiveTool.HIGHLIGHTER)
        }
        binding.btnInkEraser.setOnClickListener {
            selectInkTool(PdfInkOverlayView.ActiveTool.ERASER)
        }
        binding.btnInkUndo.setOnClickListener {
            val targetOverlay = resolveTargetInkOverlay()
            if (targetOverlay == null || !targetOverlay.undoLastStroke()) {
                Toast.makeText(this, "Bu sayfada geri alınacak çizim yok", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnInkClear.setOnClickListener {
            val targetOverlay = resolveTargetInkOverlay()
            if (targetOverlay == null || targetOverlay.getStrokes().isEmpty()) {
                Toast.makeText(this, "Bu sayfada silinecek çizim yok", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            AlertDialog.Builder(this)
                .setTitle("Sayfa Çizimlerini Temizle")
                .setMessage("Bu sayfadaki tüm kalem çizimleri silinsin mi? (Metin vurguları korunur)")
                .setPositiveButton("Temizle") { _, _ -> targetOverlay.clearPageStrokes() }
                .setNegativeButton("İptal", null)
                .show()
        }
        binding.btnInkExportPdf.setOnClickListener {
            showExportAnnotatedPdfDialog()
        }
        refreshStylusUi()
    }

    private fun resolveTargetInkOverlay(): PdfInkOverlayView? {
        if (book?.format != BookFormat.PDF) return null
        if (!isPdfScrollMode) return binding.pdfInkOverlay
        lastEditedInkOverlay?.takeIf { it.isAttachedToWindow && it.getStrokes().isNotEmpty() }?.let { return it }
        val vh = binding.pdfScrollRecyclerView.findViewHolderForAdapterPosition(currentPageIndex) as? PdfScrollAdapter.PageVH
        return vh?.inkOverlayView()
    }

    private fun setStylusMode(enabled: Boolean) {
        if (book?.format != BookFormat.PDF) return
        isStylusModeActive = enabled
        if (enabled) {
            clearAnySelection()
            Toast.makeText(
                this,
                "Kalem modu açık: M-Pencil ile çizebilir, parmağınızla sayfa çevirip metin seçebilirsiniz.",
                Toast.LENGTH_SHORT
            ).show()
        }
        refreshStylusUi()
    }

    private fun selectInkTool(tool: PdfInkOverlayView.ActiveTool) {
        activeInkTool = tool
        refreshStylusUi()
    }

    private fun refreshStylusUi() {
        val isPdf = book?.format == BookFormat.PDF
        binding.btnToggleStylusMode.visibility = if (isPdf) View.VISIBLE else View.GONE
        binding.btnToggleStylusMode.text = if (isStylusModeActive) {
            tr("✎ Kalem: Açık", "✎ Stylus: On")
        } else {
            tr("✎ Kalem", "✎ Stylus")
        }
        binding.btnToggleStylusMode.setBackgroundResource(
            if (isStylusModeActive) R.drawable.bg_eink_chip_selected else R.drawable.bg_eink_chip_unselected
        )
        binding.btnToggleStylusMode.setTextColor(
            ContextCompat.getColor(this, if (isStylusModeActive) R.color.eink_white else R.color.eink_black)
        )

        binding.pdfStylusToolbar.visibility = if (isPdf && isStylusModeActive) View.VISIBLE else View.GONE
        binding.pdfInkOverlay.stylusModeEnabled = isPdf && isStylusModeActive
        binding.pdfInkOverlay.activeTool = activeInkTool

        val toolButtons = mapOf(
            PdfInkOverlayView.ActiveTool.PEN to binding.btnInkPen,
            PdfInkOverlayView.ActiveTool.UNDERLINE to binding.btnInkUnderline,
            PdfInkOverlayView.ActiveTool.HIGHLIGHTER to binding.btnInkHighlighter,
            PdfInkOverlayView.ActiveTool.ERASER to binding.btnInkEraser
        )
        toolButtons.forEach { (tool, btn) ->
            val sel = activeInkTool == tool
            btn.setBackgroundResource(if (sel) R.drawable.bg_eink_chip_selected else R.drawable.bg_eink_chip_unselected)
            btn.setTextColor(ContextCompat.getColor(this, if (sel) R.color.eink_white else R.color.eink_black))
        }

        if (isPdf && isPdfScrollMode) {
            for (i in 0 until binding.pdfScrollRecyclerView.childCount) {
                val child = binding.pdfScrollRecyclerView.getChildAt(i)
                val vh = binding.pdfScrollRecyclerView.getChildViewHolder(child) as? PdfScrollAdapter.PageVH
                vh?.syncInkState(isStylusModeActive, activeInkTool)
            }
        }
    }

    private fun showExportAnnotatedPdfDialog() {
        val currentBook = book ?: return
        if (currentBook.format != BookFormat.PDF) return
        val options = arrayOf(
            "Cihaza Kaydet (Documents/ Klasörüne)",
            "Google Drive Klasörüne Yükle"
        )
        AlertDialog.Builder(this)
            .setTitle("İşaretli PDF'i Dışa Aktar")
            .setItems(options) { _, which ->
                if (which == 0) {
                    exportAnnotatedPdfToDocuments(currentBook)
                } else {
                    startExportAnnotatedPdfToDrive(currentBook)
                }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun exportAnnotatedPdfToDocuments(currentBook: Book) {
        Toast.makeText(this, "İşaretli PDF hazırlanıyor…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val safeName = currentBook.title.replace(Regex("[^a-zA-Z0-9ğüşöçıİĞÜŞÖÇ _-]"), "").trim()
                        .ifEmpty { "Kitap" }
                    val outName = "${safeName}_Notlu.pdf"
                    val tmpOut = File(cacheDir, outName)
                    PdfAnnotationExporter.exportAnnotatedPdf(File(currentBook.filePath), currentBook.id, db, tmpOut)
                    val savedPath = PublicStorageWriter.copyFileToDocuments(
                        this@ReaderActivity,
                        tmpOut,
                        outName,
                        "application/pdf"
                    )
                    tmpOut.delete()
                    Result.success("Kaydedildi: $savedPath")
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            Toast.makeText(
                this@ReaderActivity,
                res.getOrNull() ?: (res.exceptionOrNull()?.message ?: "Dışa aktarma hatası"),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun startExportAnnotatedPdfToDrive(currentBook: Book) {
        val auth = DriveAuthManager(this)
        if (!auth.isSignedIn() || !auth.hasDriveWriteScope()) {
            Toast.makeText(this, "Önce Google Drive ekranından yazma izniyle giriş yapın", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, DriveActivity::class.java))
            return
        }
        pickDriveFolderForPdf(auth, currentBook, listOf(DriveFolder("root", "Drive Ana Klasör")))
    }

    private fun pickDriveFolderForPdf(
        auth: DriveAuthManager,
        currentBook: Book,
        pathStack: List<DriveFolder>
    ) {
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
                Toast.makeText(this@ReaderActivity, res.exceptionOrNull()?.message ?: "Klasörler alınamadı", Toast.LENGTH_LONG).show()
                return@launch
            }
            val subfolders = res.getOrNull().orEmpty()
            val items = mutableListOf<String>()
            if (pathStack.size > 1) items.add("⬆ Üst Klasör")
            subfolders.forEach { items.add("📁 ${it.name}") }

            AlertDialog.Builder(this@ReaderActivity)
                .setTitle("PDF Yükleme Klasörü: ${currentFolder.name}")
                .setItems(items.toTypedArray()) { _, which ->
                    val hasUp = pathStack.size > 1
                    if (hasUp && which == 0) {
                        pickDriveFolderForPdf(auth, currentBook, pathStack.dropLast(1))
                    } else {
                        val idx = if (hasUp) which - 1 else which
                        pickDriveFolderForPdf(auth, currentBook, pathStack + subfolders[idx])
                    }
                }
                .setPositiveButton("Bu Klasöre Yükle") { _, _ ->
                    Toast.makeText(this@ReaderActivity, "İşaretli PDF Drive'a yükleniyor…", Toast.LENGTH_SHORT).show()
                    lifecycleScope.launch {
                        val upRes = withContext(Dispatchers.IO) {
                            try {
                                val token = auth.getValidAccessToken() ?: throw IllegalStateException("Oturum geçersiz")
                                val safeName = currentBook.title.replace(Regex("[^a-zA-Z0-9ğüşöçıİĞÜŞÖÇ _-]"), "").trim()
                                    .ifEmpty { "Kitap" }
                                val outName = "${safeName}_Notlu.pdf"
                                val tmpOut = File(cacheDir, outName)
                                PdfAnnotationExporter.exportAnnotatedPdf(File(currentBook.filePath), currentBook.id, db, tmpOut)
                                DriveApiClient.uploadBinaryFile(token, currentFolder.id, outName, "application/pdf", tmpOut)
                                tmpOut.delete()
                                Result.success("\"$outName\" Drive klasörüne yüklendi!")
                            } catch (e: Exception) {
                                Result.failure(e)
                            }
                        }
                        Toast.makeText(
                            this@ReaderActivity,
                            upRes.getOrNull() ?: (upRes.exceptionOrNull()?.message ?: "Yükleme hatası"),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                .setNegativeButton("İptal", null)
                .show()
        }
    }

    private fun bindPdfOverlayCallbacks(
        overlay: PdfTextSelectionOverlayView,
        pageIdxProvider: () -> Int,
        singlePageMode: Boolean
    ) {
        overlay.enableVerticalSwipePageTurn = singlePageMode
        overlay.onSelectionChanged = { text, rects ->
            if (text.isNotBlank()) {
                if (activePdfOverlay != null && activePdfOverlay !== overlay) {
                    activePdfOverlay?.clearSelection(notify = false)
                }
                activePdfOverlay = overlay
                selectedPdfPageIndex = pageIdxProvider()
                selectedPdfLineRects = rects
                lastValidPdfLineRects = rects
                selectedText = text
                lastNonEmptySelectedText = text
                binding.selectionBar.visibility = View.VISIBLE
            } else if (activePdfOverlay === overlay) {
                selectedText = ""
                selectedPdfLineRects = emptyList()
                binding.selectionBar.postDelayed({
                    if (selectedText.isBlank()) {
                        binding.selectionBar.visibility = View.GONE
                    }
                }, 150)
            }
        }
        overlay.onHighlightClicked = { hlId ->
            showHighlightDetailsDialog(hlId)
        }
        overlay.onEmptyTap = { x ->
            handleTap(x, binding.readerContentArea.width.coerceAtLeast(1))
        }
        overlay.onPageSwipe = { delta ->
            if (delta > 0) nextPage() else prevPage()
        }
        overlay.onNoTextLayerDetected = {
            Toast.makeText(
                this,
                "Bu PDF sayfasında seçilebilir metin katmanı yok (taranmış görsel PDF).",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun setupPdfScrollView() {
        val lm = LinearLayoutManager(this, LinearLayoutManager.VERTICAL, false)
        binding.pdfScrollRecyclerView.layoutManager = lm
        binding.pdfScrollRecyclerView.itemAnimator = null

        binding.pdfScrollRecyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (!isPdfScrollMode || book?.format != BookFormat.PDF) return
                val first = lm.findFirstVisibleItemPosition()
                val last = lm.findLastVisibleItemPosition()
                if (first != RecyclerView.NO_POSITION) {
                    val mid = if (last >= first) (first + last) / 2 else first
                    if (mid != currentPageIndex && mid in 0 until pdfPageCount) {
                        currentPageIndex = mid
                        updateHudInfo()
                        updateBookmarkIcon()
                        saveCurrentProgress()
                    }
                }
            }
        })
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupListeners() {
        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (selectedText.isNotEmpty()) {
                    clearAnySelection()
                    return true
                }
                val width = binding.readerContentArea.width.coerceAtLeast(1)
                handleTap(e.x, width)
                return true
            }

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                if (selectedText.isNotEmpty() || e1 == null) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if (abs(dx) > 90 && abs(dx) > abs(dy) * 1.4f) {
                    if (dx < 0) nextPage() else prevPage()
                    return true
                }
                return false
            }
        })

        binding.readerWebView.setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)
            false
        }

        binding.kindleFooter.setOnClickListener {
            footerMode = (footerMode + 1) % 4
            updateHudInfo()
        }

        binding.btnPageFlipReturn.setOnClickListener {
            val origin = pageFlipOrigin ?: return@setOnClickListener
            pageFlipOrigin = null
            binding.btnPageFlipReturn.visibility = View.GONE
            if (book?.format == BookFormat.PDF) {
                goToPdfPage(origin.second)
            } else {
                currentPageIndex = origin.second
                pendingGoToLastPage = false
                if (origin.first == currentChapterIndex) {
                    jumpToWebViewPage(origin.second)
                } else {
                    loadEpubChapter(origin.first)
                }
            }
        }

        binding.btnReaderBack.setOnClickListener { finish() }
        binding.btnToc.setOnClickListener { showTocAndBookmarksDialog() }
        binding.btnBookmark.setOnClickListener { toggleBookmark() }
        binding.btnReaderSearch.setOnClickListener { showSearchInBookDialog() }
        binding.btnNotebook.setOnClickListener { openNotebook() }
        binding.btnReaderMore.setOnClickListener { showOverflowMenu() }

        // Selection bar listeners (Unified across EPUB, TXT, and PDF!)
        binding.btnSelShade.setOnClickListener {
            saveSelectionAsHighlight(Highlight.STYLE_SHADE, "", currentOrLastSelection())
        }
        binding.btnSelUnderline.setOnClickListener {
            saveSelectionAsHighlight(Highlight.STYLE_UNDERLINE, "", currentOrLastSelection())
        }
        binding.btnSelNote.setOnClickListener {
            showAddNoteDialog(currentOrLastSelection())
        }
        binding.btnSelDictionary.setOnClickListener {
            showDictionaryAndTranslationCard(currentOrLastSelection())
        }
        binding.btnSelXray.setOnClickListener {
            performXrayLookup(currentOrLastSelection())
        }
        binding.btnSelShare.setOnClickListener {
            shareSelectedQuote(currentOrLastSelection())
        }

        binding.btnDisplaySettings.setOnClickListener {
            if (book?.format == BookFormat.PDF) {
                clearAnySelection()
                isPdfScrollMode = !isPdfScrollMode
                ReaderSettings.setPdfVerticalScroll(this, isPdfScrollMode)
                applyPdfDisplayMode()
                Toast.makeText(
                    this,
                    if (isPdfScrollMode) "PDF: Sürekli Kaydırma + Sağ/Sol Dokunma"
                    else "PDF: Tek Sayfa (Kaydır / Sağ-Sol Dokun)",
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            isSettingsVisible = !isSettingsVisible
            binding.displaySettingsPanel.visibility = if (isSettingsVisible) View.VISIBLE else View.GONE
            if (isSettingsVisible) refreshSettingsUi()
        }

        binding.btnCloseSettings.setOnClickListener {
            isSettingsVisible = false
            binding.displaySettingsPanel.visibility = View.GONE
        }

        binding.pageSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                if (pageFlipOrigin == null) {
                    pageFlipOrigin = currentChapterIndex to currentPageIndex
                }
            }

            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                if (book?.format == BookFormat.PDF) {
                    goToPdfPage(progress)
                } else {
                    currentPageIndex = progress.coerceIn(0, (currentChapterPageCount - 1).coerceAtLeast(0))
                    jumpToWebViewPage(currentPageIndex)
                }
                val origin = pageFlipOrigin
                if (origin != null && (origin.first != currentChapterIndex || origin.second != currentPageIndex)) {
                    binding.btnPageFlipReturn.text = "↩ Kaldığım Yere Dön (Sayfa ${origin.second + 1})"
                    binding.btnPageFlipReturn.visibility = View.VISIBLE
                }
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        // Aa Display settings controls
        binding.btnLoadPreset.setOnClickListener { showLoadPresetDialog() }
        binding.btnSavePreset.setOnClickListener { showSavePresetDialog() }

        binding.btnFontSerif.setOnClickListener { updateSettings { copy(fontFamily = ReaderSettings.FONT_SERIF) } }
        binding.btnFontSans.setOnClickListener { updateSettings { copy(fontFamily = ReaderSettings.FONT_SANS) } }
        binding.btnFontMono.setOnClickListener { updateSettings { copy(fontFamily = ReaderSettings.FONT_MONO) } }
        binding.btnFontCustom.setOnClickListener { showCustomFontPickerDialog() }

        binding.btnFontMinus.setOnClickListener {
            updateSettings { copy(fontSizeSp = (fontSizeSp - 2).coerceAtLeast(14)) }
        }
        binding.btnFontPlus.setOnClickListener {
            updateSettings { copy(fontSizeSp = (fontSizeSp + 2).coerceAtMost(34)) }
        }
        binding.btnFontWeight.setOnClickListener {
            val next = when (settings.fontWeight) {
                400 -> 500
                500 -> 700
                else -> 400
            }
            updateSettings { copy(fontWeight = next) }
        }
        binding.btnOrientation.setOnClickListener {
            val next = when (settings.orientation) {
                ReaderSettings.ORIENT_AUTO -> ReaderSettings.ORIENT_PORTRAIT
                ReaderSettings.ORIENT_PORTRAIT -> ReaderSettings.ORIENT_LANDSCAPE
                else -> ReaderSettings.ORIENT_AUTO
            }
            updateSettings { copy(orientation = next) }
            applyOrientationSetting()
        }

        binding.btnLineSpacing.setOnClickListener {
            val next = when {
                settings.lineHeight < 1.4f -> 1.6f
                settings.lineHeight < 1.8f -> 1.9f
                else -> 1.3f
            }
            updateSettings { copy(lineHeight = next) }
        }

        binding.btnMargins.setOnClickListener {
            val next = when (settings.marginPx) {
                16 -> 28
                28 -> 44
                else -> 16
            }
            updateSettings { copy(marginPx = next) }
        }

        binding.btnAlign.setOnClickListener {
            val next = if (settings.textAlign == ReaderSettings.ALIGN_JUSTIFY) {
                ReaderSettings.ALIGN_LEFT
            } else {
                ReaderSettings.ALIGN_JUSTIFY
            }
            updateSettings { copy(textAlign = next) }
        }

        binding.btnThemeLight.setOnClickListener { updateSettings { copy(theme = ReaderSettings.THEME_LIGHT) } }
        binding.btnThemeWarm.setOnClickListener { updateSettings { copy(theme = ReaderSettings.THEME_WARM) } }
        binding.btnThemeDark.setOnClickListener { updateSettings { copy(theme = ReaderSettings.THEME_DARK) } }

        binding.btnPageRefreshMode.setOnClickListener {
            val next = when (settings.pageRefreshEvery) {
                0 -> 5
                5 -> 1
                else -> 0
            }
            updateSettings { copy(pageRefreshEvery = next) }
        }
    }

    private fun handleTap(x: Float, width: Int) {
        if (isSettingsVisible) {
            isSettingsVisible = false
            binding.displaySettingsPanel.visibility = View.GONE
            return
        }
        if (isHudVisible) {
            toggleHud(false)
            return
        }
        val ratio = x / width.toFloat().coerceAtLeast(1f)
        when {
            ratio < 0.28f -> prevPage()
            ratio > 0.72f -> nextPage()
            else -> toggleHud(true)
        }
    }

    private fun toggleHud(show: Boolean) {
        isHudVisible = show
        val vis = if (show) View.VISIBLE else View.GONE
        binding.topHud.visibility = vis
        binding.bottomHud.visibility = vis
        if (show) {
            updateHudInfo()
            updateBookmarkIcon()
        }
    }

    private fun triggerEinkPageRefreshIfNeeded() {
        pageTurnCounter++
        val every = settings.pageRefreshEvery
        if (every > 0 && pageTurnCounter % every == 0) {
            binding.einkRefreshFlashView.visibility = View.VISIBLE
            binding.einkRefreshFlashView.postDelayed({
                binding.einkRefreshFlashView.visibility = View.GONE
            }, 75)
        }
    }

    private fun loadTargetBook() {
        val bookId = intent.getLongExtra(EXTRA_BOOK_ID, -1L)
        lifecycleScope.launch {
            val loaded: Book? = withContext(Dispatchers.IO) {
                if (bookId > 0) {
                    db.getBookById(bookId)
                } else {
                    intent.data?.let { BookImporter.importFromUri(this@ReaderActivity, it, db) }
                }
            }
            if (loaded == null) {
                Toast.makeText(this@ReaderActivity, "Kitap açılamadı", Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            book = loaded
            binding.hudBookTitle.text = loaded.title
            currentChapterIndex = loaded.currentChapter
            currentPageIndex = loaded.currentPage

            when (loaded.format) {
                BookFormat.EPUB -> openEpub(loaded)
                BookFormat.PDF -> openPdf(loaded)
                BookFormat.TXT -> openTxt(loaded)
            }
        }
    }

    private fun openEpub(loaded: Book) {
        binding.btnDisplaySettings.text = "Aa"
        binding.readerWebView.visibility = View.VISIBLE
        binding.pdfPageImage.visibility = View.GONE
        binding.pdfTextOverlay.visibility = View.GONE
        binding.pdfInkOverlay.visibility = View.GONE
        binding.pdfScrollRecyclerView.visibility = View.GONE
        refreshStylusUi()

        lifecycleScope.launch {
            val file = File(loaded.filePath)
            if (!file.exists()) {
                Toast.makeText(this@ReaderActivity, "EPUB dosyası bulunamadı", Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            val cacheDir = File(filesDir, "epub_cache/${loaded.filePath.hashCode().toUInt()}")
            val ok = withContext(Dispatchers.IO) {
                val parsed = EpubParser.parseMetadata(file)
                chapters = parsed.chapters
                EpubParser.extractEpubToDir(file, cacheDir)
            }
            if (!ok || chapters.isEmpty()) {
                Toast.makeText(this@ReaderActivity, "EPUB içeriği okunamadı", Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            epubDir = cacheDir
            currentChapterIndex = currentChapterIndex.coerceIn(0, chapters.lastIndex)
            loadEpubChapter(currentChapterIndex)
        }
    }

    private fun loadEpubChapter(chapterIdx: Int) {
        val dir = epubDir ?: return
        val chapter = chapters.getOrNull(chapterIdx) ?: return
        currentChapterIndex = chapterIdx

        val chapterFile = File(dir, chapter.href)
        if (!chapterFile.exists()) {
            Toast.makeText(this, "Bölüm yüklenemedi", Toast.LENGTH_SHORT).show()
            return
        }

        val rawHtml = chapterFile.readText(Charsets.UTF_8)
        val injected = injectKindleStyleAndPagination(rawHtml)
        val baseUrl = "file://${chapterFile.parentFile?.absolutePath ?: dir.absolutePath}/"
        binding.readerWebView.loadDataWithBaseURL(baseUrl, injected, "text/html", "UTF-8", null)
        updateHudInfo()
        updateBookmarkIcon()
    }

    private fun openTxt(loaded: Book) {
        binding.btnDisplaySettings.text = "Aa"
        binding.readerWebView.visibility = View.VISIBLE
        binding.pdfPageImage.visibility = View.GONE
        binding.pdfTextOverlay.visibility = View.GONE
        binding.pdfInkOverlay.visibility = View.GONE
        binding.pdfScrollRecyclerView.visibility = View.GONE
        refreshStylusUi()
        chapters = listOf(EpubChapter(0, loaded.title, ""))

        lifecycleScope.launch {
            val file = File(loaded.filePath)
            if (!file.exists()) {
                finish()
                return@launch
            }
            val html = withContext(Dispatchers.IO) {
                val text = file.readText(Charsets.UTF_8)
                val escaped = text
                    .replace("&", "&amp;")
                    .replace("<", "&lt;")
                    .replace(">", "&gt;")
                val paragraphs = escaped.split(Regex("\\r?\\n\\s*\\r?\\n"))
                    .joinToString("\n") { "<p>${it.replace("\n", "<br/>")}</p>" }
                "<!DOCTYPE html><html><head><meta charset='utf-8'/></head><body>$paragraphs</body></html>"
            }
            txtHtmlCache = html
            val styled = injectKindleStyleAndPagination(html)
            binding.readerWebView.loadDataWithBaseURL(null, styled, "text/html", "UTF-8", null)
        }
    }

    private fun openPdf(loaded: Book) {
        binding.readerWebView.visibility = View.GONE

        val file = File(loaded.filePath)
        if (!file.exists()) {
            Toast.makeText(this, "PDF dosyası bulunamadı", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        try {
            pdfPfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            pdfRenderer = PdfRenderer(pdfPfd!!)
            pdfPageCount = pdfRenderer!!.pageCount
            if (pdfPageCount <= 0) {
                Toast.makeText(this, "Boş PDF", Toast.LENGTH_SHORT).show()
                finish()
                return
            }
            currentPageIndex = loaded.currentPage.coerceIn(0, pdfPageCount - 1)
            pdfScrollAdapter = PdfScrollAdapter(loaded)
            binding.pdfScrollRecyclerView.adapter = pdfScrollAdapter
            applyPdfDisplayMode()
            refreshStylusUi()

            // Load PDFBox text layer asynchronously so long-press word highlighting is ready
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    PdfTextExtractor.ensureInitialized(this@ReaderActivity)
                    val loadedDoc = PDDocument.load(file)
                    synchronized(pdfDocLock) {
                        pdfDocument = loadedDoc
                    }
                    val initialWords = getOrExtractPdfWordsSync(currentPageIndex)
                    withContext(Dispatchers.Main) {
                        if (isPdfScrollMode) {
                            pdfScrollAdapter?.notifyDataSetChanged()
                        } else {
                            binding.pdfTextOverlay.setPageData(
                                initialWords,
                                db.getHighlightsForPage(loaded.id, currentPageIndex)
                            )
                        }
                    }
                } catch (_: Exception) {
                }
            }
        } catch (e: Exception) {
            Toast.makeText(this, "PDF açılamadı: ${e.message}", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun getOrExtractPdfWordsSync(pageIdx: Int): List<PdfWordBox> {
        pdfWordCache.get(pageIdx)?.let { return it }
        val doc = synchronized(pdfDocLock) { pdfDocument } ?: return emptyList()
        val extracted = try {
            synchronized(pdfDocLock) {
                PdfTextExtractor.extractPageWords(doc, pageIdx)
            }
        } catch (_: Exception) {
            emptyList()
        }
        if (extracted.isNotEmpty()) {
            pdfWordCache.put(pageIdx, extracted)
        }
        return extracted
    }

    private fun applyPdfDisplayMode() {
        binding.btnDisplaySettings.text = if (isPdfScrollMode) tr("Sayfa", "Page") else tr("Kaydır", "Scroll")
        if (isPdfScrollMode) {
            binding.pdfPageImage.visibility = View.GONE
            binding.pdfTextOverlay.visibility = View.GONE
            binding.pdfInkOverlay.visibility = View.GONE
            binding.pdfScrollRecyclerView.visibility = View.VISIBLE
            binding.pdfScrollRecyclerView.post {
                goToPdfPage(currentPageIndex)
            }
        } else {
            binding.pdfScrollRecyclerView.visibility = View.GONE
            binding.pdfPageImage.visibility = View.VISIBLE
            binding.pdfTextOverlay.visibility = View.VISIBLE
            binding.pdfInkOverlay.visibility = View.VISIBLE
            binding.pdfPageImage.post {
                renderPdfPage(currentPageIndex)
            }
        }
    }

    private fun goToPdfPage(pageIdx: Int) {
        if (pdfPageCount <= 0) return
        clearAnySelection()
        val targetIdx = pageIdx.coerceIn(0, pdfPageCount - 1)
        currentPageIndex = targetIdx
        if (isPdfScrollMode) {
            (binding.pdfScrollRecyclerView.layoutManager as? LinearLayoutManager)
                ?.scrollToPositionWithOffset(targetIdx, 0)
            updateHudInfo()
            updateBookmarkIcon()
            saveCurrentProgress()
        } else {
            renderPdfPage(targetIdx)
        }
    }

    private fun renderPdfPage(pageIdx: Int) {
        val renderer = pdfRenderer ?: return
        val currentBook = book ?: return
        val targetIdx = pageIdx.coerceIn(0, pdfPageCount - 1)
        currentPageIndex = targetIdx

        renderer.openPage(targetIdx).use { page ->
            val viewW = binding.pdfPageImage.width.coerceAtLeast(1080)
            val aspect = page.width.toFloat() / page.height.toFloat().coerceAtLeast(1f)
            val ratio = page.height.toFloat() / page.width.toFloat()
            val targetW = viewW.coerceAtMost(1800)
            val targetH = (targetW * ratio).toInt().coerceAtLeast(1)

            val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            Canvas(bmp).drawColor(Color.WHITE)
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

            currentPdfBitmap?.recycle()
            currentPdfBitmap = bmp
            binding.pdfPageImage.setImageBitmap(bmp)

            binding.pdfTextOverlay.pageAspectRatio = aspect
            binding.pdfInkOverlay.pageAspectRatio = aspect
        }

        binding.pdfInkOverlay.stylusModeEnabled = isStylusModeActive
        binding.pdfInkOverlay.activeTool = activeInkTool
        binding.pdfInkOverlay.bindPageStrokes(
            currentBook.id,
            targetIdx,
            db.getPdfStrokes(currentBook.id, targetIdx)
        )

        val pageHighlights = db.getHighlightsForPage(currentBook.id, targetIdx)
        val cachedWords = pdfWordCache.get(targetIdx)
        if (cachedWords != null) {
            binding.pdfTextOverlay.setPageData(cachedWords, pageHighlights)
        } else {
            binding.pdfTextOverlay.setPageData(emptyList(), pageHighlights)
            lifecycleScope.launch(Dispatchers.IO) {
                val words = getOrExtractPdfWordsSync(targetIdx)
                withContext(Dispatchers.Main) {
                    if (currentPageIndex == targetIdx && !isPdfScrollMode) {
                        binding.pdfTextOverlay.setPageData(
                            words,
                            db.getHighlightsForPage(currentBook.id, targetIdx)
                        )
                    }
                }
            }
        }

        updateHudInfo()
        updateBookmarkIcon()
        saveCurrentProgress()
    }

    private fun refreshPdfPageHighlights(pageIdx: Int) {
        val currentBook = book ?: return
        if (currentBook.format != BookFormat.PDF) return
        if (isPdfScrollMode) {
            pdfScrollAdapter?.notifyItemChanged(pageIdx)
        } else if (pageIdx == currentPageIndex) {
            val words = pdfWordCache.get(pageIdx).orEmpty()
            binding.pdfTextOverlay.setPageData(words, db.getHighlightsForPage(currentBook.id, pageIdx))
        }
    }

    private fun closePdf() {
        pdfBitmapCache.evictAll()
        pdfWordCache.evictAll()
        currentPdfBitmap?.recycle()
        currentPdfBitmap = null
        try {
            pdfRenderer?.close()
            pdfPfd?.close()
        } catch (_: Exception) {
        }
        try {
            synchronized(pdfDocLock) {
                pdfDocument?.close()
                pdfDocument = null
            }
        } catch (_: Exception) {
        }
    }

    private fun nextPage() {
        triggerEinkPageRefreshIfNeeded()
        if (book?.format == BookFormat.PDF) {
            if (currentPageIndex < pdfPageCount - 1) {
                goToPdfPage(currentPageIndex + 1)
            } else {
                Toast.makeText(this, "Kitabın sonu", Toast.LENGTH_SHORT).show()
            }
            return
        }

        if (currentPageIndex < currentChapterPageCount - 1) {
            currentPageIndex++
            jumpToWebViewPage(currentPageIndex)
        } else if (currentChapterIndex < chapters.lastIndex) {
            currentPageIndex = 0
            pendingGoToLastPage = false
            loadEpubChapter(currentChapterIndex + 1)
        } else {
            Toast.makeText(this, "Kitabın sonu", Toast.LENGTH_SHORT).show()
        }
    }

    private fun prevPage() {
        triggerEinkPageRefreshIfNeeded()
        if (book?.format == BookFormat.PDF) {
            if (currentPageIndex > 0) {
                goToPdfPage(currentPageIndex - 1)
            }
            return
        }

        if (currentPageIndex > 0) {
            currentPageIndex--
            jumpToWebViewPage(currentPageIndex)
        } else if (currentChapterIndex > 0) {
            pendingGoToLastPage = true
            loadEpubChapter(currentChapterIndex - 1)
        }
    }

    private fun jumpToWebViewPage(page: Int) {
        binding.readerWebView.evaluateJavascript("window.__prGoToPage($page)", null)
        updateHudInfo()
        updateBookmarkIcon()
        saveCurrentProgress()
    }

    private fun updateHudInfo() {
        val currentBook = book ?: return
        binding.footerClockText.visibility = if (settings.showClock && footerMode != 3) View.VISIBLE else View.GONE
        binding.footerClockText.text = clockFormat.format(Date())

        if (currentBook.format == BookFormat.PDF) {
            val total = pdfPageCount.coerceAtLeast(1)
            val pct = (((currentPageIndex + 1).toFloat() / total) * 100f).toInt().coerceIn(0, 100)
            val pctStr = if (LocaleHelper.isEnglish(this)) "$pct%" else "%$pct"
            val pageStr = tr("Sayfa ${currentPageIndex + 1} / $total", "Page ${currentPageIndex + 1} / $total")
            binding.hudChapterTitle.text = currentBook.title
            binding.hudPageInfo.text = pageStr
            binding.hudPercentInfo.text = pctStr
            binding.footerLeftText.text = if (footerMode == 3) "" else pageStr
            binding.footerRightText.text = if (footerMode == 3) "" else pctStr
            binding.pageSeekBar.max = (total - 1).coerceAtLeast(0)
            binding.pageSeekBar.progress = currentPageIndex
        } else {
            val chapterTitle = chapters.getOrNull(currentChapterIndex)?.title ?: currentBook.title
            val totalChap = chapters.size.coerceAtLeast(1)
            val chapFraction = (currentPageIndex + 1).toFloat() / currentChapterPageCount.coerceAtLeast(1)
            val overallPct = (((currentChapterIndex + chapFraction) / totalChap) * 100f)
                .toInt().coerceIn(0, 100)
            val pctStr = if (LocaleHelper.isEnglish(this)) "$overallPct%" else "%$overallPct"

            binding.hudChapterTitle.text = chapterTitle
            binding.hudPageInfo.text = tr(
                "Bölüm ${currentChapterIndex + 1}/$totalChap · Sayfa ${currentPageIndex + 1}/$currentChapterPageCount",
                "Ch ${currentChapterIndex + 1}/$totalChap · Page ${currentPageIndex + 1}/$currentChapterPageCount"
            )
            binding.hudPercentInfo.text = pctStr
            binding.pageSeekBar.max = (currentChapterPageCount - 1).coerceAtLeast(0)
            binding.pageSeekBar.progress = currentPageIndex

            val remainingPagesInChap = (currentChapterPageCount - currentPageIndex - 1).coerceAtLeast(0)
            val minsPerPage = ((chapterWordCount.toFloat() / currentChapterPageCount.coerceAtLeast(1)) / 210f)
                .coerceAtLeast(0.4f)
            val chapMinsLeft = (remainingPagesInChap * minsPerPage).roundToInt().coerceAtLeast(1)
            val remainingChaps = (totalChap - currentChapterIndex - 1).coerceAtLeast(0)
            val bookMinsLeft = (chapMinsLeft + remainingChaps * (chapterWordCount.coerceAtLeast(400) / 210f)).roundToInt()

            binding.footerLeftText.text = when (footerMode) {
                1 -> tr("Bölümde kalan: ~$chapMinsLeft dk", "Left in chapter: ~$chapMinsLeft min")
                2 -> tr("Kitapta kalan: ~$bookMinsLeft dk", "Left in book: ~$bookMinsLeft min")
                3 -> ""
                else -> "$chapterTitle · ${currentPageIndex + 1}/$currentChapterPageCount"
            }
            binding.footerRightText.text = if (footerMode == 3) "" else pctStr
        }
    }

    private fun saveCurrentProgress() {
        val currentBook = book ?: return
        val progress: Float
        val total: Int
        if (currentBook.format == BookFormat.PDF) {
            total = pdfPageCount.coerceAtLeast(1)
            progress = ((currentPageIndex + 1).toFloat() / total) * 100f
        } else {
            total = currentChapterPageCount
            val totalChap = chapters.size.coerceAtLeast(1)
            val chapFraction = (currentPageIndex + 1).toFloat() / currentChapterPageCount.coerceAtLeast(1)
            progress = ((currentChapterIndex + chapFraction) / totalChap) * 100f
        }
        db.updateReadingProgress(currentBook.id, currentChapterIndex, currentPageIndex, total, progress)
    }

    // --- Highlights, Notes, Dictionary, X-Ray, Quote Share (Unified EPUB + TXT + PDF) ---

    private fun currentOrLastSelection(): String =
        selectedText.trim().ifEmpty { lastNonEmptySelectedText.trim() }

    private fun saveSelectionAsHighlight(
        style: String,
        note: String,
        explicitQuote: String = currentOrLastSelection()
    ) {
        val currentBook = book ?: return
        val text = explicitQuote.trim()
        if (text.isEmpty()) return

        if (currentBook.format == BookFormat.PDF) {
            val targetPage = selectedPdfPageIndex
            val rects = selectedPdfLineRects.ifEmpty { lastValidPdfLineRects }
            val hl = Highlight(
                bookId = currentBook.id,
                chapterIndex = 0,
                pageIndex = targetPage,
                chapterTitle = "Sayfa ${targetPage + 1}",
                selectedText = text,
                note = note.trim(),
                style = style,
                rectsJson = Highlight.encodeRectsJson(rects)
            )
            db.addHighlight(hl)
            clearAnySelection()
            refreshPdfPageHighlights(targetPage)
        } else {
            val chapTitle = chapters.getOrNull(currentChapterIndex)?.title ?: currentBook.title
            val hl = Highlight(
                bookId = currentBook.id,
                chapterIndex = currentChapterIndex,
                pageIndex = currentPageIndex,
                chapterTitle = chapTitle,
                selectedText = text,
                note = note.trim(),
                style = style
            )
            db.addHighlight(hl)
            clearAnySelection()
            applyChapterHighlightsToWebView()
        }

        Toast.makeText(
            this,
            when {
                note.isNotBlank() -> "Notla kaydedildi"
                style == Highlight.STYLE_UNDERLINE -> "Altı çizildi"
                else -> "Vurgulandı"
            },
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showAddNoteDialog(quote: String) {
        val cleanQuote = quote.trim()
        if (cleanQuote.isEmpty()) return
        val savedRectsSnapshot = selectedPdfLineRects.ifEmpty { lastValidPdfLineRects }
        val savedPdfPageSnapshot = selectedPdfPageIndex

        val input = EditText(this).apply {
            hint = "Bu alıntıyla ilgili notunuz…"
            minLines = 3
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("Not Ekle")
            .setMessage("\"${cleanQuote.take(140)}${if (cleanQuote.length > 140) "…" else ""}\"")
            .setView(input)
            .setPositiveButton("Kaydet") { _, _ ->
                if (book?.format == BookFormat.PDF) {
                    selectedPdfPageIndex = savedPdfPageSnapshot
                    lastValidPdfLineRects = savedRectsSnapshot
                }
                saveSelectionAsHighlight(Highlight.STYLE_SHADE, input.text.toString(), cleanQuote)
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun showDictionaryAndTranslationCard(rawText: String) {
        val query = rawText.trim()
        if (query.isEmpty()) return
        val currentBook = book
        Toast.makeText(this, "Sözlük ve çeviri aranıyor…", Toast.LENGTH_SHORT).show()

        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                DictionaryClient.lookupWordOrPhrase(query)
            }
            val msg = buildString {
                if (res.translation.isNotBlank()) {
                    append("Çeviri:\n").append(res.translation).append("\n\n")
                }
                if (res.definition.isNotBlank()) {
                    append(res.definition)
                }
                if (isEmpty()) {
                    append("Çevrimiçi sözlük/çeviri yanıtı alınamadı (internet bağlantınızı kontrol edin).")
                }
            }
            AlertDialog.Builder(this@ReaderActivity)
                .setTitle("Sözlük & Çeviri: \"${query.take(36)}\"")
                .setMessage(msg)
                .setPositiveButton("+ Kavramlara Ekle") { _, _ ->
                    db.addVocabulary(
                        VocabularyEntry(
                            word = query.take(60),
                            definition = res.definition,
                            translation = res.translation,
                            bookTitle = currentBook?.title.orEmpty(),
                            contextSentence = query
                        )
                    )
                    clearAnySelection()
                    Toast.makeText(this@ReaderActivity, "Kavramlara eklendi", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Kapat") { _, _ -> clearAnySelection() }
                .show()
        }
    }

    private fun performXrayLookup(rawTerm: String) {
        val term = rawTerm.trim()
        val currentBook = book ?: return
        if (term.length < 2) return
        clearAnySelection()

        lifecycleScope.launch {
            val report = withContext(Dispatchers.IO) {
                val results = mutableListOf<Pair<Int, String>>()
                var totalCount = 0
                val lowerT = term.lowercase()

                when (currentBook.format) {
                    BookFormat.PDF -> {
                        val doc = synchronized(pdfDocLock) { pdfDocument }
                            ?: return@withContext 0 to emptyList<Pair<Int, String>>()
                        for (p in 0 until pdfPageCount) {
                            val plain = synchronized(pdfDocLock) {
                                PdfTextExtractor.extractPagePlainText(doc, p)
                            }.replace(Regex("\\s+"), " ")
                            val lowerPlain = plain.lowercase()
                            var pageHits = 0
                            var firstSnippet = ""
                            var idx = lowerPlain.indexOf(lowerT)
                            while (idx >= 0) {
                                pageHits++
                                totalCount++
                                if (firstSnippet.isEmpty()) {
                                    val s = (idx - 25).coerceAtLeast(0)
                                    val e = (idx + term.length + 40).coerceAtMost(plain.length)
                                    firstSnippet = plain.substring(s, e).trim()
                                }
                                idx = lowerPlain.indexOf(lowerT, idx + term.length)
                            }
                            if (pageHits > 0) {
                                results.add(p to "Sayfa ${p + 1} ($pageHits kez): …$firstSnippet…")
                            }
                        }
                    }
                    BookFormat.TXT -> {
                        val plain = (txtHtmlCache ?: "").replace(Regex("<[^>]+>"), " ")
                        var idx = plain.lowercase().indexOf(lowerT)
                        while (idx >= 0) {
                            totalCount++
                            if (results.size < 25) {
                                val s = (idx - 30).coerceAtLeast(0)
                                val e = (idx + term.length + 45).coerceAtMost(plain.length)
                                results.add(0 to "…${plain.substring(s, e).trim()}…")
                            }
                            idx = plain.lowercase().indexOf(lowerT, idx + term.length)
                        }
                    }
                    BookFormat.EPUB -> {
                        val dir = epubDir ?: return@withContext 0 to emptyList<Pair<Int, String>>()
                        for (chap in chapters) {
                            val f = File(dir, chap.href)
                            if (!f.exists()) continue
                            val plain = f.readText(Charsets.UTF_8)
                                .replace(Regex("<[^>]+>"), " ")
                                .replace(Regex("\\s+"), " ")
                            val lowerPlain = plain.lowercase()
                            var chapHits = 0
                            var firstSnippet = ""
                            var idx = lowerPlain.indexOf(lowerT)
                            while (idx >= 0) {
                                chapHits++
                                totalCount++
                                if (firstSnippet.isEmpty()) {
                                    val s = (idx - 25).coerceAtLeast(0)
                                    val e = (idx + term.length + 40).coerceAtMost(plain.length)
                                    firstSnippet = plain.substring(s, e).trim()
                                }
                                idx = lowerPlain.indexOf(lowerT, idx + term.length)
                            }
                            if (chapHits > 0) {
                                results.add(chap.index to "${chap.title} ($chapHits kez): …$firstSnippet…")
                            }
                        }
                    }
                }
                totalCount to results
            }

            val total = report.first
            val items = report.second
            if (items.isEmpty()) {
                Toast.makeText(this@ReaderActivity, "X-Ray: \"$term\" bulunamadı", Toast.LENGTH_SHORT).show()
            } else {
                AlertDialog.Builder(this@ReaderActivity)
                    .setTitle("X-Ray: \"$term\" ($total geçiş)")
                    .setItems(items.map { it.second }.toTypedArray()) { _, which ->
                        if (currentBook.format == BookFormat.PDF) {
                            goToPdfPage(items[which].first)
                        } else {
                            currentPageIndex = 0
                            pendingGoToLastPage = false
                            loadEpubChapter(items[which].first)
                        }
                    }
                    .setNegativeButton("Kapat", null)
                    .show()
            }
        }
    }

    private fun shareSelectedQuote(quote: String) {
        val currentBook = book ?: return
        val clean = quote.trim()
        if (clean.isEmpty()) return
        clearAnySelection()
        val shareText = "\"$clean\"\n— ${currentBook.title} (${currentBook.author})"
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, shareText)
        }
        startActivity(Intent.createChooser(intent, "Alıntıyı Paylaş"))
    }

    private fun showOverflowMenu() {
        val options = arrayOf(
            "Bu Kitap Hakkında",
            "Sayfa Ekran Görüntüsü Kaydet",
            "Kavramlar",
            if (settings.showClock) "Alt Bilgi Saatini Gizle" else "Alt Bilgi Saatini Göster"
        )

        AlertDialog.Builder(this)
            .setTitle("Seçenekler")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showAboutBookDialog()
                    1 -> savePageScreenshot()
                    2 -> startActivity(Intent(this, VocabularyActivity::class.java))
                    3 -> {
                        updateSettings { copy(showClock = !showClock) }
                        updateHudInfo()
                    }
                }
            }
            .show()
    }

    private fun showAboutBookDialog() {
        val currentBook = book ?: return
        val file = File(currentBook.filePath)
        val sizeMb = if (file.exists()) String.format("%.2f MB", file.length() / (1024.0 * 1024.0)) else "-"
        val hlCount = db.getHighlights(currentBook.id).size
        val bmCount = db.getBookmarks(currentBook.id).size

        val info = buildString {
            append("Başlık: ").append(currentBook.title).append("\n")
            append("Yazar: ").append(currentBook.author).append("\n")
            append("Format: ").append(currentBook.format.label).append(" ($sizeMb)\n")
            append("İlerleme: %").append(currentBook.progress.toInt()).append("\n")
            if (currentBook.format == BookFormat.PDF) {
                append("Toplam Sayfa: ").append(pdfPageCount).append("\n")
            } else {
                append("Toplam Bölüm: ").append(chapters.size).append("\n")
            }
            append("Vurgu ve Notlar: ").append(hlCount).append("\n")
            append("Yer İmleri: ").append(bmCount)
        }
        AlertDialog.Builder(this)
            .setTitle("Bu Kitap Hakkında")
            .setMessage(info)
            .setPositiveButton("Tamam", null)
            .show()
    }

    private fun savePageScreenshot() {
        toggleHud(false)
        binding.readerRoot.postDelayed({
            try {
                val root = binding.readerRoot
                val bmp = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                root.draw(canvas)

                val savedPath = PublicStorageWriter.savePngToPictures(
                    this,
                    bmp,
                    "sayfa_${System.currentTimeMillis()}.png"
                )
                bmp.recycle()
                Toast.makeText(this, "Ekran görüntüsü kaydedildi: $savedPath", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Görüntü kaydedilemedi: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }, 100)
    }

    private fun showHighlightDetailsDialog(highlightId: Long) {
        val currentBook = book ?: return
        val hl = db.getHighlights(currentBook.id).firstOrNull { it.id == highlightId } ?: return
        val msg = buildString {
            append("\"").append(hl.selectedText).append("\"")
            if (hl.note.isNotBlank()) {
                append("\n\nNot: ").append(hl.note)
            }
        }
        AlertDialog.Builder(this)
            .setTitle(hl.chapterTitle.ifBlank { "İşaret" })
            .setMessage(msg)
            .setPositiveButton("Notu Düzenle") { _, _ ->
                val input = EditText(this).apply {
                    setText(hl.note)
                    hint = "Notunuz…"
                    setPadding(36, 24, 36, 24)
                }
                AlertDialog.Builder(this)
                    .setTitle("Notu Düzenle")
                    .setView(input)
                    .setPositiveButton("Kaydet") { _, _ ->
                        db.updateHighlight(hl.id, input.text.toString().trim(), hl.style)
                        if (currentBook.format == BookFormat.PDF) {
                            refreshPdfPageHighlights(hl.pageIndex)
                        } else {
                            applyChapterHighlightsToWebView()
                        }
                        Toast.makeText(this, "Not güncellendi", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("İptal", null)
                    .show()
            }
            .setNeutralButton("Sil") { _, _ ->
                db.deleteHighlight(hl.id)
                if (currentBook.format == BookFormat.PDF) {
                    refreshPdfPageHighlights(hl.pageIndex)
                } else {
                    applyChapterHighlightsToWebView()
                }
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun applyChapterHighlightsToWebView() {
        val currentBook = book ?: return
        if (currentBook.format == BookFormat.PDF) return
        val list = db.getHighlightsForChapter(currentBook.id, currentChapterIndex)
        val arr = JSONArray()
        for (hl in list) {
            arr.put(
                JSONObject().apply {
                    put("id", hl.id)
                    put("text", hl.selectedText)
                    put("style", hl.style)
                    put("hasNote", hl.note.isNotBlank())
                }
            )
        }
        val jsonLiteral = JSONObject.quote(arr.toString())
        binding.readerWebView.evaluateJavascript("window.__prApplyHighlights($jsonLiteral)") {
            binding.readerWebView.postInvalidate()
        }
    }

    private fun clearAnySelection() {
        selectedText = ""
        lastNonEmptySelectedText = ""
        selectedPdfLineRects = emptyList()
        lastValidPdfLineRects = emptyList()
        activePdfOverlay?.clearSelection(notify = false)
        activePdfOverlay = null
        binding.pdfTextOverlay.clearSelection(notify = false)
        binding.selectionBar.visibility = View.GONE
        if (book?.format != BookFormat.PDF) {
            binding.readerWebView.evaluateJavascript("window.getSelection().removeAllRanges()", null)
        }
    }

    private fun openNotebook() {
        val currentBook = book ?: return
        toggleHud(false)
        val intent = Intent(this, NotebookActivity::class.java).apply {
            putExtra(NotebookActivity.EXTRA_BOOK_ID, currentBook.id)
        }
        notebookLauncher.launch(intent)
    }

    private fun showSearchInBookDialog() {
        val input = EditText(this).apply {
            hint = "Kitapta aranacak kelime…"
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("Kitap İçi Arama")
            .setView(input)
            .setPositiveButton("Ara") { _, _ ->
                val q = input.text.toString().trim()
                if (q.length >= 2) performInBookSearch(q)
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun performInBookSearch(query: String) {
        val currentBook = book ?: return
        Toast.makeText(this, "Aranıyor…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val matches = withContext(Dispatchers.IO) {
                val results = mutableListOf<Pair<Int, String>>()
                val lowerQ = query.lowercase()
                when (currentBook.format) {
                    BookFormat.PDF -> {
                        val doc = synchronized(pdfDocLock) { pdfDocument } ?: return@withContext emptyList()
                        for (p in 0 until pdfPageCount) {
                            val plain = synchronized(pdfDocLock) {
                                PdfTextExtractor.extractPagePlainText(doc, p)
                            }.replace(Regex("\\s+"), " ")
                            val idx = plain.lowercase().indexOf(lowerQ)
                            if (idx >= 0) {
                                val start = (idx - 25).coerceAtLeast(0)
                                val end = (idx + query.length + 45).coerceAtMost(plain.length)
                                results.add(p to "Sayfa ${p + 1}: …${plain.substring(start, end).trim()}…")
                            }
                            if (results.size >= 30) break
                        }
                    }
                    BookFormat.TXT -> {
                        val plain = (txtHtmlCache ?: "").replace(Regex("<[^>]+>"), " ")
                        val idx = plain.lowercase().indexOf(lowerQ)
                        if (idx >= 0) {
                            val start = (idx - 30).coerceAtLeast(0)
                            val end = (idx + query.length + 50).coerceAtMost(plain.length)
                            results.add(0 to "…${plain.substring(start, end).trim()}…")
                        }
                    }
                    BookFormat.EPUB -> {
                        val dir = epubDir ?: return@withContext emptyList()
                        for (chap in chapters) {
                            val f = File(dir, chap.href)
                            if (!f.exists()) continue
                            val plain = f.readText(Charsets.UTF_8)
                                .replace(Regex("<[^>]+>"), " ")
                                .replace(Regex("\\s+"), " ")
                            val idx = plain.lowercase().indexOf(lowerQ)
                            if (idx >= 0) {
                                val start = (idx - 25).coerceAtLeast(0)
                                val end = (idx + query.length + 45).coerceAtMost(plain.length)
                                results.add(chap.index to "${chap.title}: …${plain.substring(start, end).trim()}…")
                            }
                            if (results.size >= 25) break
                        }
                    }
                }
                results
            }
            if (matches.isEmpty()) {
                Toast.makeText(this@ReaderActivity, "\"$query\" bulunamadı", Toast.LENGTH_SHORT).show()
            } else {
                val labels = matches.map { it.second }.toTypedArray()
                AlertDialog.Builder(this@ReaderActivity)
                    .setTitle("${matches.size} sonuç bulundu")
                    .setItems(labels) { _, which ->
                        if (currentBook.format == BookFormat.PDF) {
                            goToPdfPage(matches[which].first)
                        } else {
                            currentPageIndex = 0
                            pendingGoToLastPage = false
                            loadEpubChapter(matches[which].first)
                        }
                        toggleHud(false)
                    }
                    .show()
            }
        }
    }

    private fun toggleBookmark() {
        val currentBook = book ?: return
        val existing = db.findBookmark(currentBook.id, currentChapterIndex, currentPageIndex)
        if (existing != null) {
            db.deleteBookmark(existing.id)
            Toast.makeText(this, "Yer imi kaldırıldı", Toast.LENGTH_SHORT).show()
        } else {
            val label = if (currentBook.format == BookFormat.PDF) {
                "Sayfa ${currentPageIndex + 1}"
            } else {
                val chap = chapters.getOrNull(currentChapterIndex)?.title ?: "Bölüm ${currentChapterIndex + 1}"
                "$chap · Sayfa ${currentPageIndex + 1}"
            }
            db.addBookmark(
                Bookmark(
                    bookId = currentBook.id,
                    chapterIndex = currentChapterIndex,
                    pageIndex = currentPageIndex,
                    label = label
                )
            )
            Toast.makeText(this, "Yer imi eklendi", Toast.LENGTH_SHORT).show()
        }
        updateBookmarkIcon()
    }

    private fun updateBookmarkIcon() {
        val currentBook = book ?: return
        val bookmarked = db.findBookmark(currentBook.id, currentChapterIndex, currentPageIndex) != null
        binding.btnBookmark.setImageResource(
            if (bookmarked) R.drawable.ic_bookmark_filled else R.drawable.ic_bookmark_outline
        )
    }

    private fun showTocAndBookmarksDialog() {
        val currentBook = book ?: return
        val choices = arrayOf("İçindekiler", "Yer İmleri", "Notlar ve Vurgular")
        AlertDialog.Builder(this)
            .setTitle(currentBook.title)
            .setItems(choices) { _, which ->
                when (which) {
                    0 -> showTocDialog()
                    1 -> showBookmarksDialog()
                    2 -> openNotebook()
                }
            }
            .show()
    }

    private fun showTocDialog() {
        val currentBook = book ?: return
        if (currentBook.format == BookFormat.PDF) {
            val highlightedPages = db.getHighlights(currentBook.id).map { it.pageIndex }.toSet()
            val inkPages = db.getAnnotatedPdfPages(currentBook.id).toSet()
            val items = (1..pdfPageCount).map { p ->
                val hasHl = (p - 1) in highlightedPages
                val hasInk = (p - 1) in inkPages
                when {
                    hasHl && hasInk -> "Sayfa $p (Vurgulu + Kalem)"
                    hasInk -> "Sayfa $p (✎ Kalem Notlu)"
                    hasHl -> "Sayfa $p (Vurgulu)"
                    else -> "Sayfa $p"
                }
            }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Sayfaya Git")
                .setItems(items) { _, which ->
                    goToPdfPage(which)
                    toggleHud(false)
                }
                .show()
        } else {
            if (chapters.isEmpty()) return
            val items = chapters.map { it.title }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.toc_title))
                .setItems(items) { _, which ->
                    currentPageIndex = 0
                    pendingGoToLastPage = false
                    loadEpubChapter(which)
                    toggleHud(false)
                }
                .show()
        }
    }

    private fun showBookmarksDialog() {
        val currentBook = book ?: return
        val bookmarks = db.getBookmarks(currentBook.id)
        if (bookmarks.isEmpty()) {
            Toast.makeText(this, "Henüz yer imi yok", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = bookmarks.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.bookmarks_title))
            .setItems(labels) { _, which ->
                val bm = bookmarks[which]
                if (currentBook.format == BookFormat.PDF) {
                    goToPdfPage(bm.pageIndex)
                } else {
                    currentPageIndex = bm.pageIndex
                    pendingGoToLastPage = false
                    if (bm.chapterIndex == currentChapterIndex) {
                        jumpToWebViewPage(bm.pageIndex)
                    } else {
                        loadEpubChapter(bm.chapterIndex)
                    }
                }
                toggleHud(false)
            }
            .show()
    }

    // --- Aa Themes, Custom Fonts & Display Settings ---

    private fun showLoadPresetDialog() {
        val presets = ReaderSettings.loadPresets(this)
        val labels = presets.map { "${it.name} (${it.fontSizeSp}px)" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Kayıtlı Görünüm Temaları")
            .setItems(labels) { _, which ->
                val p = presets[which]
                updateSettings {
                    copy(
                        fontFamily = p.fontFamily,
                        customFontPath = p.customFontPath,
                        fontSizeSp = p.fontSizeSp,
                        fontWeight = p.fontWeight,
                        lineHeight = p.lineHeight,
                        marginPx = p.marginPx,
                        textAlign = p.textAlign,
                        theme = p.theme
                    )
                }
            }
            .show()
    }

    private fun showSavePresetDialog() {
        val input = EditText(this).apply {
            hint = "Tema adı (ör. Akşam Okuması)"
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("Görünüm Temasını Kaydet")
            .setView(input)
            .setPositiveButton("Kaydet") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    ReaderSettings.savePreset(this, name, settings)
                    Toast.makeText(this, "\"$name\" teması kaydedildi", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun showCustomFontPickerDialog() {
        val fonts = CustomFontManager.listAvailableFonts(this)
        val items = mutableListOf("+ Cihazdan Font Dosyası Seç (.ttf / .otf)")
        fonts.forEach { items.add(it.name) }

        AlertDialog.Builder(this)
            .setTitle("Özel Yazı Tipi (TTF / OTF)")
            .setItems(items.toTypedArray()) { _, which ->
                if (which == 0) {
                    importFontLauncher.launch(arrayOf("*/*"))
                } else {
                    val chosen = fonts[which - 1]
                    updateSettings {
                        copy(
                            fontFamily = ReaderSettings.FONT_CUSTOM,
                            customFontPath = chosen.file.absolutePath
                        )
                    }
                }
            }
            .show()
    }

    private fun updateSettings(transform: ReaderSettings.() -> ReaderSettings) {
        settings = settings.transform()
        ReaderSettings.save(this, settings)
        refreshSettingsUi()
        applyThemeToChrome()
        if (book?.format == BookFormat.EPUB) {
            loadEpubChapter(currentChapterIndex)
        } else if (book?.format == BookFormat.TXT) {
            book?.let { openTxt(it) }
        }
    }

    private fun refreshSettingsUi() {
        binding.txtFontSizeValue.text = "${settings.fontSizeSp}"
        binding.btnFontWeight.text = when (settings.fontWeight) {
            500 -> tr("Kalınlık: Orta", "Weight: Medium")
            700 -> tr("Kalınlık: Kalın", "Weight: Bold")
            else -> tr("Kalınlık: Normal", "Weight: Regular")
        }
        binding.btnOrientation.text = when (settings.orientation) {
            ReaderSettings.ORIENT_PORTRAIT -> tr("Yön: Dikey", "Orient: Portrait")
            ReaderSettings.ORIENT_LANDSCAPE -> tr("Yön: Yatay", "Orient: Landscape")
            else -> tr("Yön: Otomatik", "Orient: Auto")
        }
        binding.btnLineSpacing.text = when {
            settings.lineHeight < 1.4f -> tr("Satır: Dar", "Spacing: Tight")
            settings.lineHeight < 1.8f -> tr("Satır: Normal", "Spacing: Normal")
            else -> tr("Satır: Geniş", "Spacing: Wide")
        }
        binding.btnMargins.text = when (settings.marginPx) {
            16 -> tr("Kenar: Dar", "Margins: Narrow")
            28 -> tr("Kenar: Orta", "Margins: Medium")
            else -> tr("Kenar: Geniş", "Margins: Wide")
        }
        binding.btnAlign.text = if (settings.textAlign == ReaderSettings.ALIGN_JUSTIFY) {
            tr("Hiza: İki Yana", "Align: Justify")
        } else {
            tr("Hiza: Sola", "Align: Left")
        }
        binding.btnPageRefreshMode.text = when (settings.pageRefreshEvery) {
            1 -> tr("Yenile: Her Sayfa", "Refresh: Every")
            5 -> tr("Yenile: 5 Sayfa", "Refresh: 5 Pgs")
            else -> tr("Yenile: Kapalı", "Refresh: Off")
        }

        val customLabel = if (settings.fontFamily == ReaderSettings.FONT_CUSTOM && settings.customFontPath.isNotBlank()) {
            File(settings.customFontPath).nameWithoutExtension.take(10)
        } else {
            tr("Özel Font…", "Custom Font…")
        }
        binding.btnFontCustom.text = customLabel

        val fonts = mapOf(
            ReaderSettings.FONT_SERIF to binding.btnFontSerif,
            ReaderSettings.FONT_SANS to binding.btnFontSans,
            ReaderSettings.FONT_MONO to binding.btnFontMono,
            ReaderSettings.FONT_CUSTOM to binding.btnFontCustom
        )
        fonts.forEach { (key, btn) ->
            val selected = settings.fontFamily == key
            btn.setBackgroundResource(if (selected) R.drawable.bg_eink_chip_selected else R.drawable.bg_eink_chip_unselected)
            btn.setTextColor(ContextCompat.getColor(this, if (selected) R.color.eink_white else R.color.eink_black))
        }

        val themes = mapOf(
            ReaderSettings.THEME_LIGHT to binding.btnThemeLight,
            ReaderSettings.THEME_WARM to binding.btnThemeWarm,
            ReaderSettings.THEME_DARK to binding.btnThemeDark
        )
        themes.forEach { (key, btn) ->
            val selected = settings.theme == key
            btn.setBackgroundResource(if (selected) R.drawable.bg_eink_chip_selected else R.drawable.bg_eink_chip_unselected)
            btn.setTextColor(ContextCompat.getColor(this, if (selected) R.color.eink_white else R.color.eink_black))
        }
    }

    private fun applyThemeToChrome() {
        val bg = when (settings.theme) {
            ReaderSettings.THEME_WARM -> Color.parseColor("#F5F2EB")
            ReaderSettings.THEME_DARK -> Color.parseColor("#111111")
            else -> Color.WHITE
        }
        val fg = if (settings.theme == ReaderSettings.THEME_DARK) Color.WHITE else Color.parseColor("#666666")
        binding.readerRoot.setBackgroundColor(bg)
        binding.kindleFooter.setBackgroundColor(bg)
        binding.footerLeftText.setTextColor(fg)
        binding.footerClockText.setTextColor(fg)
        binding.footerRightText.setTextColor(fg)
    }

    internal fun injectKindleStyleAndPagination(rawHtml: String): String {
        val bgHex = when (settings.theme) {
            ReaderSettings.THEME_WARM -> "#F5F2EB"
            ReaderSettings.THEME_DARK -> "#111111"
            else -> "#FFFFFF"
        }
        val fgHex = if (settings.theme == ReaderSettings.THEME_DARK) "#EEEEEE" else "#000000"
        val shadeBg = if (settings.theme == ReaderSettings.THEME_DARK) "#525252" else "#AEAEAE"
        val badgeBg = if (settings.theme == ReaderSettings.THEME_DARK) "#EEEEEE" else "#000000"
        val badgeFg = if (settings.theme == ReaderSettings.THEME_DARK) "#000000" else "#FFFFFF"
        val margin = settings.marginPx

        val hasCustomFont = settings.fontFamily == ReaderSettings.FONT_CUSTOM &&
            settings.customFontPath.isNotBlank() && File(settings.customFontPath).exists()
        val fontFaceRule = if (hasCustomFont) {
            "@font-face { font-family: 'UserCustomFont'; src: url('file://${settings.customFontPath}'); }"
        } else ""
        val cssFontFamily = if (hasCustomFont) "'UserCustomFont', serif" else settings.fontFamily

        val injection = """
            <style id="paper-reader-style">
                $fontFaceRule
                html, body {
                    margin: 0 !important;
                    padding: 0 !important;
                    height: 100vh !important;
                    width: 100vw !important;
                    overflow: hidden !important;
                    background-color: $bgHex !important;
                    color: $fgHex !important;
                    font-family: $cssFontFamily !important;
                    font-size: ${settings.fontSizeSp}px !important;
                    font-weight: ${settings.fontWeight} !important;
                    line-height: ${settings.lineHeight} !important;
                    text-align: ${settings.textAlign} !important;
                    box-sizing: border-box !important;
                }
                body {
                    column-width: 100vw !important;
                    column-gap: 0px !important;
                    column-fill: auto !important;
                    padding: ${margin}px ${margin}px !important;
                }
                p, div, span, li, blockquote {
                    color: $fgHex !important;
                    font-family: $cssFontFamily !important;
                    font-weight: ${settings.fontWeight} !important;
                    max-width: 100% !important;
                }
                h1, h2, h3, h4, h5, h6 {
                    color: $fgHex !important;
                    font-family: $cssFontFamily !important;
                    break-after: avoid !important;
                }
                img, svg {
                    max-width: 100% !important;
                    max-height: 85vh !important;
                    height: auto !important;
                    break-inside: avoid !important;
                }
                mark.pr-hl-underline {
                    background: transparent !important;
                    color: $fgHex !important;
                    text-decoration: underline !important;
                    text-decoration-color: $fgHex !important;
                    text-decoration-thickness: 3px !important;
                    text-underline-offset: 3px !important;
                    border-bottom: 2.5px solid $fgHex !important;
                    padding-bottom: 1px !important;
                    -webkit-box-decoration-break: clone !important;
                    box-decoration-break: clone !important;
                }
                mark.pr-hl-shade {
                    background-color: $shadeBg !important;
                    color: $fgHex !important;
                    border-bottom: 2px solid $fgHex !important;
                    padding: 2px 0 !important;
                    -webkit-box-decoration-break: clone !important;
                    box-decoration-break: clone !important;
                }
                sup.pr-note-badge {
                    background-color: $badgeBg !important;
                    color: $badgeFg !important;
                    font-size: 0.72em !important;
                    font-weight: bold !important;
                    padding: 0 4px !important;
                    margin-left: 2px !important;
                    border-radius: 2px !important;
                    text-decoration: none !important;
                }
            </style>
            <script>
                window.__prGetPageCount = function() {
                    var w = window.innerWidth || document.documentElement.clientWidth || 1;
                    var sw = document.documentElement.scrollWidth || w;
                    return Math.max(1, Math.round(sw / w));
                };
                window.__prGoToPage = function(p) {
                    var w = window.innerWidth || document.documentElement.clientWidth || 1;
                    window.scrollTo(p * w, 0);
                };
                window.__prGetWordCount = function() {
                    var txt = (document.body && document.body.innerText) ? document.body.innerText.trim() : "";
                    return txt ? txt.split(/\s+/).length : 0;
                };
                document.addEventListener('selectionchange', function() {
                    var sel = window.getSelection();
                    var txt = sel ? sel.toString().trim() : "";
                    if (window.PaperReaderBridge) {
                        window.PaperReaderBridge.onSelectionChanged(txt);
                    }
                });
                window.__prClearMarks = function() {
                    var badges = document.querySelectorAll('sup.pr-note-badge');
                    for (var b = 0; b < badges.length; b++) {
                        if (badges[b].parentNode) badges[b].parentNode.removeChild(badges[b]);
                    }
                    var marks = document.querySelectorAll('mark[data-hl-id]');
                    for (var i = 0; i < marks.length; i++) {
                        var m = marks[i];
                        var p = m.parentNode;
                        if (!p) continue;
                        while (m.firstChild) p.insertBefore(m.firstChild, m);
                        p.removeChild(m);
                        p.normalize();
                    }
                };
                window.__prBuildCompactMap = function() {
                    var walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT, {
                        acceptNode: function(n) {
                            var p = n.parentNode;
                            if (!p) return NodeFilter.FILTER_REJECT;
                            var tag = p.nodeName ? p.nodeName.toUpperCase() : "";
                            if (tag === "SCRIPT" || tag === "STYLE") return NodeFilter.FILTER_REJECT;
                            if (p.classList && p.classList.contains("pr-note-badge")) return NodeFilter.FILTER_REJECT;
                            return NodeFilter.FILTER_ACCEPT;
                        }
                    }, false);
                    var nodes = [];
                    var chars = [];
                    var map = [];
                    var n;
                    while ((n = walker.nextNode())) {
                        var nIdx = nodes.length;
                        nodes.push(n);
                        var val = n.nodeValue || "";
                        for (var c = 0; c < val.length; c++) {
                            var code = val.charCodeAt(c);
                            var isIgnore = (code <= 32) || (code === 160) || (code === 173) || (code === 8203);
                            if (!isIgnore) {
                                chars.push(val.charAt(c));
                                map.push({ nIdx: nIdx, off: c });
                            }
                        }
                    }
                    return { nodes: nodes, compact: chars.join(''), map: map };
                };
                window.__prCompactStr = function(str) {
                    var out = [];
                    for (var i = 0; i < str.length; i++) {
                        var code = str.charCodeAt(i);
                        var isIgnore = (code <= 32) || (code === 160) || (code === 173) || (code === 8203);
                        if (!isIgnore) out.push(str.charAt(i));
                    }
                    return out.join('');
                };
                window.__prApplyHighlights = function(jsonStr) {
                    try {
                        window.__prClearMarks();
                        var list = JSON.parse(jsonStr);
                        if (!list || !list.length) return 0;
                        var applied = 0;
                        var halftoneLight = "url('data:image/svg+xml;base64,PHN2ZyB4bWxucz0iaHR0cDovL3d3dy53My5vcmcvMjAwMC9zdmciIHdpZHRoPSI0IiBoZWlnaHQ9IjQiPjxyZWN0IHdpZHRoPSI0IiBoZWlnaHQ9IjQiIGZpbGw9IiNDQ0NDQ0MiLz48cmVjdCB4PSIwIiB5PSIwIiB3aWR0aD0iMSIgaGVpZ2h0PSIxIiBmaWxsPSIjMDAwMDAwIi8+PHJlY3QgeD0iMiIgeT0iMiIgd2lkdGg9IjEiIGhlaWdodD0iMSIgZmlsbD0iIzAwMDAwMCIvPjwvc3ZnPg==')";
                        var shadeImg = ${if (settings.theme == ReaderSettings.THEME_DARK) "\"none\"" else "halftoneLight"};
                        var shadeCss = "background-color: $shadeBg !important; background-image: " + shadeImg + " !important; background-repeat: repeat !important; color: $fgHex !important; border-top: 1px solid $fgHex !important; border-bottom: 2.5px solid $fgHex !important; padding: 1px 0 !important; -webkit-box-decoration-break: clone !important; box-decoration-break: clone !important;";
                        var underlineCss = "background-color: transparent !important; background-image: linear-gradient(to top, $fgHex 0px, $fgHex 3px, transparent 3px) !important; color: $fgHex !important; text-decoration: underline !important; text-decoration-color: $fgHex !important; border-bottom: 3px solid $fgHex !important; padding-bottom: 1px !important; -webkit-box-decoration-break: clone !important; box-decoration-break: clone !important;";
                        var badgeCss = "background-color: $badgeBg !important; color: $badgeFg !important; font-size: 0.72em !important; font-weight: bold !important; padding: 0 4px !important; margin-left: 2px !important; border-radius: 2px !important; text-decoration: none !important;";

                        list.forEach(function(item) {
                            if (!item.text) return;
                            var needle = window.__prCompactStr(item.text);
                            if (!needle) return;
                            var tm = window.__prBuildCompactMap();
                            var pos = tm.compact.indexOf(needle);
                            if (pos < 0 && tm.compact.toLowerCase().length === tm.compact.length && needle.toLowerCase().length === needle.length) {
                                pos = tm.compact.toLowerCase().indexOf(needle.toLowerCase());
                            }
                            if (pos < 0) return;
                            var endPos = pos + needle.length - 1;
                            var slicesByNode = {};
                            var order = [];
                            for (var k = pos; k <= endPos; k++) {
                                var entry = tm.map[k];
                                if (!entry) continue;
                                if (slicesByNode[entry.nIdx] === undefined) {
                                    slicesByNode[entry.nIdx] = { nIdx: entry.nIdx, start: entry.off, end: entry.off + 1 };
                                    order.push(entry.nIdx);
                                } else {
                                    if (entry.off < slicesByNode[entry.nIdx].start) slicesByNode[entry.nIdx].start = entry.off;
                                    if (entry.off + 1 > slicesByNode[entry.nIdx].end) slicesByNode[entry.nIdx].end = entry.off + 1;
                                }
                            }
                            for (var s = order.length - 1; s >= 0; s--) {
                                var sl = slicesByNode[order[s]];
                                var textNode = tm.nodes[sl.nIdx];
                                if (!textNode || !textNode.parentNode) continue;
                                var len = textNode.nodeValue.length;
                                var st = (s > 0 && sl.nIdx === order[s - 1] + 1 && sl.start <= 2) ? 0 : Math.max(0, Math.min(sl.start, len));
                                var en = (s < order.length - 1 && order[s + 1] === sl.nIdx + 1 && len - sl.end <= 2) ? len : Math.max(st, Math.min(sl.end, len));
                                if (en <= st) continue;
                                if (en < len) textNode.splitText(en);
                                var target = st > 0 ? textNode.splitText(st) : textNode;
                                var mark = document.createElement('mark');
                                var isUl = (item.style === 'underline');
                                mark.className = isUl ? 'pr-hl-underline' : 'pr-hl-shade';
                                mark.style.cssText = isUl ? underlineCss : shadeCss;
                                mark.setAttribute('data-hl-id', item.id);
                                mark.onclick = (function(hid) {
                                    return function(ev) {
                                        ev.stopPropagation();
                                        if (window.PaperReaderBridge) {
                                            window.PaperReaderBridge.onHighlightClicked(hid);
                                        }
                                    };
                                })(item.id);
                                target.parentNode.insertBefore(mark, target);
                                mark.appendChild(target);
                                if (s === order.length - 1 && item.hasNote) {
                                    var sup = document.createElement('sup');
                                    sup.className = 'pr-note-badge';
                                    sup.style.cssText = badgeCss;
                                    sup.textContent = '✎';
                                    mark.appendChild(sup);
                                }
                                applied++;
                            }
                        });
                        return applied;
                    } catch (e) {
                        return -1;
                    }
                };
            </script>
        """.trimIndent()

        return insertStyleBlockLiterally(rawHtml, injection)
    }

    private inner class PdfScrollAdapter(
        private val pdfBook: Book
    ) : RecyclerView.Adapter<PdfScrollAdapter.PageVH>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageVH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_pdf_scroll_page, parent, false)
            return PageVH(view)
        }

        override fun onBindViewHolder(holder: PageVH, position: Int) {
            holder.bind(position)
        }

        override fun getItemCount(): Int = pdfPageCount

        inner class PageVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val pageImage: ImageView = itemView.findViewById(R.id.scrollPdfPageImage)
            private val textOverlay: PdfTextSelectionOverlayView = itemView.findViewById(R.id.scrollPdfTextOverlay)
            private val inkOverlay: PdfInkOverlayView = itemView.findViewById(R.id.scrollPdfInkOverlay)
            private val pageLabel: TextView = itemView.findViewById(R.id.scrollPdfPageLabel)
            private var boundPageIndex: Int = 0

            init {
                bindPdfOverlayCallbacks(
                    overlay = textOverlay,
                    pageIdxProvider = { boundPageIndex },
                    singlePageMode = false
                )
                inkOverlay.onStrokesChanged = { updated ->
                    lastEditedInkOverlay = inkOverlay
                    db.replacePdfStrokesForPage(pdfBook.id, boundPageIndex, updated)
                }
            }

            fun inkOverlayView(): PdfInkOverlayView = inkOverlay

            fun syncInkState(enabled: Boolean, tool: PdfInkOverlayView.ActiveTool) {
                inkOverlay.stylusModeEnabled = enabled
                inkOverlay.activeTool = tool
            }

            fun bind(pageIdx: Int) {
                boundPageIndex = pageIdx
                pageLabel.text = tr("Sayfa ${pageIdx + 1} / $pdfPageCount", "Page ${pageIdx + 1} / $pdfPageCount")
                val bmp = getOrRenderCachedBitmap(pageIdx)
                if (bmp != null) {
                    pageImage.setImageBitmap(bmp)
                    val aspect = bmp.width.toFloat() / bmp.height.toFloat().coerceAtLeast(1f)
                    textOverlay.pageAspectRatio = aspect
                    inkOverlay.pageAspectRatio = aspect
                } else {
                    pageImage.setImageDrawable(null)
                }

                inkOverlay.stylusModeEnabled = isStylusModeActive
                inkOverlay.activeTool = activeInkTool
                inkOverlay.bindPageStrokes(
                    pdfBook.id,
                    pageIdx,
                    db.getPdfStrokes(pdfBook.id, pageIdx)
                )

                val savedHls = db.getHighlightsForPage(pdfBook.id, pageIdx)
                val cachedWords = pdfWordCache.get(pageIdx)
                if (cachedWords != null) {
                    textOverlay.setPageData(cachedWords, savedHls)
                } else {
                    textOverlay.setPageData(emptyList(), savedHls)
                    lifecycleScope.launch(Dispatchers.IO) {
                        val extracted = getOrExtractPdfWordsSync(pageIdx)
                        withContext(Dispatchers.Main) {
                            if (boundPageIndex == pageIdx) {
                                textOverlay.setPageData(
                                    extracted,
                                    db.getHighlightsForPage(pdfBook.id, pageIdx)
                                )
                            }
                        }
                    }
                }
            }

            private fun getOrRenderCachedBitmap(pageIdx: Int): Bitmap? {
                pdfBitmapCache.get(pageIdx)?.let { if (!it.isRecycled) return it }
                val renderer = pdfRenderer ?: return null
                if (pageIdx !in 0 until pdfPageCount) return null
                return try {
                    renderer.openPage(pageIdx).use { page ->
                        val screenW = resources.displayMetrics.widthPixels.coerceIn(1080, 1600)
                        val ratio = page.height.toFloat() / page.width.toFloat().coerceAtLeast(1f)
                        val targetH = (screenW * ratio).toInt().coerceAtLeast(1)
                        val bmp = Bitmap.createBitmap(screenW, targetH, Bitmap.Config.ARGB_8888)
                        Canvas(bmp).drawColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        pdfBitmapCache.put(pageIdx, bmp)
                        bmp
                    }
                } catch (_: Exception) {
                    null
                }
            }
        }
    }

    inner class PaperReaderBridge {
        @JavascriptInterface
        fun onSelectionChanged(text: String) {
            runOnUiThread {
                selectedText = text
                if (text.isNotBlank()) {
                    lastNonEmptySelectedText = text
                    binding.selectionBar.visibility = View.VISIBLE
                } else {
                    binding.selectionBar.postDelayed({
                        if (selectedText.isBlank()) {
                            binding.selectionBar.visibility = View.GONE
                        }
                    }, 180)
                }
            }
        }

        @JavascriptInterface
        fun onHighlightClicked(highlightId: Long) {
            runOnUiThread {
                showHighlightDetailsDialog(highlightId)
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                prevPage()
                true
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                nextPage()
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    companion object {
        const val EXTRA_BOOK_ID = "extra_book_id"
        const val EXTRA_FORCE_STYLUS_MODE = "extra_force_stylus_mode"

        internal fun insertStyleBlockLiterally(rawHtml: String, injection: String): String {
            val headCloseIdx = rawHtml.indexOf("</head>", ignoreCase = true)
            if (headCloseIdx >= 0) {
                return rawHtml.substring(0, headCloseIdx) + injection + rawHtml.substring(headCloseIdx)
            }
            val bodyOpenIdx = rawHtml.indexOf("<body", ignoreCase = true)
            if (bodyOpenIdx >= 0) {
                return rawHtml.substring(0, bodyOpenIdx) + "<head>$injection</head>" + rawHtml.substring(bodyOpenIdx)
            }
            return "<html><head>$injection</head><body>$rawHtml</body></html>"
        }
    }
}
