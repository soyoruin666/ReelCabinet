package com.localreel.player

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * One entry on a shelf: either a real folder or a user-made collection holding folders.
 * Order in the list is the order on screen — that is the "free sorting" the user controls.
 */
sealed class ShelfNode {
    /**
     * [alias] 是卡片上显示的名字，只存在书架里，不会去改磁盘上的文件夹名。
     * 为空时显示文件夹本名。
     */
    data class Folder(
        val path: String,
        var alias: String? = null,
        /** 卡片占几列 / 几行，1..3。图集也能像收纳夹一样在书架上占大一点。 */
        var spanW: Int = 1,
        var spanH: Int = 1,
        /**
         * 自定义封面，和收纳夹同一套：一张占一格，卡片几乘几就铺几张。
         * 为空时自动取文件夹里的图。
         */
        val covers: MutableList<String> = mutableListOf(),
        val crops: MutableList<CropSpec> = mutableListOf(),
        var singleCover: Boolean = false,
        var coverCols: Int = 0,
        var coverRows: Int = 0
    ) : ShelfNode()

    data class Collection(
        val id: String,
        var name: String,
        val folders: MutableList<String>,
        /**
         * 自定义封面（应用私有目录里的副本），一张占一格。
         * 卡片是 2×3 就显示 6 格，所以这里最多存 9 张；为空时自动取各文件夹的前几张。
         */
        val covers: MutableList<String> = mutableListOf(),
        /**
         * 每张封面的取景参数，和 [covers] 一一对应（缺的按默认居中处理）。
         * 存参数不存裁好的图：卡片改大小后每格比例会变，靠参数重算才不会又被切一次。
         */
        val crops: MutableList<CropSpec> = mutableListOf(),
        /**
         * 用户明确选了「单图铺满」：整张卡只显示一张图，不再按几乘几补满格子。
         * 和 [covers] 只有 1 张是两件事——不足 N 张时通常会自动补，只有这里为 true 才是「就一张」。
         */
        var singleCover: Boolean = false,
        /** 卡片占几列 / 几行，1..3。 */
        var spanW: Int = 1,
        var spanH: Int = 1,
        /**
         * 封面网格的列 / 行，0 表示跟着卡片走。
         *
         * 有了它，2×2 的卡片也能摆 2 列 × 3 行共 6 张封面：卡片大小解决「占多大地方」，
         * 封面网格解决「里面怎么铺」，两件事本来就该分开。
         */
        var coverCols: Int = 0,
        var coverRows: Int = 0
    ) : ShelfNode() {
        /** 几乘几就是几张封面（封面网格可单独设，没设就跟卡片一样）。 */
        val coverSlots: Int
            get() {
                val cols = if (coverCols in 1..MAX_COVER_SIDE) coverCols else spanW
                val rows = if (coverRows in 1..MAX_COVER_SIDE) coverRows else spanH
                return (cols * rows).coerceIn(1, MAX_COVER_SLOTS)
            }

        /** 封面实际按几列几行铺（给书架和裁切页共用）。 */
        val coverGrid: Pair<Int, Int>
            get() {
                val cols = if (coverCols in 1..MAX_COVER_SIDE) coverCols else spanW
                val rows = if (coverRows in 1..MAX_COVER_SIDE) coverRows else spanH
                return cols.coerceIn(1, MAX_COVER_SIDE) to rows.coerceIn(1, MAX_COVER_SIDE)
            }

        companion object {
            const val MAX_COVER_SLOTS = 9
            const val MAX_COVER_SIDE = 3
        }
    }
}

/**
 * Persists the shelves (one per media mode) as a small JSON array in SharedPreferences.
 *
 * The shelf is a user-managed list: folders stay until removed, collections group folders,
 * and the list order is whatever the user arranged.
 */
class ShelfStore(context: Context, private val mode: MediaMode) {

    private val prefs = context.getSharedPreferences("local_reel_shelf", Context.MODE_PRIVATE)
    private val key = if (mode == MediaMode.VIDEO) "shelf_video" else "shelf_image"

    /** True once the user's shelf exists (even if they emptied it). */
    fun isSeeded(): Boolean = prefs.contains(key)

    /**
     * Reads the saved shelf. When nothing is stored yet, fills it from [discover]
     * so the shelf opens with everything that was already in the library.
     */
    fun loadOrSeed(discover: () -> List<String>): MutableList<ShelfNode> {
        val raw = prefs.getString(key, null)
        if (raw == null) {
            val seeded = mutableListOf<ShelfNode>()
            discover().forEach { seeded.add(ShelfNode.Folder(it)) }
            save(seeded)
            return seeded
        }
        return parse(raw)
    }

    fun save(nodes: List<ShelfNode>) {
        val array = JSONArray()
        nodes.forEach { node ->
            when (node) {
                is ShelfNode.Folder -> array.put(
                    JSONObject()
                        .put("t", "f")
                        .put("p", node.path)
                        .put("w", node.spanW)
                        .put("h", node.spanH)
                        .put("cvs", JSONArray(node.covers))
                        .put("sc", node.singleCover)
                        .put("cc", node.coverCols)
                        .put("cr", node.coverRows)
                        .put(
                            "crops",
                            JSONArray().apply { node.crops.forEach { put(it.toJson()) } }
                        )
                        .apply { node.alias?.let { put("a", it) } }
                )
                is ShelfNode.Collection -> array.put(
                    JSONObject()
                        .put("t", "c")
                        .put("id", node.id)
                        .put("n", node.name)
                        .put("f", JSONArray(node.folders))
                        .put("w", node.spanW)
                        .put("h", node.spanH)
                        .put("cvs", JSONArray(node.covers))
                        .put("sc", node.singleCover)
                        .put("cc", node.coverCols)
                        .put("cr", node.coverRows)
                    .put(
                        "crops",
                        JSONArray().apply { node.crops.forEach { put(it.toJson()) } }
                    )
                )
            }
        }
        prefs.edit().putString(key, array.toString()).apply()
    }

    private fun parse(raw: String): MutableList<ShelfNode> {
        val out = mutableListOf<ShelfNode>()
        runCatching {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                when (obj.optString("t")) {
                    "f" -> {
                        val path = obj.optString("p")
                        if (path.isNotBlank()) {
                            val covers = mutableListOf<String>()
                            obj.optJSONArray("cvs")?.let { arr ->
                                for (j in 0 until arr.length()) {
                                    val p = arr.optString(j)
                                    if (p.isNotBlank()) covers.add(p)
                                }
                            }
                            val crops = mutableListOf<CropSpec>()
                            obj.optJSONArray("crops")?.let { arr ->
                                for (j in 0 until arr.length()) {
                                    crops.add(CropSpec.from(arr.optJSONObject(j)))
                                }
                            }
                            out.add(
                                ShelfNode.Folder(
                                    path = path,
                                    alias = obj.optString("a").takeIf { it.isNotBlank() },
                                    spanW = obj.optInt("w", 1).coerceIn(1, 3),
                                    spanH = obj.optInt("h", 1).coerceIn(1, 3),
                                    covers = covers,
                                    crops = crops,
                                    singleCover = obj.optBoolean("sc", false),
                                    coverCols = obj.optInt("cc", 0).coerceIn(0, 3),
                                    coverRows = obj.optInt("cr", 0).coerceIn(0, 3)
                                )
                            )
                        }
                    }
                    "c" -> {
                        val id = obj.optString("id")
                        val folders = mutableListOf<String>()
                        val arr = obj.optJSONArray("f")
                        if (arr != null) {
                            for (j in 0 until arr.length()) {
                                val p = arr.optString(j)
                                if (p.isNotBlank()) folders.add(p)
                            }
                        }
                        if (id.isNotBlank()) {
                            // 旧版只存了一张 "cv"，读进来当作第一张，别让老书架丢封面。
                            val covers = mutableListOf<String>()
                            val coverArr = obj.optJSONArray("cvs")
                            if (coverArr != null) {
                                for (j in 0 until coverArr.length()) {
                                    val p = coverArr.optString(j)
                                    if (p.isNotBlank()) covers.add(p)
                                }
                            }
                            if (covers.isEmpty()) {
                                obj.optString("cv").takeIf { it.isNotBlank() }?.let { covers.add(it) }
                            }
                            val crops = mutableListOf<CropSpec>()
                            val cropArr = obj.optJSONArray("crops")
                            if (cropArr != null) {
                                for (j in 0 until cropArr.length()) {
                                    crops.add(CropSpec.from(cropArr.optJSONObject(j)))
                                }
                            }
                            out.add(
                                ShelfNode.Collection(
                                    id = id,
                                    name = obj.optString("n").ifBlank { "收纳夹" },
                                    folders = folders,
                                    covers = covers,
                                    crops = crops,
                                    singleCover = obj.optBoolean("sc", false),
                                    spanW = obj.optInt("w", 1).coerceIn(1, 3),
                                    spanH = obj.optInt("h", 1).coerceIn(1, 3),
                                    coverCols = obj.optInt("cc", 0).coerceIn(0, 3),
                                    coverRows = obj.optInt("cr", 0).coerceIn(0, 3)
                                )
                            )
                        }
                    }
                }
            }
        }
        return out
    }

    fun newCollectionId(): String = "c" + System.currentTimeMillis().toString(36)

    // ---------- collapsible sections ----------

    fun collapsedGroups(): Set<ShelfGroup> {
        val out = mutableSetOf<ShelfGroup>()
        if (prefs.getBoolean(keyCollapsedCollection, false)) out.add(ShelfGroup.COLLECTION)
        if (prefs.getBoolean(keyCollapsedFolder, false)) out.add(ShelfGroup.FOLDER)
        return out
    }

    fun setCollapsed(group: ShelfGroup, collapsed: Boolean) {
        prefs.edit().putBoolean(
            if (group == ShelfGroup.COLLECTION) keyCollapsedCollection else keyCollapsedFolder,
            collapsed
        ).apply()
    }

    private val keyCollapsedCollection: String get() = "$key.collapsed.collection"
    private val keyCollapsedFolder: String get() = "$key.collapsed.folder"

    // ---------- folder covers ----------

    /**
     * 用户给某个文件夹挑的封面：路径 → 应用私有目录里的副本。
     *
     * 单独存一张表而不是挂在 [ShelfNode.Folder] 上，是因为同一个文件夹既可能摆在书架上，
     * 也可能被收进收纳夹，两种位置都要能换封面，也得让收纳夹那张自动封面跟着一起变。
     */
    fun folderCovers(): Map<String, String> {
        // 解析结果缓存一份：每张卡片绑定都会问一次，几十个文件夹就是几十次 JSON 解析。
        folderCoverCache?.let { return it }
        val raw = prefs.getString(keyFolderCovers, null)
        if (raw == null) {
            folderCoverCache = emptyMap()
            return emptyMap()
        }
        val obj = runCatching { JSONObject(raw) }.getOrNull()
        if (obj == null) {
            folderCoverCache = emptyMap()
            return emptyMap()
        }
        val out = LinkedHashMap<String, String>()
        obj.keys().forEach { path ->
            obj.optString(path).takeIf { it.isNotBlank() }?.let { out[path] = it }
        }
        folderCoverCache = out
        return out
    }

    private var folderCoverCache: Map<String, String>? = null

    fun folderCover(path: String): File? {
        val stored = folderCovers()[path] ?: return null
        val file = File(stored)
        return if (file.isFile) file else null
    }

    /** 传 null 就是恢复默认（取文件夹里的第一张）。 */
    fun setFolderCover(path: String, cover: String?) {
        val map = LinkedHashMap(folderCovers())
        if (cover.isNullOrBlank()) map.remove(path) else map[path] = cover
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        prefs.edit().putString(keyFolderCovers, obj.toString()).apply()
        folderCoverCache = map
    }

    private val keyFolderCovers: String get() = "$key.folder_covers"

    companion object {
        /** Folders worth showing: existing directory, not nested inside another shelf entry. */
        fun existingFolder(path: String): File? {
            val dir = File(path)
            return if (dir.exists() && dir.isDirectory) dir else null
        }
    }
}

// ---------- 封面网格：收纳夹和图集共用一套 ----------
//
// 收纳夹是「一组图集」，图集是「一个文件夹」。两者在书架上都是一张卡片、
// 都可以占 1..3 × 1..3 格、也都可以铺好几张封面，所以封面相关的读写全部走这里，
// 免得每个功能都写两遍 when。

/** 卡片占几列。 */
val ShelfNode.coverSpanW: Int
    get() = when (this) {
        is ShelfNode.Folder -> spanW
        is ShelfNode.Collection -> spanW
    }.coerceIn(1, 3)

/** 卡片占几行。 */
val ShelfNode.coverSpanH: Int
    get() = when (this) {
        is ShelfNode.Folder -> spanH
        is ShelfNode.Collection -> spanH
    }.coerceIn(1, 3)

/** 自定义封面路径（可直接增删）。 */
val ShelfNode.coverPaths: MutableList<String>
    get() = when (this) {
        is ShelfNode.Folder -> covers
        is ShelfNode.Collection -> covers
    }

/** 每张封面的取景参数，和 [coverPaths] 一一对应。 */
val ShelfNode.coverSpecs: MutableList<CropSpec>
    get() = when (this) {
        is ShelfNode.Folder -> crops
        is ShelfNode.Collection -> crops
    }

/** 用户明确选了「一张铺满」。 */
var ShelfNode.coverSingle: Boolean
    get() = when (this) {
        is ShelfNode.Folder -> singleCover
        is ShelfNode.Collection -> singleCover
    }
    set(value) {
        when (this) {
            is ShelfNode.Folder -> singleCover = value
            is ShelfNode.Collection -> singleCover = value
        }
    }

/** 封面网格列数，0 = 跟着卡片走。 */
var ShelfNode.coverGridCols: Int
    get() = when (this) {
        is ShelfNode.Folder -> coverCols
        is ShelfNode.Collection -> coverCols
    }
    set(value) {
        when (this) {
            is ShelfNode.Folder -> coverCols = value
            is ShelfNode.Collection -> coverCols = value
        }
    }

/** 封面网格行数，0 = 跟着卡片走。 */
var ShelfNode.coverGridRows: Int
    get() = when (this) {
        is ShelfNode.Folder -> coverRows
        is ShelfNode.Collection -> coverRows
    }
    set(value) {
        when (this) {
            is ShelfNode.Folder -> coverRows = value
            is ShelfNode.Collection -> coverRows = value
        }
    }

/** 封面实际按几列几行铺。 */
val ShelfNode.coverGridSize: Pair<Int, Int>
    get() {
        val cols = coverGridCols.takeIf { it in 1..3 } ?: coverSpanW
        val rows = coverGridRows.takeIf { it in 1..3 } ?: coverSpanH
        return cols.coerceIn(1, 3) to rows.coerceIn(1, 3)
    }

/** 几乘几就是几张封面。 */
val ShelfNode.coverSlotCount: Int
    get() {
        val (cols, rows) = coverGridSize
        return (cols * rows).coerceIn(1, 9)
    }

/** 书架上的唯一键：收纳夹用 id，图集用路径。 */
val ShelfNode.coverKey: String
    get() = when (this) {
        is ShelfNode.Folder -> path
        is ShelfNode.Collection -> id
    }

/** 卡片上显示的名字。 */
val ShelfNode.coverTitle: String
    get() = when (this) {
        is ShelfNode.Folder -> alias?.takeIf { it.isNotBlank() }
            ?: File(path).name.ifEmpty { path }
        is ShelfNode.Collection -> name
    }

/** 这个节点自己包含哪些文件夹：图集就是它自己，收纳夹是里面那几本。 */
fun ShelfNode.selfFolders(): List<File> = when (this) {
    is ShelfNode.Folder -> listOfNotNull(ShelfStore.existingFolder(path))
    is ShelfNode.Collection -> folders.mapNotNull { ShelfStore.existingFolder(it) }
}
