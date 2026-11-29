package com.localreel.player

import android.app.Activity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.localreel.player.databinding.ItemCoverCellBinding
import com.localreel.player.databinding.SheetCoverPickBinding
import java.io.File

/**
 * 挑收纳夹封面：收纳夹是 2×3 就选 6 张，选中的先后顺序就是铺进格子的顺序。
 *
 * 候选图来自收纳夹自己的文件夹；想去相册挑也行（左下角那个按钮）。
 * 封面在卡片上有几格就最多能选几张，多点的会被挡下来，免得到时候有一格空着。
 */
class CoverPickerSheet private constructor(
    private val activity: Activity,
    private val title: String,
    private val slots: Int,
    private val candidates: List<File>,
    private val video: Boolean,
    preselected: Set<String>,
    private val onGallery: () -> Unit,
    private val onConfirm: (List<File>) -> Unit
) {

    private val binding = SheetCoverPickBinding.inflate(LayoutInflater.from(activity))
    private val dialog = BottomSheetDialog(activity)
    private val selected = mutableListOf<File>().apply {
        // 已经设过的封面如果就在候选里，直接按顺序勾上。
        candidates.filter { it.absolutePath in preselected }.take(slots).forEach { add(it) }
    }
    private val adapter = CellAdapter()

    private fun show() {
        binding.tvCoverTitle.text = title
        binding.tvCoverSub.text = activity.getString(
            R.string.shelf_cover_pick_sub, slots
        )
        binding.rvCoverPick.layoutManager = GridLayoutManager(activity, SPAN)
        binding.rvCoverPick.adapter = adapter
        binding.rvCoverPick.itemAnimator = null
        adapter.submit(candidates)
        binding.tvCoverEmpty.visibility = if (candidates.isEmpty()) View.VISIBLE else View.GONE
        binding.rvCoverPick.visibility = if (candidates.isEmpty()) View.GONE else View.VISIBLE

        binding.btnCoverGallery.setOnClickListener {
            dialog.dismiss()
            onGallery.invoke()
        }
        binding.btnCoverConfirm.setOnClickListener {
            if (selected.isNotEmpty()) {
                val picked = selected.toList()
                dialog.dismiss()
                onConfirm(picked)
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

    private fun toggle(file: File) {
        if (selected.remove(file)) {
            adapter.notifyDataSetChanged()
            updateConfirm()
            return
        }
        if (selected.size >= slots) {
            android.widget.Toast.makeText(
                activity,
                activity.getString(R.string.shelf_cover_full, slots),
                android.widget.Toast.LENGTH_SHORT
            ).show()
            return
        }
        selected.add(file)
        adapter.notifyDataSetChanged()
        updateConfirm()
    }

    private fun updateConfirm() {
        binding.btnCoverConfirm.text = activity.getString(
            R.string.shelf_cover_confirm, selected.size, slots
        )
        binding.btnCoverConfirm.alpha = if (selected.isEmpty()) 0.4f else 1f
        binding.btnCoverConfirm.isEnabled = selected.isNotEmpty()
    }

    private inner class CellAdapter : RecyclerView.Adapter<CellAdapter.Holder>() {

        private val items = mutableListOf<File>()

        fun submit(list: List<File>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        inner class Holder(val binding: ItemCoverCellBinding) :
            RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val holder = Holder(ItemCoverCellBinding.inflate(
                LayoutInflater.from(parent.context), parent, false
            ))
            // 方形格子：三列铺满，屏幕宽度换算成像素后再减掉面板的左右内边距。
            val metrics = parent.resources.displayMetrics
            val side = ((metrics.widthPixels - (20 * metrics.density)) / SPAN).toInt()
                .coerceAtLeast(1)
            holder.itemView.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, side
            )
            return holder
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val file = items[position]
            val b = holder.binding
            val density = holder.itemView.resources.displayMetrics.density
            val side = ((holder.itemView.resources.displayMetrics.widthPixels -
                (20 * density)) / SPAN).toInt().coerceAtLeast(1)
            // 候选里可能混着两种：视频模式下也可能有一张「从相册选的 jpg」当封面，
            // 只按模式选加载器会让那张图变成空格子，所以按文件本身判断。
            if (video && VideoScanner.isSupportedVideo(file)) {
                ThumbnailLoader.loadVideo(holder.itemView.context, b.ivCoverCell, file, side, side)
            } else {
                ThumbnailLoader.loadImage(holder.itemView.context, b.ivCoverCell, file, side, side)
            }

            val order = selected.indexOf(file)
            if (order >= 0) {
                b.tvCoverOrder.visibility = View.VISIBLE
                b.tvCoverOrder.text = (order + 1).toString()
                b.tvCoverOrder.setBackgroundResource(R.drawable.bg_check_circle_on)
                b.coverCellRoot.alpha = 1f
            } else {
                b.tvCoverOrder.visibility = View.GONE
                b.coverCellRoot.alpha = if (selected.size >= slots) 0.5f else 1f
            }
            b.coverCellRoot.setOnClickListener { toggle(file) }
        }

        override fun getItemCount(): Int = items.size
    }

    companion object {
        private const val SPAN = 3

        fun show(
            activity: Activity,
            title: String,
            slots: Int,
            candidates: List<File>,
            video: Boolean = false,
            preselected: Set<String> = emptySet(),
            onGallery: () -> Unit,
            onConfirm: (List<File>) -> Unit
        ) {
            CoverPickerSheet(
                activity, title, slots, candidates, video, preselected, onGallery, onConfirm
            ).show()
        }
    }
}
