package com.localreel.player

import android.app.Activity
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.localreel.player.databinding.SheetConfirmBinding

/**
 * 统一确认面板：删除收纳夹、移除卡片、清除未收纳都走它。
 *
 * 系统 AlertDialog 在这里显得特别突兀（灰底方块 + 系统按钮），换成和卡片菜单同壳的
 * 贴底面板：标题一句话、说明一行、右下角「取消 / 确定」，确定按钮用强调色。
 */
class ConfirmSheet private constructor(
    private val activity: Activity,
    private val config: Config
) {

    data class Config(
        val title: String,
        val message: String? = null,
        val confirmLabel: String? = null,
        val onConfirm: () -> Unit
    )

    private val binding = SheetConfirmBinding.inflate(LayoutInflater.from(activity))
    private val dialog = BottomSheetDialog(activity)

    private fun show() {
        binding.tvConfirmTitle.text = config.title
        binding.tvConfirmMessage.text = config.message.orEmpty()
        binding.tvConfirmMessage.visibility =
            if (config.message.isNullOrBlank()) View.GONE else View.VISIBLE
        binding.btnConfirmOk.text = config.confirmLabel ?: activity.getString(R.string.sheet_ok)

        binding.btnConfirmCancel.setOnClickListener { dialog.dismiss() }
        binding.btnConfirmOk.setOnClickListener {
            dialog.dismiss()
            config.onConfirm()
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
            message: String? = null,
            confirmLabel: String? = null,
            onConfirm: () -> Unit
        ) {
            ConfirmSheet(activity, Config(title, message, confirmLabel, onConfirm)).show()
        }
    }
}
