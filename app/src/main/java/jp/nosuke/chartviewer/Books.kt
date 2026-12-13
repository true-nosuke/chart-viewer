package jp.nosuke.chartviewer

import android.net.Uri

/*
 * 仕様書 v0.5 §3: 教材表・URL の読み取りと組み立て・問題コード。
 * ページの中身は読まず、URL だけで教材・ページ・問題を特定する（層A）。
 */

enum class Family { CHART, SUCCEED, OTHER }

data class Book(val id: String, val short: String, val family: Family)

object Books {
    val list = listOf(
        Book("S22MHCB1A_sc", "青IA", Family.CHART),
        Book("S23MHCB2B_sc", "青IIB", Family.CHART),
        Book("S24MHCB3_sc", "青III", Family.CHART),
        Book("S24MHCBCV_sc", "青Cベ", Family.CHART),
        Book("S24MHCBCC_sc", "青C複式", Family.CHART),
        Book("S22MHMSC1A_s", "サIA", Family.SUCCEED),
        Book("S23MHMSC2B_sc", "サIIB", Family.SUCCEED),
        Book("S24MHMSC3_sc", "サIII", Family.SUCCEED),
        Book("S24MHMSCCV_sc", "サCベ", Family.SUCCEED),
        Book("S24MHMSCCC_sc", "サC複式", Family.SUCCEED),
    )

    /** 実地で確認できた問題コードの接頭辞（それ以外は学習か推定） */
    private val seedPrefix = mapOf(
        "S22MHCB1A_sc" to "22MHCB1",
        "S22MHMSC1A_s" to "22MHESC1",
        "S24MHMSC3_sc" to "24MHMSC3",
    )

    /** 確認済みの種別。左から「文字・名前・短い名前」 */
    data class ProblemType(val letter: String, val name: String, val short: String)

    private val knownTypes = mapOf(
        Family.CHART to listOf(ProblemType("R", "基本例題", "例"), ProblemType("P", "練習", "練")),
        Family.SUCCEED to listOf(ProblemType("r", "重要例題", "重例"), ProblemType("m", "A・B問題", "")),
    )

    fun find(id: String?) = list.firstOrNull { it.id == id }

    fun family(id: String?): Family = find(id)?.family ?: when {
        id == null -> Family.OTHER
        id.contains("CB") -> Family.CHART
        id.contains("SC") -> Family.SUCCEED
        else -> Family.OTHER
    }

    fun short(id: String?, fallback: String = "教材"): String = find(id)?.short ?: id ?: fallback

    fun icon(id: String?): Int = when (family(id)) {
        Family.CHART -> R.drawable.fav_chart
        Family.SUCCEED -> R.drawable.fav_succeed
        Family.OTHER -> R.drawable.fav_sviewer
    }

    fun seedOrGuessPrefix(id: String): String? {
        seedPrefix[id]?.let { return it }
        val m = Regex("^S(\\d{2})MH(CB|MSC)(\\w+?)_").find(id) ?: return null
        val (yy, fam, subj) = m.destructured
        return yy + "MH" + fam + subj.first()
    }

    /** 教材の種別一覧（確認済み＋学習した文字） */
    fun types(id: String, learnedLetters: Collection<String>): List<ProblemType> {
        val base = knownTypes[family(id)].orEmpty()
        val extra = learnedLetters.filter { l -> base.none { it.letter == l } }.sorted()
            .map { ProblemType(it, "種別 $it", it) }
        return base + extra
    }

    fun type(id: String?, letter: String): ProblemType =
        knownTypes[family(id)]?.firstOrNull { it.letter == letter } ?: ProblemType(letter, "種別 $letter", letter)
}

object Codes {
    private val re = Regex("^(.*?)([A-Za-z])(\\d{3})$")

    data class Parts(val prefix: String, val letter: String, val number: Int)

    fun split(code: String?): Parts? {
        val m = re.find(code ?: return null) ?: return null
        val (p, l, n) = m.destructured
        if (p.isEmpty()) return null
        return Parts(p, l, n.toInt())
    }

    fun build(prefix: String, letter: String, number: Int) = prefix + letter + number.toString().padStart(3, '0')

    /** 例: 「例10」「217」「重例10」 */
    fun shortLabel(bookId: String?, code: String): String {
        val p = split(code) ?: return code
        return Books.type(bookId, p.letter).short + p.number
    }

    /** 例: 「青IA 例10」 */
    fun label(bookId: String?, code: String) = Books.short(bookId) + " " + shortLabel(bookId, code)
}

enum class Kind { SHELF, VIEWER, SLIDE, LOGIN, OTHER, EXTERNAL }

data class Loc(val kind: Kind, val bookId: String? = null, val internalPage: Int? = null, val code: String? = null) {
    /** 見開き左ページの印刷ページ番号（2 × 内部番号 − 4） */
    val printPage: Int? get() = internalPage?.let { 2 * it - 4 }
}

object Urls {
    private const val BASE = "https://sviewer.jp/books/"
    const val SHELF = BASE + "bookshelf.html"

    fun parse(url: String?): Loc {
        if (url.isNullOrBlank()) return Loc(Kind.OTHER)
        val u = Uri.parse(url)
        if (!Domains.isSviewer(u.host)) return Loc(Kind.EXTERNAL)
        val path = u.path.orEmpty()
        val id = u.getQueryParameter("id")
        val page = Regex("(?:^|&)page=([^&]+)").find(u.fragment.orEmpty())?.groupValues?.get(1)
        return when {
            path.endsWith("/slide_viewer.html") -> Loc(Kind.SLIDE, id, code = page)
            path.endsWith("/viewer.html") -> Loc(Kind.VIEWER, id, internalPage = page?.toIntOrNull())
            path.endsWith("/bookshelf.html") -> Loc(Kind.SHELF)
            path.endsWith("/books/index.html") || path == "/books/" || path == "/books" -> Loc(Kind.LOGIN)
            else -> Loc(Kind.OTHER, id)
        }
    }

    fun viewer(bookId: String, printPage: Int? = null) =
        BASE + "viewer.html?id=$bookId&sub=ma" + (printPage?.let { "#page=page$it" } ?: "")

    fun slide(bookId: String, code: String) = BASE + "slide_viewer.html?id=$bookId&sub=ma#page=$code"

    /** 「画面」の区切り = パス＋教材ID（#page のページ送りは同じ画面） */
    fun screenKey(url: String?): String {
        val u = Uri.parse(url ?: return "")
        return (u.host ?: "") + (u.path ?: "") + "?" + (u.getQueryParameter("id") ?: "")
    }
}
