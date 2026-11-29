package com.localreel.player

import android.content.Context
import android.graphics.Color
import android.graphics.RectF
import android.util.AttributeSet
import android.view.ViewGroup
import java.io.File

/**
 * 收纳夹封面：一张图占一格，几乘几就摆几张（1×2 竖着两张、3×3 九宫格……）。
 *
 * 格子按顺序铺满，最后一行没铺满时由剩下的图平分整行，不会留出一块空白。
 * 每张的取景（缩放 / 拖动位置 / 是否完整显示）来自 [CropSpec]，和裁切页共用一套算法。
 */
class CoverMosaicView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : ViewGroup(context, attrs) {

    private val cells = mutableListOf<CropImageView>()
    private var columns = 1
    private var rows = 1
    private var gap = 0f

    /** 每个格子的位置（像素），onMeasure / onLayout 共用一份。 */
    private val rects = mutableListOf<RectF>()

    /**
     * @param files 要显示的图片，最多 [columns]×[rows] 张；多出来的会被忽略。
     * @param specs 与 [files] 对应的取景参数，缺的按居中铺满处理。
     */
    fun bind(
        files: List<File>,
        specs: List<CropSpec>,
        columns: Int,
        rows: Int,
        cellWidthPx: Int,
        cellHeightPx: Int
    ) {
        this.columns = columns.coerceIn(1, 3)
        this.rows = rows.coerceIn(1, 3)
        gap = if (files.size > 1) 1.5f * resources.displayMetrics.density else 0f

        val shown = files.take(this.columns * this.rows)
        while (cells.size < shown.size) {
            val view = CropImageView(context).apply {
                contentDescription = null
            }
            cells.add(view)
            addView(view)
        }
        while (cells.size > shown.size) {
            val view = cells.removeAt(cells.lastIndex)
            removeView(view)
        }

        cells.forEachIndexed { index, view ->
            val file = shown[index]
            val spec = specs.getOrNull(index) ?: CropSpec.DEFAULT
            view.spec = spec
            // 视频收纳夹里也可能放自定义的图片封面，所以逐张判断，别一刀切。
            val isVideoFile = VideoScanner.isSupportedVideo(file)
            // 完整显示时露出来的地方要纯黑；裁切模式用一块干净的底色。
            // 这里不用带图标的占位图：封面切换时那一帧会被看成「图片加载失败」。
            if (spec.fit) {
                view.setBackgroundColor(Color.BLACK)
            } else {
                view.setBackgroundResource(R.drawable.bg_thumb_plain)
            }
            if (isVideoFile) {
                ThumbnailLoader.loadVideo(context, view, file, cellWidthPx, cellHeightPx)
            } else {
                ThumbnailLoader.loadImage(context, view, file, cellWidthPx, cellHeightPx)
            }
        }
        requestLayout()
        invalidate()
    }

    fun clear() {
        while (cells.isNotEmpty()) removeView(cells.removeAt(cells.lastIndex))
        requestLayout()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        computeRects(width.toFloat(), height.toFloat())
        cells.forEachIndexed { index, view ->
            val rect = rects.getOrNull(index) ?: RectF()
            view.measure(
                MeasureSpec.makeMeasureSpec(rect.width().toInt().coerceAtLeast(1), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(rect.height().toInt().coerceAtLeast(1), MeasureSpec.EXACTLY)
            )
        }
        setMeasuredDimension(width, height)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        computeRects((r - l).toFloat(), (b - t).toFloat())
        cells.forEachIndexed { index, view ->
            val rect = rects.getOrNull(index) ?: return@forEachIndexed
            view.layout(
                rect.left.toInt(), rect.top.toInt(),
                rect.right.toInt(), rect.bottom.toInt()
            )
        }
    }

    /** 逐行铺；最后一行剩下的图平分整行宽度。规则和裁切页共用 [CoverCropMath.layoutRects]。 */
    private fun computeRects(width: Float, height: Float) {
        rects.clear()
        rects.addAll(
            CoverCropMath.layoutRects(cells.size, columns, rows, width, height, gap)
        )
    }
}
