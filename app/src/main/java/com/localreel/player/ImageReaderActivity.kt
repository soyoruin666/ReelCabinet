package com.localreel.player

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.LruCache
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.localreel.player.databinding.ActivityImageReaderBinding
import com.localreel.player.databinding.ItemImagePageBinding
import com.localreel.player.databinding.ItemPhotoStripBinding
import com.localreel.player.databinding.ItemWebtoonPageBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Full-screen picture reader.
 *
 * - Horizontal swipe turns pages; pictures are sized in pixels so they sit centred,
 *   and only a picture taller than the screen scrolls vertically.
 * - A draggable thumbnail strip at the bottom: drag it and the page follows whatever
 *   thumbnail is in the middle; tap a thumbnail to jump there.
 * - ‹ › buttons step one picture at a time.
 * - Tapping the picture toggles the tools (name / strip / buttons) and they fade out on
 *   their own after a moment.
 * - Swiping past the last (or first) picture offers to move to the next / previous album.
 */
class ImageReaderActivity : AppCompatActivity() {

    private lateinit var binding: ActivityImageReaderBinding
    private lateinit var pageAdapter: ImagePageAdapter
    private lateinit var stripAdapter: StripAdapter
    private lateinit var stripLayout: LinearLayoutManager

    private var albums: List<File> = emptyList()
    private var albumIndex = 0

    private var folder: File = File("/")
    /** 书架上的自定义名字；换到别的图集时清空，回到目录本名。 */
    private var folderAlias: String? = null
    private var sortMode: SortMode = SortMode.NAME
    private var includeHidden: Boolean = true
    private var images: List<ImageItem> = emptyList()

    /** True when a series card was opened: pages are gathered from sub-folders too. */
    private var recursive: Boolean = true

    private var chromeVisible = true
    private var stripProgrammatic = false
    private var stripDragging = false
    private var lastStripJumpAt = 0L
    private var lastScrubAt = 0L
    private var syncingSeek = false
    private var scrubbing = false

    /** 竖向（条漫）阅读：整本图连成一条，上下滑动，而不是一屏一张。 */
    private var webtoon = false
    private var lastWebtoonSyncAt = 0L
    private var lastWebtoonIndex = -1
    private lateinit var webtoonAdapter: WebtoonAdapter
    private val readerPrefs by lazy {
        getSharedPreferences("local_reel_reader", MODE_PRIVATE)
    }

    private var pendingEdge = 0
    private var pendingEdgeAt = 0L
    private var loadToken = 0
    private var downX = 0f
    private var downY = 0f
    private var downOnChrome = false

    private val ui = Handler(Looper.getMainLooper())
    private val autoHide = Runnable { setChrome(false) }
    private val releaseStrip = Runnable { stripProgrammatic = false }
    private val hideEdgeHint = Runnable {
        binding.tvEdgeHint.animate().alpha(0f).setDuration(220)
            .withEndAction { binding.tvEdgeHint.visibility = View.GONE }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityImageReaderBinding.inflate(layoutInflater)
        setContentView(binding.root)

        folder = File(intent.getStringExtra(EXTRA_FOLDER) ?: "/")
        folderAlias = intent.getStringExtra(EXTRA_TITLE)
        sortMode = runCatching {
            SortMode.valueOf(intent.getStringExtra(EXTRA_SORT) ?: SortMode.NAME.name)
        }.getOrDefault(SortMode.NAME)
        includeHidden = intent.getBooleanExtra(EXTRA_HIDDEN, true)
        recursive = intent.getBooleanExtra(EXTRA_RECURSIVE, true)

        val paths = intent.getStringArrayListExtra(EXTRA_ALBUMS).orEmpty()
        val list = paths.map { File(it) }.filter { it.isDirectory }.toMutableList()
        if (list.none { it.absolutePath == folder.absolutePath }) list.add(0, folder)
        albums = list
        albumIndex = albums.indexOfFirst { it.absolutePath == folder.absolutePath }.coerceAtLeast(0)

        setupWindow()
        webtoon = readerPrefs.getBoolean(KEY_VERTICAL, false)
        setupPager()
        setupWebtoon()
        setupStrip()
        setupSeekBar()
        setupChrome()

        load(startIndex = intent.getIntExtra(EXTRA_INDEX, 0))
    }

    override fun onDestroy() {
        super.onDestroy()
        ui.removeCallbacksAndMessages(null)
    }

    // ---------- window ----------

    private fun setupWindow() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        WindowInsetsControllerCompat(window, binding.root).apply {
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val cut = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.readerTop.setPadding(
                dp(8) + cut.left, dp(14) + cut.top, dp(16) + cut.right, dp(10)
            )
            binding.readerBottom.setPadding(
                dp(12) + cut.left, dp(14), dp(12) + cut.right, dp(14) + cut.bottom
            )
            insets
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // ---------- pager ----------

    private fun setupPager() {
        pageAdapter = ImagePageAdapter(
            viewport = { viewportPx() },
            onTap = { toggleChrome() }
        )
        binding.imagePager.adapter = pageAdapter
        binding.imagePager.orientation = ViewPager2.ORIENTATION_HORIZONTAL
        binding.imagePager.offscreenPageLimit = 1
        binding.imagePager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                super.onPageSelected(position)
                updateCounter(position)
                if (!scrubbing) {
                    syncingSeek = true
                    binding.seekStrip.max = (images.size - 1).coerceAtLeast(0)
                    binding.seekStrip.progress = position.coerceAtLeast(0)
                    syncingSeek = false
                }
                stripAdapter.setCurrent(position)
                if (!stripDragging) scrollStripTo(position, smooth = false)
                prefetchNeighbours(position)
            }
        })
    }

    /**
     * 竖读：整本图放进一条纵向列表，每张按整宽和自身比例取高，前后紧贴。
     * 横向 pager 继续保留，切回来时位置不变。
     */
    private fun setupWebtoon() {
        webtoonAdapter = WebtoonAdapter(
            viewport = { viewportPx() },
            onTap = { toggleChrome() }
        )
        binding.rvWebtoon.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.VERTICAL, false)
        binding.rvWebtoon.adapter = webtoonAdapter
        binding.rvWebtoon.itemAnimator = null
        binding.rvWebtoon.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (!webtoon) return
                // 程序化跳转之后的回声不算用户滚动
                if (SystemClock.uptimeMillis() - lastWebtoonSyncAt < 240L) return
                val pos = firstVisibleWebtoonIndex()
                if (pos == lastWebtoonIndex) return
                lastWebtoonIndex = pos
                updateCounter(pos)
                if (!scrubbing) {
                    syncingSeek = true
                    binding.seekStrip.max = (images.size - 1).coerceAtLeast(0)
                    binding.seekStrip.progress = pos
                    syncingSeek = false
                }
                if (!stripDragging) scrollStripTo(pos, smooth = false)
                prefetchNeighbours(pos)
            }
        })
        applyReaderMode()
    }

    private fun viewportPx(): Pair<Int, Int> {
        val w = binding.readerRoot.width
        val h = binding.readerRoot.height
        return if (w > 0 && h > 0) w to h
        else resources.displayMetrics.widthPixels to resources.displayMetrics.heightPixels
    }

    /** 当前正在看的那一张：横读看 pager，竖读看列表最上面那张。 */
    private fun pageIndex(): Int =
        if (webtoon) firstVisibleWebtoonIndex() else binding.imagePager.currentItem

    private fun firstVisibleWebtoonIndex(): Int {
        val lm = binding.rvWebtoon.layoutManager as? LinearLayoutManager ?: return 0
        return lm.findFirstVisibleItemPosition()
            .takeIf { it != RecyclerView.NO_POSITION } ?: 0
    }

    /** 只挪画面，不动下方列表/进度条，避免和「拖动列表」互相打架。 */
    private fun moveContentTo(index: Int, smooth: Boolean) {
        if (index !in images.indices) return
        if (webtoon) {
            lastWebtoonSyncAt = SystemClock.uptimeMillis()
            lastWebtoonIndex = index
            if (smooth) binding.rvWebtoon.smoothScrollToPosition(index)
            else binding.rvWebtoon.scrollToPosition(index)
        } else if (binding.imagePager.currentItem != index) {
            binding.imagePager.setCurrentItem(index, smooth)
        }
    }

    /** 跳到某一页，并把列表、进度条、角标一起对齐。 */
    private fun goTo(index: Int, smooth: Boolean) {
        if (index !in images.indices) return
        moveContentTo(index, smooth)
        updateCounter(index)
        syncingSeek = true
        binding.seekStrip.max = (images.size - 1).coerceAtLeast(0)
        binding.seekStrip.progress = index
        syncingSeek = false
        stripAdapter.setCurrent(index)
        scrollStripTo(index, smooth)
    }

    private fun applyReaderMode() {
        binding.imagePager.visibility = if (webtoon) View.GONE else View.VISIBLE
        binding.rvWebtoon.visibility = if (webtoon) View.VISIBLE else View.GONE
        binding.btnReaderMode.text =
            getString(if (webtoon) R.string.reader_vertical else R.string.reader_horizontal)
        binding.btnReaderMode.contentDescription = getString(R.string.reader_switch_layout)
        binding.tvReaderHint.text =
            getString(if (webtoon) R.string.reader_hint_vertical else R.string.reader_hint)
        if (webtoon && images.isNotEmpty()) webtoonAdapter.submit(images)
    }

    private fun toggleReaderMode() {
        val keep = pageIndex()
        webtoon = !webtoon
        readerPrefs.edit().putBoolean(KEY_VERTICAL, webtoon).apply()
        applyReaderMode()
        if (keep in images.indices) {
            if (webtoon) {
                lastWebtoonSyncAt = SystemClock.uptimeMillis()
                lastWebtoonIndex = keep
                binding.rvWebtoon.post { binding.rvWebtoon.scrollToPosition(keep) }
            } else {
                binding.imagePager.setCurrentItem(keep, false)
            }
            updateCounter(keep)
            syncingSeek = true
            binding.seekStrip.max = (images.size - 1).coerceAtLeast(0)
            binding.seekStrip.progress = keep
            syncingSeek = false
            scrollStripTo(keep, smooth = false)
        }
        setChrome(true)
    }

    /** Observes every gesture without consuming it, to catch a swipe past an edge page. */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                downY = ev.rawY
                downOnChrome = insideChrome(ev.rawX, ev.rawY)
            }
            MotionEvent.ACTION_UP -> {
                if (!downOnChrome) {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (webtoon) {
                        // 竖读时换图集是「继续上划 / 继续下划」，横划留给列表本身
                        if (abs(dy) > dp(56) && abs(dy) > abs(dx) * 1.2f) {
                            requestEdge(if (dy < 0) 1 else -1)
                        }
                    } else if (abs(dx) > dp(56) && abs(dx) > abs(dy) * 1.2f) {
                        requestEdge(if (dx < 0) 1 else -1)
                    }
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    /** Swipes that start on the toolbars (e.g. dragging the strip) never change album. */
    private fun insideChrome(x: Float, y: Float): Boolean {
        val location = IntArray(2)
        for (bar in listOf<View>(binding.readerTop, binding.readerBottom)) {
            if (bar.visibility != View.VISIBLE) continue
            bar.getLocationOnScreen(location)
            if (x >= location[0] && x <= location[0] + bar.width &&
                y >= location[1] && y <= location[1] + bar.height
            ) {
                return true
            }
        }
        return false
    }

    /**
     * Called when a swipe went past an edge. The first attempt only explains what the
     * next swipe will do; doing it again within a couple of seconds switches album.
     */
    private fun requestEdge(direction: Int) {
        if (images.isEmpty()) return
        // 竖读看「还能不能继续滚」，横读看 pager 有没有到最后一页
        val atEdge = if (webtoon) {
            if (direction > 0) !binding.rvWebtoon.canScrollVertically(1)
            else !binding.rvWebtoon.canScrollVertically(-1)
        } else {
            if (direction > 0) pageIndex() >= images.lastIndex
            else pageIndex() <= 0
        }
        if (!atEdge) return

        val target = albumIndex + direction
        if (target !in albums.indices) {
            showEdgeHint(
                getString(if (direction > 0) R.string.reader_edge_last else R.string.reader_edge_first)
            )
            pendingEdge = 0
            return
        }

        val now = SystemClock.uptimeMillis()
        if (pendingEdge == direction && now - pendingEdgeAt < 2600L) {
            pendingEdge = 0
            goToAlbum(direction)
            return
        }

        pendingEdge = direction
        pendingEdgeAt = now
        val name = albums[target].name.ifEmpty { albums[target].absolutePath }
        if (direction > 0) {
            showEdgeHint(
                getString(
                    if (webtoon) R.string.reader_edge_next_v else R.string.reader_edge_next,
                    name
                )
            )
        } else {
            showEdgeHint(
                getString(
                    if (webtoon) R.string.reader_edge_prev_v else R.string.reader_edge_prev,
                    name
                )
            )
        }
    }

    private fun goToAlbum(direction: Int) {
        pendingEdge = 0
        val target = albumIndex + direction
        if (target !in albums.indices) {
            showEdgeHint(
                getString(if (direction > 0) R.string.reader_edge_last else R.string.reader_edge_first)
            )
            return
        }
        load(
            startIndex = if (direction > 0) 0 else Int.MAX_VALUE,
            direction = direction,
            fromAlbum = target
        )
    }

    /** Warms the bitmap cache around the current page so strip dragging stays instant. */
    private fun prefetchNeighbours(position: Int) {
        if (!this::stripAdapter.isInitialized) return
        val (vw, vh) = viewportPx()
        listOf(position - 1, position + 1).forEach { index ->
            val file = images.getOrNull(index)?.file ?: return@forEach
            ImagePageCache.prefetch(file, vw, vh)
        }
    }

    /** The bar under the strip: drag it to jump anywhere in a long album. */
    private fun setupSeekBar() {
        binding.seekStrip.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {
                scrubbing = true
                ui.removeCallbacks(autoHide)
            }

            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || syncingSeek) return
                val now = SystemClock.uptimeMillis()
                if (now - lastScrubAt < 80L) return
                lastScrubAt = now
                moveContentTo(progress, smooth = false)
                scrollStripTo(progress, smooth = false)
            }

            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {
                scrubbing = false
                val settled = (seekBar?.progress ?: pageIndex())
                    .coerceIn(0, (images.size - 1).coerceAtLeast(0))
                moveContentTo(settled, smooth = false)
                scrollStripTo(settled, smooth = true)
                if (chromeVisible) {
                    ui.removeCallbacks(autoHide)
                    ui.postDelayed(autoHide, 3600L)
                }
            }
        })
    }

    // ---------- thumbnail strip ----------

    private fun setupStrip() {
        stripAdapter = StripAdapter { index -> onStripPick(index) }
        stripLayout = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvStrip.layoutManager = stripLayout
        binding.rvStrip.adapter = stripAdapter
        binding.rvStrip.itemAnimator = null

        binding.rvStrip.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or_, _ ->
            if (r - l != or_ - ol) updateStripPadding()
        }
        updateStripPadding()

        binding.rvStrip.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (stripProgrammatic) return
                val centre = centreStripIndex() ?: return
                if (centre != stripAdapter.currentPosition()) stripAdapter.setCurrent(centre)
                val now = SystemClock.uptimeMillis()
                if (now - lastStripJumpAt < 70L) return
                lastStripJumpAt = now
                if (pageIndex() != centre) moveContentTo(centre, smooth = false)
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                when (newState) {
                    RecyclerView.SCROLL_STATE_DRAGGING -> {
                        stripDragging = true
                        stripProgrammatic = false
                        // Keep the strip on screen while it is being dragged.
                        ui.removeCallbacks(autoHide)
                    }
                    RecyclerView.SCROLL_STATE_IDLE -> {
                        stripDragging = false
                        stripProgrammatic = false
                        // Make sure the page matches whatever thumbnail ended up in the middle.
                        val settled = centreStripIndex()
                        if (settled != null && settled != pageIndex()) {
                            moveContentTo(settled, smooth = false)
                        }
                        if (stripAdapter.itemCount > 0) snapStrip()
                        if (chromeVisible) {
                            ui.removeCallbacks(autoHide)
                            ui.postDelayed(autoHide, 3600L)
                        }
                    }
                }
            }
        })
    }

    /** Half-screen padding on both ends so the middle of the strip is the current page. */
    private fun updateStripPadding() {
        val width = binding.rvStrip.width
        if (width <= 0) return
        val half = ((width - dp(STRIP_ITEM_DP)) / 2).coerceAtLeast(0)
        if (binding.rvStrip.paddingLeft == half) return
        // 这个方法会被 layout 变化回调触发；在 layout 里直接改 padding 会让 RecyclerView
        // 反复重排（严重时子 View 的 ViewHolder 对不上）。挪到下一帧再改。
        if (binding.rvStrip.isInLayout) {
            binding.rvStrip.post { updateStripPadding() }
            return
        }
        binding.rvStrip.setPadding(half, 0, half, 0)
        binding.rvStrip.post { scrollStripTo(pageIndex(), smooth = false) }
    }

    private fun centreStripIndex(): Int? {
        val rv = binding.rvStrip
        if (rv.childCount == 0) return null
        val middle = rv.width / 2
        var best = -1
        var bestDistance = Int.MAX_VALUE
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i)
            val position = rv.getChildAdapterPosition(child)
            if (position == RecyclerView.NO_POSITION) continue
            val distance = abs((child.left + child.right) / 2 - middle)
            if (distance < bestDistance) {
                bestDistance = distance
                best = position
            }
        }
        return if (best >= 0) best else null
    }

    private fun scrollStripTo(index: Int, smooth: Boolean) {
        // 竖读列表的滚动回调可能早于 setupStrip 完成，别在这里炸掉整个页面。
        if (!this::stripAdapter.isInitialized) return
        if (index < 0 || index >= stripAdapter.itemCount) return
        if (binding.rvStrip.width == 0) return
        stripProgrammatic = true
        ui.removeCallbacks(releaseStrip)
        ui.postDelayed(releaseStrip, 700L)

        val child = stripLayout.findViewByPosition(index)
        if (smooth && child != null) {
            val shift = (child.left + child.right) / 2 - binding.rvStrip.width / 2
            if (shift != 0) binding.rvStrip.smoothScrollBy(shift, 0)
        } else {
            stripLayout.scrollToPositionWithOffset(index, 0)
        }
    }

    private fun snapStrip() {
        val rv = binding.rvStrip
        if (rv.childCount == 0) return
        val middle = rv.width / 2
        var nearest: View? = null
        var bestDistance = Int.MAX_VALUE
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i)
            val distance = abs((child.left + child.right) / 2 - middle)
            if (distance < bestDistance) {
                bestDistance = distance
                nearest = child
            }
        }
        val child = nearest ?: return
        val shift = (child.left + child.right) / 2 - middle
        if (abs(shift) < 2) return
        stripProgrammatic = true
        ui.removeCallbacks(releaseStrip)
        ui.postDelayed(releaseStrip, 700L)
        rv.smoothScrollBy(shift, 0)
    }

    private fun onStripPick(index: Int) {
        setChrome(true)
        scrollStripTo(index, smooth = true)
        if (index != pageIndex()) {
            moveContentTo(index, smooth = true)
        }
    }

    // ---------- chrome ----------

    private fun setupChrome() {
        binding.btnReaderBack.setOnClickListener { finish() }
        binding.btnReaderMode.setOnClickListener { toggleReaderMode() }
        binding.tvReaderSort.text = sortLabel(sortMode)
        binding.tvReaderSort.setOnClickListener {
            sortMode = sortMode.next()
            binding.tvReaderSort.text = sortLabel(sortMode)
            val current = images.getOrNull(pageIndex())?.file?.absolutePath
            load(startIndex = 0, keepFile = current)
            setChrome(true)
        }
        binding.btnReaderPrev.setOnClickListener { stepImage(-1) }
        binding.btnReaderNext.setOnClickListener { stepImage(1) }
        setChrome(true)
    }

    private fun stepImage(direction: Int) {
        if (images.isEmpty()) return
        val next = pageIndex() + direction
        if (next in images.indices) {
            goTo(next, smooth = true)
            setChrome(true)
        } else {
            goToAlbum(direction)
        }
    }

    private fun setChrome(visible: Boolean) {
        chromeVisible = visible
        ui.removeCallbacks(autoHide)
        val targetAlpha = if (visible) 1f else 0f
        listOf<View>(binding.readerTop, binding.readerBottom).forEach { bar ->
            bar.animate().cancel()
            if (visible) {
                // Must be visible before fading in, otherwise the animation is not drawn.
                bar.visibility = View.VISIBLE
            }
            bar.animate().alpha(targetAlpha).setDuration(160).withEndAction {
                if (!visible) bar.visibility = View.INVISIBLE
            }.start()
        }
        if (visible) ui.postDelayed(autoHide, 3600L)
    }

    private fun toggleChrome() = setChrome(!chromeVisible)

    private fun showEdgeHint(text: String) {
        ui.removeCallbacks(hideEdgeHint)
        val hint = binding.tvEdgeHint
        hint.animate().cancel()
        hint.text = text
        hint.visibility = View.VISIBLE
        hint.alpha = 0f
        hint.animate().alpha(1f).setDuration(140).start()
        ui.postDelayed(hideEdgeHint, 2400L)
    }

    // ---------- data ----------

    private fun load(
        startIndex: Int,
        keepFile: String? = null,
        direction: Int = 0,
        fromAlbum: Int = albumIndex
    ) {
        val token = ++loadToken
        lifecycleScope.launch {
            var index = fromAlbum
            var list = withContext(Dispatchers.IO) {
                loadAlbum(albums.getOrElse(index) { folder })
            }
            // Skipping albums without pictures, so "next album" always lands on something.
            var guard = 0
            while (list.isEmpty() && direction != 0 && guard < albums.size) {
                index += direction
                if (index !in albums.indices) break
                list = withContext(Dispatchers.IO) { loadAlbum(albums[index]) }
                guard++
            }
            if (token != loadToken) return@launch
            if (direction != 0 && list.isEmpty()) {
                // Nothing to show in that direction: keep the current album untouched.
                showEdgeHint(
                    getString(if (direction > 0) R.string.reader_edge_last else R.string.reader_edge_first)
                )
                return@launch
            }

            if (index != albumIndex) folderAlias = null
            albumIndex = index
            folder = albums.getOrElse(index) { folder }

            images = list
            pageAdapter.submit(list)
            stripAdapter.submit(list)
            if (webtoon) webtoonAdapter.submit(list)

            val target = when {
                keepFile != null -> list.indexOfFirst { it.file.absolutePath == keepFile }
                    .takeIf { it >= 0 } ?: 0
                startIndex == Int.MAX_VALUE -> (list.size - 1).coerceAtLeast(0)
                else -> startIndex.coerceIn(0, (list.size - 1).coerceAtLeast(0))
            }

            binding.rvStrip.post {
                if (token != loadToken || isFinishing) return@post
                updateStripPadding()
                stripAdapter.setCurrent(target)
                scrollStripTo(target, smooth = false)
            }
            syncingSeek = true
            binding.seekStrip.max = (list.size - 1).coerceAtLeast(0)
            binding.seekStrip.progress = target
            syncingSeek = false
            binding.imagePager.setCurrentItem(target, false)
            if (webtoon) {
                lastWebtoonSyncAt = SystemClock.uptimeMillis()
                lastWebtoonIndex = target
                binding.rvWebtoon.post {
                    if (token != loadToken || isFinishing) return@post
                    binding.rvWebtoon.scrollToPosition(target)
                }
            }
            updateCounter(target)
            binding.tvReaderEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            // 第一次打开图集时讲这一页怎么翻、怎么切条漫；之后不再出现。
            if (list.isNotEmpty()) {
                Tour.showSteps(
                    binding.readerRoot,
                    TOUR_READER,
                    getString(R.string.tour_reader_title),
                    listOf(
                        R.string.tour_reader_1,
                        R.string.tour_reader_2,
                        R.string.tour_reader_3,
                        R.string.tour_reader_4
                    ),
                    bottomDp = 116,
                    delayMs = 650L
                )
            }
            if (direction != 0) {
                showEdgeHint(getString(R.string.reader_album_switch, albumIndex + 1, albums.size))
            }
        }
    }

    /** One series card = one album: pages come from the folder and its chapter sub-folders. */
    private fun loadAlbum(dir: File): List<ImageItem> {
        val pages = runCatching {
            if (recursive) VideoScanner.listImagesDeep(dir, includeHidden, sortMode)
            else VideoScanner.listImages(dir, includeHidden, sortMode)
        }.getOrDefault(emptyList())
        // If the recursive walk found nothing (odd permissions, one broken sub-folder),
        // fall back to the pages sitting directly in the folder so the card still opens.
        if (pages.isNotEmpty()) return pages
        return runCatching { VideoScanner.listImages(dir, includeHidden, sortMode) }
            .getOrDefault(emptyList())
    }

    /** Header shows the series plus the chapter the current page belongs to. */
    private fun updateLocation(position: Int) {
        val base = folderAlias ?: folder.name.ifEmpty { folder.absolutePath }
        val chapter = images.getOrNull(position)?.chapter.orEmpty()
        binding.tvReaderFolder.text = if (chapter.isEmpty()) base else "$base · $chapter"
    }

    private fun updateCounter(position: Int) {
        updateLocation(position)
        if (images.isEmpty()) {
            binding.tvReaderCounter.text = "0 / 0"
            binding.tvReaderName.text = ""
            return
        }
        binding.tvReaderCounter.text =
            getString(R.string.image_counter, position + 1, images.size)
        binding.tvReaderName.text = images.getOrNull(position)?.name ?: ""
    }

    private fun sortLabel(mode: SortMode): String = getString(
        when (mode) {
            SortMode.NAME -> R.string.sort_name
            SortMode.NAME_DESC -> R.string.sort_name_desc
            SortMode.MODIFIED_DESC -> R.string.sort_time
            SortMode.MODIFIED_ASC -> R.string.sort_time_asc
            SortMode.RANDOM -> R.string.sort_random
        }
    )

    // ---------- page adapter ----------

    class ImagePageAdapter(
        private val viewport: () -> Pair<Int, Int>,
        private val onTap: () -> Unit
    ) : RecyclerView.Adapter<ImagePageAdapter.PageHolder>() {

        private val items = mutableListOf<ImageItem>()

        fun submit(newItems: List<ImageItem>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        /**
         * The position this holder was last bound to. Fragment-free: `bindingAdapterPosition`
         * is still NO_POSITION while the page is being bound (cache hits answer synchronously),
         * so the size pass would be skipped and the picture would stay at its raw pixel size.
         */
        class PageHolder(val binding: ItemImagePageBinding) : RecyclerView.ViewHolder(binding.root) {
            var boundPosition: Int = -1
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder =
            PageHolder(ItemImagePageBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: PageHolder, position: Int) {
            val item = items[position]
            val b = holder.binding
            val (vw, vh) = viewport()
            val boundPosition = position
            holder.boundPosition = position

            b.tvPageError.visibility = View.GONE
            b.ivImage.visibility = View.VISIBLE
            b.ivImage.setImageDrawable(null)
            b.pageScroll.scrollTo(0, 0)

            // Reset the frame to one screen tall: short pictures then sit in the middle.
            b.pageContainer.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, vh
            )
            b.ivImage.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )

            val tap = View.OnClickListener { onTap() }
            b.ivImage.setOnClickListener(tap)
            b.pageScroll.setOnClickListener(tap)

            ImagePageCache.load(b.ivImage, item.file, vw, vh) { bitmap ->
                if (holder.boundPosition != boundPosition) return@load
                if (bitmap == null) {
                    b.ivImage.visibility = View.INVISIBLE
                    b.tvPageError.visibility = View.VISIBLE
                    return@load
                }
                b.ivImage.visibility = View.VISIBLE
                b.ivImage.setImageBitmap(bitmap)
                applySize(b, bitmap, vw, vh)
            }
        }

        /**
         * Sizes the picture in pixels.
         *
         * A normal page is scaled to fit the screen with a small margin all round and is
         * centred by the frame, so it is never glued to an edge. Only a real long strip
         * (webtoon, long screenshot) fills the width and scrolls vertically.
         */
        private fun applySize(b: ItemImagePageBinding, bitmap: Bitmap, vw: Int, vh: Int) {
            if (vw <= 0 || vh <= 0 || bitmap.width <= 0 || bitmap.height <= 0) return
            val density = b.root.resources.displayMetrics.density
            val inset = (5 * density).toInt()
            val availableWidth = (vw - inset * 2).coerceAtLeast(1)
            val availableHeight = (vh - inset * 2).coerceAtLeast(1)

            val imageRatio = bitmap.height.toFloat() / bitmap.width
            val screenRatio = vh.toFloat() / vw
            val longStrip = imageRatio > screenRatio * 1.35f

            val scale = if (longStrip) {
                vw.toFloat() / bitmap.width
            } else {
                min(availableWidth.toFloat() / bitmap.width, availableHeight.toFloat() / bitmap.height)
            }
            val width = max(1, (bitmap.width * scale).toInt())
            val height = max(1, (bitmap.height * scale).toInt())

            // FrameLayout positions children from their own layout_gravity (the container's
            // android:gravity is ignored), so pass Gravity.CENTER explicitly here.
            b.ivImage.scaleType = ImageView.ScaleType.FIT_CENTER
            b.ivImage.layoutParams = FrameLayout.LayoutParams(width, height, Gravity.CENTER)
            b.pageContainer.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                if (longStrip) max(vh, height) else vh
            )
            b.pageScroll.scrollTo(0, 0)
        }

        override fun getItemCount(): Int = items.size
    }

    // ---------- webtoon (vertical, continuous) ----------

    /**
     * 竖向阅读的一条流：每张图整宽，高度 = 宽 × 图高/图宽。
     *
     * 这里不用 fitCenter 也不用 margin，图与图之间就是严丝合缝的——之前「图片之间有
     * 空隙」是因为每张图被当成独立一屏（上下留了 inset），连续滚动自然会出现黑缝。
     */
    class WebtoonAdapter(
        private val viewport: () -> Pair<Int, Int>,
        private val onTap: () -> Unit
    ) : RecyclerView.Adapter<WebtoonAdapter.PageHolder>() {

        private val items = mutableListOf<ImageItem>()

        fun submit(newItems: List<ImageItem>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        class PageHolder(val binding: ItemWebtoonPageBinding) :
            RecyclerView.ViewHolder(binding.root) {
            var boundPosition: Int = -1
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder =
            PageHolder(
                ItemWebtoonPageBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            )

        override fun onBindViewHolder(holder: PageHolder, position: Int) {
            val item = items[position]
            val b = holder.binding
            val boundPosition = position
            holder.boundPosition = position
            val (vw, vh) = viewport()
            val width = vw.coerceAtLeast(1)

            b.ivWebtoon.setOnClickListener { onTap() }
            b.ivWebtoon.setImageDrawable(null)
            // 先占个近似高度，图片解码完再按真实比例收紧，滚动时不会整条跳。
            b.ivWebtoon.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (width * 1.4f).toInt().coerceAtLeast(1)
            )

            ImagePageCache.load(b.ivWebtoon, item.file, width, vh) { bitmap ->
                if (holder.boundPosition != boundPosition) return@load
                if (bitmap == null || bitmap.width <= 0) return@load
                b.ivWebtoon.setImageBitmap(bitmap)
                // 向上取整：宁可重叠半个像素，也不要留出 1px 的黑缝
                val height = ceil(width.toFloat() * bitmap.height / bitmap.width).toInt()
                // 只动内层 ImageView：根 View 的 LayoutParams 归 RecyclerView 管。
                b.ivWebtoon.layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    height.coerceAtLeast(1)
                )
            }
        }

        override fun getItemCount(): Int = items.size
    }

    // ---------- strip adapter ----------

    class StripAdapter(
        private val onPick: (Int) -> Unit
    ) : RecyclerView.Adapter<StripAdapter.StripHolder>() {

        private val items = mutableListOf<ImageItem>()
        private var current = 0

        fun submit(newItems: List<ImageItem>) {
            items.clear()
            items.addAll(newItems)
            current = current.coerceIn(0, (items.size - 1).coerceAtLeast(0))
            notifyDataSetChanged()
        }

        fun currentPosition(): Int = current

        fun setCurrent(position: Int) {
            if (position == current) return
            val old = current
            current = position
            if (old in items.indices) notifyItemChanged(old)
            if (position in items.indices) notifyItemChanged(position)
        }

        class StripHolder(val binding: ItemPhotoStripBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): StripHolder =
            StripHolder(ItemPhotoStripBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: StripHolder, position: Int) {
            val item = items[position]
            val b = holder.binding
            val context = holder.itemView.context
            val density = context.resources.displayMetrics.density
            b.stripRoot.setBackgroundResource(
                if (position == current) R.drawable.bg_strip_item_on else R.drawable.bg_strip_item
            )
            ThumbnailLoader.loadImage(
                context,
                b.ivThumb,
                item.file,
                (56 * density).toInt(),
                (54 * density).toInt()
            )
            b.stripRoot.setOnClickListener { onPick(position) }
        }

        override fun getItemCount(): Int = items.size
    }

    companion object {
        private const val STRIP_ITEM_DP = 64
        private const val KEY_VERTICAL = "reader_vertical"
        /** 阅读页教程只弹一次，和书架的 key 分开记。 */
        private const val TOUR_READER = "tour_reader_page"
        private const val EXTRA_FOLDER = "folder"
        private const val EXTRA_INDEX = "index"
        private const val EXTRA_SORT = "sort"
        private const val EXTRA_HIDDEN = "hidden"
        private const val EXTRA_ALBUMS = "albums"
        private const val EXTRA_RECURSIVE = "recursive"
        private const val EXTRA_TITLE = "title"

        fun intent(
            context: Context,
            folder: File,
            index: Int,
            sortMode: SortMode,
            includeHidden: Boolean,
            albums: List<File>,
            recursive: Boolean = false,
            title: String? = null
        ): Intent = Intent(context, ImageReaderActivity::class.java).apply {
            putExtra(EXTRA_FOLDER, folder.absolutePath)
            putExtra(EXTRA_INDEX, index)
            putExtra(EXTRA_SORT, sortMode.name)
            putExtra(EXTRA_HIDDEN, includeHidden)
            putStringArrayListExtra(EXTRA_ALBUMS, ArrayList(albums.map { it.absolutePath }))
            putExtra(EXTRA_RECURSIVE, recursive)
            title?.let { putExtra(EXTRA_TITLE, it) }
        }
    }
}

/**
 * Decodes reader pages off the UI thread and keeps a small bitmap cache, so dragging the
 * thumbnail strip can switch pages quickly instead of re-decoding on every step.
 */
private object ImagePageCache {

    private val memory = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 6).toInt().coerceAtLeast(8 * 1024 * 1024)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /**
     * 单张图的像素预算。
     *
     * 早先这里是 36M 像素：一张 1080×30000 的条漫按 ARGB_8888 解码要 130MB，
     * 前后再各预取一张，进程直接 OOM —— 表现就是「点开图片闪退」。9M 像素
     * （ARGB 36MB / RGB565 18MB）在 1080p 手机上肉眼几乎看不出差别。
     */
    private const val MAX_PIXELS = 9_000_000L

    private val executor = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())

    fun load(view: ImageView, file: File, width: Int, height: Int, onReady: (Bitmap?) -> Unit) {
        val key = "p#${file.absolutePath}#${file.lastModified()}#${width}x$height"
        view.tag = key

        val cached = memory.get(key)
        if (cached != null) {
            deliver(onReady, cached)
            return
        }

        executor.execute {
            val bitmap = decode(file, width)
            if (bitmap != null) cache(key, bitmap)
            main.post { if (view.tag == key) deliver(onReady, bitmap) }
        }
    }

    fun prefetch(file: File, width: Int, height: Int) {
        val key = "p#${file.absolutePath}#${file.lastModified()}#${width}x$height"
        if (memory.get(key) != null) return
        executor.execute {
            if (memory.get(key) != null) return@execute
            val bitmap = decode(file, width)
            if (bitmap != null) cache(key, bitmap)
        }
    }

    /** 大于缓存三分之一的图只用于当前页，不往里塞，免得把邻近页全挤掉。 */
    private fun cache(key: String, bitmap: Bitmap) {
        if (bitmap.byteCount > memory.maxSize() / 3) return
        runCatching { memory.put(key, bitmap) }
    }

    /** 回调里任何异常都不该把阅读页带走：坏一张图就只坏那一张。 */
    private fun deliver(onReady: (Bitmap?) -> Unit, bitmap: Bitmap?) {
        runCatching { onReady(bitmap) }.onFailure {
            android.util.Log.w("ImagePageCache", "bind failed", it)
        }
    }

    private fun decode(file: File, targetWidth: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sample = 1
            while (bounds.outWidth / (sample * 2) >= targetWidth) sample *= 2

            // Long screenshots can be huge; cap the pixel count so decoding stays safe.
            while (bounds.outWidth.toLong() / sample * (bounds.outHeight / sample) > MAX_PIXELS) {
                sample *= 2
            }

            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig =
                    if (bounds.outHeight > bounds.outWidth * 3) Bitmap.Config.RGB_565
                    else Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(file.absolutePath, options)
        } catch (_: Throwable) {
            // 包括 OutOfMemoryError：一张图解不出来就让位给下一张，而不是整页崩掉。
            null
        }
    }
}
