package com.paperreader.kindle.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.paperreader.kindle.R
import com.paperreader.kindle.model.Book
import com.paperreader.kindle.util.LocaleHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class BookAdapter(
    private val scope: CoroutineScope,
    private val onClick: (Book) -> Unit,
    private val onLongClick: (Book) -> Unit
) : RecyclerView.Adapter<BookAdapter.BookViewHolder>() {

    private val items = mutableListOf<Book>()
    var isGridMode: Boolean = true
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    fun submitList(newBooks: List<Book>) {
        val oldBooks = items.toList()
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldBooks.size
            override fun getNewListSize(): Int = newBooks.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                oldBooks[oldItemPosition].id == newBooks[newItemPosition].id
            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                oldBooks[oldItemPosition] == newBooks[newItemPosition]
        })
        items.clear()
        items.addAll(newBooks)
        diff.dispatchUpdatesTo(this)
    }

    override fun getItemViewType(position: Int): Int = if (isGridMode) VIEW_GRID else VIEW_LIST

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): BookViewHolder {
        val layoutRes = if (viewType == VIEW_GRID) R.layout.item_book_grid else R.layout.item_book_list
        val view = LayoutInflater.from(parent.context).inflate(layoutRes, parent, false)
        return BookViewHolder(view, viewType == VIEW_GRID)
    }

    override fun onBindViewHolder(holder: BookViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun onViewRecycled(holder: BookViewHolder) {
        holder.cancelCoverLoad()
        super.onViewRecycled(holder)
    }

    override fun getItemCount(): Int = items.size

    inner class BookViewHolder(
        itemView: View,
        private val gridCard: Boolean
    ) : RecyclerView.ViewHolder(itemView) {
        private val coverImage: ImageView = itemView.findViewById(R.id.bookCoverImage)
        private val coverFallback: TextView = itemView.findViewById(R.id.bookCoverFallback)
        private val formatBadge: TextView = itemView.findViewById(R.id.bookFormatBadge)
        private val newBadge: TextView? = itemView.findViewById(R.id.bookNewBadge)
        private val moreBtn: View? = itemView.findViewById(R.id.btnBookMore)
        private val titleText: TextView = itemView.findViewById(R.id.bookTitle)
        private val authorText: TextView = itemView.findViewById(R.id.bookAuthor)
        private val progressBar: ProgressBar = itemView.findViewById(R.id.bookProgressBar)
        private val statusText: TextView = itemView.findViewById(R.id.bookStatusText)
        private var coverJob: Job? = null
        private var boundCoverPath: String? = null

        fun cancelCoverLoad() {
            coverJob?.cancel()
            coverJob = null
            boundCoverPath = null
        }

        fun bind(book: Book) {
            val ctx = itemView.context
            titleText.text = if (!gridCard && book.author.isNotBlank() && !book.title.contains(book.author, ignoreCase = true)) {
                "${book.author} - ${book.title}"
            } else {
                book.title
            }
            authorText.text = book.author

            if (gridCard) {
                formatBadge.text = book.format.label
            } else {
                val docWord = LocaleHelper.t(ctx, "Belge", "Document")
                formatBadge.text = "$docWord · ${book.format.label}"
            }

            val pct = book.progress.toInt().coerceIn(0, 100)
            val isNew = !book.isFinished && book.lastReadAt == 0L && pct == 0
            progressBar.progress = if (book.isFinished) 100 else pct

            if (isNew) {
                newBadge?.text = LocaleHelper.t(ctx, "Yeni", "New")
                newBadge?.visibility = View.VISIBLE
                if (!gridCard) {
                    progressBar.visibility = View.GONE
                    statusText.visibility = View.GONE
                } else {
                    progressBar.visibility = View.VISIBLE
                    statusText.visibility = View.VISIBLE
                    statusText.text = LocaleHelper.t(ctx, "Yeni", "New")
                }
            } else {
                newBadge?.visibility = View.GONE
                progressBar.visibility = View.VISIBLE
                statusText.visibility = View.VISIBLE
                statusText.text = when {
                    book.isFinished -> LocaleHelper.t(ctx, "Okundu", "Read")
                    gridCard -> if (LocaleHelper.isEnglish(ctx)) "$pct%" else "%$pct"
                    else -> if (LocaleHelper.isEnglish(ctx)) "${pct.coerceAtLeast(1)}% Read" else "%${pct.coerceAtLeast(1)} Okundu"
                }
            }

            coverJob?.cancel()
            val path = book.coverPath
            boundCoverPath = path
            val maxW = if (gridCard) 360 else 160
            val maxH = if (gridCard) 560 else 250
            val cached = getCachedCover(path, maxW)
            if (cached != null) {
                coverImage.setImageBitmap(cached)
                coverImage.visibility = View.VISIBLE
                coverFallback.visibility = View.GONE
            } else {
                coverImage.setImageDrawable(null)
                coverImage.visibility = View.GONE
                coverFallback.text = book.title
                coverFallback.visibility = View.VISIBLE
                if (!path.isNullOrBlank()) {
                    coverJob = scope.launch {
                        val decoded = loadCoverAsync(path, maxW, maxH)
                        if (boundCoverPath == path && decoded != null) {
                            coverImage.setImageBitmap(decoded)
                            coverImage.visibility = View.VISIBLE
                            coverFallback.visibility = View.GONE
                        }
                    }
                }
            }

            itemView.setOnClickListener { onClick(book) }
            itemView.setOnLongClickListener {
                onLongClick(book)
                true
            }
            moreBtn?.setOnClickListener { onLongClick(book) }
        }
    }

    companion object {
        private const val VIEW_GRID = 0
        private const val VIEW_LIST = 1

        private val coverCache = object : LruCache<String, Bitmap>(8 * 1024) {
            override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
        }

        internal fun calculateInSampleSize(
            srcWidth: Int,
            srcHeight: Int,
            reqWidth: Int,
            reqHeight: Int
        ): Int {
            if (srcWidth <= 0 || srcHeight <= 0 || reqWidth <= 0 || reqHeight <= 0) return 1
            var inSampleSize = 1
            if (srcHeight > reqHeight || srcWidth > reqWidth) {
                val halfHeight = srcHeight / 2
                val halfWidth = srcWidth / 2
                while (halfHeight / inSampleSize >= reqHeight && halfWidth / inSampleSize >= reqWidth) {
                    inSampleSize *= 2
                }
            }
            return inSampleSize
        }

        fun getCachedCover(path: String?, maxWidthPx: Int): Bitmap? {
            if (path.isNullOrBlank()) return null
            return coverCache.get("$path@$maxWidthPx")?.takeIf { !it.isRecycled }
        }

        suspend fun loadCoverAsync(path: String?, maxWidthPx: Int, maxHeightPx: Int): Bitmap? {
            if (path.isNullOrBlank()) return null
            getCachedCover(path, maxWidthPx)?.let { return it }
            return withContext(Dispatchers.IO) {
                val file = File(path)
                if (!file.exists()) return@withContext null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, bounds)
                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = calculateInSampleSize(
                        bounds.outWidth,
                        bounds.outHeight,
                        maxWidthPx,
                        maxHeightPx
                    )
                }
                val bmp = BitmapFactory.decodeFile(path, decodeOpts) ?: return@withContext null
                coverCache.put("$path@$maxWidthPx", bmp)
                bmp
            }
        }
    }
}
