package com.paperreader.kindle.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.LruCache
import android.util.SparseArray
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
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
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
import com.paperreader.kindle.model.PdfStroke
import com.paperreader.kindle.model.ReaderSettings
import com.paperreader.kindle.model.VocabularyEntry
import com.paperreader.kindle.parser.BookImporter
import com.paperreader.kindle.parser.ChapterMetric
import com.paperreader.kindle.parser.CustomFontManager
import com.paperreader.kindle.parser.DictionaryClient
import com.paperreader.kindle.parser.EpubBookPaginator
import com.paperreader.kindle.parser.EpubChapter
import com.paperreader.kindle.parser.EpubParser
import com.paperreader.kindle.parser.PdfAnnotationExporter
import com.paperreader.kindle.parser.PdfTextExtractor
import com.paperreader.kindle.parser.PdfWordBox
import com.paperreader.kindle.util.LocaleHelper
import com.paperreader.kindle.util.PublicStorageWriter
import com.tom_roush.pdfbox.pdmodel.PDDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

class ReaderActivity : AppCompatActivity() {

    private lateinit var binding: ActivityReaderBinding
    private lateinit var db: LibraryDatabase
    private lateinit var settings: ReaderSettings

    private var book: Book? = null
    private var epubDir: File? = null
    private var chapters: List<EpubChapter> = emptyList()
    private var chapterPlainSnippets: List<String> = emptyList()
    private val chapterPlainCache = LruCache<Int, String>(8)
    private var epubPaginator: EpubBookPaginator? = null
    private var pendingSeekGlobalPage: Int? = null
    private var epubChapterLoadJob: Job? = null
    private var txtHtmlCache: String? = null
    private var inBookSearchJob: Job? = null
    private var pendingSearchJump: Pair<String, Int>? = null
    private val gridThumbJobs = mutableListOf<Job>()
    private val gridTextJobs = mutableListOf<Job>()

    private var currentChapterIndex = 0
    private var currentPageIndex = 0
    private var currentChapterPageCount = 1
    private var chapterWordCount = 0
    private var pendingGoToLastPage = false
    private var pendingPreserveRatio: Float? = null
    private var webDocLoadSeq = 0L
    private var hasValidBookLayout = false
    private var pageTurnCounter = 0

    // Kindle Page Flip origin (chapterIndex to pageIndex)
    private var pageFlipOrigin: Pair<Int, Int>? = null
    private var gridFlipWindowStart = 0

    // PDF state (rendering + selectable word coordinates)
    private var pdfPfd: ParcelFileDescriptor? = null
    private var pdfRenderer: PdfRenderer? = null
    private var pdfDocument: PDDocument? = null
    private val pdfDocLock = Any()
    private val pdfRenderLock = Any()
    @Volatile
    private var isPdfClosed = false
    private val pdfRenderExecutor = Executors.newSingleThreadExecutor()
    private val pdfRenderDispatcher = pdfRenderExecutor.asCoroutineDispatcher()
    private val pdfInkSaveExecutor = Executors.newSingleThreadExecutor()
    private val pendingInkLock = Any()
    private val pendingInkStrokes = HashMap<Pair<Long, Int>, Pair<Long, List<PdfStroke>>>()
    private var inkWriteSeq = 0L
    private var singlePageLoadToken = 0L
    private var pdfPageCount = 0
    private var defaultPdfPageAspect = 0.72f
    private val pdfPageAspectCache = SparseArray<Float>()
    private var singlePageRenderJob: Job? = null
    private var pdfPrefetchJob: Job? = null
    private var pdfScrollDirty = false
    private var isPdfScrollMode = true
    private val pdfBitmapCache = object : LruCache<Int, Bitmap>(
        ((Runtime.getRuntime().maxMemory() / 1024L) / 8L).toInt().coerceIn(16 * 1024, 48 * 1024)
    ) {
        override fun sizeOf(key: Int, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }
    private val pdfMiniThumbCache = object : LruCache<Int, Bitmap>(8 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }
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
    private var lastEditedInkPageIndex = -1

    private var isHudVisible = false
    private var isSettingsVisible = false
    private var activeAaTab = AaTab.THEMES
    private var isFontFamilySubOpen = false
    private var isTouchscreenDisabled = false

    private var selectedText = ""
    private var lastNonEmptySelectedText = ""

    private val fontSizes = listOf(14, 16, 18, 20, 22, 24, 26, 28, 30, 32, 34)
    private val boldWeights = listOf(400, 500, 600, 700)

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
                refreshFontFamilyList()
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

        db = LibraryDatabase.getInstance(this)
        settings = ReaderSettings.load(this)
        isPdfScrollMode = ReaderSettings.isPdfVerticalScroll(this)
        isStylusModeActive = intent.getBooleanExtra(EXTRA_FORCE_STYLUS_MODE, false) ||
            ReaderSettings.isPdfStylusActive(this)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val quickShade = binding.root.findViewById<View>(R.id.kindleQuickShadeOverlay)
                when {
                    quickShade.visibility == View.VISIBLE -> quickShade.visibility = View.GONE
                    binding.pageFlipGridOverlay.visibility == View.VISIBLE -> {
                        cancelGridJobs()
                        binding.pageFlipGridOverlay.visibility = View.GONE
                    }
                    binding.tocSheetOverlay.visibility == View.VISIBLE -> binding.tocSheetOverlay.visibility = View.GONE
                    binding.readerMoreDropdownOverlay.visibility == View.VISIBLE -> binding.readerMoreDropdownOverlay.visibility = View.GONE
                    isSettingsVisible && isFontFamilySubOpen -> closeFontFamilySubPanel()
                    isSettingsVisible -> closeDisplaySettingsPanel()
                    isHudVisible -> toggleHud(false)
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })

        applyOrientationSetting()
        setupWebView()
        setupSinglePagePdfOverlay()
        setupStylusToolbar()
        setupPdfScrollView()
        setupKindleReaderOverlays()
        setupListeners()
        applyThemeToChrome()
        loadTargetBook()
    }

    override fun onResume() {
        super.onResume()
        val previous = settings
        settings = ReaderSettings.load(this)
        applyOrientationSetting()
        applyThemeToChrome()
        // Settings opened from the reader may have changed the page look
        if (settings != previous) reloadActiveBookSurface()
        updateHudInfo()
    }

    override fun onDestroy() {
        super.onDestroy()
        epubChapterLoadJob?.cancel()
        inBookSearchJob?.cancel()
        cancelGridJobs()
        saveCurrentProgress()
        closePdf()
        flushPendingInkWrites(1500L)
        pdfInkSaveExecutor.shutdown()
        pdfRenderDispatcher.close()
        pdfRenderExecutor.shutdownNow()
        binding.readerWebView.destroy()
    }

    override fun onPause() {
        super.onPause()
        saveCurrentProgress()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (book?.format == BookFormat.PDF) {
            pdfBitmapCache.evictAll()
            if (isPdfScrollMode) {
                pdfScrollAdapter?.notifyDataSetChanged()
            } else {
                binding.pdfPageImage.post { renderPdfPage(currentPageIndex) }
            }
        } else {
            val expectedSeq = webDocLoadSeq
            if (hasValidBookLayout && currentChapterPageCount > 1 && pendingPreserveRatio == null) {
                pendingPreserveRatio = currentPageIndex.toFloat() / currentChapterPageCount.toFloat()
            }
            epubPaginator?.resetMeasurements(settings.fontSizeSp, settings.lineHeight, settings.marginPx)
            binding.readerWebView.postDelayed({
                if (expectedSeq == webDocLoadSeq) {
                    measureAndSyncWebViewLayout(preserveRatio = true, expectedSeq = expectedSeq)
                }
            }, 140)
        }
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
            useWideViewPort = false
            loadWithOverviewMode = false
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
                val finishedSeq = webDocLoadSeq
                view?.postDelayed({
                    if (finishedSeq != webDocLoadSeq || book?.format == BookFormat.PDF || isFinishing || isDestroyed) {
                        return@postDelayed
                    }
                    applyChapterHighlightsToWebView(clearIfEmpty = false)
                    measureAndSyncWebViewLayout(preserveRatio = false, expectedSeq = finishedSeq)
                }, 90)
            }
        }
    }

    private fun measureAndSyncWebViewLayout(preserveRatio: Boolean, expectedSeq: Long = webDocLoadSeq) {
        if (book?.format == BookFormat.PDF || expectedSeq != webDocLoadSeq) return
        binding.readerWebView.evaluateJavascript("window.__prGetWordCount()") { wc ->
            if (expectedSeq != webDocLoadSeq || book?.format == BookFormat.PDF) return@evaluateJavascript
            val words = wc?.trim('"')?.toIntOrNull() ?: -1
            binding.readerWebView.evaluateJavascript("window.__prGetPageCount()") { res ->
                if (expectedSeq != webDocLoadSeq || book?.format == BookFormat.PDF) return@evaluateJavascript
                val count = res?.trim('"')?.toIntOrNull()?.coerceAtLeast(1) ?: 1
                onWebViewLayoutMeasured(count, words, preserveRatio, expectedSeq)
            }
        }
    }

    private fun onWebViewLayoutMeasured(
        count: Int,
        words: Int,
        preserveRatio: Boolean,
        expectedSeq: Long = webDocLoadSeq
    ) {
        if (book?.format == BookFormat.PDF || expectedSeq != webDocLoadSeq) return
        val safeCount = count.coerceAtLeast(1)
        if (words >= 0) chapterWordCount = words
        val oldCount = currentChapterPageCount.coerceAtLeast(1)
        currentChapterPageCount = safeCount
        val searchJump = pendingSearchJump
        pendingSearchJump = null
        val savedRatio = pendingPreserveRatio
        pendingPreserveRatio = null

        currentPageIndex = when {
            searchJump != null -> 0
            pendingGoToLastPage -> {
                pendingGoToLastPage = false
                (safeCount - 1).coerceAtLeast(0)
            }
            savedRatio != null -> {
                (savedRatio * safeCount).roundToInt().coerceIn(0, safeCount - 1)
            }
            preserveRatio && oldCount > 1 && safeCount != oldCount -> {
                val ratio = currentPageIndex.toFloat() / oldCount
                (ratio * safeCount).roundToInt().coerceIn(0, safeCount - 1)
            }
            else -> currentPageIndex.coerceIn(0, safeCount - 1)
        }
        hasValidBookLayout = true
        epubPaginator?.recordMeasuredChapter(currentChapterIndex, safeCount, chapterWordCount)
        if (searchJump != null) {
            jumpToSearchMatchInWebView(searchJump.first, searchJump.second, expectedSeq)
        } else {
            jumpToWebViewPage(currentPageIndex)
        }
    }

    private fun enqueueInkStrokeSave(targetBookId: Long, targetPageIndex: Int, updated: List<PdfStroke>) {
        val snapshot = updated.toList()
        val key = targetBookId to targetPageIndex
        val seq = synchronized(pendingInkLock) {
            val next = ++inkWriteSeq
            pendingInkStrokes[key] = next to snapshot
            next
        }
        if (pdfInkSaveExecutor.isShutdown) return
        pdfInkSaveExecutor.execute {
            val latestSeq = synchronized(pendingInkLock) { pendingInkStrokes[key]?.first }
            if (latestSeq != seq) return@execute
            try {
                db.replacePdfStrokesForPage(targetBookId, targetPageIndex, snapshot)
                synchronized(pendingInkLock) {
                    if (pendingInkStrokes[key]?.first == seq) {
                        pendingInkStrokes.remove(key)
                    }
                }
            } catch (e: Exception) {
                synchronized(pendingInkLock) {
                    if (pendingInkStrokes[key]?.first == seq) {
                        pendingInkStrokes.remove(key)
                    }
                }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(
                            this,
                            tr(
                                "Sayfa ${targetPageIndex + 1} çizimleri kaydedilemedi: ${e.message}",
                                "Failed to save page ${targetPageIndex + 1} drawings: ${e.message}"
                            ),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private fun loadPdfStrokesWithPending(targetBookId: Long, targetPageIndex: Int): List<PdfStroke> {
        synchronized(pendingInkLock) {
            pendingInkStrokes[targetBookId to targetPageIndex]?.second?.let { return it }
        }
        return db.getPdfStrokes(targetBookId, targetPageIndex)
    }

    private fun flushPendingInkWrites(timeoutMs: Long = 2000L) {
        if (pdfInkSaveExecutor.isShutdown) return
        runCatching {
            pdfInkSaveExecutor.submit {}.get(timeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun setupSinglePagePdfOverlay() {
        bindPdfOverlayCallbacks(binding.pdfTextOverlay, pageIdxProvider = { currentPageIndex }, singlePageMode = true)
        binding.pdfInkOverlay.onStrokesChanged = { bId, pIdx, updated ->
            lastEditedInkOverlay = binding.pdfInkOverlay
            lastEditedInkPageIndex = pIdx
            enqueueInkStrokeSave(bId, pIdx, updated)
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
            val resolved = resolveTargetInkOverlay()
            if (resolved == null || !resolved.first.undoLastStroke()) {
                Toast.makeText(this, tr("Bu sayfada geri alınacak çizim yok", "No drawings to undo on this page"), Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnInkClear.setOnClickListener {
            val resolved = resolveTargetInkOverlay()
            if (resolved == null || resolved.first.getStrokes().isEmpty()) {
                Toast.makeText(this, tr("Bu sayfada silinecek çizim yok", "No drawings to clear on this page"), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val (targetOverlay, targetPage) = resolved
            val pageNum = targetPage + 1
            AlertDialog.Builder(this)
                .setTitle(tr("Sayfa $pageNum Çizimlerini Temizle", "Clear Page $pageNum Drawings"))
                .setMessage(
                    tr(
                        "Sayfa $pageNum üzerindeki tüm kalem çizimleri silinsin mi? (Metin vurguları korunur)",
                        "Delete all stylus drawings on page $pageNum? (Text highlights are kept)"
                    )
                )
                .setPositiveButton(tr("Temizle", "Clear")) { _, _ ->
                    val stillValid = targetOverlay.isReadyForInk() &&
                        targetOverlay.boundPageIndex() == targetPage &&
                        (isPdfScrollMode || currentPageIndex == targetPage)
                    if (!stillValid) {
                        Toast.makeText(
                            this,
                            tr("Aktif sayfa değiştiği için temizleme iptal edildi", "Clear cancelled because active page changed"),
                            Toast.LENGTH_SHORT
                        ).show()
                        return@setPositiveButton
                    }
                    targetOverlay.clearPageStrokes()
                }
                .setNegativeButton(tr("İptal", "Cancel"), null)
                .show()
        }
        binding.btnInkExportPdf.setOnClickListener {
            showExportAnnotatedPdfDialog()
        }
        refreshStylusUi()
    }

    private fun resolveTargetInkOverlay(): Pair<PdfInkOverlayView, Int>? {
        if (book?.format != BookFormat.PDF) return null
        if (!isPdfScrollMode) {
            val overlay = binding.pdfInkOverlay
            return if (overlay.isReadyForInk() && overlay.boundPageIndex() == currentPageIndex) {
                overlay to currentPageIndex
            } else null
        }
        val activePage = computeMostVisiblePdfPage() ?: currentPageIndex
        val activeVh = binding.pdfScrollRecyclerView.findViewHolderForAdapterPosition(activePage) as? PdfScrollAdapter.PageVH
        val activeOverlay = activeVh?.inkOverlayView()
        if (activeOverlay != null && activeOverlay.isReadyForInk() && activeOverlay.boundPageIndex() == activePage && activeOverlay.getStrokes().isNotEmpty()) {
            return activeOverlay to activePage
        }
        val lm = binding.pdfScrollRecyclerView.layoutManager as? LinearLayoutManager
        val firstVis = lm?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
        val lastVis = lm?.findLastVisibleItemPosition() ?: RecyclerView.NO_POSITION
        val lastEdited = lastEditedInkOverlay
        if (lastEdited != null &&
            lastEdited.isAttachedToWindow &&
            lastEdited.isReadyForInk() &&
            lastEdited.boundPageIndex() == lastEditedInkPageIndex &&
            lastEdited.getStrokes().isNotEmpty() &&
            firstVis != RecyclerView.NO_POSITION &&
            lastEditedInkPageIndex in firstVis..lastVis
        ) {
            return lastEdited to lastEditedInkPageIndex
        }
        return if (activeOverlay != null && activeOverlay.isReadyForInk() && activeOverlay.boundPageIndex() == activePage) {
            activeOverlay to activePage
        } else null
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

    private fun stylePill(tv: TextView, selected: Boolean) {
        tv.setBackgroundResource(if (selected) R.drawable.bg_kindle_pill_selected else R.drawable.bg_kindle_pill_unselected)
        tv.setTextColor(ContextCompat.getColor(this, if (selected) R.color.eink_white else R.color.eink_black))
    }

    private fun refreshStylusUi() {
        val isPdf = book?.format == BookFormat.PDF
        binding.btnToggleStylusMode.visibility = if (isPdf) View.VISIBLE else View.GONE
        binding.btnToggleStylusMode.text = if (isStylusModeActive) {
            tr("✎ Kalem: Açık", "✎ Stylus: On")
        } else {
            tr("✎ Kalem", "✎ Stylus")
        }
        stylePill(binding.btnToggleStylusMode, isStylusModeActive)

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
            stylePill(btn, activeInkTool == tool)
        }

        if (isPdf && isPdfScrollMode) {
            for (i in 0 until binding.pdfScrollRecyclerView.childCount) {
                val child = binding.pdfScrollRecyclerView.getChildAt(i)
                val vh = binding.pdfScrollRecyclerView.getChildViewHolder(child) as? PdfScrollAdapter.PageVH
                vh?.syncInkState(isStylusModeActive, activeInkTool)
            }
        }
    }

    private fun setupKindleReaderOverlays() {
        // 1. Pull-Down Quick Actions Shade
        val quickShade = binding.root.findViewById<View>(R.id.kindleQuickShadeOverlay)
        KindleQuickShadeHelper.bind(
            activity = this,
            overlayRoot = quickShade,
            onDarkModeToggled = { updated ->
                settings = updated
                refreshSettingsUi()
                applyThemeToChrome()
                reloadActiveBookSurface()
            },
            onSyncRequested = {
                saveCurrentProgress()
                Toast.makeText(this, tr("Okuma konumu kaydedildi", "Reading position synced"), Toast.LENGTH_SHORT).show()
            },
            onAllSettingsRequested = {
                toggleHud(false)
                startActivity(Intent(this, SettingsActivity::class.java))
            }
        )
        binding.readerQuickShadeHandle.setOnClickListener {
            toggleHud(false)
            KindleQuickShadeHelper.show(this, quickShade)
        }

        // 2. Sharp Black-Bordered Top-Right Overflow Dropdown (⋮, Photo #10)
        binding.readerMoreDropdownOverlay.setOnClickListener {
            binding.readerMoreDropdownOverlay.visibility = View.GONE
        }
        binding.menuReaderNotes.setOnClickListener {
            binding.readerMoreDropdownOverlay.visibility = View.GONE
            openNotebook()
        }
        binding.menuReaderVocab.setOnClickListener {
            binding.readerMoreDropdownOverlay.visibility = View.GONE
            toggleHud(false)
            startActivity(Intent(this, VocabularyActivity::class.java))
        }
        binding.menuReaderAbout.setOnClickListener {
            binding.readerMoreDropdownOverlay.visibility = View.GONE
            toggleHud(false)
            showAboutBookDialog()
        }
        binding.menuReaderSettings.setOnClickListener {
            binding.readerMoreDropdownOverlay.visibility = View.GONE
            toggleHud(false)
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.menuReaderScreenshot.setOnClickListener {
            binding.readerMoreDropdownOverlay.visibility = View.GONE
            savePageScreenshot()
        }
        binding.menuReaderDisableTouch.setOnClickListener {
            binding.readerMoreDropdownOverlay.visibility = View.GONE
            toggleHud(false)
            isTouchscreenDisabled = true
            binding.btnTouchLockBanner.text = tr(
                "🔒 Dokunmatik Kilitli (Açmak için buraya dokunun)",
                "🔒 Touchscreen Disabled (Tap here to unlock)"
            )
            binding.btnTouchLockBanner.visibility = View.VISIBLE
            Toast.makeText(
                this,
                tr("Dokunmatik kilitlendi. Ses tuşlarıyla sayfa çevirebilirsiniz.", "Touchscreen disabled. Use volume buttons to turn pages."),
                Toast.LENGTH_SHORT
            ).show()
        }
        binding.btnTouchLockBanner.setOnClickListener {
            isTouchscreenDisabled = false
            binding.btnTouchLockBanner.visibility = View.GONE
            Toast.makeText(this, tr("Dokunmatik kilidi açıldı", "Touchscreen unlocked"), Toast.LENGTH_SHORT).show()
        }

        // 3. Kindle 4-Tab Aa Drawer (Themes | Font | Layout | More)
        binding.aaTabThemes.setOnClickListener { switchAaTab(AaTab.THEMES) }
        binding.aaTabFont.setOnClickListener { switchAaTab(AaTab.FONT) }
        binding.aaTabLayout.setOnClickListener { switchAaTab(AaTab.LAYOUT) }
        binding.aaTabMore.setOnClickListener { switchAaTab(AaTab.MORE) }

        binding.rowOpenFontFamily.setOnClickListener { openFontFamilySubPanel() }
        binding.btnBackFromFontFamily.setOnClickListener { closeFontFamilySubPanel() }

        binding.fontFamilyRecyclerView.layoutManager = GridLayoutManager(this, 2)
        binding.fontFamilyRecyclerView.itemAnimator = null

        // Built-in Kindle Themes (Photo #9)
        binding.themeCardCustom.setOnClickListener {
            refreshSettingsUi()
        }
        binding.themeCardCompact.setOnClickListener {
            updateSettings {
                copy(fontFamily = ReaderSettings.FONT_SERIF, fontSizeSp = 17, fontWeight = 400, lineHeight = 1.35f, marginPx = 16, textAlign = ReaderSettings.ALIGN_JUSTIFY)
            }
        }
        binding.themeCardStandard.setOnClickListener {
            updateSettings {
                copy(fontFamily = ReaderSettings.FONT_SERIF, fontSizeSp = 20, fontWeight = 400, lineHeight = 1.6f, marginPx = 28, textAlign = ReaderSettings.ALIGN_JUSTIFY)
            }
        }
        binding.themeCardLarge.setOnClickListener {
            updateSettings {
                copy(fontFamily = ReaderSettings.FONT_SERIF, fontSizeSp = 26, fontWeight = 500, lineHeight = 1.75f, marginPx = 36, textAlign = ReaderSettings.ALIGN_LEFT)
            }
        }

        // Font Bold & Size Sliders
        binding.seekFontBold.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    binding.txtBoldLevel.text = "$progress"
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                val progress = seekBar?.progress ?: return
                val w = boldWeights.getOrElse(progress) { 400 }
                if (w != settings.fontWeight) {
                    updateSettings { copy(fontWeight = w) }
                }
            }
        })
        binding.btnBoldMinus.setOnClickListener {
            val idx = boldWeights.indexOf(settings.fontWeight).coerceAtLeast(0)
            if (idx > 0) updateSettings { copy(fontWeight = boldWeights[idx - 1]) }
        }
        binding.btnBoldPlus.setOnClickListener {
            val idx = boldWeights.indexOf(settings.fontWeight).coerceAtLeast(0)
            if (idx < boldWeights.lastIndex) updateSettings { copy(fontWeight = boldWeights[idx + 1]) }
        }

        binding.seekFontSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val sz = fontSizes.getOrElse(progress) { 20 }
                    binding.txtFontSizeValue.text = "$sz"
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                val progress = seekBar?.progress ?: return
                val sz = fontSizes.getOrElse(progress) { 20 }
                if (sz != settings.fontSizeSp) {
                    updateSettings { copy(fontSizeSp = sz) }
                }
            }
        })

        // Layout Visual Boxes (Photo #7)
        binding.boxOrientPortrait.setOnClickListener {
            val next = if (settings.orientation == ReaderSettings.ORIENT_PORTRAIT) ReaderSettings.ORIENT_AUTO else ReaderSettings.ORIENT_PORTRAIT
            updateSettings { copy(orientation = next) }
            applyOrientationSetting()
        }
        binding.boxOrientLandscape.setOnClickListener {
            val next = if (settings.orientation == ReaderSettings.ORIENT_LANDSCAPE) ReaderSettings.ORIENT_AUTO else ReaderSettings.ORIENT_LANDSCAPE
            updateSettings { copy(orientation = next) }
            applyOrientationSetting()
        }
        binding.boxMarginNarrow.setOnClickListener { updateSettings { copy(marginPx = 16) } }
        binding.boxMarginMedium.setOnClickListener { updateSettings { copy(marginPx = 28) } }
        binding.boxMarginWide.setOnClickListener { updateSettings { copy(marginPx = 44) } }
        binding.boxAlignJustify.setOnClickListener { updateSettings { copy(textAlign = ReaderSettings.ALIGN_JUSTIFY) } }
        binding.boxAlignLeft.setOnClickListener { updateSettings { copy(textAlign = ReaderSettings.ALIGN_LEFT) } }
        binding.boxSpacingTight.setOnClickListener { updateSettings { copy(lineHeight = 1.35f) } }
        binding.boxSpacingNormal.setOnClickListener { updateSettings { copy(lineHeight = 1.6f) } }
        binding.boxSpacingWide.setOnClickListener { updateSettings { copy(lineHeight = 1.9f) } }

        binding.rowPdfModeInLayout.setOnClickListener {
            isPdfScrollMode = !isPdfScrollMode
            ReaderSettings.setPdfVerticalScroll(this, isPdfScrollMode)
            applyPdfDisplayMode()
            refreshSettingsUi()
        }

        // More Tab Rows (Photos #4 & #5)
        binding.rowAaReadingProgress.setOnClickListener {
            val next = (settings.footerProgressMode + 1) % 4
            updateSettings(reloadSurface = false) { copy(footerProgressMode = next) }
            updateHudInfo()
        }
        binding.rowAaShowClock.setOnClickListener {
            updateSettings(reloadSurface = false) { copy(showClock = !showClock) }
            updateHudInfo()
        }
        binding.rowAaAnnotationMenu.setOnClickListener {
            updateSettings(reloadSurface = false) { copy(autoAnnotationMenu = !autoAnnotationMenu) }
        }
        binding.rowAaSurfaceTheme.setOnClickListener {
            val next = when (settings.theme) {
                ReaderSettings.THEME_LIGHT -> ReaderSettings.THEME_WARM
                ReaderSettings.THEME_WARM -> ReaderSettings.THEME_DARK
                else -> ReaderSettings.THEME_LIGHT
            }
            updateSettings { copy(theme = next) }
        }
        binding.rowAaPageRefresh.setOnClickListener {
            val next = when (settings.pageRefreshEvery) {
                0 -> 5
                5 -> 1
                else -> 0
            }
            updateSettings(reloadSurface = false) { copy(pageRefreshEvery = next) }
        }
        binding.rowAaAboutBook.setOnClickListener {
            closeDisplaySettingsPanel()
            showAboutBookDialog()
        }

        // 4. Table of Contents ("Go To") Kindle Bottom Sheet (Photo #2)
        val hideToc = View.OnClickListener { binding.tocSheetOverlay.visibility = View.GONE }
        binding.tocBackdrop.setOnClickListener(hideToc)
        binding.tocCloseChevron.setOnClickListener(hideToc)
        binding.tocRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.tocRecyclerView.itemAnimator = null

        binding.rowGoToPageOrLocation.setOnClickListener {
            showDirectGoToPageDialog()
        }
        binding.pillTocContents.setOnClickListener { populateTocSheet(mode = 0) }
        binding.pillTocBookmarks.setOnClickListener { populateTocSheet(mode = 1) }
        binding.pillTocNotes.setOnClickListener {
            binding.tocSheetOverlay.visibility = View.GONE
            openNotebook()
        }

        // 5. 3x3 (9-Page) Page Flip Grid View (Photo #6)
        binding.pageFlipGridRecyclerView.layoutManager = GridLayoutManager(this, 3)
        binding.pageFlipGridRecyclerView.itemAnimator = null

        binding.btnOpenGridPageFlip.setOnClickListener { openGridPageFlip() }
        binding.btnCloseGridPageFlip.setOnClickListener {
            cancelGridJobs()
            binding.pageFlipGridOverlay.visibility = View.GONE
        }
        binding.btnGridSwitchToSingle.setOnClickListener {
            cancelGridJobs()
            binding.pageFlipGridOverlay.visibility = View.GONE
            toggleHud(true)
        }
        binding.btnGridPrev9.setOnClickListener {
            gridFlipWindowStart = (gridFlipWindowStart - 9).coerceAtLeast(0)
            renderGridPageFlipCards()
        }
        binding.btnGridNext9.setOnClickListener {
            val total = totalNavigableUnits()
            if (gridFlipWindowStart + 9 < total) {
                gridFlipWindowStart += 9
                renderGridPageFlipCards()
            }
        }
        binding.btnGridJumpStart.setOnClickListener {
            gridFlipWindowStart = 0
            renderGridPageFlipCards()
        }
        binding.btnGridJumpEnd.setOnClickListener {
            val total = totalNavigableUnits()
            gridFlipWindowStart = ((total - 1).coerceAtLeast(0) / 9) * 9
            renderGridPageFlipCards()
        }
        binding.gridPageSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    gridFlipWindowStart = (progress / 9) * 9
                    binding.txtGridScrubTitle.text = tr("Sayfa ${progress + 1}", "Page ${progress + 1}")
                    renderGridPageFlipCards()
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
    }

    private fun switchAaTab(tab: AaTab) {
        activeAaTab = tab
        isFontFamilySubOpen = false
        binding.aaMainTabsHeader.visibility = View.VISIBLE
        binding.aaFontFamilySubHeader.visibility = View.GONE
        binding.aaContentFontFamilyList.visibility = View.GONE

        binding.aaContentThemes.visibility = if (tab == AaTab.THEMES) View.VISIBLE else View.GONE
        binding.aaContentFont.visibility = if (tab == AaTab.FONT) View.VISIBLE else View.GONE
        binding.aaContentLayout.visibility = if (tab == AaTab.LAYOUT) View.VISIBLE else View.GONE
        binding.aaContentMore.visibility = if (tab == AaTab.MORE) View.VISIBLE else View.GONE

        val black = ContextCompat.getColor(this, R.color.eink_black)
        val muted = ContextCompat.getColor(this, R.color.eink_muted)

        fun styleTab(tv: TextView, line: View, active: Boolean) {
            tv.setTextColor(if (active) black else muted)
            tv.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
            line.visibility = if (active) View.VISIBLE else View.INVISIBLE
        }
        styleTab(binding.aaTabThemesText, binding.aaTabThemesLine, tab == AaTab.THEMES)
        styleTab(binding.aaTabFontText, binding.aaTabFontLine, tab == AaTab.FONT)
        styleTab(binding.aaTabLayoutText, binding.aaTabLayoutLine, tab == AaTab.LAYOUT)
        styleTab(binding.aaTabMoreText, binding.aaTabMoreLine, tab == AaTab.MORE)
    }

    private fun openFontFamilySubPanel() {
        isFontFamilySubOpen = true
        binding.aaMainTabsHeader.visibility = View.GONE
        binding.aaFontFamilySubHeader.visibility = View.VISIBLE
        binding.aaContentFont.visibility = View.GONE
        binding.aaContentFontFamilyList.visibility = View.VISIBLE
        refreshFontFamilyList()
    }

    private fun closeFontFamilySubPanel() {
        isFontFamilySubOpen = false
        binding.aaFontFamilySubHeader.visibility = View.GONE
        binding.aaContentFontFamilyList.visibility = View.GONE
        binding.aaMainTabsHeader.visibility = View.VISIBLE
        binding.aaContentFont.visibility = View.VISIBLE
        refreshSettingsUi()
    }

    private fun closeDisplaySettingsPanel() {
        isSettingsVisible = false
        isFontFamilySubOpen = false
        binding.displaySettingsPanel.visibility = View.GONE
        if (isHudVisible) binding.bottomHud.visibility = View.VISIBLE
    }

    private data class FontChoice(
        val label: String,
        val familyKey: String,
        val customPath: String = "",
        val previewTypeface: Typeface = Typeface.SERIF
    )

    private fun refreshFontFamilyList() {
        val choices = mutableListOf(
            FontChoice("Amazon Ember", ReaderSettings.FONT_SANS, previewTypeface = Typeface.SANS_SERIF),
            FontChoice("Baskerville", ReaderSettings.FONT_BASKERVILLE, previewTypeface = Typeface.SERIF),
            FontChoice("Bookerly", ReaderSettings.FONT_SERIF, previewTypeface = Typeface.SERIF),
            FontChoice("Caecilia", ReaderSettings.FONT_CAECILIA, previewTypeface = Typeface.SERIF),
            FontChoice("Futura", ReaderSettings.FONT_FUTURA, previewTypeface = Typeface.SANS_SERIF),
            FontChoice("Helvetica", ReaderSettings.FONT_HELVETICA, previewTypeface = Typeface.SANS_SERIF),
            FontChoice("Palatino", ReaderSettings.FONT_PALATINO, previewTypeface = Typeface.SERIF),
            FontChoice("OpenDyslexic", ReaderSettings.FONT_MONO, previewTypeface = Typeface.MONOSPACE)
        )
        CustomFontManager.listAvailableFonts(this).forEach { cf ->
            val tf = runCatching { Typeface.createFromFile(cf.file) }.getOrDefault(Typeface.SERIF)
            choices.add(FontChoice(cf.name, ReaderSettings.FONT_CUSTOM, cf.file.absolutePath, tf))
        }

        binding.fontFamilyRecyclerView.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val v = LayoutInflater.from(parent.context).inflate(R.layout.item_kindle_font_radio, parent, false)
                return object : RecyclerView.ViewHolder(v) {}
            }

            override fun getItemCount(): Int = choices.size

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val item = choices[position]
                val dot = holder.itemView.findViewById<View>(R.id.fontRadioDot)
                val label = holder.itemView.findViewById<TextView>(R.id.fontRadioLabel)
                val selected = if (item.familyKey == ReaderSettings.FONT_CUSTOM) {
                    settings.fontFamily == ReaderSettings.FONT_CUSTOM && settings.customFontPath == item.customPath
                } else {
                    settings.fontFamily == item.familyKey
                }
                dot.setBackgroundResource(if (selected) R.drawable.bg_kindle_radio_on else R.drawable.bg_kindle_radio_off)
                label.text = item.label
                label.typeface = item.previewTypeface
                holder.itemView.setOnClickListener {
                    updateSettings {
                        copy(fontFamily = item.familyKey, customFontPath = item.customPath)
                    }
                    notifyDataSetChanged()
                }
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
                    flushPendingInkWrites()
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
                                flushPendingInkWrites()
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
            if (isTouchscreenDisabled) {
                overlay.clearSelection(notify = false)
            } else if (text.isNotBlank()) {
                if (activePdfOverlay != null && activePdfOverlay !== overlay) {
                    activePdfOverlay?.clearSelection(notify = false)
                }
                activePdfOverlay = overlay
                selectedPdfPageIndex = pageIdxProvider()
                selectedPdfLineRects = rects
                lastValidPdfLineRects = rects
                selectedText = text
                lastNonEmptySelectedText = text
                if (settings.autoAnnotationMenu) {
                    binding.selectionBar.visibility = View.VISIBLE
                }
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
            if (!isTouchscreenDisabled) showHighlightDetailsDialog(hlId)
        }
        overlay.onEmptyTap = { x ->
            handleTap(x, binding.readerContentArea.width.coerceAtLeast(1))
        }
        overlay.onPageSwipe = { delta ->
            if (!isTouchscreenDisabled) {
                if (delta > 0) nextPage() else prevPage()
            }
        }
        overlay.onNoTextLayerDetected = {
            Toast.makeText(
                this,
                "Bu PDF sayfasında seçilebilir metin katmanı yok (taranmış görsel PDF).",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun computeMostVisiblePdfPage(): Int? {
        val rv = binding.pdfScrollRecyclerView
        if (rv.childCount == 0 || pdfPageCount <= 0) return null
        val children = ArrayList<Triple<Int, Int, Int>>(rv.childCount)
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i)
            val pos = rv.getChildAdapterPosition(child)
            if (pos in 0 until pdfPageCount) {
                children.add(Triple(pos, child.top, child.bottom))
            }
        }
        val best = selectMostVisiblePage(children, rv.paddingTop, rv.height - rv.paddingBottom)
        return best.takeIf { it in 0 until pdfPageCount }
    }

    private fun setupPdfScrollView() {
        val lm = LinearLayoutManager(this, LinearLayoutManager.VERTICAL, false)
        binding.pdfScrollRecyclerView.layoutManager = lm
        binding.pdfScrollRecyclerView.itemAnimator = null

        binding.pdfScrollRecyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (!isPdfScrollMode || book?.format != BookFormat.PDF) return
                val active = computeMostVisiblePdfPage() ?: return
                if (active != currentPageIndex) {
                    currentPageIndex = active
                    pdfScrollDirty = true
                    updateHudInfo()
                }
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE && pdfScrollDirty) {
                    pdfScrollDirty = false
                    updateBookmarkIcon()
                    saveCurrentProgress()
                }
            }
        })
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupListeners() {
        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (isTouchscreenDisabled) return true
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
                if (isTouchscreenDisabled || selectedText.isNotEmpty() || e1 == null) return false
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
            isTouchscreenDisabled
        }

        binding.kindleFooter.setOnClickListener {
            val next = (settings.footerProgressMode + 1) % 4
            updateSettings(reloadSurface = false) { copy(footerProgressMode = next) }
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
        binding.btnToc.setOnClickListener { openKindleTocSheet() }
        binding.btnBookmark.setOnClickListener { toggleBookmark() }
        binding.btnReaderSearch.setOnClickListener { showSearchInBookDialog() }
        binding.btnNotebook.setOnClickListener { openNotebook() }
        binding.btnReaderMore.setOnClickListener {
            val visible = binding.readerMoreDropdownOverlay.visibility == View.VISIBLE
            binding.readerMoreDropdownOverlay.visibility = if (visible) View.GONE else View.VISIBLE
        }

        // Bottom HUD Chapter Skip Buttons (Photo #11)
        binding.btnHudPrevChapter.setOnClickListener {
            if (book?.format == BookFormat.PDF) {
                goToPdfPage((currentPageIndex - 5).coerceAtLeast(0))
            } else if (currentChapterIndex > 0) {
                currentPageIndex = 0
                pendingGoToLastPage = false
                loadEpubChapter(currentChapterIndex - 1)
            } else {
                currentPageIndex = 0
                jumpToWebViewPage(0)
            }
        }
        binding.btnHudNextChapter.setOnClickListener {
            if (book?.format == BookFormat.PDF) {
                goToPdfPage((currentPageIndex + 5).coerceAtMost((pdfPageCount - 1).coerceAtLeast(0)))
            } else if (currentChapterIndex < chapters.lastIndex) {
                currentPageIndex = 0
                pendingGoToLastPage = false
                loadEpubChapter(currentChapterIndex + 1)
            }
        }

        // Selection bar listeners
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
            clearAnySelection()
            isSettingsVisible = !isSettingsVisible
            binding.displaySettingsPanel.visibility = if (isSettingsVisible) View.VISIBLE else View.GONE
            if (isSettingsVisible) {
                binding.bottomHud.visibility = View.GONE
                val defaultTab = if (book?.format == BookFormat.PDF) AaTab.LAYOUT else activeAaTab
                switchAaTab(defaultTab)
                refreshSettingsUi()
            } else if (isHudVisible) {
                binding.bottomHud.visibility = View.VISIBLE
            }
        }

        binding.btnCloseSettings.setOnClickListener {
            closeDisplaySettingsPanel()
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
                    pendingSeekGlobalPage = progress
                    val paginator = epubPaginator
                    val (targetChap, targetPage) = paginator?.fromGlobalPageIndex(progress)
                        ?: (currentChapterIndex to progress.coerceIn(0, (currentChapterPageCount - 1).coerceAtLeast(0)))
                    if (targetChap == currentChapterIndex) {
                        currentPageIndex = targetPage
                        jumpToWebViewPage(targetPage)
                    } else {
                        val totalBookPages = paginator?.totalBookPages() ?: currentChapterPageCount.coerceAtLeast(1)
                        val pct = (paginator?.progressPercent(targetChap, targetPage)
                            ?: (((progress + 1).toFloat() / totalBookPages) * 100f))
                            .roundToInt().coerceIn(0, 100)
                        val pctStr = if (LocaleHelper.isEnglish(this@ReaderActivity)) "$pct%" else "%$pct"
                        val remWords = paginator?.remainingWordsInBook(targetChap, targetPage) ?: 0
                        val minsLeft = (remWords / 210f).roundToInt().coerceAtLeast(if (remWords > 0) 1 else 0)
                        binding.hudChapterTitle.text = chapters.getOrNull(targetChap)?.title ?: book?.title.orEmpty()
                        val pageStr = tr(
                            "Sayfa ${progress + 1} / $totalBookPages",
                            "Page ${progress + 1} of $totalBookPages"
                        )
                        binding.hudPageInfo.text = tr(
                            "$pageStr | Kitapta $minsLeft dk kaldı | $pctStr",
                            "$pageStr | $minsLeft mins left in book | $pctStr"
                        )
                    }
                }
                updatePageFlipReturnBadge()
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                val pending = pendingSeekGlobalPage
                pendingSeekGlobalPage = null
                if (pending != null && book?.format != BookFormat.PDF) {
                    val (targetChap, targetPage) = epubPaginator?.fromGlobalPageIndex(pending) ?: return
                    if (targetChap != currentChapterIndex) {
                        currentPageIndex = targetPage
                        pendingGoToLastPage = false
                        loadEpubChapter(targetChap)
                        updatePageFlipReturnBadge()
                    }
                }
            }
        })

        // Themes & Custom Font buttons
        binding.btnLoadPreset.setOnClickListener { showLoadPresetDialog() }
        binding.btnSavePreset.setOnClickListener { showSavePresetDialog() }
        binding.btnFontCustom.setOnClickListener {
            importFontLauncher.launch(arrayOf("*/*"))
        }

        binding.btnFontMinus.setOnClickListener {
            updateSettings { copy(fontSizeSp = (fontSizeSp - 2).coerceAtLeast(14)) }
        }
        binding.btnFontPlus.setOnClickListener {
            updateSettings { copy(fontSizeSp = (fontSizeSp + 2).coerceAtMost(34)) }
        }
    }

    private fun updatePageFlipReturnBadge() {
        val origin = pageFlipOrigin ?: return
        if (origin.first != currentChapterIndex || origin.second != currentPageIndex) {
            val originPageNum = if (book?.format == BookFormat.PDF) {
                origin.second + 1
            } else {
                (epubPaginator?.toGlobalPageIndex(origin.first, origin.second) ?: origin.second) + 1
            }
            binding.btnPageFlipReturn.text = tr(
                "↩ Sayfa $originPageNum'e Dön",
                "↩ Return to Page $originPageNum"
            )
            binding.btnPageFlipReturn.visibility = View.VISIBLE
        } else {
            binding.btnPageFlipReturn.visibility = View.GONE
        }
    }

    private fun handleTap(x: Float, width: Int) {
        if (isTouchscreenDisabled) return
        if (binding.readerMoreDropdownOverlay.visibility == View.VISIBLE) {
            binding.readerMoreDropdownOverlay.visibility = View.GONE
            return
        }
        if (isSettingsVisible) {
            closeDisplaySettingsPanel()
            toggleHud(false)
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
        if (!show) {
            binding.readerMoreDropdownOverlay.visibility = View.GONE
            closeDisplaySettingsPanel()
        }
        val vis = if (show) View.VISIBLE else View.GONE
        binding.topHud.visibility = vis
        binding.bottomHud.visibility = if (show && !isSettingsVisible) View.VISIBLE else View.GONE
        if (show) {
            updateHudInfo()
            updateBookmarkIcon()
        }
    }

    // --- KINDLE PAPERWHITE TABLE OF CONTENTS ("GO TO") BOTTOM SHEET (Photo #2) ---

    private fun openKindleTocSheet() {
        val currentBook = book ?: return
        toggleHud(false)
        binding.tocBookTitle.text = if (currentBook.author.isNotBlank() && !currentBook.title.contains(currentBook.author, true)) {
            "${currentBook.author} - ${currentBook.title}"
        } else {
            currentBook.title
        }
        binding.tocBookAuthor.text = currentBook.author
        populateTocSheet(mode = 0)
        binding.tocSheetOverlay.visibility = View.VISIBLE
    }

    private data class TocRow(
        val title: String,
        val rightNumber: String,
        val isActive: Boolean,
        val onClick: () -> Unit
    )

    private fun populateTocSheet(mode: Int) {
        val currentBook = book ?: return
        stylePill(binding.pillTocContents, mode == 0)
        stylePill(binding.pillTocBookmarks, mode == 1)
        stylePill(binding.pillTocNotes, false)

        val rows = mutableListOf<TocRow>()
        if (mode == 1) {
            val bms = db.getBookmarks(currentBook.id)
            if (bms.isEmpty()) {
                rows.add(TocRow(tr("Henüz yer imi eklenmedi", "No bookmarks yet"), "", false) {})
            } else {
                bms.forEach { bm ->
                    val displayPageNum = if (currentBook.format == BookFormat.PDF) {
                        bm.pageIndex + 1
                    } else {
                        (epubPaginator?.toGlobalPageIndex(bm.chapterIndex, bm.pageIndex) ?: bm.pageIndex) + 1
                    }
                    rows.add(
                        TocRow(
                            title = bm.label,
                            rightNumber = "$displayPageNum",
                            isActive = bm.chapterIndex == currentChapterIndex && bm.pageIndex == currentPageIndex,
                            onClick = {
                                binding.tocSheetOverlay.visibility = View.GONE
                                if (currentBook.format == BookFormat.PDF) {
                                    goToPdfPage(bm.pageIndex)
                                } else {
                                    currentPageIndex = bm.pageIndex
                                    pendingGoToLastPage = false
                                    if (bm.chapterIndex == currentChapterIndex) jumpToWebViewPage(bm.pageIndex)
                                    else loadEpubChapter(bm.chapterIndex)
                                }
                            }
                        )
                    )
                }
            }
        } else if (currentBook.format == BookFormat.PDF) {
            val hlPages = db.getHighlights(currentBook.id).map { it.pageIndex }.toSet()
            val inkPages = db.getAnnotatedPdfPages(currentBook.id).toSet()
            for (p in 0 until pdfPageCount) {
                val suffix = when {
                    p in hlPages && p in inkPages -> "  •  ✎"
                    p in inkPages -> "  ✎"
                    p in hlPages -> "  •"
                    else -> ""
                }
                rows.add(
                    TocRow(
                        title = "${tr("Sayfa", "Page")} ${p + 1}$suffix",
                        rightNumber = "${p + 1}",
                        isActive = p == currentPageIndex,
                        onClick = {
                            binding.tocSheetOverlay.visibility = View.GONE
                            goToPdfPage(p)
                        }
                    )
                )
            }
        } else {
            chapters.forEachIndexed { idx, chap ->
                val startPageNum = (epubPaginator?.chapterStartBookPage(idx) ?: idx) + 1
                rows.add(
                    TocRow(
                        title = chap.title,
                        rightNumber = "$startPageNum",
                        isActive = idx == currentChapterIndex,
                        onClick = {
                            binding.tocSheetOverlay.visibility = View.GONE
                            currentPageIndex = 0
                            pendingGoToLastPage = false
                            loadEpubChapter(idx)
                        }
                    )
                )
            }
        }

        binding.tocRecyclerView.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val v = LayoutInflater.from(parent.context).inflate(R.layout.item_kindle_toc_row, parent, false)
                return object : RecyclerView.ViewHolder(v) {}
            }

            override fun getItemCount(): Int = rows.size

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val row = rows[position]
                val bar = holder.itemView.findViewById<View>(R.id.tocActiveBar)
                val title = holder.itemView.findViewById<TextView>(R.id.tocItemTitle)
                val num = holder.itemView.findViewById<TextView>(R.id.tocItemPageNum)
                bar.visibility = if (row.isActive) View.VISIBLE else View.INVISIBLE
                title.text = row.title
                title.setTypeface(null, if (row.isActive) Typeface.BOLD else Typeface.NORMAL)
                num.text = row.rightNumber
                num.setTypeface(null, if (row.isActive) Typeface.BOLD else Typeface.NORMAL)
                holder.itemView.setOnClickListener { row.onClick() }
            }
        }

        val activePos = rows.indexOfFirst { it.isActive }
        if (activePos > 2) {
            binding.tocRecyclerView.scrollToPosition((activePos - 2).coerceAtLeast(0))
        }
    }

    private fun showDirectGoToPageDialog() {
        val currentBook = book ?: return
        val isPdf = currentBook.format == BookFormat.PDF
        val maxVal = if (isPdf) pdfPageCount else (epubPaginator?.totalBookPages() ?: currentChapterPageCount)
        val input = EditText(this).apply {
            hint = "1 – ${maxVal.coerceAtLeast(1)}"
            inputType = InputType.TYPE_CLASS_NUMBER
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle(tr("Sayfaya Git", "Go to Page"))
            .setView(input)
            .setPositiveButton(tr("Git", "Go")) { _, _ ->
                val target = (input.text.toString().trim().toIntOrNull() ?: return@setPositiveButton) - 1
                binding.tocSheetOverlay.visibility = View.GONE
                if (isPdf) {
                    goToPdfPage(target.coerceIn(0, (pdfPageCount - 1).coerceAtLeast(0)))
                } else {
                    val safeGlobal = target.coerceIn(0, (maxVal - 1).coerceAtLeast(0))
                    val (targetChap, targetPage) = epubPaginator?.fromGlobalPageIndex(safeGlobal)
                        ?: (currentChapterIndex to safeGlobal.coerceIn(0, (currentChapterPageCount - 1).coerceAtLeast(0)))
                    if (pageFlipOrigin == null) {
                        pageFlipOrigin = currentChapterIndex to currentPageIndex
                    }
                    currentPageIndex = targetPage
                    pendingGoToLastPage = false
                    if (targetChap == currentChapterIndex) {
                        jumpToWebViewPage(targetPage)
                    } else {
                        loadEpubChapter(targetChap)
                    }
                    updatePageFlipReturnBadge()
                }
            }
            .setNegativeButton(tr("İptal", "Cancel"), null)
            .show()
    }

    // --- KINDLE PAPERWHITE 3x3 (9-PAGE) PAGE FLIP GRID VIEW (Photo #6) ---

    private fun totalNavigableUnits(): Int {
        val currentBook = book ?: return 1
        return when (currentBook.format) {
            BookFormat.PDF -> pdfPageCount.coerceAtLeast(1)
            else -> epubPaginator?.totalBookPages() ?: currentChapterPageCount.coerceAtLeast(1)
        }
    }

    private fun currentNavigableUnit(): Int {
        val currentBook = book ?: return 0
        return when (currentBook.format) {
            BookFormat.PDF -> currentPageIndex
            else -> epubPaginator?.toGlobalPageIndex(currentChapterIndex, currentPageIndex) ?: currentPageIndex
        }
    }

    private fun cancelGridJobs() {
        gridThumbJobs.forEach { it.cancel() }
        gridThumbJobs.clear()
        gridTextJobs.forEach { it.cancel() }
        gridTextJobs.clear()
    }

    private fun formatGridPreviewSlice(
        chapTitle: String,
        plain: String,
        pageInChap: Int,
        chapPageCount: Int
    ): String {
        return if (chapPageCount > 1 && plain.isNotBlank()) {
            val sliceLen = (plain.length / chapPageCount.coerceAtLeast(1)).coerceAtLeast(180)
            val start = (pageInChap * sliceLen).coerceAtMost((plain.length - 1).coerceAtLeast(0))
            val end = (start + 340).coerceAtMost(plain.length)
            plain.substring(start, end)
        } else {
            "$chapTitle\n\n${plain.take(320)}"
        }
    }

    private fun openGridPageFlip() {
        if (pageFlipOrigin == null) {
            pageFlipOrigin = currentChapterIndex to currentPageIndex
        }
        toggleHud(false)
        val total = totalNavigableUnits()
        val cur = currentNavigableUnit().coerceIn(0, (total - 1).coerceAtLeast(0))
        gridFlipWindowStart = (cur / 9) * 9
        binding.gridPageSeekBar.max = (total - 1).coerceAtLeast(0)
        binding.gridPageSeekBar.progress = cur
        binding.txtGridScrubTitle.text = tr("En Son Konum", "Most Recent")
        renderGridPageFlipCards()
        binding.pageFlipGridOverlay.visibility = View.VISIBLE
    }

    private fun renderGridPageFlipCards() {
        val currentBook = book ?: return
        cancelGridJobs()
        val total = totalNavigableUnits()
        val curUnit = currentNavigableUnit()
        val endExclusive = (gridFlipWindowStart + 9).coerceAtMost(total)
        val indices = (gridFlipWindowStart until endExclusive).toList()

        binding.btnGridPrev9.alpha = if (gridFlipWindowStart > 0) 1f else 0.25f
        binding.btnGridNext9.alpha = if (endExclusive < total) 1f else 0.25f

        val gridTextStripStyle = Regex("<style[^>]*>[\\s\\S]*?</style>", RegexOption.IGNORE_CASE)
        val gridTextStripScript = Regex("<script[^>]*>[\\s\\S]*?</script>", RegexOption.IGNORE_CASE)
        val gridTextStripTag = Regex("<[^>]+>")
        val gridTextWhitespace = Regex("\\s+")

        binding.pageFlipGridRecyclerView.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val v = LayoutInflater.from(parent.context).inflate(R.layout.item_kindle_page_flip_card, parent, false)
                return object : RecyclerView.ViewHolder(v) {}
            }

            override fun getItemCount(): Int = indices.size

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val unitIdx = indices[position]
                val frame = holder.itemView.findViewById<View>(R.id.miniPageCardFrame)
                val img = holder.itemView.findViewById<ImageView>(R.id.miniPageBitmap)
                val txt = holder.itemView.findViewById<TextView>(R.id.miniPageTextPreview)
                val badge = holder.itemView.findViewById<TextView>(R.id.miniPageBadge)

                badge.text = "${unitIdx + 1}"
                frame.setBackgroundResource(
                    if (unitIdx == curUnit) R.drawable.bg_kindle_layout_box_selected
                    else R.drawable.bg_kindle_layout_box_unselected
                )

                val targetChapAndPage: Pair<Int, Int>
                if (currentBook.format == BookFormat.PDF) {
                    targetChapAndPage = 0 to unitIdx
                    txt.visibility = View.GONE
                    img.visibility = View.VISIBLE
                    img.tag = unitIdx
                    val cachedThumb = pdfMiniThumbCache.get(unitIdx)?.takeIf { !it.isRecycled }
                    if (cachedThumb != null) {
                        img.setImageBitmap(cachedThumb)
                    } else {
                        img.setImageDrawable(null)
                        val job = lifecycleScope.launch(pdfRenderDispatcher) {
                            val thumb = renderPdfMiniThumbSync(unitIdx)
                            withContext(Dispatchers.Main) {
                                if (!isPdfClosed && img.tag == unitIdx) img.setImageBitmap(thumb)
                            }
                        }
                        gridThumbJobs.add(job)
                    }
                } else {
                    val (chapIdx, pageInChap) = epubPaginator?.fromGlobalPageIndex(unitIdx)
                        ?: (currentChapterIndex to unitIdx)
                    targetChapAndPage = chapIdx to pageInChap
                    val chapCount = epubPaginator?.chapterPageCount(chapIdx)?.coerceAtLeast(1)
                        ?: currentChapterPageCount.coerceAtLeast(1)
                    val chapTitle = chapters.getOrNull(chapIdx)?.title ?: currentBook.title

                    img.visibility = View.GONE
                    txt.visibility = View.VISIBLE
                    txt.tag = unitIdx
                    val cachedPlain = chapterPlainCache.get(chapIdx)
                    if (cachedPlain != null) {
                        txt.text = formatGridPreviewSlice(chapTitle, cachedPlain, pageInChap, chapCount)
                    } else {
                        val fallbackSnip = chapterPlainSnippets.getOrNull(chapIdx).orEmpty().take(240)
                        txt.text = "$chapTitle\n\n$fallbackSnip"
                        val dir = epubDir
                        val ch = chapters.getOrNull(chapIdx)
                        val textJob = lifecycleScope.launch {
                            val plain = withContext(Dispatchers.IO) {
                                chapterPlainCache.get(chapIdx)?.let { return@withContext it }
                                val loaded = if (currentBook.format == BookFormat.TXT) {
                                    (txtHtmlCache ?: "")
                                        .replace(gridTextStripTag, " ")
                                        .replace(gridTextWhitespace, " ")
                                        .trim()
                                } else {
                                    val cf = if (dir != null && ch != null) File(dir, ch.href) else null
                                    if (cf != null && cf.exists()) {
                                        runCatching {
                                            cf.readText(Charsets.UTF_8)
                                                .replace(gridTextStripStyle, " ")
                                                .replace(gridTextStripScript, " ")
                                                .replace(gridTextStripTag, " ")
                                                .replace(gridTextWhitespace, " ")
                                                .trim()
                                        }.getOrDefault(chapterPlainSnippets.getOrNull(chapIdx).orEmpty())
                                    } else {
                                        chapterPlainSnippets.getOrNull(chapIdx).orEmpty()
                                    }
                                }
                                chapterPlainCache.put(chapIdx, loaded)
                                loaded
                            }
                            if (txt.tag == unitIdx) {
                                txt.text = formatGridPreviewSlice(chapTitle, plain, pageInChap, chapCount)
                            }
                        }
                        gridTextJobs.add(textJob)
                    }
                }

                holder.itemView.setOnClickListener {
                    cancelGridJobs()
                    binding.pageFlipGridOverlay.visibility = View.GONE
                    if (currentBook.format == BookFormat.PDF) {
                        goToPdfPage(unitIdx)
                    } else {
                        val (chapIdx, pageInChap) = targetChapAndPage
                        currentPageIndex = pageInChap
                        pendingGoToLastPage = false
                        if (chapIdx == currentChapterIndex) {
                            jumpToWebViewPage(pageInChap)
                        } else {
                            loadEpubChapter(chapIdx)
                        }
                    }
                    updatePageFlipReturnBadge()
                }
            }
        }
    }

    private fun renderPdfBitmapSync(pageIdx: Int, maxWidthPx: Int): Pair<Bitmap, Float>? {
        pdfBitmapCache.get(pageIdx)?.takeIf { !it.isRecycled }?.let { bmp ->
            val aspect = bmp.width.toFloat() / bmp.height.toFloat().coerceAtLeast(1f)
            return bmp to aspect
        }
        return try {
            synchronized(pdfRenderLock) {
                val renderer = pdfRenderer ?: return null
                if (pageIdx !in 0 until pdfPageCount) return null
                renderer.openPage(pageIdx).use { page ->
                    val (targetW, targetH) = computePdfRenderSize(page.width, page.height, maxWidthPx)
                    val aspect = page.width.toFloat() / page.height.toFloat().coerceAtLeast(1f)
                    val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                    Canvas(bmp).drawColor(Color.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    pdfBitmapCache.put(pageIdx, bmp)
                    synchronized(pdfPageAspectCache) {
                        pdfPageAspectCache.put(pageIdx, aspect)
                    }
                    bmp to aspect
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun renderPdfMiniThumbSync(pageIdx: Int): Bitmap? {
        pdfMiniThumbCache.get(pageIdx)?.takeIf { !it.isRecycled }?.let { return it }
        return try {
            synchronized(pdfRenderLock) {
                val renderer = pdfRenderer ?: return null
                if (pageIdx !in 0 until pdfPageCount) return null
                renderer.openPage(pageIdx).use { page ->
                    val w = 260
                    val h = (w * page.height.toFloat() / page.width.toFloat().coerceAtLeast(1f)).toInt().coerceAtLeast(1)
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    Canvas(bmp).drawColor(Color.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    pdfMiniThumbCache.put(pageIdx, bmp)
                    bmp
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun prefetchNextPdfPage(nextPageIdx: Int, maxWidthPx: Int) {
        if (nextPageIdx !in 0 until pdfPageCount) return
        if (pdfBitmapCache.get(nextPageIdx)?.let { !it.isRecycled } == true) return
        pdfPrefetchJob?.cancel()
        pdfPrefetchJob = lifecycleScope.launch(pdfRenderDispatcher) {
            renderPdfBitmapSync(nextPageIdx, maxWidthPx)
        }
    }

    // --- E-Ink Refresh & Book Loading ---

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
        hasValidBookLayout = false
        chapterPlainCache.evictAll()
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
            binding.hudBookTitle.text = if (loaded.author.isNotBlank() && !loaded.title.contains(loaded.author, true)) {
                "${loaded.author} - ${loaded.title}"
            } else {
                loaded.title
            }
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
        hasValidBookLayout = false
        chapterPlainCache.evictAll()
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
                val extracted = EpubParser.extractEpubToDir(file, cacheDir)
                if (extracted) {
                    val metrics = chapters.map { ch ->
                        val cf = File(cacheDir, ch.href)
                        if (cf.exists()) {
                            EpubBookPaginator.measureHtmlChapter(cf.readText(Charsets.UTF_8))
                        } else {
                            ChapterMetric(textChars = 0, wordCount = 0, imageCount = 0)
                        }
                    }
                    chapterPlainSnippets = metrics.map { it.previewSnippet }
                    epubPaginator = EpubBookPaginator(
                        metrics = metrics,
                        initialFontSizeSp = settings.fontSizeSp,
                        initialLineHeight = settings.lineHeight,
                        initialMarginPx = settings.marginPx
                    )
                }
                extracted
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
        epubChapterLoadJob?.cancel()
        currentChapterIndex = chapterIdx
        val seq = ++webDocLoadSeq

        val chapterFile = File(dir, chapter.href)
        val baseUrl = "file://${chapterFile.parentFile?.absolutePath ?: dir.absolutePath}/"
        epubChapterLoadJob = lifecycleScope.launch {
            val injected = withContext(Dispatchers.IO) {
                if (!chapterFile.exists()) null
                else injectKindleStyleAndPagination(chapterFile.readText(Charsets.UTF_8), docSeq = seq)
            }
            if (injected == null) {
                Toast.makeText(this@ReaderActivity, "Bölüm yüklenemedi", Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (seq != webDocLoadSeq || currentChapterIndex != chapterIdx || isFinishing || isDestroyed) return@launch
            binding.readerWebView.loadDataWithBaseURL(baseUrl, injected, "text/html", "UTF-8", null)
            updateHudInfo()
            updateBookmarkIcon()
        }
    }

    private fun openTxt(loaded: Book) {
        hasValidBookLayout = false
        chapterPlainCache.evictAll()
        binding.btnDisplaySettings.text = "Aa"
        binding.readerWebView.visibility = View.VISIBLE
        binding.pdfPageImage.visibility = View.GONE
        binding.pdfTextOverlay.visibility = View.GONE
        binding.pdfInkOverlay.visibility = View.GONE
        binding.pdfScrollRecyclerView.visibility = View.GONE
        refreshStylusUi()

        chapters = listOf(EpubChapter(0, loaded.title, ""))
        val seq = ++webDocLoadSeq

        lifecycleScope.launch {
            val file = File(loaded.filePath)
            if (!file.exists()) {
                finish()
                return@launch
            }
            val html = withContext(Dispatchers.IO) {
                val text = file.readText(Charsets.UTF_8)
                val metric = EpubBookPaginator.measurePlainText(text)
                chapterPlainSnippets = listOf(metric.previewSnippet)
                epubPaginator = EpubBookPaginator(
                    metrics = listOf(metric),
                    initialFontSizeSp = settings.fontSizeSp,
                    initialLineHeight = settings.lineHeight,
                    initialMarginPx = settings.marginPx
                )
                val escaped = text
                    .replace("&", "&amp;")
                    .replace("<", "&lt;")
                    .replace(">", "&gt;")
                val paragraphs = escaped.split(Regex("\\r?\\n\\s*\\r?\\n"))
                    .joinToString("\n") { "<p>${it.replace("\n", "<br/>")}</p>" }
                "<!DOCTYPE html><html><head><meta charset='utf-8'/></head><body>$paragraphs</body></html>"
            }
            if (seq != webDocLoadSeq || isFinishing || isDestroyed) return@launch
            txtHtmlCache = html
            val styled = injectKindleStyleAndPagination(html, docSeq = seq)
            binding.readerWebView.loadDataWithBaseURL(null, styled, "text/html", "UTF-8", null)
        }
    }

    private fun openPdf(loaded: Book) {
        isPdfClosed = false
        hasValidBookLayout = false
        binding.btnDisplaySettings.text = "Aa"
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
            hasValidBookLayout = true
            synchronized(pdfRenderLock) {
                pdfRenderer?.openPage(0)?.use { p0 ->
                    defaultPdfPageAspect = (p0.width.toFloat() / p0.height.toFloat().coerceAtLeast(1f)).coerceIn(0.4f, 2.0f)
                    synchronized(pdfPageAspectCache) {
                        pdfPageAspectCache.put(0, defaultPdfPageAspect)
                    }
                }
            }
            val initialPage = loaded.currentPage.coerceIn(0, pdfPageCount - 1)
            currentPageIndex = initialPage
            pdfScrollAdapter = PdfScrollAdapter(loaded)
            binding.pdfScrollRecyclerView.adapter = pdfScrollAdapter
            applyPdfDisplayMode()
            refreshStylusUi()

            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    PdfTextExtractor.ensureInitialized(this@ReaderActivity)
                    val loadedDoc = PDDocument.load(file)
                    val shouldKeep = synchronized(pdfDocLock) {
                        if (isPdfClosed || isFinishing || isDestroyed || book?.id != loaded.id) {
                            false
                        } else {
                            pdfDocument = loadedDoc
                            true
                        }
                    }
                    if (!shouldKeep) {
                        runCatching { loadedDoc.close() }
                        return@launch
                    }
                    val initialWords = getOrExtractPdfWordsSync(initialPage)
                    withContext(Dispatchers.Main) {
                        if (isPdfClosed || isFinishing || isDestroyed || book?.id != loaded.id) return@withContext
                        if (isPdfScrollMode) {
                            for (i in 0 until binding.pdfScrollRecyclerView.childCount) {
                                val child = binding.pdfScrollRecyclerView.getChildAt(i)
                                val vh = binding.pdfScrollRecyclerView.getChildViewHolder(child) as? PdfScrollAdapter.PageVH
                                vh?.refreshWordsAsync()
                            }
                        } else if (currentPageIndex == initialPage) {
                            binding.pdfTextOverlay.setPageData(
                                initialWords,
                                db.getHighlightsForPage(loaded.id, initialPage)
                            )
                        } else {
                            val activePage = currentPageIndex
                            val (words, freshHls) = withContext(Dispatchers.IO) {
                                getOrExtractPdfWordsSync(activePage) to db.getHighlightsForPage(loaded.id, activePage)
                            }
                            if (!isPdfClosed && !isPdfScrollMode && currentPageIndex == activePage) {
                                binding.pdfTextOverlay.setPageData(words, freshHls)
                            }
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
        binding.btnDisplaySettings.text = "Aa"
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
        if (pdfRenderer == null || isPdfClosed) return
        val currentBook = book ?: return
        val targetIdx = pageIdx.coerceIn(0, pdfPageCount - 1)
        currentPageIndex = targetIdx
        singlePageRenderJob?.cancel()
        val token = ++singlePageLoadToken

        val targetW = binding.pdfPageImage.width.takeIf { it > 0 }?.coerceIn(720, 1600)
            ?: resources.displayMetrics.widthPixels.coerceIn(720, 1600)

        binding.pdfInkOverlay.prepareForPageLoad(currentBook.id, targetIdx)
        binding.pdfInkOverlay.stylusModeEnabled = isStylusModeActive
        binding.pdfInkOverlay.activeTool = activeInkTool

        val cachedBmp = pdfBitmapCache.get(targetIdx)?.takeIf { !it.isRecycled }
        if (cachedBmp != null) {
            binding.pdfPageImage.setImageBitmap(cachedBmp)
            val aspect = cachedBmp.width.toFloat() / cachedBmp.height.toFloat().coerceAtLeast(1f)
            binding.pdfTextOverlay.pageAspectRatio = aspect
            binding.pdfInkOverlay.pageAspectRatio = aspect
        } else {
            binding.pdfPageImage.setImageDrawable(null)
            binding.pdfTextOverlay.setPageData(emptyList(), emptyList())
        }

        singlePageRenderJob = lifecycleScope.launch {
            if (cachedBmp == null) {
                val rendered = withContext(pdfRenderDispatcher) {
                    renderPdfBitmapSync(targetIdx, targetW)
                }
                if (token != singlePageLoadToken || currentPageIndex != targetIdx || isPdfScrollMode || isPdfClosed) {
                    return@launch
                }
                if (rendered == null) {
                    Toast.makeText(
                        this@ReaderActivity,
                        tr("Sayfa ${targetIdx + 1} görüntülenemedi", "Failed to render page ${targetIdx + 1}"),
                        Toast.LENGTH_SHORT
                    ).show()
                    return@launch
                }
                binding.pdfPageImage.setImageBitmap(rendered.first)
                binding.pdfTextOverlay.pageAspectRatio = rendered.second
                binding.pdfInkOverlay.pageAspectRatio = rendered.second
            }

            val (strokes, pageHighlights) = withContext(Dispatchers.IO) {
                loadPdfStrokesWithPending(currentBook.id, targetIdx) to db.getHighlightsForPage(currentBook.id, targetIdx)
            }
            if (token != singlePageLoadToken || currentPageIndex != targetIdx || isPdfScrollMode || isPdfClosed) {
                return@launch
            }

            binding.pdfInkOverlay.bindPageStrokes(currentBook.id, targetIdx, strokes)

            val cachedWords = pdfWordCache.get(targetIdx)
            if (cachedWords != null) {
                binding.pdfTextOverlay.setPageData(cachedWords, pageHighlights)
            } else {
                binding.pdfTextOverlay.setPageData(emptyList(), pageHighlights)
                val hasDoc = synchronized(pdfDocLock) { pdfDocument != null }
                if (hasDoc) {
                    val (words, freshHls) = withContext(Dispatchers.IO) {
                        getOrExtractPdfWordsSync(targetIdx) to db.getHighlightsForPage(currentBook.id, targetIdx)
                    }
                    if (token == singlePageLoadToken && currentPageIndex == targetIdx && !isPdfScrollMode && !isPdfClosed) {
                        binding.pdfTextOverlay.setPageData(words, freshHls)
                    }
                }
            }

            prefetchNextPdfPage(targetIdx + 1, targetW)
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
        isPdfClosed = true
        singlePageLoadToken++
        cancelGridJobs()
        singlePageRenderJob?.cancel()
        singlePageRenderJob = null
        pdfPrefetchJob?.cancel()
        pdfPrefetchJob = null
        pdfBitmapCache.evictAll()
        pdfMiniThumbCache.evictAll()
        pdfWordCache.evictAll()
        synchronized(pdfPageAspectCache) {
            pdfPageAspectCache.clear()
        }
        try {
            synchronized(pdfRenderLock) {
                pdfRenderer?.close()
                pdfRenderer = null
                pdfPfd?.close()
                pdfPfd = null
            }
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
        val fMode = settings.footerProgressMode
        binding.footerClockText.visibility = if (settings.showClock && fMode != 3) View.VISIBLE else View.GONE
        binding.footerClockText.text = clockFormat.format(Date())

        if (currentBook.format == BookFormat.PDF) {
            val total = pdfPageCount.coerceAtLeast(1)
            val pct = (((currentPageIndex + 1).toFloat() / total) * 100f).toInt().coerceIn(0, 100)
            val pctStr = if (LocaleHelper.isEnglish(this)) "$pct%" else "%$pct"
            val minsLeft = ((total - currentPageIndex - 1).coerceAtLeast(0) * 1.4f).roundToInt()
            val pageStr = tr("Sayfa ${currentPageIndex + 1} / $total", "Page ${currentPageIndex + 1} of $total")
            val timeStr = tr("$minsLeft dk kaldı", "$minsLeft mins left in book")

            binding.hudChapterTitle.text = currentBook.title
            binding.hudPageInfo.text = "$pageStr | $timeStr | $pctStr"
            binding.footerLeftText.text = when (fMode) {
                1, 2 -> timeStr
                3 -> ""
                else -> pageStr
            }
            binding.footerRightText.text = if (fMode == 3) "" else pctStr
            binding.pageSeekBar.max = (total - 1).coerceAtLeast(0)
            binding.pageSeekBar.progress = currentPageIndex
        } else {
            val chapterTitle = chapters.getOrNull(currentChapterIndex)?.title ?: currentBook.title
            val paginator = epubPaginator
            val totalBookPages = paginator?.totalBookPages() ?: currentChapterPageCount.coerceAtLeast(1)
            val globalPage = paginator?.toGlobalPageIndex(currentChapterIndex, currentPageIndex) ?: currentPageIndex
            val overallPct = (paginator?.progressPercent(currentChapterIndex, currentPageIndex)
                ?: (((globalPage + 1).toFloat() / totalBookPages) * 100f))
                .roundToInt().coerceIn(0, 100)
            val pctStr = if (LocaleHelper.isEnglish(this)) "$overallPct%" else "%$overallPct"

            val chapRemainingWords = paginator?.remainingWordsInChapter(currentChapterIndex, currentPageIndex)
                ?: (((currentChapterPageCount - currentPageIndex - 1).coerceAtLeast(0).toFloat() /
                    currentChapterPageCount.coerceAtLeast(1)) * chapterWordCount).roundToInt()
            val bookRemainingWords = paginator?.remainingWordsInBook(currentChapterIndex, currentPageIndex)
                ?: chapRemainingWords
            val chapMinsLeft = (chapRemainingWords / 210f).roundToInt().coerceAtLeast(if (chapRemainingWords > 0) 1 else 0)
            val bookMinsLeft = (bookRemainingWords / 210f).roundToInt().coerceAtLeast(if (bookRemainingWords > 0) 1 else 0)

            val pageStr = tr(
                "Sayfa ${globalPage + 1} / $totalBookPages",
                "Page ${globalPage + 1} of $totalBookPages"
            )
            binding.hudChapterTitle.text = chapterTitle
            binding.hudPageInfo.text = tr(
                "$pageStr | Kitapta $bookMinsLeft dk kaldı | $pctStr",
                "$pageStr | $bookMinsLeft mins left in book | $pctStr"
            )
            binding.pageSeekBar.max = (totalBookPages - 1).coerceAtLeast(0)
            binding.pageSeekBar.progress = globalPage

            binding.footerLeftText.text = when (fMode) {
                1 -> tr("Bölümde kalan: $chapMinsLeft dk", "$chapMinsLeft mins left in chapter")
                2 -> tr("Kitapta kalan: $bookMinsLeft dk", "$bookMinsLeft mins left in book")
                3 -> ""
                else -> pageStr
            }
            binding.footerRightText.text = if (fMode == 3) "" else pctStr
        }
    }

    private fun saveCurrentProgress() {
        val currentBook = book ?: return
        if (!hasValidBookLayout) return
        val progress: Float
        val total: Int
        val isAtBookEnd: Boolean
        if (currentBook.format == BookFormat.PDF) {
            if (pdfPageCount <= 0) return
            total = pdfPageCount
            progress = ((currentPageIndex + 1).toFloat() / total) * 100f
            isAtBookEnd = currentPageIndex >= pdfPageCount - 1
        } else {
            val paginator = epubPaginator ?: return
            total = paginator.totalBookPages()
            progress = paginator.progressPercent(currentChapterIndex, currentPageIndex)
            isAtBookEnd = chapters.isNotEmpty() &&
                currentChapterIndex == chapters.lastIndex &&
                currentPageIndex >= currentChapterPageCount - 1
        }
        val clamped = progress.coerceIn(0f, 100f)
        db.updateReadingProgress(
            bookId = currentBook.id,
            chapterIndex = currentChapterIndex,
            pageIndex = currentPageIndex,
            totalPages = total,
            progress = clamped,
            markFinished = isAtBookEnd
        )
        book = currentBook.copy(
            currentChapter = currentChapterIndex,
            currentPage = currentPageIndex,
            totalPages = total,
            progress = clamped,
            isFinished = currentBook.isFinished || isAtBookEnd
        )
    }

    // --- Highlights, Notes, Dictionary, X-Ray, Quote Share ---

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

    private fun showDictionaryAndTranslationCard(rawText: String, preferredLangPair: String? = null) {
        val query = rawText.trim()
        if (query.isEmpty()) return
        val currentBook = book
        Toast.makeText(this, "Sözlük ve çeviri aranıyor…", Toast.LENGTH_SHORT).show()

        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                DictionaryClient.lookupWordOrPhrase(query, preferredLangPair)
            }
            val dirLabel = if (res.langPair == "tr|en") "TR → EN" else "EN → TR"
            val flipPair = if (res.langPair == "tr|en") "en|tr" else "tr|en"
            val flipLabel = if (res.langPair == "tr|en") "EN → TR" else "TR → EN"
            val msg = buildString {
                if (res.translation.isNotBlank()) {
                    append("Çeviri ($dirLabel):\n").append(res.translation).append("\n\n")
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
                .setNeutralButton(flipLabel) { _, _ ->
                    showDictionaryAndTranslationCard(query, flipPair)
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
                val results = mutableListOf<SearchMatch>()
                var totalCount = 0
                val lowerT = term.lowercase()

                when (currentBook.format) {
                    BookFormat.PDF -> {
                        val doc = synchronized(pdfDocLock) { pdfDocument }
                            ?: return@withContext 0 to emptyList<SearchMatch>()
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
                                results.add(SearchMatch(p, 0, "Sayfa ${p + 1} ($pageHits kez): …$firstSnippet…"))
                            }
                        }
                    }
                    BookFormat.TXT -> {
                        val plain = (txtHtmlCache ?: "")
                            .replace(Regex("<style[^>]*>[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), " ")
                            .replace(Regex("<script[^>]*>[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), " ")
                            .replace(Regex("<[^>]+>"), " ")
                            .replace(Regex("\\s+"), " ")
                            .trim()
                        val lowerPlain = plain.lowercase()
                        var idx = lowerPlain.indexOf(lowerT)
                        var occ = 0
                        while (idx >= 0) {
                            totalCount++
                            if (results.size < 25) {
                                val s = (idx - 30).coerceAtLeast(0)
                                val e = (idx + term.length + 45).coerceAtMost(plain.length)
                                results.add(SearchMatch(0, occ, "…${plain.substring(s, e).trim()}…"))
                            }
                            occ++
                            idx = lowerPlain.indexOf(lowerT, idx + term.length)
                        }
                    }
                    BookFormat.EPUB -> {
                        val dir = epubDir ?: return@withContext 0 to emptyList<SearchMatch>()
                        for (chap in chapters) {
                            val f = File(dir, chap.href)
                            if (!f.exists()) continue
                            val plain = f.readText(Charsets.UTF_8)
                                .replace(Regex("<style[^>]*>[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), " ")
                                .replace(Regex("<script[^>]*>[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), " ")
                                .replace(Regex("<[^>]+>"), " ")
                                .replace(Regex("\\s+"), " ")
                                .trim()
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
                                results.add(SearchMatch(chap.index, 0, "${chap.title} ($chapHits kez): …$firstSnippet…"))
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
                    .setItems(items.map { it.label }.toTypedArray()) { _, which ->
                        val hit = items[which]
                        when (currentBook.format) {
                            BookFormat.PDF -> goToPdfPage(hit.chapterOrPage)
                            BookFormat.TXT -> jumpToSearchMatchInWebView(term, hit.occurrenceInUnit)
                            BookFormat.EPUB -> {
                                if (hit.chapterOrPage == currentChapterIndex) {
                                    jumpToSearchMatchInWebView(term, hit.occurrenceInUnit)
                                } else {
                                    pendingSearchJump = term to hit.occurrenceInUnit
                                    currentPageIndex = 0
                                    pendingGoToLastPage = false
                                    loadEpubChapter(hit.chapterOrPage)
                                }
                            }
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

    private fun showAboutBookDialog() {
        val currentBook = book ?: return
        val file = File(currentBook.filePath)
        val sizeMb = if (file.exists()) String.format("%.2f MB", file.length() / (1024.0 * 1024.0)) else "-"
        val hlCount = db.getHighlights(currentBook.id).size
        val bmCount = db.getBookmarks(currentBook.id).size

        val info = buildString {
            append(tr("Başlık: ", "Title: ")).append(currentBook.title).append("\n")
            append(tr("Yazar: ", "Author: ")).append(currentBook.author).append("\n")
            append("Format: ").append(currentBook.format.label).append(" ($sizeMb)\n")
            append(tr("İlerleme: %", "Progress: ")).append(currentBook.progress.toInt())
                .append(if (LocaleHelper.isEnglish(this@ReaderActivity)) "%\n" else "\n")
            if (currentBook.format == BookFormat.PDF) {
                append(tr("Toplam Sayfa: ", "Total Pages: ")).append(pdfPageCount).append("\n")
            } else {
                val estPages = epubPaginator?.totalBookPages() ?: currentChapterPageCount
                append(tr("Toplam Sayfa: ", "Total Pages: ")).append(estPages).append("\n")
                append(tr("Toplam Bölüm: ", "Total Chapters: ")).append(chapters.size).append("\n")
            }
            append(tr("Vurgu ve Notlar: ", "Highlights & Notes: ")).append(hlCount).append("\n")
            append(tr("Yer İmleri: ", "Bookmarks: ")).append(bmCount)
        }
        AlertDialog.Builder(this)
            .setTitle(tr("Bu Kitap Hakkında", "About This Book"))
            .setMessage(info)
            .setPositiveButton(tr("Tamam", "OK"), null)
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

    private fun applyChapterHighlightsToWebView(clearIfEmpty: Boolean = true) {
        val currentBook = book ?: return
        if (currentBook.format == BookFormat.PDF) return
        val list = db.getHighlightsForChapter(currentBook.id, currentChapterIndex)
        if (list.isEmpty() && !clearIfEmpty) return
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
        toggleHud(false)
        val input = EditText(this).apply {
            hint = tr("Kitapta aranacak kelime…", "Search word or phrase in book…")
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle(tr("Kitap İçi Arama", "Search in Book"))
            .setView(input)
            .setPositiveButton(tr("Ara", "Search")) { _, _ ->
                val q = input.text.toString().trim()
                if (q.length >= 2) performInBookSearch(q)
            }
            .setNegativeButton(tr("İptal", "Cancel"), null)
            .show()
    }

    private data class SearchMatch(
        val chapterOrPage: Int,
        val occurrenceInUnit: Int,
        val label: String
    )

    private data class SearchBatch(
        val matches: List<SearchMatch>,
        val nextPdfStartPage: Int?
    )

    private fun jumpToSearchMatchInWebView(
        query: String,
        occurrenceIdx: Int,
        expectedSeq: Long = webDocLoadSeq
    ) {
        if (book?.format == BookFormat.PDF || expectedSeq != webDocLoadSeq) return
        val qLiteral = JSONObject.quote(query)
        binding.readerWebView.evaluateJavascript("window.__prJumpToSearchMatch($qLiteral, $occurrenceIdx)") { res ->
            if (expectedSeq != webDocLoadSeq || book?.format == BookFormat.PDF) return@evaluateJavascript
            val jumpedPage = res?.trim('"')?.toIntOrNull()
            if (jumpedPage != null && jumpedPage >= 0) {
                currentPageIndex = jumpedPage.coerceIn(0, (currentChapterPageCount - 1).coerceAtLeast(0))
            }
            updateHudInfo()
            updateBookmarkIcon()
            saveCurrentProgress()
        }
    }

    private fun performInBookSearch(query: String, pdfStartPage: Int = 0) {
        val currentBook = book ?: return
        inBookSearchJob?.cancel()
        Toast.makeText(this, tr("Aranıyor…", "Searching…"), Toast.LENGTH_SHORT).show()
        inBookSearchJob = lifecycleScope.launch {
            val batch = withContext(Dispatchers.IO) {
                val results = mutableListOf<SearchMatch>()
                var nextStart: Int? = null
                val lowerQ = query.lowercase()
                val step = query.length.coerceAtLeast(1)
                when (currentBook.format) {
                    BookFormat.PDF -> {
                        val doc = synchronized(pdfDocLock) { pdfDocument }
                            ?: return@withContext SearchBatch(emptyList(), null)
                        val startP = pdfStartPage.coerceIn(0, pdfPageCount)
                        for (p in startP until pdfPageCount) {
                            val plain = synchronized(pdfDocLock) {
                                PdfTextExtractor.extractPagePlainText(doc, p)
                            }.replace(Regex("\\s+"), " ")
                            val idx = plain.lowercase().indexOf(lowerQ)
                            if (idx >= 0) {
                                val start = (idx - 25).coerceAtLeast(0)
                                val end = (idx + query.length + 45).coerceAtMost(plain.length)
                                results.add(SearchMatch(p, 0, "Sayfa ${p + 1}: …${plain.substring(start, end).trim()}…"))
                            }
                            if (results.size >= 50) {
                                if (p < pdfPageCount - 1) nextStart = p + 1
                                break
                            }
                        }
                    }
                    BookFormat.TXT -> {
                        val plain = (txtHtmlCache ?: "")
                            .replace(Regex("<style[^>]*>[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), " ")
                            .replace(Regex("<script[^>]*>[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), " ")
                            .replace(Regex("<[^>]+>"), " ")
                            .replace(Regex("\\s+"), " ")
                            .trim()
                        val lowerPlain = plain.lowercase()
                        var idx = lowerPlain.indexOf(lowerQ)
                        var occ = 0
                        while (idx >= 0 && results.size < 100) {
                            val start = (idx - 30).coerceAtLeast(0)
                            val end = (idx + query.length + 50).coerceAtMost(plain.length)
                            results.add(SearchMatch(0, occ, "…${plain.substring(start, end).trim()}…"))
                            occ++
                            idx = lowerPlain.indexOf(lowerQ, idx + step)
                        }
                    }
                    BookFormat.EPUB -> {
                        val dir = epubDir ?: return@withContext SearchBatch(emptyList(), null)
                        for (chap in chapters) {
                            val f = File(dir, chap.href)
                            if (!f.exists()) continue
                            val plain = f.readText(Charsets.UTF_8)
                                .replace(Regex("<style[^>]*>[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), " ")
                                .replace(Regex("<script[^>]*>[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), " ")
                                .replace(Regex("<[^>]+>"), " ")
                                .replace(Regex("\\s+"), " ")
                                .trim()
                            val lowerPlain = plain.lowercase()
                            var idx = lowerPlain.indexOf(lowerQ)
                            var chapOcc = 0
                            while (idx >= 0 && results.size < 100) {
                                val start = (idx - 25).coerceAtLeast(0)
                                val end = (idx + query.length + 45).coerceAtMost(plain.length)
                                results.add(
                                    SearchMatch(
                                        chap.index,
                                        chapOcc,
                                        "${chap.title}: …${plain.substring(start, end).trim()}…"
                                    )
                                )
                                chapOcc++
                                idx = lowerPlain.indexOf(lowerQ, idx + step)
                            }
                            if (results.size >= 100) break
                        }
                    }
                }
                SearchBatch(results, nextStart)
            }
            val matches = batch.matches
            val nextPdfStart = batch.nextPdfStartPage
            if (matches.isEmpty() && nextPdfStart == null) {
                Toast.makeText(this@ReaderActivity, "\"$query\" bulunamadı", Toast.LENGTH_SHORT).show()
            } else {
                val labelList = matches.map { it.label }.toMutableList()
                if (nextPdfStart != null) {
                    labelList.add(
                        tr(
                            "Daha fazla sonuç ara (Sayfa ${nextPdfStart + 1}+)…",
                            "Search more results (Page ${nextPdfStart + 1}+)…"
                        )
                    )
                }
                val title = if (nextPdfStart != null) {
                    "${matches.size}+ ${tr("sonuç bulundu", "results found")}"
                } else {
                    "${matches.size} ${tr("sonuç bulundu", "results found")}"
                }
                AlertDialog.Builder(this@ReaderActivity)
                    .setTitle(title)
                    .setItems(labelList.toTypedArray()) { _, which ->
                        if (nextPdfStart != null && which == matches.size) {
                            performInBookSearch(query, pdfStartPage = nextPdfStart)
                            return@setItems
                        }
                        val hit = matches[which]
                        when (currentBook.format) {
                            BookFormat.PDF -> goToPdfPage(hit.chapterOrPage)
                            BookFormat.TXT -> jumpToSearchMatchInWebView(query, hit.occurrenceInUnit)
                            BookFormat.EPUB -> {
                                if (hit.chapterOrPage == currentChapterIndex) {
                                    jumpToSearchMatchInWebView(query, hit.occurrenceInUnit)
                                } else {
                                    pendingSearchJump = query to hit.occurrenceInUnit
                                    currentPageIndex = 0
                                    pendingGoToLastPage = false
                                    loadEpubChapter(hit.chapterOrPage)
                                }
                            }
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
            Toast.makeText(this, tr("Yer imi kaldırıldı", "Bookmark removed"), Toast.LENGTH_SHORT).show()
        } else {
            val label = if (currentBook.format == BookFormat.PDF) {
                "${tr("Sayfa", "Page")} ${currentPageIndex + 1}"
            } else {
                val chap = chapters.getOrNull(currentChapterIndex)?.title ?: "Bölüm ${currentChapterIndex + 1}"
                val globalPageNum = (epubPaginator?.toGlobalPageIndex(currentChapterIndex, currentPageIndex)
                    ?: currentPageIndex) + 1
                "$chap · ${tr("Sayfa", "Page")} $globalPageNum"
            }
            db.addBookmark(
                Bookmark(
                    bookId = currentBook.id,
                    chapterIndex = currentChapterIndex,
                    pageIndex = currentPageIndex,
                    label = label
                )
            )
            Toast.makeText(this, tr("Yer imi eklendi", "Bookmark added"), Toast.LENGTH_SHORT).show()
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

    // --- Aa Themes, Custom Fonts & Display Settings ---

    private fun showLoadPresetDialog() {
        val presets = ReaderSettings.loadPresets(this)
        val labels = presets.map { "${it.name} (${ReaderSettings.fontDisplayName(it.fontFamily, it.customFontPath)} · ${it.fontSizeSp}px)" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(tr("Kayıtlı Temaları Yönet", "Manage Saved Themes"))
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
            .setNeutralButton(tr("Tema Sil", "Delete Theme")) { _, _ ->
                if (presets.isEmpty()) return@setNeutralButton
                val names = presets.map { it.name }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle(tr("Silinecek Tema", "Delete Theme"))
                    .setItems(names) { _, idx ->
                        ReaderSettings.deletePreset(this, presets[idx].name)
                        Toast.makeText(this, tr("Tema silindi", "Theme deleted"), Toast.LENGTH_SHORT).show()
                    }
                    .show()
            }
            .setNegativeButton(tr("Kapat", "Close"), null)
            .show()
    }

    private fun showSavePresetDialog() {
        val input = EditText(this).apply {
            hint = tr("Tema adı (ör. Akşam Okuması)", "Theme name (e.g. Evening Reading)")
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle(tr("Mevcut Ayarları Kaydet", "Save Current Settings"))
            .setView(input)
            .setPositiveButton(tr("Kaydet", "Save")) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    ReaderSettings.savePreset(this, name, settings)
                    Toast.makeText(this, "\"$name\" kaydedildi", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(tr("İptal", "Cancel"), null)
            .show()
    }

    private fun reloadActiveBookSurface() {
        if (book?.format == BookFormat.EPUB) {
            loadEpubChapter(currentChapterIndex)
        } else if (book?.format == BookFormat.TXT) {
            book?.let { openTxt(it) }
        }
    }

    private fun updateSettings(
        reloadSurface: Boolean = true,
        transform: ReaderSettings.() -> ReaderSettings
    ) {
        settings = settings.transform()
        ReaderSettings.save(this, settings)
        refreshSettingsUi()
        applyThemeToChrome()
        if (reloadSurface) {
            if (book?.format != BookFormat.PDF && hasValidBookLayout && currentChapterPageCount > 1) {
                pendingPreserveRatio = currentPageIndex.toFloat() / currentChapterPageCount.toFloat()
            }
            epubPaginator?.resetMeasurements(settings.fontSizeSp, settings.lineHeight, settings.marginPx)
            reloadActiveBookSurface()
        }
    }

    private fun styleLayoutBox(view: View, selected: Boolean) {
        view.setBackgroundResource(
            if (selected) R.drawable.bg_kindle_layout_box_selected else R.drawable.bg_kindle_layout_box_unselected
        )
    }

    private fun styleThemeName(view: TextView, name: String, active: Boolean) {
        if (!active) {
            view.text = name
            return
        }
        val text = SpannableString("$name\n${tr("Geçerli tema", "Current theme")}")
        val start = name.length + 1
        text.setSpan(RelativeSizeSpan(0.8f), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(StyleSpan(Typeface.ITALIC), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        view.text = text
    }

    private fun setKindleSwitch(view: View, checked: Boolean) {
        view.setBackgroundResource(if (checked) R.drawable.bg_kindle_switch_on else R.drawable.bg_kindle_switch_off)
    }

    private fun refreshSettingsUi() {
        // 1. Themes Tab selection boxes (Photo #9)
        val isCompact = settings.fontFamily == ReaderSettings.FONT_SERIF && settings.fontSizeSp == 17 && settings.marginPx == 16
        val isStandard = settings.fontFamily == ReaderSettings.FONT_SERIF && settings.fontSizeSp == 20 && settings.marginPx == 28 && settings.lineHeight == 1.6f && settings.fontWeight == 400
        val isLarge = settings.fontFamily == ReaderSettings.FONT_SERIF && settings.fontSizeSp == 26 && settings.marginPx == 36
        val isCustom = !isCompact && !isStandard && !isLarge

        styleLayoutBox(binding.themeBoxCustom, isCustom)
        styleLayoutBox(binding.themeBoxCompact, isCompact)
        styleLayoutBox(binding.themeBoxStandard, isStandard)
        styleLayoutBox(binding.themeBoxLarge, isLarge)
        styleThemeName(binding.themeNameCustom, tr("Özel", "Custom"), isCustom)
        styleThemeName(binding.themeNameCompact, tr("Sıkışık", "Compact"), isCompact)
        styleThemeName(binding.themeNameStandard, tr("Standart", "Standard"), isStandard)
        styleThemeName(binding.themeNameLarge, tr("Büyük", "Large"), isLarge)

        // 2. Font Tab
        val activeFontLabel = ReaderSettings.fontDisplayName(settings.fontFamily, settings.customFontPath)
        binding.txtActiveFontName.text = "$activeFontLabel  ›"

        val boldIdx = boldWeights.indexOf(settings.fontWeight).let { if (it < 0) 0 else it }
        binding.seekFontBold.progress = boldIdx
        binding.txtBoldLevel.text = "$boldIdx"

        val sizeIdx = fontSizes.indexOfFirst { it >= settings.fontSizeSp }.let { if (it < 0) 3 else it }
        binding.seekFontSize.progress = sizeIdx
        binding.txtFontSizeValue.text = "${settings.fontSizeSp}"

        // 3. Layout Tab (Photo #7)
        styleLayoutBox(binding.boxOrientPortrait, settings.orientation != ReaderSettings.ORIENT_LANDSCAPE)
        styleLayoutBox(binding.boxOrientLandscape, settings.orientation == ReaderSettings.ORIENT_LANDSCAPE)

        styleLayoutBox(binding.boxMarginNarrow, settings.marginPx <= 18)
        styleLayoutBox(binding.boxMarginMedium, settings.marginPx in 19..34)
        styleLayoutBox(binding.boxMarginWide, settings.marginPx >= 35)

        styleLayoutBox(binding.boxAlignJustify, settings.textAlign == ReaderSettings.ALIGN_JUSTIFY)
        styleLayoutBox(binding.boxAlignLeft, settings.textAlign == ReaderSettings.ALIGN_LEFT)

        styleLayoutBox(binding.boxSpacingTight, settings.lineHeight < 1.45f)
        styleLayoutBox(binding.boxSpacingNormal, settings.lineHeight in 1.45f..1.78f)
        styleLayoutBox(binding.boxSpacingWide, settings.lineHeight > 1.78f)

        val isPdf = book?.format == BookFormat.PDF
        binding.rowPdfModeInLayout.visibility = if (isPdf) View.VISIBLE else View.GONE
        setKindleSwitch(binding.switchReaderPdfScroll, isPdfScrollMode)

        // 4. More Tab (Photos #4 & #5)
        val progLabel = when (settings.footerProgressMode) {
            1 -> tr("Bölümde kalan süre  ›", "Time left in chapter  ›")
            2 -> tr("Kitapta kalan süre  ›", "Time left in book  ›")
            3 -> tr("Gizli  ›", "None  ›")
            else -> tr("Kitaptaki sayfa  ›", "Page in book  ›")
        }
        binding.valAaReadingProgress.text = progLabel
        setKindleSwitch(binding.switchAaClock, settings.showClock)
        setKindleSwitch(binding.switchAaAnnotationMenu, settings.autoAnnotationMenu)

        val surfaceLabel = when (settings.theme) {
            ReaderSettings.THEME_WARM -> tr("Sıcak kâğıt  ›", "Warm  ›")
            ReaderSettings.THEME_DARK -> tr("Koyu (Gece)  ›", "Dark  ›")
            else -> tr("Beyaz  ›", "Light  ›")
        }
        binding.valAaSurfaceTheme.text = surfaceLabel

        val refLabel = when (settings.pageRefreshEvery) {
            1 -> tr("Her sayfa  ›", "Every page  ›")
            5 -> tr("5 sayfa  ›", "Every 5 pages  ›")
            else -> tr("Kapalı  ›", "Off  ›")
        }
        binding.valAaPageRefresh.text = refLabel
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

    internal fun injectKindleStyleAndPagination(rawHtml: String, docSeq: Long = 0L): String {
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
            <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no"/>
            <style id="paper-reader-style">
                $fontFaceRule
                *, *::before, *::after {
                    box-sizing: border-box !important;
                }
                html {
                    margin: 0 !important;
                    padding: 0 !important;
                    width: 100% !important;
                    height: 100% !important;
                    overflow: hidden !important;
                    background-color: $bgHex !important;
                }
                body {
                    margin: 0 !important;
                    padding: ${margin}px ${margin}px !important;
                    width: 100vw !important;
                    height: 100vh !important;
                    max-width: none !important;
                    overflow: hidden !important;
                    background-color: $bgHex !important;
                    color: $fgHex !important;
                    font-family: $cssFontFamily !important;
                    font-size: ${settings.fontSizeSp}px !important;
                    font-weight: ${settings.fontWeight} !important;
                    line-height: ${settings.lineHeight} !important;
                    text-align: ${settings.textAlign} !important;
                    column-width: calc(100vw - ${margin * 2}px) !important;
                    -webkit-column-width: calc(100vw - ${margin * 2}px) !important;
                    column-gap: ${margin * 2}px !important;
                    -webkit-column-gap: ${margin * 2}px !important;
                    column-fill: auto !important;
                    overflow-wrap: break-word !important;
                    word-wrap: break-word !important;
                }
                p, div, span, li, blockquote, section, article, aside, table, pre, figure {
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
                    max-height: calc(100vh - ${margin * 2 + 16}px) !important;
                    height: auto !important;
                    object-fit: contain !important;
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
                window.__prDocSeq = $docSeq;
                window.__prMarginPx = $margin;
                window.__prPageWidth = 1;
                window.__prPageCount = 1;
                window.__prCurrentPage = 0;
                window.__prLastLayoutW = 0;
                window.__prLastLayoutH = 0;

                window.__prRelayout = function() {
                    var body = document.body;
                    if (!body) return 1;
                    var oldGuard = document.getElementById('__pr_tail_guard');
                    if (oldGuard && oldGuard.parentNode) {
                        oldGuard.parentNode.removeChild(oldGuard);
                    }

                    var W = Math.floor(document.documentElement.clientWidth || window.innerWidth || 1);
                    var H = Math.floor(document.documentElement.clientHeight || window.innerHeight || 1);
                    if (W < 1) W = 1;
                    if (H < 1) H = 1;
                    var m = Math.min(window.__prMarginPx || 0, Math.floor(W / 4));
                    var colW = Math.max(1, W - 2 * m);

                    body.style.setProperty('width', W + 'px', 'important');
                    body.style.setProperty('height', H + 'px', 'important');
                    body.style.setProperty('padding', m + 'px ' + m + 'px', 'important');
                    body.style.setProperty('column-width', colW + 'px', 'important');
                    body.style.setProperty('-webkit-column-width', colW + 'px', 'important');
                    body.style.setProperty('column-gap', (2 * m) + 'px', 'important');
                    body.style.setProperty('-webkit-column-gap', (2 * m) + 'px', 'important');

                    var sw = body.scrollWidth || W;
                    var pages = Math.max(1, Math.ceil((sw - 2) / W));

                    // Older Android/HarmonyOS WebViews may omit trailing padding-right from scrollWidth;
                    // append an invisible column-break guard so the final page stays aligned.
                    if (pages > 1 && sw < pages * W) {
                        var guard = document.createElement('div');
                        guard.id = '__pr_tail_guard';
                        guard.style.cssText = 'break-before:column;-webkit-column-break-before:always;width:1px;height:1px;opacity:0;pointer-events:none;';
                        body.appendChild(guard);
                    }

                    window.__prPageWidth = W;
                    window.__prPageCount = pages;
                    window.__prLastLayoutW = W;
                    window.__prLastLayoutH = H;
                    return pages;
                };
                window.__prGetPageCount = function() {
                    return window.__prRelayout();
                };
                window.__prGoToPage = function(p) {
                    var pages = window.__prPageCount || 1;
                    var target = Math.max(0, Math.min(p, pages - 1));
                    window.__prCurrentPage = target;
                    var W = window.__prPageWidth || Math.floor(document.documentElement.clientWidth || window.innerWidth || 1);
                    if (document.body) {
                        document.body.scrollLeft = target * W;
                        document.body.scrollTop = 0;
                    }
                    window.scrollTo(0, 0);
                };
                window.__prGetWordCount = function() {
                    var txt = (document.body && document.body.innerText) ? document.body.innerText.trim() : "";
                    return txt ? txt.split(/\s+/).length : 0;
                };
                window.__prNotifyLayout = function(force) {
                    var W = Math.floor(document.documentElement.clientWidth || window.innerWidth || 1);
                    var H = Math.floor(document.documentElement.clientHeight || window.innerHeight || 1);
                    if (!force && W === window.__prLastLayoutW && H === window.__prLastLayoutH) return;
                    var pages = window.__prRelayout();
                    var words = window.__prGetWordCount();
                    if (window.PaperReaderBridge && window.PaperReaderBridge.onLayoutMeasured) {
                        window.PaperReaderBridge.onLayoutMeasured(pages, words, window.__prDocSeq || 0);
                    }
                };
                var __prResizeTimer = null;
                window.addEventListener('resize', function() {
                    if (__prResizeTimer) clearTimeout(__prResizeTimer);
                    __prResizeTimer = setTimeout(function() {
                        window.__prNotifyLayout(false);
                    }, 120);
                });
                if (document.fonts && document.fonts.ready) {
                    document.fonts.ready.then(function() {
                        window.__prNotifyLayout(true);
                    });
                }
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
                            if (p.id === "__pr_tail_guard") return NodeFilter.FILTER_REJECT;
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
                window.__prJumpToSearchMatch = function(query, occurrenceIdx) {
                    try {
                        var pages = window.__prRelayout();
                        var needleRaw = (query || "").trim();
                        var needle = window.__prCompactStr(needleRaw);
                        if (!needle) return -1;
                        var tm = window.__prBuildCompactMap();
                        var hay = tm.compact;
                        function findOcc(hStr, nStr, occ) {
                            var from = 0;
                            var last = -1;
                            for (var i = 0; i <= occ; i++) {
                                var idx = hStr.indexOf(nStr, from);
                                if (idx < 0) return -1;
                                last = idx;
                                from = idx + Math.max(1, nStr.length);
                            }
                            return last;
                        }
                        var targetOcc = Math.max(0, occurrenceIdx || 0);
                        var found = -1;
                        var lHay = hay.toLowerCase();
                        var lNeedle = needle.toLowerCase();
                        if (lHay.length === hay.length && lNeedle.length === needle.length) {
                            found = findOcc(lHay, lNeedle, targetOcc);
                        }
                        if (found < 0) {
                            var trHay = hay.toLocaleLowerCase('tr-TR');
                            var trNeedle = needle.toLocaleLowerCase('tr-TR');
                            if (trHay.length === hay.length && trNeedle.length === needle.length) {
                                found = findOcc(trHay, trNeedle, targetOcc);
                            }
                        }
                        if (found < 0) found = findOcc(hay, needle, targetOcc);
                        if (found < 0) return -1;
                        var startEntry = tm.map[found];
                        var endEntry = tm.map[Math.min(tm.map.length - 1, found + needle.length - 1)];
                        if (!startEntry || !endEntry) return -1;
                        var startNode = tm.nodes[startEntry.nIdx];
                        var endNode = tm.nodes[endEntry.nIdx];
                        if (!startNode || !endNode) return -1;
                        var range = document.createRange();
                        range.setStart(startNode, Math.min(startEntry.off, (startNode.nodeValue || "").length));
                        range.setEnd(endNode, Math.min(endEntry.off + 1, (endNode.nodeValue || "").length));
                        var rects = range.getClientRects();
                        var rect = (rects && rects.length > 0) ? rects[0] : range.getBoundingClientRect();
                        var W = window.__prPageWidth || Math.floor(document.documentElement.clientWidth || window.innerWidth || 1);
                        var bodyScroll = document.body ? document.body.scrollLeft : 0;
                        var absLeft = rect.left + bodyScroll;
                        var targetPage = Math.max(0, Math.min(pages - 1, Math.floor(absLeft / W)));
                        window.__prGoToPage(targetPage);
                        return targetPage;
                    } catch (e) {
                        return -1;
                    }
                };
            </script>
        """.trimIndent()

        return insertStyleBlockLiterally(stripExistingViewportMeta(rawHtml), injection)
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

        override fun onViewRecycled(holder: PageVH) {
            holder.cancelBind()
            super.onViewRecycled(holder)
        }

        inner class PageVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val pageImage: ImageView = itemView.findViewById(R.id.scrollPdfPageImage)
            private val textOverlay: PdfTextSelectionOverlayView = itemView.findViewById(R.id.scrollPdfTextOverlay)
            private val inkOverlay: PdfInkOverlayView = itemView.findViewById(R.id.scrollPdfInkOverlay)
            private val pageLabel: TextView = itemView.findViewById(R.id.scrollPdfPageLabel)
            private var boundPageIndex: Int = -1
            private var bindToken: Long = 0L
            private var wordsAppliedForPage: Int = -1
            private var bindJob: Job? = null

            init {
                bindPdfOverlayCallbacks(
                    overlay = textOverlay,
                    pageIdxProvider = { boundPageIndex },
                    singlePageMode = false
                )
                inkOverlay.onStrokesChanged = { bId, pIdx, updated ->
                    lastEditedInkOverlay = inkOverlay
                    lastEditedInkPageIndex = pIdx
                    enqueueInkStrokeSave(bId, pIdx, updated)
                }
            }

            fun cancelBind() {
                bindToken++
                bindJob?.cancel()
                bindJob = null
                boundPageIndex = -1
                wordsAppliedForPage = -1
                inkOverlay.prepareForPageLoad(0L, -1)
            }

            fun inkOverlayView(): PdfInkOverlayView = inkOverlay

            fun syncInkState(enabled: Boolean, tool: PdfInkOverlayView.ActiveTool) {
                inkOverlay.stylusModeEnabled = enabled
                inkOverlay.activeTool = tool
            }

            fun refreshWordsAsync() {
                val pIdx = boundPageIndex
                if (pIdx < 0 || wordsAppliedForPage == pIdx) return
                val token = bindToken
                lifecycleScope.launch {
                    val (extracted, savedHls) = withContext(Dispatchers.IO) {
                        getOrExtractPdfWordsSync(pIdx) to db.getHighlightsForPage(pdfBook.id, pIdx)
                    }
                    if (token == bindToken && boundPageIndex == pIdx && !isPdfClosed) {
                        textOverlay.setPageData(extracted, savedHls)
                        wordsAppliedForPage = pIdx
                    }
                }
            }

            fun bind(pageIdx: Int) {
                bindJob?.cancel()
                val token = ++bindToken
                boundPageIndex = pageIdx
                wordsAppliedForPage = -1
                pageLabel.text = tr("Sayfa ${pageIdx + 1} / $pdfPageCount", "Page ${pageIdx + 1} / $pdfPageCount")
                inkOverlay.prepareForPageLoad(pdfBook.id, pageIdx)
                inkOverlay.stylusModeEnabled = isStylusModeActive
                inkOverlay.activeTool = activeInkTool

                val targetW = binding.pdfScrollRecyclerView.width.takeIf { it > 0 }?.coerceIn(720, 1600)
                    ?: resources.displayMetrics.widthPixels.coerceIn(720, 1600)
                val cachedBmp = pdfBitmapCache.get(pageIdx)?.takeIf { !it.isRecycled }
                if (cachedBmp != null) {
                    pageImage.minimumHeight = 0
                    pageImage.setImageBitmap(cachedBmp)
                    val aspect = cachedBmp.width.toFloat() / cachedBmp.height.toFloat().coerceAtLeast(1f)
                    textOverlay.pageAspectRatio = aspect
                    inkOverlay.pageAspectRatio = aspect
                } else {
                    val estAspect = synchronized(pdfPageAspectCache) { pdfPageAspectCache.get(pageIdx) }
                        ?: defaultPdfPageAspect
                    val estH = (targetW / estAspect.coerceAtLeast(0.3f)).toInt().coerceIn(300, 2400)
                    pageImage.setImageDrawable(null)
                    pageImage.minimumHeight = estH
                    textOverlay.pageAspectRatio = estAspect
                    inkOverlay.pageAspectRatio = estAspect
                    textOverlay.setPageData(emptyList(), emptyList())
                }

                bindJob = lifecycleScope.launch {
                    if (cachedBmp == null) {
                        val rendered = withContext(pdfRenderDispatcher) {
                            renderPdfBitmapSync(pageIdx, targetW)
                        }
                        if (token != bindToken || boundPageIndex != pageIdx || isPdfClosed) return@launch
                        if (rendered == null) return@launch
                        pageImage.minimumHeight = 0
                        pageImage.setImageBitmap(rendered.first)
                        textOverlay.pageAspectRatio = rendered.second
                        inkOverlay.pageAspectRatio = rendered.second
                    }

                    val (strokes, savedHls) = withContext(Dispatchers.IO) {
                        loadPdfStrokesWithPending(pdfBook.id, pageIdx) to db.getHighlightsForPage(pdfBook.id, pageIdx)
                    }
                    if (token != bindToken || boundPageIndex != pageIdx || isPdfClosed) return@launch
                    inkOverlay.bindPageStrokes(pdfBook.id, pageIdx, strokes)

                    val cachedWords = pdfWordCache.get(pageIdx)
                    if (cachedWords != null) {
                        textOverlay.setPageData(cachedWords, savedHls)
                        wordsAppliedForPage = pageIdx
                    } else {
                        textOverlay.setPageData(emptyList(), savedHls)
                        val hasDoc = synchronized(pdfDocLock) { pdfDocument != null }
                        if (hasDoc) {
                            val (extracted, freshHls) = withContext(Dispatchers.IO) {
                                getOrExtractPdfWordsSync(pageIdx) to db.getHighlightsForPage(pdfBook.id, pageIdx)
                            }
                            if (token == bindToken && boundPageIndex == pageIdx && !isPdfClosed) {
                                textOverlay.setPageData(extracted, freshHls)
                                wordsAppliedForPage = pageIdx
                            }
                        }
                    }

                    prefetchNextPdfPage(pageIdx + 1, targetW)
                }
            }
        }
    }

    inner class PaperReaderBridge {
        @JavascriptInterface
        fun onSelectionChanged(text: String) {
            runOnUiThread {
                if (isTouchscreenDisabled) return@runOnUiThread
                selectedText = text
                if (text.isNotBlank()) {
                    lastNonEmptySelectedText = text
                    if (settings.autoAnnotationMenu) {
                        binding.selectionBar.visibility = View.VISIBLE
                    }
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
                if (!isTouchscreenDisabled) showHighlightDetailsDialog(highlightId)
            }
        }

        @JavascriptInterface
        fun onLayoutMeasured(pageCount: Int, wordCount: Int, docSeq: Long) {
            runOnUiThread {
                if (book?.format == BookFormat.PDF || isFinishing || isDestroyed) return@runOnUiThread
                if (docSeq != webDocLoadSeq) return@runOnUiThread
                val safePages = pageCount.coerceAtLeast(1)
                if (safePages != currentChapterPageCount) {
                    onWebViewLayoutMeasured(safePages, wordCount.coerceAtLeast(0), preserveRatio = true, expectedSeq = docSeq)
                } else {
                    if (wordCount >= 0) chapterWordCount = wordCount
                    hasValidBookLayout = true
                    epubPaginator?.recordMeasuredChapter(currentChapterIndex, safePages, chapterWordCount)
                    binding.readerWebView.evaluateJavascript("window.__prGoToPage($currentPageIndex)", null)
                    updateHudInfo()
                }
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

    private enum class AaTab { THEMES, FONT, LAYOUT, MORE }

    companion object {
        const val EXTRA_BOOK_ID = "extra_book_id"
        const val EXTRA_FORCE_STYLUS_MODE = "extra_force_stylus_mode"
        private const val MAX_PDF_RENDER_HEIGHT = 2400
        private const val MAX_PDF_RENDER_PIXELS = 1600 * 2400

        private val VIEWPORT_META_REGEX = Regex(
            "<meta\\s+[^>]*name\\s*=\\s*[\"']viewport[\"'][^>]*>",
            RegexOption.IGNORE_CASE
        )

        internal fun computePdfRenderSize(pageWidth: Int, pageHeight: Int, maxWidthPx: Int): Pair<Int, Int> {
            val clampedW = maxWidthPx.coerceIn(720, 1600)
            if (pageWidth <= 0 || pageHeight <= 0) return clampedW to clampedW
            var w = clampedW.toDouble()
            var h = w * (pageHeight.toDouble() / pageWidth.toDouble())
            if (h > MAX_PDF_RENDER_HEIGHT.toDouble()) {
                val scale = MAX_PDF_RENDER_HEIGHT.toDouble() / h
                w *= scale
                h *= scale
            }
            val pixels = w * h
            if (pixels > MAX_PDF_RENDER_PIXELS.toDouble()) {
                val scale = kotlin.math.sqrt(MAX_PDF_RENDER_PIXELS.toDouble() / pixels)
                w *= scale
                h *= scale
            }
            return w.roundToInt().coerceAtLeast(1) to h.roundToInt().coerceAtLeast(1)
        }

        internal fun selectMostVisiblePage(
            visibleChildren: List<Triple<Int, Int, Int>>,
            viewportTop: Int,
            viewportBottom: Int
        ): Int {
            val viewportMid = (viewportTop + viewportBottom) * 0.5
            var bestPos = -1
            var bestOverlap = -1
            var bestDist = Double.MAX_VALUE
            for ((pos, top, bottom) in visibleChildren) {
                if (pos < 0) continue
                val overlap = (min(bottom, viewportBottom) - maxOf(top, viewportTop)).coerceAtLeast(0)
                val dist = abs(((top + bottom) * 0.5) - viewportMid)
                val isBetter = overlap > bestOverlap ||
                    (overlap == bestOverlap && dist < bestDist) ||
                    (overlap == bestOverlap && dist == bestDist && (bestPos < 0 || pos < bestPos))
                if (isBetter) {
                    bestPos = pos
                    bestOverlap = overlap
                    bestDist = dist
                }
            }
            return bestPos
        }

        internal fun stripExistingViewportMeta(rawHtml: String): String {
            return rawHtml.replace(VIEWPORT_META_REGEX, "")
        }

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
