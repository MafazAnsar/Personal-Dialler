package com.mafaz.dialer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/** Compact version of the three outward-facing crescents used in the KOHA logo. */
class SoundWaveGlyphView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF18C9BE.toInt()
    }
    private val density = resources.displayMetrics.density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = 5.5f * density
        val cy = height / 2f
        val thickness = 2.2f * density
        for (radiusDp in floatArrayOf(7f, 11f, 15f)) {
            val r = radiusDp * density
            val inner = r - thickness
            val topX = cx + r * 0.58f
            val topY = cy - r * 0.82f
            val bottomX = cx + r * 0.58f
            val bottomY = cy + r * 0.82f
            val path = Path().apply {
                moveTo(topX, topY)
                cubicTo(cx + r * 1.12f, cy - r * 0.42f,
                    cx + r * 1.12f, cy + r * 0.42f, bottomX, bottomY)
                cubicTo(cx + inner * 1.12f, cy + inner * 0.42f,
                    cx + inner * 1.12f, cy - inner * 0.42f,
                    cx + inner * 0.58f, cy - inner * 0.82f)
                close()
            }
            canvas.drawPath(path, paint)
        }
    }
}
