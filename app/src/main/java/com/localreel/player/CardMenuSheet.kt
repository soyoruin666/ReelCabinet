package com.localreel.player

import android.app.Activity
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.localreel.player.databinding.ItemCardMenuRowBinding
import com.localreel.player.databinding.SheetCardMenuBinding

/**
 * 卡片「⋮」的操作面板。
 *
 * 原来是系统 AlertDialog 的 item 列表：一块方块灰底、条目挤在一起、后面还压着书架。
 * 换成贴底的圆角面板：上面写着卡片名和当前状态（几个文件夹 / 几乘几 / 几张封面），
 * 下面一行一个动作，危险动作单独标红，误触面积按 52dp 走。
 */
class CardMenuSheet private constructor(
    private val activity: Activity,
    private val config: Config
) {

    data class Item(
        val label: String,
        val danger: Boolean = false,
        /** 第二行小字：用来解释「这个选项到底会做什么」，没有就只显示一行。 */
        val hint: String? = null,
        val onPick: () -> Unit
    )

    data class Config(
        val title: String,
        val subtitle: String? = null,
        val items: List<Item>
    )

    private val binding = SheetCardMenuBinding.inflate(LayoutInflater.from(activity))
    private val dialog = BottomSheetDialog(activity)

    private fun show() {
        binding.tvSheetCardTitle.text = config.title
        binding.tvSheetCardSub.text = config.subtitle.orEmpty()
        binding.tvSheetCardSub.visibility =
            if (config.subtitle.isNullOrBlank()) View.GONE else View.VISIBLE
        binding.btnSheetMenuCancel.setOnClickListener { dialog.dismiss() }

        val inflater = LayoutInflater.from(activity)
        config.items.forEach { item ->
            val row = ItemCardMenuRowBinding.inflate(inflater, binding.llCardMenuRows, false)
            row.tvRowLabel.text = item.label
            val hint = item.hint
            row.tvRowHint.text = hint.orEmpty()
            row.tvRowHint.visibility = if (hint.isNullOrBlank()) View.GONE else View.VISIBLE
            if (item.danger) {
                row.tvRowLabel.setTextColor(
                    activity.getColor(R.color.accent_red)
                )
                row.tvRowChevron.visibility = View.GONE
            }
            row.rowRoot.setOnClickListener {
                dialog.dismiss()
                item.onPick()
            }
            binding.llCardMenuRows.addView(row.root)
        }

        dialog.setContentView(binding.root)
        dialog.setOnShowListener {
            dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundColor(Color.TRANSPARENT)
        }
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.show()
    }

    companion object {
        fun show(
            activity: Activity,
            title: String,
            subtitle: String?,
            items: List<Item>
        ) {
            CardMenuSheet(activity, Config(title, subtitle, items)).show()
        }
    }
}
