package com.paperreader.kindle.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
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
    private var currentFilter = Filter.ALL
    private var selectedCollectionId: Long? = null
    private var selectedCollectionName: String? = null
    private var collectionBookIds: Set<Long> = emptySet()

    private var currentSort = Sort.RECENT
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
                    Toast.makeText(this@MainActivity, "\"${imported.title}\" eklendi", Toast.LENGTH_SHORT).show()
                    reloadBooks()
                } else {
                    Toast.makeText(this@MainActivity, "Dosya içe aktarılamadı", Toast.LENGTH_SHORT).show()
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

    private fun tr(trText: String, enText: String): String = LocaleHelper.t(this, trText, enText)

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
                if (currentTab != Tab.HOME) {
                    switchTab(Tab.HOME)
                } else if (!BootStartupManager.isCurrentDefaultHomeApp(this@MainActivity)) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        setupAdapters()
        setupListeners()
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
            binding.txtOwnerInfoBanner.text = tr("Cihaz Sahibi: $owner", "Device Owner: $owner")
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
            hint = "PIN Şifresi"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("E-Kitap Okuyucu Kilitli")
            .setCancelable(false)
            .setView(input)
            .setPositiveButton("Aç") { _, _ ->
                if (input.text.toString().trim() == pin) {
                    pinUnlocked = true
                    binding.root.visibility = View.VISIBLE
                    maybeOpenLastBookAfterBoot()
                } else {
                    Toast.makeText(this, "Hatalı PIN", Toast.LENGTH_SHORT).show()
                    verifyPinIfRequired()
                }
            }
            .setNegativeButton("Çıkış") { _, _ ->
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

        // Quick jumps from the 4-box stats strip on Home
        binding.statBoxBooks.setOnClickListener {
            setFilter(Filter.ALL)
            switchTab(Tab.LIBRARY)
        }
        binding.statBoxFinished.setOnClickListener {
            setFilter(Filter.FINISHED)
            switchTab(Tab.LIBRARY)
        }
        binding.statBoxConcepts.setOnClickListener {
            switchTab(Tab.VOCABULARY)
        }

        val pickBook = View.OnClickListener {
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
        binding.btnGoogleDrive.setOnClickListener {
            startActivity(Intent(this, DriveActivity::class.java))
        }

        val scanClick = View.OnClickListener { checkPermissionAndScan() }
        binding.btnScanFolders.setOnClickListener(scanClick)
        binding.btnEmptyScan.setOnClickListener(scanClick)

        binding.searchEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString()?.trim().orEmpty()
                if (searchQuery.isNotEmpty() && currentTab != Tab.LIBRARY) {
                    switchTab(Tab.LIBRARY)
                } else {
                    applyLibraryFilters()
                }
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        binding.chipAll.setOnClickListener {
            selectedCollectionId = null
            selectedCollectionName = null
            updateCollectionButtonUi()
            setFilter(Filter.ALL)
        }
        binding.chipEpub.setOnClickListener { setFilter(Filter.EPUB) }
        binding.chipPdf.setOnClickListener { setFilter(Filter.PDF) }
        binding.chipUnread.setOnClickListener { setFilter(Filter.UNREAD) }
        binding.chipFinished.setOnClickListener { setFilter(Filter.FINISHED) }
        binding.btnCollectionFilter.setOnClickListener { showCollectionsFilterDialog() }

        binding.btnSort.setOnClickListener {
            currentSort = when (currentSort) {
                Sort.RECENT -> Sort.TITLE
                Sort.TITLE -> Sort.AUTHOR
                Sort.AUTHOR -> Sort.RECENT
            }
            binding.btnSort.text = when (currentSort) {
                Sort.RECENT -> getString(R.string.sort_recent)
                Sort.TITLE -> getString(R.string.sort_title)
                Sort.AUTHOR -> getString(R.string.sort_author)
            }
            applyLibraryFilters()
        }

        binding.btnGridColumns.text = tr("${computeGridSpanCount()}'lü", "${computeGridSpanCount()}-Col")
        binding.btnGridColumns.setOnClickListener {
            val nextCols = if (computeGridSpanCount() == 3) 4 else 3
            ReaderSettings.setLibraryGridColumns(this, nextCols)
            binding.btnGridColumns.text = tr("${nextCols}'lü", "${nextCols}-Col")
            if (!isGridMode) {
                isGridMode = true
                libraryAdapter.isGridMode = true
                binding.btnToggleView.setImageResource(R.drawable.ic_list)
            }
            binding.libraryRecyclerView.layoutManager = GridLayoutManager(this, nextCols)
            binding.homeRecentRecyclerView.layoutManager = GridLayoutManager(this, nextCols)
            libraryAdapter.notifyDataSetChanged()
            recentAdapter.notifyDataSetChanged()
        }

        binding.btnToggleView.setOnClickListener {
            isGridMode = !isGridMode
            libraryAdapter.isGridMode = isGridMode
            binding.btnGridColumns.visibility = if (isGridMode) View.VISIBLE else View.GONE
            binding.libraryRecyclerView.layoutManager = if (isGridMode) {
                GridLayoutManager(this, computeGridSpanCount())
            } else {
                LinearLayoutManager(this)
            }
            binding.btnToggleView.setImageResource(
                if (isGridMode) R.drawable.ic_list else R.drawable.ic_grid
            )
        }
    }

    private fun switchTab(tab: Tab) {
        currentTab = tab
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
            val sel = idx == mode
            tv.setBackgroundResource(if (sel) R.drawable.bg_eink_chip_selected else R.drawable.bg_eink_chip_unselected)
            tv.setTextColor(ContextCompat.getColor(this, if (sel) R.color.eink_white else R.color.eink_black))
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
            Toast.makeText(this, "Çalışılacak kavram yok", Toast.LENGTH_SHORT).show()
            return
        }
        showFlashcardFront(deck, 0)
    }

    private fun showFlashcardFront(deck: List<VocabularyEntry>, index: Int) {
        if (index >= deck.size) {
            Toast.makeText(this, "Tüm kartlar tamamlandı!", Toast.LENGTH_SHORT).show()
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
            .setTitle("Çalışma Kartı (${index + 1} / ${deck.size})")
            .setMessage(frontMsg)
            .setPositiveButton("Anlamı Göster") { _, _ -> showFlashcardBack(deck, index) }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun showFlashcardBack(deck: List<VocabularyEntry>, index: Int) {
        val card = deck[index]
        val backMsg = buildString {
            append(card.word).append("\n\n")
            if (card.translation.isNotBlank()) {
                append("Çeviri: ").append(card.translation).append("\n\n")
            }
            if (card.definition.isNotBlank()) {
                append(card.definition)
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Kart (${index + 1} / ${deck.size})")
            .setMessage(backMsg)
            .setPositiveButton("Öğrendim") { _, _ ->
                db.setVocabularyMastered(card.id, true)
                showFlashcardFront(deck, index + 1)
            }
            .setNeutralButton("Tekrar Çalış") { _, _ ->
                showFlashcardFront(deck, index + 1)
            }
            .setNegativeButton("Bitir") { _, _ -> reloadVocab() }
            .show()
    }

    private fun startVocabDriveExport() {
        if (allVocab.isEmpty()) {
            Toast.makeText(this, "Aktarılacak kavram yok", Toast.LENGTH_SHORT).show()
            return
        }
        if (!ensureDriveWriteReady()) return
        pickDriveFolder(listOf(DriveFolder("root", "Drive Ana Klasör"))) { folder ->
            val targetList = when (vocabFilterMode) {
                0 -> allVocab.filter { !it.mastered }.ifEmpty { allVocab }
                1 -> allVocab.filter { it.mastered }.ifEmpty { allVocab }
                else -> allVocab
            }
            Toast.makeText(this, "\"${folder.name}\" klasörüne yükleniyor…", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) {
                    try {
                        val token = auth.getValidAccessToken() ?: throw IllegalStateException("Oturum geçersiz")
                        val md = DriveApiClient.formatVocabularyMarkdown(targetList)
                        DriveApiClient.uploadMarkdownFile(token, folder.id, "Kavramlar.md", md)
                        Result.success("${targetList.size} kavram \"Kavramlar.md\" olarak Drive'a yüklendi!")
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
                }
                Toast.makeText(
                    this@MainActivity,
                    res.getOrNull() ?: (res.exceptionOrNull()?.message ?: "Yükleme hatası"),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    // --- AYARLAR TAB LOGIC ---

    private fun setupSettingsListeners() {
        binding.mainRowHomeLauncherMode.setOnClickListener {
            showHomeLauncherModeDialog()
        }

        binding.mainRowBootAutoStart.setOnClickListener {
            val next = !BootStartupManager.isAutoStartOnBootEnabled(this)
            BootStartupManager.setAutoStartOnBootEnabled(this, next)
            refreshSettingsTabUi()
            Toast.makeText(
                this,
                if (next) "Cihaz açılışında otomatik başlatma açıldı" else "Açılışta otomatik başlatma kapatıldı",
                Toast.LENGTH_SHORT
            ).show()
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
            Toast.makeText(this, "EPUB önbelleği temizlendi", Toast.LENGTH_SHORT).show()
            refreshSettingsTabUi()
        }

        binding.mainBtnQuickArchive.setOnClickListener { showQuickArchiveDialog() }
        binding.mainRowPasscode.setOnClickListener { showPasscodeDialog() }
        binding.mainRowPersonalInfo.setOnClickListener { showPersonalInfoDialog() }
    }

    private fun refreshSettingsTabUi() {
        val isDefaultHome = BootStartupManager.isCurrentDefaultHomeApp(this)
        val isAliasEnabled = BootStartupManager.isHomeLauncherAliasEnabled(this)
        binding.mainRowHomeLauncherMode.text = when {
            isDefaultHome -> tr(
                "Kindle Ana Ekran Modu: Etkin (Açılışta 0 sn gecikmeyle doğrudan açılır)",
                "Kindle Home Launcher Mode: Active (Opens instantly on boot)"
            )
            isAliasEnabled -> tr(
                "Kindle Ana Ekran Modu: Seçime Hazır (Varsayılan yapmak için dokunun)",
                "Kindle Home Launcher Mode: Ready (Tap to select as Default Home)"
            )
            else -> tr(
                "Kindle Ana Ekran Modu: Kapalı (Varsayılan Ana Ekran yapmak için dokunun)",
                "Kindle Home Launcher Mode: Off (Tap to set as Default Home)"
            )
        }

        val bootAuto = BootStartupManager.isAutoStartOnBootEnabled(this)
        binding.mainRowBootAutoStart.text = tr(
            "Cihaz Açılışında Otomatik Başlat: ${if (bootAuto) "Açık" else "Kapalı"}",
            "Auto-Start on Device Boot: ${if (bootAuto) "On" else "Off"}"
        )

        val openLastBook = BootStartupManager.isOpenLastBookOnBootEnabled(this)
        binding.mainRowOpenLastBookOnBoot.text = tr(
            "Açılışta Son Okunan Kitaptan Devam Et: ${if (openLastBook) "Açık" else "Kapalı"}",
            "Resume Last Book on Boot: ${if (openLastBook) "On" else "Off"}"
        )

        val overlayOk = BootStartupManager.hasOverlayPermission(this)
        val accessOk = BootStartupManager.isBootAccessibilityServiceEnabled(this)
        binding.mainBtnBootPermissions.text = when {
            overlayOk && accessOk -> tr(
                "✓ Kesin Açılış Servisi ve İzinler Hazır",
                "✓ Boot Service & Permissions Ready"
            )
            else -> tr(
                "⚙ Açılışta Başlatma İzinlerini Tamamla (Dokunun)",
                "⚙ Complete Boot Auto-Start Permissions (Tap)"
            )
        }

        val langMode = LocaleHelper.getLanguageMode(this)
        val langLabel = when (langMode) {
            LocaleHelper.LANG_TR -> "Türkçe"
            LocaleHelper.LANG_EN -> "English"
            else -> tr("Sistem Varsayılanı (Türkçe)", "System Default (English)")
        }
        binding.mainRowAppLanguage.text = tr(
            "Uygulama Dili (Language): $langLabel",
            "App Language (Dil): $langLabel"
        )

        val s = ReaderSettings.load(this)
        val refreshLabel = when (s.pageRefreshEvery) {
            1 -> tr("Her Sayfada", "Every Page")
            5 -> tr("Her 5 Sayfada Bir", "Every 5 Pages")
            else -> tr("Kapalı", "Off")
        }
        binding.mainRowPageRefresh.text = tr(
            "Tam Ekran E-Ink Yenileme (Page Refresh): $refreshLabel",
            "Full-Screen E-Ink Refresh: $refreshLabel"
        )
        binding.mainRowShowClock.text = tr(
            "Okurken Saati Göster: ${if (s.showClock) "Açık" else "Kapalı"}",
            "Show Clock While Reading: ${if (s.showClock) "On" else "Off"}"
        )
        binding.mainRowPdfScrollMode.text = if (ReaderSettings.isPdfVerticalScroll(this)) {
            tr(
                "PDF Okuma Modu: Sürekli Dikey Kaydırma + Sağ/Sol Tık",
                "PDF Reading Mode: Continuous Scroll + Side Tap"
            )
        } else {
            tr(
                "PDF Okuma Modu: Tek Sayfa (Kaydır / Sağ-Sol Tık)",
                "PDF Reading Mode: Single Page (Swipe / Side Tap)"
            )
        }
        binding.mainRowPdfStylusDefault.text = if (ReaderSettings.isPdfStylusActive(this)) {
            tr("PDF Kalem Modu (M-Pencil): Varsayılan Açık", "PDF Stylus Mode (M-Pencil): Default On")
        } else {
            tr(
                "PDF Kalem Modu (M-Pencil): Varsayılan Kapalı (Okurken açılabilir)",
                "PDF Stylus Mode (M-Pencil): Default Off (Can be enabled while reading)"
            )
        }
        val themeLabel = when (s.theme) {
            ReaderSettings.THEME_WARM -> tr("Yumuşak", "Warm")
            ReaderSettings.THEME_DARK -> tr("Koyu (Dark Mode)", "Dark Mode")
            else -> tr("Beyaz", "Light")
        }
        binding.mainRowDarkThemeQuick.text = tr("Okuma Teması: $themeLabel", "Reading Theme: $themeLabel")

        val pin = ReaderSettings.getAppPin(this)
        binding.mainRowPasscode.text = if (pin.isEmpty()) {
            tr("Açılış Şifresi (PIN): Kapalı", "App Passcode (PIN): Off")
        } else {
            tr(
                "Açılış Şifresi (PIN): Etkin (Kaldırmak/Değiştirmek için dokunun)",
                "App Passcode (PIN): Active (Tap to change/remove)"
            )
        }

        val owner = ReaderSettings.getOwnerInfo(this)
        binding.mainRowPersonalInfo.text = if (owner.isBlank()) {
            tr("Kişisel İletişim Bilgisi (Personal Info): Girilmedi", "Personal Contact Info: Not Set")
        } else {
            tr("Kişisel Bilgi: $owner", "Personal Info: $owner")
        }

        val booksDirSize = dirSizeBytes(File(filesDir, "books"))
        val cacheDirSize = dirSizeBytes(File(filesDir, "epub_cache"))
        val bookCount = db.getAllBooks().size
        binding.mainTxtStorageSummary.text = tr(
            "Kitaplıktaki Kitap: $bookCount · İndirilen Kitaplar: ${formatSize(booksDirSize)} · EPUB Önbelleği: ${formatSize(cacheDirSize)}",
            "Books in Library: $bookCount · Downloaded Books: ${formatSize(booksDirSize)} · EPUB Cache: ${formatSize(cacheDirSize)}"
        )

        val stat = StatFs(filesDir.absolutePath)
        val diag = BootStartupManager.getLastDiagnostic(this)
        val diagLine = if (diag.isNotBlank()) {
            tr("\nSon Açılış Kaydı: $diag", "\nLast Boot Event: $diag")
        } else ""
        val appTitle = getString(R.string.app_name)
        binding.mainTxtDeviceInfo.text = tr(
            "Cihaz: ${Build.MANUFACTURER} ${Build.MODEL} (API ${Build.VERSION.SDK_INT})\n" +
                "Boş Alan: ${formatSize(stat.availableBytes)} / ${formatSize(stat.totalBytes)} · Uygulama: $appTitle v1.8$diagLine",
            "Device: ${Build.MANUFACTURER} ${Build.MODEL} (API ${Build.VERSION.SDK_INT})\n" +
                "Free Space: ${formatSize(stat.availableBytes)} / ${formatSize(stat.totalBytes)} · App: $appTitle v1.8$diagLine"
        )
    }

    private fun showLanguagePickerDialog() {
        val currentMode = LocaleHelper.getLanguageMode(this)
        val modes = arrayOf(LocaleHelper.LANG_SYSTEM, LocaleHelper.LANG_TR, LocaleHelper.LANG_EN)
        val labels = arrayOf(
            tr("Sistem Varsayılanı (System Default)", "System Default (Sistem Varsayılanı)"),
            "Türkçe",
            "English"
        )
        val checkedIdx = modes.indexOf(currentMode).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(tr("Uygulama Dili / App Language", "App Language / Uygulama Dili"))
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
                    "Huawei Drive sekmesinden indirdiğiniz kitaba dokunup E-Kitap Okuyucu ile açabilirsiniz.",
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
            Toast.makeText(this, "Tarayıcı bulunamadı", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showHomeLauncherModeDialog() {
        val isDefaultHome = BootStartupManager.isCurrentDefaultHomeApp(this)
        val msg = if (isDefaultHome) {
            "E-Kitap Okuyucu şu an cihazın Varsayılan Başlangıç Uygulaması (Ana Ekran) olarak aktif. Cihaz açılır açılmaz doğrudan bu uygulama açılır."
        } else {
            "Bu mod etkinleştirildiğinde tablet açıldığı anda hiçbir bekleme olmadan doğrudan E-Kitap Okuyucu açılır ve Ana Ekran (○) tuşu her zaman bu uygulamaya döner.\n\nİstediğiniz zaman buradan tek dokunuşla normal Huawei ana ekranına dönebilirsiniz."
        }
        AlertDialog.Builder(this)
            .setTitle("Kindle Ana Ekran (Başlatıcı) Modu")
            .setMessage(msg)
            .setPositiveButton("Varsayılan Ana Ekran Yap") { _, _ ->
                BootStartupManager.setHomeLauncherAliasEnabled(this, true)
                refreshSettingsTabUi()
                Toast.makeText(
                    this,
                    "Açılan ekranda 'Başlangıç uygulaması' olarak 'E-Kitap Okuyucu'yu seçin",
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
            .setNeutralButton("Normal Ana Ekrana Dön") { _, _ ->
                BootStartupManager.setHomeLauncherAliasEnabled(this, false)
                refreshSettingsTabUi()
                Toast.makeText(this, "Normal Huawei ana ekranına dönüldü", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun showBootPermissionsDialog() {
        val overlayOk = BootStartupManager.hasOverlayPermission(this)
        val accessOk = BootStartupManager.isBootAccessibilityServiceEnabled(this)
        val batteryOk = BootStartupManager.isIgnoringBatteryOptimizations(this)
        val items = arrayOf(
            "${if (overlayOk) "✓" else "1."} Diğer Uygulamaların Üzerinde Göster (${if (overlayOk) "Verildi" else "Gerekli"})",
            "${if (accessOk) "✓" else "2."} Kesin Açılış Servisi — Erişilebilirlik (${if (accessOk) "Etkin" else "Önerilir"})",
            "${if (batteryOk) "✓" else "3."} Pil İyileştirmesini Yoksay (${if (batteryOk) "Verildi" else "Önerilir"})",
            "4. Pil > Uygulama Başlatma Ekranı (Varsa)"
        )
        AlertDialog.Builder(this)
            .setTitle("HarmonyOS Açılışta Başlatma İzinleri")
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
                            .setTitle("E-Kitap Okuyucu Açılış Servisi")
                            .setMessage(
                                "HarmonyOS güvenlik kısıtlamaları nedeniyle 'Uygulama Başlatma' menüsü gizli veya kilitli olsa bile, Erişilebilirlik Servisi her açılışta uygulamayı kesin olarak başlatır.\n\n" +
                                    "Açılacak ekranda:\n" +
                                    "1. 'Yüklü Servisler' (veya en altta 'E-Kitap Okuyucu Açılış Servisi') satırına dokunun.\n" +
                                    "2. Anahtarı 'Açık' konuma getirin."
                            )
                            .setPositiveButton("Erişilebilirlik Ayarlarını Aç") { _, _ ->
                                BootStartupManager.openAccessibilitySettings(this)
                            }
                            .setNegativeButton("İptal", null)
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
                            .setTitle("Pil > Uygulama Başlatma")
                            .setMessage(
                                "HarmonyOS üçüncü parti uygulamaların 'Uygulama Başlatma' ekranını doğrudan açmasını engeller.\n\n" +
                                    "Şimdi Pil ayarları açılacak. Orada 'Uygulama başlatma' satırı varsa girip E-Kitap Okuyucu için 'Otomatik yönet'i kapatın.\n\n" +
                                    "Not: MatePad Paper'da bu satır yoksa 1. ve 2. adımları (✓) yapmanız tek başına yeterlidir."
                            )
                            .setPositiveButton("Pil Ayarlarını Aç") { _, _ ->
                                BootStartupManager.openHuaweiBatterySettings(this)
                            }
                            .setNegativeButton("Kapat", null)
                            .show()
                    }
                }
            }
            .setNegativeButton("Tamam", null)
            .show()
    }

    private fun ensureDriveWriteReady(): Boolean {
        if (!auth.isSignedIn() || !auth.hasDriveWriteScope()) {
            AlertDialog.Builder(this)
                .setTitle("Google Drive Yazma İzni Gerekli")
                .setMessage("Drive klasörüne aktarım için Google Drive hesabınıza yazma izniyle giriş yapın.")
                .setPositiveButton("Drive'a Git") { _, _ ->
                    if (!auth.hasDriveWriteScope()) auth.signOut()
                    startActivity(Intent(this, DriveActivity::class.java))
                }
                .setNegativeButton("İptal", null)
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
                    val token = auth.getValidAccessToken() ?: throw IllegalStateException("Oturum geçersiz")
                    Result.success(DriveApiClient.listFolders(token, currentFolder.id))
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            if (res.isFailure) {
                Toast.makeText(this@MainActivity, res.exceptionOrNull()?.message ?: "Klasörler alınamadı", Toast.LENGTH_LONG).show()
                return@launch
            }
            val subfolders = res.getOrNull().orEmpty()
            val items = mutableListOf<String>()
            if (pathStack.size > 1) items.add("⬆ Üst Klasör")
            subfolders.forEach { items.add("📁 ${it.name}") }

            AlertDialog.Builder(this@MainActivity)
                .setTitle("Klasör Seç: ${pathStack.joinToString(" > ") { it.name }}")
                .setItems(items.toTypedArray()) { _, which ->
                    val hasUp = pathStack.size > 1
                    if (hasUp && which == 0) {
                        pickDriveFolder(pathStack.dropLast(1), onChosen)
                    } else {
                        val idx = if (hasUp) which - 1 else which
                        pickDriveFolder(pathStack + subfolders[idx], onChosen)
                    }
                }
                .setPositiveButton("Bu Klasöre Yükle") { _, _ -> onChosen(currentFolder) }
                .setNeutralButton("+ Yeni Klasör") { _, _ ->
                    val input = EditText(this@MainActivity).apply {
                        hint = "Yeni klasör adı"
                        setPadding(36, 24, 36, 24)
                    }
                    AlertDialog.Builder(this@MainActivity)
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
                                    pickDriveFolder(pathStack + cRes.getOrNull()!!, onChosen)
                                } else {
                                    Toast.makeText(this@MainActivity, cRes.exceptionOrNull()?.message ?: "Hata", Toast.LENGTH_LONG).show()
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

    private fun backupWhispersyncToDrive() {
        if (!ensureDriveWriteReady()) return
        Toast.makeText(this, "Okuma konumları ve notlar Drive'a yedekleniyor…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val token = auth.getValidAccessToken() ?: throw IllegalStateException("Oturum geçersiz")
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
                    Result.success(db.importSyncSnapshotJson(json))
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            Toast.makeText(
                this@MainActivity,
                if (res.isSuccess) "${res.getOrNull()} kitabın okuma konumu ve notları geri yüklendi!" else (res.exceptionOrNull()?.message ?: "Hata"),
                Toast.LENGTH_LONG
            ).show()
            reloadBooks()
        }
    }

    private fun startExportAllHighlightsToDrive() {
        val hasAny = db.getAllBooks().any { db.getHighlights(it.id).isNotEmpty() }
        if (!hasAny) {
            Toast.makeText(this, "Aktarılacak vurgu veya not bulunamadı", Toast.LENGTH_SHORT).show()
            return
        }
        if (!ensureDriveWriteReady()) return
        pickDriveFolder(listOf(DriveFolder("root", "Drive Ana Klasör"))) { folder ->
            Toast.makeText(this, "\"${folder.name}\" klasörüne yükleniyor…", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) {
                    try {
                        val token = auth.getValidAccessToken() ?: throw IllegalStateException("Oturum geçersiz")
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
                        Result.success("$totalHl alıntı \"$fileName\" olarak Drive'a yüklendi!")
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
                }
                Toast.makeText(
                    this@MainActivity,
                    res.getOrNull() ?: (res.exceptionOrNull()?.message ?: "Yükleme hatası"),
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
                    if (count == 0) throw IllegalStateException("Hiçbir kitapta vurgu veya not bulunamadı.")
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
                val targets = if (which == 0) all.filter { it.isFinished } else all.filter { maxOf(it.lastReadAt, it.addedAt) < cutoff }
                targets.forEach { db.deleteBook(it.id) }
                Toast.makeText(this, "${targets.size} kitap kitaplıktan kaldırıldı", Toast.LENGTH_SHORT).show()
                refreshSettingsTabUi()
                reloadBooks()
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
                    pinUnlocked = true
                    Toast.makeText(this, "PIN şifresi etkinleştirildi", Toast.LENGTH_SHORT).show()
                }
                refreshSettingsTabUi()
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun showPersonalInfoDialog() {
        val input = EditText(this).apply {
            setText(ReaderSettings.getOwnerInfo(this@MainActivity))
            hint = "Ad Soyad / E-posta / Telefon"
            minLines = 2
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("Kişisel İletişim Bilgisi")
            .setMessage("Cihaz kaybolursa bulan kişinin göreceği iletişim notu:")
            .setView(input)
            .setPositiveButton("Kaydet") { _, _ ->
                ReaderSettings.setOwnerInfo(this, input.text.toString())
                refreshOwnerBanner()
                refreshSettingsTabUi()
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

    // --- HOME & LIBRARY LOGIC ---

    private fun setFilter(filter: Filter) {
        currentFilter = filter
        val chips = mapOf(
            Filter.ALL to binding.chipAll,
            Filter.EPUB to binding.chipEpub,
            Filter.PDF to binding.chipPdf,
            Filter.UNREAD to binding.chipUnread,
            Filter.FINISHED to binding.chipFinished
        )
        chips.forEach { (f, view) ->
            val selected = f == filter
            view.setBackgroundResource(
                if (selected) R.drawable.bg_eink_chip_selected else R.drawable.bg_eink_chip_unselected
            )
            view.setTextColor(
                ContextCompat.getColor(this, if (selected) R.color.eink_white else R.color.eink_black)
            )
        }
        applyLibraryFilters()
    }

    private fun updateCollectionButtonUi() {
        val active = selectedCollectionId != null
        binding.btnCollectionFilter.text = if (active) "📁 $selectedCollectionName" else tr("Koleksiyonlar", "Collections")
        binding.btnCollectionFilter.setBackgroundResource(
            if (active) R.drawable.bg_eink_chip_selected else R.drawable.bg_eink_chip_unselected
        )
        binding.btnCollectionFilter.setTextColor(
            ContextCompat.getColor(this, if (active) R.color.eink_white else R.color.eink_black)
        )
    }

    private fun showCollectionsFilterDialog() {
        val collections = db.getCollections()
        val items = mutableListOf(
            "Tüm Koleksiyonlar (Filtreyi Temizle)",
            "+ Yeni Koleksiyon Oluştur"
        )
        collections.forEach { c ->
            val count = db.getBookIdsInCollection(c.id).size
            items.add("📁 ${c.name} ($count)")
        }

        AlertDialog.Builder(this)
            .setTitle("Koleksiyonlar")
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> {
                        selectedCollectionId = null
                        selectedCollectionName = null
                        collectionBookIds = emptySet()
                        updateCollectionButtonUi()
                        applyLibraryFilters()
                    }
                    1 -> showCreateCollectionDialog()
                    else -> {
                        val chosen = collections[which - 2]
                        selectedCollectionId = chosen.id
                        selectedCollectionName = chosen.name
                        collectionBookIds = db.getBookIdsInCollection(chosen.id)
                        updateCollectionButtonUi()
                        applyLibraryFilters()
                    }
                }
            }
            .setNeutralButton("Koleksiyon Sil") { _, _ ->
                if (collections.isEmpty()) return@setNeutralButton
                val names = collections.map { it.name }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("Silinecek Koleksiyon")
                    .setItems(names) { _, idx ->
                        val del = collections[idx]
                        db.deleteCollection(del.id)
                        if (selectedCollectionId == del.id) {
                            selectedCollectionId = null
                            selectedCollectionName = null
                            collectionBookIds = emptySet()
                            updateCollectionButtonUi()
                        }
                        applyLibraryFilters()
                    }
                    .show()
            }
            .show()
    }

    private fun showCreateCollectionDialog(onCreated: (() -> Unit)? = null) {
        val input = EditText(this).apply {
            hint = "Koleksiyon adı (ör. Roman, Tarih, İş)"
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("Yeni Koleksiyon")
            .setView(input)
            .setPositiveButton("Oluştur") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    db.createCollection(name)
                    Toast.makeText(this, "\"$name\" koleksiyonu oluşturuldu", Toast.LENGTH_SHORT).show()
                    onCreated?.invoke()
                }
            }
            .setNegativeButton("İptal", null)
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
            .setTitle("Koleksiyonlara Ata: ${book.title}")
            .setMultiChoiceItems(names, checked) { _, which, isChecked ->
                db.assignBookToCollection(book.id, collections[which].id, isChecked)
            }
            .setPositiveButton("Tamam") { _, _ ->
                selectedCollectionId?.let { collectionBookIds = db.getBookIdsInCollection(it) }
                applyLibraryFilters()
            }
            .setNeutralButton("+ Yeni Koleksiyon") { _, _ ->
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
            applyLibraryFilters()
            maybeOpenLastBookAfterBoot()
        }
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
        binding.heroFormatBadge.text = heroBook.format.label
        val pct = heroBook.progress.toInt().coerceIn(0, 100)
        binding.heroProgressBar.progress = pct
        binding.heroProgressText.text = if (heroBook.isFinished) {
            tr("Tamamlandı", "Completed")
        } else {
            tr("%$pct okundu", "$pct% read")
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
        filtered = when (currentFilter) {
            Filter.ALL -> filtered
            Filter.EPUB -> filtered.filter { it.format == BookFormat.EPUB }
            Filter.PDF -> filtered.filter { it.format == BookFormat.PDF }
            Filter.UNREAD -> filtered.filter { !it.isFinished && it.progress < 1f }
            Filter.FINISHED -> filtered.filter { it.isFinished }
        }
        filtered = when (currentSort) {
            Sort.RECENT -> filtered.sortedByDescending { maxOf(it.lastReadAt, it.addedAt) }
            Sort.TITLE -> filtered.sortedBy { it.title.lowercase() }
            Sort.AUTHOR -> filtered.sortedBy { it.author.lowercase() }
        }

        libraryAdapter.submitList(filtered)
        binding.libraryEmptyText.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        binding.libraryRecyclerView.visibility = if (filtered.isEmpty()) View.GONE else View.VISIBLE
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
        Toast.makeText(this, "Klasörler taranıyor…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val count = withContext(Dispatchers.IO) {
                BookImporter.scanDeviceFolders(this@MainActivity, db)
            }
            Toast.makeText(
                this@MainActivity,
                if (count > 0) "$count yeni kitap eklendi" else "Yeni kitap bulunamadı",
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
            tr("Okundu Olarak İşaretle", "Mark as Finished")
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
                .append(if (LocaleHelper.isEnglish(this@MainActivity)) "%\n" else "\n")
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
    private enum class Filter { ALL, EPUB, PDF, UNREAD, FINISHED }
    private enum class Sort { RECENT, TITLE, AUTHOR }

    companion object {
        private var coldBootChecked = false
    }
}
