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

/** 1回分の記録（日付と ⭕🔺❌） */
data class MarkEntry(val date: String, val mark: String)

/** 問題（小問）ごとの記録。id = "教材名|番号|小問"（例: "青チャートIA|164|(2)"） */
class ProblemRecord(
    val id: String,
    var material: String,
    var number: String,
    var sub: String,
    var entries: MutableList<MarkEntry>,
    var updatedAt: Long,
    var deleted: Boolean = false,
)

/** 紙面上に置いた進捗ボタン。anchor はページ内の要素を特定する情報（progress.js が作る JSON） */
class Pin(
    val id: String,
    var material: String,
    var number: String,
    var subs: List<String>,
    var url: String,
    var page: String,
    var anchor: String,
    var x: Double,
    var y: Double,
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
    val problems = LinkedHashMap<String, ProblemRecord>()
    val pins = LinkedHashMap<String, Pin>()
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

    fun livePins(): List<Pin> = pins.values.filter { !it.deleted }

    fun liveProblems(): List<ProblemRecord> =
        problems.values.filter { !it.deleted && it.entries.isNotEmpty() }
            .sortedWith(compareBy<ProblemRecord> { it.material }.thenBy { numberSortKey(it.number) }.thenBy { it.sub })

    fun materials(): List<String> =
        (bookmarks.values.filter { !it.deleted }.map { it.material } +
            pins.values.filter { !it.deleted }.map { it.material } +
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

    /** 今日の記録を付ける。同じ日に付け直したら上書き（押し間違い対策） */
    fun addMark(id: String, material: String, number: String, sub: String, mark: String) {
        val today = java.time.LocalDate.now().toString()
        val r = problems[id]?.takeIf { !it.deleted }
            ?: ProblemRecord(id, material, number, sub, mutableListOf(), 0)
        if (r.entries.lastOrNull()?.date == today) r.entries.removeAt(r.entries.size - 1)
        r.entries.add(MarkEntry(today, mark))
        while (r.entries.size > 50) r.entries.removeAt(0)
        r.updatedAt = System.currentTimeMillis()
        problems[id] = r
        save()
    }

    fun undoMark(id: String) {
        val r = problems[id] ?: return
        if (r.entries.isEmpty()) return
        r.entries.removeAt(r.entries.size - 1)
        r.updatedAt = System.currentTimeMillis()
        save()
    }

    fun putPin(p: Pin) {
        p.updatedAt = System.currentTimeMillis()
        pins[p.id] = p
        save()
    }

    fun deletePin(id: String) {
        pins[id]?.let { it.deleted = true; it.updatedAt = System.currentTimeMillis() }
        save()
    }

    /** progress.js に渡す状態 */
    fun progressState(pinMode: Boolean): String {
        val pinArr = JSONArray()
        livePins().forEach { p ->
            pinArr.put(JSONObject().apply {
                put("id", p.id); put("material", p.material); put("number", p.number)
                put("subs", JSONArray(p.subs)); put("page", p.page)
                put("anchor", runCatching { JSONObject(p.anchor) }.getOrDefault(JSONObject()))
                put("x", p.x); put("y", p.y)
            })
        }
        val rec = JSONObject()
        problems.values.filter { !it.deleted && it.entries.isNotEmpty() }.forEach { r ->
            rec.put(r.id, JSONArray().apply {
                r.entries.asReversed().take(5).forEach { e ->
                    put(JSONObject().put("d", shortDate(e.date)).put("m", e.mark))
                }
            })
        }
        return JSONObject()
            .put("t", "state").put("pinMode", pinMode)
            .put("today", shortDate(java.time.LocalDate.now().toString()))
            .put("pins", pinArr).put("records", rec)
            .toString()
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
        root.put("problems", JSONArray().apply {
            problems.values.forEach { r ->
                put(JSONObject().apply {
                    put("id", r.id); put("material", r.material); put("number", r.number); put("sub", r.sub)
                    put("updatedAt", r.updatedAt); put("deleted", r.deleted)
                    put("entries", JSONArray().apply {
                        r.entries.forEach { e -> put(JSONObject().put("date", e.date).put("mark", e.mark)) }
                    })
                })
            }
        })
        root.put("pins", JSONArray().apply {
            pins.values.forEach { p ->
                put(JSONObject().apply {
                    put("id", p.id); put("material", p.material); put("number", p.number)
                    put("subs", JSONArray(p.subs)); put("url", p.url); put("page", p.page)
                    put("anchor", p.anchor); put("x", p.x); put("y", p.y)
                    put("updatedAt", p.updatedAt); put("deleted", p.deleted)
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
        root.optJSONArray("problems")?.forEachObject { o ->
            val entries = mutableListOf<MarkEntry>()
            o.optJSONArray("entries")?.forEachObject { e -> entries += MarkEntry(e.optString("date"), e.optString("mark")) }
            val r = ProblemRecord(
                o.getString("id"), o.optString("material"), o.optString("number"), o.optString("sub"),
                entries, o.optLong("updatedAt"), o.optBoolean("deleted"),
            )
            val cur = problems[r.id]
            if (cur == null || r.updatedAt > cur.updatedAt) { problems[r.id] = r; changed += "problems" }
        }
        root.optJSONArray("pins")?.forEachObject { o ->
            val subsArr = o.optJSONArray("subs") ?: JSONArray()
            val p = Pin(
                o.getString("id"), o.optString("material"), o.optString("number"),
                List(subsArr.length()) { subsArr.optString(it) },
                o.optString("url"), o.optString("page"), o.optString("anchor", "{}"),
                o.optDouble("x"), o.optDouble("y"), o.optLong("updatedAt"), o.optBoolean("deleted"),
            )
            val cur = pins[p.id]
            if (cur == null || p.updatedAt > cur.updatedAt) { pins[p.id] = p; changed += "pins" }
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

    /** "2026-12-11" → "12/11" */
    fun shortDate(iso: String): String {
        val parts = iso.split("-")
        return if (parts.size == 3) "${parts[1].toInt()}/${parts[2].toInt()}" else iso
    }

    /** "164" < "1000"、"例題12" などは数字部分で並べる */
    fun numberSortKey(n: String): String {
        val digits = Regex("\\d+").find(n)?.value ?: return "~$n"
        return digits.padStart(8, '0') + n
    }
}
