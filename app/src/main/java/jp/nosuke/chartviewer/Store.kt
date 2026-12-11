package jp.nosuke.chartviewer

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/*
 * 端末内DB（正）。仕様書 §9「ローカル優先」。
 * 保存するのはブックマーク・進捗・手書き・タブ構成・設定のみ。
 * ID/パスワード・Cookie・教材コンテンツはここに入れない（オンラインに出ないようにするため）。
 */

data class Bookmark(
    val id: String,
    var material: String,
    var number: String,
    var memo: String,
    var url: String,
    var updatedAt: Long,
    var deleted: Boolean = false,
)

data class Progress(
    val material: String,
    var lastNumber: String,
    var note: String,
    var updatedAt: Long,
    var deleted: Boolean = false,
)

/** points は (x, y) を 0..1 に正規化して交互に並べたもの。画像ではなく座標で保存する。 */
class Stroke(val color: Int, val widthDp: Float, val points: FloatArray)

data class Ink(val pageKey: String, var strokes: MutableList<Stroke>, var updatedAt: Long)

data class TabState(
    val id: String = UUID.randomUUID().toString(),
    var title: String,
    var url: String,
    var customTitle: Boolean = false,
)

class Store(context: Context) {
    companion object {
        const val FORMAT_VERSION = 1
    }

    private val file = File(context.filesDir, "store.json")

    val bookmarks = LinkedHashMap<String, Bookmark>()
    val progress = LinkedHashMap<String, Progress>()
    val ink = HashMap<String, Ink>()

    var tabs: MutableList<TabState> = mutableListOf()
    var activeTab = 0
    var sessionUpdatedAt = 0L

    private var settings = JSONObject()
    private var settingsUpdatedAt = 0L

    /** 保存のたびに呼ばれる（同期のアップロード予約に使う） */
    var onChanged: (() -> Unit)? = null

    fun load() {
        if (!file.exists()) return
        runCatching { mergeFrom(JSONObject(file.readText())) }
    }

    fun save(notify: Boolean = true) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(toJson().toString())
        tmp.renameTo(file)
        if (notify) onChanged?.invoke()
    }

    // ---------- 設定（端末間で同期するもの） ----------

    fun getBool(key: String, def: Boolean = false) = settings.optBoolean(key, def)
    fun getString(key: String, def: String = "") = settings.optString(key, def)

    fun setSetting(key: String, value: Any) {
        settings.put(key, value)
        settingsUpdatedAt = System.currentTimeMillis()
        save()
    }

    // ---------- 便利関数 ----------

    fun liveBookmarks(): List<Bookmark> =
        bookmarks.values.filter { !it.deleted }
            .sortedWith(compareBy<Bookmark> { it.material }.thenBy { numberSortKey(it.number) })

    fun liveProgress(): List<Progress> =
        progress.values.filter { !it.deleted }.sortedBy { it.material }

    fun materials(): List<String> =
        (bookmarks.values.filter { !it.deleted }.map { it.material } +
            progress.values.filter { !it.deleted }.map { it.material } +
            tabs.filter { it.customTitle }.map { it.title })
            .filter { it.isNotBlank() }.distinct().sorted()

    fun putBookmark(b: Bookmark) {
        b.updatedAt = System.currentTimeMillis()
        bookmarks[b.id] = b
        save()
    }

    fun deleteBookmark(id: String) {
        bookmarks[id]?.let { it.deleted = true; it.updatedAt = System.currentTimeMillis() }
        save()
    }

    fun putProgress(material: String, number: String, note: String) {
        progress[material] = Progress(material, number, note, System.currentTimeMillis())
        save()
    }

    fun deleteProgress(material: String) {
        progress[material]?.let { it.deleted = true; it.updatedAt = System.currentTimeMillis() }
        save()
    }

    fun putInk(pageKey: String, strokes: List<Stroke>) {
        ink[pageKey] = Ink(pageKey, strokes.toMutableList(), System.currentTimeMillis())
        save()
    }

    // ---------- JSON ----------

    fun toJson(): JSONObject {
        val root = JSONObject()
        root.put("version", FORMAT_VERSION)
        root.put("bookmarks", JSONArray().apply {
            bookmarks.values.forEach { b ->
                put(JSONObject().apply {
                    put("id", b.id); put("material", b.material); put("number", b.number)
                    put("memo", b.memo); put("url", b.url); put("updatedAt", b.updatedAt)
                    put("deleted", b.deleted)
                })
            }
        })
        root.put("progress", JSONArray().apply {
            progress.values.forEach { p ->
                put(JSONObject().apply {
                    put("material", p.material); put("lastNumber", p.lastNumber)
                    put("note", p.note); put("updatedAt", p.updatedAt); put("deleted", p.deleted)
                })
            }
        })
        root.put("ink", JSONArray().apply {
            ink.values.forEach { i ->
                put(JSONObject().apply {
                    put("pageKey", i.pageKey); put("updatedAt", i.updatedAt)
                    put("strokes", JSONArray().apply {
                        i.strokes.forEach { s ->
                            put(JSONObject().apply {
                                put("c", s.color); put("w", s.widthDp.toDouble())
                                put("p", JSONArray().apply {
                                    s.points.forEach { v -> put(Math.round(v * 10000.0) / 10000.0) }
                                })
                            })
                        }
                    })
                })
            }
        })
        root.put("session", JSONObject().apply {
            put("updatedAt", sessionUpdatedAt)
            put("active", activeTab)
            put("tabs", JSONArray().apply {
                tabs.forEach { t ->
                    put(JSONObject().apply {
                        put("id", t.id); put("title", t.title); put("url", t.url)
                        put("customTitle", t.customTitle)
                    })
                }
            })
        })
        root.put("settings", JSONObject().apply {
            put("updatedAt", settingsUpdatedAt)
            put("values", settings)
        })
        return root
    }

    /**
     * レコード単位の last-write-wins でマージする。
     * @return 取り込んだ分類（"bookmarks" / "progress" / "ink" / "session" / "settings"）
     */
    fun mergeFrom(root: JSONObject): Set<String> {
        val changed = HashSet<String>()
        if (root.optInt("version", 1) > FORMAT_VERSION) return changed // 新しすぎる形式は触らない

        root.optJSONArray("bookmarks")?.forEachObject { o ->
            val b = Bookmark(
                o.getString("id"), o.optString("material"), o.optString("number"),
                o.optString("memo"), o.optString("url"), o.optLong("updatedAt"),
                o.optBoolean("deleted"),
            )
            val cur = bookmarks[b.id]
            if (cur == null || b.updatedAt > cur.updatedAt) { bookmarks[b.id] = b; changed += "bookmarks" }
        }
        root.optJSONArray("progress")?.forEachObject { o ->
            val p = Progress(
                o.getString("material"), o.optString("lastNumber"), o.optString("note"),
                o.optLong("updatedAt"), o.optBoolean("deleted"),
            )
            val cur = progress[p.material]
            if (cur == null || p.updatedAt > cur.updatedAt) { progress[p.material] = p; changed += "progress" }
        }
        root.optJSONArray("ink")?.forEachObject { o ->
            val key = o.getString("pageKey")
            val at = o.optLong("updatedAt")
            val cur = ink[key]
            if (cur == null || at > cur.updatedAt) {
                val strokes = mutableListOf<Stroke>()
                o.optJSONArray("strokes")?.forEachObject { s ->
                    val arr = s.optJSONArray("p") ?: JSONArray()
                    val pts = FloatArray(arr.length()) { arr.optDouble(it).toFloat() }
                    strokes += Stroke(s.optInt("c"), s.optDouble("w", 3.0).toFloat(), pts)
                }
                ink[key] = Ink(key, strokes, at)
                changed += "ink"
            }
        }
        root.optJSONObject("session")?.let { s ->
            val at = s.optLong("updatedAt")
            if (at > sessionUpdatedAt) {
                val list = mutableListOf<TabState>()
                s.optJSONArray("tabs")?.forEachObject { t ->
                    list += TabState(
                        t.optString("id", UUID.randomUUID().toString()), t.optString("title"),
                        t.optString("url"), t.optBoolean("customTitle"),
                    )
                }
                tabs = list
                activeTab = s.optInt("active")
                sessionUpdatedAt = at
                changed += "session"
            }
        }
        root.optJSONObject("settings")?.let { s ->
            val at = s.optLong("updatedAt")
            if (at > settingsUpdatedAt) {
                settings = s.optJSONObject("values") ?: JSONObject()
                settingsUpdatedAt = at
                changed += "settings"
            }
        }
        return changed
    }

    private inline fun JSONArray.forEachObject(f: (JSONObject) -> Unit) {
        for (i in 0 until length()) optJSONObject(i)?.let { runCatching { f(it) } }
    }

    /** "164" < "1000"、"例題12" などは数字部分で並べる */
    private fun numberSortKey(n: String): String {
        val digits = Regex("\\d+").find(n)?.value ?: return "~$n"
        return digits.padStart(8, '0') + n
    }
}
