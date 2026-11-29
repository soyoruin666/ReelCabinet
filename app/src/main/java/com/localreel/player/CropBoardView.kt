package com.localreel.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import java.io.File

/**
 * 封面裁切的预览画板：按卡片真实的「几乘几」排格子，格子的宽高比与书架上一模一样。
 *
 * 手势：点一下选中某格；单指拖动挪取景；双指捏合缩放。完整显示（黑边）的格子不能拖也不能缩，
 * 因为整张图都在格子里，没有可裁的部分。
 *
 * 画格子和书架用的是同一套 [CoverCropMath]，所以这里调成什么样，摆上书架就是什么样。
 */
class CropBoardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** 一格的内容：原图 + 当前取景。 */
    class Item(val file: File, val bitmap: Bitmap, val sourceIndex: Int) {
        var zoom = 1f
        var fx = 0.5f
        var fy = 0.5f
        var fit = false

        fun spec(): CropSpec = CropSpec(zoom, fx, fy, fit)

        fun set(value: CropSpec) {
            zoom = value.zoom.coerceIn(1f, CropSpec.MAX_ZOOM)
            fx = value.fx.coerceIn(0f, 1f)
            fy = value.fy.coerceIn(0f, 1f)
            fit = value.fit
        }
    }

    private val items = mutableListOf<Item>()
    private val cellRects = mutableListOf<RectF>()
    private val matrix = Matrix()
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val blackPaint = Paint().apply { color = Color.BLACK }
    private val emptyPaint = Paint().apply { color = 0xFF232329.toInt() }
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * resources.displayMetrics.density
        color = Color.WHITE
    }
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xB3000000.toInt() }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 10f * resources.displayMetrics.density
        textAlign = Paint.Align.CENTER
    }

    private val density = resources.displayMetrics.density

    /** 系统的触摸阈值（通常 8dp 左右），比自己写死一个数更贴合各机型。 */
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    /** 每格的宽高比（宽 / 高），由宿主按书架实际格子算好。 */
    var cellAspect = 1f
        set(value) {
            field = value.coerceIn(0.3f, 3.5f)
            requestLayout()
        }

    var columns = 1
        set(value) {
            field = value.coerceIn(1, 3)
            requestLayout()
        }

    var rows = 1
        set(value) {
            field = value.coerceIn(1, 3)
            requestLayout()
        }

    /** 当前选中的格子（索引对应 [items]）。 */
    var selected = 0
        set(value) {
            val max = (items.size - 1).coerceAtLeast(0)
            field = value.coerceIn(0, max)
            invalidate()
            onSelectionChanged?.invoke(field)
        }

    var onSelectionChanged: ((Int) -> Unit)? = null

    /** 参数被手势改过（拿来更新底部那行「1.0×」）。 */
    var onEdited: ((Int) -> Unit)? = null

    private var activeIndex = 0
    private var dragging = false
    /** 按下点，用来算「手指离起点走了多远」。 */
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var lastSpan = 0f

    fun submit(list: List<Item>) {
        items.clear()
        items.addAll(list)
        selected = 0
        requestLayout()
        invalidate()
    }

    fun itemAt(index: Int): Item? = items.getOrNull(index)

    fun current(): Item? = items.getOrNull(selected)

    fun count(): Int = items.size

    /** 把某一份取景套给所有格子（各图按相同的相对位置取景）。 */
    fun applyToAll(spec: CropSpec) {
        items.forEach { it.set(spec) }
        invalidate()
        onEdited?.invoke(selected)
    }

    // ---------- 测量：整块按格子比例缩放，尽量占满可用区域 ----------

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availW = MeasureSpec.getSize(widthMeasureSpec)
        val availH = MeasureSpec.getSize(heightMeasureSpec)
        val ratio = (columns * cellAspect) / rows
        var boardW = availW.toFloat()
        var boardH = if (ratio > 0f) boardW / ratio else boardW.toFloat()
        if (boardH > availH) {
            boardH = availH.toFloat()
            boardW = boardH * ratio
        }
        val w = boardW.toInt().coerceAtLeast(1)
        val h = boardH.toInt().coerceAtLeast(1)
        setMeasuredDimension(w, h)
        layoutCells(w, h)
    }

    private fun layoutCells(w: Int, h: Int) {
        cellRects.clear()
        if (w <= 0 || h <= 0 || items.isEmpty()) return
        val gap = if (items.size > 1) 1.5f * density else 0f
        cellRects.addAll(
            CoverCropMath.layoutRects(
                items.size, columns, rows, w.toFloat(), h.toFloat(), gap
            )
        )
    }

    /**
     * 第 [index] 格在画板里的实际矩形。
     *
     * 只有一张图时这里是**整块画板**（铺满整张卡），拿去夹取景范围才不会算成 1/6 格。
     * 还没走过一帧 layout 时会返回 null，调用方自己兜底。
     */
    fun cellRect(index: Int): RectF? = cellRects.getOrNull(index)

    // ---------- 绘制 ----------

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        cellRects.forEachIndexed { index, rect ->
            val item = items.getOrNull(index)
            canvas.save()
            canvas.clipRect(rect)
            if (item == null) {
                canvas.drawRect(rect, emptyPaint)
            } else {
                // 完整显示时才需要黑底；裁切模式永远铺满，黑底看不见。
                if (item.fit) canvas.drawRect(rect, blackPaint)
                canvas.translate(rect.left, rect.top)
                CoverCropMath.matrix(
                    item.spec(), item.bitmap.width, item.bitmap.height,
                    rect.width(), rect.height(), matrix
                )
                canvas.drawBitmap(item.bitmap, matrix, bitmapPaint)
            }
            canvas.restore()

            // 只有一格时编号没有意义，画上去反而挡住画面。
            if (item != null && cellRects.size > 1) drawBadge(canvas, rect, index + 1)
            if (index == selected) {
                val inset = 1f * density
                canvas.drawRect(
                    rect.left + inset, rect.top + inset,
                    rect.right - inset, rect.bottom - inset, framePaint
                )
            }
        }
    }

    private fun drawBadge(canvas: Canvas, rect: RectF, number: Int) {
        val r = 8f * density
        val cx = rect.left + r + 4f * density
        val cy = rect.top + r + 4f * density
        canvas.drawCircle(cx, cy, r, badgePaint)
        // 让数字的视觉中心落在圆心（基线要往下挪约 0.35 个字号）。
        canvas.drawText(number.toString(), cx, cy + badgeTextPaint.textSize * 0.35f, badgeTextPaint)
    }

    // ---------- 手势 ----------

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (items.isEmpty()) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val index = indexAt(event.x, event.y)
                // 点在格子外（画板留白）就不该拖任何一格，-1 会让 MOVE 直接忽略。
                activeIndex = if (index in items.indices) index else -1
                if (index in items.indices) selected = index
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                lastSpan = 0f
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                lastSpan = span(event)
                dragging = false
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // 双指松开一根后，用「还留着的那根」的位置续上，避免画面跳一下。
                lastSpan = 0f
                val remain = if (event.actionIndex == 0) 1 else 0
                lastX = event.getX(remain)
                lastY = event.getY(remain)
                // 基准点也跟着挪，否则剩下的那根手指一抬就算「已经拖过 slop」，会突然跳一下。
                downX = lastX
                downY = lastY
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val item = items.getOrNull(activeIndex) ?: return true
                val rect = cellRects.getOrNull(activeIndex) ?: return true
                if (event.pointerCount >= 2) {
                    if (item.fit) {
                        // 完整显示不能缩放；但基准要跟上，否则切回裁切的第一帧会突然跳一下。
                        lastSpan = span(event)
                        return true
                    }
                    val now = span(event)
                    if (lastSpan > 0f && now > 0f) {
                        item.zoom = (item.zoom * (now / lastSpan))
                            .coerceIn(1f, CropSpec.MAX_ZOOM)
                        clamp(item, rect)
                        invalidate()
                        onEdited?.invoke(activeIndex)
                    }
                    lastSpan = now
                } else {
                    // 判断「要不要开始拖」必须用离按下点的累计距离。
                    // 之前拿相邻两帧的增量去比阈值，慢拖每帧只走两三个像素，永远够不到，结果就是拖不动。
                    if (!dragging) {
                        val moved = kotlin.math.hypot(
                            (event.x - downX).toDouble(),
                            (event.y - downY).toDouble()
                        ).toFloat()
                        if (moved <= touchSlop) {
                            lastX = event.x
                            lastY = event.y
                            return true
                        }
                        dragging = true
                    }
                    if (!item.fit && rect.width() > 0f && rect.height() > 0f) {
                        val dx = event.x - lastX
                        val dy = event.y - lastY
                        val s = CoverCropMath.scale(
                            item.spec(), item.bitmap.width, item.bitmap.height,
                            rect.width(), rect.height()
                        )
                        if (s > 0f) {
                            // 手指往右拖 = 取景往左移，所以是减。
                            item.fx -= dx / (item.bitmap.width * s)
                            item.fy -= dy / (item.bitmap.height * s)
                            clamp(item, rect)
                            invalidate()
                            // 拖动只改位置，倍数没变，不必每帧刷新底部那行字。
                        }
                    }
                    lastX = event.x
                    lastY = event.y
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                lastSpan = 0f
            }
        }
        return true
    }

    private fun span(event: MotionEvent): Float {
        if (event.pointerCount < 2) return 0f
        val dx = event.getX(0) - event.getX(1)
        val dy = event.getY(0) - event.getY(1)
        return kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
    }

    private fun indexAt(x: Float, y: Float): Int =
        cellRects.indexOfFirst { it.contains(x, y) }

    private fun clamp(item: Item, rect: RectF) {
        val fixed = CoverCropMath.normalized(
            item.spec(), item.bitmap.width, item.bitmap.height,
            rect.width(), rect.height()
        )
        item.zoom = fixed.zoom
        item.fx = fixed.fx
        item.fy = fixed.fy
    }
}
