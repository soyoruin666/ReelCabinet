package com.localreel.player

import android.app.Activity
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.localreel.player.databinding.SheetTextInputBinding

/**
 * 统一输入面板：新建收纳夹、重命名都用它。
 *
 * 原来这两处是系统 AlertDialog 里塞一个裸 EditText —— 灰方块、按钮是系统样式，
 * 和书架那一套贴底圆角面板完全两个世界。现在和卡片菜单同壳：标题、说明、输入框、
 * 取消 / 确定，键盘自动弹出。
 */
class TextInputSheet private constructor(
    private val activity: Activity,
    private val config: Config
) {

    data class Config(
        val title: String,
        val subtitle: String? = null,
        val hint: String = "",
        val value: String = "",
        val confirmLabel: String? = null,
        val onConfirm: (String) -> Unit
    )

    private val binding = SheetTextInputBinding.inflate(LayoutInflater.from(activity))
    private val dialog = BottomSheetDialog(activity)

    private fun show() {
        binding.tvTextTitle.text = config.title
        binding.tvTextSub.text = config.subtitle.orEmpty()
        binding.tvTextSub.visibility =
            if (config.subtitle.isNullOrBlank()) View.GONE else View.VISIBLE
        binding.etTextInput.hint = config.hint
        binding.etTextInput.setText(config.value)
        binding.etTextInput.setSelection(binding.etTextInput.text?.length ?: 0)
        binding.btnTextOk.text = config.confirmLabel ?: activity.getString(R.string.sheet_ok)

        binding.btnTextCancel.setOnClickListener { dialog.dismiss() }
        binding.btnTextOk.setOnClickListener {
            dialog.dismiss()
            config.onConfirm(binding.etTextInput.text?.toString().orEmpty())
        }

        dialog.setContentView(binding.root)
        // 键盘弹起时把面板顶上去，输入框不会被挡住。
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.setOnShowListener {
            dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundColor(Color.TRANSPARENT)
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
            binding.etTextInput.requestFocus()
            WindowCompat.getInsetsController(dialog.window!!, binding.etTextInput)
                .show(WindowInsetsCompat.Type.ime())
        }
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.show()
    }

    companion object {
        fun show(
            activity: Activity,
            title: String,
            subtitle: String? = null,
            hint: String = "",
            value: String = "",
            confirmLabel: String? = null,
            onConfirm: (String) -> Unit
        ) {
            TextInputSheet(
                activity,
                Config(title, subtitle, hint, value, confirmLabel, onConfirm)
            ).show()
        }
    }
}
