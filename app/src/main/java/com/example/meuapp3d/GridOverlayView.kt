package com.example.meuapp3d

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/**
 * Composition guide drawn on top of the preview.
 * Modes: 0 = off, 1 = rule of thirds (3x3), 2 = golden ratio.
 * It lives in the view hierarchy only, so it never ends up in photos or video.
 */
class GridOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var mode: Int = 0
        set(value) {
            field = value
            visibility = if (value == 0) GONE else VISIBLE
            invalidate()
        }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 255, 255, 255)
        style = Paint.Style.STROKE
    }

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 0, 0, 0)
        style = Paint.Style.STROKE
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (mode == 0) return

        val w = width.toFloat()
        val h = height.toFloat()
        val stroke = 1.5f * resources.displayMetrics.density
        linePaint.strokeWidth = stroke
        shadowPaint.strokeWidth = stroke * 2.2f

        val xs: List<Float>
        val ys: List<Float>
        when (mode) {
            // Rule of thirds
            1 -> {
                xs = listOf(w / 3f, w * 2f / 3f)
                ys = listOf(h / 3f, h * 2f / 3f)
            }
            // Golden ratio: 0.382 / 0.618
            2 -> {
                xs = listOf(w * 0.382f, w * 0.618f)
                ys = listOf(h * 0.382f, h * 0.618f)
            }
            else -> return
        }

        // Dark underlay first so the guide reads on bright frames too
        xs.forEach { x ->
            canvas.drawLine(x, 0f, x, h, shadowPaint)
            canvas.drawLine(x, 0f, x, h, linePaint)
        }
        ys.forEach { y ->
            canvas.drawLine(0f, y, w, y, shadowPaint)
            canvas.drawLine(0f, y, w, y, linePaint)
        }
    }
}
