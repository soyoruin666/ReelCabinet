package com.localreel.player

import android.annotation.SuppressLint
import android.os.SystemClock
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.media3.exoplayer.ExoPlayer
import androidx.recyclerview.widget.RecyclerView
import com.localreel.player.databinding.ItemVideoPageBinding
import kotlin.math.abs

/**
 * One full-screen page per video.
 *
 * Gestures (the same set most local players use):
 *  - tap: play / pause, or hide the chrome when the tap lands on the lower part of the page
 *  - long press: 2x speed while held
 *  - horizontal drag: scrub; the readout is drawn by the activity
 *  - quick left flick: open the playlist of the current folder
 *  - vertical drag: still owned by the ViewPager2, so up/down switches videos
 */
class VideoPagerAdapter(
    private val onSingleTap: (fractionY: Float) -> Unit,
    private val onLongPressStart: () -> Unit,
    private val onLongPressEnd: () -> Unit,
    private val onFlickLeft: () -> Unit,
    private val onSeekStart: () -> Unit,
    private val onSeekMove: (fraction: Float) -> Unit,
    private val onSeekEnd: (commit: Boolean) -> Unit,
    private val onHolderBound: (Int, VideoViewHolder) -> Unit
) : RecyclerView.Adapter<VideoPagerAdapter.VideoViewHolder>() {

    private val items = mutableListOf<VideoItem>()
    private val activeHolders = mutableMapOf<Int, VideoViewHolder>()

    fun submitList(newItems: List<VideoItem>) {
        items.clear()
        items.addAll(newItems)
        activeHolders.clear()
        notifyDataSetChanged()
    }

    fun getItem(position: Int): VideoItem? = items.getOrNull(position)

    /** Immutable copy of the current list. */
    fun snapshot(): List<VideoItem> = items.toList()

    fun getHolderAt(position: Int): VideoViewHolder? = activeHolders[position]

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VideoViewHolder {
        val binding = ItemVideoPageBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return VideoViewHolder(
            binding,
            onSingleTap,
            onLongPressStart,
            onLongPressEnd,
            onFlickLeft,
            onSeekStart,
            onSeekMove,
            onSeekEnd
        )
    }

    override fun onBindViewHolder(holder: VideoViewHolder, position: Int) {
        activeHolders[position] = holder
        holder.detachPlayer()
        holder.setPausedIndicator(false)
        onHolderBound(position, holder)
    }

    override fun onViewRecycled(holder: VideoViewHolder) {
        super.onViewRecycled(holder)
        holder.detachPlayer()
        val pos = holder.bindingAdapterPosition
        if (pos != RecyclerView.NO_POSITION && activeHolders[pos] == holder) {
            activeHolders.remove(pos)
        }
    }

    override fun getItemCount(): Int = items.size

    class VideoViewHolder(
        private val binding: ItemVideoPageBinding,
        private val onSingleTap: (Float) -> Unit,
        private val onLongPressStart: () -> Unit,
        private val onLongPressEnd: () -> Unit,
        private val onFlickLeft: () -> Unit,
        private val onSeekStart: () -> Unit,
        private val onSeekMove: (Float) -> Unit,
        private val onSeekEnd: (Boolean) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        private var isLongPressing = false
        private var downX = 0f
        private var downY = 0f
        private var downAt = 0L
        private var seeking = false
        private var flickTriggered = false

        init {
            setupGestures()
        }

        @SuppressLint("ClickableViewAccessibility")
        private fun setupGestures() {
            val density = binding.root.resources.displayMetrics.density
            val horizontalSlop = 20f * density
            val flickDistance = 52f * density

            val detector = GestureDetector(
                binding.root.context,
                object : GestureDetector.SimpleOnGestureListener() {
                    override fun onDown(e: MotionEvent): Boolean = true

                    override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                        if (seeking || flickTriggered) return true
                        val height = binding.root.height.takeIf { it > 0 } ?: return true
                        onSingleTap((e.y / height).coerceIn(0f, 1f))
                        return true
                    }

                    override fun onLongPress(e: MotionEvent) {
                        if (seeking) return
                        isLongPressing = true
                        binding.touchOverlay.parent?.requestDisallowInterceptTouchEvent(true)
                        binding.touchOverlay.performHapticFeedback(
                            HapticFeedbackConstants.LONG_PRESS
                        )
                        onLongPressStart()
                    }
                }
            )

            binding.touchOverlay.setOnTouchListener { view, event ->
                if (!seeking && !flickTriggered) detector.onTouchEvent(event)
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.x
                        downY = event.y
                        downAt = SystemClock.uptimeMillis()
                        seeking = false
                        flickTriggered = false
                    }

                    MotionEvent.ACTION_MOVE -> {
                        if (isLongPressing) return@setOnTouchListener true
                        val dx = event.x - downX
                        val dy = event.y - downY
                        if (!seeking && abs(dx) > horizontalSlop && abs(dx) > abs(dy) * 1.3f) {
                            seeking = true
                            view.parent?.requestDisallowInterceptTouchEvent(true)
                            onSeekStart()
                        }
                        if (seeking) {
                            val width = view.width.takeIf { it > 0 } ?: 1
                            onSeekMove((event.x - downX) / width)
                        }
                    }

                    MotionEvent.ACTION_UP -> {
                        if (isLongPressing) {
                            isLongPressing = false
                            view.parent?.requestDisallowInterceptTouchEvent(false)
                            onLongPressEnd()
                        }
                        if (seeking) {
                            val dx = event.x - downX
                            val dy = abs(event.y - downY)
                            val elapsed = SystemClock.uptimeMillis() - downAt
                            val width = view.width.takeIf { it > 0 } ?: 1
                            // A short, fast left flick means "show me the list"; a slower,
                            // longer drag belongs to the scrubber.
                            val quickFlick = elapsed <= 320L &&
                                dx <= -flickDistance &&
                                abs(dx) < width * 0.32f &&
                                abs(dx) > dy * 1.2f
                            seeking = false
                            view.parent?.requestDisallowInterceptTouchEvent(false)
                            if (quickFlick) {
                                flickTriggered = true
                                onSeekEnd(false)
                                onFlickLeft()
                            } else {
                                onSeekEnd(true)
                            }
                        }
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        if (isLongPressing) {
                            isLongPressing = false
                            view.parent?.requestDisallowInterceptTouchEvent(false)
                            onLongPressEnd()
                        }
                        if (seeking) {
                            seeking = false
                            view.parent?.requestDisallowInterceptTouchEvent(false)
                            onSeekEnd(false)
                        }
                    }
                }
                true
            }
        }

        fun attachPlayer(player: ExoPlayer) {
            binding.playerView.player = player
        }

        fun detachPlayer() {
            binding.playerView.player = null
            binding.ivPausedIcon.visibility = View.GONE
        }

        fun setPausedIndicator(paused: Boolean) {
            binding.ivPausedIcon.visibility = if (paused) View.VISIBLE else View.GONE
        }
    }
}
