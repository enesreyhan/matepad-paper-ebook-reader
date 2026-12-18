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
import androidx.recyclerview.widget.RecyclerView
import com.paperreader.kindle.R
import com.paperreader.kindle.model.Book
import com.paperreader.kindle.util.LocaleHelper
import java.io.File

class BookAdapter(
    private val onClick: (Book) -> Unit,
    private val onLongClick: (Book) -> Unit
) : RecyclerView.Adapter<BookAdapter.BookViewHolder>() {

    private val items = mutableListOf<Book>()
    var isGridMode: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

    private val coverCache = object : LruCache<String, Bitmap>(24) {}

    fun submitList(books: List<Book>) {
        items.clear()
        items.addAll(books)
        notifyDataSetChanged()
    }

    override fun getItemViewType(position: Int): Int {
        return if (isGridMode) VIEW_GRID else VIEW_LIST
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): BookViewHolder {
        val layout = if (viewType == VIEW_GRID) R.layout.item_book_grid else R.layout.item_book_list
        val view = LayoutInflater.from(parent.context).inflate(layout, parent, false)
        LocaleHelper.localizeViewTree(view)
        return BookViewHolder(view)
    }

    override fun onBindViewHolder(holder: BookViewHolder, position: Int) {
        val book = items[position]
        holder.bind(book)
    }

    override fun getItemCount(): Int = items.size

    inner class BookViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val coverImage: ImageView = itemView.findViewById(R.id.bookCoverImage)
        private val coverFallback: TextView = itemView.findViewById(R.id.bookCoverFallback)
        private val formatBadge: TextView = itemView.findViewById(R.id.bookFormatBadge)
        private val titleText: TextView = itemView.findViewById(R.id.bookTitle)
        private val authorText: TextView = itemView.findViewById(R.id.bookAuthor)
        private val progressBar: ProgressBar = itemView.findViewById(R.id.bookProgressBar)
        private val statusText: TextView = itemView.findViewById(R.id.bookStatusText)

        fun bind(book: Book) {
            titleText.text = book.title
            authorText.text = book.author
            formatBadge.text = book.format.label

            val pct = book.progress.toInt().coerceIn(0, 100)
            val ctx = itemView.context
            progressBar.progress = pct
            statusText.text = when {
                book.isFinished -> LocaleHelper.t(ctx, "BİTTİ", "DONE")
                book.lastReadAt == 0L && pct == 0 -> LocaleHelper.t(ctx, "YENİ", "NEW")
                else -> if (LocaleHelper.isEnglish(ctx)) "$pct%" else "%$pct"
            }

            val bmp = loadCover(book.coverPath)
            if (bmp != null) {
                coverImage.setImageBitmap(bmp)
                coverImage.visibility = View.VISIBLE
                coverFallback.visibility = View.GONE
            } else {
                coverImage.setImageDrawable(null)
                coverImage.visibility = View.GONE
                coverFallback.text = book.title
                coverFallback.visibility = View.VISIBLE
            }

            itemView.setOnClickListener { onClick(book) }
            itemView.setOnLongClickListener {
                onLongClick(book)
                true
            }
        }

        private fun loadCover(path: String?): Bitmap? {
            if (path.isNullOrBlank()) return null
            coverCache.get(path)?.let { return it }
            val file = File(path)
            if (!file.exists()) return null
            val opts = BitmapFactory.Options().apply { inSampleSize = 1 }
            val bmp = BitmapFactory.decodeFile(path, opts) ?: return null
            coverCache.put(path, bmp)
            return bmp
        }
    }

    companion object {
        private const val VIEW_GRID = 0
        private const val VIEW_LIST = 1
    }
}
