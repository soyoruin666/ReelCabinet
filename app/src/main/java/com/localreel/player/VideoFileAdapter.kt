package com.localreel.player

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.localreel.player.databinding.ItemBrowserFolderBinding
import com.localreel.player.databinding.ItemVideoFileRowBinding
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One line inside an opened folder: a section title, a sub-folder, or a video. */
sealed class FolderEntry {
    data class Header(val title: String) : FolderEntry()
    data class SubFolder(
        val dir: File,
        val videoCount: Int,
        val subCount: Int
    ) : FolderEntry()

    data class Video(val item: VideoItem, val index: Int) : FolderEntry()
}

/**
 * Contents of one folder, opened from a shelf card.
 *
 * Videos are listed with a cover so a tap is a deliberate "play this"; sub-folders are listed
 * first so a deep tree stays browsable instead of being cut off after one level.
 */
class VideoFileAdapter(
    private val onPlayIndex: (Int) -> Unit,
    private val onOpenFolder: (File) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val entries = mutableListOf<FolderEntry>()
    private var playingIndex = -1

    fun submit(list: List<FolderEntry>, playing: Int = -1) {
        entries.clear()
        entries.addAll(list)
        playingIndex = playing
        notifyDataSetChanged()
    }

    fun clear() {
        entries.clear()
        playingIndex = -1
        notifyDataSetChanged()
    }

    fun isEmpty(): Boolean = entries.none { it !is FolderEntry.Header }

    override fun getItemCount(): Int = entries.size

    override fun getItemViewType(position: Int): Int = when (entries[position]) {
        is FolderEntry.Header -> TYPE_HEADER
        is FolderEntry.SubFolder -> TYPE_FOLDER
        is FolderEntry.Video -> TYPE_VIDEO
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_HEADER -> HeaderHolder(
                inflater.inflate(R.layout.item_browser_section, parent, false) as TextView
            )
            TYPE_FOLDER -> FolderHolder(
                ItemBrowserFolderBinding.inflate(inflater, parent, false)
            )
            else -> VideoHolder(ItemVideoFileRowBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val entry = entries[position]) {
            is FolderEntry.Header -> (holder as HeaderHolder).view.text = entry.title
            is FolderEntry.SubFolder -> bindFolder(holder as FolderHolder, entry)
            is FolderEntry.Video -> bindVideo(holder as VideoHolder, entry)
        }
    }

    private fun bindFolder(holder: FolderHolder, entry: FolderEntry.SubFolder) {
        val b = holder.binding
        val context = b.root.context
        b.tvFolderName.text = entry.dir.name.ifEmpty { entry.dir.absolutePath }
        b.tvFolderCount.text = if (entry.subCount > 0) {
            context.getString(R.string.folder_sub_deep, entry.videoCount, entry.subCount)
        } else {
            context.getString(R.string.folder_sub_count, entry.videoCount)
        }
        b.root.setOnClickListener { onOpenFolder(entry.dir) }
    }

    private fun bindVideo(holder: VideoHolder, entry: FolderEntry.Video) {
        val b = holder.binding
        val context = b.root.context
        val density = context.resources.displayMetrics.density

        b.tvRowName.text = entry.item.name
        b.tvRowIndex.text = (entry.index + 1).toString()
        b.tvRowMeta.text = metaOf(entry.item.file)
        b.ivRowPlaying.visibility =
            if (entry.index == playingIndex) View.VISIBLE else View.GONE

        ThumbnailLoader.loadVideo(
            context,
            b.ivRowCover,
            entry.item.file,
            (96 * density).toInt(),
            (58 * density).toInt()
        )

        b.rowRoot.setOnClickListener { onPlayIndex(entry.index) }
        b.btnRowPlay.setOnClickListener { onPlayIndex(entry.index) }
    }

    private fun metaOf(file: File): String {
        val size = file.length()
        val sizeText = when {
            size >= 1_073_741_824L -> String.format(Locale.US, "%.1f GB", size / 1_073_741_824.0)
            size >= 1_048_576L -> String.format(Locale.US, "%.0f MB", size / 1_048_576.0)
            else -> String.format(Locale.US, "%.0f KB", size / 1024.0)
        }
        val time = file.lastModified()
        val dateText = if (time > 0) {
            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(time))
        } else {
            ""
        }
        return if (dateText.isEmpty()) sizeText else "$sizeText · $dateText"
    }

    class HeaderHolder(val view: TextView) : RecyclerView.ViewHolder(view)
    class FolderHolder(val binding: ItemBrowserFolderBinding) : RecyclerView.ViewHolder(binding.root)
    class VideoHolder(val binding: ItemVideoFileRowBinding) : RecyclerView.ViewHolder(binding.root)

    private companion object {
        const val TYPE_HEADER = 0
        const val TYPE_FOLDER = 1
        const val TYPE_VIDEO = 2
    }
}
