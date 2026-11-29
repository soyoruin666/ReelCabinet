package com.localreel.player

import android.graphics.Matrix
import android.graphics.RectF
import org.json.JSONObject

/**
 * 一张封面的「取景参数」。
 *
 * 注意这里**不生成裁好的图**：卡片从 1×1 改成 2×3 时，每格的宽高比会变（差 17% 左右），
 * 存死图就会被再切一次；存参数则每次按当前格子比例重算，永远铺得正。
 *
 * @param zoom 相对基准的放大倍数。裁切模式下 1 = 刚好铺满格子，越大越放大。
 * @param fx 取景中心落在图片上的横向相对位置（0..1），0.5 = 正中。
 * @param fy 同上，纵向。
 * @param fit true = 完整显示整图，空出来的地方填纯黑，不裁。
 */
data class CropSpec(
    val zoom: Float = 1f,
    val fx: Float = 0.5f,
    val fy: Float = 0.5f,
    val fit: Boolean = false
) {

    fun toJson(): JSONObject = JSONObject()
        .put("z", zoom.toDouble())
        .put("x", fx.toDouble())
        .put("y", fy.toDouble())
        .put("f", fit)

    companion object {
        val DEFAULT = CropSpec()

        fun from(obj: JSONObject?): CropSpec {
            if (obj == null) return DEFAULT
            return CropSpec(
                zoom = obj.optDouble("z", 1.0).toFloat().coerceIn(1f, MAX_ZOOM),
                fx = obj.optDouble("x", 0.5).toFloat().coerceIn(0f, 1f),
                fy = obj.optDouble("y", 0.5).toFloat().coerceIn(0f, 1f),
                fit = obj.optBoolean("f", false)
            )
        }

        const val MAX_ZOOM = 6f
    }
}

/**
 * 封面取景的唯一算法来源。
 *
 * 裁切页的预览和书架上的卡片都调这里，所以「调的时候看到什么，摆到书架上就是什么」。
 * 尺寸一律用浮点：格子宽度经常是除不尽的，取整会让比例慢慢跑偏。
 */
object CoverCropMath {

    /**
     * 按「几乘几」把一块区域切成格子，**书架和裁切页共用这一份**。
     *
     * 规则：
     * - 只有一张图时铺满整张卡，不再按几乘几切开（1 张图显示 1 格，不是 6 格里只填左上角）；
     * - 其余情况逐行铺，最后一行没铺满时由剩下的图平分整行宽度，不留空洞。
     *
     * @param gap 相邻格子之间留的空隙（像素），1 张图时调用方应传 0。
     */
    fun layoutRects(
        count: Int,
        columns: Int,
        rows: Int,
        width: Float,
        height: Float,
        gap: Float
    ): List<RectF> {
        if (count <= 0 || width <= 0f || height <= 0f) return emptyList()
        val cols = columns.coerceIn(1, 9)
        val rws = rows.coerceIn(1, 9)
        val usedColumns = if (count == 1) 1 else cols.coerceAtMost(count)
        val usedRows = if (count == 1) {
            1
        } else {
            ((count + usedColumns - 1) / usedColumns).coerceAtMost(rws)
        }

        val cellHeight = height / usedRows
        val out = ArrayList<RectF>(count)
        var index = 0
        for (row in 0 until usedRows) {
            val remaining = count - index
            if (remaining <= 0) break
            val inRow = remaining.coerceAtMost(usedColumns)
            val rowCellWidth = width / inRow
            for (column in 0 until inRow) {
                val left = column * rowCellWidth
                val top = row * cellHeight
                val inset = if (gap > 0f) gap / 2f else 0f
                out.add(
                    RectF(
                        left + inset,
                        top + inset,
                        left + rowCellWidth - inset,
                        top + cellHeight - inset
                    )
                )
                index++
            }
        }
        return out
    }

    /** 基准缩放：裁切模式要盖满（max），完整显示要装下（min）。 */
    fun baseScale(fit: Boolean, iw: Int, ih: Int, cw: Float, ch: Float): Float {
        if (iw <= 0 || ih <= 0 || cw <= 0f || ch <= 0f) return 1f
        val sx = cw / iw
        val sy = ch / ih
        return if (fit) minOf(sx, sy) else maxOf(sx, sy)
    }

    fun scale(spec: CropSpec, iw: Int, ih: Int, cw: Float, ch: Float): Float {
        val base = baseScale(spec.fit, iw, ih, cw, ch)
        return if (spec.fit) base else base * spec.zoom.coerceIn(1f, CropSpec.MAX_ZOOM)
    }

    /**
     * 把取景中心夹在「图片仍然盖满格子」的范围内。
     * 完整显示时没得选，只能是正中。
     */
    fun clampFocus(
        spec: CropSpec,
        iw: Int,
        ih: Int,
        cw: Float,
        ch: Float
    ): Pair<Float, Float> {
        if (spec.fit || iw <= 0 || ih <= 0) return 0.5f to 0.5f
        val s = scale(spec, iw, ih, cw, ch)
        // 图片在格子坐标系下的可见部分是 cw/s × ch/s，换算成图片自身的相对比例。
        val visibleW = (cw / s) / iw
        val visibleH = (ch / s) / ih
        val fx = if (visibleW >= 1f) 0.5f
        else spec.fx.coerceIn(visibleW / 2f, 1f - visibleW / 2f)
        val fy = if (visibleH >= 1f) 0.5f
        else spec.fy.coerceIn(visibleH / 2f, 1f - visibleH / 2f)
        return fx to fy
    }

    /** 已经夹好的参数。 */
    fun normalized(spec: CropSpec, iw: Int, ih: Int, cw: Float, ch: Float): CropSpec {
        if (spec.fit) return spec.copy(zoom = 1f, fx = 0.5f, fy = 0.5f)
        val (fx, fy) = clampFocus(spec, iw, ih, cw, ch)
        return spec.copy(fx = fx, fy = fy)
    }

    /** 输出到 [out]：缩放 + 平移，让取景中心落在格子中心。 */
    fun matrix(
        spec: CropSpec,
        iw: Int,
        ih: Int,
        cw: Float,
        ch: Float,
        out: Matrix
    ): Matrix {
        out.reset()
        if (iw <= 0 || ih <= 0 || cw <= 0f || ch <= 0f) return out
        val s = scale(spec, iw, ih, cw, ch)
        val fx = if (spec.fit) 0.5f else spec.fx
        val fy = if (spec.fit) 0.5f else spec.fy
        out.setScale(s, s)
        out.postTranslate(cw / 2f - fx * iw * s, ch / 2f - fy * ih * s)
        return out
    }
}
