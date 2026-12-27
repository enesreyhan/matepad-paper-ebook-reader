package com.paperreader.kindle.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.paperreader.kindle.model.Book
import com.paperreader.kindle.model.BookCollection
import com.paperreader.kindle.model.BookFormat
import com.paperreader.kindle.model.Bookmark
import com.paperreader.kindle.model.Highlight
import com.paperreader.kindle.model.PdfStroke
import com.paperreader.kindle.model.VocabularyEntry
import org.json.JSONArray
import org.json.JSONObject

class LibraryDatabase(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DB_NAME,
    null,
    DB_VERSION
) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE books (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                author TEXT NOT NULL,
                file_path TEXT NOT NULL UNIQUE,
                format TEXT NOT NULL,
                cover_path TEXT,
                current_chapter INTEGER NOT NULL DEFAULT 0,
                current_page INTEGER NOT NULL DEFAULT 0,
                total_pages INTEGER NOT NULL DEFAULT 0,
                progress REAL NOT NULL DEFAULT 0,
                last_read_at INTEGER NOT NULL DEFAULT 0,
                added_at INTEGER NOT NULL DEFAULT 0,
                is_finished INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE bookmarks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                book_id INTEGER NOT NULL,
                chapter_index INTEGER NOT NULL DEFAULT 0,
                page_index INTEGER NOT NULL DEFAULT 0,
                label TEXT NOT NULL,
                created_at INTEGER NOT NULL DEFAULT 0,
                FOREIGN KEY(book_id) REFERENCES books(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        createV2Tables(db)
        createV3Tables(db)
        createIndexes(db)
    }

    private fun createV2Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS highlights (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                book_id INTEGER NOT NULL,
                chapter_index INTEGER NOT NULL DEFAULT 0,
                page_index INTEGER NOT NULL DEFAULT 0,
                chapter_title TEXT NOT NULL DEFAULT '',
                selected_text TEXT NOT NULL,
                note TEXT NOT NULL DEFAULT '',
                style TEXT NOT NULL DEFAULT 'shade',
                rects_json TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL DEFAULT 0,
                FOREIGN KEY(book_id) REFERENCES books(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
    }

    private fun createV3Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS pdf_strokes (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                book_id INTEGER NOT NULL,
                page_index INTEGER NOT NULL,
                tool TEXT NOT NULL DEFAULT 'pen',
                stroke_width REAL NOT NULL DEFAULT 3.0,
                points_json TEXT NOT NULL,
                created_at INTEGER NOT NULL DEFAULT 0,
                FOREIGN KEY(book_id) REFERENCES books(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS vocabulary (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                word TEXT NOT NULL,
                definition TEXT NOT NULL,
                translation TEXT NOT NULL DEFAULT '',
                book_title TEXT NOT NULL DEFAULT '',
                context_sentence TEXT NOT NULL DEFAULT '',
                mastered INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS collections (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL UNIQUE,
                created_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS book_collections (
                book_id INTEGER NOT NULL,
                collection_id INTEGER NOT NULL,
                PRIMARY KEY(book_id, collection_id),
                FOREIGN KEY(book_id) REFERENCES books(id) ON DELETE CASCADE,
                FOREIGN KEY(collection_id) REFERENCES collections(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
    }

    private fun createIndexes(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_bookmarks_book_pos ON bookmarks(book_id, chapter_index, page_index)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_highlights_book_chapter ON highlights(book_id, chapter_index)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_highlights_book_page ON highlights(book_id, page_index)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_pdf_strokes_book_page ON pdf_strokes(book_id, page_index)")
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        db.enableWriteAheadLogging()
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createV2Tables(db)
        }
        if (oldVersion < 3) {
            createV3Tables(db)
        }
        if (oldVersion < 4) {
            try {
                db.execSQL("ALTER TABLE highlights ADD COLUMN rects_json TEXT NOT NULL DEFAULT ''")
            } catch (_: Exception) {
            }
        }
        if (oldVersion < 5) {
            createIndexes(db)
        }
    }

    // --- Books ---

    fun insertOrIgnoreBook(book: Book): Long {
        val existing = getBookByPath(book.filePath)
        if (existing != null) return existing.id
        val values = ContentValues().apply {
            put("title", book.title)
            put("author", book.author)
            put("file_path", book.filePath)
            put("format", book.format.name)
            put("cover_path", book.coverPath)
            put("current_chapter", book.currentChapter)
            put("current_page", book.currentPage)
            put("total_pages", book.totalPages)
            put("progress", book.progress)
            put("last_read_at", book.lastReadAt)
            put("added_at", book.addedAt)
            put("is_finished", if (book.isFinished) 1 else 0)
        }
        return writableDatabase.insert("books", null, values)
    }

    fun getAllBooks(): List<Book> {
        val list = mutableListOf<Book>()
        readableDatabase.rawQuery(
            "SELECT * FROM books ORDER BY CASE WHEN last_read_at > 0 THEN last_read_at ELSE added_at END DESC",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(cursorToBook(cursor))
            }
        }
        return list
    }

    fun getBookById(id: Long): Book? {
        readableDatabase.rawQuery("SELECT * FROM books WHERE id = ?", arrayOf(id.toString())).use { cursor ->
            return if (cursor.moveToFirst()) cursorToBook(cursor) else null
        }
    }

    fun getBookByPath(path: String): Book? {
        readableDatabase.rawQuery("SELECT * FROM books WHERE file_path = ?", arrayOf(path)).use { cursor ->
            return if (cursor.moveToFirst()) cursorToBook(cursor) else null
        }
    }

    fun updateReadingProgress(
        bookId: Long,
        chapterIndex: Int,
        pageIndex: Int,
        totalPages: Int,
        progress: Float,
        markFinished: Boolean = false
    ) {
        val clamped = progress.coerceIn(0f, 100f)
        val values = ContentValues().apply {
            put("current_chapter", chapterIndex)
            put("current_page", pageIndex)
            put("total_pages", totalPages)
            put("progress", clamped)
            put("last_read_at", System.currentTimeMillis())
            if (markFinished) {
                put("is_finished", 1)
            }
        }
        writableDatabase.update("books", values, "id = ?", arrayOf(bookId.toString()))
    }

    fun setBookFinished(bookId: Long, finished: Boolean) {
        val values = ContentValues().apply {
            put("is_finished", if (finished) 1 else 0)
            if (finished) put("progress", 100f)
        }
        writableDatabase.update("books", values, "id = ?", arrayOf(bookId.toString()))
    }

    fun deleteBook(bookId: Long) {
        writableDatabase.delete("books", "id = ?", arrayOf(bookId.toString()))
    }

    // --- Bookmarks ---

    fun getBookmarks(bookId: Long): List<Bookmark> {
        val list = mutableListOf<Bookmark>()
        readableDatabase.rawQuery(
            "SELECT * FROM bookmarks WHERE book_id = ? ORDER BY chapter_index ASC, page_index ASC",
            arrayOf(bookId.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(
                    Bookmark(
                        id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
                        bookId = cursor.getLong(cursor.getColumnIndexOrThrow("book_id")),
                        chapterIndex = cursor.getInt(cursor.getColumnIndexOrThrow("chapter_index")),
                        pageIndex = cursor.getInt(cursor.getColumnIndexOrThrow("page_index")),
                        label = cursor.getString(cursor.getColumnIndexOrThrow("label")),
                        createdAt = cursor.getLong(cursor.getColumnIndexOrThrow("created_at"))
                    )
                )
            }
        }
        return list
    }

    fun addBookmark(bookmark: Bookmark): Long {
        val values = ContentValues().apply {
            put("book_id", bookmark.bookId)
            put("chapter_index", bookmark.chapterIndex)
            put("page_index", bookmark.pageIndex)
            put("label", bookmark.label)
            put("created_at", bookmark.createdAt)
        }
        return writableDatabase.insert("bookmarks", null, values)
    }

    fun deleteBookmark(bookmarkId: Long) {
        writableDatabase.delete("bookmarks", "id = ?", arrayOf(bookmarkId.toString()))
    }

    fun findBookmark(bookId: Long, chapterIndex: Int, pageIndex: Int): Bookmark? {
        readableDatabase.rawQuery(
            "SELECT * FROM bookmarks WHERE book_id = ? AND chapter_index = ? AND page_index = ? LIMIT 1",
            arrayOf(bookId.toString(), chapterIndex.toString(), pageIndex.toString())
        ).use { cursor ->
            return if (cursor.moveToFirst()) {
                Bookmark(
                    id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
                    bookId = cursor.getLong(cursor.getColumnIndexOrThrow("book_id")),
                    chapterIndex = cursor.getInt(cursor.getColumnIndexOrThrow("chapter_index")),
                    pageIndex = cursor.getInt(cursor.getColumnIndexOrThrow("page_index")),
                    label = cursor.getString(cursor.getColumnIndexOrThrow("label")),
                    createdAt = cursor.getLong(cursor.getColumnIndexOrThrow("created_at"))
                )
            } else null
        }
    }

    // --- Highlights & Notes ---

    fun addHighlight(highlight: Highlight): Long {
        val values = ContentValues().apply {
            put("book_id", highlight.bookId)
            put("chapter_index", highlight.chapterIndex)
            put("page_index", highlight.pageIndex)
            put("chapter_title", highlight.chapterTitle)
            put("selected_text", highlight.selectedText)
            put("note", highlight.note)
            put("style", highlight.style)
            put("rects_json", highlight.rectsJson)
            put("created_at", highlight.createdAt)
        }
        return writableDatabase.insert("highlights", null, values)
    }

    fun updateHighlight(id: Long, note: String, style: String) {
        val values = ContentValues().apply {
            put("note", note)
            put("style", style)
        }
        writableDatabase.update("highlights", values, "id = ?", arrayOf(id.toString()))
    }

    fun deleteHighlight(id: Long) {
        writableDatabase.delete("highlights", "id = ?", arrayOf(id.toString()))
    }

    fun getHighlights(bookId: Long): List<Highlight> {
        val list = mutableListOf<Highlight>()
        readableDatabase.rawQuery(
            "SELECT * FROM highlights WHERE book_id = ? ORDER BY chapter_index ASC, page_index ASC, created_at ASC",
            arrayOf(bookId.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(cursorToHighlight(cursor))
            }
        }
        return list
    }

    fun getHighlightsForChapter(bookId: Long, chapterIndex: Int): List<Highlight> {
        val list = mutableListOf<Highlight>()
        readableDatabase.rawQuery(
            "SELECT * FROM highlights WHERE book_id = ? AND chapter_index = ? ORDER BY created_at ASC",
            arrayOf(bookId.toString(), chapterIndex.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(cursorToHighlight(cursor))
            }
        }
        return list
    }

    fun getHighlightsForPage(bookId: Long, pageIndex: Int): List<Highlight> {
        val list = mutableListOf<Highlight>()
        readableDatabase.rawQuery(
            "SELECT * FROM highlights WHERE book_id = ? AND page_index = ? ORDER BY created_at ASC",
            arrayOf(bookId.toString(), pageIndex.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(cursorToHighlight(cursor))
            }
        }
        return list
    }

    fun getTotalHighlightCount(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM highlights", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    // --- PDF Stylus Strokes ---

    fun getPdfStrokes(bookId: Long, pageIndex: Int): List<PdfStroke> {
        val list = mutableListOf<PdfStroke>()
        readableDatabase.rawQuery(
            "SELECT * FROM pdf_strokes WHERE book_id = ? AND page_index = ? ORDER BY id ASC",
            arrayOf(bookId.toString(), pageIndex.toString())
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    PdfStroke(
                        id = c.getLong(c.getColumnIndexOrThrow("id")),
                        bookId = bookId,
                        pageIndex = pageIndex,
                        tool = c.getString(c.getColumnIndexOrThrow("tool")),
                        strokeWidth = c.getFloat(c.getColumnIndexOrThrow("stroke_width")),
                        points = PdfStroke.parsePointsJson(c.getString(c.getColumnIndexOrThrow("points_json")))
                    )
                )
            }
        }
        return list
    }

    fun replacePdfStrokesForPage(bookId: Long, pageIndex: Int, strokes: List<PdfStroke>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("pdf_strokes", "book_id = ? AND page_index = ?", arrayOf(bookId.toString(), pageIndex.toString()))
            for (s in strokes) {
                val v = ContentValues().apply {
                    put("book_id", bookId)
                    put("page_index", pageIndex)
                    put("tool", s.tool)
                    put("stroke_width", s.strokeWidth)
                    put("points_json", s.toPointsJson())
                    put("created_at", System.currentTimeMillis())
                }
                db.insert("pdf_strokes", null, v)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getAnnotatedPdfPages(bookId: Long): List<Int> {
        val pages = mutableListOf<Int>()
        readableDatabase.rawQuery(
            "SELECT DISTINCT page_index FROM pdf_strokes WHERE book_id = ? ORDER BY page_index ASC",
            arrayOf(bookId.toString())
        ).use { c ->
            while (c.moveToNext()) pages.add(c.getInt(0))
        }
        return pages
    }

    // --- Vocabulary Builder ---

    fun addVocabulary(entry: VocabularyEntry): Long {
        val v = ContentValues().apply {
            put("word", entry.word.trim())
            put("definition", entry.definition.trim())
            put("translation", entry.translation.trim())
            put("book_title", entry.bookTitle)
            put("context_sentence", entry.contextSentence)
            put("mastered", if (entry.mastered) 1 else 0)
            put("created_at", entry.createdAt)
        }
        return writableDatabase.insert("vocabulary", null, v)
    }

    fun getAllVocabulary(): List<VocabularyEntry> {
        val list = mutableListOf<VocabularyEntry>()
        readableDatabase.rawQuery("SELECT * FROM vocabulary ORDER BY created_at DESC", null).use { c ->
            while (c.moveToNext()) {
                list.add(
                    VocabularyEntry(
                        id = c.getLong(c.getColumnIndexOrThrow("id")),
                        word = c.getString(c.getColumnIndexOrThrow("word")),
                        definition = c.getString(c.getColumnIndexOrThrow("definition")),
                        translation = c.getString(c.getColumnIndexOrThrow("translation")),
                        bookTitle = c.getString(c.getColumnIndexOrThrow("book_title")),
                        contextSentence = c.getString(c.getColumnIndexOrThrow("context_sentence")),
                        mastered = c.getInt(c.getColumnIndexOrThrow("mastered")) == 1,
                        createdAt = c.getLong(c.getColumnIndexOrThrow("created_at"))
                    )
                )
            }
        }
        return list
    }

    fun setVocabularyMastered(id: Long, mastered: Boolean) {
        val v = ContentValues().apply { put("mastered", if (mastered) 1 else 0) }
        writableDatabase.update("vocabulary", v, "id = ?", arrayOf(id.toString()))
    }

    fun deleteVocabulary(id: Long) {
        writableDatabase.delete("vocabulary", "id = ?", arrayOf(id.toString()))
    }

    fun getTotalVocabularyCount(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM vocabulary", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    // --- Collections ---

    fun getCollections(): List<BookCollection> {
        val list = mutableListOf<BookCollection>()
        readableDatabase.rawQuery("SELECT * FROM collections ORDER BY name COLLATE NOCASE ASC", null).use { c ->
            while (c.moveToNext()) {
                list.add(
                    BookCollection(
                        id = c.getLong(c.getColumnIndexOrThrow("id")),
                        name = c.getString(c.getColumnIndexOrThrow("name")),
                        createdAt = c.getLong(c.getColumnIndexOrThrow("created_at"))
                    )
                )
            }
        }
        return list
    }

    fun createCollection(name: String): Long {
        val v = ContentValues().apply {
            put("name", name.trim())
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insertWithOnConflict("collections", null, v, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun deleteCollection(id: Long) {
        writableDatabase.delete("collections", "id = ?", arrayOf(id.toString()))
    }

    fun assignBookToCollection(bookId: Long, collectionId: Long, assigned: Boolean) {
        if (assigned) {
            val v = ContentValues().apply {
                put("book_id", bookId)
                put("collection_id", collectionId)
            }
            writableDatabase.insertWithOnConflict("book_collections", null, v, SQLiteDatabase.CONFLICT_IGNORE)
        } else {
            writableDatabase.delete(
                "book_collections",
                "book_id = ? AND collection_id = ?",
                arrayOf(bookId.toString(), collectionId.toString())
            )
        }
    }

    fun getCollectionIdsForBook(bookId: Long): Set<Long> {
        val set = mutableSetOf<Long>()
        readableDatabase.rawQuery(
            "SELECT collection_id FROM book_collections WHERE book_id = ?",
            arrayOf(bookId.toString())
        ).use { c ->
            while (c.moveToNext()) set.add(c.getLong(0))
        }
        return set
    }

    fun getBookIdsInCollection(collectionId: Long): Set<Long> {
        val set = mutableSetOf<Long>()
        readableDatabase.rawQuery(
            "SELECT book_id FROM book_collections WHERE collection_id = ?",
            arrayOf(collectionId.toString())
        ).use { c ->
            while (c.moveToNext()) set.add(c.getLong(0))
        }
        return set
    }

    // --- Whispersync-style JSON Backup / Restore ---

    fun exportSyncSnapshotJson(): String {
        val root = JSONObject()
        val booksArr = JSONArray()
        for (b in getAllBooks()) {
            val bObj = JSONObject().apply {
                put("title", b.title)
                put("author", b.author)
                put("currentChapter", b.currentChapter)
                put("currentPage", b.currentPage)
                put("progress", b.progress.toDouble())
                put("isFinished", b.isFinished)
                val hlArr = JSONArray()
                for (h in getHighlights(b.id)) {
                    hlArr.put(
                        JSONObject().apply {
                            put("chapterIndex", h.chapterIndex)
                            put("pageIndex", h.pageIndex)
                            put("chapterTitle", h.chapterTitle)
                            put("selectedText", h.selectedText)
                            put("note", h.note)
                            put("style", h.style)
                            put("rectsJson", h.rectsJson)
                            put("createdAt", h.createdAt)
                        }
                    )
                }
                put("highlights", hlArr)
            }
            booksArr.put(bObj)
        }
        root.put("books", booksArr)
        root.put("exportedAt", System.currentTimeMillis())
        return root.toString(2)
    }

    fun importSyncSnapshotJson(jsonStr: String): Int {
        val root = JSONObject(jsonStr)
        val booksArr = root.optJSONArray("books") ?: return 0
        val localByTitle = getAllBooks().associateBy { it.title.lowercase().trim() }
        var restoredBooks = 0
        for (i in 0 until booksArr.length()) {
            val bObj = booksArr.getJSONObject(i)
            val titleKey = bObj.optString("title", "").lowercase().trim()
            val local = localByTitle[titleKey] ?: continue
            updateReadingProgress(
                bookId = local.id,
                chapterIndex = bObj.optInt("currentChapter", local.currentChapter),
                pageIndex = bObj.optInt("currentPage", local.currentPage),
                totalPages = local.totalPages,
                progress = bObj.optDouble("progress", local.progress.toDouble()).toFloat()
            )
            if (bObj.optBoolean("isFinished", false)) {
                setBookFinished(local.id, true)
            }
            val existingQuotes = getHighlights(local.id).map { it.selectedText }.toSet()
            val hlArr = bObj.optJSONArray("highlights")
            if (hlArr != null) {
                for (j in 0 until hlArr.length()) {
                    val hObj = hlArr.getJSONObject(j)
                    val quote = hObj.optString("selectedText", "")
                    if (quote.isNotBlank() && quote !in existingQuotes) {
                        addHighlight(
                            Highlight(
                                bookId = local.id,
                                chapterIndex = hObj.optInt("chapterIndex", 0),
                                pageIndex = hObj.optInt("pageIndex", 0),
                                chapterTitle = hObj.optString("chapterTitle", ""),
                                selectedText = quote,
                                note = hObj.optString("note", ""),
                                style = hObj.optString("style", Highlight.STYLE_SHADE),
                                rectsJson = hObj.optString("rectsJson", ""),
                                createdAt = hObj.optLong("createdAt", System.currentTimeMillis())
                            )
                        )
                    }
                }
            }
            restoredBooks++
        }
        return restoredBooks
    }

    private fun cursorToHighlight(c: Cursor): Highlight {
        val rectsIdx = c.getColumnIndex("rects_json")
        return Highlight(
            id = c.getLong(c.getColumnIndexOrThrow("id")),
            bookId = c.getLong(c.getColumnIndexOrThrow("book_id")),
            chapterIndex = c.getInt(c.getColumnIndexOrThrow("chapter_index")),
            pageIndex = c.getInt(c.getColumnIndexOrThrow("page_index")),
            chapterTitle = c.getString(c.getColumnIndexOrThrow("chapter_title")),
            selectedText = c.getString(c.getColumnIndexOrThrow("selected_text")),
            note = c.getString(c.getColumnIndexOrThrow("note")),
            style = c.getString(c.getColumnIndexOrThrow("style")),
            rectsJson = if (rectsIdx >= 0) c.getString(rectsIdx).orEmpty() else "",
            createdAt = c.getLong(c.getColumnIndexOrThrow("created_at"))
        )
    }

    private fun cursorToBook(c: Cursor): Book {
        return Book(
            id = c.getLong(c.getColumnIndexOrThrow("id")),
            title = c.getString(c.getColumnIndexOrThrow("title")),
            author = c.getString(c.getColumnIndexOrThrow("author")),
            filePath = c.getString(c.getColumnIndexOrThrow("file_path")),
            format = BookFormat.valueOf(c.getString(c.getColumnIndexOrThrow("format"))),
            coverPath = c.getString(c.getColumnIndexOrThrow("cover_path")),
            currentChapter = c.getInt(c.getColumnIndexOrThrow("current_chapter")),
            currentPage = c.getInt(c.getColumnIndexOrThrow("current_page")),
            totalPages = c.getInt(c.getColumnIndexOrThrow("total_pages")),
            progress = c.getFloat(c.getColumnIndexOrThrow("progress")),
            lastReadAt = c.getLong(c.getColumnIndexOrThrow("last_read_at")),
            addedAt = c.getLong(c.getColumnIndexOrThrow("added_at")),
            isFinished = c.getInt(c.getColumnIndexOrThrow("is_finished")) == 1
        )
    }

    companion object {
        private const val DB_NAME = "paper_reader.db"
        private const val DB_VERSION = 5

        @Volatile
        private var instance: LibraryDatabase? = null

        fun getInstance(context: Context): LibraryDatabase {
            return instance ?: synchronized(this) {
                instance ?: LibraryDatabase(context.applicationContext).also { instance = it }
            }
        }
    }
}
