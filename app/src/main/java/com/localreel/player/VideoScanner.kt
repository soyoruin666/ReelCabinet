package com.localreel.player

import java.io.File

enum class SortMode {
    NAME,
    NAME_DESC,
    MODIFIED_DESC,
    MODIFIED_ASC,
    RANDOM;

    /** Cycle order used by every sort chip in the app. */
    fun next(): SortMode = when (this) {
        NAME -> NAME_DESC
        NAME_DESC -> MODIFIED_DESC
        MODIFIED_DESC -> MODIFIED_ASC
        MODIFIED_ASC -> RANDOM
        RANDOM -> NAME
    }
}

enum class MediaMode {
    VIDEO,
    IMAGE
}

data class VideoItem(
    val file: File,
    val name: String = file.name,
    val parentName: String = file.parentFile?.name ?: "",
    val lastModified: Long = file.lastModified()
)

data class ImageItem(
    val file: File,
    val name: String = file.name,
    val lastModified: Long = file.lastModified(),
    /** Sub-folder the page came from, empty for pages sitting directly in the album. */
    val chapter: String = ""
)

/** A folder that holds pictures, used by the bookshelf grid. */
data class ImageFolder(
    val dir: File,
    val cover: File?,
    val count: Int
)

object VideoScanner {

    val VIDEO_EXTENSIONS = setOf("mp4", "m4v")
    val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "bmp", "jfif")

    // ---------- natural name order (2 before 10, not after) ----------

    private val NATURAL = Comparator<String> { a, b -> naturalCompare(a, b) }

    private fun naturalCompare(rawA: String, rawB: String): Int {
        val a = rawA.lowercase()
        val b = rawB.lowercase()
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                var ei = i
                var ej = j
                while (ei < a.length && a[ei].isDigit()) ei++
                while (ej < b.length && b[ej].isDigit()) ej++
                val na = a.substring(i, ei).trimStart('0')
                val nb = b.substring(j, ej).trimStart('0')
                if (na.length != nb.length) return na.length - nb.length
                val cmp = na.compareTo(nb)
                if (cmp != 0) return cmp
                i = ei
                j = ej
            } else {
                if (ca != cb) return ca.compareTo(cb)
                i++
                j++
            }
        }
        return (a.length - i) - (b.length - j)
    }

    /** 0 means "unknown" so damaged entries land at the end instead of 1970. */
    private fun timeOf(file: File): Long = file.lastModified().coerceAtLeast(0L)

    private fun <T> sortByMode(
        items: List<T>,
        mode: SortMode,
        name: (T) -> String,
        time: (T) -> Long
    ): List<T> = when (mode) {
        SortMode.NAME -> items.sortedWith(compareBy(NATURAL) { name(it) })
        SortMode.NAME_DESC -> items.sortedWith(compareByDescending(NATURAL) { name(it) })
        SortMode.MODIFIED_DESC -> items.sortedWith(
            compareByDescending<T> { time(it) }.thenBy(NATURAL) { name(it) }
        )
        SortMode.MODIFIED_ASC -> items.sortedWith(
            compareBy<T> { time(it) }.thenBy(NATURAL) { name(it) }
        )
        SortMode.RANDOM -> items.shuffled()
    }

    /**
     * Legacy recursive scan (kept for the folder picker preview).
     */
    fun scanVideos(
        rootDir: File,
        includeSubfolders: Boolean,
        includeHidden: Boolean,
        sortMode: SortMode
    ): List<VideoItem> {
        if (!rootDir.exists() || !rootDir.isDirectory) return emptyList()

        val results = mutableListOf<VideoItem>()
        collectVideos(rootDir, includeSubfolders, includeHidden, results, depth = 0)

        return sortVideos(results, sortMode)
    }

    /** Videos that live directly in [dir] (no recursion) — this is what the player loops over. */
    fun listVideos(dir: File, includeHidden: Boolean, sortMode: SortMode): List<VideoItem> {
        val files = dir.listFiles() ?: return emptyList()
        val items = files.filter { it.isFile && isSupportedVideo(it) }
            .filter { includeHidden || !it.name.startsWith(".") }
            .map { VideoItem(file = it) }
        return sortVideos(items, sortMode)
    }

    /** Pictures that live directly in [dir]. */
    fun listImages(dir: File, includeHidden: Boolean, sortMode: SortMode): List<ImageItem> {
        val files = dir.listFiles() ?: return emptyList()
        val items = files.filter { it.isFile && isSupportedImage(it) }
            .filter { includeHidden || !it.name.startsWith(".") }
            .map { ImageItem(file = it) }
        return sortByMode(items, sortMode, { it.name }, { it.lastModified })
    }

    fun sortVideos(items: List<VideoItem>, sortMode: SortMode): List<VideoItem> =
        sortByMode(items, sortMode, { it.name }, { it.lastModified })

    fun listSubFolders(
        dir: File,
        includeHidden: Boolean,
        sortMode: SortMode = SortMode.NAME
    ): List<File> {
        val files = dir.listFiles() ?: return emptyList()
        val dirs = files.filter { it.isDirectory }
            .filter { includeHidden || !it.name.startsWith(".") }
        return sortByMode(dirs, sortMode, { it.name }, { timeOf(it) })
    }

    fun sortFolders(dirs: List<File>, sortMode: SortMode): List<File> =
        sortByMode(dirs, sortMode, { it.name }, { timeOf(it) })

    fun countMedia(dir: File, mode: MediaMode): Int =
        if (mode == MediaMode.VIDEO) countVideos(dir) else countImages(dir)

    /**
     * True when [dir] reads as a single manga "series" in the Mihon sense: either the pages
     * sit directly in it, or it holds several chapter folders that each contain pictures.
     *
     * A folder with exactly one picture child and no pages of its own is treated as a wrapper
     * (an extra level such as `comic/作品名/`) and is descended into instead, so one chapter
     * does not become its own series.
     */
    fun looksLikeSeries(dir: File, includeHidden: Boolean): Boolean {
        // Two or more picture sub-folders means this is a *container* (总目录): the shelf
        // should show those sub-folders as separate cards, not one giant card.
        if (pictureChildCount(dir, includeHidden) >= 2) return false
        return countImages(dir) > 0
    }

    /** Direct sub-folders that contain pictures themselves (a "chapter" or "series" child). */
    fun pictureChildCount(dir: File, includeHidden: Boolean): Int =
        listSubFolders(dir, includeHidden, SortMode.NAME).count { countImages(it) > 0 }

    /**
     * Every picture under [dir] in reading order: pages in the folder first, then each
     * sub-folder (chapter) sorted naturally. This is what the reader loads when a series
     * card is opened, so a card showing "1 cover + 20 chapters" really opens all of them.
     */
    fun listImagesDeep(
        dir: File,
        includeHidden: Boolean,
        sortMode: SortMode,
        maxDepth: Int = 4
    ): List<ImageItem> {
        val out = mutableListOf<ImageItem>()
        var visited = 0

        fun walk(current: File, depth: Int, chapter: String) {
            if (visited > 4000) return
            visited++
            runCatching { listImages(current, includeHidden, sortMode) }
                .getOrDefault(emptyList())
                .forEach { item ->
                    out.add(ImageItem(item.file, item.name, item.lastModified, chapter))
                }
            if (depth >= maxDepth) return
            runCatching { listSubFolders(current, includeHidden, SortMode.NAME) }
                .getOrDefault(emptyList())
                .forEach { child -> walk(child, depth + 1, child.name) }
        }

        if (dir.exists() && dir.isDirectory) walk(dir, 0, "")
        return out
    }

    /**
     * Media count for a folder *including* its sub-folders.
     *
     * A folder card that only counted its own files showed "0" for parents whose videos all
     * live one level down, which made recursive importing look broken. The walk is capped so
     * a huge tree cannot stall the shelf.
     */
    fun countMediaDeep(
        dir: File,
        mode: MediaMode,
        includeHidden: Boolean,
        maxDepth: Int = 4
    ): Int {
        var total = 0
        var visited = 0

        fun walk(current: File, depth: Int) {
            if (visited > 1500) return
            val files = current.listFiles() ?: return
            visited++
            for (file in files) {
                if (!includeHidden && file.name.startsWith(".")) continue
                if (file.isFile) {
                    val hit = if (mode == MediaMode.VIDEO) isSupportedVideo(file)
                    else isSupportedImage(file)
                    if (hit) total++
                } else if (file.isDirectory && depth < maxDepth) {
                    if (depth == 0 && file.name == "Android") continue
                    walk(file, depth + 1)
                }
            }
        }

        if (dir.exists() && dir.isDirectory) walk(dir, 0)
        return total
    }

    /** Sub-folders of [dir] that hold media of [mode], at any depth up to [lookDepth]. */
    fun subFoldersWithMedia(
        dir: File,
        mode: MediaMode,
        includeHidden: Boolean,
        sortMode: SortMode,
        lookDepth: Int = 3
    ): List<File> {
        val children = listSubFolders(dir, includeHidden, sortMode)
        return children.filter {
            countMediaDeep(it, mode, includeHidden, lookDepth) > 0
        }
    }

    /**
     * Folders worth putting on the shelf: the *shallowest* folders that hold media themselves.
     *
     * The old recursive scan returned every descendant folder with a video, so importing
     * /sdcard turned the shelf into hundreds of cards. This stops descending as soon as a
     * folder qualifies, so the shelf keeps the level the user actually organised. Anything
     * below a card is still reachable by opening that card.
     */
    fun topMediaFolders(
        roots: List<File>,
        mode: MediaMode,
        includeHidden: Boolean,
        maxDepth: Int = 6,
        limit: Int = 40,
        isCancelled: () -> Boolean = { false },
        onProgress: ((visited: Int, found: Int) -> Unit)? = null
    ): List<File> {
        val seen = mutableSetOf<String>()
        val result = mutableListOf<File>()
        var visited = 0
        var lastReport = 0L

        fun report() {
            val callback = onProgress ?: return
            val now = System.currentTimeMillis()
            if (now - lastReport < 140L) return
            lastReport = now
            callback(visited, result.size)
        }

        fun walk(dir: File, depth: Int) {
            if (isCancelled()) return
            if (result.size >= limit || visited > 4000) return
            visited++
            report()
            val name = dir.name
            if (!includeHidden && name.startsWith(".")) return
            if (depth == 0 && (name == "Android" || name == "LOST.DIR")) return
            val qualifies = if (mode == MediaMode.IMAGE) {
                countImages(dir) > 0 && pictureChildCount(dir, includeHidden) < 2
            } else {
                countVideos(dir) > 0
            }
            if (qualifies) {
                if (seen.add(dir.absolutePath)) result.add(dir)
                return
            }
            if (depth >= maxDepth) return
            val children = dir.listFiles()?.filter { it.isDirectory } ?: return
            children.sortedBy { it.name.lowercase() }.forEach { walk(it, depth + 1) }
        }

        roots.forEach { root -> if (root.exists() && root.isDirectory) walk(root, 0) }
        onProgress?.invoke(visited, result.size)
        return result
    }

    fun countVideos(dir: File): Int =
        dir.listFiles()?.count { it.isFile && isSupportedVideo(it) } ?: 0

    fun countImages(dir: File): Int =
        dir.listFiles()?.count { it.isFile && isSupportedImage(it) } ?: 0

    /**
     * Bookshelf: [root] itself plus descendant folders containing pictures.
     * [root] always appears first when it holds pictures, then deeper folders.
     */
    fun imageFolders(
        root: File,
        includeHidden: Boolean,
        sortMode: SortMode,
        maxDepth: Int = 3
    ): List<ImageFolder> {
        val result = mutableListOf<ImageFolder>()
        val coverMode = if (sortMode == SortMode.RANDOM) SortMode.NAME else sortMode
        collectImageFolders(
            root, includeHidden, result, depth = 0, maxDepth = maxDepth, coverMode = coverMode
        )

        return sortByMode(
            result,
            sortMode,
            { it.dir.name.ifEmpty { it.dir.absolutePath } },
            { timeOf(it.dir) }
        )
    }

    private fun collectImageFolders(
        dir: File,
        includeHidden: Boolean,
        out: MutableList<ImageFolder>,
        depth: Int,
        maxDepth: Int,
        coverMode: SortMode
    ) {
        if (depth > maxDepth) return
        val images = listImages(dir, includeHidden, coverMode)
        if (images.isNotEmpty()) {
            // Cover follows the active sort, so the shelf matches what the reader opens with.
            out.add(ImageFolder(dir = dir, cover = images.first().file, count = images.size))
        }
        if (depth == maxDepth) return
        for (child in listSubFolders(dir, includeHidden, SortMode.NAME)) {
            if (depth == 0 && child.name == "Android") continue
            collectImageFolders(child, includeHidden, out, depth + 1, maxDepth, coverMode)
        }
    }

    private fun collectVideos(
        dir: File,
        includeSubfolders: Boolean,
        includeHidden: Boolean,
        out: MutableList<VideoItem>,
        depth: Int
    ) {
        if (depth > 12) return
        val children = dir.listFiles() ?: return

        for (child in children) {
            val isHidden = child.name.startsWith(".")
            if (isHidden && !includeHidden) continue

            if (child.isDirectory) {
                if (includeSubfolders) {
                    // Skip Android/data and Android/obb unless user explicitly opened them as root
                    if (depth == 0 && (child.name == "Android")) continue
                    collectVideos(child, true, includeHidden, out, depth + 1)
                }
            } else if (child.isFile && isSupportedVideo(child)) {
                out.add(VideoItem(file = child))
            }
        }
    }

    fun isSupportedVideo(file: File): Boolean {
        val ext = file.extension.lowercase()
        return ext in VIDEO_EXTENSIONS && file.length() > 0L
    }

    fun isSupportedImage(file: File): Boolean {
        val ext = file.extension.lowercase()
        return ext in IMAGE_EXTENSIONS && file.length() > 0L
    }

    fun countDirectMp4(dir: File): Int {
        val children = dir.listFiles() ?: return 0
        return children.count { it.isFile && isSupportedVideo(it) }
    }
}
