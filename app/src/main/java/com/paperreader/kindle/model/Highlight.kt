package com.paperreader.kindle.model

import org.json.JSONArray

data class NormalizedRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)

data class Highlight(
    val id: Long = 0L,
    val bookId: Long,
    val chapterIndex: Int,
    val pageIndex: Int,
    val chapterTitle: String,
    val selectedText: String,
    val note: String = "",
    val style: String = STYLE_UNDERLINE,
    val rectsJson: String = "",
    val createdAt: Long = System.currentTimeMillis()
) {
    fun parseRects(): List<NormalizedRect> = parseRectsJson(rectsJson)

    companion object {
        const val STYLE_UNDERLINE = "underline"
        const val STYLE_SHADE = "shade"

        fun encodeRectsJson(rects: List<NormalizedRect>): String {
            if (rects.isEmpty()) return ""
            val arr = JSONArray()
            for (r in rects) {
                arr.put(
                    JSONArray()
                        .put(r.left.toDouble())
                        .put(r.top.toDouble())
                        .put(r.right.toDouble())
                        .put(r.bottom.toDouble())
                )
            }
            return arr.toString()
        }

        fun parseRectsJson(json: String): List<NormalizedRect> {
            if (json.isBlank()) return emptyList()
            return try {
                val arr = JSONArray(json)
                val out = ArrayList<NormalizedRect>(arr.length())
                for (i in 0 until arr.length()) {
                    val a = arr.getJSONArray(i)
                    out.add(
                        NormalizedRect(
                            left = a.getDouble(0).toFloat(),
                            top = a.getDouble(1).toFloat(),
                            right = a.getDouble(2).toFloat(),
                            bottom = a.getDouble(3).toFloat()
                        )
                    )
                }
                out
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
}
