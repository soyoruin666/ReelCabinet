package com.localreel.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat

/**
 * 3×3 的尺寸选择块：按住往右下拉，选中的格子会实时变大，
 * 松手就是「宽 × 高」。收纳夹的大小（1×1 / 2×1 / 1×2 / 3×3 / 2×3 …）就靠它。
 */
class SpanPickerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** 选中的尺寸一变就回调，弹窗里那行「2×3 · 6 张封面」好跟着改。 */
    var onChanged: ((Int, Int) -> Unit)? = null

    var spanW: Int = 1
        set(value) {
            field = value.coerceIn(1, 3)
            invalidate()
            onChanged?.invoke(field, spanH)
        }

    var spanH: Int = 1
        set(value) {
            field = value.coerceIn(1, 3)
            invalidate()
            onChanged?.invoke(spanW, field)
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cellRect = RectF()
    private val gap = dp(6f)
    private val radius = dp(8f)

    private val colorOn = ContextCompat.getColor(context, R.color.accent_red)
    private val colorOff = ContextCompat.getColor(context, R.color.surface_dark)
    private val colorStroke = ContextCompat.getColor(context, R.color.text_secondary)

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val side = (dp(64f) * 3 + gap * 2).toInt()
        setMeasuredDimension(side, side)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cell = (width - gap * 2) / 3f
        for (row in 0..2) {
            for (column in 0..2) {
                val left = column * (cell + gap)
                val top = row * (cell + gap)
                cellRect.set(left, top, left + cell, top + cell)
                val selected = column < spanW && row < spanH
                paint.style = if (selected) Paint.Style.FILL else Paint.Style.STROKE
                paint.strokeWidth = dp(1.5f)
                paint.color = if (selected) colorOn else colorStroke
                canvas.drawRoundRect(cellRect, radius, radius, paint)
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                val cell = (width - gap * 2) / 3f
                val column = (event.x / (cell + gap)).toInt().coerceIn(0, 2)
                val row = (event.y / (cell + gap)).toInt().coerceIn(0, 2)
                if (column + 1 != spanW || row + 1 != spanH) {
                    spanW = column + 1
                    spanH = row + 1
                }
            }
            MotionEvent.ACTION_UP -> performClick()
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
