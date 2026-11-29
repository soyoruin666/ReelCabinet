package com.localreel.player

import android.app.Activity
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.localreel.player.databinding.SheetScanProgressBinding

/**
 * 扫描进度面板。
 *
 * 以前是系统 AlertDialog 塞一个自绘竖条，和书架的面板两套长相；现在同壳：
 * 标题、范围、进度条、当前状态、取消。扫描期间不能下滑关闭，只能点「取消」。
 */
class ScanProgressSheet(private val activity: Activity) {

    private val binding = SheetScanProgressBinding.inflate(LayoutInflater.from(activity))
    private val dialog = BottomSheetDialog(activity).apply {
        setCancelable(false)
        setCanceledOnTouchOutside(false)
    }

    /** 用户点了「取消」：把 [scanCancelled] 置上，别直接关面板，让扫描自己收尾。 */
    var onCancel: (() -> Unit)? = null

    fun show(scope: String) {
        binding.tvScanScope.text = activity.getString(R.string.scan_progress_scope, scope)
        binding.tvScanStatus.text = activity.getString(R.string.scan_progress_start)
        binding.btnScanCancel.setOnClickListener { onCancel?.invoke() }

        dialog.setContentView(binding.root)
        dialog.setOnShowListener {
            dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundColor(Color.TRANSPARENT)
        }
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.show()
    }

    fun update(text: String) {
        binding.tvScanStatus.text = text
    }

    fun dismiss() {
        if (dialog.isShowing) dialog.dismiss()
    }
}
