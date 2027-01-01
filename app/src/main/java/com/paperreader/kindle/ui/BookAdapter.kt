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
            field = value
            notifyDataSetChanged()
        }

    private val coverCache = object : LruCache<String, Bitmap>(28) {}

    fun submitList(newBooks: List<Book>) {
        items.clear()
        items.addAll(newBooks)
        notifyDataSetChanged()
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
                    gridCard -> if (LocaleHelper.isTurkish(ctx)) "%$pct" else "$pct%"
                    else -> LocaleHelper.t(
                        ctx,
                        "%${pct.coerceAtLeast(1)} Okundu",
                        "${pct.coerceAtLeast(1)}% Read",
                        "已读 ${pct.coerceAtLeast(1)}%"
                    )
                }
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
            moreBtn?.setOnClickListener { onLongClick(book) }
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
