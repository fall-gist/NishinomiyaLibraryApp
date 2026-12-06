package com.fallgist.nishinomiyalibrary.data.remote.licsxp.parser

import com.fallgist.nishinomiyalibrary.domain.model.SearchHit
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/**
 * 詳細検索の実行(や在庫状況の絞り込み)で1件だけ該当したとき、サイトは結果の表ではなく
 * その1件の書誌詳細の画面を直接返す(docs/design/fix-single-hit-and-sync-failure.md §1)。
 * その画面を1件の検索結果として読む。`tif_search_single_hit_detail.html` で固定する。
 */
object TifSingleHitParser {
    private const val screen = "tif_single_hit"

    /** 1件の結果と、所蔵の表の「帯出区分」の値(館内閲覧のみの判定用)。 */
    data class SingleHit(val hit: SearchHit, val lendClasses: List<String>)

    /**
     * 書誌詳細の画面か。`<title>` に「書誌詳細」を含み、hidden の `tilcod` が空でなく、
     * 結果一覧の表(summary=書誌一覧)が無いときだけ真。0件の画面(詳細検索の入力画面)・通常の結果一覧は偽。
     */
    fun isSingleHitDetail(html: String): Boolean {
        if (!html.contains("書誌詳細")) return false
        return isSingleHitDetail(Jsoup.parse(html))
    }

    private fun isSingleHitDetail(document: Document): Boolean {
        if (!document.title().contains("書誌詳細")) return false
        if (document.selectFirst("table[summary=書誌一覧]") != null) return false
        return document.select("input[type=hidden][name=tilcod]").any { it.attr("value").isNotBlank() }
    }

    fun parse(html: String): SingleHit {
        val detail = BookDetailParser.parse(html)
        val fields = detail.fields
        val title = fields["書名"]?.takeIf { it.isNotEmpty() }
            ?: throw ParseException(screen, "書名が見つかりません")
        val hit = SearchHit(
            tilcod = detail.tilcod,
            title = title,
            writerLine = fields["著者名"].orEmpty(),
            materialType = fields["書誌種別"].orEmpty(),
            publisher = fields["出版者"].orEmpty(),
            publishedYearMonth = normalizeYearMonth(fields["出版年月"].orEmpty()),
            classification = fields["分類記号"].orEmpty(),
            lendable = parseLendable(Jsoup.parse(html)),
        )
        return SingleHit(hit, detail.holdings.map { it.lendable })
    }

    /** 「2025.9」→「2025/09」、年だけなら「2025/00」(結果の表の月不明の形)。読めなければそのまま。 */
    internal fun normalizeYearMonth(value: String): String {
        val match = Regex("^(\\d{4})(?:[./-](\\d{1,2}))?$").find(value) ?: return value
        val month = match.groupValues[2].ifEmpty { "0" }.toInt()
        return "%s/%02d".format(match.groupValues[1], month)
    }

    /** 所蔵の表の「貸出」列: ○が1つでもあれば true、すべて × なら false、それ以外(列なし・空を含む)は null。 */
    private fun parseLendable(document: Document): Boolean? {
        val table = document.selectFirst("table[summary=資料情報２]") ?: return null
        val column = ParserSupport.headers(table).entries
            .firstOrNull { (header, _) -> header == "貸出" }?.value ?: return null
        val marks = table.select("tbody > tr").map { row ->
            row.children().filter { it.tagName() == "th" || it.tagName() == "td" }
                .getOrNull(column)?.text()?.let { ParserSupport.run { it.normalized() } }.orEmpty()
        }
        return when {
            marks.any { it == "○" } -> true
            marks.isNotEmpty() && marks.all { it == "×" } -> false
            else -> null
        }
    }
}
