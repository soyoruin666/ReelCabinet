package com.localreel.player

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.os.SystemClock
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.localreel.player.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private companion object {
        /** 长按多久开始拖动。系统默认 400ms，太慢，手指一动还会退化成滚动。 */
        const val LONG_PRESS_MS = 240L

        /** 书架一个单元格的高度；1×1 卡片就正好一格，收纳夹按行数翻倍。 */
        const val SHELF_CELL_DP = 124

        /** 收纳夹最大 3×3，和 ShelfAdapter 保持一致。 */
        const val MAX_SPAN = 3

        /**
         * 自定义封面存在应用私有目录，最长边 1280px。
         * 不能压太小：裁切时可以放大 2~3 倍，源图太小一放大就糊。
         */
        const val COVER_MAX_SIDE = 1280

        /** 挑封面时最多扫这么多张候选图，避免一个巨型图集把面板卡住。 */
        const val COVER_CANDIDATE_LIMIT = 240

        /** 按住不动多久才认定是「真要拖」，从而亮出抬起和震动。 */
        const val DRAG_VISUAL_HOLD_MS = 160L


        /** 每个页面各自的教程 key：一条只弹一次，互不影响。 */
        const val TOUR_SHELF = "tour_shelf_main"
        const val TOUR_COLLECTION = "tour_shelf_collection"
        const val TOUR_EMPTY = "tour_shelf_empty"
        const val TOUR_FOLDER = "tour_folder_detail"
        const val TOUR_PLAYER = "tour_player"
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var exoPlayer: ExoPlayer
    private lateinit var adapter: VideoPagerAdapter
    private lateinit var browserAdapter: BrowserAdapter
    private lateinit var shelfAdapter: ShelfAdapter
    private lateinit var fileAdapter: VideoFileAdapter
    private lateinit var library: Library
    private lateinit var videoShelfStore: ShelfStore
    private lateinit var imageShelfStore: ShelfStore

    private var shelfNodes: MutableList<ShelfNode> = mutableListOf()
    private var activeCollectionId: String? = null

    /** Video mode: true when the shelf is on screen instead of the player. */
    private var videoOnShelf: Boolean = true

    /** Video mode: player is paused and the shelf was opened on top of it. */
    private var peekShelf: Boolean = false

    /** Folder whose contents are expanded as a list (video mode only). */
    private var folderDetailDir: File? = null
    private var folderVideos: List<VideoItem> = emptyList()

    /** Parents of the folder currently expanded, so back walks up instead of jumping out. */
    private val detailStack = mutableListOf<File>()

    // drag-to-seek bookkeeping
    private var seekDragging = false
    private var seekBase = 0L
    private var seekSpan = 90_000L
    private var seekTarget = 0L

    /** What the shelf currently shows: collections on top, loose folders below. */
    private data class ShelfContent(
        val collections: List<ShelfCard>,
        val folders: List<ShelfCard>
    ) {
        fun isEmpty(): Boolean = collections.isEmpty() && folders.isEmpty()
    }

    private var shelfContent = ShelfContent(emptyList(), emptyList())
    private lateinit var shelfGrid: ShelfGridLayoutManager

    /** 正在等用户从相册挑封面的收纳夹 id。 */
    private var pendingCoverId: String? = null

    /** 这次要换几张封面：跟着收纳夹的「几乘几」走。 */
    private var pendingCoverSlots: Int = 1

    /** 这次相册选图是「单图铺满」而不是多格。 */
    private var pendingSingleCover: Boolean = false

    /** 这次相册选图是给某个文件夹换封面（不是收纳夹），值是文件夹路径。 */
    private var pendingFolderCover: String? = null

    private val pickCoverLauncher = registerForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris -> onCoversPicked(uris) }

    /** 裁切页改完取景回来，只需要重画书架（参数已经存好了）。 */
    private val cropLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) loadShelf()
    }

    private val progressHandler = Handler(Looper.getMainLooper())

    private var currentDir: File = Environment.getExternalStorageDirectory()
    private var browsingDir: File? = null
    private var mode: MediaMode = MediaMode.VIDEO
    private var sortMode: SortMode = SortMode.NAME
    private var loopSingle: Boolean = true
    private var cleanMode: Boolean = false

    private var currentPlayingPosition: Int = -1
    private var isUserSeeking: Boolean = false
    private var isSpeed2x: Boolean = false
    private var loadedOnce: Boolean = false

    private var isLandscape: Boolean = false
    private var isPanelOpen: Boolean = false
    private var speedDotPulse: ObjectAnimator? = null
    private var drawerJob: Job? = null
    private var loadGeneration: Int = 0
    /** 书架第一次加载完成之前才显示「加载中」，之后的空列表是真空列表，不要再盖一层。 */
    private var shelfLoaded: Boolean = false
    private var pendingJump: Int = -1

    private var insetLeft: Int = 0
    private var insetRight: Int = 0
    private var insetTop: Int = 0
    private var insetBottom: Int = 0

    private val legacyPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            onStoragePermissionReady()
        } else {
            showPermissionState()
        }
    }

    private val progressUpdater = object : Runnable {
        override fun run() {
            if (!isUserSeeking && ::exoPlayer.isInitialized && mode == MediaMode.VIDEO) {
                val duration = exoPlayer.duration
                val position = exoPlayer.currentPosition
                if (duration > 0) {
                    val progress = ((position * 1000L) / duration).toInt().coerceIn(0, 1000)
                    binding.seekBar.progress = progress
                    binding.tvCurrentTime.text = formatTime(position)
                    binding.tvTotalTime.text = formatTime(duration)
                }
            }
            progressHandler.postDelayed(this, 250L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.keepScreenOn = true

        library = Library(this)
        videoShelfStore = ShelfStore(this, MediaMode.VIDEO)
        imageShelfStore = ShelfStore(this, MediaMode.IMAGE)
        mode = library.mode
        sortMode = library.sortMode
        loopSingle = library.loopSingle
        currentDir = library.folderFor(mode)
        // Roots are recorded only when the user imports something, so the library never
        // silently treats the whole device storage as its scan scope.

        setupImmersiveWindow()
        setupPlayer()
        setupPager()
        setupControls()
        setupDrawer()
        setupShelf()
        setupFolderDetail()
        setupInsets()
        setupBackHandling()

        applyOrientationUi(
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE,
            rescalePanel = false
        )
        applyModeUi()
        updateFolderChip()

        // 上一次如果崩了，起码让人知道去哪儿看原因。
        if (App.crashLog() != null) {
            Toast.makeText(this, R.string.shelf_crash_found, Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        if (hasStoragePermission()) {
            if (!loadedOnce) {
                loadedOnce = true
                hideStateOverlay()
                loadCurrentFolder()
            } else if (playing() && adapter.itemCount > 0) {
                exoPlayer.playWhenReady = true
            }
            progressHandler.post(progressUpdater)
        } else {
            showPermissionState()
        }
    }

    override fun onPause() {
        super.onPause()
        progressHandler.removeCallbacks(progressUpdater)
        if (isSpeed2x) setFastForward(false)
        if (::exoPlayer.isInitialized) exoPlayer.playWhenReady = false
    }

    override fun onDestroy() {
        super.onDestroy()
        progressHandler.removeCallbacks(progressUpdater)
        if (::exoPlayer.isInitialized) exoPlayer.release()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isPanelOpen) {
            isPanelOpen = false
            binding.videoListPanel.visibility = View.GONE
            binding.listScrim.visibility = View.GONE
        }
        applyOrientationUi(newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE)
    }

    /** Hardware/remote up-down still switches episodes. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (mode == MediaMode.VIDEO && adapter.itemCount > 1) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    switchRelative(1); return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    switchRelative(-1); return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun switchRelative(delta: Int) {
        val next = (binding.viewPager.currentItem + delta).coerceIn(0, adapter.itemCount - 1)
        if (next != binding.viewPager.currentItem) {
            binding.viewPager.setCurrentItem(next, true)
        }
    }

    // ---------- library / media loading ----------

    private fun updateFolderChip() {
        binding.tvFolderChip.text = currentDir.name.ifEmpty { currentDir.absolutePath }
    }

    private fun loadCurrentFolder() {
        updateFolderChip()
        when {
            playing() -> loadVideos()
            folderDetailDir != null -> loadFolderDetail(folderDetailDir!!)
            else -> loadShelf()
        }
    }

    /** True while a video is actually on screen and playing. */
    private fun playing(): Boolean =
        mode == MediaMode.VIDEO && !videoOnShelf && !peekShelf

    /** True while the shelf (or a folder inside it) covers the screen. */
    private fun onShelf(): Boolean = !playing()

    private fun shelfStore(): ShelfStore =
        storeFor(mode)

    private fun storeFor(forMode: MediaMode): ShelfStore =
        if (forMode == MediaMode.VIDEO) videoShelfStore else imageShelfStore

    private fun loadVideos() {
        val generation = ++loadGeneration
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                VideoScanner.listVideos(currentDir, library.includeHidden, sortMode)
            }
            if (generation != loadGeneration) return@launch

            if (items.isEmpty()) {
                adapter.getHolderAt(currentPlayingPosition)?.detachPlayer()
                exoPlayer.stop()
                currentPlayingPosition = -1
                adapter.submitList(emptyList())
                binding.tvCounter.visibility = View.GONE
                showEmptyState(video = true, shelf = false)
            } else {
                hideStateOverlay()
                adapter.getHolderAt(currentPlayingPosition)?.detachPlayer()
                currentPlayingPosition = -1
                adapter.submitList(items)
                val jump = pendingJump.coerceIn(0, items.lastIndex)
                pendingJump = -1
                binding.viewPager.setCurrentItem(jump, false)
                binding.viewPager.post { playAt(jump) }
            }
            if (isPanelOpen) refreshDrawer()
        }
    }

    // ---------- shelf (folders as cards, shared by both modes) ----------

    private fun loadShelf() {
        // 只有第一次进来才盖一层「加载中」。列表被拖空、或者刚把最后一张卡放进收纳夹时
        // 列表也确实是空的，那不该闪一下 loading。
        if (!shelfLoaded && this::shelfAdapter.isInitialized && shelfAdapter.isEmpty()) {
            binding.stateOverlay.visibility = View.VISIBLE
            binding.tvStateTitle.text = getString(R.string.shelf_loading)
            binding.tvStateDesc.text = ""
            binding.btnStateAction.visibility = View.GONE
            binding.btnStateSwitch.visibility = View.GONE
        }
        val generation = ++loadGeneration
        val forMode = mode
        val collectionId = activeCollectionId
        lifecycleScope.launch {
            val content = withContext(Dispatchers.IO) { buildShelfContent(forMode, collectionId) }
            if (generation != loadGeneration) return@launch
            shelfLoaded = true
            shelfContent = content
            shelfAdapter.submit(
                newCollections = content.collections,
                newFolders = content.folders,
                collapsedGroups = shelfStore().collapsedGroups(),
                sectionedView = collectionId == null,
                mode = forMode
            )
            updateShelfBar()
            val collection = activeCollection()
            if (content.isEmpty() && collection != null) {
                binding.stateOverlay.visibility = View.VISIBLE
                binding.tvStateTitle.text = collection.name
                binding.tvStateDesc.text = getString(R.string.shelf_collection_empty)
                binding.btnStateAction.visibility = View.VISIBLE
                binding.btnStateAction.text = getString(R.string.shelf_pick_from_shelf)
                binding.btnStateAction.setOnClickListener { addFolderToShelf() }
                binding.btnStateSwitch.visibility = View.GONE
            } else if (content.isEmpty()) {
                showEmptyState(video = forMode == MediaMode.VIDEO, shelf = true)
            } else {
                hideStateOverlay()
            }
            maybeShowShelfTour()
        }
    }

    /**
     * 书架上的教程：第一次进书架讲卡片怎么用，第一次进收纳夹讲夹子怎么用，
     * 空书架则先教怎么把东西导进来。三种情况各记各的，看过就不再弹。
     */
    private fun maybeShowShelfTour() {
        if (isFinishing || isDestroyed) return
        if (!onShelf() || folderDetailDir != null || shelfSelecting()) return
        val host = binding.rootContainer
        if (activeCollectionId != null) {
            Tour.showSteps(
                host,
                TOUR_COLLECTION,
                getString(R.string.tour_collection_title),
                listOf(
                    R.string.tour_collection_1,
                    R.string.tour_collection_2,
                    R.string.tour_collection_3
                ),
                bottomDp = 96,
                guard = { shelfTourValid(inCollection = true) }
            )
        } else if (shelfContent.collections.isEmpty() && shelfContent.folders.isEmpty()) {
            Tour.showSteps(
                host,
                TOUR_EMPTY,
                getString(R.string.tour_empty_title),
                listOf(
                    R.string.tour_empty_1,
                    R.string.tour_empty_2,
                    R.string.tour_empty_3
                ),
                bottomDp = 96,
                guard = { shelfTourValid(inCollection = false) }
            )
        } else {
            Tour.showSteps(
                host,
                TOUR_SHELF,
                getString(R.string.tour_shelf_title),
                listOf(
                    R.string.tour_shelf_1,
                    R.string.tour_shelf_2,
                    R.string.tour_shelf_3,
                    R.string.tour_shelf_4
                ),
                bottomDp = 72,
                guard = { shelfTourValid(inCollection = false) }
            )
        }
    }

    /** 教程卡延时弹出前再确认一次：人可能已经点进别的页面了。 */
    private fun shelfTourValid(inCollection: Boolean): Boolean =
        !isFinishing && !isDestroyed && onShelf() && folderDetailDir == null &&
            !shelfSelecting() && (activeCollectionId != null) == inCollection

    /**
     * Collections and loose folders are kept apart so the shelf has two clear halves.
     * Inside a collection only its folders are shown, without section headers.
     */
    private fun buildShelfContent(forMode: MediaMode, collectionId: String?): ShelfContent {
        val store = if (forMode == MediaMode.VIDEO) videoShelfStore else imageShelfStore
        // No automatic full-device scan: a fresh shelf stays empty until the user imports
        // a folder, otherwise the first launch dumps every media folder into one shelf.
        val nodes = store.loadOrSeed { emptyList() }
        // 老数据里同一层既存了父目录、又存了它的子图集：书架上只显示父卡，
        // 子条目却还留在数据里，一删父卡就「散开」成一堆原本看不见的卡。
        // 这里把被父目录覆盖的子条目真正删掉，让「删掉」就是删掉。
        if (dedupeNested(nodes)) store.save(nodes)
        shelfNodes = nodes
        val hidden = library.includeHidden

        if (collectionId != null) {
            val collection = nodes.filterIsInstance<ShelfNode.Collection>()
                .firstOrNull { it.id == collectionId }
            val folders = collection
                ?.let { collectionEntries(it) }
                ?.map { folderCard(it, forMode, hidden, aliasOf(it.absolutePath)) }
                .orEmpty()
            return ShelfContent(emptyList(), folders)
        }

        val collections = mutableListOf<ShelfCard>()
        val folders = mutableListOf<ShelfCard>()
        // 同一层里父目录和它的子图集都在时，只留父目录这一张卡：父卡本来就代表整棵树，
        // 子图集再各占一格只是把同一个文件夹摊开成一堆，看着反而乱。
        val topPaths = nodes.filterIsInstance<ShelfNode.Folder>().map { it.path }
        val nestedTop = nestedPaths(topPaths)
        nodes.forEach { node ->
            when (node) {
                is ShelfNode.Folder -> {
                    if (node.path in nestedTop) return@forEach
                    val dir = ShelfStore.existingFolder(node.path) ?: return@forEach
                    folders += folderCard(
                        dir, forMode, hidden, node.alias, node.spanW, node.spanH, node
                    )
                }
                is ShelfNode.Collection -> {
                    val dirs = collectionEntries(node)
                    // 空收纳夹也要出现：刚建完就看不见它，用户根本没法往里放东西。
                    if (dirs.isEmpty()) {
                        collections += ShelfCard(
                            isCollection = true,
                            key = node.id,
                            title = node.name,
                            covers = emptyList(),
                            badge = getString(R.string.shelf_empty_badge),
                            countHint = 0,
                            spanW = node.spanW,
                            spanH = node.spanH
                        )
                        return@forEach
                    }
                    // 自定义封面按顺序占前面的格子，剩下的用各文件夹里的图补齐；
                    // 几乘几就显示几张，所以最多取 spanW×spanH 张。
                    val covers = collectionCovers(node, dirs, forMode, hidden)
                    collections += ShelfCard(
                        isCollection = true,
                        key = node.id,
                        title = node.name,
                        covers = covers.files,
                        specs = covers.specs,
                        badge = getString(R.string.shelf_folder_count, dirs.size),
                        countHint = dirs.size,
                        spanW = node.spanW,
                        spanH = node.spanH,
                        coverCols = node.coverCols,
                        coverRows = node.coverRows
                    )
                }
            }
        }
        return ShelfContent(collections, folders)
    }

    /**
     * 同一层里「祖先也在这层」的路径 —— 父子重复时，这些子路径不再单独出卡。
     *
     * 只看路径前缀，不看目录里有没有媒体：父卡点开就是递归读，内容本来都在父卡里，
     * 子图集再占一格只是把同一个文件夹摊成好几张，摆两次而已。
     */
    private fun nestedPaths(paths: List<String>): Set<String> {
        if (paths.size < 2) return emptySet()
        return paths.filter { path ->
            paths.any { other -> other != path && path.startsWith("$other/") }
        }.toSet()
    }

    /**
     * 把「同一层里被父目录覆盖的子图集」从数据里真正删掉，返回是否改过。
     *
     * 2.0.3 只藏不删：书架上看着只有父卡，删掉父卡却冒出一堆原本看不见的子图集。
     * 现在导入时会问分层，选「整张」就只存一条；这里顺手把老数据也收拾干净，
     * 让「删掉」就是删掉，背后不留东西。
     */
    private fun dedupeNested(nodes: MutableList<ShelfNode>): Boolean {
        var changed = false
        val topFolders = nodes.filterIsInstance<ShelfNode.Folder>()
        val nestedTop = nestedPaths(topFolders.map { it.path })
        if (nestedTop.isNotEmpty()) {
            nodes.removeAll { it is ShelfNode.Folder && it.path in nestedTop }
            changed = true
        }
        nodes.filterIsInstance<ShelfNode.Collection>().forEach { collection ->
            val nested = nestedPaths(collection.folders.toList())
            if (nested.isNotEmpty()) {
                collection.folders.removeAll(nested.toSet())
                changed = true
            }
        }
        return changed
    }

    /**
     * 收纳夹里要列出来的图集：和书架同一套规则，父子都在时只留父。
     *
     * 不做「父目录是壳就删掉」那套过滤 —— 一个只装了父目录的收纳夹不能因此变成
     * 「空收纳夹」，父卡本来就装着它下面的全部子图集。
     */
    private fun collectionEntries(collection: ShelfNode.Collection): List<File> {
        val dirs = collection.folders.mapNotNull { ShelfStore.existingFolder(it) }
        if (dirs.size < 2) return dirs
        val nested = nestedPaths(dirs.map { it.absolutePath })
        return dirs.filter { it.absolutePath !in nested }
    }

    private fun folderCard(
        dir: File,
        forMode: MediaMode,
        hidden: Boolean,
        alias: String? = null,
        spanW: Int = 1,
        spanH: Int = 1,
        node: ShelfNode.Folder? = null
    ): ShelfCard {
        // Counts sub-folders too, so a parent folder never shows "0" while holding episodes.
        // Depth matches the reader, so the number on the card is what you can actually page.
        val count = VideoScanner.countMediaDeep(dir, forMode, hidden, if (forMode == MediaMode.IMAGE) 4 else 3)
        val covers = folderCardCovers(node, dir, forMode, hidden)
        return ShelfCard(
            isCollection = false,
            key = dir.absolutePath,
            // 只改书架上的显示名，磁盘里的目录名一个字都不动。
            title = alias?.takeIf { it.isNotBlank() }
                ?: dir.name.ifEmpty { dir.absolutePath },
            covers = covers.files,
            specs = covers.specs,
            badge = count.toString(),
            countHint = count,
            spanW = spanW.coerceIn(1, MAX_SPAN),
            spanH = spanH.coerceIn(1, MAX_SPAN),
            coverCols = node?.coverCols ?: 0,
            coverRows = node?.coverRows ?: 0
        )
    }

    /**
     * 图集卡片的封面：和收纳夹一样，自己设的优先，不够再用文件夹里的图补满格。
     *
     * 没有节点（收纳夹内部那张、或者只是顺手列出来的文件夹）时保持老样子：
     * 一张封面，不为了多看几张去翻目录。
     */
    private fun folderCardCovers(
        node: ShelfNode.Folder?,
        dir: File,
        forMode: MediaMode,
        hidden: Boolean
    ): CoverSet {
        if (node == null) {
            return CoverSet(
                listOfNotNull(folderCover(dir, forMode, hidden)),
                listOf(CropSpec.DEFAULT)
            )
        }
        val slots = node.coverSlotCount
        val picked = mutableListOf<File>()
        val specs = mutableListOf<CropSpec>()
        node.covers.forEachIndexed { index, path ->
            if (picked.size >= slots) return@forEachIndexed
            val file = File(path)
            if (!file.isFile) return@forEachIndexed
            picked.add(file)
            specs.add(node.crops.getOrNull(index) ?: CropSpec.DEFAULT)
        }
        if (picked.size >= slots) return CoverSet(picked, specs)
        // 用户明确选了「一张铺满」，就别拿自动封面去补空格。
        if (node.singleCover && picked.isNotEmpty()) {
            return CoverSet(picked.take(1), specs.take(1))
        }
        val need = slots - picked.size
        val auto = mutableListOf<File>()
        folderCover(dir, forMode, hidden)?.let { auto.add(it) }
        if (auto.size < need) {
            // 还不够就多拿几张同目录里的（只读这一层，不为一张封面递归整棵树）。
            val more = if (forMode == MediaMode.IMAGE) {
                runCatching { VideoScanner.listImages(dir, hidden, SortMode.NAME) }
                    .getOrDefault(emptyList()).map { it.file }
            } else {
                runCatching { VideoScanner.listVideos(dir, hidden, SortMode.NAME) }
                    .getOrDefault(emptyList()).map { it.file }
            }
            for (file in more) {
                if (auto.size >= need) break
                if (auto.none { it.absolutePath == file.absolutePath }) auto.add(file)
            }
        }
        auto.take(need).forEach {
            picked.add(it)
            specs.add(CropSpec.DEFAULT)
        }
        return CoverSet(picked.take(slots), specs.take(slots))
    }

    /**
     * 文件夹卡片的封面：用户自己换过的优先，没换过就取目录里的第一张。
     * 收纳夹的自动封面也走这里，所以收藏夹换了封面，收纳夹那一格会跟着变。
     *
     * 这一层没有媒体时往下找一层（父目录常见的形态）：否则一张明明装着好几本
     * 图集的父目录卡，封面永远是空的。
     */
    private fun folderCover(dir: File, forMode: MediaMode, hidden: Boolean): File? =
        storeFor(forMode).folderCover(dir.absolutePath)
            ?: firstMedia(dir, forMode, hidden)
            ?: firstMediaDeep(dir, forMode, hidden)

    /**
     * 收纳夹卡片上的封面：先是用户自己选的，后面按文件夹顺序补自动封面。
     * 张数严格等于格子数（1×2 两张、3×3 九张），多出来的不显示。
     */
    private fun collectionCovers(
        collection: ShelfNode.Collection,
        dirs: List<File>,
        forMode: MediaMode,
        hidden: Boolean
    ): CoverSet {
        val slots = collection.coverSlots
        val picked = mutableListOf<File>()
        val specs = mutableListOf<CropSpec>()
        collection.covers.forEachIndexed { index, path ->
            if (picked.size >= slots) return@forEachIndexed
            val file = File(path)
            if (!file.isFile) return@forEachIndexed
            picked.add(file)
            // 少了文件的那一格要和它的取景参数一起跳过，不然参数会整体错位。
            specs.add(collection.crops.getOrNull(index) ?: CropSpec.DEFAULT)
        }
        if (picked.size >= slots) return CoverSet(picked, specs)

        // 「单图铺满」：用户明确选了整张卡只放一张，就别再拿自动封面补满格子。
        if (collection.singleCover && picked.isNotEmpty()) {
            return CoverSet(picked.take(1), specs.take(1))
        }

        val need = slots - picked.size
        val auto = mutableListOf<File>()
        // 每个文件夹先来一张，保证九宫格里能看出「这里面有好几本」。
        // 这一张取的是文件夹自己的封面——收藏夹换了封面，收纳夹第一格跟着变。
        dirs.forEach { dir ->
            if (auto.size >= need) return@forEach
            folderCover(dir, forMode, hidden)?.let { auto.add(it) }
        }
        if (auto.size < need) {
            // 还不够就多拿几张同目录里的（只读这一层，不为了一张封面去递归整棵树）。
            for (dir in dirs) {
                if (auto.size >= need) break
                val more = if (forMode == MediaMode.IMAGE) {
                    runCatching { VideoScanner.listImages(dir, hidden, SortMode.NAME) }
                        .getOrDefault(emptyList()).map { it.file }
                } else {
                    runCatching { VideoScanner.listVideos(dir, hidden, SortMode.NAME) }
                        .getOrDefault(emptyList()).map { it.file }
                }
                for (file in more) {
                    if (auto.size >= need) break
                    if (auto.none { it.absolutePath == file.absolutePath }) auto.add(file)
                }
            }
        }
        auto.take(need).forEach {
            picked.add(it)
            specs.add(CropSpec.DEFAULT)
        }
        return CoverSet(picked.take(slots), specs.take(slots))
    }

    /** 封面文件与它们各自的取景参数，必须同进同退。 */
    private data class CoverSet(val files: List<File>, val specs: List<CropSpec>)

    /** 某个目录在书架上的显示名（没有自定义就是 null）。 */
    private fun aliasOf(path: String): String? =
        shelfNodes.filterIsInstance<ShelfNode.Folder>()
            .firstOrNull { it.path == path }?.alias

    private fun firstMedia(dir: File, forMode: MediaMode, hidden: Boolean): File? {
        val files = dir.listFiles() ?: return null
        return files.asSequence()
            .filter { it.isFile }
            .filter { hidden || !it.name.startsWith(".") }
            .filter {
                if (forMode == MediaMode.VIDEO) VideoScanner.isSupportedVideo(it)
                else VideoScanner.isSupportedImage(it)
            }
            .minByOrNull { it.name.lowercase() }
    }

    /**
     * 往下找第一张图 / 第一个视频，给「自己这一层什么都没有」的父目录当封面。
     *
     * 广度优先 + 按名字排序，所以看到的是最靠前那一本图集的第一页，而不是随机一张。
     * 目录数封顶，避免误挂到大目录上时把书架拖慢。
     */
    private fun firstMediaDeep(dir: File, forMode: MediaMode, hidden: Boolean): File? {
        val queue = ArrayDeque<File>()
        queue.add(dir)
        var visited = 0
        while (queue.isNotEmpty() && visited < 120) {
            val current = queue.removeFirst()
            visited++
            firstMedia(current, forMode, hidden)?.let { return it }
            val children = current.listFiles() ?: continue
            children.asSequence()
                .filter { it.isDirectory }
                .filter { hidden || !it.name.startsWith(".") }
                .filter { !(current == dir && it.name == "Android") }
                .sortedBy { it.name.lowercase() }
                .forEach { queue.add(it) }
        }
        return null
    }

    private fun updateShelfBar() {
        val collection = activeCollection()
        binding.tvShelfTitle.text = collection?.name ?: getString(
            if (mode == MediaMode.VIDEO) R.string.shelf_video_title else R.string.shelf_image_title
        )
        binding.btnShelfBack.visibility =
            if (collection != null || peekShelf) View.VISIBLE else View.GONE
        binding.btnShelfMode.text = getString(
            if (mode == MediaMode.VIDEO) R.string.mode_video else R.string.mode_image
        )
        binding.btnShelfMode.contentDescription =
            getString(if (mode == MediaMode.VIDEO) R.string.mode_switch_to_image else R.string.mode_switch_to_video)
        updateBatchBar()
    }

    private fun shelfSelecting(): Boolean =
        this::shelfAdapter.isInitialized && shelfAdapter.isSelecting()

    private fun updateBatchBar() {
        if (!this::shelfAdapter.isInitialized) return
        val selecting = shelfAdapter.isSelecting()
        val count = shelfAdapter.selectionCount()
        val detail = folderDetailDir != null
        binding.batchBar.visibility =
            if (selecting && onShelf() && !detail) View.VISIBLE else View.GONE
        binding.shelfBar.visibility =
            if (!selecting && onShelf() && !detail) View.VISIBLE else View.GONE
        binding.tvBatchCount.text = getString(R.string.shelf_batch_title, count)
        binding.btnBatchAll.text = getString(
            if (shelfAdapter.allSelected()) R.string.shelf_batch_none else R.string.shelf_batch_all
        )
        binding.btnBatchOut.visibility = if (activeCollectionId != null) View.VISIBLE else View.GONE
        binding.btnBatchMove.alpha = if (count > 0) 1f else 0.45f
        binding.btnBatchRemove.alpha = if (count > 0) 1f else 0.45f
    }

    private fun activeCollection(): ShelfNode.Collection? {
        val id = activeCollectionId ?: return null
        return shelfNodes.filterIsInstance<ShelfNode.Collection>().firstOrNull { it.id == id }
    }

    private fun openShelfCard(card: ShelfCard) {
        // 换页了就把上一页的教程卡收掉，别让它飘在新页面上（不算「看过」）。
        Tour.dismiss(binding.rootContainer)
        if (card.isCollection) {
            activeCollectionId = card.key
            loadShelf()
            return
        }
        val dir = File(card.key)
        // A picture card is one series: the reader gathers its chapter sub-folders too.
        if (mode == MediaMode.VIDEO) openFolderDetail(dir)
        else openImageReader(dir, 0, recursive = true)
    }

    // ---------- folder detail (videos inside one folder) ----------

    private fun setupFolderDetail() {
        fileAdapter = VideoFileAdapter(
            onPlayIndex = { index -> playFolder(folderDetailDir, index) },
            onOpenFolder = { dir -> openFolderDetail(dir) }
        )
        binding.rvFolderVideos.layoutManager = LinearLayoutManager(this)
        binding.rvFolderVideos.adapter = fileAdapter
        binding.rvFolderVideos.itemAnimator = null

        binding.btnFolderBack.setOnClickListener { closeFolderDetail() }
        binding.btnFolderPlayAll.setOnClickListener { playFolder(folderDetailDir, 0) }
    }

    private fun openFolderDetail(dir: File) {
        if (shelfSelecting()) shelfAdapter.exitSelection()
        val current = folderDetailDir
        if (current == null) detailStack.clear()
        else if (current.absolutePath != dir.absolutePath) detailStack.add(current)
        Tour.dismiss(binding.rootContainer)
        folderDetailDir = dir
        binding.tvFolderTitle.text = aliasOf(dir.absolutePath)
            ?: dir.name.ifEmpty { dir.absolutePath }
        applyModeUi()
        loadFolderDetail(dir)
        // 第一次点开某个文件夹时讲这一页能做什么，不必在启动时一次讲完。
        Tour.showSteps(
            binding.rootContainer,
            TOUR_FOLDER,
            getString(R.string.tour_folder_title),
            listOf(
                R.string.tour_folder_1,
                R.string.tour_folder_2,
                R.string.tour_folder_3
            ),
            bottomDp = 84
        )
    }

    private fun closeFolderDetail() {
        Tour.dismiss(binding.rootContainer)
        val parent = detailStack.removeLastOrNull()
        if (parent != null) {
            folderDetailDir = parent
            applyModeUi()
            loadFolderDetail(parent)
            return
        }
        folderDetailDir = null
        folderVideos = emptyList()
        fileAdapter.clear()
        applyModeUi()
        updateShelfBar()
    }

    /**
     * Lists what is inside [dir]: sub-folders first (so a deep tree can still be walked),
     * then the videos themselves.
     */
    private fun loadFolderDetail(dir: File) {
        val generation = ++loadGeneration
        val token = mode
        lifecycleScope.launch {
            val data = withContext(Dispatchers.IO) {
                val videos = VideoScanner.listVideos(dir, library.includeHidden, sortMode)
                // Counts are gathered on the IO thread: doing it while binding would jank.
                val subs = VideoScanner.subFoldersWithMedia(
                    dir,
                    MediaMode.VIDEO,
                    library.includeHidden,
                    sortMode,
                    3
                ).map { sub ->
                    FolderEntry.SubFolder(
                        dir = sub,
                        videoCount = VideoScanner.countMediaDeep(
                            sub,
                            MediaMode.VIDEO,
                            library.includeHidden,
                            3
                        ),
                        subCount = VideoScanner.listSubFolders(
                            sub,
                            library.includeHidden,
                            sortMode
                        ).size
                    )
                }
                videos to subs
            }
            if (generation != loadGeneration || token != MediaMode.VIDEO) return@launch
            if (folderDetailDir?.absolutePath != dir.absolutePath) return@launch

            val (videos, subs) = data
            folderVideos = videos
            val entries = mutableListOf<FolderEntry>()
            if (subs.isNotEmpty()) {
                entries += FolderEntry.Header(getString(R.string.folder_section_sub))
                entries.addAll(subs)
            }
            if (videos.isNotEmpty()) {
                entries += FolderEntry.Header(
                    getString(R.string.folder_section_video) + " · " + videos.size
                )
                videos.forEachIndexed { index, item ->
                    entries += FolderEntry.Video(item, index)
                }
            }
            fileAdapter.submit(entries, -1)

            binding.tvFolderTitle.text =
                dir.name.ifEmpty { dir.absolutePath } + " · " + videos.size
            binding.btnFolderPlayAll.alpha = if (videos.isEmpty()) 0.4f else 1f
            binding.btnFolderPlayAll.isEnabled = videos.isNotEmpty()
            if (entries.isEmpty()) {
                Toast.makeText(this@MainActivity, R.string.folder_empty_videos, Toast.LENGTH_SHORT)
                    .show()
            }
        }
    }

    /** Plays [dir] from [index] (the ▶ button and the play-all chip both land here). */
    private fun playFolder(dir: File?, index: Int) {
        if (dir == null) return
        Tour.dismiss(binding.rootContainer)
        pendingJump = index.coerceAtLeast(0)
        folderDetailDir = null
        detailStack.clear()
        peekShelf = false
        startFolderPlayback(dir)
    }

    private fun startFolderPlayback(dir: File) {
        currentDir = dir
        library.saveFolder(MediaMode.VIDEO, dir)
        browsingDir = dir
        videoOnShelf = false
        peekShelf = false
        folderDetailDir = null
        detailStack.clear()
        cleanMode = false
        updateFolderChip()
        applyModeUi()
        loadVideos()
    }

    /** Puts the shelf on top of the paused video — the player is kept, so ▶ resumes it. */
    private fun showShelfFromPlayback() {
        if (!playing()) return
        Tour.dismiss(binding.rootContainer)
        if (isSpeed2x) setFastForward(false)
        peekShelf = true
        cleanMode = false
        activeCollectionId = null
        exoPlayer.pause()
        applyModeUi()
        loadShelf()
    }

    /** Back from the peeked shelf: return to the same video, same position. */
    private fun resumeFromPeek() {
        peekShelf = false
        folderDetailDir = null
        applyModeUi()
        binding.viewPager.post {
            if (currentPlayingPosition >= 0) {
                adapter.getHolderAt(currentPlayingPosition)?.attachPlayer(exoPlayer)
                exoPlayer.playWhenReady = true
            }
        }
    }

    private fun backToShelf() {
        Tour.dismiss(binding.rootContainer)
        if (isSpeed2x) setFastForward(false)
        exoPlayer.pause()
        adapter.getHolderAt(currentPlayingPosition)?.detachPlayer()
        currentPlayingPosition = -1
        videoOnShelf = true
        peekShelf = false
        folderDetailDir = null
        detailStack.clear()
        cleanMode = false
        applyModeUi()
        loadShelf()
    }

    // ---------- shelf actions: add / collections / free order ----------

    private fun persistShelfOrder() {
        val collection = activeCollection()
        if (collection != null) {
            val order = shelfAdapter.cardsOf(ShelfGroup.FOLDER).map { it.key }
            if (order.isNotEmpty()) {
                collection.folders.clear()
                collection.folders.addAll(order)
            }
            shelfStore().save(shelfNodes)
            return
        }

        val collectionKeys = shelfAdapter.cardsOf(ShelfGroup.COLLECTION).map { it.key }
        val folderKeys = shelfAdapter.cardsOf(ShelfGroup.FOLDER).map { it.key }
        val byKey = shelfNodes.associateBy { keyOf(it) }

        // A folded half has no cards on screen: keep its previous order in that case.
        val collections = if (collectionKeys.isEmpty()) {
            shelfNodes.filterIsInstance<ShelfNode.Collection>()
        } else {
            collectionKeys.mapNotNull { byKey[it] as? ShelfNode.Collection }
        }
        val folders = if (folderKeys.isEmpty()) {
            shelfNodes.filterIsInstance<ShelfNode.Folder>()
        } else {
            folderKeys.mapNotNull { byKey[it] as? ShelfNode.Folder }
        }

        val rebuilt = mutableListOf<ShelfNode>()
        rebuilt.addAll(collections)
        rebuilt.addAll(folders)
        // Anything not on screen (e.g. a temporarily missing folder) stays instead of vanishing.
        shelfNodes.forEach { node -> if (rebuilt.none { it === node }) rebuilt.add(node) }
        shelfNodes.clear()
        shelfNodes.addAll(rebuilt)
        shelfStore().save(shelfNodes)
    }

    // ---------- batch ----------

    private fun selectedCards(): List<Pair<ShelfGroup, ShelfCard>> {
        if (!this::shelfAdapter.isInitialized) return emptyList()
        val keys = shelfAdapter.selection()
        val out = mutableListOf<Pair<ShelfGroup, ShelfCard>>()
        shelfContent.collections.forEach { if (it.key in keys) out += ShelfGroup.COLLECTION to it }
        shelfContent.folders.forEach { if (it.key in keys) out += ShelfGroup.FOLDER to it }
        return out
    }

    private fun finishBatch() {
        shelfAdapter.exitSelection()
        loadShelf()
    }

    private fun batchMoveInto() {
        val paths = selectedCards().filter { it.first == ShelfGroup.FOLDER }.map { it.second.key }
        if (paths.isEmpty()) {
            Toast.makeText(this, R.string.shelf_batch_no_folder, Toast.LENGTH_SHORT).show()
            return
        }
        val collections = shelfNodes.filterIsInstance<ShelfNode.Collection>()
        val entries = collections.map { collection ->
            PickEntry(
                key = collection.id,
                name = collection.name,
                meta = getString(R.string.shelf_folder_count, collection.folders.size),
                cover = collection.folders.firstNotNullOfOrNull { folderPath ->
                    val dir = File(folderPath)
                    if (dir.isDirectory) firstMedia(dir, mode, library.includeHidden) else null
                },
                video = mode == MediaMode.VIDEO
            )
        }
        ShelfPickSheet.pickCollection(
            activity = this,
            title = getString(R.string.shelf_batch_move),
            subtitle = getString(R.string.shelf_batch_move_sub, paths.size),
            entries = entries,
            columns = bookshelfSpan(),
            extraLabel = getString(R.string.shelf_new_collection),
            emptyText = getString(R.string.shelf_batch_no_collection),
            onExtra = { createCollectionWith(paths) },
            onConfirm = { id ->
                val target = shelfNodes.filterIsInstance<ShelfNode.Collection>()
                    .firstOrNull { it.id == id }
                if (target != null) {
                    moveInto(target, paths)
                    finishBatch()
                }
            }
        )
    }

    private fun batchMoveOut() {
        val collection = activeCollection() ?: return
        val paths = selectedCards().filter { it.first == ShelfGroup.FOLDER }.map { it.second.key }
        if (paths.isEmpty()) {
            Toast.makeText(this, R.string.shelf_batch_nothing, Toast.LENGTH_SHORT).show()
            return
        }
        collection.folders.removeAll(paths)
        paths.forEach { path ->
            if (shelfNodes.none { it is ShelfNode.Folder && it.path == path }) {
                shelfNodes.add(ShelfNode.Folder(path))
            }
        }
        shelfStore().save(shelfNodes)
        Toast.makeText(
            this,
            getString(R.string.shelf_batch_moved_out, paths.size),
            Toast.LENGTH_SHORT
        ).show()
        finishBatch()
    }

    private fun batchRemove() {
        val picked = selectedCards()
        if (picked.isEmpty()) {
            Toast.makeText(this, R.string.shelf_batch_nothing, Toast.LENGTH_SHORT).show()
            return
        }
        ConfirmSheet.show(
            this,
            title = getString(R.string.shelf_confirm_remove_title),
            message = getString(R.string.shelf_batch_remove_confirm, picked.size),
            confirmLabel = getString(R.string.shelf_batch_remove)
        ) {
                picked.forEach { (group, card) ->
                    when (group) {
                        ShelfGroup.FOLDER -> {
                            shelfNodes.removeAll { it is ShelfNode.Folder && it.path == card.key }
                            shelfNodes.filterIsInstance<ShelfNode.Collection>()
                                .forEach { it.folders.remove(card.key) }
                        }
                        ShelfGroup.COLLECTION -> {
                            val node = shelfNodes.firstOrNull {
                                it is ShelfNode.Collection && it.id == card.key
                            }
                            if (node is ShelfNode.Collection) {
                                node.folders.forEach { path ->
                                    if (shelfNodes.none { it is ShelfNode.Folder && it.path == path }) {
                                        shelfNodes.add(ShelfNode.Folder(path))
                                    }
                                }
                                shelfNodes.remove(node)
                            }
                        }
                    }
                }
                shelfStore().save(shelfNodes)
                Toast.makeText(
                    this,
                    getString(R.string.shelf_batch_removed, picked.size),
                    Toast.LENGTH_SHORT
                ).show()
                finishBatch()
        }
    }

    private fun createCollectionWith(paths: List<String>) {
        TextInputSheet.show(
            this,
            title = getString(R.string.shelf_new_collection_title),
            subtitle = getString(R.string.shelf_new_collection_sub),
            hint = getString(R.string.shelf_collection_hint)
        ) { typed ->
                val name = typed.trim().ifBlank { getString(R.string.shelf_collection) }
                val collection = ShelfNode.Collection(
                    id = shelfStore().newCollectionId(),
                    name = name,
                    folders = paths.toMutableList()
                )
                shelfNodes.removeAll { it is ShelfNode.Folder && paths.contains(it.path) }
                shelfNodes.filterIsInstance<ShelfNode.Collection>()
                    .forEach { other -> other.folders.removeAll(paths) }
                shelfNodes.add(collection)
                shelfStore().save(shelfNodes)
                Toast.makeText(
                    this,
                    getString(R.string.shelf_batch_moved, paths.size),
                    Toast.LENGTH_SHORT
                ).show()
                finishBatch()
        }
    }

    private fun keyOf(node: ShelfNode): String = when (node) {
        is ShelfNode.Folder -> node.path
        is ShelfNode.Collection -> node.id
    }

    private fun showCardMenu(card: ShelfCard) {
        val collection = if (card.isCollection) {
            shelfNodes.filterIsInstance<ShelfNode.Collection>().firstOrNull { it.id == card.key }
        } else {
            null
        }
        val items = mutableListOf<CardMenuSheet.Item>()
        val subtitle: String

        if (card.isCollection) {
            subtitle = getString(R.string.shelf_folder_count, card.countHint) +
                " · ${card.spanW}×${card.spanH}"
            // 加图集放在第一位：这是收纳夹最常做的事，不用先点进夹子再找「＋」。
            items += CardMenuSheet.Item(getString(R.string.shelf_add_folders)) {
                pickIntoCollection(card.key)
            }
            items += CardMenuSheet.Item(getString(R.string.shelf_rename)) {
                renameCollection(card.key)
            }
            items += CardMenuSheet.Item(getString(R.string.shelf_change_cover)) {
                pickCollectionCover(card.key)
            }
            items += CardMenuSheet.Item(getString(R.string.cover_crop_menu)) {
                openCoverCrop(card.key)
            }
            items += CardMenuSheet.Item(getString(R.string.shelf_delete), danger = true) {
                deleteCollection(card.key)
            }
        } else {
            subtitle = getString(R.string.shelf_folder_count, card.countHint) + " · " +
                getString(if (mode == MediaMode.VIDEO) R.string.mode_video else R.string.mode_image)
            items += CardMenuSheet.Item(getString(R.string.shelf_rename)) {
                renameFolder(card.key)
            }
            // 图集和收纳夹用同一套封面：多张铺格子、一张铺满、还能逐格调整取景。
            items += CardMenuSheet.Item(getString(R.string.shelf_change_cover)) {
                pickCardCover(card.key)
            }
            val folderNode = resizableNode(card.key) as? ShelfNode.Folder
            if (folderNode != null && folderNode.covers.any { File(it).isFile }) {
                items += CardMenuSheet.Item(getString(R.string.cover_crop_menu)) {
                    openCoverCrop(card.key)
                }
            }
            if (activeCollectionId != null) {
                items += CardMenuSheet.Item(getString(R.string.shelf_move_out)) {
                    removeFromCollection(card.key)
                }
            } else {
                items += CardMenuSheet.Item(getString(R.string.shelf_move_into)) {
                    chooseCollectionFor(card.key)
                }
            }
            items += CardMenuSheet.Item(getString(R.string.shelf_remove), danger = true) {
                removeFolderFromShelf(card.key)
            }
        }

        CardMenuSheet.show(this, card.title, subtitle, items)
    }

    // ---------- 重命名（只改显示名） ----------

    /** 图集重命名：只写书架里的一条别名，磁盘上的目录名不动。 */
    private fun renameFolder(path: String) {
        val node = shelfNodes.filterIsInstance<ShelfNode.Folder>()
            .firstOrNull { it.path == path } ?: return
        val fallback = File(path).name.ifEmpty { path }
        showRenameDialog(node.alias ?: fallback) { name ->
            node.alias = name
            shelfStore().save(shelfNodes)
            loadShelf()
        }
    }

    private fun renameCollection(id: String) {
        val collection = shelfNodes.filterIsInstance<ShelfNode.Collection>()
            .firstOrNull { it.id == id } ?: return
        showRenameDialog(collection.name) { name ->
            collection.name = name.ifBlank { getString(R.string.shelf_collection) }
            shelfStore().save(shelfNodes)
            loadShelf()
        }
    }

    private fun showRenameDialog(current: String, onDone: (String) -> Unit) {
        TextInputSheet.show(
            this,
            title = getString(R.string.shelf_rename),
            subtitle = getString(R.string.shelf_rename_sub),
            value = current
        ) { typed -> onDone(typed.trim()) }
    }

    // ---------- 底部一行小字 ----------

    private var shelfTipAction: (() -> Unit)? = null

    private val hideShelfTip = Runnable {
        binding.shelfTip.animate().cancel()
        binding.shelfTip.animate().alpha(0f).setDuration(160).withEndAction {
            binding.shelfTip.visibility = View.GONE
        }.start()
    }

    /**
     * 书架底部浮一行提示，点右边的字就能顺手做下一步。
     * 放这里是为了「收纳夹改完大小 → 问要不要补封面」不用弹第二层对话框。
     */
    private fun showShelfTip(text: String, actionLabel: String, action: () -> Unit) {
        binding.shelfTip.removeCallbacks(hideShelfTip)
        binding.tvShelfTip.text = text
        binding.btnShelfTipAction.text = actionLabel
        shelfTipAction = action
        binding.btnShelfTipAction.setOnClickListener {
            val run = shelfTipAction
            hideShelfTipNow()
            run?.invoke()
        }
        binding.shelfTip.visibility = View.VISIBLE
        binding.shelfTip.alpha = 0f
        binding.shelfTip.animate().alpha(1f).setDuration(160).start()
        binding.shelfTip.postDelayed(hideShelfTip, 8000L)
    }

    private fun hideShelfTipNow() {
        binding.shelfTip.removeCallbacks(hideShelfTip)
        binding.shelfTip.animate().cancel()
        binding.shelfTip.visibility = View.GONE
        shelfTipAction = null
    }

    // ---------- 收纳夹封面 ----------

    /**
     * 进裁切页调取景（缩放 / 拖动 / 完整显示）。
     * 只改参数、不动文件，所以随时能再进来重调。
     */
    private fun openCoverCrop(key: String) {
        if (isFinishing || isDestroyed) return
        val node = resizableNode(key) ?: return
        if (node.coverPaths.none { File(it).isFile }) {
            Toast.makeText(this, R.string.cover_crop_empty, Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            cropLauncher.launch(CoverCropActivity.intent(this, key, mode == MediaMode.VIDEO))
        }.onFailure {
            Toast.makeText(this, R.string.cover_crop_empty, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 三个点里的「更换封面」。
     *
     * 收纳夹是几乘几就有几格（2×3 就要 6 张），所以这里一次能选 N 张：
     * 从收纳夹自己的图里挑，或者从手机相册挑；也可以退回自动封面。
     */
    /**
     * 更换封面。
     *
     * 只问两次：要几张（多张铺格子 / 一张铺满）→ 从哪儿选（图集封面 / 收纳夹里的图 / 相册）。
     * 以前是六项排一列、每项还带「（选 6 张）」，光读菜单就要花时间。
     */
    private fun pickCollectionCover(id: String) = pickCardCover(id)

    /**
     * 更换封面：收纳夹和图集共用同一套。
     *
     * 图集少一行「从图集封面里选」——它本身就是一本，没有「里面每个图集」这回事；
     * 其余（多张铺格子 / 一张铺满 / 从自己里面挑 / 相册 / 恢复自动）完全一致。
     */
    private fun pickCardCover(key: String) {
        val node = resizableNode(key) ?: return
        val have = node.coverPaths.count { File(it).isFile }
        val slots = node.coverSlotCount
        val isFolder = node is ShelfNode.Folder
        CoverMenuSheet.show(
            activity = this,
            subtitle = getString(
                R.string.cover_sheet_status, node.coverSpanW, node.coverSpanH, slots, have
            ),
            slots = ShelfNode.Collection.MAX_COVER_SLOTS,
            canReset = have > 0 || node.coverSingle,
            folderMode = isFolder,
            onPick = { fill, source ->
                val single = fill == CoverMenuSheet.Fill.SINGLE
                when (source) {
                    CoverMenuSheet.Source.SET_COVERS ->
                        if (!isFolder) openCoverPickerFromFolderCovers(node, single)
                    CoverMenuSheet.Source.SET_MEDIA ->
                        openCoverPickerFromMedia(node, single)
                    CoverMenuSheet.Source.GALLERY ->
                        launchCoverGallery(node, single)
                }
            },
            onReset = { clearCovers(node) }
        )
    }

    /**
     * 「用图集的封面」：把这个收纳夹**自己装着的那几个图集**当前的封面
     * （自己换过的、或自动第一张）摆成候选，勾几张就是几格。
     *
     * 只取内部成员——收纳夹的封面本来就该是里面那几本的封面拼起来，
     * 把整个书架的图集都倒出来反而要在一堆无关封面里翻。
     */
    private fun openCoverPickerFromFolderCovers(
        node: ShelfNode,
        single: Boolean = false
    ) {
        val forMode = mode
        val hidden = library.includeHidden
        val slots = if (single) 1 else ShelfNode.Collection.MAX_COVER_SLOTS
        val dirs = node.selfFolders()
        if (dirs.isEmpty()) {
            Toast.makeText(this, R.string.shelf_cover_no_images, Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val candidates = withContext(Dispatchers.IO) {
                dirs.mapNotNull { dir -> folderCover(dir, forMode, hidden) }
                    .distinctBy { it.absolutePath }
            }
            if (candidates.isEmpty()) {
                Toast.makeText(this@MainActivity, R.string.shelf_cover_no_covers, Toast.LENGTH_SHORT).show()
                return@launch
            }
            CoverPickerSheet.show(
                activity = this@MainActivity,
                title = if (single) {
                    getString(R.string.shelf_cover_single_title)
                } else {
                    getString(R.string.shelf_cover_from_folders_title)
                },
                slots = slots,
                candidates = candidates,
                video = forMode == MediaMode.VIDEO,
                preselected = node.coverPaths.toSet(),
                onGallery = { launchCoverGallery(node, single) },
                onConfirm = { files -> applyCovers(node, files, single) }
            )
        }
    }

    /** 从这张卡自己包含的图 / 视频里挑 N 张（异步扫描，扫完再弹面板）。 */
    private fun openCoverPickerFromMedia(node: ShelfNode, single: Boolean) {
        val dirs = node.selfFolders()
        if (dirs.isEmpty()) {
            Toast.makeText(this, R.string.shelf_cover_no_images, Toast.LENGTH_SHORT).show()
            return
        }
        val hidden = library.includeHidden
        val slots = if (single) 1 else ShelfNode.Collection.MAX_COVER_SLOTS
        val video = mode == MediaMode.VIDEO
        lifecycleScope.launch {
            val candidates = withContext(Dispatchers.IO) {
                collectCoverCandidates(dirs, video, hidden)
            }
            if (candidates.isEmpty()) {
                Toast.makeText(this@MainActivity, R.string.shelf_cover_no_images, Toast.LENGTH_SHORT).show()
                return@launch
            }
            CoverPickerSheet.show(
                activity = this@MainActivity,
                title = if (single) {
                    getString(R.string.shelf_cover_single_title)
                } else {
                    getString(R.string.shelf_cover_title, node.coverSpanW, node.coverSpanH, slots)
                },
                slots = slots,
                candidates = candidates,
                video = video,
                preselected = node.coverPaths.toSet(),
                onGallery = { launchCoverGallery(node, single) },
                onConfirm = { files -> applyCovers(node, files, single) }
            )
        }
    }

    /** 候选封面：图片模式往下翻子目录，视频模式取各层的视频首帧。 */
    private fun collectCoverCandidates(
        dirs: List<File>,
        video: Boolean,
        hidden: Boolean
    ): List<File> {
        val out = mutableListOf<File>()
        for (dir in dirs) {
            if (out.size >= COVER_CANDIDATE_LIMIT) break
            if (video) {
                val videos = runCatching {
                    VideoScanner.listVideos(dir, hidden, SortMode.NAME)
                }.getOrDefault(emptyList())
                videos.forEach { item ->
                    if (out.size < COVER_CANDIDATE_LIMIT) out.add(item.file)
                }
                // 剧集常常放在下一层：文件夹 → 季/章节 → 视频，再往下翻一层就够。
                runCatching {
                    VideoScanner.listSubFolders(dir, hidden, SortMode.NAME)
                }.getOrDefault(emptyList()).forEach { sub ->
                    if (out.size >= COVER_CANDIDATE_LIMIT) return@forEach
                    VideoScanner.listVideos(sub, hidden, SortMode.NAME).forEach { item ->
                        if (out.size < COVER_CANDIDATE_LIMIT) out.add(item.file)
                    }
                }
            } else {
                val images = runCatching {
                    VideoScanner.listImagesDeep(dir, hidden, SortMode.NAME)
                }.getOrDefault(emptyList())
                images.forEach { item ->
                    if (out.size < COVER_CANDIDATE_LIMIT && item.file.isFile) out.add(item.file)
                }
            }
        }
        return out
    }

    private fun launchCoverGallery(node: ShelfNode, single: Boolean = false) {
        pendingCoverId = node.coverKey
        pendingSingleCover = single
        pendingCoverSlots = if (single) 1 else ShelfNode.Collection.MAX_COVER_SLOTS
        runCatching { pickCoverLauncher.launch("image/*") }.onFailure {
            Toast.makeText(this, R.string.shelf_cover_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun onCoversPicked(uris: List<Uri>) {
        val folderPath = pendingFolderCover
        val id = pendingCoverId
        val slots = pendingCoverSlots
        val single = pendingSingleCover
        pendingFolderCover = null
        pendingCoverId = null
        pendingSingleCover = false
        if (uris.isEmpty()) return
        // 文件夹封面只要一张，走另一条路（没有格子、不进裁切页）。
        if (folderPath != null) {
            commitFolderCover(folderPath, uris.first())
            return
        }
        if (id == null) return
        val node = resizableNode(id) ?: return
        lifecycleScope.launch {
            val dir = File(filesDir, "covers").apply { mkdirs() }
            val files = withContext(Dispatchers.IO) {
                uris.take(slots).mapIndexedNotNull { index, uri ->
                    copyCover(uri, dir, coverFilePrefix(node) + "_$index")
                }
            }
            if (files.isEmpty()) {
                Toast.makeText(this@MainActivity, R.string.shelf_cover_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }
            commitCovers(node, files.map { it.absolutePath }, single)
        }
    }

    /** 用户从收纳夹图片里挑好的：复制进私有目录，然后整组替换。[single] 时只留第一张。 */
    private fun applyCovers(
        node: ShelfNode,
        files: List<File>,
        single: Boolean = false
    ) {
        lifecycleScope.launch {
            val dir = File(filesDir, "covers").apply { mkdirs() }
            // 挑几张就铺几格：格子数不再限制选图数量，多选的会自动重排成新的网格。
            val limit = if (single) 1 else ShelfNode.Collection.MAX_COVER_SLOTS
            val prefix = coverFilePrefix(node)
            val copied = withContext(Dispatchers.IO) {
                files.take(limit).mapIndexedNotNull { index, file ->
                    copyCover(file, dir, prefix + "_$index")
                }
            }
            if (copied.isEmpty()) {
                Toast.makeText(this@MainActivity, R.string.shelf_cover_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }
            commitCovers(node, copied.map { it.absolutePath }, single)
        }
    }

    /** 私有目录里的文件名前缀：收纳夹用 id，图集用路径的短哈希（路径不能直接当文件名）。 */
    private fun coverFilePrefix(node: ShelfNode): String = when (node) {
        is ShelfNode.Collection -> node.id
        is ShelfNode.Folder -> "f" + node.path.hashCode().toUInt().toString(36)
    }

    private fun commitCovers(
        node: ShelfNode,
        paths: List<String>,
        single: Boolean = false
    ) {
        // 旧的副本先删掉（同名新文件会被保留），再换上新的一组。
        val keep = paths.toSet()
        node.coverPaths.filter { it !in keep }.forEach { runCatching { File(it).delete() } }
        node.coverPaths.clear()
        node.coverPaths.addAll(paths)
        // 只有「明确选了单图、且确实只剩一张」才标记铺满；多格模式一律清掉这个标记。
        node.coverSingle = single && paths.size == 1
        // 挑了几张就按几张重排：2×2 的卡片挑 6 张会变成 3 列 2 行，不再被卡片格数卡住。
        if (!node.coverSingle && paths.size > 1) {
            val (cols, rows) = CoverGrid.bestGrid(
                paths.size, node.coverSpanW, node.coverSpanH, mode == MediaMode.IMAGE
            )
            node.coverGridCols = cols
            node.coverGridRows = rows
        }
        // 换了图，旧的取景参数就没意义了，跟着清掉（新图默认居中铺满）。
        node.coverSpecs.clear()
        // 图集换了封面，收纳夹里那格读的是同一个入口，立刻就能跟着变。
        if (node is ShelfNode.Folder) {
            storeFor(mode).setFolderCover(node.path, paths.firstOrNull())
        }
        shelfStore().save(shelfNodes)
        loadShelf()
        Toast.makeText(this, R.string.shelf_cover_done, Toast.LENGTH_SHORT).show()
        // 选完直接进裁切页，省得用户再翻一次菜单。放到下一帧启动：
        // 这里可能还在相册返回的回调链里，立刻 startActivity 容易和 onResume 打架。
        binding.root.post { openCoverCrop(node.coverKey) }
    }

    private fun clearCovers(node: ShelfNode) {
        node.coverPaths.forEach { runCatching { File(it).delete() } }
        node.coverPaths.clear()
        node.coverSpecs.clear()
        node.coverSingle = false
        // 封面网格也回到「跟着卡片走」，否则恢复自动之后格子数还是旧的。
        node.coverGridCols = 0
        node.coverGridRows = 0
        if (node is ShelfNode.Folder) storeFor(mode).setFolderCover(node.path, null)
        shelfStore().save(shelfNodes)
        loadShelf()
        Toast.makeText(this, R.string.shelf_cover_auto_done, Toast.LENGTH_SHORT).show()
    }

    // ---------- 收藏夹（文件夹）封面 ----------

    /**
     * 文件夹也能自己换封面。
     *
     * 以前文件夹封面永远是「目录里名字最小的那张」，标题党封面就只能忍。现在换过之后
     * 存进私有目录并记在 [ShelfStore.folderCovers] 里，收纳夹那张自动封面读的是同一个值，
     * 所以这里一改，收纳夹的第一格会跟着变。
     */
    private fun pickFolderCover(path: String) {
        if (!File(path).isDirectory) return
        val custom = storeFor(mode).folderCover(path)
        val name = File(path).name.ifEmpty { path }
        val items = mutableListOf<CardMenuSheet.Item>()
        items += CardMenuSheet.Item(getString(R.string.shelf_cover_from_this_folder)) {
            openFolderCoverPicker(path)
        }
        items += CardMenuSheet.Item(getString(R.string.shelf_cover_from_gallery_one)) {
            launchFolderCoverGallery(path)
        }
        if (custom != null) {
            items += CardMenuSheet.Item(getString(R.string.shelf_cover_folder_auto), danger = true) {
                clearFolderCover(path)
            }
        }
        CardMenuSheet.show(
            this,
            getString(R.string.shelf_change_cover),
            name + " · " + getString(
                if (custom != null) R.string.shelf_cover_state_custom
                else R.string.shelf_cover_state_auto
            ),
            items
        )
    }

    /** 从这个文件夹里挑一张（只挑一层，不为一张封面去递归整棵树）。 */
    private fun openFolderCoverPicker(path: String) {
        val dir = File(path)
        if (!dir.isDirectory) return
        val video = mode == MediaMode.VIDEO
        val hidden = library.includeHidden
        val current = storeFor(mode).folderCover(path)
        lifecycleScope.launch {
            val candidates = withContext(Dispatchers.IO) {
                if (video) {
                    runCatching { VideoScanner.listVideos(dir, hidden, SortMode.NAME) }
                        .getOrDefault(emptyList()).map { it.file }
                } else {
                    runCatching { VideoScanner.listImagesDeep(dir, hidden, SortMode.NAME) }
                        .getOrDefault(emptyList()).map { it.file }
                }
            }.take(COVER_CANDIDATE_LIMIT)
            if (candidates.isEmpty()) {
                Toast.makeText(this@MainActivity, R.string.shelf_cover_no_media, Toast.LENGTH_SHORT).show()
                return@launch
            }
            CoverPickerSheet.show(
                activity = this@MainActivity,
                title = getString(R.string.shelf_cover_folder_pick),
                slots = 1,
                candidates = candidates,
                video = video,
                preselected = setOfNotNull(current?.absolutePath),
                onGallery = { launchFolderCoverGallery(path) },
                onConfirm = { files -> files.firstOrNull()?.let { commitFolderCover(path, it) } }
            )
        }
    }

    private fun launchFolderCoverGallery(path: String) {
        pendingFolderCover = path
        pendingCoverId = null
        pendingCoverSlots = 1
        pendingSingleCover = false
        runCatching { pickCoverLauncher.launch("image/*") }.onFailure {
            pendingFolderCover = null
            Toast.makeText(this, R.string.shelf_cover_failed, Toast.LENGTH_SHORT).show()
        }
    }

    /** 复制进私有目录再记下来，源图被删/被移走也不会让封面变白。 */
    private fun commitFolderCover(path: String, source: File) {
        commitFolderCover(path, Uri.fromFile(source))
    }

    private fun commitFolderCover(path: String, uri: Uri) {
        lifecycleScope.launch {
            val dir = File(filesDir, "covers").apply { mkdirs() }
            val name = "folder_${path.hashCode()}_${System.currentTimeMillis().toString(36)}"
            val copied = withContext(Dispatchers.IO) { copyCover(uri, dir, name) }
            if (copied == null) {
                Toast.makeText(this@MainActivity, R.string.shelf_cover_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val store = storeFor(mode)
            val old = store.folderCover(path)?.absolutePath
            store.setFolderCover(path, copied.absolutePath)
            // 旧副本换下来就没用了，别在私有目录里攒一堆。
            if (old != null && old != copied.absolutePath) runCatching { File(old).delete() }
            loadShelf()
            Toast.makeText(this@MainActivity, R.string.shelf_cover_folder_done, Toast.LENGTH_SHORT).show()
        }
    }

    private fun clearFolderCover(path: String) {
        val store = storeFor(mode)
        val old = store.folderCover(path)
        store.setFolderCover(path, null)
        old?.let { runCatching { it.delete() } }
        loadShelf()
        Toast.makeText(this, R.string.shelf_cover_folder_auto_done, Toast.LENGTH_SHORT).show()
    }

    /**
     * 把一张图压到最长边 720px，复制进应用私有目录。
     *
     * 这样就不再依赖相册 URI 的临时授权：换手机、清缓存、拔 SD 卡都不会让封面变空白，
     * 也不需要长期持有读取权限。
     */
    private fun copyCover(uri: Uri, dir: File, name: String): File? = runCatching {
        val out = File(dir, "$name.jpg")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = coverSample(bounds.outWidth, bounds.outHeight)
        }
        val bitmap = contentResolver.openInputStream(uri)
            ?.use { BitmapFactory.decodeStream(it, null, options) }
            ?: return null
        FileOutputStream(out).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 88, it) }
        out
    }.getOrNull()

    private fun copyCover(file: File, dir: File, name: String): File? = runCatching {
        if (!file.isFile) return null
        val out = File(dir, "$name.jpg")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = coverSample(bounds.outWidth, bounds.outHeight)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val bitmap = BitmapFactory.decodeFile(file.absolutePath, options) ?: return null
        FileOutputStream(out).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 88, it) }
        out
    }.getOrNull()

    private fun coverSample(width: Int, height: Int): Int {
        var sample = 1
        while (maxOf(width, height) / (sample * 2) >= COVER_MAX_SIDE) sample *= 2
        return sample
    }

    private data class ShelfFolderEntry(val path: String, val name: String, val holder: String?)

    /**
     * 书架里所有图集，附带它现在待在哪个收纳夹（null = 还没收纳）。
     *
     * 先把收纳夹扫一遍再扫顶层：一本图集只能属于一个收纳夹，如果磁盘数据里同一条路径
     * 既挂在收纳夹里、又留在顶层，那它算「已收纳」，不能标成未收纳。
     */
    private fun shelfFoldersForPicker(): List<ShelfFolderEntry> {
        val seen = LinkedHashMap<String, String?>()
        shelfNodes.filterIsInstance<ShelfNode.Collection>().forEach { collection ->
            collection.folders.forEach { path -> seen.putIfAbsent(path, collection.name) }
        }
        shelfNodes.filterIsInstance<ShelfNode.Folder>().forEach { folder ->
            seen.putIfAbsent(folder.path, null)
        }
        // 和书架一个规则：父子都在列表里时只留父。一张父卡就代表整棵树，
        // 子图集再列一遍只会让人选中同一份内容两次。
        val nested = nestedPaths(seen.keys.toList())
        return seen.entries
            .filter { it.key !in nested }
            .map { (path, holder) ->
                ShelfFolderEntry(path, File(path).name.ifEmpty { path }, holder)
            }
            .sortedBy { it.name.lowercase() }
    }

    /**
     * 收纳夹的「＋」：底部面板里勾书架上的图集。
     *
     * 和批量「移入」、导入文件夹共用同一个面板，位置、按钮、缩略图都一样，
     * 不再是「一个 PopupMenu + 一个多选对话框 + 一个列表对话框」三种长相。
     */
    private fun pickIntoCollection(targetId: String? = activeCollectionId, tries: Int = 0) {
        Tour.dismiss(binding.rootContainer)
        if (targetId == null) {
            importFolderToShelf()
            return
        }
        // 按 id 现查：loadShelf 会把 shelfNodes 换成从磁盘读出来的新对象，
        // 拿旧引用去改会写到一份已经没人看的列表上。
        val collection = shelfNodes.filterIsInstance<ShelfNode.Collection>()
            .firstOrNull { it.id == targetId }
        if (collection == null) {
            // 刚建完收纳夹时列表还在加载，等一下再来，别把「挑图集」错弹成「导入文件夹」。
            if (tries < 6) {
                binding.root.postDelayed({ pickIntoCollection(targetId, tries + 1) }, 150L)
            }
            return
        }
        if (!hasStoragePermission()) {
            requestStoragePermission()
            return
        }
        val hidden = library.includeHidden
        val forMode = mode
        val exclude = collection.folders.toSet()
        val columns = bookshelfSpan()
        lifecycleScope.launch {
            var known = 0
            val entries = withContext(Dispatchers.IO) {
                val all = shelfFoldersForPicker()
                known = all.size
                all
                    .filter { it.path !in exclude }
                    .mapNotNull { entry ->
                        val dir = File(entry.path)
                        if (!dir.isDirectory) return@mapNotNull null
                        // 已经在别的收纳夹里的，写清在谁那儿；还没收纳的就只写数量，
                        // 不再挂「未收纳」——一本图集不可能同时待在两个地方。
                        val count = VideoScanner.countMediaDeep(
                            dir, forMode, hidden, if (forMode == MediaMode.IMAGE) 4 else 3
                        )
                        val meta = if (entry.holder != null) {
                            getString(R.string.shelf_pick_in_holder, entry.holder, count)
                        } else {
                            getString(R.string.shelf_pick_count, count)
                        }
                        PickEntry(
                            key = entry.path,
                            name = dir.name.ifEmpty { entry.path },
                            meta = meta,
                            cover = folderCover(dir, forMode, hidden),
                            video = forMode == MediaMode.VIDEO
                        )
                    }
            }
            ShelfPickSheet.pickFolders(
                activity = this@MainActivity,
                title = getString(R.string.shelf_pick_into, collection.name),
                subtitle = getString(R.string.shelf_pick_sub, collection.folders.size),
                entries = entries,
                columns = columns,
                confirmLabel = { count -> getString(R.string.shelf_pick_confirm, count) },
                extraLabel = getString(R.string.shelf_import_folder),
                // 书架本来就没有图集 vs 都已经在这个收纳夹里，两种空态说清楚。
                emptyText = getString(
                    if (known == 0) R.string.shelf_pick_empty else R.string.shelf_pick_empty_loose
                ),
                onExtra = { importFolderInto(targetId) },
                onConfirm = { paths ->
                    // 面板停留期间列表可能被刷新过，按 id 重新取一次再写。
                    val live = shelfNodes.filterIsInstance<ShelfNode.Collection>()
                        .firstOrNull { it.id == targetId }
                    if (live != null) moveInto(live, paths)
                }
            )
        }
    }

    /** 空态里那个「从书架添加」按钮。 */
    private fun addFolderToShelf() = pickIntoCollection()


    /** Files a set of bookshelf folders into [collection], pulling them out of their old place. */
    private fun moveInto(
        collection: ShelfNode.Collection,
        paths: List<String>,
        toast: String? = null
    ) {
        paths.forEach { path -> if (!collection.folders.contains(path)) collection.folders.add(path) }
        shelfNodes.removeAll { it is ShelfNode.Folder && paths.contains(it.path) }
        shelfNodes.filterIsInstance<ShelfNode.Collection>()
            .forEach { other -> if (other !== collection) other.folders.removeAll(paths) }
        shelfStore().save(shelfNodes)
        loadShelf()
        Toast.makeText(
            this,
            toast ?: getString(R.string.shelf_added_count, paths.size),
            Toast.LENGTH_SHORT
        ).show()
    }

    /** 导入一个文件夹时，用户自己选的「分几层」。 */

    /**
     * 导入的最后一步：先问这个文件夹要分几层，再写进书架 / 收纳夹。
     *
     * 以前是扫描替用户决定：图片模式会把「装着两本以上图集」的父目录删掉，
     * 于是「导入一个大文件夹」变成「冒出一堆卡」，反过来又变成「只剩一张、删掉才散开」。
     * 现在存什么由这一步决定，书架上的样子就是数据本来的样子。
     *
     * 选过一次就记住（视频、漫画各记各的）：下次面板顶上多一行「按上次」，
     * 点一下就直接导入，不必每次重新想。
     */
    private fun askImportDepth(dir: File, target: ShelfNode.Collection?) {
        val remembered = library.importDepthOrNull(mode)
        val items = mutableListOf<CardMenuSheet.Item>()
        if (remembered != null) {
            items += CardMenuSheet.Item(
                label = getString(R.string.import_depth_again, depthLabel(remembered)),
                hint = getString(R.string.import_depth_again_hint)
            ) { addImported(dir, target, remembered) }
        }
        items += listOf(
            CardMenuSheet.Item(
                getString(R.string.import_depth_single),
                hint = getString(R.string.import_depth_single_hint)
            ) { addImported(dir, target, ImportDepth.SINGLE) },
            CardMenuSheet.Item(
                getString(R.string.import_depth_one),
                hint = getString(R.string.import_depth_one_hint)
            ) { addImported(dir, target, ImportDepth.ONE_LEVEL) },
            CardMenuSheet.Item(
                getString(R.string.import_depth_all),
                hint = getString(R.string.import_depth_all_hint)
            ) { addImported(dir, target, ImportDepth.ALL_LEVELS) }
        )
        CardMenuSheet.show(
            this,
            title = dir.name.ifEmpty { dir.absolutePath },
            subtitle = getString(
                if (remembered == null) R.string.import_depth_sub
                else R.string.import_depth_sub_memory
            ),
            items = items
        )
    }

    private fun depthLabel(depth: ImportDepth): String = getString(
        when (depth) {
            ImportDepth.SINGLE -> R.string.import_depth_single_short
            ImportDepth.ONE_LEVEL -> R.string.import_depth_one_short
            ImportDepth.ALL_LEVELS -> R.string.import_depth_all_short
        }
    )

    /**
     * 按选好的层级把文件夹落进书架：
     * - 整张：只存这一条，不扫描，删掉就是删掉；
     * - 按第一层 / 展开到底：扫出子文件夹后**把父目录换掉**，不留「看不见的子卡」。
     */
    private fun addImported(dir: File, target: ShelfNode.Collection?, depth: ImportDepth) {
        // 记住这次的选择，下次同一模式导入时可以直接套用。
        library.saveImportDepth(mode, depth)
        val path = dir.absolutePath
        if (target != null) {
            if (!target.folders.contains(path)) target.folders.add(path)
        } else if (shelfNodes.none { it is ShelfNode.Folder && it.path == path }) {
            shelfNodes.add(ShelfNode.Folder(path))
        }
        shelfStore().save(shelfNodes)
        if (depth == ImportDepth.SINGLE) {
            loadShelf()
            Toast.makeText(this, getString(R.string.shelf_imported, dir.name), Toast.LENGTH_SHORT).show()
            return
        }
        rescanLibrary(
            root = dir,
            notify = false,
            into = target,
            replaceRoot = true,
            maxDepth = if (depth == ImportDepth.ONE_LEVEL) 1 else 6,
            limit = if (depth == ImportDepth.ONE_LEVEL) 120 else 240
        )
        Toast.makeText(this, getString(R.string.shelf_imported, dir.name), Toast.LENGTH_SHORT).show()
    }

    /** Imports a new folder from the device into the shelf root or the open collection. */
    private fun importFolderToShelf() {
        if (!hasStoragePermission()) {
            requestStoragePermission()
            return
        }
        FolderPickerSheet(
            activity = this,
            initialDir = currentDir,
            includeSubfolders = false,
            showHidden = library.includeHidden,
            video = mode == MediaMode.VIDEO
        ) { dir, _, hidden ->
            library.includeHidden = hidden
            // 分层由用户自己选：整张 / 第一层 / 展开到底。
            askImportDepth(dir, activeCollection())
        }.show()
    }

    /**
     * 从设备里挑一个文件夹，直接放进指定的收纳夹。
     *
     * 和 [importFolderToShelf] 只差一个目标：这里是调用方点名要放进哪个夹，
     * 不管当前是不是正打开着它 —— 在书架顶层对收纳夹点「⋮ → 加图集」就是这种情况。
     */
    private fun importFolderInto(collectionId: String) {
        if (!hasStoragePermission()) {
            requestStoragePermission()
            return
        }
        FolderPickerSheet(
            activity = this,
            initialDir = currentDir,
            includeSubfolders = false,
            showHidden = library.includeHidden,
            video = mode == MediaMode.VIDEO
        ) { dir, _, hidden ->
            library.includeHidden = hidden
            val live = shelfNodes.filterIsInstance<ShelfNode.Collection>()
                .firstOrNull { it.id == collectionId }
            if (live != null) askImportDepth(dir, live)
        }.show()
    }

    private fun newCollection() {
        TextInputSheet.show(
            this,
            title = getString(R.string.shelf_new_collection_title),
            subtitle = getString(R.string.shelf_new_collection_sub),
            hint = getString(R.string.shelf_collection_hint)
        ) { typed ->
            val name = typed.trim().ifBlank { getString(R.string.shelf_collection) }
            val collection = ShelfNode.Collection(
                id = shelfStore().newCollectionId(),
                name = name,
                folders = mutableListOf()
            )
            shelfNodes.add(collection)
            shelfStore().save(shelfNodes)
            // 不跳进新页面：刚建的夹子还是空的，直接问「把什么放进来」比让人看空页面有用。
            loadShelf()
            binding.root.postDelayed({ pickIntoCollection(collection.id) }, 240L)
        }
    }

    private fun deleteCollection(id: String) {
        val collection = shelfNodes.filterIsInstance<ShelfNode.Collection>()
            .firstOrNull { it.id == id } ?: return
        ConfirmSheet.show(
            this,
            title = getString(R.string.shelf_delete_title),
            message = getString(R.string.shelf_delete_confirm, collection.folders.size),
            confirmLabel = getString(R.string.shelf_delete)
        ) {
                val index = shelfNodes.indexOf(collection)
                if (index >= 0) {
                    val backToRoot = collection.folders
                        .filter { path -> shelfNodes.none { it is ShelfNode.Folder && it.path == path } }
                        .map { ShelfNode.Folder(it) }
                    shelfNodes.removeAt(index)
                    shelfNodes.addAll(index.coerceAtMost(shelfNodes.size), backToRoot)
                }
                if (activeCollectionId == id) activeCollectionId = null
                shelfStore().save(shelfNodes)
                loadShelf()
        }
    }

    /** 卡片菜单里的「移入收纳夹」：和「＋」用同一个面板，只是这里选的是目标收纳夹。 */
    private fun chooseCollectionFor(path: String) {
        val collections = shelfNodes.filterIsInstance<ShelfNode.Collection>()
        if (collections.isEmpty()) {
            createCollectionWith(listOf(path))
            return
        }
        val hidden = library.includeHidden
        val forMode = mode
        val entries = collections.map { collection ->
            PickEntry(
                key = collection.id,
                name = collection.name,
                meta = getString(R.string.shelf_folder_count, collection.folders.size),
                cover = collection.folders.firstNotNullOfOrNull { folderPath ->
                    val dir = File(folderPath)
                    if (dir.isDirectory) folderCover(dir, forMode, hidden) else null
                },
                video = forMode == MediaMode.VIDEO
            )
        }
        ShelfPickSheet.pickCollection(
            activity = this,
            title = getString(R.string.shelf_move_into),
            subtitle = getString(R.string.shelf_pick_target_sub),
            entries = entries,
            columns = bookshelfSpan(),
            extraLabel = getString(R.string.shelf_new_collection),
            onExtra = { createCollectionWith(listOf(path)) },
            onConfirm = { id ->
                val target = shelfNodes.filterIsInstance<ShelfNode.Collection>()
                    .firstOrNull { it.id == id }
                if (target != null) moveInto(target, listOf(path))
            }
        )
    }

    private fun removeFromCollection(path: String) {
        val target = activeCollection() ?: return
        target.folders.remove(path)
        // Put it back on the main shelf so it is not lost.
        if (shelfNodes.none { it is ShelfNode.Folder && it.path == path }) {
            shelfNodes.add(ShelfNode.Folder(path))
        }
        shelfStore().save(shelfNodes)
        loadShelf()
    }

    private fun removeFolderFromShelf(path: String) {
        shelfNodes.removeAll { it is ShelfNode.Folder && it.path == path }
        activeCollection()?.folders?.remove(path)
        shelfStore().save(shelfNodes)
        loadShelf()
    }

    private fun setMode(newMode: MediaMode) {
        if (mode == newMode) return
        Tour.dismiss(binding.rootContainer)
        // Each mode owns its folder: remember where we were, then restore the other one.
        library.saveFolder(mode, currentDir)
        val previous = mode
        mode = newMode
        library.mode = newMode
        currentDir = library.folderFor(newMode)
        browsingDir = null
        activeCollectionId = null
        peekShelf = false
        folderDetailDir = null
        cleanMode = false
        if (this::shelfAdapter.isInitialized) shelfAdapter.exitSelection()
        if (newMode == MediaMode.VIDEO) videoOnShelf = true
        if (newMode == MediaMode.IMAGE) {
            exoPlayer.pause()
        } else if (previous == MediaMode.IMAGE) {
            adapter.getHolderAt(currentPlayingPosition)?.detachPlayer()
            currentPlayingPosition = -1
        }
        applyModeUi()
        // Drop the old mode's cards straight away; otherwise the shelf looks unchanged
        // until the new folder list arrives.
        if (this::shelfAdapter.isInitialized && onShelf()) {
            shelfAdapter.submit(
                newCollections = emptyList(),
                newFolders = emptyList(),
                collapsedGroups = shelfStore().collapsedGroups(),
                sectionedView = true,
                mode = newMode
            )
        }
        loadCurrentFolder()
        if (isPanelOpen) refreshDrawer()
        Toast.makeText(
            this,
            if (newMode == MediaMode.VIDEO) R.string.mode_switched_video else R.string.mode_switched_image,
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun applyModeUi() {
        val video = mode == MediaMode.VIDEO
        val isPlaying = playing()
        val shelf = onShelf()
        val selecting = shelfSelecting()
        val detail = folderDetailDir != null
        if (!isPlaying) cleanMode = false

        binding.viewPager.visibility = if (isPlaying) View.VISIBLE else View.GONE
        binding.rvBookshelf.visibility = if (shelf && !detail) View.VISIBLE else View.GONE
        binding.rvFolderVideos.visibility = if (shelf && detail) View.VISIBLE else View.GONE
        binding.folderDetailBar.visibility = if (shelf && detail) View.VISIBLE else View.GONE
        binding.shelfBar.visibility =
            if (shelf && !selecting && !detail) View.VISIBLE else View.GONE
        binding.batchBar.visibility =
            if (shelf && selecting && !detail) View.VISIBLE else View.GONE
        binding.topBar.visibility = if (isPlaying && !cleanMode) View.VISIBLE else View.GONE
        binding.bottomHud.visibility = if (isPlaying && !cleanMode) View.VISIBLE else View.GONE
        binding.actionRail.visibility = if (isPlaying && !cleanMode) View.VISIBLE else View.GONE
        binding.tvCounter.visibility =
            if (isPlaying && adapter.itemCount > 0 && !cleanMode) View.VISIBLE else View.GONE
        binding.btnToShelf.visibility = if (isPlaying && !cleanMode) View.VISIBLE else View.GONE
        binding.btnShelfBack.visibility =
            if (shelf && !detail && (activeCollectionId != null || peekShelf)) View.VISIBLE
            else View.GONE
        if (!shelf) hideShelfTipNow()

        binding.btnMode.setImageResource(
            if (video) R.drawable.ic_mode_video else R.drawable.ic_mode_image
        )
        binding.btnMode.contentDescription =
            getString(if (video) R.string.mode_switch_to_image else R.string.mode_switch_to_video)
        binding.btnShelfMode.text =
            getString(if (video) R.string.mode_video else R.string.mode_image)
        binding.btnShelfMode.contentDescription =
            getString(if (video) R.string.mode_switch_to_image else R.string.mode_switch_to_video)
        updateLoopIcon()
        applyScreenOrientation()
    }

    /**
     * 只有「正在看视频」这一屏允许旋转，其余（书架、收纳夹、图集、漫画阅读）一律竖屏。
     * 这样横屏布局只在真正用得到的时候出现，也不会在书架里转来转去。
     */
    private fun applyScreenOrientation() {
        val want = if (mode == MediaMode.VIDEO && playing()) {
            ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        if (requestedOrientation != want) requestedOrientation = want
    }

    // ---------- drawer (library browser + playlist) ----------

    private fun setupDrawer() {
        browserAdapter = BrowserAdapter(
            onFolderClick = { dir -> openFolderFromDrawer(dir) },
            onParentClick = { parent -> browseTo(parent) },
            onVideoClick = { index -> jumpToVideoFromDrawer(index) },
            onImageClick = { index -> openImageReader(browsingDir ?: currentDir, index) },
            onRootLongClick = { dir -> removeRoot(dir) }
        )
        binding.rvVideoList.layoutManager = LinearLayoutManager(this)
        binding.rvVideoList.adapter = browserAdapter
        binding.rvVideoList.itemAnimator = null

        binding.listScrim.setOnClickListener { closeDrawer() }
        binding.btnCloseList.setOnClickListener { closeDrawer() }
        binding.btnBrowserBack.setOnClickListener { drawerBack() }
        binding.btnBrowserBack.setOnLongClickListener {
            // Long-press jumps straight to the imported-folders page.
            browsingDir = null
            refreshDrawer()
            true
        }
        binding.tvBrowserSort.setOnClickListener { showSortMenu(binding.tvBrowserSort) }
        binding.btnImport.setOnClickListener { importFolder() }
        binding.btnMode.setOnClickListener {
            setMode(if (mode == MediaMode.VIDEO) MediaMode.IMAGE else MediaMode.VIDEO)
        }

        resizeDrawer()
    }

    private fun resizeDrawer() {
        val target = minOf(dp(360), (resources.displayMetrics.widthPixels * 0.9f).toInt())
        binding.videoListPanel.layoutParams =
            binding.videoListPanel.layoutParams.apply { width = target }
    }

    private fun openDrawer() {
        if (isPanelOpen) return
        Tour.dismiss(binding.rootContainer)
        browsingDir = currentDir
        refreshDrawer()

        isPanelOpen = true
        binding.tvSwipeHint.animate().cancel()
        binding.tvSwipeHint.visibility = View.GONE

        binding.listScrim.visibility = View.VISIBLE
        binding.listScrim.alpha = 0f
        binding.listScrim.animate().alpha(1f).setDuration(200).start()

        val panel = binding.videoListPanel
        panel.visibility = View.VISIBLE
        panel.post {
            panel.translationX = panel.width.toFloat()
            panel.animate()
                .translationX(0f)
                .setDuration(240)
                .setInterpolator(DecelerateInterpolator())
                .start()
            if (mode == MediaMode.VIDEO && currentPlayingPosition >= 0) {
                val target = browserAdapter.positionOfVideo(currentPlayingPosition)
                if (target >= 0) {
                    (binding.rvVideoList.layoutManager as? LinearLayoutManager)
                        ?.scrollToPositionWithOffset(maxOf(0, target - 2), 0)
                }
            }
        }
    }

    private fun closeDrawer() {
        if (!isPanelOpen) return
        isPanelOpen = false

        val panel = binding.videoListPanel
        panel.animate()
            .translationX(panel.width.toFloat())
            .setDuration(190)
            .withEndAction { panel.visibility = View.GONE }
            .start()

        binding.listScrim.animate()
            .alpha(0f)
            .setDuration(190)
            .withEndAction { binding.listScrim.visibility = View.GONE }
            .start()
    }

    private fun drawerBack() {
        val dir = browsingDir ?: run { closeDrawer(); return }
        val parent = library.parentWithinLibrary(dir)
        if (parent != null) browseTo(parent) else { browsingDir = null; refreshDrawer() }
    }

    /** Drawer drill-in only moves the browser, it never changes what is playing. */
    private fun browseTo(dir: File) {
        browsingDir = dir
        refreshDrawer()
    }

    /** Picking a folder in the drawer opens it: play the videos or read the pictures. */
    private fun openFolderFromDrawer(dir: File) {
        if (mode == MediaMode.VIDEO) {
            startFolderPlayback(dir)
            closeDrawer()
        } else {
            currentDir = dir
            library.saveFolder(MediaMode.IMAGE, dir)
            openImageReader(dir, 0)
        }
        closeDrawer()
    }

    /** Jumping to a file in another folder first loads that folder, then seeks to it. */
    private fun jumpToVideoFromDrawer(index: Int) {
        val dir = browsingDir
        if (dir != null && dir.absolutePath != currentDir.absolutePath) {
            pendingJump = index
            startFolderPlayback(dir)
        } else {
            jumpToVideo(index)
        }
        closeDrawer()
    }

    private data class DrawerData(
        val title: String,
        val path: String,
        val entries: List<BrowserEntry>
    )

    private fun refreshDrawer() {
        drawerJob?.cancel()
        val dir = browsingDir
        drawerJob = lifecycleScope.launch {
            val data = withContext(Dispatchers.IO) { buildDrawerData(dir) }
            binding.tvListTitle.text = data.title
            binding.tvListPath.text = data.path
            browserAdapter.submit(
                data.entries,
                if (dir != null && dir.absolutePath == currentDir.absolutePath) currentPlayingPosition else -1
            )
            binding.tvListEmpty.visibility =
                if (data.entries.none { it !is BrowserEntry.Section }) View.VISIBLE else View.GONE
        }
    }

    private fun buildDrawerData(dir: File?): DrawerData {
        val entries = mutableListOf<BrowserEntry>()
        val hidden = library.includeHidden

        if (dir == null) {
            val roots = library.roots()
            entries += BrowserEntry.Section(getString(R.string.section_roots))
            roots.forEach { root ->
                entries += BrowserEntry.Folder(root, countTextFor(root), isRoot = true)
            }
            return DrawerData(
                title = getString(R.string.library),
                path = getString(R.string.remove_hint),
                entries = entries
            )
        }

        val folders = VideoScanner.listSubFolders(dir, hidden, sortMode)
        val parent = library.parentWithinLibrary(dir)
        if (parent != null) entries += BrowserEntry.Parent(parent)

        if (folders.isNotEmpty()) {
            entries += BrowserEntry.Section(getString(R.string.section_folders))
            folders.forEach { folder ->
                entries += BrowserEntry.Folder(folder, countTextFor(folder))
            }
        }

        if (mode == MediaMode.VIDEO) {
            val videos = VideoScanner.listVideos(dir, hidden, sortMode)
            if (videos.isNotEmpty()) {
                entries += BrowserEntry.Section(getString(R.string.section_files))
                videos.forEachIndexed { index, item ->
                    entries += BrowserEntry.VideoFile(item, index)
                }
            }
        } else {
            val images = VideoScanner.listImages(dir, hidden, sortMode)
            if (images.isNotEmpty()) {
                entries += BrowserEntry.Section(getString(R.string.section_files))
                images.forEachIndexed { index, item ->
                    entries += BrowserEntry.ImageFile(item, index)
                }
            }
        }

        return DrawerData(
            title = dir.name.ifEmpty { dir.absolutePath },
            path = dir.absolutePath,
            entries = entries
        )
    }

    private fun countTextFor(dir: File): String {
        val count = if (mode == MediaMode.VIDEO) {
            VideoScanner.countVideos(dir)
        } else {
            VideoScanner.countImages(dir)
        }
        return when {
            count == 0 -> getString(R.string.folder_count_none)
            mode == MediaMode.VIDEO -> getString(R.string.folder_count_video, count)
            else -> getString(R.string.folder_count_image, count)
        }
    }

    private fun jumpToVideo(index: Int) {
        if (index < 0 || index >= adapter.itemCount) return
        if (index == binding.viewPager.currentItem) playAt(index)
        else binding.viewPager.setCurrentItem(index, false)
        closeDrawer()
    }

    /** Sort chip: a checked list instead of silently cycling through five orders. */
    private fun showSortMenu(anchor: View) {
        val modes = listOf(
            SortMode.NAME,
            SortMode.NAME_DESC,
            SortMode.MODIFIED_DESC,
            SortMode.MODIFIED_ASC,
            SortMode.RANDOM
        )
        val popup = PopupMenu(this, anchor)
        modes.forEachIndexed { index, sort ->
            popup.menu.add(0, index, index, sortLabel(sort)).apply {
                isCheckable = true
                isChecked = sort == this@MainActivity.sortMode
            }
        }
        popup.menu.setGroupCheckable(0, true, true)
        popup.setOnMenuItemClickListener { item ->
            val target = modes.getOrNull(item.itemId)
            if (target != null && target != sortMode) {
                sortMode = target
                library.sortMode = target
                updateSortLabels()
                loadCurrentFolder()
                if (isPanelOpen) refreshDrawer()
            }
            true
        }
        popup.show()
    }

    private fun updateSortLabels() {
        val label = sortLabel(sortMode)
        binding.btnSortTop.text = label
        binding.btnShelfSort.text = label
        binding.tvBrowserSort.text = label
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

    private fun importFolder() {
        if (!hasStoragePermission()) {
            requestStoragePermission()
            return
        }
        FolderPickerSheet(
            activity = this,
            initialDir = currentDir,
            includeSubfolders = false,
            showHidden = library.includeHidden,
            video = mode == MediaMode.VIDEO
        ) { selectedDir, _, hidden ->
            library.includeHidden = hidden
            library.addRoot(selectedDir)
            if (mode == MediaMode.IMAGE) {
                library.saveFolder(MediaMode.IMAGE, selectedDir)
            }
            askImportDepth(selectedDir, activeCollection())
        }.show()
    }

    private fun removeRoot(dir: File) {
        library.removeRoot(dir)
        Toast.makeText(this, R.string.root_removed, Toast.LENGTH_SHORT).show()
        refreshDrawer()
        if (onShelf()) loadShelf()
    }

    private fun openImageReader(dir: File, index: Int, recursive: Boolean = false) {
        Tour.dismiss(binding.rootContainer)
        startActivity(
            ImageReaderActivity.intent(
                context = this,
                folder = dir,
                index = index,
                sortMode = sortMode,
                includeHidden = library.includeHidden,
                albums = albumSiblings(dir),
                recursive = recursive,
                title = aliasOf(dir.absolutePath)
            )
        )
    }

    /**
     * The albums the reader can move between with a swipe: the current collection when one
     * is open, otherwise every folder on the shelf in shelf order.
     */
    private fun albumSiblings(dir: File): List<File> {
        val paths = mutableListOf<String>()
        val collection = activeCollection()
        if (collection != null) {
            paths.addAll(collection.folders)
        } else {
            shelfNodes.forEach { node ->
                when (node) {
                    is ShelfNode.Folder -> paths.add(node.path)
                    is ShelfNode.Collection -> paths.addAll(node.folders)
                }
            }
        }
        val files = paths.map { File(it) }
            .filter { it.exists() && it.isDirectory }
            .distinctBy { it.absolutePath }
            .toMutableList()
        if (files.none { it.absolutePath == dir.absolutePath }) files.add(0, dir)
        return files
    }

    // ---------- bookshelf ----------

    private fun setupShelf() {
        shelfAdapter = ShelfAdapter(
            onOpen = { card -> openShelfCard(card) },
            onPlay = { card ->
                if (!card.isCollection) playFolder(File(card.key), 0)
            },
            onMenu = { card, _ -> showCardMenu(card) },
            onToggleSection = { group, collapsed -> shelfStore().setCollapsed(group, collapsed) },
            onSelectionChanged = { updateBatchBar() }
        )
        shelfGrid = ShelfGridLayoutManager(bookshelfSpan(), dp(SHELF_CELL_DP)) { shelfAdapter }
        binding.rvBookshelf.layoutManager = shelfGrid
        binding.rvBookshelf.adapter = shelfAdapter
        binding.rvBookshelf.itemAnimator = null

        // Long-press a card and drag to re-order inside its own half; saved on drop.
        // 手指停在收纳夹上松手 = 放进那个收纳夹。
        setupShelfDrag()

        binding.btnShelfBack.setOnClickListener {
            Tour.dismiss(binding.rootContainer)
            when {
                activeCollectionId != null -> {
                    activeCollectionId = null
                    loadShelf()
                }
                peekShelf -> resumeFromPeek()
            }
        }
        binding.btnShelfAdd.setOnClickListener {
            // 收纳夹里点「＋」就是往里加图集，不用再点一层菜单。
            safeShelfAction("add") {
                if (activeCollectionId != null) pickIntoCollection() else showShelfAddMenu()
            }
        }
        binding.btnShelfSelect.setOnClickListener {
            safeShelfAction("select") {
                if (shelfSelecting()) {
                    shelfAdapter.exitSelection()
                    updateBatchBar()
                } else {
                    Tour.dismiss(binding.rootContainer)
                    shelfAdapter.enterSelection()
                    updateBatchBar()
                }
            }
        }
        binding.btnShelfMode.setOnClickListener {
            setMode(if (mode == MediaMode.VIDEO) MediaMode.IMAGE else MediaMode.VIDEO)
        }
        binding.btnBatchDone.setOnClickListener {
            shelfAdapter.exitSelection()
            updateBatchBar()
        }
        binding.btnBatchAll.setOnClickListener {
            if (shelfAdapter.allSelected()) shelfAdapter.clearSelection() else shelfAdapter.selectAll()
            updateBatchBar()
        }
        binding.btnBatchMove.setOnClickListener { batchMoveInto() }
        binding.btnBatchOut.setOnClickListener { batchMoveOut() }
        binding.btnBatchRemove.setOnClickListener { batchRemove() }
    }

    // ---------- 拖动排序 / 拖进收纳夹 ----------

    /**
     * 拖动确认之后才给的反馈：卡片抬起、加投影、震一下、显示「拖到收纳夹」的提示。
     *
     * 之所以不在 onSelectedChanged 里直接做：拖动判定窗只有 70ms，一次普通点击也会
     * 进入拖动态再退出。放在这里，单击就安安稳稳什么都没有，真拖起来才有手感。
     */
    private fun applyDragVisual() {
        if (!dragActive || dragVisualOn) return
        dragVisualOn = true
        draggedView?.let { view ->
            view.animate().scaleX(1.04f).scaleY(1.04f).setDuration(110).start()
            view.elevation = dp(14).toFloat()
            view.alpha = 0.96f
        }
        val hasCollection = shelfNodes.any { it is ShelfNode.Collection }
        binding.tvDragHint.visibility =
            if (hasCollection && activeCollectionId == null) View.VISIBLE else View.GONE
        // 拖收纳夹只是换顺序，别提「松手放进收纳夹」。
        val movingCollection = draggedKey?.let { collectionById(it) } != null
        binding.tvDragHint.text = getString(
            if (movingCollection) R.string.shelf_drag_hint_move else R.string.shelf_drag_hint
        )
        binding.rvBookshelf.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    private var dragHelper: ItemTouchHelper? = null
    /** 书架最近一次因为拖动而滚动的时间，用来在翻页过程中暂缓换位。 */
    private var lastShelfScrollAt = 0L
    private var draggedKey: String? = null
    private var draggedView: View? = null
    private var dropCollectionId: String? = null
    private var dragActive = false
    /** 这次拖动是什么时候开始的，以及是否真的换过位。 */
    private var dragStartedAt = 0L
    private var dragMoved = false
    /** 拖动的「抬起 + 震动」是否已经亮出来。判定窗只有四帧，单击也会进拖动态，不能一进来就亮。 */
    private var dragVisualOn = false
    /** 手指按在卡片上的小按钮（⋮ / ▶）时为 true，拖动计时到点就不再启动拖动。 */
    private var controlTouched = false
    /** 正在长按 ⋮ 改大小的收纳夹；null 表示没在改。 */
    private var resizeKey: String? = null
    private var resizeStartW = 1
    private var resizeStartH = 1
    /** 起始像素尺寸（框从这么大开始长）。 */
    private var resizePxW = 0f
    private var resizePxH = 0f
    /** 一格多宽多高，用来把像素换算成「几列几行」。 */
    private var resizeCellW = 1f
    private var resizeCellH = 1f
    /** 卡片左上角在书架视口里的位置；滚动时要跟着减。 */
    private var resizeOriginX = 0f
    private var resizeOriginY = 0f
    /** 为了让框继续往下长而滚过的距离，也算进身高里。 */
    private var resizeScrollAccum = 0f
    /** 松手要落到的格数（框是连续的，格数按吸附算）。 */
    private var resizeTargetW = 1
    private var resizeTargetH = 1
    /** 最新的手指位移，滚动那一帧要拿它重算框。 */
    private var resizeDx = 0f
    private var resizeDy = 0f
    /** 当前框的像素尺寸，滚动任务用它判断有没有探到底。 */
    private var resizeBoxW = 0f
    private var resizeBoxH = 0f
    /** 卡片之间的留缝，换算格数时补回来。 */
    private var resizeGapW = 0f
    private var resizeGapH = 0f
    /** 自动翻页的逐帧任务是否在跑（手指动了才启动，单击不该让页面滚动）。 */
    private var resizeScrollRunning = false
    /** 手指在 ⋮ 上是否真的移动过（只是为了区分「按住没动 = 当点击」）。 */
    private var resizeMoved = false

    /**
     * 拖动排序。
     *
     * 系统自带的长按是 400ms，而且手指一动就退化成滚动，实际用起来「要按住不动
     * 再拖」，很难触发 —— 这就是之前「拖不动」的原因。这里关掉系统的长按，自己
     * 计时 240ms 并给一点位移容差；顺带把换位阈值从 0.5 降到 0.3，轻推就换。
     */
    private fun setupShelfDrag() {
        val callback = object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN or
                ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,
            0
        ) {
            override fun getMovementFlags(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder
            ): Int = if (shelfSelecting()) 0 else super.getMovementFlags(recyclerView, viewHolder)

            override fun isLongPressDragEnabled(): Boolean = false

            override fun getMoveThreshold(viewHolder: RecyclerView.ViewHolder): Float = 0.3f

            override fun getBoundingBoxMargin(): Int = dp(14)

            /**
             * 拖到页面上下边缘时的自动翻页速度。
             *
             * 系统默认每帧最多滚 item_touch_helper_max_drag_scroll_per_frame（20dp），
             * 而且会一路加速到顶：手指刚探出边缘，列表已经冲出去好几屏，看着就是「跳」。
             * 这里自己算——刚探出去慢、压得越远越快，封顶 5dp 一帧，翻页是连续的。
             */
            override fun interpolateOutOfBoundsScroll(
                recyclerView: RecyclerView,
                viewSize: Int,
                viewSizeOutOfBounds: Int,
                totalSize: Int,
                msSinceStartScroll: Long
            ): Int {
                val direction = if (viewSizeOutOfBounds > 0) 1 else -1
                // 探出边缘的距离按 160dp 归一：刚碰到边缘最慢，压满 160dp 到顶速。
                val depth = (abs(viewSizeOutOfBounds).toFloat() / dp(160))
                    .coerceIn(0f, 1f)
                val ramp = (msSinceStartScroll / 320f).coerceIn(0.45f, 1f)
                val step = (dp(5) * (0.55f + 0.45f * depth) * ramp)
                    .roundToInt().coerceAtLeast(1)
                return direction * step
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (!shelfAdapter.canMove(from, to)) return false
                // 手已经在动了，这就是真的拖：反馈立刻亮出来。
                applyDragVisual()
                // 自动翻页期间先不换位：网格按顺序重算，一帧一换就是满屏卡片来回跳。
                // 手停住、滚动停下之后再按当前位置换一次，顺序一样是对的，过程是连续的。
                if (SystemClock.uptimeMillis() - lastShelfScrollAt < 90L) return false
                shelfAdapter.move(from, to)
                dragMoved = true
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState != ItemTouchHelper.ACTION_STATE_DRAG) return
                dragActive = true
                dragStartedAt = SystemClock.uptimeMillis()
                dragMoved = false
                dropCollectionId = null
                draggedKey = viewHolder?.let { holder ->
                    shelfAdapter.itemAt(holder.bindingAdapterPosition)?.key
                }
                draggedView = viewHolder?.itemView
                dragVisualOn = false
                // 判定窗只有 70ms，单击也会走到这里。抬起 4%、投影、震动、「拖到收纳夹」
                // 提示统统延后：手指真的开始移动（onMove）或按住不动超过 160ms 才亮出来，
                // 否则每点一下卡片都要闪一下、震一下。
                viewHolder?.itemView?.postDelayed(
                    { applyDragVisual() }, DRAG_VISUAL_HOLD_MS
                )
            }

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                viewHolder.itemView.animate().scaleX(1f).scaleY(1f).setDuration(110).start()
                viewHolder.itemView.elevation = 0f
                viewHolder.itemView.alpha = 1f
                dragActive = false
                dragVisualOn = false
                draggedView = null
                binding.tvDragHint.visibility = View.GONE
                // 结束拖动时 RecyclerView 可能还在滚动状态，改数据放到下一帧。
                binding.rvBookshelf.post { shelfAdapter.setDropTarget(null) }

                val folderPath = draggedKey
                val targetId = dropCollectionId
                // 判定窗只有 70ms，普通点击也会先进拖动态再退出。按住没挪位置就
                // 松手的时候补一次点击，不然「点卡片」会没反应。
                val tapped = !dragMoved &&
                    SystemClock.uptimeMillis() - dragStartedAt < 260L
                draggedKey = null
                dropCollectionId = null
                if (tapped && targetId == null && folderPath != null) {
                    binding.rvBookshelf.post {
                        (shelfContent.collections + shelfContent.folders)
                            .firstOrNull { it.key == folderPath }
                            ?.let { openShelfCard(it) }
                    }
                    return
                }
                if (folderPath != null && targetId != null) {
                    // 拖动过程中顺带排过的顺序也要留住，再把卡片放进收纳夹。
                    persistShelfOrder()
                    // 让 RecyclerView 先结束这一帧的布局，再动数据。
                    binding.rvBookshelf.post { dropIntoCollection(targetId, folderPath) }
                } else {
                    persistShelfOrder()
                }
            }
        }

        val helper = ItemTouchHelper(callback)
        helper.attachToRecyclerView(binding.rvBookshelf)
        dragHelper = helper

        // 整理模式的手柄：按下即拖，绕开长按计时和位移阈值这两道最容易失败的门。
        // post 一帧再 startDrag：RecyclerView 正在布局时 startDrag 会直接 return（框架里是静默的）。
        shelfAdapter.onStartDrag = { holder ->
            // 正在布局时 startDrag 会被框架静默丢弃，只有这种时候才等一帧；
            // 其余情况立刻开始，避免手指先被当成滚动。
            if (binding.rvBookshelf.isLayoutRequested) {
                binding.rvBookshelf.post { dragHelper?.startDrag(holder) }
            } else {
                dragHelper?.startDrag(holder)
            }
        }

        // 手指按在卡片的小按钮上时不启动长按拖动，避免「点 ⋮ 结果卡片被拖走」。
        shelfAdapter.onControlTouchDown = { controlTouched = true }

        // 长按 ⋮ 拖动改大小：和拖动排序共用一片区域，靠上面的标记让路。
        shelfAdapter.canResize = { card -> resizableNode(card.key) != null }
        shelfAdapter.onResizeBegin = { card, root -> beginResize(card, root) }
        shelfAdapter.onResizeStep = { card, dx, dy -> stepResize(card, dx, dy) }
        shelfAdapter.onResizeEnd = { card -> endResize(card) }

        // 用 OnTouchListener 而不是 OnItemTouchListener：ItemTouchHelper 一旦进入拖动就会
        // 独占 OnItemTouchListener 的事件流，后加的那个从此收不到 MOVE，落点判断会失效。
        binding.rvBookshelf.setOnTouchListener { _, event ->
            onShelfTouch(event)
            false
        }

        // 记录「刚才滚过」，拖动翻页的每一帧都算，用来压住换位频率。
        binding.rvBookshelf.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy != 0) lastShelfScrollAt = SystemClock.uptimeMillis()
            }
        })
    }

    /**
     * 拖动过程中的落点更新。
     *
     * 长按判定搬到了卡片自己身上（ShelfAdapter.bindLongPressDrag）：卡片就是 touch target，
     * 只有它自己能可靠地收到 DOWN。这里只剩下「拖动时手指压到谁」——拖动期间
     * ItemTouchHelper 会拦下事件，RecyclerView 的 OnTouchListener 才收得到 MOVE。
     */
    private fun onShelfTouch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> controlTouched = false
            MotionEvent.ACTION_MOVE -> if (dragActive) updateDropTarget(e.x, e.y)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragActive) updateDropTarget(e.x, e.y)
                controlTouched = false
            }
        }
    }

    /**
     * 手指下面是谁。
     *
     * 必须跳过正在被拖的那张卡：它跟着手指走，自己的矩形也一起移过去了，
     * 用 RecyclerView 自带的 findChildViewUnder 会先命中它自己 —— 于是「是不是压在
     * 收纳夹上」永远是 false，拖到哪儿都放不进去。
     */
    private fun holderUnder(x: Float, y: Float): RecyclerView.ViewHolder? {
        val rv = binding.rvBookshelf
        for (i in rv.childCount - 1 downTo 0) {
            val child = rv.getChildAt(i) ?: continue
            if (child === draggedView) continue
            val tx = child.translationX
            val ty = child.translationY
            if (x >= child.left + tx && x < child.right + tx &&
                y >= child.top + ty && y < child.bottom + ty
            ) {
                return rv.getChildViewHolder(child)
            }
        }
        return null
    }

    /** 拖动中手指压到哪个收纳夹，就把它标成落点。 */
    private fun updateDropTarget(x: Float, y: Float) {
        if (activeCollectionId != null) return
        // 拖的是收纳夹本身：只能换位置，塞进另一个收纳夹没有意义。
        val moving = draggedKey
        if (moving != null && collectionById(moving) != null) {
            dropCollectionId = null
            shelfAdapter.setDropTarget(null)
            return
        }
        val card = holderUnder(x, y)?.let { shelfAdapter.itemAt(it.bindingAdapterPosition) }
        val target = card?.takeIf { it.isCollection }?.key
        dropCollectionId = target
        shelfAdapter.setDropTarget(target)
    }

    private fun dropIntoCollection(collectionId: String, folderPath: String) {
        val collection = shelfNodes.filterIsInstance<ShelfNode.Collection>()
            .firstOrNull { it.id == collectionId } ?: return
        if (collection.folders.contains(folderPath)) return
        // 手指一抬就先让它从书架上消失（带移除动画），别等整页重新扫完才动。
        shelfAdapter.detachCard(folderPath)
        moveInto(
            collection,
            listOf(folderPath),
            toast = getString(R.string.shelf_drop_done, collection.name)
        )
    }

    // ---------- 长按 ⋮ 拖动改大小 ----------

    /**
     * 按住卡片右上角 ⋮ 300ms 之后开始改大小：往右下变大、往左上变小。
     *
     * 关键点是「列表在这期间一格都不动」，只显示一个跟着手指走的浮动框。
     * 早先是让列表实时重排成新尺寸：卡片一变大，后面的行被整体推下去，
     * RecyclerView 又要重新锚定可见位置，于是拖起来像翻页一样跳，完全不是线性的。
     * 现在框的宽高就是「起始像素 + 手指位移」，一像素一像素地跟手，
     * 格数只在框里做吸附提示，松手才真正重排一次。
     */
    private fun beginResize(card: ShelfCard, cardRoot: View) {
        val node = resizableNode(card.key) ?: return
        val rv = binding.rvBookshelf
        val columns = bookshelfSpan().coerceAtLeast(1)
        resizeKey = card.key
        resizeStartW = nodeSpanW(node)
        resizeStartH = nodeSpanH(node)
        resizePxW = cardRoot.width.toFloat().coerceAtLeast(1f)
        resizePxH = cardRoot.height.toFloat().coerceAtLeast(1f)
        // 一格多宽：和 ShelfGridLayoutManager 算卡片宽度用的是同一个办法。
        resizeCellW = ((rv.width - rv.paddingLeft - rv.paddingRight)
            .coerceAtLeast(1).toFloat() / columns).coerceAtLeast(1f)
        resizeCellH = dp(SHELF_CELL_DP).toFloat().coerceAtLeast(1f)
        resizeScrollAccum = 0f
        resizeTargetW = resizeStartW
        resizeTargetH = resizeStartH
        resizeDx = 0f
        resizeDy = 0f
        resizeBoxW = resizePxW
        resizeBoxH = resizePxH
        // 卡片宽度含了外边距，跟自己算的「几格宽」对不上一点，记下来做补偿。
        resizeGapW = (resizeCellW * resizeStartW - resizePxW).coerceAtLeast(0f)
        resizeGapH = (resizeCellH * resizeStartH - resizePxH).coerceAtLeast(0f)
        resizeMoved = false
        val here = IntArray(2)
        cardRoot.getLocationInWindow(here)
        val anchor = IntArray(2)
        rv.getLocationInWindow(anchor)
        resizeOriginX = (here[0] - anchor[0]).toFloat()
        resizeOriginY = (here[1] - anchor[1]).toFloat()
        binding.resizeGhost.visibility = View.VISIBLE
        refreshResizeFrame()
        rv.removeCallbacks(resizeScrollTask)
        // 这里先不启动逐帧滚动：单击 ⋮ 也会走到这里，卡片正好在屏幕底部时
        // 会让页面莫名其妙往上跳一下。等手指真的动了再开始（见 stepResize）。
        resizeScrollRunning = false
    }

    /**
     * 手指每动一点就重画一次框。
     *
     * 宽高是连续的（不吸附），所以拖动是线性的；格数单独吸附出来写在框里，
     * 让人知道松手会变成几乘几。滚动把内容顶上去了也算进高度，
     * 所以手指停住不动时框也会继续长。
     */
    private fun stepResize(card: ShelfCard, dx: Float, dy: Float) {
        if (resizeKey != card.key) return
        if (abs(dx) > 2f || abs(dy) > 2f) resizeMoved = true
        resizeDx = dx
        resizeDy = dy
        refreshResizeFrame()
        // 真的拖起来了才开始「框到底就自动翻页」。
        if (resizeMoved && !resizeScrollRunning) {
            resizeScrollRunning = true
            binding.rvBookshelf.postOnAnimation(resizeScrollTask)
        }
    }

    /** 按当前位移、滚动量和格数重画框、更新文字。 */
    private fun refreshResizeFrame() {
        if (resizeKey == null) return
        val columns = bookshelfSpan().coerceAtLeast(1)
        val maxW = columns.coerceAtMost(MAX_SPAN)
        // 手指位移换算成「几格」：留一点余量夹住，拖过头再拖回来时不会卡住。
        // 位移 1:1 跟手，不加阻尼——灵敏度靠「起步门槛」控制，跟手了就不要再打折。
        val rawW = (resizePxW + resizeDx)
            .coerceIn(resizeCellW * 0.5f, maxW * resizeCellW)
        val rawH = (resizePxH + resizeDy + resizeScrollAccum)
            .coerceIn(resizeCellH * 0.5f, MAX_SPAN * resizeCellH)
        // 卡片之间留了一圈缝，换算格数时把这偏差补回来，切换点才准。
        // 过半格就进位（和手感一致），再把**框吸附到那一格的真实尺寸**：
        // 数字说 3 列，框就正好是 3 列的宽度，松手后卡片也一样宽，三者不会差半格。
        resizeTargetW = ((rawW + resizeGapW) / resizeCellW).roundToInt().coerceIn(1, maxW)
        resizeTargetH = ((rawH + resizeGapH) / resizeCellH).roundToInt().coerceIn(1, MAX_SPAN)
        val pxW = (resizeTargetW * resizeCellW - resizeGapW).coerceAtLeast(1f)
        val pxH = (resizeTargetH * resizeCellH - resizeGapH).coerceAtLeast(1f)
        resizeBoxW = pxW
        resizeBoxH = pxH
        val lp = binding.resizeBox.layoutParams as FrameLayout.LayoutParams
        lp.width = pxW.roundToInt().coerceAtLeast(1)
        lp.height = pxH.roundToInt().coerceAtLeast(1)
        lp.leftMargin = resizeOriginX.roundToInt()
        lp.topMargin = resizeOriginY.roundToInt()
        binding.resizeBox.layoutParams = lp
        // layoutParams 要到下一帧重排才生效，框会比手指慢一帧。这里顺手 layout 一次，
        // 让它在当前这一帧就落到手指位置；下一次重排算出来的值一样，不会跳。
        binding.resizeBox.layout(
            lp.leftMargin,
            lp.topMargin,
            lp.leftMargin + lp.width,
            lp.topMargin + lp.height
        )
        val label = getString(R.string.shelf_resize_size, resizeTargetW, resizeTargetH)
        if (binding.resizeLabel.text != label) binding.resizeLabel.text = label
        val hint = getString(R.string.shelf_resize_drag, resizeTargetW, resizeTargetH)
        if (binding.tvDragHint.text != hint) binding.tvDragHint.text = hint
        binding.tvDragHint.visibility = View.VISIBLE
    }

    /**
     * 框探到可视区底部就把列表慢慢往上顶。
     *
     * 一帧最多几 dp，滚动是连续的，不会像实时重排那样一下翻过去；
     * 滚了多少记进 [resizeScrollAccum]，框继续长，手指不用动。
     * 到了 3 行 / 3 列的上限后框不再变高，滚动只是把整张卡片挪进视口。
     */
    private val resizeScrollTask = object : Runnable {
        override fun run() {
            if (resizeKey == null) {
                resizeScrollRunning = false
                return
            }
            val rv = binding.rvBookshelf
            val boxBottom = resizeOriginY + resizeBoxH
            val limit = (rv.height - rv.paddingBottom).toFloat()
            val over = boxBottom - limit
            if (over > 1f) {
                val before = rv.computeVerticalScrollOffset()
                val step = minOf(over.roundToInt().coerceAtLeast(1), dp(4))
                rv.scrollBy(0, step)
                val moved = (rv.computeVerticalScrollOffset() - before).toFloat()
                if (moved > 0f) {
                    resizeScrollAccum += moved
                    resizeOriginY -= moved
                    refreshResizeFrame()
                }
            }
            rv.postOnAnimation(this)
        }
    }

    private fun endResize(card: ShelfCard) {
        binding.rvBookshelf.removeCallbacks(resizeScrollTask)
        resizeScrollRunning = false
        val key = resizeKey ?: return
        resizeKey = null
        binding.resizeGhost.visibility = View.GONE
        val node = resizableNode(key)
        if (node == null) {
            restoreDragHint()
            return
        }
        val w = resizeTargetW
        val h = resizeTargetH
        // 按住够久却没拖：当成「按得久一点的点击」，还是把菜单打开。
        if (nodeSpanW(node) == w && nodeSpanH(node) == h) {
            restoreDragHint()
            if (!resizeMoved) showCardMenu(card)
            return
        }
        setNodeSpan(node, w, h)
        shelfStore().save(shelfNodes)
        loadShelf()
        Toast.makeText(
            this, getString(R.string.shelf_resize_done, w, h), Toast.LENGTH_SHORT
        ).show()
        promptMissingCovers(key)
        restoreDragHint()
    }

    /** 书架上能改大小的节点：收纳夹和图集都算，收纳夹内部那张（没有节点）不算。 */
    private fun resizableNode(key: String): ShelfNode? = shelfNodes.firstOrNull {
        when (it) {
            is ShelfNode.Folder -> it.path == key
            is ShelfNode.Collection -> it.id == key
        }
    }

    private fun nodeSpanW(node: ShelfNode): Int = when (node) {
        is ShelfNode.Folder -> node.spanW
        is ShelfNode.Collection -> node.spanW
    }.coerceIn(1, MAX_SPAN)

    private fun nodeSpanH(node: ShelfNode): Int = when (node) {
        is ShelfNode.Folder -> node.spanH
        is ShelfNode.Collection -> node.spanH
    }.coerceIn(1, MAX_SPAN)

    private fun setNodeSpan(node: ShelfNode, w: Int, h: Int) {
        when (node) {
            is ShelfNode.Folder -> {
                node.spanW = w
                node.spanH = h
            }
            is ShelfNode.Collection -> {
                node.spanW = w
                node.spanH = h
            }
        }
    }


    private fun restoreDragHint() {
        val hasCollection = shelfNodes.any { it is ShelfNode.Collection }
        binding.tvDragHint.text = getString(R.string.shelf_drag_hint)
        binding.tvDragHint.visibility =
            if (hasCollection && activeCollectionId == null) View.VISIBLE else View.GONE
    }

    // ---------- 卡片与封面 ----------

    private fun collectionById(id: String): ShelfNode.Collection? =
        shelfNodes.filterIsInstance<ShelfNode.Collection>().firstOrNull { it.id == id }

    /**
     * 卡片占几格、封面铺几张，都在这个面板里调。
     *
     * 原来「长按 ⋮ 拖动改大小」看起来直接，实际和拖动排序、短按开菜单抢同一片区域：
     * 手指按在 ⋮ 上 240ms 就被列表抢去当拖动，于是常常「想改大小结果卡片被拖走」，
     * 2×3 被顺手改小成 2×2 也就是这么来的。现在改成点菜单，改一下立即生效。
     */
    /** 格子变多了、自定义封面却不够，就在底部问一句要不要补。 */
    private fun promptMissingCovers(key: String) {
        val node = resizableNode(key) ?: return
        val slots = node.coverSlotCount
        val have = node.coverPaths.count { File(it).isFile }
        // 图集一张自定义封面都没设时是「全自动」，不用催；设过几张才提醒补齐。
        if (node is ShelfNode.Folder && have == 0) return
        if (have >= slots || node.coverSingle) return
        showShelfTip(
            getString(R.string.shelf_cover_prompt, have, slots),
            getString(R.string.shelf_cover_add)
        ) {
            pickCardCover(key)
        }
    }

    /**
     * 「＋」的动作列表。
     *
     * 以前这里是 PopupMenu：贴着按钮弹出、条目顺序靠 order 值、在自己的窗口里显示，
     * 在刘海/手势导航的真机上偶发 BadToken 类闪退；换回普通对话框（走 Activity 自己的
     * 窗口）更稳，条目也更好点。「批量选择」已经搬到顶部工具栏，不再挤在这里。
     */
    private fun showShelfAddMenu() {
        Tour.dismiss(binding.rootContainer)
        val items = mutableListOf(
            CardMenuSheet.Item(getString(R.string.shelf_import_folder_menu)) {
                safeShelfAction("add-import") { importFolderToShelf() }
            },
            CardMenuSheet.Item(getString(R.string.shelf_new_collection_title)) {
                safeShelfAction("add-collection") { newCollection() }
            },
            CardMenuSheet.Item(getString(R.string.media_library_entry)) {
                safeShelfAction("add-library") { openMediaLibrary() }
            },
            CardMenuSheet.Item(getString(R.string.rescan_library)) {
                safeShelfAction("add-rescan") { rescanLibrary() }
            },
            CardMenuSheet.Item(getString(R.string.tour_again)) {
                safeShelfAction("add-tour") {
                    Tour.reset(this)
                    activeCollectionId = null
                    folderDetailDir = null
                    loadShelf()
                    Toast.makeText(this, R.string.tour_again_done, Toast.LENGTH_SHORT).show()
                }
            },
            CardMenuSheet.Item(getString(R.string.shelf_clear_loose_title), danger = true) {
                safeShelfAction("add-clear") { clearLooseShelf() }
            }
        )
        if (App.crashLog() != null) {
            items += CardMenuSheet.Item(getString(R.string.shelf_crash_log)) {
                safeShelfAction("add-crash") { showCrashLog() }
            }
        }
        CardMenuSheet.show(this, getString(R.string.shelf_add_menu), null, items)
    }

    /**
     * 书架按钮的兜底：真出异常时不要整个 App 退出 —— 把堆栈记进崩溃日志并提示，
     * 下次从「＋ → 上次崩溃日志」里就能看到具体是哪一步。
     */
    private fun safeShelfAction(tag: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            App.logCrash(tag, t)
            Toast.makeText(
                this,
                getString(R.string.shelf_action_failed, t.javaClass.simpleName),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun showCrashLog() {
        val log = App.crashLog() ?: return
        LogSheet(this).apply {
            onClose = { App.clearCrashLog() }
            onCopy = {
                val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("crash", log))
                Toast.makeText(this@MainActivity, R.string.shelf_crash_copied, Toast.LENGTH_SHORT).show()
            }
            show(
                title = getString(R.string.shelf_crash_log),
                subtitle = getString(R.string.shelf_crash_sub),
                text = log.take(6000)
            )
        }
    }
    private fun openFolderList() {
        if (mode != MediaMode.VIDEO) return
        browsingDir = currentDir
        openDrawer()
    }

    /** 媒体库：挑目录、导入、递归收进书架，但不改变当前播放。 */
    private fun openMediaLibrary() {
        if (!hasStoragePermission()) {
            requestStoragePermission()
            return
        }
        FolderPickerSheet(
            activity = this,
            initialDir = currentDir,
            includeSubfolders = true,
            showHidden = library.includeHidden,
            video = mode == MediaMode.VIDEO
        ) { dir, includeSubFolders, hidden ->
            library.includeHidden = hidden
            library.addRoot(dir)
            // 勾了「递归扫描子文件夹」就等同于「展开到底」，不必再问一遍。
            if (includeSubFolders) {
                addImported(dir, null, ImportDepth.ALL_LEVELS)
            } else {
                askImportDepth(dir, null)
            }
        }.show()
    }

    /** Drops every loose folder card without touching collections or the files on disk. */
    private fun clearLooseShelf() {
        val loose = shelfNodes.filterIsInstance<ShelfNode.Folder>()
        if (loose.isEmpty()) {
            Toast.makeText(this, R.string.shelf_clear_none, Toast.LENGTH_SHORT).show()
            return
        }
        ConfirmSheet.show(
            this,
            title = getString(R.string.shelf_clear_loose_title),
            message = getString(R.string.shelf_clear_loose_confirm, loose.size),
            confirmLabel = getString(R.string.shelf_clear_action)
        ) {
                shelfNodes.removeAll { it is ShelfNode.Folder }
                shelfStore().save(shelfNodes)
                loadShelf()
                Toast.makeText(
                    this,
                    getString(R.string.shelf_cleared, loose.size),
                    Toast.LENGTH_SHORT
                ).show()
        }
    }

    /**
     * Recursive scan: walks the imported roots and adds only the *top-most* folders that
     * hold media. A folder that already contains videos is not descended into, so importing
     * /sdcard yields Download / Movies / DCIM/Camera … instead of every sub-folder on the
     * device. Deeper folders stay reachable by opening the card.
     */
    private var scanCancelled = false

    /**
     * Recursive scan, scoped to what the shelf already holds.
     *
     * It used to walk the imported roots, and an imported root is often the whole SD card,
     * which made "递归扫描" look like a full-device scan. Now the scope is the folder cards on
     * the shelf (or the single folder passed in), and a progress dialog shows how far it has
     * walked so a deep tree is not a silent freeze.
     */
    private fun rescanLibrary(
        root: File? = null,
        notify: Boolean = true,
        into: ShelfNode.Collection? = null,
        /** 拆层时把 root 自己换成扫出来的子文件夹（导入时选「按子文件夹分开」）。 */
        replaceRoot: Boolean = false,
        /** 最多往下看几层：1 = 只展开第一层子文件夹。 */
        maxDepth: Int = 6,
        limit: Int = 60
    ) {
        val shelfDirs = shelfNodes.filterIsInstance<ShelfNode.Folder>().map { File(it.path) }
        val candidates = (if (root != null) listOf(root) else shelfDirs)
            .filter { it.exists() && it.isDirectory }
            .distinctBy { it.absolutePath }
            .sortedBy { it.absolutePath.length }
            .let { list ->
                // A card already covered by a shallower card is scanned as part of it.
                val kept = mutableListOf<File>()
                list.forEach { dir ->
                    if (kept.none { isUnder(dir.absolutePath, it) }) kept.add(dir)
                }
                kept
            }
        if (candidates.isEmpty()) {
            if (notify) {
                Toast.makeText(this, R.string.scan_no_cards, Toast.LENGTH_SHORT).show()
            }
            return
        }

        val forMode = mode
        val hidden = library.includeHidden
        val scopeLabel = if (candidates.size == 1) {
            candidates[0].name.ifEmpty { candidates[0].absolutePath }
        } else {
            getString(R.string.scan_scope_count, candidates.size)
        }

        scanCancelled = false
        val scanSheet = ScanProgressSheet(this).apply {
            onCancel = { scanCancelled = true }
        }
        scanSheet.show(scopeLabel)

        lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) {
                val scanned = VideoScanner.topMediaFolders(
                    candidates,
                    forMode,
                    hidden,
                    maxDepth,
                    limit,
                    isCancelled = { scanCancelled },
                    onProgress = { visited, count ->
                        runOnUiThread {
                            if (!isFinishing) {
                                scanSheet.update(
                                    getString(R.string.scan_progress, visited, count)
                                )
                            }
                        }
                    }
                ).sortedWith(compareBy { it.absolutePath.lowercase() })
                if (scanCancelled) return@withContext null
                // 父目录不再被「换成子文件夹」：一张父卡就是一棵树，子图集在数据里照常留着
                // （以后删掉父卡还能露出来），只是书架上不重复摆。
                scanned
            }
            scanSheet.dismiss()
            if (isFinishing || isDestroyed) return@launch
            // The user switched between video and comics while the scan ran: the result
            // belongs to the other shelf, so drop it instead of mixing the two.
            if (mode != forMode) return@launch
            if (found == null) {
                if (notify) {
                    Toast.makeText(
                        this@MainActivity,
                        R.string.scan_cancelled,
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return@launch
            }

            var changed = false
            // 导入时选了「按子文件夹分开」或「展开到底」：刚加进来的父目录换成扫出来的卡片，
            // 别留一张父卡再让子卡躲在后面 —— 那样删掉父卡就会「散开」。
            if (replaceRoot && root != null && found.isNotEmpty() &&
                found.none { it.absolutePath == root.absolutePath }
            ) {
                shelfNodes.removeAll { it is ShelfNode.Folder && it.path == root.absolutePath }
                into?.folders?.remove(root.absolutePath)
                changed = true
            }
            val known = mutableSetOf<String>()
            shelfNodes.forEach { node ->
                when (node) {
                    is ShelfNode.Folder -> known.add(node.path)
                    is ShelfNode.Collection -> known.addAll(node.folders)
                }
            }
            into?.let { known.addAll(it.folders) }
            var added = 0
            found.forEach { dir ->
                if (known.add(dir.absolutePath)) {
                    if (into != null) into.folders.add(dir.absolutePath)
                    else shelfNodes.add(ShelfNode.Folder(dir.absolutePath))
                    added++
                    changed = true
                }
            }
            if (changed) shelfStore().save(shelfNodes)
            loadShelf()
            if (notify) {
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.rescanned, added),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    /** Indeterminate bar plus a live counter, shown while a rescan walks the tree. */
    private fun isUnder(path: String, root: File): Boolean =
        path == root.absolutePath || path.startsWith(root.absolutePath + "/")

    private fun bookshelfSpan(): Int = if (isLandscape) 6 else 3

    // ---------- player ----------

    private fun setupPlayer() {
        exoPlayer = ExoPlayer.Builder(this).build().apply {
            repeatMode = if (loopSingle) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED && !loopSingle) {
                        val nextPos = currentPlayingPosition + 1
                        if (nextPos < adapter.itemCount) {
                            binding.viewPager.setCurrentItem(nextPos, true)
                        }
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    val holder = adapter.getHolderAt(currentPlayingPosition)
                    val paused = !isPlaying && exoPlayer.playbackState == Player.STATE_READY
                    holder?.setPausedIndicator(paused)
                }
            })
        }
    }

    private fun setupPager() {
        adapter = VideoPagerAdapter(
            onSingleTap = { fractionY -> handleVideoTap(fractionY) },
            onLongPressStart = { setFastForward(true) },
            onLongPressEnd = { setFastForward(false) },
            onFlickLeft = { openFolderList() },
            onSeekStart = { beginSeekDrag() },
            onSeekMove = { fraction -> updateSeekDrag(fraction) },
            onSeekEnd = { commit -> endSeekDrag(commit) },
            onHolderBound = { position, holder ->
                if (position == currentPlayingPosition) holder.attachPlayer(exoPlayer)
            }
        )

        binding.viewPager.adapter = adapter
        binding.viewPager.orientation = ViewPager2.ORIENTATION_VERTICAL
        binding.viewPager.offscreenPageLimit = 1
        binding.viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                super.onPageSelected(position)
                if (isSpeed2x) setFastForward(false)
                if (isPanelOpen) browserAdapter.setCurrentVideo(position)
                playAt(position)
            }
        })
    }

    private fun playAt(position: Int) {
        val item = adapter.getItem(position) ?: return
        // 第一次真正播起来时讲播放页的手势（上下滑 / 点按 / 拖动调进度）。
        Tour.showSteps(
            binding.rootContainer,
            TOUR_PLAYER,
            getString(R.string.tour_player_title),
            listOf(
                R.string.tour_player_1,
                R.string.tour_player_2,
                R.string.tour_player_3,
                R.string.tour_player_4
            ),
            bottomDp = 176,
            delayMs = 700L
        )
        if (currentPlayingPosition != -1 && currentPlayingPosition != position) {
            adapter.getHolderAt(currentPlayingPosition)?.detachPlayer()
        }
        currentPlayingPosition = position

        binding.tvVideoTitle.text = item.name
        binding.tvVideoPath.text = item.file.parent ?: ""
        binding.tvCounter.text = "${position + 1} / ${adapter.itemCount}"
        binding.tvCounter.visibility = View.VISIBLE
        binding.seekBar.progress = 0
        binding.tvCurrentTime.text = "00:00"
        binding.tvTotalTime.text = "00:00"

        binding.viewPager.post {
            val holder = adapter.getHolderAt(position)
            if (holder != null && currentPlayingPosition == position) {
                holder.attachPlayer(exoPlayer)
            }
        }

        val mediaItem = MediaItem.fromUri(Uri.fromFile(item.file))
        exoPlayer.setPlaybackParameters(PlaybackParameters(1.0f))
        exoPlayer.setMediaItem(mediaItem)
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
    }

    private fun togglePlayPause() {
        if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
    }

    private fun setFastForward(active: Boolean) {
        if (isSpeed2x == active) return
        isSpeed2x = active
        if (active) {
            if (!exoPlayer.isPlaying) exoPlayer.play()
            exoPlayer.setPlaybackParameters(PlaybackParameters(2.0f))
            showSpeedDot()
        } else {
            exoPlayer.setPlaybackParameters(PlaybackParameters(1.0f))
            hideSpeedDot()
        }
    }

    private fun showSpeedDot() {
        val dot = binding.viewSpeedDot
        speedDotPulse?.cancel()
        dot.visibility = View.VISIBLE
        dot.alpha = 0f
        dot.scaleX = 0.5f
        dot.scaleY = 0.5f
        dot.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(140).start()

        speedDotPulse = ObjectAnimator.ofFloat(dot, View.ALPHA, 1f, 0.3f).apply {
            duration = 700
            startDelay = 160
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    private fun hideSpeedDot() {
        speedDotPulse?.cancel()
        speedDotPulse = null
        val dot = binding.viewSpeedDot
        dot.animate().alpha(0f).setDuration(120).withEndAction { dot.visibility = View.GONE }.start()
    }

    // ---------- controls ----------

    private fun setupControls() {
        // Folder chip = playlist of the folder being played. The shelf and the media
        // library are separate entries, so the three are never confused.
        binding.tvFolderChip.setOnClickListener { openFolderList() }
        binding.btnSortTop.setOnClickListener { showSortMenu(binding.btnSortTop) }
        binding.btnShelfSort.setOnClickListener { showSortMenu(binding.btnShelfSort) }
        binding.btnLoop.setOnClickListener { toggleLoop() }
        binding.btnToShelf.setOnClickListener { showShelfFromPlayback() }
        binding.btnMode.setOnClickListener {
            setMode(if (mode == MediaMode.VIDEO) MediaMode.IMAGE else MediaMode.VIDEO)
        }

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = true
            }

            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && exoPlayer.duration > 0) {
                    val targetMs = (exoPlayer.duration * progress) / 1000L
                    binding.tvCurrentTime.text = formatTime(targetMs)
                }
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                val dur = exoPlayer.duration
                if (dur > 0 && seekBar != null) {
                    exoPlayer.seekTo((dur * seekBar.progress) / 1000L)
                }
                isUserSeeking = false
            }
        })

        updateLoopIcon()
        updateSortLabels()
    }

    private fun toggleLoop() {
        loopSingle = !loopSingle
        library.loopSingle = loopSingle
        exoPlayer.repeatMode = if (loopSingle) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        updateLoopIcon()
        Toast.makeText(
            this,
            if (loopSingle) R.string.loop_one else R.string.auto_next,
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun updateLoopIcon() {
        binding.btnLoop.alpha = if (loopSingle) 1f else 0.55f
        binding.btnLoop.contentDescription =
            getString(if (loopSingle) R.string.loop_one else R.string.auto_next)
    }

    // ---------- playback gestures ----------

    /**
     * A tap on the lower fifth of the picture hides every control (the old 清屏 button);
     * anywhere else it still toggles playback.
     */
    private fun handleVideoTap(fractionY: Float) {
        if (cleanMode) {
            cleanMode = false
            applyModeUi()
            return
        }
        if (fractionY >= 0.78f) {
            cleanMode = true
            applyModeUi()
            Toast.makeText(this, R.string.clean_toggled, Toast.LENGTH_SHORT).show()
            return
        }
        togglePlayPause()
    }

    private fun beginSeekDrag() {
        if (!playing()) return
        seekDragging = true
        seekBase = exoPlayer.currentPosition.coerceAtLeast(0L)
        val duration = exoPlayer.duration
        seekSpan = if (duration > 0) duration.coerceIn(30_000L, 8 * 60_000L) else 90_000L
        seekTarget = seekBase
        binding.seekHud.visibility = View.VISIBLE
        renderSeekHud()
    }

    private fun updateSeekDrag(fraction: Float) {
        if (!seekDragging) return
        val duration = exoPlayer.duration
        val upper = if (duration > 0) duration else seekBase + seekSpan
        seekTarget = (seekBase + (fraction * seekSpan)).toLong().coerceIn(0L, upper)
        renderSeekHud()
    }

    private fun endSeekDrag(commit: Boolean) {
        if (!seekDragging) return
        seekDragging = false
        binding.seekHud.visibility = View.GONE
        if (commit && seekTarget != seekBase) exoPlayer.seekTo(seekTarget)
    }

    private fun renderSeekHud() {
        val duration = exoPlayer.duration.takeIf { it > 0 } ?: (seekBase + seekSpan)
        binding.tvSeekInfo.text = formatTime(seekTarget) + " / " + formatTime(duration)
        val delta = seekTarget - seekBase
        binding.tvSeekDelta.text =
            (if (delta >= 0) "+" else "-") + formatTime(kotlin.math.abs(delta))
        binding.seekProgress.progress =
            ((seekTarget * 1000L) / duration.coerceAtLeast(1L)).toInt().coerceIn(0, 1000)
    }

    // ---------- orientation / insets ----------

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun applyOrientationUi(landscape: Boolean, rescalePanel: Boolean = true) {
        isLandscape = landscape

        // 横屏 6 列、竖屏 3 列：列数变了要换一个布局器，否则卡片会挤在半边。
        if (this::shelfAdapter.isInitialized && this::binding.isInitialized) {
            val want = bookshelfSpan()
            val current = (binding.rvBookshelf.layoutManager as? ShelfGridLayoutManager)?.spanCount
            if (current != want) {
                shelfGrid = ShelfGridLayoutManager(want, dp(SHELF_CELL_DP)) { shelfAdapter }
                binding.rvBookshelf.layoutManager = shelfGrid
            }
        }

        val buttonSize = dp(if (landscape) 38 else 42)
        listOf(binding.btnMode, binding.btnLoop).forEach { button ->
            val lp = button.layoutParams as LinearLayout.LayoutParams
            lp.width = buttonSize
            lp.height = buttonSize
            button.layoutParams = lp
        }

        (binding.actionRail.layoutParams as FrameLayout.LayoutParams).apply {
            gravity = Gravity.END or Gravity.BOTTOM
            bottomMargin = dp(if (landscape) 92 else 146)
        }
        binding.actionRail.requestLayout()

        (binding.tvSwipeHint.layoutParams as FrameLayout.LayoutParams).apply {
            bottomMargin = dp(if (landscape) 88 else 160)
        }
        binding.tvVideoTitle.maxLines = if (landscape) 1 else 2

        (binding.rvBookshelf.layoutManager as? GridLayoutManager)?.spanCount = bookshelfSpan()

        if (rescalePanel) resizeDrawer()
        applyChromePaddings()
        applyModeUi()
    }

    private fun setupInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            insetLeft = bars.left
            insetRight = bars.right
            insetTop = bars.top
            insetBottom = bars.bottom
            applyChromePaddings()
            insets
        }
    }

    private fun applyChromePaddings() {
        val hPad = dp(if (isLandscape) 20 else 16)
        val topPad = dp(if (isLandscape) 10 else 40)
        val hudTop = dp(if (isLandscape) 8 else 24)
        val hudBottom = dp(if (isLandscape) 8 else 24)
        val barTop = insetTop + dp(if (isLandscape) 12 else 18)

        binding.topBar.setPadding(hPad + insetLeft, topPad, hPad + insetRight, dp(10))
        binding.bottomHud.setPadding(
            hPad + insetLeft, hudTop, hPad + insetRight, hudBottom + insetBottom
        )

        // Speed dot: centred on top in landscape, pushed below the camera cutout in portrait.
        (binding.viewSpeedDot.layoutParams as FrameLayout.LayoutParams).apply {
            topMargin = if (isLandscape) dp(8) else insetTop + dp(10)
        }

        val shelfBarPad = dp(if (isLandscape) 12 else 18)
        binding.shelfBar.setPadding(
            dp(12) + insetLeft, insetTop + shelfBarPad, dp(12) + insetRight, dp(8)
        )
        binding.folderDetailBar.setPadding(
            dp(12) + insetLeft, insetTop + shelfBarPad, dp(12) + insetRight, dp(8)
        )
        binding.batchBar.setPadding(
            hPad + insetLeft, barTop, hPad + insetRight, dp(8)
        )
        // RecyclerView 的 padding 只能在它「不在排布中」的时候改：弹出菜单 / 对话框会让
        // 窗口重新分发 insets，正好撞上列表还在 layout，就会在 RecyclerView 内部按下标
        // 找子 View 时闪退（点「＋」就崩的那次）。
        setListPadding(
            binding.rvBookshelf,
            dp(10),
            insetTop + dp(if (isLandscape) 72 else 82),
            dp(10),
            dp(36) + insetBottom
        )
        setListPadding(
            binding.rvFolderVideos,
            0,
            insetTop + dp(if (isLandscape) 70 else 80),
            0,
            dp(24) + insetBottom
        )

        val edge = (if (isLandscape) dp(10) else dp(14)) + insetRight
        (binding.actionRail.layoutParams as FrameLayout.LayoutParams).apply {
            marginEnd = edge
        }
    }

    /**
     * 给 RecyclerView 换 padding。
     *
     * 两件事必须防：
     * 1. 值没变就别设 —— 每次弹窗、每次 insets 抖动都 requestLayout 一次，列表会抖。
     * 2. 正在 layout 时不能设 —— RecyclerView 边排布边被改 padding，内部下标会错位，
     *    直接抛异常退出（「点＋闪退」就是这条）。这种情况推到下一帧再做。
     */
    private fun setListPadding(view: androidx.recyclerview.widget.RecyclerView,
                               left: Int, top: Int, right: Int, bottom: Int) {
        if (view.paddingLeft == left && view.paddingTop == top &&
            view.paddingRight == right && view.paddingBottom == bottom
        ) return
        if (view.isComputingLayout) {
            view.post { setListPadding(view, left, top, right, bottom) }
            return
        }
        view.setPadding(left, top, right, bottom)
    }

    private fun setupImmersiveWindow() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.statusBars())
    }

    // ---------- misc ----------

    private fun setupBackHandling() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    isPanelOpen -> closeDrawer()
                    shelfSelecting() -> {
                        shelfAdapter.exitSelection()
                        updateBatchBar()
                    }
                    folderDetailDir != null -> closeFolderDetail()
                    peekShelf -> resumeFromPeek()
                    playing() -> backToShelf()
                    activeCollectionId != null -> {
                        Tour.dismiss(binding.rootContainer)
                        activeCollectionId = null
                        loadShelf()
                    }
                    else -> {
                        // Exit, then immediately re-arm: leaving the callback disabled made
                        // every later back press close the app without warning.
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })
    }

    private fun showPermissionState() {
        binding.stateOverlay.visibility = View.VISIBLE
        binding.btnStateAction.visibility = View.VISIBLE
        binding.btnStateSwitch.visibility = View.GONE
        binding.tvStateTitle.text = getString(R.string.grant_permission_title)
        binding.tvStateDesc.text = getString(R.string.grant_permission_desc)
        binding.btnStateAction.text = getString(R.string.grant_permission_btn)
        binding.btnStateAction.setOnClickListener { requestStoragePermission() }
    }

    private fun showEmptyState(video: Boolean, shelf: Boolean = false) {
        binding.stateOverlay.visibility = View.VISIBLE
        binding.btnStateAction.visibility = View.VISIBLE
        if (shelf) {
            binding.tvStateTitle.text = getString(
                if (video) R.string.shelf_video_title else R.string.shelf_image_title
            )
            binding.tvStateDesc.text = getString(
                if (video) R.string.shelf_empty_video else R.string.shelf_empty_image
            )
            binding.btnStateAction.text = getString(R.string.shelf_add_folder)
            binding.btnStateAction.setOnClickListener { addFolderToShelf() }
            // 书架空着也要能换模式，不然「只能先有内容」这件事就很别扭。
            binding.btnStateSwitch.visibility = View.VISIBLE
            binding.btnStateSwitch.text = getString(
                if (video) R.string.mode_switch_to_image else R.string.mode_switch_to_video
            )
            binding.btnStateSwitch.setOnClickListener {
                setMode(if (video) MediaMode.IMAGE else MediaMode.VIDEO)
            }
        } else {
            binding.btnStateSwitch.visibility = View.GONE
            binding.tvStateTitle.text = currentDir.name.ifEmpty { getString(R.string.library) }
            binding.tvStateDesc.text = getString(
                if (video) R.string.empty_folder_hint else R.string.bookshelf_empty
            )
            binding.btnStateAction.text = getString(R.string.open_library)
            binding.btnStateAction.setOnClickListener { openDrawer() }
        }
    }

    private fun hideStateOverlay() {
        binding.stateOverlay.visibility = View.GONE
        binding.btnStateSwitch.visibility = View.GONE
    }

    private fun onStoragePermissionReady() {
        hideStateOverlay()
        loadedOnce = true
        loadCurrentFolder()
    }

    private fun hasStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                        data = Uri.parse("package:$packageName")
                    }
                )
            } catch (_: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                } catch (_: Exception) {
                    Toast.makeText(this, "请在系统设置中开启所有文件访问权限", Toast.LENGTH_LONG).show()
                }
            }
        } else {
            legacyPermLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}
