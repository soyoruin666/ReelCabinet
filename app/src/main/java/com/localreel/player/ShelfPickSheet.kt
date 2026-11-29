package com.localreel.player

import android.app.Activity
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.localreel.player.databinding.ItemShelfPickCellBinding
import com.localreel.player.databinding.SheetShelfPickBinding
import java.io.File
import kotlin.math.ceil

/** 面板里的一格：一个书架上的图集（或一个收纳夹）。 */
data class PickEntry(
    val key: String,
    val name: String,
    val meta: String,
    val cover: File? = null,
    val video: Boolean = false
)

/**
 * 底部选择面板，书架里所有「挑东西」的入口都用它：
 *
 * - 书架「＋」→ 选图集加进收纳夹
 * - 收纳夹「＋」→ 同上
 * - 批量「移入」→ 选目标收纳夹（单选）
 *
 * 列表换成和书架一样的格子：三列、封面在上、名字在下，扫一眼就能认出来，
 * 比原来一行一行带缩略图的列表快得多；选中就是描一圈强调色 + 右上角打勾。
 */
class ShelfPickSheet private constructor(
    private val activity: Activity,
    private val config: Config
) {

    data class Config(
        val title: String,
        val subtitle: String? = null,
        val entries: List<PickEntry> = emptyList(),
        val preselected: Set<String> = emptySet(),
        val single: Boolean = false,
        val columns: Int = 3,
        val confirmLabel: (Int) -> String = { "确定" },
        val extraLabel: String? = null,
        val emptyText: String? = null,
        val onExtra: (() -> Unit)? = null,
        val onConfirm: (List<String>) -> Unit
    )

    private val binding = SheetShelfPickBinding.inflate(LayoutInflater.from(activity))
    private val dialog = BottomSheetDialog(activity)
    private val selected = linkedSetOf<String>().apply { addAll(config.preselected) }

    /** 一格封面的高度：按列宽算，换手机、换横屏都跟着变。 */
    private val thumbHeight: Int by lazy {
        val metrics = activity.resources.displayMetrics
        val gap = (18 * metrics.density).toInt()
        val cell = (metrics.widthPixels - gap) / config.columns.coerceAtLeast(1)
        (cell * 1.18f).toInt()
    }

    private val adapter = PickAdapter()

    private fun show() {
        binding.tvSheetTitle.text = config.title
        binding.tvSheetSub.text = config.subtitle.orEmpty()
        binding.tvSheetSub.visibility = if (config.subtitle.isNullOrBlank()) View.GONE else View.VISIBLE
        binding.tvSheetEmpty.text = config.emptyText ?: activity.getString(R.string.shelf_pick_none_match)

        binding.rvSheetPick.layoutManager = GridLayoutManager(activity, config.columns.coerceAtLeast(1))
        binding.rvSheetPick.adapter = adapter
        binding.rvSheetPick.itemAnimator = null
        adapter.submit(config.entries)
        resizeGrid(config.entries.size)

        binding.etSheetSearch.visibility =
            if (config.entries.size >= 6) View.VISIBLE else View.GONE
        binding.etSheetSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val query = s?.toString()?.trim().orEmpty()
                val filtered = if (query.isEmpty()) config.entries
                else config.entries.filter {
                    it.name.contains(query, ignoreCase = true) ||
                        it.meta.contains(query, ignoreCase = true)
                }
                adapter.submit(filtered)
                resizeGrid(filtered.size)
            }
        })

        val extra = config.extraLabel
        if (extra != null && config.onExtra != null) {
            binding.btnSheetExtra.visibility = View.VISIBLE
            binding.btnSheetExtra.text = extra
            binding.btnSheetExtra.setOnClickListener {
                dialog.dismiss()
                config.onExtra.invoke()
            }
        }

        binding.btnSheetConfirm.visibility = if (config.single) View.GONE else View.VISIBLE
        binding.btnSheetConfirm.setOnClickListener {
            val picked = config.entries.filter { it.key in selected }.map { it.key }
            if (picked.isNotEmpty()) {
                dialog.dismiss()
                config.onConfirm(picked)
            }
        }
        updateConfirm()

        dialog.setContentView(binding.root)
        dialog.setOnShowListener {
            dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        }
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.show()
    }

    /** 高度跟格子数走：两三行不要留一大片空白，很多行时封顶半屏多。 */
    private fun resizeGrid(count: Int) {
        val metrics = activity.resources.displayMetrics
        val cols = config.columns.coerceAtLeast(1)
        val rows = ceil(count.toFloat() / cols).toInt().coerceAtLeast(1)
        val cell = thumbHeight + (38 * metrics.density).toInt()
        val cap = (metrics.heightPixels * 0.62f).toInt()
        val height = (cell * rows + (8 * metrics.density).toInt())
            .coerceAtMost(cap)
            .coerceAtLeast(cell * minOf(rows, 2))
        binding.rvSheetPick.layoutParams = binding.rvSheetPick.layoutParams.apply {
            this.height = height
        }
        binding.tvSheetEmpty.visibility = if (count == 0) View.VISIBLE else View.GONE
        binding.rvSheetPick.visibility = if (count == 0) View.GONE else View.VISIBLE
    }

    private fun updateConfirm() {
        if (config.single) return
        val count = selected.size
        binding.btnSheetConfirm.text = config.confirmLabel(count)
        binding.btnSheetConfirm.alpha = if (count > 0) 1f else 0.4f
        binding.btnSheetConfirm.isEnabled = count > 0
    }

    private inner class PickAdapter : RecyclerView.Adapter<PickAdapter.Holder>() {

        private val items = mutableListOf<PickEntry>()

        fun submit(list: List<PickEntry>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        inner class Holder(val binding: ItemShelfPickCellBinding) :
            RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(ItemShelfPickCellBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val entry = items[position]
            val b = holder.binding
            val context = holder.itemView.context
            val density = context.resources.displayMetrics.density

            // 封面高度按列宽算好，三列 / 横屏六列都不变形。
            b.pickThumbBox.layoutParams = b.pickThumbBox.layoutParams.apply {
                height = thumbHeight
            }
            b.tvPickName.text = entry.name
            b.tvPickMeta.text = entry.meta

            val cover = entry.cover
            if (cover != null) {
                if (entry.video && VideoScanner.isSupportedVideo(cover)) {
                    ThumbnailLoader.loadVideo(
                        context, b.ivPickThumb, cover,
                        (thumbHeight * 0.8f).toInt(), thumbHeight
                    )
                } else {
                    ThumbnailLoader.loadImage(
                        context, b.ivPickThumb, cover,
                        (thumbHeight * 0.8f).toInt(), thumbHeight
                    )
                }
            } else {
                ThumbnailLoader.forget(b.ivPickThumb)
            }

            val picked = entry.key in selected
            b.pickCellCard.setBackgroundResource(
                if (picked) R.drawable.bg_pick_cell_on else R.drawable.bg_row_card
            )
            b.vPickDim.visibility = if (picked) View.VISIBLE else View.GONE
            b.tvPickCheck.text = if (picked) "✓" else ""
            b.tvPickCheck.visibility =
                if (config.single || !picked) View.GONE else View.VISIBLE

            b.pickCell.setOnClickListener {
                if (config.single) {
                    dialog.dismiss()
                    config.onConfirm(listOf(entry.key))
                } else {
                    if (!selected.add(entry.key)) selected.remove(entry.key)
                    notifyItemChanged(position)
                    updateConfirm()
                }
            }
        }

        override fun getItemCount(): Int = items.size
    }

    companion object {
        /** 选图集（多选）：用于「加入收纳夹」，列数跟书架走。 */
        fun pickFolders(
            activity: Activity,
            title: String,
            subtitle: String?,
            entries: List<PickEntry>,
            columns: Int = 3,
            preselected: Set<String> = emptySet(),
            confirmLabel: (Int) -> String,
            extraLabel: String? = null,
            emptyText: String? = null,
            onExtra: (() -> Unit)? = null,
            onConfirm: (List<String>) -> Unit
        ) {
            ShelfPickSheet(
                activity,
                Config(
                    title = title,
                    subtitle = subtitle,
                    entries = entries,
                    preselected = preselected,
                    columns = columns,
                    confirmLabel = confirmLabel,
                    extraLabel = extraLabel,
                    emptyText = emptyText,
                    onExtra = onExtra,
                    onConfirm = onConfirm
                )
            ).show()
        }

        /** 选一个收纳夹（单选）。 */
        fun pickCollection(
            activity: Activity,
            title: String,
            subtitle: String?,
            entries: List<PickEntry>,
            columns: Int = 3,
            extraLabel: String? = null,
            emptyText: String? = null,
            onExtra: (() -> Unit)? = null,
            onConfirm: (String) -> Unit
        ) {
            ShelfPickSheet(
                activity,
                Config(
                    title = title,
                    subtitle = subtitle,
                    entries = entries,
                    single = true,
                    columns = columns,
                    extraLabel = extraLabel,
                    emptyText = emptyText,
                    onExtra = onExtra,
                    onConfirm = { picked -> picked.firstOrNull()?.let(onConfirm) }
                )
            ).show()
        }
    }
}
