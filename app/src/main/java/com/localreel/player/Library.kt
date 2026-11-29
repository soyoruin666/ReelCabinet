package com.localreel.player

import android.content.Context
import android.os.Environment
import java.io.File

/**
 * Persistent "media library": the folders the user imported, the folder currently open,
 * the media mode and sort order. Everything is a plain SharedPreferences entry so the app
 * keeps working after a restart without re-picking folders.
 */
class Library(context: Context) {

    private val prefs = context.getSharedPreferences("local_reel_prefs", Context.MODE_PRIVATE)

    // ---------- imported roots ----------

    fun roots(): List<File> {
        val raw = prefs.getString(KEY_ROOTS, null) ?: return emptyList()
        return raw.split('\n')
            .filter { it.isNotBlank() }
            .map { File(it) }
            .filter { it.exists() && it.isDirectory }
    }

    fun addRoot(dir: File): Boolean {
        val current = roots().map { it.absolutePath }.toMutableList()
        if (current.contains(dir.absolutePath)) return false
        current.add(dir.absolutePath)
        prefs.edit().putString(KEY_ROOTS, current.joinToString("\n")).apply()
        return true
    }

    fun removeRoot(dir: File) {
        val remaining = roots().map { it.absolutePath }.filter { it != dir.absolutePath }
        prefs.edit().putString(KEY_ROOTS, remaining.joinToString("\n")).apply()
    }

    fun ensureRoot(dir: File) {
        if (roots().isEmpty()) addRoot(dir)
    }

    /** Nearest imported root that contains [dir] (or is [dir] itself). */
    fun rootOf(dir: File): File? {
        val target = dir.absolutePath
        return roots()
            .filter { target == it.absolutePath || target.startsWith(it.absolutePath + "/") }
            .maxByOrNull { it.absolutePath.length }
    }

    fun isRoot(dir: File): Boolean = roots().any { it.absolutePath == dir.absolutePath }

    /** Parent folder, but only when it stays inside the library. */
    fun parentWithinLibrary(dir: File): File? {
        val parent = dir.parentFile ?: return null
        if (rootOf(parent) == null && !isRoot(parent)) return null
        if (parent.absolutePath == dir.absolutePath) return null
        return parent
    }

    // ---------- state ----------

    /**
     * Videos and pictures keep their own folder: opening a comic folder no longer
     * hijacks the video folder, and switching back restores what you had.
     */
    fun folderFor(mode: MediaMode): File {
        val fallback = Environment.getExternalStorageDirectory()
        val own = prefs.getString(folderKey(mode), null)
        val legacy = prefs.getString(KEY_CURRENT_LEGACY, null)
        val path = own ?: legacy
        if (path.isNullOrBlank()) return fallback
        val dir = File(path)
        return if (dir.exists() && dir.isDirectory) dir else fallback
    }

    fun saveFolder(mode: MediaMode, dir: File) {
        prefs.edit().putString(folderKey(mode), dir.absolutePath).apply()
    }

    private fun folderKey(mode: MediaMode): String =
        if (mode == MediaMode.VIDEO) KEY_CURRENT_VIDEO else KEY_CURRENT_IMAGE

    var sortMode: SortMode
        get() = runCatching {
            SortMode.valueOf(prefs.getString(KEY_SORT, SortMode.NAME.name) ?: SortMode.NAME.name)
        }.getOrDefault(SortMode.NAME)
        set(value) = prefs.edit().putString(KEY_SORT, value.name).apply()

    var mode: MediaMode
        get() = runCatching {
            MediaMode.valueOf(prefs.getString(KEY_MODE, MediaMode.VIDEO.name) ?: MediaMode.VIDEO.name)
        }.getOrDefault(MediaMode.VIDEO)
        set(value) = prefs.edit().putString(KEY_MODE, value.name).apply()

    var loopSingle: Boolean
        get() = prefs.getBoolean(KEY_LOOP, true)
        set(value) = prefs.edit().putBoolean(KEY_LOOP, value).apply()

    var includeHidden: Boolean
        get() = prefs.getBoolean(KEY_HIDDEN, true)
        set(value) = prefs.edit().putBoolean(KEY_HIDDEN, value).apply()

    // ---------- import depth ----------

    /**
     * 上次导入文件夹时选的「分几层」，视频和漫画各记各的。
     *
     * 看视频习惯整季整张导入，看漫画喜欢一卷一张，两边的答案经常不一样，
     * 所以不能共用一个值。没选过返回 null，第一次仍然要问。
     */
    fun importDepthOrNull(mode: MediaMode): ImportDepth? {
        val raw = prefs.getString(importDepthKey(mode), null) ?: return null
        return runCatching { ImportDepth.valueOf(raw) }.getOrNull()
    }

    fun saveImportDepth(mode: MediaMode, depth: ImportDepth) {
        prefs.edit().putString(importDepthKey(mode), depth.name).apply()
    }

    private fun importDepthKey(mode: MediaMode): String =
        if (mode == MediaMode.VIDEO) KEY_IMPORT_DEPTH_VIDEO else KEY_IMPORT_DEPTH_IMAGE

    val prefsForFlags: android.content.SharedPreferences get() = prefs

    companion object {
        private const val KEY_ROOTS = "library_roots"
        private const val KEY_CURRENT_LEGACY = "library_current_folder"
        private const val KEY_CURRENT_VIDEO = "library_folder_video"
        private const val KEY_CURRENT_IMAGE = "library_folder_image"
        private const val KEY_SORT = "sort_mode"
        private const val KEY_MODE = "media_mode"
        private const val KEY_LOOP = "loop_single"
        private const val KEY_HIDDEN = "include_hidden"
        private const val KEY_IMPORT_DEPTH_VIDEO = "import_depth_video"
        private const val KEY_IMPORT_DEPTH_IMAGE = "import_depth_image"
    }
}

/** 导入文件夹时摊几层：整张 / 按第一层子文件夹 / 展开到底。 */
enum class ImportDepth { SINGLE, ONE_LEVEL, ALL_LEVELS }
