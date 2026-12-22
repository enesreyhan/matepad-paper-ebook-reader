package com.paperreader.kindle.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/**
 * Authentic 1-bit E-Ink checkerboard halftone stipple backdrop used behind
 * Kindle Paperwhite pull-down shades and bottom sheets.
 */
class KindleStippleView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val stipplePaint = Paint().apply {
        val tile = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        for (y in 0 until 4) {
            for (x in 0 until 4) {
                val dark = (x + y) % 2 == 0
                tile.setPixel(x, y, if (dark) Color.argb(145, 24, 24, 24) else Color.argb(75, 255, 255, 255))
            }
        }
        shader = BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        isAntiAlias = false
        isFilterBitmap = false
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), stipplePaint)
    }
}
