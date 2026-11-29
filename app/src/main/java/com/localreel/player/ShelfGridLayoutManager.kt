package com.localreel.player

import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView

/**
 * 书架网格：固定列宽，但允许一张卡片横向跨列、纵向跨行。
 *
 * 为什么不用 GridLayoutManager：它只支持跨列，一张「2 行高」的卡片会把整行撑高，
 * 旁边同行的卡片跟着被拉开，下面还会空出一整块。收纳夹要做成 1×2 / 3×3 / 2×3
 * 这种桌面小组件式的大小，就必须真的占两行三行。
 *
 * 这里的做法是「带跨度的瀑布流」：按顺序把每张卡放到当前最空的列上，
 * 占住 [col, col+spanW) 这一段。所有卡片的位置一次算完（书架卡片数量很小），
 * 滚动时只做挂载/回收，不重新计算。
 */
class ShelfGridLayoutManager(
    val spanCount: Int,
    private val cellHeight: Int,
    /** LayoutManager 拿不到 adapter，由宿主传进来（书架卡片很少，取一次就够）。 */
    private val adapterProvider: () -> RecyclerView.Adapter<*>? = { null }
) : RecyclerView.LayoutManager() {

    private var lefts = IntArray(0)
    private var tops = IntArray(0)
    private var widths = IntArray(0)
    private var heights = IntArray(0)
    private var totalHeight = 0

    /** 视口顶部在内容坐标里的位置（内容坐标 0 = 第一行顶部）。 */
    private var scrollY = 0
    private var pendingScrollPosition = RecyclerView.NO_POSITION

    private val columnTops = IntArray(spanCount.coerceAtLeast(1))

    override fun generateDefaultLayoutParams(): RecyclerView.LayoutParams =
        RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )

    override fun canScrollVertically(): Boolean = true

    override fun onLayoutChildren(recycler: RecyclerView.Recycler, state: RecyclerView.State) {
        if (state.itemCount == 0) {
            removeAndRecycleAllViews(recycler)
            totalHeight = 0
            scrollY = 0
            return
        }
        if (state.isPreLayout) return

        computeRects(state.itemCount)
        detachAndScrapAttachedViews(recycler)

        val viewport = viewportHeight()
        if (pendingScrollPosition != RecyclerView.NO_POSITION) {
            val target = pendingScrollPosition.coerceIn(0, state.itemCount - 1)
            scrollY = tops.getOrElse(target) { 0 }
            pendingScrollPosition = RecyclerView.NO_POSITION
        }
        scrollY = scrollY.coerceIn(0, maxOf(0, totalHeight - viewport))
        fill(recycler, state.itemCount)
    }

    override fun scrollVerticallyBy(
        dy: Int,
        recycler: RecyclerView.Recycler,
        state: RecyclerView.State
    ): Int {
        if (childCount == 0 || totalHeight <= 0) return 0
        val maxScroll = maxOf(0, totalHeight - viewportHeight())
        val target = (scrollY + dy).coerceIn(0, maxScroll)
        val consumed = target - scrollY
        if (consumed == 0) return 0

        scrollY = target
        offsetChildrenVertical(-consumed)
        recycleOutOfRange(recycler)
        fill(recycler, state.itemCount)
        return consumed
    }

    override fun scrollToPosition(position: Int) {
        if (position < 0) return
        pendingScrollPosition = position
        requestLayout()
    }

    override fun smoothScrollToPosition(
        recyclerView: RecyclerView,
        state: RecyclerView.State,
        position: Int
    ) {
        // 书架卡片不多，直接跳过去比做一段长距离平滑滚动更稳。
        scrollToPosition(position)
    }

    override fun computeVerticalScrollOffset(state: RecyclerView.State): Int = scrollY

    override fun computeVerticalScrollExtent(state: RecyclerView.State): Int = viewportHeight()

    override fun computeVerticalScrollRange(state: RecyclerView.State): Int = totalHeight

    // ---------- 计算 ----------

    private fun viewportHeight(): Int = (height - paddingTop - paddingBottom).coerceAtLeast(0)

    private fun spanOf(position: Int): Int {
        val source = adapterProvider() as? ShelfSpanSource ?: return 1
        return source.spanWidthAt(position).coerceIn(1, spanCount)
    }

    private fun rowsOf(position: Int): Int {
        val source = adapterProvider() as? ShelfSpanSource ?: return 1
        return source.spanHeightAt(position).coerceIn(1, MAX_ROWS)
    }

    private fun heightOf(position: Int): Int {
        val source = adapterProvider() as? ShelfSpanSource ?: return cellHeight * rowsOf(position)
        return source.heightPxAt(position, cellHeight).coerceAtLeast(1)
    }

    /** 一次算出所有卡片的矩形；数量小（几百以内），不必做增量。 */
    private fun computeRects(count: Int) {
        if (lefts.size != count) {
            lefts = IntArray(count)
            tops = IntArray(count)
            widths = IntArray(count)
            heights = IntArray(count)
        }
        columnTops.fill(0)

        val available = (width - paddingLeft - paddingRight).coerceAtLeast(1)
        val cellWidth = available / spanCount

        for (position in 0 until count) {
            val spanW = spanOf(position)

            var bestColumn = 0
            var bestTop = Int.MAX_VALUE
            for (column in 0..(spanCount - spanW)) {
                var top = 0
                for (i in column until column + spanW) {
                    if (columnTops[i] > top) top = columnTops[i]
                }
                if (top < bestTop) {
                    bestTop = top
                    bestColumn = column
                }
            }

            val height = heightOf(position)
            lefts[position] = paddingLeft + bestColumn * cellWidth
            tops[position] = bestTop
            widths[position] = cellWidth * spanW
            heights[position] = height

            val bottom = bestTop + height
            for (i in bestColumn until bestColumn + spanW) columnTops[i] = bottom
        }

        totalHeight = columnTops.maxOrNull() ?: 0
    }

    // ---------- 挂载 ----------

    private fun attachedPositions(): HashSet<Int> {
        val out = HashSet<Int>(childCount * 2)
        for (i in 0 until childCount) {
            val child = getChildAt(i) ?: continue
            val position = getPosition(child)
            if (position != RecyclerView.NO_POSITION) out.add(position)
        }
        return out
    }

    private fun fill(recycler: RecyclerView.Recycler, count: Int) {
        // 数组还是上一轮算的、条目却已经变多：先让 RecyclerView 重新布局，
        // 否则下面按下标取宽度会越界（真机上表现为滚动时突然闪退）。
        if (count > lefts.size || count > tops.size) {
            requestLayout()
            return
        }
        val attached = attachedPositions()
        val top = scrollY
        val bottom = scrollY + viewportHeight()

        for (position in 0 until count) {
            val rectTop = tops.getOrElse(position) { 0 }
            val rectBottom = rectTop + heights.getOrElse(position) { 0 }
            if (rectBottom <= top || rectTop >= bottom) continue
            if (position in attached) continue

            val view = recycler.getViewForPosition(position)
            addView(view)
            bindChild(view, position)
        }
    }

    private fun bindChild(view: View, position: Int) {
        if (position >= lefts.size || position >= tops.size ||
            position >= widths.size || position >= heights.size
        ) {
            return
        }
        val lp = view.layoutParams as RecyclerView.LayoutParams
        val width = (widths[position] - lp.leftMargin - lp.rightMargin).coerceAtLeast(1)
        val height = (heights[position] - lp.topMargin - lp.bottomMargin).coerceAtLeast(1)
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        val left = lefts[position]
        val top = tops[position] - scrollY + paddingTop
        layoutDecoratedWithMargins(
            view,
            left,
            top,
            left + widths[position],
            top + heights[position]
        )
    }

    private fun recycleOutOfRange(recycler: RecyclerView.Recycler) {
        val top = scrollY
        val bottom = scrollY + viewportHeight()
        for (i in childCount - 1 downTo 0) {
            val child = getChildAt(i) ?: continue
            val position = getPosition(child)
            if (position == RecyclerView.NO_POSITION) {
                removeAndRecycleView(child, recycler)
                continue
            }
            val rectTop = tops.getOrElse(position) { 0 }
            val rectBottom = rectTop + heights.getOrElse(position) { 0 }
            if (rectBottom <= top || rectTop >= bottom) {
                removeAndRecycleView(child, recycler)
            }
        }
    }

    private companion object {
        /** 单张卡片最多跨几行：收纳夹最大 3 行，留一点余量。 */
        const val MAX_ROWS = 4
    }
}

/** 适配器告诉布局「这一格占几列、占几行、多高」。表头返回很大的数，布局里会被夹到满行。 */
interface ShelfSpanSource {
    fun spanWidthAt(position: Int): Int
    fun spanHeightAt(position: Int): Int

    /** 实际像素高度；默认 = 行数 × 单元格高度。 */
    fun heightPxAt(position: Int, cellHeight: Int): Int =
        cellHeight * spanHeightAt(position).coerceAtLeast(1)
}
