package com.paperreader.kindle.model

import org.json.JSONArray
import org.json.JSONObject

data class InkPoint(val x: Float, val y: Float)

data class PdfStroke(
    val id: Long = 0L,
    val bookId: Long,
    val pageIndex: Int,
    val tool: String = TOOL_PEN,
    val strokeWidth: Float = 3f,
    val points: List<InkPoint>
) {
    fun toPointsJson(): String {
        val arr = JSONArray()
        for (p in points) {
            arr.put(JSONArray().put(p.x.toDouble()).put(p.y.toDouble()))
        }
        return arr.toString()
    }

    companion object {
        const val TOOL_PEN = "pen"
        const val TOOL_HIGHLIGHTER = "highlighter"
        const val TOOL_UNDERLINE = "underline"

        fun parsePointsJson(json: String): List<InkPoint> {
            return try {
                val arr = JSONArray(json)
                val out = ArrayList<InkPoint>(arr.length())
                for (i in 0 until arr.length()) {
                    val pt = arr.getJSONArray(i)
                    out.add(InkPoint(pt.getDouble(0).toFloat(), pt.getDouble(1).toFloat()))
                }
                out
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
}
