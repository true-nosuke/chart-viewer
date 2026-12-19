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
    /** v0.5: 開くときはこれらから URL を組み立てる（code があればスライド、なければ紙面の印刷ページ） */
    var bookId: String = "",
    var code: String = "",
    var page: Int = 0,
)

/** v0.5: 問題コード → 紙面の見開き（左ページの印刷ページ番号） */
class CodePage(val code: String, var bookId: String, var page: Int, var updatedAt: Long, var deleted: Boolean = false)

/** しおり。教材ごとに5色（slot 0〜4）、紙面の見開き（左ページの印刷ページ番号）に挟む */
class Shiori(val bookId: String, val slot: Int, var page: Int, var updatedAt: Long, var deleted: Boolean = false) {
    val key get() = "$bookId#$slot"
}

/** v0.5: 教材ごとに学習した問題コードの接頭辞と種別の文字 */
class Learned(val bookId: String, var prefix: String, val letters: MutableSet<String>, var updatedAt: Long)

/** 復習リストの1件 */
class ReviewItem(val record: ProblemRecord, val due: java.time.LocalDate)

/** 1回分の記録（日付と ⭕🔺❌） */
data class MarkEntry(val date: String, val mark: String)

/**
 * 問題（小問）ごとの記録。
 * v0.5: id = 問題コード＋小問（例: "22MHCB1R010(2)"）、material = 教材ID、number = 問題コード。
 * v0.4 以前: id = "教材名|番号|小問"（旧形式として残す）。
 */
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
    val codePages = LinkedHashMap<String, CodePage>()
    val subCounts = LinkedHashMap<String, Pair<Int, Long>>()
    val learned = LinkedHashMap<String, Learned>()
    val shiori = LinkedHashMap<String, Shiori>()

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

    /** progress.js（層B）に渡す状態。ボタン（チップ）ごとの記録ID と表示名はアプリ側で決める */
    fun progressState(pinMode: Boolean): String {
        val pinArr = JSONArray()
        livePins().forEach { p ->
            val isNew = Codes.split(p.number) != null && p.material.startsWith("S")
            val anchor = runCatching { JSONObject(p.anchor) }.getOrDefault(JSONObject())
            // 問題アイコンの左に置くボタンは、問題名を省いて記録だけを出す
            val besideIcon = anchor.optString("align") in setOf("right", "below")
            val chips = JSONArray()
            (if (isNew) subsOf(p.number) else p.subs.ifEmpty { listOf("") }).forEachIndexed { i, sub ->
                val id = if (isNew) recordId(p.number, sub) else "${p.material}|${p.number}|$sub"
                val head = if (besideIcon) "" else if (isNew) Codes.shortLabel(p.material, p.number) else p.number
                chips.put(JSONObject().put("id", id).put("label", if (i == 0) head + sub else sub))
            }
            pinArr.put(JSONObject().apply {
                put("id", p.id); put("title", if (isNew) Codes.label(p.material, p.number) else p.material + " " + p.number)
                put("chips", chips); put("page", p.page); put("code", if (isNew) p.number else "")
                put("anchor", anchor)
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
            .put("subs", JSONObject().apply { subCounts.forEach { (c, v) -> put(c, v.first) } })
            .toString()
    }

    // ---------- v0.5: 問題コード ----------

    fun recordId(code: String, sub: String) = code + sub

    fun isLegacy(r: ProblemRecord) = r.id.contains("|")

    /** 小問の一覧。0/1 なら [""]（分けない） */
    fun subsOf(code: String): List<String> {
        val n = subCounts[code]?.first ?: 0
        return if (n >= 2) (1..n).map { "($it)" } else listOf("")
    }

    fun setSubCount(code: String, n: Int) {
        subCounts[code] = n.coerceIn(0, 20) to System.currentTimeMillis()
        save()
    }

    fun markCode(bookId: String, code: String, sub: String, mark: String) =
        addMark(recordId(code, sub), bookId, code, sub, mark)

    fun latestEntry(id: String): MarkEntry? = problems[id]?.takeIf { !it.deleted }?.entries?.lastOrNull()

    fun learn(bookId: String, code: String) {
        val p = Codes.split(code) ?: return
        val cur = learned[bookId]
        if (cur != null && cur.prefix == p.prefix && p.letter in cur.letters) return
        val l = cur ?: Learned(bookId, p.prefix, mutableSetOf(), 0)
        l.prefix = p.prefix
        l.letters += p.letter
        l.updatedAt = System.currentTimeMillis()
        learned[bookId] = l
        save()
    }

    fun prefixFor(bookId: String): String? = learned[bookId]?.prefix ?: Books.seedOrGuessPrefix(bookId)

    fun isPrefixLearned(bookId: String) = learned.containsKey(bookId)

    fun typesFor(bookId: String) = Books.types(bookId, learned[bookId]?.letters.orEmpty())

    fun putCodePage(code: String, bookId: String, page: Int) {
        val cur = codePages[code]
        if (cur != null && !cur.deleted && cur.page == page && cur.bookId == bookId) return
        codePages[code] = CodePage(code, bookId, page, System.currentTimeMillis())
        save()
    }

    fun deleteCodePage(code: String) {
        codePages[code]?.let { it.deleted = true; it.updatedAt = System.currentTimeMillis() }
        save()
    }

    /** 見開き（左ページ = leftPage）に紐づいた問題コード */
    fun codesOnSpread(bookId: String, leftPage: Int): List<String> =
        codePages.values.filter { !it.deleted && it.bookId == bookId && (it.page == leftPage || it.page == leftPage + 1) }
            .map { it.code }.sortedWith(compareBy({ Codes.split(it)?.letter }, { Codes.split(it)?.number }))

    /** 前後の見開きに紐づいた番号から、この見開きにありそうな番号を推定する（最大6件） */
    fun guessCodesOnSpread(bookId: String, leftPage: Int, letter: String): List<String> {
        val prefix = prefixFor(bookId) ?: return emptyList()
        val same = codePages.values.filter { !it.deleted && it.bookId == bookId }
            .mapNotNull { cp -> Codes.split(cp.code)?.takeIf { it.letter == letter }?.let { cp to it } }
        val before = same.filter { it.first.page < leftPage }.maxOfOrNull { it.second.number } ?: return emptyList()
        val after = same.filter { it.first.page > leftPage + 1 }.minOfOrNull { it.second.number } ?: (before + 7)
        val mapped = codesOnSpread(bookId, leftPage).toSet()
        return ((before + 1) until minOf(after, before + 7))
            .map { Codes.build(prefix, letter, it) }.filter { it !in mapped }
    }

    // ---------- しおり ----------

    /** 教材の5色のしおり（無い色は null） */
    fun shioriOf(bookId: String): List<Shiori?> =
        (0 until 5).map { i -> shiori["$bookId#$i"]?.takeIf { !it.deleted } }

    fun putShiori(bookId: String, slot: Int, page: Int) {
        shiori["$bookId#$slot"] = Shiori(bookId, slot, page, System.currentTimeMillis())
        save()
    }

    fun removeShiori(bookId: String, slot: Int) {
        shiori["$bookId#$slot"]?.let { it.deleted = true; it.updatedAt = System.currentTimeMillis() }
        save()
    }

    /** 今日 ⭕ を付けた数（演出用） */
    fun todayOkCount(): Int {
        val today = java.time.LocalDate.now().toString()
        return problems.values.count { r -> !r.deleted && r.entries.any { it.date == today && it.mark == "⭕" } }
    }

    /** 最後に記録した問題（「続きから」用） */
    fun lastRecorded(): ProblemRecord? =
        problems.values.filter { !it.deleted && !isLegacy(it) && it.entries.isNotEmpty() }.maxByOrNull { it.updatedAt }

    /**
     * §5.4 復習リスト。最新が ❌ → 1・3・7日後、🔺 → 3・7日後（❌🔺 が続いた回数で伸ばす）。
     * ❌🔺 のあとに初めて ⭕ → 14日後に一度確認。それ以外の ⭕ は対象外。
     */
    fun reviewItems(): List<ReviewItem> {
        val out = mutableListOf<ReviewItem>()
        for (r in problems.values) {
            if (r.deleted || isLegacy(r) || r.entries.isEmpty()) continue
            val last = r.entries.last()
            val lastDate = runCatching { java.time.LocalDate.parse(last.date) }.getOrNull() ?: continue
            val days: Long? = when (last.mark) {
                "❌", "🔺" -> {
                    val streak = r.entries.reversed().takeWhile { it.mark != "⭕" }.size
                    val steps = if (last.mark == "❌") listOf(1L, 3L, 7L) else listOf(3L, 7L)
                    steps[minOf(streak - 1, steps.size - 1)]
                }
                else -> {
                    val okStreak = r.entries.reversed().takeWhile { it.mark == "⭕" }.size
                    val hadMiss = r.entries.size > okStreak
                    if (hadMiss && okStreak == 1) 14L else null
                }
            }
            if (days != null) out += ReviewItem(r, lastDate.plusDays(days))
        }
        return out.sortedWith(compareBy({ it.due }, { it.record.id }))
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
                    put("deleted", b.deleted); put("bookId", b.bookId); put("code", b.code); put("page", b.page)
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
        root.put("codePages", JSONArray().apply {
            codePages.values.forEach { c ->
                put(JSONObject().put("code", c.code).put("bookId", c.bookId).put("page", c.page)
                    .put("updatedAt", c.updatedAt).put("deleted", c.deleted))
            }
        })
        root.put("subCounts", JSONArray().apply {
            subCounts.forEach { (code, v) -> put(JSONObject().put("code", code).put("n", v.first).put("updatedAt", v.second)) }
        })
        root.put("learned", JSONArray().apply {
            learned.values.forEach { l ->
                put(JSONObject().put("bookId", l.bookId).put("prefix", l.prefix)
                    .put("letters", JSONArray(l.letters.toList())).put("updatedAt", l.updatedAt))
            }
        })
        root.put("shiori", JSONArray().apply {
            shiori.values.forEach { h ->
                put(JSONObject().put("bookId", h.bookId).put("slot", h.slot).put("page", h.page)
                    .put("updatedAt", h.updatedAt).put("deleted", h.deleted))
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
                o.optBoolean("deleted"), o.optString("bookId"), o.optString("code"), o.optInt("page"),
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
        root.optJSONArray("codePages")?.forEachObject { o ->
            val c = CodePage(o.getString("code"), o.optString("bookId"), o.optInt("page"),
                o.optLong("updatedAt"), o.optBoolean("deleted"))
            val cur = codePages[c.code]
            if (cur == null || c.updatedAt > cur.updatedAt) { codePages[c.code] = c; changed += "codePages" }
        }
        root.optJSONArray("subCounts")?.forEachObject { o ->
            val code = o.getString("code"); val at = o.optLong("updatedAt")
            val cur = subCounts[code]
            if (cur == null || at > cur.second) { subCounts[code] = o.optInt("n") to at; changed += "subCounts" }
        }
        root.optJSONArray("learned")?.forEachObject { o ->
            val arr = o.optJSONArray("letters") ?: JSONArray()
            val l = Learned(o.getString("bookId"), o.optString("prefix"),
                MutableList(arr.length()) { arr.optString(it) }.toMutableSet(), o.optLong("updatedAt"))
            val cur = learned[l.bookId]
            if (cur == null || l.updatedAt > cur.updatedAt) { learned[l.bookId] = l; changed += "learned" }
        }
        root.optJSONArray("shiori")?.forEachObject { o ->
            val h = Shiori(o.getString("bookId"), o.optInt("slot"), o.optInt("page"), o.optLong("updatedAt"), o.optBoolean("deleted"))
            val cur = shiori[h.key]
            if (cur == null || h.updatedAt > cur.updatedAt) { shiori[h.key] = h; changed += "shiori" }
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
