package com.example.meuapp3d

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Composition guide drawn on top of the preview.
 * Modes: 0 = off, 1 = rule of thirds (3x3), 2 = golden ratio.
 * It lives in the view hierarchy only, so it never ends up in photos or video.
 *
 * The renderer fit-centers the frame, so with a fixed aspect ratio (or an AUTO ratio that
 * differs from the screen) the picture sits inside black bars. [setPreviewGeometry] carries
 * that letterboxed rect, normalized to the view, so the guides land on the image rather than
 * on the bars. In SBS the rect holds two eyes side by side and each eye gets its own grid.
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

    // Preview area inside the view, normalized 0..1. Defaults to the whole view.
    private val previewRect = RectF(0f, 0f, 1f, 1f)
    private var eyeSplit = false

    fun setPreviewGeometry(rect: RectF, splitEyes: Boolean) {
        if (rect == previewRect && splitEyes == eyeSplit) return
        previewRect.set(rect)
        eyeSplit = splitEyes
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

        val stroke = 1.5f * resources.displayMetrics.density
        linePaint.strokeWidth = stroke
        shadowPaint.strokeWidth = stroke * 2.2f

        val w = width.toFloat()
        val h = height.toFloat()
        val r = RectF(
            previewRect.left * w,
            previewRect.top * h,
            previewRect.right * w,
            previewRect.bottom * h
        )
        if (r.width() <= 1f || r.height() <= 1f) return

        if (eyeSplit) {
            val mid = (r.left + r.right) / 2f
            drawGuide(canvas, RectF(r.left, r.top, mid, r.bottom))
            drawGuide(canvas, RectF(mid, r.top, r.right, r.bottom))
        } else {
            drawGuide(canvas, r)
        }
    }

    private fun drawGuide(canvas: Canvas, r: RectF) {
        val w = r.width()
        val h = r.height()

        val xs: List<Float>
        val ys: List<Float>
        when (mode) {
            // Rule of thirds
            1 -> {
                xs = listOf(r.left + w / 3f, r.left + w * 2f / 3f)
                ys = listOf(r.top + h / 3f, r.top + h * 2f / 3f)
            }
            // Golden ratio: 0.382 / 0.618
            2 -> {
                xs = listOf(r.left + w * 0.382f, r.left + w * 0.618f)
                ys = listOf(r.top + h * 0.382f, r.top + h * 0.618f)
            }
            else -> return
        }

        // Dark underlay first so the guide reads on bright frames too
        xs.forEach { x ->
            canvas.drawLine(x, r.top, x, r.bottom, shadowPaint)
            canvas.drawLine(x, r.top, x, r.bottom, linePaint)
        }
        ys.forEach { y ->
            canvas.drawLine(r.left, y, r.right, y, shadowPaint)
            canvas.drawLine(r.left, y, r.right, y, linePaint)
        }
    }
}
