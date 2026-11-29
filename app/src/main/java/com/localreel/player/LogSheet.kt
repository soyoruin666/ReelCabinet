package com.localreel.player

import android.app.Activity
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.localreel.player.databinding.SheetLogBinding

/** 日志面板：等宽字滚动显示，底部「复制 / 知道了」。 */
class LogSheet(private val activity: Activity) {

    private val binding = SheetLogBinding.inflate(LayoutInflater.from(activity))
    private val dialog = BottomSheetDialog(activity)

    var onCopy: (() -> Unit)? = null
    var onClose: (() -> Unit)? = null

    fun show(title: String, subtitle: String?, text: String) {
        binding.tvLogTitle.text = title
        binding.tvLogSub.text = subtitle.orEmpty()
        binding.tvLogSub.visibility = if (subtitle.isNullOrBlank()) View.GONE else View.VISIBLE
        binding.tvLogBody.text = text

        binding.btnLogCopy.setOnClickListener { onCopy?.invoke() }
        binding.btnLogClose.setOnClickListener {
            dialog.dismiss()
            onClose?.invoke()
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
}
