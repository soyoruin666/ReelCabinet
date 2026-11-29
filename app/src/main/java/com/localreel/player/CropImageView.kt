package com.localreel.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatImageView

/**
 * 按 [CropSpec] 摆图的 ImageView。
 *
 * 用 MATRIX 而不是 CENTER_CROP，是因为 CENTER_CROP 只能「居中切」，用户拖的位置没处放。
 * 尺寸由父布局（[CoverMosaicView]）按格子算好，这里只管把图摆到该在的位置。
 */
class CropImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : AppCompatImageView(context, attrs) {

    private val work = Matrix()

    var spec: CropSpec = CropSpec.DEFAULT
        set(value) {
            field = value
            applySpec()
        }

    init {
        scaleType = ScaleType.MATRIX
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        // 缩略图是异步解码回来的，图到了才知道真实宽高，得重算一次矩阵。
        applySpec()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        applySpec()
    }

    override fun onDraw(canvas: Canvas) {
        // 放大后图片会超出格子，明确裁到自己的范围里，免得盖住相邻那格。
        val save = canvas.save()
        canvas.clipRect(0, 0, width, height)
        super.onDraw(canvas)
        canvas.restoreToCount(save)
    }

    private fun applySpec() {
        val d = drawable ?: return
        val iw = d.intrinsicWidth
        val ih = d.intrinsicHeight
        val cw = width.toFloat()
        val ch = height.toFloat()
        if (iw <= 0 || ih <= 0 || cw <= 0f || ch <= 0f) return

        CoverCropMath.matrix(spec, iw, ih, cw, ch, work)
        imageMatrix = work
    }
}
