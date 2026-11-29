package com.localreel.player

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.localreel.player.databinding.ItemBrowserFolderBinding
import com.localreel.player.databinding.ItemBrowserSectionBinding
import com.localreel.player.databinding.ItemVideoListRowBinding
import java.io.File
import java.util.Locale

sealed class BrowserEntry {
    data class Section(val title: String) : BrowserEntry()
    data class Parent(val dir: File) : BrowserEntry()
    data class Folder(
        val dir: File,
        val countText: String,
        val isRoot: Boolean = false
    ) : BrowserEntry()

    data class VideoFile(val item: VideoItem, val index: Int) : BrowserEntry()
    data class ImageFile(val item: ImageItem, val index: Int) : BrowserEntry()
}

/**
 * The library drawer list: imported roots, sub-folders and the media files of the
 * currently browsed folder. Folders are tapped to drill in; files jump straight to playback.
 */
class BrowserAdapter(
    private val onFolderClick: (File) -> Unit,
    private val onParentClick: (File) -> Unit,
    private val onVideoClick: (Int) -> Unit,
    private val onImageClick: (Int) -> Unit,
    private val onRootLongClick: (File) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val items = mutableListOf<BrowserEntry>()
    private var currentVideoIndex = -1

    fun submit(newItems: List<BrowserEntry>, current: Int) {
        items.clear()
        items.addAll(newItems)
        currentVideoIndex = current
        notifyDataSetChanged()
    }

    fun setCurrentVideo(position: Int) {
        if (currentVideoIndex == position) return
        currentVideoIndex = position
        notifyDataSetChanged()
    }

    /** Row position of a given video index, or -1 when it is not in the list. */
    fun positionOfVideo(videoIndex: Int): Int =
        items.indexOfFirst { it is BrowserEntry.VideoFile && it.index == videoIndex }

    override fun getItemViewType(position: Int): Int = when (items[position]) {
        is BrowserEntry.Section -> TYPE_SECTION
        is BrowserEntry.Parent -> TYPE_FOLDER
        is BrowserEntry.Folder -> TYPE_FOLDER
        is BrowserEntry.VideoFile, is BrowserEntry.ImageFile -> TYPE_FILE
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_SECTION -> SectionHolder(ItemBrowserSectionBinding.inflate(inflater, parent, false))
            TYPE_FOLDER -> FolderHolder(ItemBrowserFolderBinding.inflate(inflater, parent, false))
            else -> FileHolder(ItemVideoListRowBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val entry = items[position]) {
            is BrowserEntry.Section -> (holder as SectionHolder).bind(entry.title)
            is BrowserEntry.Parent -> (holder as FolderHolder).bind(
                name = holder.itemView.context.getString(R.string.parent_row),
                count = entry.dir.absolutePath,
                iconTint = R.color.text_secondary,
                chevron = false,
                onClick = { onParentClick(entry.dir) },
                onLongClick = null
            )
            is BrowserEntry.Folder -> (holder as FolderHolder).bind(
                name = entry.dir.name.ifEmpty { entry.dir.absolutePath },
                count = entry.countText,
                iconTint = if (entry.isRoot) R.color.accent_red else R.color.accent_amber,
                chevron = true,
                onClick = { onFolderClick(entry.dir) },
                onLongClick = if (entry.isRoot) ({ onRootLongClick(entry.dir) }) else null
            )
            is BrowserEntry.VideoFile -> {
                val row = holder as FileHolder
                row.bind(
                    name = entry.item.name,
                    meta = metaOf(row.itemView, entry.item),
                    index = entry.index + 1,
                    highlight = entry.index == currentVideoIndex,
                    isImage = false,
                    file = entry.item.file
                )
                row.itemView.setOnClickListener { onVideoClick(entry.index) }
            }
            is BrowserEntry.ImageFile -> {
                val row = holder as FileHolder
                row.bind(
                    name = entry.item.name,
                    meta = metaOf(row.itemView, entry.item),
                    index = entry.index + 1,
                    highlight = false,
                    isImage = true,
                    file = entry.item.file
                )
                row.itemView.setOnClickListener { onImageClick(entry.index) }
            }
        }
    }

    private fun metaOf(view: View, item: VideoItem): String =
        view.context.getString(R.string.list_meta_no_parent, formatSize(item.file.length()))

    private fun metaOf(view: View, item: ImageItem): String =
        view.context.getString(R.string.list_meta_no_parent, formatSize(item.file.length()))

    override fun getItemCount(): Int = items.size

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        super.onViewRecycled(holder)
        if (holder is FileHolder) ThumbnailLoader.forget(holder.binding.ivRowThumb)
    }

    class SectionHolder(val binding: ItemBrowserSectionBinding) :
        RecyclerView.ViewHolder(binding.root) {
        fun bind(title: String) {
            binding.tvSection.text = title
        }
    }

    class FolderHolder(val binding: ItemBrowserFolderBinding) :
        RecyclerView.ViewHolder(binding.root) {
        fun bind(
            name: String,
            count: String,
            iconTint: Int,
            chevron: Boolean,
            onClick: () -> Unit,
            onLongClick: (() -> Unit)?
        ) {
            binding.tvFolderName.text = name
            binding.tvFolderCount.text = count
            binding.ivFolderIcon.setColorFilter(ContextCompat.getColor(itemView.context, iconTint))
            binding.tvFolderChevron.visibility = if (chevron) View.VISIBLE else View.INVISIBLE
            binding.rowRoot.setOnClickListener { onClick() }
            binding.rowRoot.setOnLongClickListener {
                onLongClick?.invoke()
                onLongClick != null
            }
        }
    }

    class FileHolder(val binding: ItemVideoListRowBinding) :
        RecyclerView.ViewHolder(binding.root) {
        fun bind(
            name: String,
            meta: String,
            index: Int,
            highlight: Boolean,
            isImage: Boolean,
            file: File
        ) {
            val context = itemView.context
            val density = context.resources.displayMetrics.density
            binding.tvRowIndex.text = index.toString()
            binding.tvRowName.text = name
            binding.tvRowMeta.text = meta
            val color = ContextCompat.getColor(
                context, if (highlight) R.color.accent_red else R.color.text_primary
            )
            binding.tvRowName.setTextColor(color)
            binding.tvRowIndex.setTextColor(color)
            binding.ivRowPlaying.visibility = if (highlight) View.VISIBLE else View.INVISIBLE

            val w = (64 * density).toInt()
            val h = (44 * density).toInt()
            binding.ivRowThumb.setBackgroundResource(
                if (isImage) R.drawable.bg_thumb_img else R.drawable.bg_thumb
            )
            if (isImage) {
                ThumbnailLoader.loadImage(context, binding.ivRowThumb, file, w, h)
            } else {
                ThumbnailLoader.loadVideo(context, binding.ivRowThumb, file, w, h)
            }
        }
    }

    private fun formatSize(bytes: Long): String {
        val kb = 1024.0
        return when {
            bytes >= kb * kb * kb -> String.format(Locale.US, "%.2f GB", bytes / (kb * kb * kb))
            bytes >= kb * kb -> String.format(Locale.US, "%.1f MB", bytes / (kb * kb))
            else -> String.format(Locale.US, "%.0f KB", (bytes / kb).coerceAtLeast(1.0))
        }
    }

    companion object {
        private const val TYPE_SECTION = 0
        private const val TYPE_FOLDER = 1
        private const val TYPE_FILE = 2
    }
}
