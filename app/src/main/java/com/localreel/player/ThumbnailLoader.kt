package com.localreel.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.Executors

/**
 * Dependency-free thumbnail loader shared by the library drawer and the bookshelf grid.
 *
 * - Video entries: a keyframe near 1s, scaled to the row size.
 * - Image entries: the picture itself, subsampled to the requested size.
 *
 * Results are cached in memory (LRU) and on disk (cacheDir/thumbs), and every decode runs
 * on a small thread pool, so scrolling never blocks the UI.
 */
object ThumbnailLoader {

    private val maxMemory = Runtime.getRuntime().maxMemory().toInt()
    private val memory = object : LruCache<String, Bitmap>(
        (maxMemory / 8).coerceAtLeast(4 * 1024 * 1024)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private val executor = Executors.newFixedThreadPool(4)
    private val main = Handler(Looper.getMainLooper())

    fun loadVideo(context: Context, view: ImageView, file: File, widthPx: Int, heightPx: Int) {
        val key = "v#${file.absolutePath}#${file.lastModified()}#${widthPx}x$heightPx"
        enqueue(context, view, key) { extractFrame(file, widthPx, heightPx) }
    }

    fun loadImage(context: Context, view: ImageView, file: File, widthPx: Int, heightPx: Int) {
        val key = "i#${file.absolutePath}#${file.lastModified()}#${widthPx}x$heightPx"
        enqueue(context, view, key) { decodeImage(file, widthPx, heightPx) }
    }

    private fun enqueue(
        context: Context,
        view: ImageView,
        key: String,
        decoder: () -> Bitmap?
    ) {
        // 同一个 View 上已经是这张图了就别重来。RecyclerView 重绑（折叠分区、切模式、
        // 改大小）会走到这里，以前每次都先清空再加载，中间那一帧就是「封面闪一下、
        // 露出图片占位」的来源。
        if (view.tag == key && view.drawable != null) return

        view.tag = key

        val cached = memory.get(key)
        if (cached != null) {
            view.alpha = 1f
            view.setImageBitmap(cached)
            return
        }

        // Clear the previous bitmap; the layer-list background (rounded box + glyph)
        // stays visible until the picture is ready.
        view.alpha = 1f
        view.setImageDrawable(null)
        val appContext = context.applicationContext

        executor.execute {
            var bitmap = readFromDisk(appContext, key)
            if (bitmap == null) {
                bitmap = decoder()
                if (bitmap != null) writeToDisk(appContext, key, bitmap)
            }
            if (bitmap != null) memory.put(key, bitmap)

            val result = bitmap
            main.post {
                // The row may have been recycled onto another item meanwhile.
                if (result != null && view.tag == key) {
                    view.setImageBitmap(result)
                    // 淡入一下：磁盘解码慢的时候不会硬切。
                    view.alpha = 0.35f
                    view.animate().alpha(1f).setDuration(120L).start()
                }
            }
        }
    }

    fun forget(view: ImageView) {
        view.tag = null
        view.setImageDrawable(null)
    }

    // ---------- video frames ----------

    private fun extractFrame(file: File, width: Int, height: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        var fallbackStream: FileInputStream? = null
        return try {
            try {
                retriever.setDataSource(file.absolutePath)
            } catch (_: Throwable) {
                // Fallback for paths the media extractor refuses to open by name.
                // The stream must stay open while frames are being read.
                fallbackStream = FileInputStream(file)
                retriever.setDataSource(fallbackStream.fd)
            }
            // 1s in is usually more representative than the very first frame.
            frame(retriever, 1_000_000L, width, height)
                ?: frame(retriever, 0L, width, height)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { fallbackStream?.close() }
            runCatching { retriever.release() }
        }
    }

    private fun frame(
        retriever: MediaMetadataRetriever,
        timeUs: Long,
        width: Int,
        height: Int
    ): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            // Fast path: hardware-scaled frame at exactly the row size.
            retriever.getScaledFrameAtTime(
                timeUs,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                width,
                height
            )?.let { return it }
        }
        // Some codecs/devices return null from the scaled variant: fall back to a raw frame.
        val raw = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            ?: return null
        return if (raw.width == width && raw.height == height) {
            raw
        } else {
            Bitmap.createScaledBitmap(raw, width, height, true)
        }
    }

    // ---------- pictures ----------

    private fun decodeImage(file: File, width: Int, height: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, width, height)
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeFile(file.absolutePath, opts)
        } catch (t: Throwable) {
            null
        }
    }

    private fun sampleSize(srcW: Int, srcH: Int, reqW: Int, reqH: Int): Int {
        var sample = 1
        if (reqW <= 0 || reqH <= 0) return 1
        while (srcW / (sample * 2) >= reqW && srcH / (sample * 2) >= reqH) {
            sample *= 2
        }
        return sample
    }

    // ---------- disk cache ----------

    private fun diskFile(context: Context, key: String): File {
        val dir = File(context.cacheDir, "thumbs")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, key.hashCode().toString() + ".jpg")
    }

    private fun readFromDisk(context: Context, key: String): Bitmap? {
        return try {
            val file = diskFile(context, key)
            if (!file.exists() || file.length() == 0L) null
            else BitmapFactory.decodeFile(file.absolutePath)
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeToDisk(context: Context, key: String, bitmap: Bitmap) {
        try {
            val file = diskFile(context, key)
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)
            }
        } catch (_: Throwable) {
            // A failed cache write is harmless.
        }
    }
}
