package com.paperreader.kindle.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.StatFs
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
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
import com.paperreader.kindle.databinding.ActivityMainBinding
import com.paperreader.kindle.drive.DriveApiClient
import com.paperreader.kindle.drive.DriveAuthManager
import com.paperreader.kindle.drive.DriveFolder
import com.paperreader.kindle.model.Book
import com.paperreader.kindle.model.BookFormat
import com.paperreader.kindle.model.ReaderSettings
import com.paperreader.kindle.model.VocabularyEntry
import com.paperreader.kindle.parser.BookImporter
import com.paperreader.kindle.util.BootStartupManager
import com.paperreader.kindle.util.LocaleHelper
import com.paperreader.kindle.util.PublicStorageWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var db: LibraryDatabase
    private lateinit var auth: DriveAuthManager

    private lateinit var recentAdapter: BookAdapter
    private lateinit var libraryAdapter: BookAdapter
    private lateinit var vocabAdapter: MainVocabAdapter

    private var allBooks: List<Book> = emptyList()
    private var allVocab: List<VocabularyEntry> = emptyList()
    private var vocabFilterMode = 0 // 0 = Learning, 1 = Mastered, 2 = All

    private var currentTab = Tab.HOME
    private var statusFilter = StatusFilter.ALL
    private var typeFilter: BookFormat? = null
    private var selectedCollectionId: Long? = null
    private var selectedCollectionName: String? = null
    private var collectionBookIds: Set<Long> = emptySet()

    private var currentSort = Sort.RECENT
    private var sortDescending = true
    private var isGridMode = true
    private var searchQuery = ""
    private var pinUnlocked = false
    private var pendingBootOpenLastBook = false

    private val openDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            lifecycleScope.launch {
                val imported = withContext(Dispatchers.IO) {
                    BookImporter.importFromUri(this@MainActivity, uri, db)
                }
                if (imported != null) {
                    Toast.makeText(this@MainActivity, tr("\"${imported.title}\" eklendi", "\"${imported.title}\" added", "《${imported.title}》已添加"), Toast.LENGTH_SHORT).show()
                    reloadBooks()
                } else {
                    Toast.makeText(this@MainActivity, tr("Dosya içe aktarılamadı", "Could not import file", "文件导入失败"), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            scanDeviceFolders()
        } else {
            Toast.makeText(this, getString(R.string.permission_needed), Toast.LENGTH_LONG).show()
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrapContext(newBase))
    }

    private fun tr(trText: String, enText: String, zhText: String? = null): String =
        LocaleHelper.t(this, trText, enText, zhText)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        LocaleHelper.localizeViewTree(binding.root)

        db = LibraryDatabase(this)
        auth = DriveAuthManager(this)
        BootStartupManager.cancelBootNotification(this)

        if (!coldBootChecked) {
            coldBootChecked = true
            val fromBoot = intent?.getBooleanExtra(BootStartupManager.EXTRA_FROM_BOOT, false) == true
            val isHomeApp = BootStartupManager.isCurrentDefaultHomeApp(this)
            if ((fromBoot || isHomeApp) && BootStartupManager.isOpenLastBookOnBootEnabled(this)) {
                pendingBootOpenLastBook = true
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val quickShade = binding.root.findViewById<View>(R.id.kindleQuickShadeOverlay)
                when {
                    quickShade.visibility == View.VISIBLE -> quickShade.visibility = View.GONE
                    binding.mainOverflowOverlay.visibility == View.VISIBLE -> binding.mainOverflowOverlay.visibility = View.GONE
                    binding.filtersSheetOverlay.visibility == View.VISIBLE -> binding.filtersSheetOverlay.visibility = View.GONE
                    binding.sortSheetOverlay.visibility == View.VISIBLE -> binding.sortSheetOverlay.visibility = View.GONE
                    currentTab != Tab.HOME -> switchTab(Tab.HOME)
                    !BootStartupManager.isCurrentDefaultHomeApp(this@MainActivity) -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })

        setupAdapters()
        setupListeners()
        setupKindleOverlays()
        setupVocabListeners()
        setupSettingsListeners()
        val restoredTab = savedInstanceState?.getString("active_tab")
            ?.let { runCatching { Tab.valueOf(it) }.getOrNull() } ?: Tab.HOME
        switchTab(restoredTab)
        verifyPinIfRequired()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("active_tab", currentTab.name)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        BootStartupManager.cancelBootNotification(this)
    }

    override fun onResume() {
        super.onResume()
        BootStartupManager.onMainActivityResumed(this)
        refreshOwnerBanner()
        reloadBooks()
        if (currentTab == Tab.VOCABULARY) reloadVocab()
        if (currentTab == Tab.SETTINGS) refreshSettingsTabUi()
    }

    override fun onPause() {
        BootStartupManager.onMainActivityPaused()
        super.onPause()
    }

    private fun refreshOwnerBanner() {
        val owner = ReaderSettings.getOwnerInfo(this)
        if (owner.isNotBlank()) {
            binding.txtOwnerInfoBanner.text = tr("Cihaz Sahibi: $owner", "Device Owner: $owner", "设备所有者：$owner")
            binding.txtOwnerInfoBanner.visibility = View.VISIBLE
        } else {
            binding.txtOwnerInfoBanner.visibility = View.GONE
        }
    }

    private fun verifyPinIfRequired() {
        val pin = ReaderSettings.getAppPin(this)
        if (pin.isEmpty()) {
            pinUnlocked = true
            return
        }
        if (pinUnlocked) return

        binding.root.visibility = View.INVISIBLE
        val input = EditText(this).apply {
            hint = tr("PIN Şifresi", "PIN code", "PIN 码")
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle(tr("E-Kitap Okuyucu Kilitli", "E-Book Reader Locked", "电子书阅读器已锁定"))
            .setCancelable(false)
            .setView(input)
            .setPositiveButton(tr("Aç", "Unlock", "解锁")) { _, _ ->
                if (input.text.toString().trim() == pin) {
                    pinUnlocked = true
                    binding.root.visibility = View.VISIBLE
                    maybeOpenLastBookAfterBoot()
                } else {
                    Toast.makeText(this, tr("Hatalı PIN", "Incorrect PIN", "PIN 码错误"), Toast.LENGTH_SHORT).show()
                    verifyPinIfRequired()
                }
            }
            .setNegativeButton(tr("Çıkış", "Exit", "退出")) { _, _ ->
                if (!BootStartupManager.isCurrentDefaultHomeApp(this)) finish()
            }
            .show()
    }

    private fun setupAdapters() {
        val spanCount = computeGridSpanCount()

        recentAdapter = BookAdapter(
            onClick = { openBook(it) },
            onLongClick = { showBookOptionsDialog(it) }
        )
        binding.homeRecentRecyclerView.layoutManager = GridLayoutManager(this, spanCount)
        binding.homeRecentRecyclerView.adapter = recentAdapter
        binding.homeRecentRecyclerView.itemAnimator = null

        libraryAdapter = BookAdapter(
            onClick = { openBook(it) },
            onLongClick = { showBookOptionsDialog(it) }
        )
        binding.libraryRecyclerView.layoutManager = GridLayoutManager(this, spanCount)
        binding.libraryRecyclerView.adapter = libraryAdapter
        binding.libraryRecyclerView.itemAnimator = null

        vocabAdapter = MainVocabAdapter(
            onToggleMastered = { entry ->
                db.setVocabularyMastered(entry.id, !entry.mastered)
                reloadVocab()
                reloadBooks()
            },
            onDelete = { entry ->
                db.deleteVocabulary(entry.id)
                reloadVocab()
                reloadBooks()
            }
        )
        binding.mainVocabRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.mainVocabRecyclerView.adapter = vocabAdapter
        binding.mainVocabRecyclerView.itemAnimator = null
    }

    private fun computeGridSpanCount(): Int = ReaderSettings.getLibraryGridColumns(this)

    private fun setupListeners() {
        binding.tabHome.setOnClickListener { switchTab(Tab.HOME) }
        binding.tabLibrary.setOnClickListener { switchTab(Tab.LIBRARY) }
        binding.tabVocabulary.setOnClickListener { switchTab(Tab.VOCABULARY) }
        binding.tabSettings.setOnClickListener { switchTab(Tab.SETTINGS) }

        binding.statBoxBooks.setOnClickListener {
            clearAllFilters()
            switchTab(Tab.LIBRARY)
        }
        binding.statBoxFinished.setOnClickListener {
            statusFilter = StatusFilter.READ
            typeFilter = null
            applyLibraryFilters()
            switchTab(Tab.LIBRARY)
        }
        binding.statBoxHighlights.setOnClickListener {
            val target = allBooks.firstOrNull { db.getHighlights(it.id).isNotEmpty() } ?: allBooks.firstOrNull()
            if (target != null) {
                startActivity(Intent(this, NotebookActivity::class.java).apply {
                    putExtra(NotebookActivity.EXTRA_BOOK_ID, target.id)
                })
            }
        }
        binding.statBoxConcepts.setOnClickListener {
            switchTab(Tab.VOCABULARY)
        }

        val pickBook = View.OnClickListener {
            binding.mainOverflowOverlay.visibility = View.GONE
            openDocumentLauncher.launch(
                arrayOf(
                    "application/epub+zip",
                    "application/pdf",
                    "text/plain",
                    "application/octet-stream"
                )
            )
        }
        binding.btnAddBook.setOnClickListener(pickBook)
        binding.btnEmptyAdd.setOnClickListener(pickBook)
        binding.menuMainAddBook.setOnClickListener(pickBook)

        val openDrive = View.OnClickListener {
            binding.mainOverflowOverlay.visibility = View.GONE
            startActivity(Intent(this, DriveActivity::class.java))
        }
        binding.btnGoogleDrive.setOnClickListener(openDrive)
        binding.menuMainGoogleDrive.setOnClickListener(openDrive)

        val scanClick = View.OnClickListener {
            binding.mainOverflowOverlay.visibility = View.GONE
            checkPermissionAndScan()
        }
        binding.btnScanFolders.setOnClickListener(scanClick)
        binding.btnEmptyScan.setOnClickListener(scanClick)
        binding.menuMainScanFolders.setOnClickListener(scanClick)

        binding.btnClearSearch.setOnClickListener {
            binding.searchEditText.setText("")
        }

        binding.searchEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString()?.trim().orEmpty()
                binding.btnClearSearch.visibility = if (searchQuery.isNotEmpty()) View.VISIBLE else View.GONE
                if (searchQuery.isNotEmpty() && currentTab != Tab.LIBRARY) {
                    switchTab(Tab.LIBRARY)
                } else {
                    applyLibraryFilters()
                }
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
    }

    private fun setupKindleOverlays() {
        // 1. Pull-down Quick Actions Shade
        val quickShade = binding.root.findViewById<View>(R.id.kindleQuickShadeOverlay)
        KindleQuickShadeHelper.bind(
            activity = this,
            overlayRoot = quickShade,
            onDarkModeToggled = {
                if (currentTab == Tab.SETTINGS) refreshSettingsTabUi()
            },
            onSyncRequested = {
                if (auth.isSignedIn()) backupWhispersyncToDrive() else checkPermissionAndScan()
            },
            onAllSettingsRequested = {
                switchTab(Tab.SETTINGS)
            }
        )
        binding.topQuickShadeHandle.setOnClickListener {
            closeLocalSheets()
            KindleQuickShadeHelper.show(this, quickShade)
        }

        // 2. Top-Right Sharp Overflow Menu Card (⋮)
        binding.btnMainOverflow.setOnClickListener {
            val showing = binding.mainOverflowOverlay.visibility == View.VISIBLE
            closeLocalSheets()
            binding.mainOverflowOverlay.visibility = if (showing) View.GONE else View.VISIBLE
        }
        binding.mainOverflowOverlay.setOnClickListener {
            binding.mainOverflowOverlay.visibility = View.GONE
        }
        binding.menuMainHuaweiCloud.setOnClickListener {
            binding.mainOverflowOverlay.visibility = View.GONE
            showHuaweiCloudQuickDialog()
        }
        binding.menuMainVocabulary.setOnClickListener {
            binding.mainOverflowOverlay.visibility = View.GONE
            switchTab(Tab.VOCABULARY)
        }
        binding.menuMainCollections.setOnClickListener {
            binding.mainOverflowOverlay.visibility = View.GONE
            showCreateCollectionDialog()
        }
        binding.menuMainSettings.setOnClickListener {
            binding.mainOverflowOverlay.visibility = View.GONE
            switchTab(Tab.SETTINGS)
        }

        // 3. Kindle Paperwhite Filters Bottom Sheet (Photo #3)
        binding.btnFiltersClearAll.paintFlags = binding.btnFiltersClearAll.paintFlags or Paint.UNDERLINE_TEXT_FLAG
        binding.btnOpenFiltersSheet.setOnClickListener {
            closeLocalSheets()
            refreshFiltersSheetUi()
            binding.filtersSheetOverlay.visibility = View.VISIBLE
        }
        val hideFilters = View.OnClickListener { binding.filtersSheetOverlay.visibility = View.GONE }
        binding.filtersBackdrop.setOnClickListener(hideFilters)
        binding.filtersCloseChevron.setOnClickListener(hideFilters)

        binding.btnFiltersClearAll.setOnClickListener {
            clearAllFilters()
            refreshFiltersSheetUi()
        }
        binding.pillStatusDownloaded.setOnClickListener {
            statusFilter = StatusFilter.ALL
            applyLibraryFilters()
            refreshFiltersSheetUi()
        }
        binding.pillStatusUnread.setOnClickListener {
            statusFilter = if (statusFilter == StatusFilter.UNREAD) StatusFilter.ALL else StatusFilter.UNREAD
            applyLibraryFilters()
            refreshFiltersSheetUi()
        }
        binding.pillStatusRead.setOnClickListener {
            statusFilter = if (statusFilter == StatusFilter.READ) StatusFilter.ALL else StatusFilter.READ
            applyLibraryFilters()
            refreshFiltersSheetUi()
        }
        binding.pillTypeAll.setOnClickListener {
            typeFilter = null
            applyLibraryFilters()
            refreshFiltersSheetUi()
        }
        binding.pillTypeEpub.setOnClickListener {
            typeFilter = if (typeFilter == BookFormat.EPUB) null else BookFormat.EPUB
            applyLibraryFilters()
            refreshFiltersSheetUi()
        }
        binding.pillTypePdf.setOnClickListener {
            typeFilter = if (typeFilter == BookFormat.PDF) null else BookFormat.PDF
            applyLibraryFilters()
            refreshFiltersSheetUi()
        }
        binding.pillTypeTxt.setOnClickListener {
            typeFilter = if (typeFilter == BookFormat.TXT) null else BookFormat.TXT
            applyLibraryFilters()
            refreshFiltersSheetUi()
        }

        // 4. Kindle Paperwhite Sort & View Options Bottom Sheet (Photo #1)
        binding.btnOpenSortSheet.setOnClickListener {
            closeLocalSheets()
            refreshSortSheetUi()
            binding.sortSheetOverlay.visibility = View.VISIBLE
        }
        val hideSort = View.OnClickListener { binding.sortSheetOverlay.visibility = View.GONE }
        binding.sortBackdrop.setOnClickListener(hideSort)
        binding.sortCloseChevron.setOnClickListener(hideSort)

        binding.pillSortRecent.setOnClickListener {
            currentSort = Sort.RECENT
            sortDescending = true
            applyLibraryFilters()
            refreshSortSheetUi()
        }
        binding.pillSortTitle.setOnClickListener {
            currentSort = Sort.TITLE
            sortDescending = false
            applyLibraryFilters()
            refreshSortSheetUi()
        }
        binding.pillSortAuthor.setOnClickListener {
            currentSort = Sort.AUTHOR
            sortDescending = false
            applyLibraryFilters()
            refreshSortSheetUi()
        }
        binding.pillSortAddedDate.setOnClickListener {
            currentSort = Sort.ADDED_DATE
            sortDescending = true
            applyLibraryFilters()
            refreshSortSheetUi()
        }

        binding.pillOrderAsc.setOnClickListener {
            sortDescending = false
            applyLibraryFilters()
            refreshSortSheetUi()
        }
        binding.pillOrderDesc.setOnClickListener {
            sortDescending = true
            applyLibraryFilters()
            refreshSortSheetUi()
        }

        binding.pillScopeAll.setOnClickListener {
            selectedCollectionId = null
            selectedCollectionName = null
            collectionBookIds = emptySet()
            applyLibraryFilters()
            refreshSortSheetUi()
        }
        binding.pillScopeCollections.setOnClickListener {
            binding.sortSheetOverlay.visibility = View.GONE
            showCollectionsFilterDialog()
        }

        binding.pillViewGrid3.setOnClickListener {
            setLibraryViewMode(grid = true, cols = 3)
            refreshSortSheetUi()
        }
        binding.pillViewGrid4.setOnClickListener {
            setLibraryViewMode(grid = true, cols = 4)
            refreshSortSheetUi()
        }
        binding.pillViewList.setOnClickListener {
            setLibraryViewMode(grid = false, cols = computeGridSpanCount())
            refreshSortSheetUi()
        }
    }

    private fun closeLocalSheets() {
        binding.mainOverflowOverlay.visibility = View.GONE
        binding.filtersSheetOverlay.visibility = View.GONE
        binding.sortSheetOverlay.visibility = View.GONE
    }

    private fun clearAllFilters() {
        statusFilter = StatusFilter.ALL
        typeFilter = null
        selectedCollectionId = null
        selectedCollectionName = null
        collectionBookIds = emptySet()
        applyLibraryFilters()
    }

    private fun setLibraryViewMode(grid: Boolean, cols: Int) {
        isGridMode = grid
        ReaderSettings.setLibraryGridColumns(this, cols)
        libraryAdapter.isGridMode = grid
        binding.libraryRecyclerView.layoutManager = if (grid) {
            GridLayoutManager(this, cols)
        } else {
            LinearLayoutManager(this)
        }
        binding.libraryRecyclerView.setPadding(if (grid) 10 else 0, if (grid) 10 else 0, if (grid) 10 else 0, 18)
        binding.homeRecentRecyclerView.layoutManager = GridLayoutManager(this, cols)
        libraryAdapter.notifyDataSetChanged()
        recentAdapter.notifyDataSetChanged()
    }

    private fun stylePill(tv: TextView, selected: Boolean) {
        tv.setBackgroundResource(if (selected) R.drawable.bg_kindle_pill_selected else R.drawable.bg_kindle_pill_unselected)
        tv.setTextColor(ContextCompat.getColor(this, if (selected) R.color.eink_white else R.color.eink_black))
    }

    private fun refreshFiltersSheetUi() {
        val total = allBooks.size
        val unreadCount = allBooks.count { !it.isFinished && it.progress < 1f }
        val readCount = allBooks.count { it.isFinished }
        val epubCount = allBooks.count { it.format == BookFormat.EPUB }
        val pdfCount = allBooks.count { it.format == BookFormat.PDF }
        val txtCount = allBooks.count { it.format == BookFormat.TXT }

        binding.pillStatusDownloaded.text = tr("İndirilenler ($total)", "Downloaded ($total)", "已下载 ($total)")
        binding.pillStatusUnread.text = tr("Okunmamış ($unreadCount)", "Unread ($unreadCount)")
        binding.pillStatusRead.text = tr("Okunan ($readCount)", "Read ($readCount)")

        binding.pillTypeAll.text = tr("Tümü ($total)", "All ($total)", "全部 ($total)")
        binding.pillTypeEpub.text = "EPUB ($epubCount)"
        binding.pillTypePdf.text = "PDF ($pdfCount)"
        binding.pillTypeTxt.text = tr("Belge/TXT ($txtCount)", "Documents ($txtCount)", "文档 ($txtCount)")

        stylePill(binding.pillStatusDownloaded, statusFilter == StatusFilter.ALL)
        stylePill(binding.pillStatusUnread, statusFilter == StatusFilter.UNREAD)
        stylePill(binding.pillStatusRead, statusFilter == StatusFilter.READ)

        stylePill(binding.pillTypeAll, typeFilter == null)
        stylePill(binding.pillTypeEpub, typeFilter == BookFormat.EPUB)
        stylePill(binding.pillTypePdf, typeFilter == BookFormat.PDF)
        stylePill(binding.pillTypeTxt, typeFilter == BookFormat.TXT)
    }

    private fun refreshSortSheetUi() {
        stylePill(binding.pillSortRecent, currentSort == Sort.RECENT)
        stylePill(binding.pillSortTitle, currentSort == Sort.TITLE)
        stylePill(binding.pillSortAuthor, currentSort == Sort.AUTHOR)
        stylePill(binding.pillSortAddedDate, currentSort == Sort.ADDED_DATE)

        stylePill(binding.pillOrderAsc, !sortDescending)
        stylePill(binding.pillOrderDesc, sortDescending)

        val hasCol = selectedCollectionId != null
        binding.pillScopeCollections.text = if (hasCol) selectedCollectionName else tr("Koleksiyonlar", "Collections")
        stylePill(binding.pillScopeAll, !hasCol)
        stylePill(binding.pillScopeCollections, hasCol)

        val cols = computeGridSpanCount()
        stylePill(binding.pillViewGrid3, isGridMode && cols == 3)
        stylePill(binding.pillViewGrid4, isGridMode && cols == 4)
        stylePill(binding.pillViewList, !isGridMode)
    }

    private fun switchTab(tab: Tab) {
        currentTab = tab
        closeLocalSheets()
        val showSearchTopBar = (tab == Tab.HOME || tab == Tab.LIBRARY)
        binding.mainTopBarWrapper.visibility = if (showSearchTopBar) View.VISIBLE else View.GONE

        binding.homeContainer.visibility = if (tab == Tab.HOME) View.VISIBLE else View.GONE
        binding.libraryContainer.visibility = if (tab == Tab.LIBRARY) View.VISIBLE else View.GONE
        binding.vocabContainer.visibility = if (tab == Tab.VOCABULARY) View.VISIBLE else View.GONE
        binding.settingsContainer.visibility = if (tab == Tab.SETTINGS) View.VISIBLE else View.GONE

        val activeColor = ContextCompat.getColor(this, R.color.eink_black)
        val mutedColor = ContextCompat.getColor(this, R.color.eink_muted)

        binding.tabHomeIndicator.visibility = if (tab == Tab.HOME) View.VISIBLE else View.INVISIBLE
        binding.tabLibraryIndicator.visibility = if (tab == Tab.LIBRARY) View.VISIBLE else View.INVISIBLE
        binding.tabVocabularyIndicator.visibility = if (tab == Tab.VOCABULARY) View.VISIBLE else View.INVISIBLE
        binding.tabSettingsIndicator.visibility = if (tab == Tab.SETTINGS) View.VISIBLE else View.INVISIBLE

        binding.tabHomeText.setTextColor(if (tab == Tab.HOME) activeColor else mutedColor)
        binding.tabLibraryText.setTextColor(if (tab == Tab.LIBRARY) activeColor else mutedColor)
        binding.tabVocabularyText.setTextColor(if (tab == Tab.VOCABULARY) activeColor else mutedColor)
        binding.tabSettingsText.setTextColor(if (tab == Tab.SETTINGS) activeColor else mutedColor)

        when (tab) {
            Tab.HOME -> reloadBooks()
            Tab.LIBRARY -> applyLibraryFilters()
            Tab.VOCABULARY -> reloadVocab()
            Tab.SETTINGS -> refreshSettingsTabUi()
        }
    }

    // --- KAVRAMLAR TAB LOGIC ---

    private fun setupVocabListeners() {
        binding.tabMainVocabLearning.setOnClickListener { setVocabFilter(0) }
        binding.tabMainVocabMastered.setOnClickListener { setVocabFilter(1) }
        binding.tabMainVocabAll.setOnClickListener { setVocabFilter(2) }
        binding.btnMainFlashcards.setOnClickListener { startFlashcards() }
        binding.btnMainExportVocabDrive.setOnClickListener { startVocabDriveExport() }
    }

    private fun setVocabFilter(mode: Int) {
        vocabFilterMode = mode
        val tabs = listOf(binding.tabMainVocabLearning, binding.tabMainVocabMastered, binding.tabMainVocabAll)
        tabs.forEachIndexed { idx, tv ->
            stylePill(tv, idx == mode)
        }
        applyVocabFilter()
    }

    private fun reloadVocab() {
        allVocab = db.getAllVocabulary()
        applyVocabFilter()
    }

    private fun applyVocabFilter() {
        val list = when (vocabFilterMode) {
            0 -> allVocab.filter { !it.mastered }
            1 -> allVocab.filter { it.mastered }
            else -> allVocab
        }
        vocabAdapter.submitList(list)
        binding.mainVocabEmptyText.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        binding.mainVocabRecyclerView.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun startFlashcards() {
        val deck = allVocab.filter { !it.mastered }.ifEmpty { allVocab }
        if (deck.isEmpty()) {
            Toast.makeText(this, tr("Çalışılacak kavram yok", "No concepts to study", "没有可学习的生词"), Toast.LENGTH_SHORT).show()
            return
        }
        showFlashcardFront(deck, 0)
    }

    private fun showFlashcardFront(deck: List<VocabularyEntry>, index: Int) {
        if (index >= deck.size) {
            Toast.makeText(this, tr("Tüm kartlar tamamlandı!", "All cards completed!", "所有卡片已学习完成！"), Toast.LENGTH_SHORT).show()
            reloadVocab()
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
            .setPositiveButton(tr("Anlamı Göster", "Show Meaning", "显示释义")) { _, _ -> showFlashcardBack(deck, index) }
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
            .setNegativeButton(tr("Bitir", "Finish", "完成")) { _, _ -> reloadVocab() }
            .show()
    }

    private fun startVocabDriveExport() {
        if (allVocab.isEmpty()) {
            Toast.makeText(this, tr("Aktarılacak kavram yok", "No concepts to export", "没有可导出的生词"), Toast.LENGTH_SHORT).show()
            return
        }
        if (!ensureDriveWriteReady()) return
        pickDriveFolder(listOf(DriveFolder("root", tr("Drive Ana Klasör", "Drive Root Folder", "Drive 根目录")))) { folder ->
            val targetList = when (vocabFilterMode) {
                0 -> allVocab.filter { !it.mastered }.ifEmpty { allVocab }
                1 -> allVocab.filter { it.mastered }.ifEmpty { allVocab }
                else -> allVocab
            }
            Toast.makeText(this, tr("\"${folder.name}\" klasörüne yükleniyor…", "Uploading to folder \"${folder.name}\"…", "正在上传到文件夹“${folder.name}”…"), Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) {
                    try {
                        val token = auth.getValidAccessToken() ?: throw IllegalStateException(tr("Oturum geçersiz", "Session expired", "登录状态已失效"))
                        val md = DriveApiClient.formatVocabularyMarkdown(targetList)
                        DriveApiClient.uploadMarkdownFile(token, folder.id, "Kavramlar.md", md)
                        Result.success(tr("${targetList.size} kavram \"Kavramlar.md\" olarak Drive'a yüklendi!", "${targetList.size} concepts uploaded to Drive as \"Kavramlar.md\"!", "${targetList.size} 个生词已作为“Kavramlar.md”上传到 Drive！"))
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
                }
                Toast.makeText(
                    this@MainActivity,
                    res.getOrNull() ?: (res.exceptionOrNull()?.message ?: tr("Yükleme hatası", "Upload failed", "上传失败")),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    // --- AYARLAR TAB LOGIC (Kindle Paperwhite Two-Line Rows & Capsule Switches) ---

    private fun setupSettingsListeners() {
        binding.mainRowHomeLauncherMode.setOnClickListener {
            showHomeLauncherModeDialog()
        }

        binding.mainRowBootAutoStart.setOnClickListener {
            val next = !BootStartupManager.isAutoStartOnBootEnabled(this)
            BootStartupManager.setAutoStartOnBootEnabled(this, next)
            refreshSettingsTabUi()
        }

        binding.mainRowOpenLastBookOnBoot.setOnClickListener {
            val next = !BootStartupManager.isOpenLastBookOnBootEnabled(this)
            BootStartupManager.setOpenLastBookOnBootEnabled(this, next)
            refreshSettingsTabUi()
        }

        binding.mainBtnBootPermissions.setOnClickListener {
            showBootPermissionsDialog()
        }

        binding.mainBtnQuickWifi.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }

        binding.mainBtnQuickHuaweiCloud.setOnClickListener {
            showHuaweiCloudQuickDialog()
        }

        binding.mainBtnQuickSystemSettings.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (_: Exception) {
            }
        }

        binding.mainRowAppLanguage.setOnClickListener {
            showLanguagePickerDialog()
        }

        binding.mainRowPageRefresh.setOnClickListener {
            val s = ReaderSettings.load(this)
            val next = when (s.pageRefreshEvery) {
                0 -> 5
                5 -> 1
                else -> 0
            }
            ReaderSettings.save(this, s.copy(pageRefreshEvery = next))
            refreshSettingsTabUi()
        }

        binding.mainRowShowClock.setOnClickListener {
            val s = ReaderSettings.load(this)
            ReaderSettings.save(this, s.copy(showClock = !s.showClock))
            refreshSettingsTabUi()
        }

        binding.mainRowPdfScrollMode.setOnClickListener {
            val cur = ReaderSettings.isPdfVerticalScroll(this)
            ReaderSettings.setPdfVerticalScroll(this, !cur)
            refreshSettingsTabUi()
        }

        binding.mainRowPdfStylusDefault.setOnClickListener {
            val cur = ReaderSettings.isPdfStylusActive(this)
            ReaderSettings.setPdfStylusActive(this, !cur)
            refreshSettingsTabUi()
        }

        binding.mainRowDarkThemeQuick.setOnClickListener {
            val s = ReaderSettings.load(this)
            val next = when (s.theme) {
                ReaderSettings.THEME_LIGHT -> ReaderSettings.THEME_WARM
                ReaderSettings.THEME_WARM -> ReaderSettings.THEME_DARK
                else -> ReaderSettings.THEME_LIGHT
            }
            ReaderSettings.save(this, s.copy(theme = next))
            refreshSettingsTabUi()
        }

        binding.mainBtnSyncBackupDrive.setOnClickListener { backupWhispersyncToDrive() }
        binding.mainBtnSyncRestoreDrive.setOnClickListener { restoreWhispersyncFromDrive() }
        binding.mainBtnExportAllDriveFolder.setOnClickListener { startExportAllHighlightsToDrive() }
        binding.mainBtnExportAllClippings.setOnClickListener { exportAllBooksMyClippings() }

        binding.mainBtnClearEpubCache.setOnClickListener {
            File(filesDir, "epub_cache").deleteRecursively()
            Toast.makeText(this, tr("EPUB önbelleği temizlendi", "EPUB cache cleared", "EPUB 缓存已清除"), Toast.LENGTH_SHORT).show()
            refreshSettingsTabUi()
        }

        binding.mainBtnQuickArchive.setOnClickListener { showQuickArchiveDialog() }
        binding.mainRowPasscode.setOnClickListener { showPasscodeDialog() }
        binding.mainRowPersonalInfo.setOnClickListener { showPersonalInfoDialog() }
    }

    private fun setKindleSwitch(view: View, checked: Boolean) {
        view.setBackgroundResource(if (checked) R.drawable.bg_kindle_switch_on else R.drawable.bg_kindle_switch_off)
    }

    private fun refreshSettingsTabUi() {
        val isDefaultHome = BootStartupManager.isCurrentDefaultHomeApp(this)
        val isAliasEnabled = BootStartupManager.isHomeLauncherAliasEnabled(this)
        binding.subHomeLauncherMode.text = when {
            isDefaultHome -> tr("Etkin — açılışta doğrudan başlar.", "Active — launches directly as Default Home.")
            isAliasEnabled -> tr("Seçime hazır — varsayılan yapmak için dokunun.", "Ready — tap to select as Default Home.")
            else -> tr("Tableti doğrudan e-okuyucu başlangıç ekranı olarak kullanın.", "Use your tablet as a dedicated e-reader home screen.")
        }

        setKindleSwitch(binding.switchBootAutoStart, BootStartupManager.isAutoStartOnBootEnabled(this))
        setKindleSwitch(binding.switchOpenLastBook, BootStartupManager.isOpenLastBookOnBootEnabled(this))

        val overlayOk = BootStartupManager.hasOverlayPermission(this)
        val accessOk = BootStartupManager.isBootAccessibilityServiceEnabled(this)
        binding.mainBtnBootPermissions.text = if (overlayOk && accessOk) {
            tr("✓ Kesin Açılış Servisi ve İzinler Hazır", "✓ Boot Service & Permissions Ready")
        } else {
            tr("⚙ Açılışta Başlatma İzinlerini Tamamla", "⚙ Complete Boot Auto-Start Permissions")
        }

        val langMode = LocaleHelper.getLanguageMode(this)
        val langLabel = when (langMode) {
            LocaleHelper.LANG_TR -> "Türkçe"
            LocaleHelper.LANG_EN -> "English"
            LocaleHelper.LANG_ZH -> "简体中文"
            else -> tr("Sistem Varsayılanı", "System Default", "跟随系统")
        }
        binding.valAppLanguage.text = "$langLabel  ›"

        val s = ReaderSettings.load(this)
        val refreshLabel = when (s.pageRefreshEvery) {
            1 -> tr("Her sayfa", "Every page")
            5 -> tr("5 sayfa", "5 pages")
            else -> tr("Kapalı", "Off")
        }
        binding.valPageRefresh.text = "$refreshLabel  ›"

        setKindleSwitch(binding.switchShowClock, s.showClock)
        setKindleSwitch(binding.switchPdfScroll, ReaderSettings.isPdfVerticalScroll(this))
        setKindleSwitch(binding.switchPdfStylus, ReaderSettings.isPdfStylusActive(this))

        val themeLabel = when (s.theme) {
            ReaderSettings.THEME_WARM -> tr("Sıcak", "Warm")
            ReaderSettings.THEME_DARK -> tr("Koyu", "Dark")
            else -> tr("Beyaz", "Light")
        }
        binding.valReadingTheme.text = "$themeLabel  ›"

        val pin = ReaderSettings.getAppPin(this)
        binding.subPasscode.text = if (pin.isEmpty()) {
            tr("PIN kilidi kapalı.", "Device PIN is currently off.")
        } else {
            tr("PIN kilidi etkin — değiştirmek veya kaldırmak için dokunun.", "Device PIN active — tap to change or remove.")
        }

        val owner = ReaderSettings.getOwnerInfo(this)
        binding.subPersonalInfo.text = if (owner.isBlank()) {
            tr("Cihaz sahibi adını ve iletişim notunu düzenleyin.", "Set owner name and contact info displayed on your reader.")
        } else {
            owner
        }

        val booksDirSize = dirSizeBytes(File(filesDir, "books"))
        val cacheDirSize = dirSizeBytes(File(filesDir, "epub_cache"))
        val bookCount = db.getAllBooks().size
        binding.mainTxtStorageSummary.text = tr("$bookCount kitap · İndirilenler: ${formatSize(booksDirSize)} · Önbellek: ${formatSize(cacheDirSize)}", "$bookCount books · Downloaded: ${formatSize(booksDirSize)} · Cache: ${formatSize(cacheDirSize)}", "$bookCount 本书 · 已下载：${formatSize(booksDirSize)} · 缓存：${formatSize(cacheDirSize)}"
        )

        val stat = StatFs(filesDir.absolutePath)
        val diag = BootStartupManager.getLastDiagnostic(this)
        val diagLine = if (diag.isNotBlank()) {
            tr("\nSon Açılış Kaydı: $diag", "\nLast Boot Event: $diag", "\n上次启动记录：$diag")
        } else ""
        val appTitle = getString(R.string.app_name)
        val version = packageManager.getPackageInfo(packageName, 0).versionName
        binding.mainTxtDeviceInfo.text = tr(
            "${Build.MANUFACTURER} ${Build.MODEL} (API ${Build.VERSION.SDK_INT}) · " +
                "Boş Alan: ${formatSize(stat.availableBytes)} / ${formatSize(stat.totalBytes)} · $appTitle v$version$diagLine",
            "${Build.MANUFACTURER} ${Build.MODEL} (API ${Build.VERSION.SDK_INT}) · " +
                "Free Space: ${formatSize(stat.availableBytes)} / ${formatSize(stat.totalBytes)} · $appTitle v$version$diagLine",
            "${Build.MANUFACTURER} ${Build.MODEL} (API ${Build.VERSION.SDK_INT}) · " +
                "可用空间：${formatSize(stat.availableBytes)} / ${formatSize(stat.totalBytes)} · $appTitle v$version$diagLine"
        )
    }

    private fun showLanguagePickerDialog() {
        val currentMode = LocaleHelper.getLanguageMode(this)
        val modes = arrayOf(LocaleHelper.LANG_SYSTEM, LocaleHelper.LANG_TR, LocaleHelper.LANG_EN, LocaleHelper.LANG_ZH)
        val labels = arrayOf(
            tr("Sistem Varsayılanı", "System Default", "跟随系统"),
            "Türkçe",
            "English",
            "简体中文"
        )
        val checkedIdx = modes.indexOf(currentMode).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(tr("Uygulama Dili / App Language", "App Language", "应用语言 / Language"))
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                dialog.dismiss()
                val chosen = modes[which]
                if (chosen != currentMode) {
                    LocaleHelper.setLanguageMode(this, chosen)
                    recreate()
                }
            }
            .setNegativeButton(tr("Kapat", "Close"), null)
            .show()
    }

    private fun showHuaweiCloudQuickDialog() {
        val options = arrayOf(
            tr("Huawei Dosyalar & Huawei Drive Uygulamasını Aç", "Open Huawei Files & Huawei Drive App"),
            tr("Huawei Bulut (Cloud) Sistem Ayarlarını Aç", "Open Huawei Cloud System Settings"),
            tr("Tarayıcıda Aç (cloud.huawei.com)", "Open in Browser (cloud.huawei.com)")
        )
        AlertDialog.Builder(this)
            .setTitle(tr("Huawei Bulut'tan Kitap İndir", "Download Books from Huawei Cloud"))
            .setItems(options) { _, which ->
                when (which) {
                    0 -> openHuaweiFilesOrCloudApp()
                    1 -> openHuaweiCloudSystemSettings()
                    2 -> openHuaweiCloudWeb()
                }
            }
            .setNegativeButton(tr("Kapat", "Close"), null)
            .show()
    }

    private fun openHuaweiFilesOrCloudApp() {
        val candidates = listOfNotNull(
            packageManager.getLaunchIntentForPackage("com.huawei.hidisk"),
            Intent(Intent.ACTION_MAIN).setComponent(
                ComponentName("com.huawei.hidisk", "com.huawei.hidisk.filemanager.FileManager")
            ),
            packageManager.getLaunchIntentForPackage("com.huawei.filemanager")
        )
        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                Toast.makeText(
                    this,
                    tr("Huawei Drive sekmesinden indirdiğiniz kitaba dokunup E-Kitap Okuyucu ile açabilirsiniz.", "You can tap books downloaded in the Huawei Drive tab and open them with E-Book Reader.", "在华为云盘标签页下载图书后，点击即可使用本阅读器打开。"),
                    Toast.LENGTH_LONG
                ).show()
                return
            } catch (_: Exception) {
            }
        }
        openHuaweiCloudWeb()
    }

    private fun openHuaweiCloudSystemSettings() {
        val candidates = listOf(
            Intent().setComponent(
                ComponentName(
                    "com.huawei.hidisk",
                    "com.huawei.android.hicloud.ui.activity.NewHiSyncSettingActivity"
                )
            ),
            Intent().setComponent(
                ComponentName(
                    "com.huawei.hidisk",
                    "com.huawei.android.hicloud.ui.activity.MainActivity"
                )
            )
        )
        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                return
            } catch (_: Exception) {
            }
        }
        openHuaweiFilesOrCloudApp()
    }

    private fun openHuaweiCloudWeb() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://cloud.huawei.com")))
        } catch (_: Exception) {
            Toast.makeText(this, tr("Tarayıcı bulunamadı", "No browser found", "未找到可用的浏览器"), Toast.LENGTH_SHORT).show()
        }
    }

    private fun showHomeLauncherModeDialog() {
        val isDefaultHome = BootStartupManager.isCurrentDefaultHomeApp(this)
        val msg = if (isDefaultHome) {
            tr("E-Kitap Okuyucu şu an cihazın Varsayılan Başlangıç Uygulaması (Ana Ekran) olarak aktif. Cihaz açılır açılmaz doğrudan bu uygulama açılır.", "E-Book Reader is currently active as the default Home launcher. It opens directly every time the device powers on.", "本应用当前已设为默认主屏幕（桌面）。每次开机都会直接进入本应用。")
        } else {
            tr("Bu mod etkinleştirildiğinde tablet açıldığı anda hiçbir bekleme olmadan doğrudan E-Kitap Okuyucu açılır ve Ana Ekran (○) tuşu her zaman bu uygulamaya döner.\n\nİstediğiniz zaman buradan tek dokunuşla normal Huawei ana ekranına dönebilirsiniz.", "When enabled, the tablet opens E-Book Reader immediately at boot and the Home (○) button always returns here.\n\nYou can switch back to the normal Huawei home screen anytime with a single tap here.", "开启后，平板开机会立即进入本阅读器，主屏幕（○）键也始终返回本应用。\n\n您可以随时在此一键切回华为默认主屏幕。")
        }
        AlertDialog.Builder(this)
            .setTitle(tr("Kindle Ana Ekran (Başlatıcı) Modu", "Kindle Home (Launcher) Mode", "Kindle 主屏幕（启动器）模式"))
            .setMessage(msg)
            .setPositiveButton(tr("Varsayılan Ana Ekran Yap", "Set as Default Home", "设为默认主屏幕")) { _, _ ->
                BootStartupManager.setHomeLauncherAliasEnabled(this, true)
                refreshSettingsTabUi()
                Toast.makeText(
                    this,
                    tr("Açılan ekranda 'Başlangıç uygulaması' olarak 'E-Kitap Okuyucu'yu seçin", "On the next screen, select 'E-Book Reader' as the 'Home app'", "在打开的页面中选择本应用作为“主屏幕应用”"),
                    Toast.LENGTH_LONG
                ).show()
                try {
                    startActivity(Intent(Settings.ACTION_HOME_SETTINGS))
                } catch (_: Exception) {
                    try {
                        startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
                    } catch (_: Exception) {
                        startActivity(Intent(Settings.ACTION_SETTINGS))
                    }
                }
            }
            .setNeutralButton(tr("Normal Ana Ekrana Dön", "Return to Normal Home Screen", "恢复系统默认主屏幕")) { _, _ ->
                BootStartupManager.setHomeLauncherAliasEnabled(this, false)
                refreshSettingsTabUi()
                Toast.makeText(this, tr("Normal Huawei ana ekranına dönüldü", "Returned to normal Huawei home screen", "已恢复华为默认主屏幕"), Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(tr("Kapat", "Close", "关闭"), null)
            .show()
    }

    private fun showBootPermissionsDialog() {
        val overlayOk = BootStartupManager.hasOverlayPermission(this)
        val accessOk = BootStartupManager.isBootAccessibilityServiceEnabled(this)
        val batteryOk = BootStartupManager.isIgnoringBatteryOptimizations(this)
        val items = arrayOf(
            tr("1. Diğer Uygulamaların Üzerinde Göster (${if (overlayOk) "Verildi ✓" else "Gerekli"})", "1. Display over other apps (${if (overlayOk) "Granted ✓" else "Required"})", "1. 显示在其他应用上层（${if (overlayOk) "已授予 ✓" else "必需"}）"),
            tr("2. Kesin Açılış Servisi — Erişilebilirlik (${if (accessOk) "Etkin ✓" else "Önerilir"})", "2. Reliable Boot Service — Accessibility (${if (accessOk) "Enabled ✓" else "Recommended"})", "2. 可靠开机服务（无障碍权限）（${if (accessOk) "已开启 ✓" else "建议开启"}）"),
            tr("3. Pil İyileştirmesini Yoksay (${if (batteryOk) "Verildi ✓" else "Önerilir"})", "3. Ignore Battery Optimization (${if (batteryOk) "Granted ✓" else "Recommended"})", "3. 忽略电池优化（${if (batteryOk) "已允许 ✓" else "建议允许"}）"),
            tr("4. Pil > Uygulama Başlatma Ekranı (Varsa)", "4. Battery > App Launch Screen (if available)", "4. 电池 > 应用启动管理页面（如有）")
        )
        AlertDialog.Builder(this)
            .setTitle(tr("HarmonyOS Açılışta Başlatma İzinleri", "HarmonyOS Boot Auto-start Permissions", "HarmonyOS 开机自启权限"))
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        try {
                            startActivity(BootStartupManager.buildOverlayPermissionIntent(this))
                        } catch (_: Exception) {
                            startActivity(Intent(Settings.ACTION_SETTINGS))
                        }
                    }
                    1 -> {
                        AlertDialog.Builder(this)
                            .setTitle(tr("E-Kitap Okuyucu Açılış Servisi", "E-Book Reader Boot Service", "电子书阅读器开机服务"))
                            .setMessage(
tr(
                                    "HarmonyOS güvenlik kısıtlamaları nedeniyle 'Uygulama Başlatma' menüsü gizli veya kilitli olsa bile, Erişilebilirlik Servisi her açılışta uygulamayı kesin olarak başlatır.\n\nAçılacak ekranda:\n1. 'Yüklü Servisler' (veya en altta 'E-Kitap Okuyucu Açılış Servisi') satırına dokunun.\n2. Anahtarı 'Açık' konuma getirin.",
                                    "Even if HarmonyOS hides or locks App Launch in system settings, the Accessibility Service reliably starts the app on boot.\n\nOn the screen that opens:\n1. Tap 'Installed Services' (or 'E-Book Reader Boot Service' at the bottom).\n2. Turn the switch On.",
                                    "即使 HarmonyOS 隐藏或锁定了系统设置中的“应用启动管理”，无障碍服务也能确保每次开机可靠启动本应用。\n\n在打开的页面中：\n1. 点击“已安装的服务”（或底部的“电子书阅读器开机服务”）。\n2. 打开开关。"
                                )
                            )
                            .setPositiveButton(tr("Erişilebilirlik Ayarlarını Aç", "Open Accessibility Settings", "打开无障碍设置")) { _, _ ->
                                BootStartupManager.openAccessibilitySettings(this)
                            }
                            .setNegativeButton(tr("İptal", "Cancel", "取消"), null)
                            .show()
                    }
                    2 -> {
                        try {
                            startActivity(BootStartupManager.buildIgnoreBatteryOptimizationIntent(this))
                        } catch (_: Exception) {
                            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                        }
                    }
                    3 -> {
                        AlertDialog.Builder(this)
                            .setTitle(tr("Pil > Uygulama Başlatma", "Battery > App Launch", "电池 > 应用启动管理"))
                            .setMessage(
tr(
                                    "HarmonyOS üçüncü parti uygulamaların 'Uygulama Başlatma' ekranını doğrudan açmasını engeller.\n\nŞimdi Pil ayarları açılacak. Orada 'Uygulama başlatma' satırı varsa girip E-Kitap Okuyucu için 'Otomatik yönet'i kapatın.\n\nNot: MatePad Paper'da bu satır yoksa 1. ve 2. adımları (✓) yapmanız tek başına yeterlidir.",
                                    "HarmonyOS blocks third-party apps from opening the App Launch screen directly.\n\nBattery settings will open now. If an 'App launch' entry is present, turn off 'Manage automatically' for E-Book Reader.\n\nNote: If MatePad Paper does not show that entry, completing steps 1 and 2 (✓) is sufficient.",
                                    "HarmonyOS 不允许第三方应用直接打开“应用启动管理”页面。\n\n接下来将打开电池设置。如果其中有“应用启动管理”选项，请进入并将本应用的“自动管理”关闭。\n\n提示：如果 MatePad Paper 上没有该选项，只需完成第 1、2 步（✓）即可。"
                                )
                            )
                            .setPositiveButton(tr("Pil Ayarlarını Aç", "Open Battery Settings", "打开电池设置")) { _, _ ->
                                BootStartupManager.openHuaweiBatterySettings(this)
                            }
                            .setNegativeButton(tr("Kapat", "Close", "关闭"), null)
                            .show()
                    }
                }
            }
            .setNegativeButton(tr("Tamam", "OK", "确定"), null)
            .show()
    }

    private fun ensureDriveWriteReady(): Boolean {
        if (!auth.isSignedIn() || !auth.hasDriveWriteScope()) {
            AlertDialog.Builder(this)
                .setTitle(tr("Google Drive Yazma İzni Gerekli", "Google Drive Write Permission Required", "需要 Google Drive 写入权限"))
                .setMessage(tr("Drive klasörüne aktarım için Google Drive hesabınıza yazma izniyle giriş yapın.", "Sign in to your Google Drive account with write permission to export to a Drive folder.", "导出到 Drive 文件夹需要以写入权限登录 Google Drive 账号。"))
                .setPositiveButton(tr("Drive'a Git", "Open Drive", "前往 Drive")) { _, _ ->
                    if (!auth.hasDriveWriteScope()) auth.signOut()
                    startActivity(Intent(this, DriveActivity::class.java))
                }
                .setNegativeButton(tr("İptal", "Cancel", "取消"), null)
                .show()
            return false
        }
        return true
    }

    private fun pickDriveFolder(
        pathStack: List<DriveFolder>,
        onChosen: (DriveFolder) -> Unit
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
                Toast.makeText(this@MainActivity, res.exceptionOrNull()?.message ?: tr("Klasörler alınamadı", "Could not load folders", "无法加载文件夹"), Toast.LENGTH_LONG).show()
                return@launch
            }
            val subfolders = res.getOrNull().orEmpty()
            val items = mutableListOf<String>()
            if (pathStack.size > 1) items.add(tr("⬆ Üst Klasör", "⬆ Up One Folder", "⬆ 上一级文件夹"))
            subfolders.forEach { items.add("📁 ${it.name}") }

            AlertDialog.Builder(this@MainActivity)
                .setTitle(tr("Klasör Seç: ${pathStack.joinToString(" > ") { it.name }}", "Choose Folder: ${pathStack.joinToString(" > ") { it.name }}", "选择文件夹：${pathStack.joinToString(" > ") { it.name }}"))
                .setItems(items.toTypedArray()) { _, which ->
                    val hasUp = pathStack.size > 1
                    if (hasUp && which == 0) {
                        pickDriveFolder(pathStack.dropLast(1), onChosen)
                    } else {
                        val idx = if (hasUp) which - 1 else which
                        pickDriveFolder(pathStack + subfolders[idx], onChosen)
                    }
                }
                .setPositiveButton(tr("Bu Klasöre Yükle", "Upload to This Folder", "上传到此文件夹")) { _, _ -> onChosen(currentFolder) }
                .setNeutralButton(tr("+ Yeni Klasör", "+ New Folder", "+ 新建文件夹")) { _, _ ->
                    val input = EditText(this@MainActivity).apply {
                        hint = tr("Yeni klasör adı", "New folder name", "新建文件夹名称")
                        setPadding(36, 24, 36, 24)
                    }
                    AlertDialog.Builder(this@MainActivity)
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
                                    pickDriveFolder(pathStack + cRes.getOrNull()!!, onChosen)
                                } else {
                                    Toast.makeText(this@MainActivity, cRes.exceptionOrNull()?.message ?: tr("Hata", "Error", "错误"), Toast.LENGTH_LONG).show()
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

    private fun backupWhispersyncToDrive() {
        if (!ensureDriveWriteReady()) return
        Toast.makeText(this, tr("Okuma konumları ve notlar Drive'a yedekleniyor…", "Backing up reading positions and notes to Drive…", "正在将阅读进度和笔记备份到 Drive…"), Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val token = auth.getValidAccessToken() ?: throw IllegalStateException(tr("Oturum geçersiz", "Session expired", "登录状态已失效"))
                    val json = db.exportSyncSnapshotJson()
                    val tmp = File(cacheDir, DriveApiClient.SYNC_FILE_NAME)
                    tmp.writeText(json, Charsets.UTF_8)
                    DriveApiClient.uploadBinaryFile(token, "root", DriveApiClient.SYNC_FILE_NAME, "application/json", tmp)
                    tmp.delete()
                    Result.success(Unit)
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            Toast.makeText(
                this@MainActivity,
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
                    Result.success(db.importSyncSnapshotJson(json))
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            Toast.makeText(
                this@MainActivity,
                if (res.isSuccess) tr("${res.getOrNull()} kitabın okuma konumu ve notları geri yüklendi!", "Reading positions and notes restored for ${res.getOrNull()} books!", "已恢复 ${res.getOrNull()} 本图书的阅读进度和笔记！") else (res.exceptionOrNull()?.message ?: tr("Hata", "Error", "错误")),
                Toast.LENGTH_LONG
            ).show()
            reloadBooks()
        }
    }

    private fun startExportAllHighlightsToDrive() {
        val hasAny = db.getAllBooks().any { db.getHighlights(it.id).isNotEmpty() }
        if (!hasAny) {
            Toast.makeText(this, tr("Aktarılacak vurgu veya not bulunamadı", "No highlights or notes found to export", "未找到可导出的标注或笔记"), Toast.LENGTH_SHORT).show()
            return
        }
        if (!ensureDriveWriteReady()) return
        pickDriveFolder(listOf(DriveFolder("root", tr("Drive Ana Klasör", "Drive Root Folder", "Drive 根目录")))) { folder ->
            Toast.makeText(this, tr("\"${folder.name}\" klasörüne yükleniyor…", "Uploading to folder \"${folder.name}\"…", "正在上传到文件夹“${folder.name}”…"), Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) {
                    try {
                        val token = auth.getValidAccessToken() ?: throw IllegalStateException(tr("Oturum geçersiz", "Session expired", "登录状态已失效"))
                        val sb = StringBuilder()
                        var totalHl = 0
                        for (b in db.getAllBooks()) {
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
                    this@MainActivity,
                    res.getOrNull() ?: (res.exceptionOrNull()?.message ?: tr("Yükleme hatası", "Upload failed", "上传失败")),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun exportAllBooksMyClippings() {
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val sb = StringBuilder()
                    var count = 0
                    for (b in db.getAllBooks()) {
                        val hls = db.getHighlights(b.id)
                        if (hls.isNotEmpty()) {
                            count += hls.size
                            sb.append(DriveApiClient.formatMyClippingsTxt(b.title, b.author, hls))
                        }
                    }
                    if (count == 0) throw IllegalStateException(tr("Hiçbir kitapta vurgu veya not bulunamadı.", "No highlights or notes found in any book.", "所有图书中都没有标注或笔记。"))
                    val savedPath = PublicStorageWriter.writeTextToDocuments(
                        context = this@MainActivity,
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
                this@MainActivity,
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
                val targets = if (which == 0) all.filter { it.isFinished } else all.filter { maxOf(it.lastReadAt, it.addedAt) < cutoff }
                targets.forEach { db.deleteBook(it.id) }
                Toast.makeText(this, tr("${targets.size} kitap kitaplıktan kaldırıldı", "${targets.size} books removed from library", "已从书库移除 ${targets.size} 本图书"), Toast.LENGTH_SHORT).show()
                refreshSettingsTabUi()
                reloadBooks()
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
                    pinUnlocked = true
                    Toast.makeText(this, tr("PIN şifresi etkinleştirildi", "PIN enabled", "PIN 码已启用"), Toast.LENGTH_SHORT).show()
                }
                refreshSettingsTabUi()
            }
            .setNegativeButton(tr("İptal", "Cancel", "取消"), null)
            .show()
    }

    private fun showPersonalInfoDialog() {
        val input = EditText(this).apply {
            setText(ReaderSettings.getOwnerInfo(this@MainActivity))
            hint = tr("Ad Soyad (ör. Enes'in Kindle'ı) / İletişim", "Name / Contact (e.g. My Kindle)", "姓名 / 联系方式（例如：我的 Kindle）")
            minLines = 2
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle(tr("Kişisel İletişim Bilgisi", "Personal Info", "个人信息"))
            .setMessage(tr("Hızlı ayarlar menüsünde ve ana ekran altında görünecek cihaz adı / iletişim notu:", "Device name / contact note shown in quick settings and below the home screen:", "显示在快捷设置和主屏幕下方的设备名称 / 联系信息："))
            .setView(input)
            .setPositiveButton(tr("Kaydet", "Save", "保存")) { _, _ ->
                ReaderSettings.setOwnerInfo(this, input.text.toString())
                refreshOwnerBanner()
                refreshSettingsTabUi()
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

    // --- HOME & LIBRARY LOGIC ---

    private fun showCollectionsFilterDialog() {
        val collections = db.getCollections()
        val items = mutableListOf(
            tr("Tüm Kitaplar (Koleksiyon Filtresini Kaldır)", "All Books (Clear Collection Filter)"),
            tr("+ Yeni Koleksiyon Oluştur", "+ Create New Collection")
        )
        collections.forEach { c ->
            val count = db.getBookIdsInCollection(c.id).size
            items.add("📚 ${c.name} ($count)")
        }

        AlertDialog.Builder(this)
            .setTitle(tr("Koleksiyonlar", "Collections"))
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> {
                        selectedCollectionId = null
                        selectedCollectionName = null
                        collectionBookIds = emptySet()
                        applyLibraryFilters()
                    }
                    1 -> showCreateCollectionDialog()
                    else -> {
                        val chosen = collections[which - 2]
                        selectedCollectionId = chosen.id
                        selectedCollectionName = chosen.name
                        collectionBookIds = db.getBookIdsInCollection(chosen.id)
                        applyLibraryFilters()
                    }
                }
            }
            .setNeutralButton(tr("Koleksiyon Sil", "Delete Collection")) { _, _ ->
                if (collections.isEmpty()) return@setNeutralButton
                val names = collections.map { it.name }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle(tr("Silinecek Koleksiyon", "Delete Collection"))
                    .setItems(names) { _, idx ->
                        val del = collections[idx]
                        db.deleteCollection(del.id)
                        if (selectedCollectionId == del.id) {
                            selectedCollectionId = null
                            selectedCollectionName = null
                            collectionBookIds = emptySet()
                        }
                        applyLibraryFilters()
                    }
                    .show()
            }
            .show()
    }

    private fun showCreateCollectionDialog(onCreated: (() -> Unit)? = null) {
        val input = EditText(this).apply {
            hint = tr("Koleksiyon adı (ör. Klasikler, Felsefe, İş)", "Collection name (e.g. Classics, Philosophy)", "合集名称（例如：经典、哲学）")
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle(tr("Yeni Koleksiyon", "New Collection"))
            .setView(input)
            .setPositiveButton(tr("Oluştur", "Create")) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    db.createCollection(name)
                    Toast.makeText(this, tr("\"$name\" oluşturuldu", "\"$name\" created", "“$name”已创建"), Toast.LENGTH_SHORT).show()
                    onCreated?.invoke()
                }
            }
            .setNegativeButton(tr("İptal", "Cancel"), null)
            .show()
    }

    private fun showAssignCollectionsDialog(book: Book) {
        val collections = db.getCollections()
        if (collections.isEmpty()) {
            showCreateCollectionDialog { showAssignCollectionsDialog(book) }
            return
        }
        val assigned = db.getCollectionIdsForBook(book.id).toMutableSet()
        val names = collections.map { it.name }.toTypedArray()
        val checked = BooleanArray(collections.size) { idx -> collections[idx].id in assigned }

        AlertDialog.Builder(this)
            .setTitle("${tr("Koleksiyonlar", "Collections")}: ${book.title}")
            .setMultiChoiceItems(names, checked) { _, which, isChecked ->
                db.assignBookToCollection(book.id, collections[which].id, isChecked)
            }
            .setPositiveButton(tr("Tamam", "OK")) { _, _ ->
                selectedCollectionId?.let { collectionBookIds = db.getBookIdsInCollection(it) }
                applyLibraryFilters()
            }
            .setNeutralButton(tr("+ Yeni Koleksiyon", "+ New Collection")) { _, _ ->
                showCreateCollectionDialog { showAssignCollectionsDialog(book) }
            }
            .show()
    }

    private data class HomeSummary(
        val books: List<Book>,
        val highlightCount: Int,
        val vocabCount: Int,
        val colIds: Set<Long>
    )

    private fun reloadBooks() {
        lifecycleScope.launch {
            val summary = withContext(Dispatchers.IO) {
                HomeSummary(
                    books = db.getAllBooks(),
                    highlightCount = db.getTotalHighlightCount(),
                    vocabCount = db.getTotalVocabularyCount(),
                    colIds = selectedCollectionId?.let { db.getBookIdsInCollection(it) } ?: emptySet()
                )
            }
            allBooks = summary.books
            collectionBookIds = summary.colIds
            binding.statTotalBooks.text = allBooks.size.toString()
            binding.statFinishedBooks.text = allBooks.count { it.isFinished }.toString()
            binding.statHighlights.text = summary.highlightCount.toString()
            binding.statConcepts.text = summary.vocabCount.toString()
            renderHome()
            updateCenterActiveBookThumb()
            applyLibraryFilters()
            maybeOpenLastBookAfterBoot()
        }
    }

    private fun updateCenterActiveBookThumb() {
        val activeBook = allBooks.firstOrNull { it.lastReadAt > 0 } ?: allBooks.firstOrNull()
        if (activeBook == null) {
            binding.btnCenterActiveBook.visibility = View.GONE
            return
        }
        binding.btnCenterActiveBook.visibility = View.VISIBLE
        val bmp = activeBook.coverPath?.let { BitmapFactory.decodeFile(it) }
        if (bmp != null) {
            binding.centerActiveBookCover.setImageBitmap(bmp)
            binding.centerActiveBookCover.visibility = View.VISIBLE
            binding.centerActiveBookFallback.visibility = View.GONE
        } else {
            binding.centerActiveBookCover.visibility = View.GONE
            binding.centerActiveBookFallback.text = activeBook.title
            binding.centerActiveBookFallback.visibility = View.VISIBLE
        }
        binding.btnCenterActiveBook.setOnClickListener { openBook(activeBook) }
    }

    private fun maybeOpenLastBookAfterBoot() {
        if (!pendingBootOpenLastBook || !pinUnlocked) return
        pendingBootOpenLastBook = false
        val target = allBooks
            .filter { it.lastReadAt > 0 && !it.isFinished }
            .maxByOrNull { it.lastReadAt }
            ?: allBooks.filter { it.lastReadAt > 0 }.maxByOrNull { it.lastReadAt }
        if (target != null) {
            openBook(target)
        }
    }

    private fun renderHome() {
        if (allBooks.isEmpty()) {
            binding.homeEmptyState.visibility = View.VISIBLE
            binding.continueSection.visibility = View.GONE
            binding.homeStatsCard.visibility = View.VISIBLE
            binding.recentSection.visibility = View.GONE
            return
        }

        binding.homeEmptyState.visibility = View.GONE
        binding.continueSection.visibility = View.VISIBLE
        binding.homeStatsCard.visibility = View.VISIBLE
        binding.recentSection.visibility = View.VISIBLE

        val heroBook = allBooks.firstOrNull { it.lastReadAt > 0 } ?: allBooks.first()
        binding.heroTitle.text = heroBook.title
        binding.heroAuthor.text = heroBook.author
        binding.heroFormatBadge.text = "${tr("Belge", "Document")} · ${heroBook.format.label}"
        val pct = heroBook.progress.toInt().coerceIn(0, 100)
        binding.heroProgressBar.progress = pct
        binding.heroProgressText.text = if (heroBook.isFinished) {
            tr("Okundu", "Read")
        } else {
            tr("%$pct okundu", "$pct% read", "已读 $pct%")
        }

        val coverBmp = heroBook.coverPath?.let { BitmapFactory.decodeFile(it) }
        if (coverBmp != null) {
            binding.heroCoverImage.setImageBitmap(coverBmp)
            binding.heroCoverImage.visibility = View.VISIBLE
            binding.heroCoverFallback.visibility = View.GONE
        } else {
            binding.heroCoverImage.visibility = View.GONE
            binding.heroCoverFallback.text = heroBook.title
            binding.heroCoverFallback.visibility = View.VISIBLE
        }

        val openHero = View.OnClickListener { openBook(heroBook) }
        binding.heroCard.setOnClickListener(openHero)
        binding.btnContinueReading.setOnClickListener(openHero)

        val recent = allBooks.sortedByDescending { it.addedAt }.take(8)
        recentAdapter.submitList(recent)
    }

    private fun extractAuthorSurname(author: String): String {
        val parts = author.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        return (parts.lastOrNull() ?: author).lowercase()
    }

    private fun applyLibraryFilters() {
        var filtered = allBooks
        if (selectedCollectionId != null) {
            filtered = filtered.filter { it.id in collectionBookIds }
        }
        if (searchQuery.isNotEmpty()) {
            val q = searchQuery.lowercase()
            filtered = filtered.filter {
                it.title.lowercase().contains(q) || it.author.lowercase().contains(q)
            }
        }
        filtered = when (statusFilter) {
            StatusFilter.ALL -> filtered
            StatusFilter.UNREAD -> filtered.filter { !it.isFinished && it.progress < 1f }
            StatusFilter.READ -> filtered.filter { it.isFinished }
        }
        if (typeFilter != null) {
            filtered = filtered.filter { it.format == typeFilter }
        }

        val sortedAsc = when (currentSort) {
            Sort.RECENT -> filtered.sortedBy { maxOf(it.lastReadAt, it.addedAt) }
            Sort.TITLE -> filtered.sortedBy { it.title.lowercase() }
            Sort.AUTHOR -> filtered.sortedWith(compareBy({ extractAuthorSurname(it.author) }, { it.title.lowercase() }))
            Sort.ADDED_DATE -> filtered.sortedBy { it.addedAt }
        }
        val finalSorted = if (sortDescending) sortedAsc.reversed() else sortedAsc

        // Update active filter count badge & sort summary in Library sub-toolbar
        val activeLabels = mutableListOf<String>()
        if (statusFilter == StatusFilter.UNREAD) activeLabels.add(tr("Okunmamış", "Unread"))
        if (statusFilter == StatusFilter.READ) activeLabels.add(tr("Okunan", "Read"))
        typeFilter?.let { activeLabels.add(it.label) }
        selectedCollectionName?.let { activeLabels.add(it) }

        if (activeLabels.isNotEmpty()) {
            binding.txtActiveFilterBadge.text = "${activeLabels.size} · ${activeLabels.joinToString(", ")}"
            binding.txtActiveFilterBadge.visibility = View.VISIBLE
        } else {
            binding.txtActiveFilterBadge.visibility = View.GONE
        }

        binding.txtActiveSortSummary.text = when (currentSort) {
            Sort.RECENT -> tr("Son Okunan", "Most recent")
            Sort.TITLE -> tr("Başlık", "Title")
            Sort.AUTHOR -> tr("Yazar", "Author")
            Sort.ADDED_DATE -> tr("Eklenme", "Date added")
        }

        libraryAdapter.submitList(finalSorted)
        binding.libraryEmptyText.visibility = if (finalSorted.isEmpty()) View.VISIBLE else View.GONE
        binding.libraryRecyclerView.visibility = if (finalSorted.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun checkPermissionAndScan() {
        val perm = Manifest.permission.READ_EXTERNAL_STORAGE
        if (ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED) {
            scanDeviceFolders()
        } else {
            requestPermissionLauncher.launch(perm)
        }
    }

    private fun scanDeviceFolders() {
        Toast.makeText(this, tr("Klasörler taranıyor…", "Scanning folders…", "正在扫描文件夹…"), Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val count = withContext(Dispatchers.IO) {
                BookImporter.scanDeviceFolders(this@MainActivity, db)
            }
            Toast.makeText(
                this@MainActivity,
                if (count > 0) tr("$count yeni kitap eklendi", "$count new books added", "已添加 $count 本新图书") else tr("Yeni kitap bulunamadı", "No new books found", "未发现新图书"),
                Toast.LENGTH_SHORT
            ).show()
            reloadBooks()
        }
    }

    private fun openBook(book: Book, forceStylusMode: Boolean = false) {
        val intent = Intent(this, ReaderActivity::class.java).apply {
            putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
            if (forceStylusMode) {
                putExtra(ReaderActivity.EXTRA_FORCE_STYLUS_MODE, true)
            }
        }
        startActivity(intent)
    }

    private fun showBookOptionsDialog(book: Book) {
        val markLabel = if (book.isFinished) {
            tr("Okunmadı Olarak İşaretle", "Mark as Unread")
        } else {
            tr("Okundu Olarak İşaretle", "Mark as Read")
        }
        val isPdf = book.format == BookFormat.PDF
        val optionsList = mutableListOf(tr("Kitabı Aç", "Open Book"))
        if (isPdf) {
            optionsList.add(tr("✎ Kalem Moduyla Aç (M-Pencil)", "✎ Open with Stylus Mode (M-Pencil)"))
        }
        optionsList.addAll(
            listOf(
                tr("Notlar ve Vurgular (Drive / Clippings)", "Notes & Highlights (Drive / Clippings)"),
                tr("Koleksiyonlara Ekle / Çıkar", "Add / Remove Collections"),
                tr("Bu Kitap Hakkında", "About This Book"),
                markLabel,
                tr("Kitaplıktan Kaldır", "Remove from Library")
            )
        )
        AlertDialog.Builder(this)
            .setTitle(book.title)
            .setItems(optionsList.toTypedArray()) { _, which ->
                if (which == 0) {
                    openBook(book, forceStylusMode = false)
                    return@setItems
                }
                if (isPdf && which == 1) {
                    openBook(book, forceStylusMode = true)
                    return@setItems
                }
                val shifted = if (isPdf) which - 1 else which
                when (shifted) {
                    1 -> {
                        startActivity(
                            Intent(this, NotebookActivity::class.java).apply {
                                putExtra(NotebookActivity.EXTRA_BOOK_ID, book.id)
                            }
                        )
                    }
                    2 -> showAssignCollectionsDialog(book)
                    3 -> showAboutBookFromLibrary(book)
                    4 -> {
                        lifecycleScope.launch(Dispatchers.IO) {
                            db.setBookFinished(book.id, !book.isFinished)
                            withContext(Dispatchers.Main) { reloadBooks() }
                        }
                    }
                    5 -> {
                        lifecycleScope.launch(Dispatchers.IO) {
                            db.deleteBook(book.id)
                            withContext(Dispatchers.Main) { reloadBooks() }
                        }
                    }
                }
            }
            .show()
    }

    private fun showAboutBookFromLibrary(book: Book) {
        val f = File(book.filePath)
        val sizeStr = if (f.exists()) String.format("%.2f MB", f.length() / (1024.0 * 1024.0)) else "-"
        val hlCount = db.getHighlights(book.id).size
        val bmCount = db.getBookmarks(book.id).size
        val msg = buildString {
            append(tr("Başlık: ", "Title: ")).append(book.title).append("\n")
            append(tr("Yazar: ", "Author: ")).append(book.author).append("\n")
            append("Format: ").append(book.format.label).append(" ($sizeStr)\n")
            append(tr("Okuma İlerlemesi: %", "Reading Progress: ")).append(book.progress.toInt())
                .append(if (!LocaleHelper.isTurkish(this@MainActivity)) "%\n" else "\n")
            append(tr("Vurgu & Not Sayısı: ", "Highlights & Notes: ")).append(hlCount).append("\n")
            append(tr("Yer İmleri: ", "Bookmarks: ")).append(bmCount)
        }
        AlertDialog.Builder(this)
            .setTitle(tr("Bu Kitap Hakkında", "About This Book"))
            .setMessage(msg)
            .setPositiveButton(tr("Tamam", "OK"), null)
            .show()
    }

    private class MainVocabAdapter(
        private val onToggleMastered: (VocabularyEntry) -> Unit,
        private val onDelete: (VocabularyEntry) -> Unit
    ) : RecyclerView.Adapter<MainVocabAdapter.VH>() {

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

    private enum class Tab { HOME, LIBRARY, VOCABULARY, SETTINGS }
    private enum class StatusFilter { ALL, UNREAD, READ }
    private enum class Sort { RECENT, TITLE, AUTHOR, ADDED_DATE }

    companion object {
        private var coldBootChecked = false
    }
}
