package com.localreel.player

import android.app.Activity
import android.graphics.Color
import android.os.Environment
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.localreel.player.databinding.ItemFolderRowBinding
import com.localreel.player.databinding.SheetFolderPickerBinding
import java.io.File

/**
 * 选文件夹：书架「＋ → 导入新文件夹」用。
 *
 * 以前是 MaterialAlertDialog 里套一整个自定义布局（自带标题、两个系统 CheckBox、
 * 340dp 列表、「播放此目录」按钮），和书架其它面板完全不像一套。现在改成同一个
 * 贴底面板：标题 + 当前路径 + 胶囊开关 + 目录列表 + 「取消 / 用这个文件夹」。
 */
class FolderPickerSheet(
    private val activity: Activity,
    initialDir: File,
    private var includeSubfolders: Boolean,
    private var showHidden: Boolean,
    private val video: Boolean,
    private val onFolderSelected: (dir: File, includeSubfolders: Boolean, showHidden: Boolean) -> Unit
) {

    private val binding = SheetFolderPickerBinding.inflate(LayoutInflater.from(activity))
    private val dialog = BottomSheetDialog(activity)
    private val rootStorage: File = Environment.getExternalStorageDirectory()

    private var currentDir: File =
        if (initialDir.exists() && initialDir.isDirectory) initialDir else rootStorage

    private val adapter = FolderListAdapter(video) { clickedDir ->
        currentDir = clickedDir
        refresh()
    }

    fun show() {
        // 列表高度跟着屏幕走：小屏别顶到状态栏，大屏也别只露三四行。
        val metrics = activity.resources.displayMetrics
        val listHeight = (metrics.heightPixels * 0.42f).toInt()
            .coerceIn((160 * metrics.density).toInt(), (380 * metrics.density).toInt())
        binding.rvPickerFolders.layoutParams = binding.rvPickerFolders.layoutParams.apply {
            height = listHeight
        }

        binding.cbPickerRecursive.isChecked = includeSubfolders
        binding.cbPickerHidden.isChecked = showHidden

        binding.rvPickerFolders.layoutManager = LinearLayoutManager(activity)
        binding.rvPickerFolders.adapter = adapter
        binding.rvPickerFolders.itemAnimator = null

        binding.cbPickerHidden.setOnCheckedChangeListener { _, checked ->
            showHidden = checked
            refresh()
        }
        binding.cbPickerRecursive.setOnCheckedChangeListener { _, checked ->
            includeSubfolders = checked
        }
        binding.btnPickerUp.setOnClickListener {
            currentDir.parentFile?.let { parent ->
                currentDir = parent
                refresh()
            }
        }
        binding.btnPickerCancel.setOnClickListener { dialog.dismiss() }
        binding.btnPickerConfirm.setOnClickListener {
            dialog.dismiss()
            onFolderSelected(currentDir, includeSubfolders, showHidden)
        }

        refresh()

        dialog.setContentView(binding.root)
        dialog.setOnShowListener {
            dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundColor(Color.TRANSPARENT)
        }
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.show()
    }

    private fun refresh() {
        binding.tvPickerPath.text = currentDir.absolutePath
        val canGoUp = currentDir.parentFile != null && currentDir.absolutePath != "/"
        binding.btnPickerUp.alpha = if (canGoUp) 1f else 0.35f
        binding.btnPickerUp.isEnabled = canGoUp

        val dirs = (currentDir.listFiles() ?: emptyArray())
            .filter { it.isDirectory && (showHidden || !it.name.startsWith(".")) }
            .sortedWith(
                compareByDescending<File> { it.name.startsWith(".") }
                    .thenBy { it.name.lowercase() }
            )
        adapter.submit(dirs)
        binding.tvPickerEmpty.visibility = if (dirs.isEmpty()) View.VISIBLE else View.GONE
        binding.rvPickerFolders.visibility = if (dirs.isEmpty()) View.GONE else View.VISIBLE
    }

    private class FolderListAdapter(
        private val video: Boolean,
        private val onClick: (File) -> Unit
    ) : RecyclerView.Adapter<FolderListAdapter.VH>() {

        private val folders = mutableListOf<File>()

        fun submit(newFolders: List<File>) {
            folders.clear()
            folders.addAll(newFolders)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val binding = ItemFolderRowBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return VH(binding)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val dir = folders[position]
            val isHidden = dir.name.startsWith(".")
            val count = VideoScanner.countMedia(dir, if (video) MediaMode.VIDEO else MediaMode.IMAGE)

            holder.binding.tvFolderName.text = dir.name
            val context = holder.itemView.context
            holder.binding.tvFolderMeta.text = when {
                count > 0 && video -> context.getString(R.string.folder_picker_count_video, count)
                count > 0 -> context.getString(R.string.folder_picker_count_image, count)
                else -> context.getString(R.string.folder_picker_enter)
            }
            holder.binding.tvHiddenTag.visibility = if (isHidden) View.VISIBLE else View.GONE
            val tintColor = if (isHidden) R.color.accent_amber else R.color.text_secondary
            holder.binding.ivFolderIcon.setColorFilter(
                ContextCompat.getColor(holder.binding.root.context, tintColor)
            )
            holder.binding.root.setOnClickListener { onClick(dir) }
        }

        override fun getItemCount(): Int = folders.size

        class VH(val binding: ItemFolderRowBinding) : RecyclerView.ViewHolder(binding.root)
    }
}
