package com.localreel.player

import android.app.Activity
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.animation.DecelerateInterpolator
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.localreel.player.databinding.ItemCoverMenuRowBinding
import com.localreel.player.databinding.SheetCoverMenuBinding

/**
 * 「更换封面」面板。
 *
 * 以前是一列六项的系统对话框：来源（收纳夹 / 相册）× 张数（多张 / 一张），
 * 再加一项「用图集封面」，每项后面还挂着「（选 6 张）」这种括号。要在六行里
 * 自己拼出「我要几张 × 从哪儿选」，很难一眼看懂。
 *
 * 现在只问两次，而且都在同一个面板里：
 *   第一层「要几张」——多张铺格子 / 一张铺满 / 恢复自动；
 *   第二层「从哪儿选」——图集封面 / 收纳夹里的图 / 手机相册。
 *
 * 切换时内容替换、逐行淡入，面板高度跟着内容走，视觉上就是原地翻了一页。
 */
class CoverMenuSheet private constructor(
    private val activity: Activity,
    private val config: Config
) {

    /** 要几张：多张铺格子，或者一张铺满整卡。 */
    enum class Fill { MULTI, SINGLE }

    /** 从哪儿选。 */
    enum class Source { SET_COVERS, SET_MEDIA, GALLERY }

    data class Config(
        /** 标题下面那行状态：几乘几、几个格子、现在几张。 */
        val subtitle: String,
        /** 这张卡最多能铺几张（用来写「挑几张」）。 */
        val slots: Int,
        /** 已经设过封面才显示「恢复自动」。 */
        val canReset: Boolean,
        /** 图集（文件夹）没有「里面每个图集各取一张」这个来源，少显示一行。 */
        val folderMode: Boolean,
        val onPick: (Fill, Source) -> Unit,
        val onReset: () -> Unit
    )

    private data class Row(
        val label: String,
        val sub: String?,
        val onClick: () -> Unit
    )

    private val binding = SheetCoverMenuBinding.inflate(LayoutInflater.from(activity))
    private val dialog = BottomSheetDialog(activity)
    private val inflater = LayoutInflater.from(activity)
    private val density = activity.resources.displayMetrics.density

    private var fill = Fill.MULTI
    /** 一行只认一次点击：切换页面时重置。 */
    private var clicked = false

    private fun show() {
        binding.tvCoverSheetTitle.setText(R.string.cover_sheet_title)
        binding.tvCoverSheetSub.text = config.subtitle
        renderPrimary()

        dialog.setContentView(binding.root)
        dialog.setOnShowListener {
            dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundColor(Color.TRANSPARENT)
        }
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.show()
    }

    // ---------- 第一层：要几张 ----------

    private fun renderPrimary() {
        val rows = mutableListOf(
            Row(
                activity.getString(R.string.cover_sheet_multi),
                activity.getString(R.string.cover_sheet_multi_sub, config.slots)
            ) {
                fill = Fill.MULTI
                renderSources()
            },
            Row(
                activity.getString(R.string.cover_sheet_single),
                activity.getString(R.string.cover_sheet_single_sub)
            ) {
                fill = Fill.SINGLE
                renderSources()
            }
        )
        if (config.canReset) {
            rows += Row(
                activity.getString(R.string.cover_sheet_reset),
                activity.getString(R.string.cover_sheet_reset_sub)
            ) {
                dialog.dismiss()
                config.onReset()
            }
        }
        binding.tvCoverSheetSub.text = config.subtitle
        render(rows, activity.getString(R.string.shelf_menu_cancel)) { dialog.dismiss() }
    }

    // ---------- 第二层：从哪儿选 ----------

    private fun renderSources() {
        val single = fill == Fill.SINGLE
        binding.tvCoverSheetSub.text = if (single) {
            activity.getString(R.string.cover_sheet_source_single_sub)
        } else {
            activity.getString(R.string.cover_sheet_source_multi_sub, config.slots)
        }
        val rows = mutableListOf<Row>()
        if (!config.folderMode) {
            rows += Row(
                activity.getString(R.string.cover_sheet_src_covers),
                activity.getString(R.string.cover_sheet_src_covers_sub)
            ) { pick(Source.SET_COVERS) }
        }
        rows += Row(
            activity.getString(
                if (config.folderMode) R.string.cover_sheet_src_folder_media
                else R.string.cover_sheet_src_media
            ),
            activity.getString(
                if (config.folderMode) R.string.cover_sheet_src_folder_media_sub
                else R.string.cover_sheet_src_media_sub
            )
        ) { pick(Source.SET_MEDIA) }
        rows += Row(
            activity.getString(R.string.cover_sheet_src_gallery),
            activity.getString(R.string.cover_sheet_src_gallery_sub)
        ) { pick(Source.GALLERY) }
        render(rows, activity.getString(R.string.cover_sheet_back)) { renderPrimary() }
    }

    private fun pick(source: Source) {
        val picked = fill
        dialog.dismiss()
        config.onPick(picked, source)
    }

    // ---------- 渲染 ----------

    private fun render(rows: List<Row>, backLabel: String, backAction: () -> Unit) {
        clicked = false
        binding.llCoverRows.removeAllViews()
        rows.forEachIndexed { index, item ->
            val row = ItemCoverMenuRowBinding.inflate(inflater, binding.llCoverRows, false)
            row.tvRowLabel.text = item.label
            if (item.sub.isNullOrBlank()) {
                row.tvRowSub.visibility = View.GONE
            } else {
                row.tvRowSub.text = item.sub
            }
            row.rowRoot.setOnClickListener {
                if (clicked) return@setOnClickListener
                clicked = true
                item.onClick()
            }
            // 逐行淡入 + 上移 8dp：换页时不会「啪」地一下整块跳出来。
            row.root.alpha = 0f
            row.root.translationY = 8f * density
            row.root.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(index * 32L)
                .setDuration(150L)
                .setInterpolator(DecelerateInterpolator())
                .start()
            binding.llCoverRows.addView(row.root)
        }
        binding.btnCoverBack.text = backLabel
        binding.btnCoverBack.setOnClickListener { backAction() }
    }

    companion object {
        fun show(
            activity: Activity,
            subtitle: String,
            slots: Int,
            canReset: Boolean,
            folderMode: Boolean = false,
            onPick: (Fill, Source) -> Unit,
            onReset: () -> Unit
        ) {
            CoverMenuSheet(
                activity,
                Config(subtitle, slots, canReset, folderMode, onPick, onReset)
            ).show()
        }
    }
}
