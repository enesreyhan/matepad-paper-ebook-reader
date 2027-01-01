package com.paperreader.kindle.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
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
    private var chapterPlainSnippets: List<String> = emptyList()
    private var txtHtmlCache: String? = null

    private var currentChapterIndex = 0
    private var currentPageIndex = 0
    private var currentChapterPageCount = 1
    private var chapterWordCount = 0
    private var pendingGoToLastPage = false
    private var pageTurnCounter = 0

    // Kindle Page Flip origin (chapterIndex to pageIndex)
    private var pageFlipOrigin: Pair<Int, Int>? = null
    private var gridFlipWindowStart = 0

    // PDF state (rendering + selectable word coordinates)
    private var pdfPfd: ParcelFileDescriptor? = null
    private var pdfRenderer: PdfRenderer? = null
    private var pdfDocument: PDDocument? = null
    private val pdfDocLock = Any()
    private var pdfPageCount = 0
    private var currentPdfBitmap: Bitmap? = null
    private var isPdfScrollMode = true
    private val pdfBitmapCache = LruCache<Int, Bitmap>(6)
    private val pdfMiniThumbCache = LruCache<Int, Bitmap>(18)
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
                Toast.makeText(this, tr("\"${imported.name}\" fontu eklendi", "\"${imported.name}\" font added", "字体“${imported.name}”已添加"), Toast.LENGTH_SHORT).show()
                updateSettings {
                    copy(
                        fontFamily = ReaderSettings.FONT_CUSTOM,
                        customFontPath = imported.file.absolutePath
                    )
                }
                refreshFontFamilyList()
            } else {
                Toast.makeText(this, tr("Lütfen geçerli bir .ttf veya .otf dosyası seçin", "Please select a valid .ttf or .otf font file", "请选择有效的 .ttf 或 .otf 字体文件"), Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrapContext(newBase))
    }

    private fun tr(trText: String, enText: String, zhText: String? = null): String =
        LocaleHelper.t(this, trText, enText, zhText)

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

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val quickShade = binding.root.findViewById<View>(R.id.kindleQuickShadeOverlay)
                when {
                    quickShade.visibility == View.VISIBLE -> quickShade.visibility = View.GONE
                    binding.pageFlipGridOverlay.visibility == View.VISIBLE -> binding.pageFlipGridOverlay.visibility = View.GONE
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
                Toast.makeText(this, tr("Bu sayfada geri alınacak çizim yok", "No drawing to undo on this page", "本页没有可撤销的手写笔迹"), Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnInkClear.setOnClickListener {
            val targetOverlay = resolveTargetInkOverlay()
            if (targetOverlay == null || targetOverlay.getStrokes().isEmpty()) {
                Toast.makeText(this, tr("Bu sayfada silinecek çizim yok", "No drawing to erase on this page", "本页没有可擦除的手写笔迹"), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            AlertDialog.Builder(this)
                .setTitle(tr("Sayfa Çizimlerini Temizle", "Clear Page Drawings", "清除本页笔迹"))
                .setMessage(tr("Bu sayfadaki tüm kalem çizimleri silinsin mi? (Metin vurguları korunur)", "Delete all stylus strokes on this page? (Text highlights are kept)", "确定删除本页所有手写笔迹吗？（文字标注将保留）"))
                .setPositiveButton(tr("Temizle", "Clear", "清除")) { _, _ -> targetOverlay.clearPageStrokes() }
                .setNegativeButton(tr("İptal", "Cancel", "取消"), null)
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
                tr("Kalem modu açık: M-Pencil ile çizebilir, parmağınızla sayfa çevirip metin seçebilirsiniz.", "Stylus mode on: write with M-Pencil, turn pages and select text with your finger.", "手写笔模式已开启：用 M-Pencil 书写，用手指翻页和选择文字。"),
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
                    val w = boldWeights.getOrElse(progress) { 400 }
                    updateSettings { copy(fontWeight = w) }
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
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
                    updateSettings { copy(fontSizeSp = sz) }
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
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
            updateSettings { copy(footerProgressMode = next) }
            updateHudInfo()
        }
        binding.rowAaShowClock.setOnClickListener {
            updateSettings { copy(showClock = !showClock) }
            updateHudInfo()
        }
        binding.rowAaAnnotationMenu.setOnClickListener {
            updateSettings { copy(autoAnnotationMenu = !autoAnnotationMenu) }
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
            updateSettings { copy(pageRefreshEvery = next) }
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
        binding.btnCloseGridPageFlip.setOnClickListener { binding.pageFlipGridOverlay.visibility = View.GONE }
        binding.btnGridSwitchToSingle.setOnClickListener {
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
                    binding.txtGridScrubTitle.text = tr("Sayfa ${progress + 1}", "Page ${progress + 1}", "第 ${progress + 1} 页")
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
            tr("Cihaza Kaydet (Documents/ Klasörüne)", "Save to Device (Documents folder)", "保存到本机（Documents 文件夹）"),
            tr("Google Drive Klasörüne Yükle", "Upload to Google Drive Folder", "上传到 Google Drive 文件夹")
        )
        AlertDialog.Builder(this)
            .setTitle(tr("İşaretli PDF'i Dışa Aktar", "Export Annotated PDF", "导出批注 PDF"))
            .setItems(options) { _, which ->
                if (which == 0) {
                    exportAnnotatedPdfToDocuments(currentBook)
                } else {
                    startExportAnnotatedPdfToDrive(currentBook)
                }
            }
            .setNegativeButton(tr("İptal", "Cancel", "取消"), null)
            .show()
    }

    private fun exportAnnotatedPdfToDocuments(currentBook: Book) {
        Toast.makeText(this, tr("İşaretli PDF hazırlanıyor…", "Preparing annotated PDF…", "正在生成批注 PDF…"), Toast.LENGTH_SHORT).show()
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
                    Result.success(tr("Kaydedildi: $savedPath", "Saved: $savedPath", "已保存：$savedPath"))
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            Toast.makeText(
                this@ReaderActivity,
                res.getOrNull() ?: (res.exceptionOrNull()?.message ?: tr("Dışa aktarma hatası", "Export failed", "导出失败")),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun startExportAnnotatedPdfToDrive(currentBook: Book) {
        val auth = DriveAuthManager(this)
        if (!auth.isSignedIn() || !auth.hasDriveWriteScope()) {
            Toast.makeText(this, tr("Önce Google Drive ekranından yazma izniyle giriş yapın", "Sign in with write permission from the Google Drive screen first", "请先在 Google Drive 页面以写入权限登录"), Toast.LENGTH_LONG).show()
            startActivity(Intent(this, DriveActivity::class.java))
            return
        }
        pickDriveFolderForPdf(auth, currentBook, listOf(DriveFolder("root", tr("Drive Ana Klasör", "Drive Root Folder", "Drive 根目录"))))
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
                    val token = auth.getValidAccessToken() ?: throw IllegalStateException(tr("Oturum geçersiz", "Session expired", "登录状态已失效"))
                    Result.success(DriveApiClient.listFolders(token, currentFolder.id))
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            if (res.isFailure) {
                Toast.makeText(this@ReaderActivity, res.exceptionOrNull()?.message ?: tr("Klasörler alınamadı", "Could not load folders", "无法加载文件夹"), Toast.LENGTH_LONG).show()
                return@launch
            }
            val subfolders = res.getOrNull().orEmpty()
            val items = mutableListOf<String>()
            if (pathStack.size > 1) items.add(tr("⬆ Üst Klasör", "⬆ Up One Folder", "⬆ 上一级文件夹"))
            subfolders.forEach { items.add("📁 ${it.name}") }

            AlertDialog.Builder(this@ReaderActivity)
                .setTitle(tr("PDF Yükleme Klasörü: ${currentFolder.name}", "PDF Upload Folder: ${currentFolder.name}", "PDF 上传文件夹：${currentFolder.name}"))
                .setItems(items.toTypedArray()) { _, which ->
                    val hasUp = pathStack.size > 1
                    if (hasUp && which == 0) {
                        pickDriveFolderForPdf(auth, currentBook, pathStack.dropLast(1))
                    } else {
                        val idx = if (hasUp) which - 1 else which
                        pickDriveFolderForPdf(auth, currentBook, pathStack + subfolders[idx])
                    }
                }
                .setPositiveButton(tr("Bu Klasöre Yükle", "Upload to This Folder", "上传到此文件夹")) { _, _ ->
                    Toast.makeText(this@ReaderActivity, tr("İşaretli PDF Drive'a yükleniyor…", "Uploading annotated PDF to Drive…", "正在将批注 PDF 上传到 Drive…"), Toast.LENGTH_SHORT).show()
                    lifecycleScope.launch {
                        val upRes = withContext(Dispatchers.IO) {
                            try {
                                val token = auth.getValidAccessToken() ?: throw IllegalStateException(tr("Oturum geçersiz", "Session expired", "登录状态已失效"))
                                val safeName = currentBook.title.replace(Regex("[^a-zA-Z0-9ğüşöçıİĞÜŞÖÇ _-]"), "").trim()
                                    .ifEmpty { "Kitap" }
                                val outName = "${safeName}_Notlu.pdf"
                                val tmpOut = File(cacheDir, outName)
                                PdfAnnotationExporter.exportAnnotatedPdf(File(currentBook.filePath), currentBook.id, db, tmpOut)
                                DriveApiClient.uploadBinaryFile(token, currentFolder.id, outName, "application/pdf", tmpOut)
                                tmpOut.delete()
                                Result.success(tr("\"$outName\" Drive klasörüne yüklendi!", "\"$outName\" uploaded to Drive folder!", "“$outName”已上传到 Drive 文件夹！"))
                            } catch (e: Exception) {
                                Result.failure(e)
                            }
                        }
                        Toast.makeText(
                            this@ReaderActivity,
                            upRes.getOrNull() ?: (upRes.exceptionOrNull()?.message ?: tr("Yükleme hatası", "Upload failed", "上传失败")),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                .setNegativeButton(tr("İptal", "Cancel", "取消"), null)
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
                tr("Bu PDF sayfasında seçilebilir metin katmanı yok (taranmış görsel PDF).", "This PDF page has no selectable text layer (scanned image PDF).", "此 PDF 页面没有可选择的文字层（扫描图片版 PDF）。"),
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
            updateSettings { copy(footerProgressMode = next) }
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
                    currentPageIndex = progress.coerceIn(0, (currentChapterPageCount - 1).coerceAtLeast(0))
                    jumpToWebViewPage(currentPageIndex)
                }
                updatePageFlipReturnBadge()
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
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
            binding.btnPageFlipReturn.text = tr("↩ Sayfa ${origin.second + 1}'e Dön", "↩ Return to Page ${origin.second + 1}", "↩ 返回第 ${origin.second + 1} 页"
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
                    rows.add(
                        TocRow(
                            title = bm.label,
                            rightNumber = "${bm.pageIndex + 1}",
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
                rows.add(
                    TocRow(
                        title = chap.title,
                        rightNumber = "${idx + 1}",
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
        val maxVal = if (currentBook.format == BookFormat.PDF) pdfPageCount else currentChapterPageCount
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
                if (currentBook.format == BookFormat.PDF) {
                    goToPdfPage(target.coerceIn(0, (pdfPageCount - 1).coerceAtLeast(0)))
                } else {
                    currentPageIndex = target.coerceIn(0, (currentChapterPageCount - 1).coerceAtLeast(0))
                    jumpToWebViewPage(currentPageIndex)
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
            else -> if (currentChapterPageCount > 1) currentChapterPageCount else chapters.size.coerceAtLeast(1)
        }
    }

    private fun currentNavigableUnit(): Int {
        val currentBook = book ?: return 0
        return when (currentBook.format) {
            BookFormat.PDF -> currentPageIndex
            else -> if (currentChapterPageCount > 1) currentPageIndex else currentChapterIndex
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
        val total = totalNavigableUnits()
        val curUnit = currentNavigableUnit()
        val endExclusive = (gridFlipWindowStart + 9).coerceAtMost(total)
        val indices = (gridFlipWindowStart until endExclusive).toList()

        binding.btnGridPrev9.alpha = if (gridFlipWindowStart > 0) 1f else 0.25f
        binding.btnGridNext9.alpha = if (endExclusive < total) 1f else 0.25f

        val fullChapterPlain = if (currentBook.format == BookFormat.TXT) {
            (txtHtmlCache ?: "").replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
        } else {
            chapterPlainSnippets.getOrNull(currentChapterIndex).orEmpty()
        }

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

                if (currentBook.format == BookFormat.PDF) {
                    txt.visibility = View.GONE
                    img.visibility = View.VISIBLE
                    val thumb = getOrRenderPdfMiniThumb(unitIdx)
                    img.setImageBitmap(thumb)
                } else {
                    img.visibility = View.GONE
                    txt.visibility = View.VISIBLE
                    val previewText = if (currentChapterPageCount > 1 && fullChapterPlain.isNotBlank()) {
                        val sliceLen = (fullChapterPlain.length / currentChapterPageCount.coerceAtLeast(1)).coerceAtLeast(180)
                        val start = (unitIdx * sliceLen).coerceAtMost((fullChapterPlain.length - 1).coerceAtLeast(0))
                        val end = (start + 340).coerceAtMost(fullChapterPlain.length)
                        fullChapterPlain.substring(start, end)
                    } else {
                        val chapTitle = chapters.getOrNull(unitIdx)?.title ?: currentBook.title
                        val snip = chapterPlainSnippets.getOrNull(unitIdx).orEmpty().take(320)
                        "$chapTitle\n\n$snip"
                    }
                    txt.text = previewText
                }

                holder.itemView.setOnClickListener {
                    binding.pageFlipGridOverlay.visibility = View.GONE
                    if (currentBook.format == BookFormat.PDF) {
                        goToPdfPage(unitIdx)
                    } else if (currentChapterPageCount > 1) {
                        currentPageIndex = unitIdx
                        jumpToWebViewPage(unitIdx)
                    } else {
                        currentPageIndex = 0
                        pendingGoToLastPage = false
                        loadEpubChapter(unitIdx)
                    }
                    updatePageFlipReturnBadge()
                }
            }
        }
    }

    private fun getOrRenderPdfMiniThumb(pageIdx: Int): Bitmap? {
        pdfMiniThumbCache.get(pageIdx)?.let { if (!it.isRecycled) return it }
        val renderer = pdfRenderer ?: return null
        if (pageIdx !in 0 until pdfPageCount) return null
        return try {
            renderer.openPage(pageIdx).use { page ->
                val w = 260
                val h = (w * page.height.toFloat() / page.width.toFloat().coerceAtLeast(1f)).toInt().coerceAtLeast(1)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                Canvas(bmp).drawColor(Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                pdfMiniThumbCache.put(pageIdx, bmp)
                bmp
            }
        } catch (_: Exception) {
            null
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
                Toast.makeText(this@ReaderActivity, tr("Kitap açılamadı", "Could not open book", "无法打开图书"), Toast.LENGTH_SHORT).show()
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
                Toast.makeText(this@ReaderActivity, tr("EPUB dosyası bulunamadı", "EPUB file not found", "未找到 EPUB 文件"), Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            val cacheDir = File(filesDir, "epub_cache/${loaded.filePath.hashCode().toUInt()}")
            val ok = withContext(Dispatchers.IO) {
                val parsed = EpubParser.parseMetadata(file)
                chapters = parsed.chapters
                val extracted = EpubParser.extractEpubToDir(file, cacheDir)
                if (extracted) {
                    chapterPlainSnippets = chapters.map { ch ->
                        val cf = File(cacheDir, ch.href)
                        if (cf.exists()) {
                            cf.readText(Charsets.UTF_8)
                                .replace(Regex("<style[^>]*>[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), " ")
                                .replace(Regex("<[^>]+>"), " ")
                                .replace(Regex("\\s+"), " ")
                                .trim()
                        } else ""
                    }
                }
                extracted
            }
            if (!ok || chapters.isEmpty()) {
                Toast.makeText(this@ReaderActivity, tr("EPUB içeriği okunamadı", "Could not read EPUB content", "无法读取 EPUB 内容"), Toast.LENGTH_SHORT).show()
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
            Toast.makeText(this, tr("Bölüm yüklenemedi", "Could not load chapter", "章节加载失败"), Toast.LENGTH_SHORT).show()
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
                chapterPlainSnippets = listOf(text.replace(Regex("\\s+"), " ").trim())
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
        binding.btnDisplaySettings.text = "Aa"
        binding.readerWebView.visibility = View.GONE

        val file = File(loaded.filePath)
        if (!file.exists()) {
            Toast.makeText(this, tr("PDF dosyası bulunamadı", "PDF file not found", "未找到 PDF 文件"), Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        try {
            pdfPfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            pdfRenderer = PdfRenderer(pdfPfd!!)
            pdfPageCount = pdfRenderer!!.pageCount
            if (pdfPageCount <= 0) {
                Toast.makeText(this, tr("Boş PDF", "Empty PDF", "PDF 为空"), Toast.LENGTH_SHORT).show()
                finish()
                return
            }
            currentPageIndex = loaded.currentPage.coerceIn(0, pdfPageCount - 1)
            pdfScrollAdapter = PdfScrollAdapter(loaded)
            binding.pdfScrollRecyclerView.adapter = pdfScrollAdapter
            applyPdfDisplayMode()
            refreshStylusUi()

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
            Toast.makeText(this, tr("PDF açılamadı: ${e.message}", "Could not open PDF: ${e.message}", "无法打开 PDF：${e.message}"), Toast.LENGTH_SHORT).show()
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
        pdfMiniThumbCache.evictAll()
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
                Toast.makeText(this, tr("Kitabın sonu", "End of book", "已到本书末尾"), Toast.LENGTH_SHORT).show()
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
            Toast.makeText(this, tr("Kitabın sonu", "End of book", "已到本书末尾"), Toast.LENGTH_SHORT).show()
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
            val pctStr = if (LocaleHelper.isTurkish(this)) "%$pct" else "$pct%"
            val minsLeft = ((total - currentPageIndex - 1).coerceAtLeast(0) * 1.4f).roundToInt()
            val pageStr = tr("Sayfa ${currentPageIndex + 1} / $total", "Page ${currentPageIndex + 1} of $total", "第 ${currentPageIndex + 1} / $total 页")
            val timeStr = tr("$minsLeft dk kaldı", "$minsLeft mins left in book", "剩余约 $minsLeft 分钟")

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
            val totalChap = chapters.size.coerceAtLeast(1)
            val chapFraction = (currentPageIndex + 1).toFloat() / currentChapterPageCount.coerceAtLeast(1)
            val overallPct = (((currentChapterIndex + chapFraction) / totalChap) * 100f)
                .toInt().coerceIn(0, 100)
            val pctStr = if (LocaleHelper.isTurkish(this)) "%$overallPct" else "$overallPct%"

            val remainingPagesInChap = (currentChapterPageCount - currentPageIndex - 1).coerceAtLeast(0)
            val minsPerPage = ((chapterWordCount.toFloat() / currentChapterPageCount.coerceAtLeast(1)) / 210f)
                .coerceAtLeast(0.4f)
            val chapMinsLeft = (remainingPagesInChap * minsPerPage).roundToInt().coerceAtLeast(1)
            val remainingChaps = (totalChap - currentChapterIndex - 1).coerceAtLeast(0)
            val bookMinsLeft = (chapMinsLeft + remainingChaps * (chapterWordCount.coerceAtLeast(400) / 210f)).roundToInt()

            binding.hudChapterTitle.text = chapterTitle
            binding.hudPageInfo.text = tr("Sayfa ${currentPageIndex + 1} / $currentChapterPageCount | Kitapta $bookMinsLeft dk kaldı | $pctStr", "Page ${currentPageIndex + 1} of $currentChapterPageCount | $bookMinsLeft mins left in book | $pctStr", "第 ${currentPageIndex + 1} / $currentChapterPageCount 页 | 全书剩余约 $bookMinsLeft 分钟 | $pctStr"
            )
            binding.pageSeekBar.max = (currentChapterPageCount - 1).coerceAtLeast(0)
            binding.pageSeekBar.progress = currentPageIndex

            binding.footerLeftText.text = when (fMode) {
                1 -> tr("Bölümde kalan: $chapMinsLeft dk", "$chapMinsLeft mins left in chapter", "本章剩余约 $chapMinsLeft 分钟")
                2 -> tr("Kitapta kalan: $bookMinsLeft dk", "$bookMinsLeft mins left in book", "全书剩余约 $bookMinsLeft 分钟")
                3 -> ""
                else -> tr("Sayfa ${currentPageIndex + 1} / $currentChapterPageCount", "Page ${currentPageIndex + 1} of $currentChapterPageCount", "第 ${currentPageIndex + 1} / $currentChapterPageCount 页")
            }
            binding.footerRightText.text = if (fMode == 3) "" else pctStr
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
                chapterTitle = tr("Sayfa ${targetPage + 1}", "Page ${targetPage + 1}", "第 ${targetPage + 1} 页"),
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
                note.isNotBlank() -> tr("Notla kaydedildi", "Saved with note", "已保存笔记")
                style == Highlight.STYLE_UNDERLINE -> tr("Altı çizildi", "Underlined", "已添加下划线")
                else -> tr("Vurgulandı", "Highlighted", "已高亮")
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
            hint = tr("Bu alıntıyla ilgili notunuz…", "Your note on this passage…", "输入对这段摘录的笔记…")
            minLines = 3
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle(tr("Not Ekle", "Add Note", "添加笔记"))
            .setMessage(tr("\"${cleanQuote.take(140)}${if (cleanQuote.length > 140) "…" else ""}\"", "\"${cleanQuote.take(140)}${if (cleanQuote.length > 140) "…" else ""}\"", "“${cleanQuote.take(140)}${if (cleanQuote.length > 140) "…" else ""}”"))
            .setView(input)
            .setPositiveButton(tr("Kaydet", "Save", "保存")) { _, _ ->
                if (book?.format == BookFormat.PDF) {
                    selectedPdfPageIndex = savedPdfPageSnapshot
                    lastValidPdfLineRects = savedRectsSnapshot
                }
                saveSelectionAsHighlight(Highlight.STYLE_SHADE, input.text.toString(), cleanQuote)
            }
            .setNegativeButton(tr("İptal", "Cancel", "取消"), null)
            .show()
    }

    private fun showDictionaryAndTranslationCard(rawText: String) {
        val query = rawText.trim()
        if (query.isEmpty()) return
        val currentBook = book
        Toast.makeText(this, tr("Sözlük ve çeviri aranıyor…", "Looking up dictionary and translation…", "正在查询词典和翻译…"), Toast.LENGTH_SHORT).show()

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
                .setTitle(tr("Sözlük & Çeviri: \"${query.take(36)}\"", "Dictionary & Translation: \"${query.take(36)}\"", "词典与翻译：“${query.take(36)}”"))
                .setMessage(msg)
                .setPositiveButton(tr("+ Kavramlara Ekle", "+ Add to Concepts", "+ 添加到生词本")) { _, _ ->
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
                    Toast.makeText(this@ReaderActivity, tr("Kavramlara eklendi", "Added to Concepts", "已添加到生词本"), Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton(tr("Kapat", "Close", "关闭")) { _, _ -> clearAnySelection() }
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
                                results.add(p to tr("Sayfa ${p + 1} ($pageHits kez): …$firstSnippet…", "Page ${p + 1} ($pageHits hits): …$firstSnippet…", "第 ${p + 1} 页（$pageHits 次）：…$firstSnippet…"))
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
                                results.add(chap.index to tr("${chap.title} ($chapHits kez): …$firstSnippet…", "${chap.title} ($chapHits hits): …$firstSnippet…", "${chap.title}（$chapHits 次）：…$firstSnippet…"))
                            }
                        }
                    }
                }
                totalCount to results
            }

            val total = report.first
            val items = report.second
            if (items.isEmpty()) {
                Toast.makeText(this@ReaderActivity, tr("X-Ray: \"$term\" bulunamadı", "X-Ray: \"$term\" not found", "X-Ray：未找到“$term”"), Toast.LENGTH_SHORT).show()
            } else {
                AlertDialog.Builder(this@ReaderActivity)
                    .setTitle(tr("X-Ray: \"$term\" ($total geçiş)", "X-Ray: \"$term\" ($total occurrences)", "X-Ray：“$term”（共 $total 处）"))
                    .setItems(items.map { it.second }.toTypedArray()) { _, which ->
                        if (currentBook.format == BookFormat.PDF) {
                            goToPdfPage(items[which].first)
                        } else {
                            currentPageIndex = 0
                            pendingGoToLastPage = false
                            loadEpubChapter(items[which].first)
                        }
                    }
                    .setNegativeButton(tr("Kapat", "Close", "关闭"), null)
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
        startActivity(Intent.createChooser(intent, tr("Alıntıyı Paylaş", "Share Highlight", "分享标注")))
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
                .append(if (!LocaleHelper.isTurkish(this@ReaderActivity)) "%\n" else "\n")
            if (currentBook.format == BookFormat.PDF) {
                append(tr("Toplam Sayfa: ", "Total Pages: ")).append(pdfPageCount).append("\n")
            } else {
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
                Toast.makeText(this, tr("Ekran görüntüsü kaydedildi: $savedPath", "Screenshot saved: $savedPath", "截图已保存：$savedPath"), Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(this, tr("Görüntü kaydedilemedi: ${e.message}", "Could not save image: ${e.message}", "图片保存失败：${e.message}"), Toast.LENGTH_SHORT).show()
            }
        }, 100)
    }

    private fun showHighlightDetailsDialog(highlightId: Long) {
        val currentBook = book ?: return
        val hl = db.getHighlights(currentBook.id).firstOrNull { it.id == highlightId } ?: return
        val msg = buildString {
            append("\"").append(hl.selectedText).append("\"")
            if (hl.note.isNotBlank()) {
                append(tr("\n\nNot: ", "\n\nNote: ", "\n\n笔记：")).append(hl.note)
            }
        }
        AlertDialog.Builder(this)
            .setTitle(hl.chapterTitle.ifBlank { tr("İşaret", "Highlight", "标注") })
            .setMessage(msg)
            .setPositiveButton(tr("Notu Düzenle", "Edit Note", "编辑笔记")) { _, _ ->
                val input = EditText(this).apply {
                    setText(hl.note)
                    hint = tr("Notunuz…", "Your note…", "输入笔记…")
                    setPadding(36, 24, 36, 24)
                }
                AlertDialog.Builder(this)
                    .setTitle(tr("Notu Düzenle", "Edit Note", "编辑笔记"))
                    .setView(input)
                    .setPositiveButton(tr("Kaydet", "Save", "保存")) { _, _ ->
                        db.updateHighlight(hl.id, input.text.toString().trim(), hl.style)
                        if (currentBook.format == BookFormat.PDF) {
                            refreshPdfPageHighlights(hl.pageIndex)
                        } else {
                            applyChapterHighlightsToWebView()
                        }
                        Toast.makeText(this, tr("Not güncellendi", "Note updated", "笔记已更新"), Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton(tr("İptal", "Cancel", "取消"), null)
                    .show()
            }
            .setNeutralButton(tr("Sil", "Delete", "删除")) { _, _ ->
                db.deleteHighlight(hl.id)
                if (currentBook.format == BookFormat.PDF) {
                    refreshPdfPageHighlights(hl.pageIndex)
                } else {
                    applyChapterHighlightsToWebView()
                }
            }
            .setNegativeButton(tr("Kapat", "Close", "关闭"), null)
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

    private fun performInBookSearch(query: String) {
        val currentBook = book ?: return
        Toast.makeText(this, tr("Aranıyor…", "Searching…"), Toast.LENGTH_SHORT).show()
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
                                results.add(p to tr("Sayfa ${p + 1}: …${plain.substring(start, end).trim()}…", "Page ${p + 1}: …${plain.substring(start, end).trim()}…", "第 ${p + 1} 页：…${plain.substring(start, end).trim()}…"))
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
                Toast.makeText(this@ReaderActivity, tr("\"$query\" bulunamadı", "\"$query\" not found", "未找到“$query”"), Toast.LENGTH_SHORT).show()
            } else {
                val labels = matches.map { it.second }.toTypedArray()
                AlertDialog.Builder(this@ReaderActivity)
                    .setTitle("${matches.size} ${tr("sonuç bulundu", "results found")}")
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
            Toast.makeText(this, tr("Yer imi kaldırıldı", "Bookmark removed"), Toast.LENGTH_SHORT).show()
        } else {
            val label = if (currentBook.format == BookFormat.PDF) {
                "${tr("Sayfa", "Page")} ${currentPageIndex + 1}"
            } else {
                val chap = chapters.getOrNull(currentChapterIndex)?.title ?: tr("Bölüm ${currentChapterIndex + 1}", "Chapter ${currentChapterIndex + 1}", "第 ${currentChapterIndex + 1} 章")
                "$chap · ${tr("Sayfa", "Page")} ${currentPageIndex + 1}"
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
                    Toast.makeText(this, tr("\"$name\" kaydedildi", "\"$name\" saved", "“$name”已保存"), Toast.LENGTH_SHORT).show()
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

    private fun updateSettings(transform: ReaderSettings.() -> ReaderSettings) {
        settings = settings.transform()
        ReaderSettings.save(this, settings)
        refreshSettingsUi()
        applyThemeToChrome()
        reloadActiveBookSurface()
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
                pageLabel.text = tr("Sayfa ${pageIdx + 1} / $pdfPageCount", "Page ${pageIdx + 1} / $pdfPageCount", "第 ${pageIdx + 1} / $pdfPageCount 页")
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
