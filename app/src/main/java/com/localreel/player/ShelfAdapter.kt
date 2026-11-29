package com.localreel.player

import android.animation.ValueAnimator
import android.view.LayoutInflater
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.localreel.player.databinding.ItemShelfCardBinding
import com.localreel.player.databinding.ItemShelfHeaderBinding
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot

/** A card on the shelf: either a folder with media or a user-made collection. */
data class ShelfCard(
    val isCollection: Boolean,
    val key: String,
    val title: String,
    /** 封面图：普通图集一张，收纳夹按「几乘几」最多九张。 */
    val covers: List<File>,
    val badge: String,
    val countHint: Int,
    /** 收纳夹可以占多格（1..3）；普通图集固定 1×1。 */
    val spanW: Int = 1,
    val spanH: Int = 1,
    /** 封面网格的列 / 行；0 表示跟着 [spanW]/[spanH]。 */
    val coverCols: Int = 0,
    val coverRows: Int = 0,
    /** 与 [covers] 一一对应的取景参数，缺的按居中铺满处理。 */
    val specs: List<CropSpec> = emptyList()
) {
    /**
     * 实际铺封面的列数。
     *
     * 只有一张封面时会铺满整张卡（CoverCropMath 里统一处理），所以这里直接给网格就行：
     * 图集和收纳夹都能一格一图，谁也不会出现「只填左上角」。
     */
    val gridColumns: Int get() = if (coverCols in 1..3) coverCols else spanW

    /** 实际铺封面的行数。 */
    val gridRows: Int get() = if (coverRows in 1..3) coverRows else spanH
}

/** The two collapsible halves of the shelf. */
enum class ShelfGroup { COLLECTION, FOLDER }

/**
 * Shelf grid shared by both media modes.
 *
 * The shelf is split into "收纳夹" (collections) and "未收纳" (loose folders); each half has a
 * header that folds it away, and the folded state is remembered. Long-press a card to drag it
 * (free sorting inside its own half), the small ⋮ opens the card's actions.
 *
 * A batch mode turns every tap into a selection instead of opening the card.
 */
class ShelfAdapter(
    private val onOpen: (ShelfCard) -> Unit,
    private val onPlay: (ShelfCard) -> Unit,
    private val onMenu: (ShelfCard, View) -> Unit,
    private val onToggleSection: (ShelfGroup, Boolean) -> Unit,
    private val onSelectionChanged: () -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>(), ShelfSpanSource {

    private sealed class Row {
        data class Header(val group: ShelfGroup, val count: Int, val collapsed: Boolean) : Row()
        data class CardRow(val card: ShelfCard, val group: ShelfGroup) : Row()
    }

    private val rows = mutableListOf<Row>()
    private val collections = mutableListOf<ShelfCard>()
    private val folders = mutableListOf<ShelfCard>()

    private var collapsed: Set<ShelfGroup> = emptySet()
    private var sectioned = true
    private var mediaMode: MediaMode = MediaMode.VIDEO

    private var selecting = false
    private val selected = linkedSetOf<String>()

    /** 拖动过程中手指正停在哪个收纳夹上：松手就放进去。 */
    private var dropTarget: String? = null

    /** 长按判定用：手指从哪儿按下的。 */
    private var downRawX = 0f
    private var downRawY = 0f

    // ---------- data ----------

    fun submit(
        newCollections: List<ShelfCard>,
        newFolders: List<ShelfCard>,
        collapsedGroups: Set<ShelfGroup>,
        sectionedView: Boolean,
        mode: MediaMode
    ) {
        // 老写法直接 notifyDataSetChanged：整屏卡片全部重建，封面跟着重新解码，
        // 拖进/拖出收纳夹之后整页会闪一下。这里改成按行做 diff：
        // 只有真正增删的那几行动，其它卡片连 ViewHolder 都不换，封面自然不闪。
        val before = rows.toList()

        collections.clear()
        collections.addAll(newCollections)
        folders.clear()
        folders.addAll(newFolders)
        collapsed = collapsedGroups
        sectioned = sectionedView
        mediaMode = mode
        // 新数据里的尺寸已经是对的，临时覆盖没有意义了。
        previewSpans.clear()
        rebuildRows()

        val after = rows.toList()
        if (before == after) return

        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = before.size

            override fun getNewListSize(): Int = after.size

            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean {
                val a = before[oldPos]
                val b = after[newPos]
                return when {
                    a is Row.Header && b is Row.Header -> a.group == b.group
                    a is Row.CardRow && b is Row.CardRow ->
                        a.group == b.group && a.card.key == b.card.key
                    else -> false
                }
            }

            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                before[oldPos] == after[newPos]
        })
        diff.dispatchUpdatesTo(this)
    }

    private fun rebuildRows() {
        rows.clear()
        if (sectioned) {
            if (collections.isNotEmpty()) {
                rows.add(Row.Header(ShelfGroup.COLLECTION, collections.size, ShelfGroup.COLLECTION in collapsed))
                if (ShelfGroup.COLLECTION !in collapsed) {
                    collections.forEach { rows.add(Row.CardRow(it, ShelfGroup.COLLECTION)) }
                }
            }
            if (folders.isNotEmpty()) {
                rows.add(Row.Header(ShelfGroup.FOLDER, folders.size, ShelfGroup.FOLDER in collapsed))
                if (ShelfGroup.FOLDER !in collapsed) {
                    folders.forEach { rows.add(Row.CardRow(it, ShelfGroup.FOLDER)) }
                }
            }
        } else {
            folders.forEach { rows.add(Row.CardRow(it, ShelfGroup.FOLDER)) }
        }
    }

    fun isHeader(position: Int): Boolean = rows.getOrNull(position) is Row.Header

    fun isEmpty(): Boolean = collections.isEmpty() && folders.isEmpty()

    fun itemAt(position: Int): ShelfCard? = (rows.getOrNull(position) as? Row.CardRow)?.card

    // ---------- 网格尺寸（给 ShelfGridLayoutManager 用） ----------

    private var density = 3f

    /**
     * 拖动改大小时的临时尺寸，只影响排布，不改数据。
     *
     * 改大小时每变一格就重排一次：走数据层要重读磁盘 + 重建整张卡（封面会闪），
     * 这里只覆盖「占几列几行」，卡片和封面都不重建，松手才写盘。
     */
    private val previewSpans = HashMap<String, Pair<Int, Int>>()

    private fun spanW(card: ShelfCard): Int =
        (previewSpans[card.key]?.first ?: card.spanW).coerceIn(1, MAX_SPAN)

    private fun spanH(card: ShelfCard): Int =
        (previewSpans[card.key]?.second ?: card.spanH).coerceIn(1, MAX_SPAN)

    override fun spanWidthAt(position: Int): Int = when (val row = rows.getOrNull(position)) {
        is Row.Header -> Int.MAX_VALUE
        is Row.CardRow -> spanW(row.card)
        null -> 1
    }

    override fun spanHeightAt(position: Int): Int = when (val row = rows.getOrNull(position)) {
        is Row.Header -> 1
        is Row.CardRow -> spanH(row.card)
        null -> 1
    }

    override fun heightPxAt(position: Int, cellHeight: Int): Int {
        val row = rows.getOrNull(position) ?: return cellHeight
        return if (row is Row.Header) {
            (HEADER_HEIGHT_DP * density).toInt()
        } else {
            cellHeight * spanHeightAt(position)
        }
    }

    /** Cards of one half, in the order they are shown. */
    fun cardsOf(group: ShelfGroup): List<ShelfCard> =
        rows.filterIsInstance<Row.CardRow>().filter { it.group == group }.map { it.card }

    /**
     * 乐观移除一张卡片。
     *
     * 拖进收纳夹之后要重新从磁盘算一遍整页（封面、计数），那一步不便宜；
     * 先把这张卡从列表里摘掉并播一下默认的移除动画，手指抬起就能看到它「进去了」，
     * 等真正的数据刷新回来再对齐一次。
     */
    fun detachCard(key: String) {
        val index = rows.indexOfFirst { it is Row.CardRow && it.card.key == key }
        if (index < 0) return
        val row = rows.removeAt(index) as Row.CardRow
        if (row.group == ShelfGroup.FOLDER) {
            folders.removeAll { it.key == key }
        } else {
            collections.removeAll { it.key == key }
        }
        // 分区标题上的数量跟着少一个，避免刷新前显示「(4)」但其实只剩 3 张。
        val headerIndex = rows.indexOfLast { it is Row.Header && it.group == row.group }
        if (headerIndex >= 0) {
            val header = rows[headerIndex] as Row.Header
            rows[headerIndex] = header.copy(count = (header.count - 1).coerceAtLeast(0))
            notifyItemChanged(headerIndex)
        }
        notifyItemRemoved(index)
    }

    // ---------- drag & drop ----------

    fun canMove(from: Int, to: Int): Boolean {
        val a = rows.getOrNull(from) as? Row.CardRow ?: return false
        val b = rows.getOrNull(to) as? Row.CardRow ?: return false
        return a.group == b.group
    }

    fun move(from: Int, to: Int) {
        if (!canMove(from, to) || from == to) return
        rows.add(to, rows.removeAt(from))
        syncLists()
        notifyItemMoved(from, to)
    }

    /** 两类卡片都能拖，但只能在各自那一半里换位（收纳夹不混进图集堆里）。 */
    fun canDrag(position: Int): Boolean {
        val row = rows.getOrNull(position) as? Row.CardRow ?: return false
        return !selecting
    }

    /** 由宿主注入：把手柄按下翻译成 ItemTouchHelper.startDrag。 */
    var onStartDrag: ((RecyclerView.ViewHolder) -> Unit)? = null

    /** 长按 ⋮ 拖动改大小：按下够久时开始、拖动过程中报位移、松手收尾。 */
    var onResizeBegin: ((ShelfCard, View) -> Unit)? = null
    var onResizeStep: ((ShelfCard, Float, Float) -> Unit)? = null
    var onResizeEnd: ((ShelfCard) -> Unit)? = null

    /**
     * 这张卡片能不能拖动改大小。
     *
     * 书架顶层的图集可以，收纳夹内部的图集不行（那里是竖排列表，卡片刻意做成一行高）。
     * 由宿主按「这个 key 在 shelfNodes 里有没有可改的节点」来判断。
     */
    var canResize: ((ShelfCard) -> Boolean)? = null

    fun setPreviewSpan(key: String, width: Int, height: Int) {
        previewSpans[key] = width.coerceIn(1, MAX_SPAN) to height.coerceIn(1, MAX_SPAN)
    }

    fun previewSpan(key: String): Pair<Int, Int>? = previewSpans[key]

    fun clearPreviewSpan() {
        previewSpans.clear()
    }

    /**
     * 手指按在卡片上的小按钮（⋮ / ≡ / ▶）时通知宿主。
     *
     * 宿主的长按拖动计时是从 RecyclerView 的 DOWN 起算的，比子 View 先跑；
     * 有了这个信号，长按到点时就能认出「这是想点按钮，不是想拖卡片」。
     */
    var onControlTouchDown: (() -> Unit)? = null

    /** 高亮「松手放这里」的收纳夹；传 null 取消高亮。 */
    fun setDropTarget(key: String?) {
        if (dropTarget == key) return
        val old = dropTarget
        dropTarget = key
        if (key == null) stopPulse()
        notifyKey(old)
        notifyKey(key)
    }

    // ---------- 落点动画 ----------

    private var pulseAnim: ValueAnimator? = null
    private var pulseView: View? = null

    /**
     * 手指压到收纳夹上时轻轻「呼吸」一下。
     *
     * 只靠一块红色遮罩不够明显（尤其是深色封面），加上缩放之后一眼就能看出
     * 「松手会放进这个夹子」。
     */
    private fun startPulse(view: View) {
        if (pulseView === view && pulseAnim?.isRunning == true) return
        stopPulse()
        pulseView = view
        pulseAnim = ValueAnimator.ofFloat(1f, 1.06f).apply {
            duration = 340L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener {
                val scale = it.animatedValue as Float
                view.scaleX = scale
                view.scaleY = scale
            }
            start()
        }
    }

    private fun stopPulse() {
        pulseAnim?.cancel()
        pulseAnim = null
        pulseView?.scaleX = 1f
        pulseView?.scaleY = 1f
        pulseView = null
    }

    private fun notifyKey(key: String?, payload: Any? = null) {
        if (key == null) return
        val index = rows.indexOfFirst { it is Row.CardRow && it.card.key == key }
        if (index < 0) return
        if (payload == null) notifyItemChanged(index) else notifyItemChanged(index, payload)
    }

    /** Keeps the two source lists in the order the cards were just dragged into. */
    private fun syncLists() {
        val cards = rows.filterIsInstance<Row.CardRow>()
        collections.clear()
        collections.addAll(cards.filter { it.group == ShelfGroup.COLLECTION }.map { it.card })
        folders.clear()
        folders.addAll(cards.filter { it.group == ShelfGroup.FOLDER }.map { it.card })
    }

    // ---------- selection ----------

    fun isSelecting(): Boolean = selecting

    fun selection(): Set<String> = selected.toSet()

    fun selectionCount(): Int = selected.size

    fun allSelected(): Boolean {
        val total = rows.count { it is Row.CardRow }
        return total > 0 && selected.size >= total
    }

    fun enterSelection() {
        if (selecting) return
        selecting = true
        selected.clear()
        notifySelectionChanged()
        onSelectionChanged()
    }

    fun exitSelection() {
        if (!selecting && selected.isEmpty()) return
        selecting = false
        selected.clear()
        notifySelectionChanged()
        onSelectionChanged()
    }

    fun selectAll() {
        selected.clear()
        rows.forEach { row -> if (row is Row.CardRow) selected.add(row.card.key) }
        notifySelectionChanged()
        onSelectionChanged()
    }

    fun clearSelection() {
        selected.clear()
        notifySelectionChanged()
        onSelectionChanged()
    }

    private fun toggleSelection(key: String) {
        if (!selected.add(key)) selected.remove(key)
        notifyKey(key, PAYLOAD_SELECTION)
        onSelectionChanged()
    }

    /** 只让「选中态」那一层重绑，封面和文字都不动。 */
    private fun notifySelectionChanged() {
        if (rows.isNotEmpty()) {
            notifyItemRangeChanged(0, rows.size, PAYLOAD_SELECTION)
        }
    }

    // ---------- recycler ----------

    override fun getItemViewType(position: Int): Int =
        if (rows[position] is Row.Header) TYPE_HEADER else TYPE_CARD

    override fun getItemCount(): Int = rows.size

    class HeaderHolder(val binding: ItemShelfHeaderBinding) : RecyclerView.ViewHolder(binding.root)

    class CardHolder(val binding: ItemShelfCardBinding) : RecyclerView.ViewHolder(binding.root) {
        /** 长按计时任务：卡片被复用时要能取消上一次的。 */
        var pressTask: Runnable? = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        density = parent.resources.displayMetrics.density
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_HEADER) {
            HeaderHolder(ItemShelfHeaderBinding.inflate(inflater, parent, false))
        } else {
            CardHolder(ItemShelfCardBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is Row.Header -> bindHeader(holder as HeaderHolder, row)
            is Row.CardRow -> bindCard(holder as CardHolder, row.card, row.group == ShelfGroup.COLLECTION)
        }
    }

    /**
     * 只刷新「选中态」这一层。
     *
     * 勾选、全选、退出选择模式原来都走 notifyDataSetChanged，整屏卡片重建、封面重新解码，
     * 于是每勾一下就闪一下。选择态只影响遮罩 / 对勾 / 透明度，用 payload 局部刷就够了。
     */
    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        val row = rows.getOrNull(position)
        if (row is Row.CardRow && payloads.isNotEmpty() && PAYLOAD_SELECTION in payloads) {
            applySelection(
                (holder as CardHolder).binding,
                row.card,
                row.group == ShelfGroup.COLLECTION
            )
            return
        }
        onBindViewHolder(holder, position)
    }

    private fun bindHeader(holder: HeaderHolder, header: Row.Header) {
        val b = holder.binding
        val context = holder.itemView.context
        b.tvHeaderTitle.text = context.getString(
            if (header.group == ShelfGroup.COLLECTION) R.string.shelf_section_collections
            else R.string.shelf_section_folders
        )
        b.tvHeaderCount.text = header.count.toString()
        b.tvHeaderChevron.text = if (header.collapsed) "▸" else "▾"
        b.headerRoot.contentDescription = context.getString(
            if (header.collapsed) R.string.shelf_expand else R.string.shelf_collapse
        )
        b.headerRoot.setOnClickListener {
            val nowCollapsed = header.group !in collapsed
            collapsed = if (nowCollapsed) collapsed + header.group else collapsed - header.group
            rebuildRows()
            notifyDataSetChanged()
            onToggleSection(header.group, nowCollapsed)
        }
    }

    /**
     * 长按 ⋮ 改大小的手势。
     *
     * 这一片区域同时被「点 ⋮ 开菜单」和「长按拖卡片排序」盯着，所以处理得很克制：
     * ① DOWN 返回 true 自己吃掉（不然 ⋮ 的点击会被父级拖排抢走），但**不**拦父级拦截：
     *    按着 ⋮ 往上推列表一样能滚，滚起来会收到 CANCEL，这次按下作废；
     * ② 按下先通知宿主 [onControlTouchDown]，长按拖排到点会主动放弃；
     * ③ 手指要真的挪出去一点点（4dp）才算「开始改大小」，按下本身不算 —— 手抖不会误触发；
     *    松手时按「有没有动过、尺寸有没有变」决定：没变 = 点 ⋮ 开菜单，变了 = 存下来。
     *    这里**不**把竖向快速滑动让给列表：改行数本来就是往下拖，手势和滚列表一模一样，
     *    让路的结果就是「明明在拖，页面却滚起来」。
     *
     * DOWN 被吃掉之后 ⋮ 的 OnClickListener 不会再触发，所以菜单在 **UP（脱手）** 里自己
     * 补一次 [onMenu]：按下只是变暗，抬起才算点击——和普通按钮一样，手指按错了还能滑走取消。
     */
    private inner class ResizeHold(
        private val card: ShelfCard,
        private val anchor: View,
        private val cardRoot: View
    ) : View.OnTouchListener {

        private var downRawX = 0f
        private var downRawY = 0f
        private var lastRawX = 0f
        private var lastRawY = 0f

        /** 已经进入「改大小」，之后的位移都要交给宿主。 */
        private var holding = false

        private fun begin() {
            if (holding) return
            holding = true
            anchor.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            // 掐住父级拦截：纵向拖是改行数的主要手势，被列表当滚动抢走就改不了。
            anchor.parent?.requestDisallowInterceptTouchEvent(true)
            onResizeBegin?.invoke(card, cardRoot)
            onResizeStep?.invoke(card, lastRawX - downRawX, lastRawY - downRawY)
        }

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = e.rawX
                    downRawY = e.rawY
                    lastRawX = e.rawX
                    lastRawY = e.rawY
                    holding = false
                    anchor.isPressed = true
                    onControlTouchDown?.invoke()
                    // 按下只是「待命」：不显示框、不拦父级。手指真的挪出去才进改大小。
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    lastRawX = e.rawX
                    lastRawY = e.rawY
                    val dx = lastRawX - downRawX
                    val dy = lastRawY - downRawY
                    if (!holding) {
                        val trigger = RESIZE_START_DP * v.resources.displayMetrics.density
                        if (hypot(dx, dy) <= trigger) return true
                        begin()
                        return true
                    }
                    // 改行数就是往下拖，和滚列表是同一个手势，所以这里一律当改大小。
                    anchor.parent?.requestDisallowInterceptTouchEvent(true)
                    onResizeStep?.invoke(card, dx, dy)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    anchor.isPressed = false
                    anchor.parent?.requestDisallowInterceptTouchEvent(false)
                    if (holding) {
                        holding = false
                        onResizeEnd?.invoke(card)
                    } else if (e.actionMasked == MotionEvent.ACTION_UP) {
                        // 没挪出去 = 点了一下 ⋮，脱手才开菜单。
                        onMenu(card, anchor)
                    }
                    return true
                }
            }
            return false
        }
    }

    /**
     * 长按卡片本体开始拖动排序。
     *
     * 以前右下角挂了个「≡」，既占地方又和 ⋮ 挤在一起；现在直接长按卡片，
     * 这也是大家习惯的手势。按在 ⋮ 上时事件先被它吃掉，所以不会和「拖动改大小」打架。
     *
     * 返回 false 是必须的：让 OnClickListener 继续工作，短按还是打开卡片。
     */
    /**
     * 长按卡片本体开始拖动排序。
     *
     * 怎么区分「拖」和「滚」：不看按住多久，看**手怎么动**——
     * - 慢慢挪一点点（累计不到 10dp、瞬时速度也不快）→ 当拖，卡片跟着走；
     * - 一上来就快速划（瞬时速度超过阈值）或者已经挪出 10dp → 当滚列表，放弃拖动。
     *
     * 所以按下后留 105ms 的最短判定窗（约 6 帧），既不会把单击吃掉，也不会一碰就拖。
     */
    private fun bindLongPressDrag(holder: CardHolder, root: View) {
        // 震动和「抬起」交给宿主在确认是拖之后再给：判定窗短到两帧，单击也会走到这里，
        // 在这里震一下就变成「每点一下卡片都震」。
        val task = Runnable {
            if (selecting) return@Runnable
            if (holder.bindingAdapterPosition == RecyclerView.NO_POSITION) return@Runnable
            onStartDrag?.invoke(holder)
        }
        holder.pressTask?.let { root.removeCallbacks(it) }
        holder.pressTask = task
        // 速度用系统的 VelocityTracker 算：比「两点差除以时间」稳，也更接近系统
        // 判定 fling 的口径（系统自己也是这么算的）。
        var tracker: VelocityTracker? = null
        root.setOnTouchListener { v, e ->
            val vt = tracker ?: VelocityTracker.obtain().also { tracker = it }
            vt.addMovement(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = e.rawX
                    downRawY = e.rawY
                    v.removeCallbacks(task)
                    v.postDelayed(task, CARD_HOLD_MS)
                }
                MotionEvent.ACTION_MOVE -> {
                    val slop = maxOf(
                        ViewConfiguration.get(v.context).scaledTouchSlop,
                        (CARD_HOLD_SLOP_DP * v.resources.displayMetrics.density).toInt()
                    )
                    val moved = hypot(e.rawX - downRawX, e.rawY - downRawY)
                    vt.computeCurrentVelocity(1000)
                    val speed = hypot(vt.xVelocity, vt.yVelocity)   // px/s
                    // 快速起手（速度过线）或已经挪出阈值 → 这是滚列表，不启动拖动。
                    if (moved > slop || speed > CARD_FLING_PX_PER_SEC) v.removeCallbacks(task)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(task)
                    vt.recycle()
                    tracker = null
                }
            }
            false
        }
    }

    /** 选中态：遮罩、对勾、⋮ / ▶ 让位、未选中的变暗。 */
    private fun applySelection(
        b: ItemShelfCardBinding,
        card: ShelfCard,
        isCollection: Boolean
    ) {
        val picked = card.key in selected
        b.vSelectDim.visibility = if (selecting) View.VISIBLE else View.GONE
        b.tvCheck.visibility = if (selecting) View.VISIBLE else View.GONE
        b.tvCheck.text = if (picked) "✓" else ""
        b.tvCheck.setBackgroundResource(
            if (picked) R.drawable.bg_check_circle_on else R.drawable.bg_check_circle
        )
        b.btnCardMenu.visibility = if (selecting) View.GONE else View.VISIBLE
        // Video folders get a small ▶ so they can be played without expanding the list.
        // 它待在左上角，右下角留给 ⋮。
        b.btnCardPlay.visibility =
            if (!selecting && !isCollection && mediaMode == MediaMode.VIDEO) {
                View.VISIBLE
            } else {
                View.GONE
            }
        b.cardRoot.alpha = if (selecting && !picked) 0.55f else 1f
    }

    private fun bindCard(holder: CardHolder, card: ShelfCard, isCollection: Boolean) {
        val b = holder.binding
        val context = holder.itemView.context
        val density = context.resources.displayMetrics.density

        b.tvName.text = card.title
        b.tvBadge.text = card.badge
        b.tvTag.visibility = if (isCollection) View.VISIBLE else View.GONE

        val covers = card.covers
        if (covers.isNotEmpty()) {
            b.tvCardEmpty.visibility = View.GONE
            // 解码尺寸给得比格子实际大小宽裕些：封面可以被放大到 2~3 倍，
            // 按格子本身的大小解码一放大就糊了。
            // 图集和收纳夹都能一格一图；只有一张时 CoverCropMath 会自动铺满整张卡。
            b.coverMosaic.bind(
                files = covers,
                specs = card.specs,
                columns = card.gridColumns,
                rows = card.gridRows,
                cellWidthPx = (240f * density).toInt(),
                cellHeightPx = (220f * density).toInt()
            )
        } else {
            // 空收纳夹：封面区给一句提示，别留一块纯黑让人以为加载失败。
            b.coverMosaic.clear()
            b.tvCardEmpty.visibility = View.VISIBLE
        }

        applySelection(b, card, isCollection)
        bindLongPressDrag(holder, b.cardRoot)

        val isDropTarget = isCollection && card.key == dropTarget && !selecting
        b.tvDropHint.visibility = if (isDropTarget) View.VISIBLE else View.GONE
        if (isDropTarget) startPulse(b.cardRoot) else if (pulseView === b.cardRoot) stopPulse()

        b.cardRoot.setOnClickListener {
            if (selecting) toggleSelection(card.key) else onOpen(card)
        }
        b.cardRoot.setOnLongClickListener {
            if (selecting) {
                toggleSelection(card.key)
                true
            } else {
                false
            }
        }
        b.btnCardMenu.setOnClickListener { onMenu(card, b.btnCardMenu) }
        val markControl = View.OnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) onControlTouchDown?.invoke()
            false
        }
        // ⋮：短按开菜单，按住 300ms 之后上下左右拖就是改大小。
        // 计时放在这里而不是用系统长按，是为了能继续拿 MOVE 算「拖了几格」，
        // 并且一按下就通知宿主，让列表那边的长按拖排主动让路。
        // 收纳夹和书架上的图集都走这条路，只有收纳夹内部的图集保持普通按钮。
        val resizable = isCollection || canResize?.invoke(card) == true
        b.btnCardMenu.setOnTouchListener(
            if (resizable) ResizeHold(card, b.btnCardMenu, b.cardRoot) else markControl
        )
        b.btnCardPlay.setOnTouchListener(markControl)
        b.btnCardPlay.setOnClickListener { onPlay(card) }
    }

    private companion object {
        const val TYPE_HEADER = 0
        const val TYPE_CARD = 1

        /** onBindViewHolder 的局部刷新标记：只更新选中态。 */
        const val PAYLOAD_SELECTION = "selection"

        /** 收纳夹最大 3×3。 */
        const val MAX_SPAN = 3


        /** 长按卡片多久算「要拖动排序」。比系统长按稍快，手感更利落。 */
        const val CARD_HOLD_MS = 105L

        /** 按住期间手指移动超过这个距离就当滚列表（比原来宽一点，减少误拖）。 */
        const val CARD_HOLD_SLOP_DP = 10f

        /** 速度超过这个值（px/s，约 400dp/s）就认定是在滑列表，不启动拖动。 */
        const val CARD_FLING_PX_PER_SEC = 1200f

        /** 手指挪出去这么多（dp）才算开始改大小，防手抖误触。 */
        const val RESIZE_START_DP = 4f

        const val HEADER_HEIGHT_DP = 42f
    }
}
