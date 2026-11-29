package com.localreel.player

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.localreel.player.databinding.ActivityCoverCropBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * 封面裁切：把选好的几张封面按卡片真实的「几乘几」铺出来，逐格调整取景。
 *
 * 只改参数、不动文件，所以随时能重来，也不会裁一次糊一次。
 */
class CoverCropActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCoverCropBinding
    private lateinit var store: ShelfStore
    private var coverKeyValue: String = ""
    private var video = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCoverCropBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // targetSdk 35 强制 edge-to-edge：不自己让出状态栏，顶栏的「返回 / 完成」会钻到
        // 状态栏和挖孔下面（真机上就是「最上方和任务栏冲突」）。
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(binding.cropRoot) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        coverKeyValue = intent.getStringExtra(EXTRA_ID).orEmpty()
        video = intent.getBooleanExtra(EXTRA_VIDEO, false)
        store = ShelfStore(this, if (video) MediaMode.VIDEO else MediaMode.IMAGE)

        // 收纳夹用 id，图集用路径，同一个入口。
        val target = store.loadOrSeed { emptyList() }.firstOrNull { it.coverKey == coverKeyValue }
        if (target == null) {
            finish()
            return
        }

        // 封面网格可能和卡片格数不一样（2×2 卡铺 2 列 3 行），裁切页按封面网格切。
        val (gridCols, gridRows) = target.coverGridSize
        binding.cropBoard.columns = gridCols
        binding.cropBoard.rows = gridRows
        binding.cropBoard.cellAspect = cellAspect(target)
        binding.cropBoard.onSelectionChanged = { updateInfo() }
        binding.cropBoard.onEdited = { updateInfo() }

        binding.btnCropCancel.setOnClickListener { finish() }
        binding.btnCropDone.setOnClickListener { saveAndFinish() }
        binding.btnCropFit.setOnClickListener { toggleFit() }
        binding.btnCropApplyAll.setOnClickListener { applyToAll() }
        binding.btnCropReset.setOnClickListener { resetCurrent() }

        loadItems(target)
    }

    /**
     * 书架上一格的宽高比。
     *
     * 卡片 = 格宽 × spanW，再扣掉两边各 4dp 的边距，底下还有约 26dp 的名称条；
     * 剩下的部分按 spanW × spanH 均分就是每一格。这个值和书架渲染用的是同一套算式。
     */
    private fun cellAspect(c: ShelfNode): Float {
        val d = resources.displayMetrics
        val shelfColumns = 3 // 书架只做竖屏，固定 3 列
        val cellW = (d.widthPixels - 20f * d.density) / shelfColumns
        val cellH = 124f * d.density
        val (cols, rows) = c.coverGridSize
        val cardW = cellW * c.coverSpanW - 8f * d.density
        val cardH = cellH * c.coverSpanH - 8f * d.density
        val coverH = cardH - 26f * d.density
        val perCellW = cardW / cols
        val perCellH = coverH / rows
        if (perCellW <= 0f || perCellH <= 0f) return 1f
        return (perCellW / perCellH).coerceIn(0.3f, 3.5f)
    }

    private fun loadItems(c: ShelfNode) {
        binding.cropLoading.visibility = View.VISIBLE
        binding.tvCropInfo.text = getString(R.string.cover_crop_loading)
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                c.coverPaths.mapIndexedNotNull { index, path ->
                    val file = File(path)
                    if (!file.isFile) return@mapIndexedNotNull null
                    val bitmap = decode(file) ?: return@mapIndexedNotNull null
                    CropBoardView.Item(file, bitmap, index).apply {
                        set(c.coverSpecs.getOrNull(index) ?: CropSpec.DEFAULT)
                    }
                }
            }
            binding.cropLoading.visibility = View.GONE
            if (items.isEmpty()) {
                binding.tvCropInfo.text = getString(R.string.cover_crop_empty)
                binding.btnCropDone.isEnabled = false
                return@launch
            }
            binding.cropBoard.submit(items)
            updateInfo()
        }
    }

    private fun decode(file: File): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SOURCE_SIDE) {
                sample *= 2
            }
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                // 只是预览，565 省一半内存；保存的是参数不是这张位图，不影响成品清晰度。
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeFile(file.absolutePath, options)
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun updateInfo() {
        val item = binding.cropBoard.current()
        if (item == null) {
            binding.tvCropInfo.text = ""
            return
        }
        val label = if (item.fit) {
            getString(R.string.cover_crop_fit_label)
        } else {
            String.format(Locale.US, "%.1f×", item.zoom)
        }
        binding.tvCropInfo.text = if (binding.cropBoard.count() <= 1) {
            // 单图铺满整张卡，写「第 1/1 张」没意义，直接说明它铺满。
            getString(R.string.cover_crop_single, label)
        } else {
            getString(
                R.string.cover_crop_info,
                binding.cropBoard.selected + 1,
                binding.cropBoard.count(),
                label
            )
        }
        // 按钮写的是「点了会变成什么」，不是当前状态。
        binding.btnCropFit.text = getString(
            if (item.fit) R.string.cover_crop_cover else R.string.cover_crop_fit
        )
    }

    private fun toggleFit() {
        val item = binding.cropBoard.current() ?: return
        val rect = cellRectOf(binding.cropBoard.selected)
        item.fit = !item.fit
        if (item.fit) {
            item.zoom = 1f
            item.fx = 0.5f
            item.fy = 0.5f
        } else if (rect != null) {
            // 从黑边切回裁切：从「刚好铺满、居中」开始，而不是沿用黑边前的放大倍数。
            item.zoom = 1f
            item.fx = 0.5f
            item.fy = 0.5f
            val fixed = CoverCropMath.normalized(
                item.spec(), item.bitmap.width, item.bitmap.height,
                rect.first, rect.second
            )
            item.fx = fixed.fx
            item.fy = fixed.fy
            item.zoom = fixed.zoom
        }
        binding.cropBoard.invalidate()
        updateInfo()
    }

    private fun applyToAll() {
        val item = binding.cropBoard.current() ?: return
        if (binding.cropBoard.count() <= 1) {
            Toast.makeText(this, R.string.cover_crop_only_one, Toast.LENGTH_SHORT).show()
            return
        }
        val spec = item.spec()
        binding.cropBoard.applyToAll(spec)
        Toast.makeText(
            this,
            getString(R.string.cover_crop_applied, binding.cropBoard.count()),
            Toast.LENGTH_SHORT
        ).show()
        updateInfo()
    }

    private fun resetCurrent() {
        binding.cropBoard.current()?.set(CropSpec.DEFAULT)
        binding.cropBoard.invalidate()
        updateInfo()
        Toast.makeText(this, R.string.cover_crop_reset_done, Toast.LENGTH_SHORT).show()
    }

    /** 当前格子的像素尺寸，用来把取景夹回合法范围。 */
    private fun cellRectOf(index: Int): Pair<Float, Float>? {
        // 直接问画板要真实矩形：只有一张图时那是整张卡，不是 1/(spanW×spanH)。
        binding.cropBoard.cellRect(index)?.let { return it.width() to it.height() }

        // 还没 layout 完（刚进页面时可能发生），按同一套规则现算一份。
        val w = binding.cropBoard.width.toFloat()
        val h = binding.cropBoard.height.toFloat()
        if (w <= 0f || h <= 0f) return null
        val gap = if (binding.cropBoard.count() > 1) 1.5f * resources.displayMetrics.density else 0f
        val rect = CoverCropMath.layoutRects(
            binding.cropBoard.count(),
            binding.cropBoard.columns,
            binding.cropBoard.rows,
            w, h, gap
        ).getOrNull(index) ?: return null
        return rect.width() to rect.height()
    }

    private fun saveAndFinish() {
        val id = coverKeyValue
        val board = binding.cropBoard
        if (board.count() == 0) {
            finish()
            return
        }
        val nodes = store.loadOrSeed { emptyList() }
        val target = nodes.firstOrNull { it.coverKey == id }
        if (target == null) {
            finish()
            return
        }
        // 按 sourceIndex 写回：中间有文件丢失也不会让参数整体错位。
        val next = target.coverSpecs.toMutableList()
        while (next.size < target.coverPaths.size) next.add(CropSpec.DEFAULT)
        for (i in 0 until board.count()) {
            val item = board.itemAt(i) ?: continue
            if (item.sourceIndex in next.indices) next[item.sourceIndex] = item.spec()
        }
        target.coverSpecs.clear()
        target.coverSpecs.addAll(next)
        store.save(nodes)

        setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_ID, id))
        finish()
    }

    companion object {
        private const val EXTRA_ID = "collection_id"
        private const val EXTRA_VIDEO = "video"

        /**
         * 预览用的解码上限。封面源文件是 1280px，这里降到 640：
         * 9 张全解 1280 要 30MB 左右，而预览格子本身只有 300 多像素，640 足够看清取景。
         */
        private const val MAX_SOURCE_SIDE = 640

        fun intent(context: Context, collectionId: String, video: Boolean): Intent =
            Intent(context, CoverCropActivity::class.java)
                .putExtra(EXTRA_ID, collectionId)
                .putExtra(EXTRA_VIDEO, video)
    }
}
