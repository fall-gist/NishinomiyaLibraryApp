package com.fallgist.nishinomiyalibrary.data.remote.licsxp.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1件だけ該当したときの書誌詳細の画面(docs/design/fix-single-hit-and-sync-failure.md §1)。採取HTMLで固定する。 */
class TifSingleHitParserTest {
    @Test
    fun `書誌詳細の画面は1件の結果として読め判定も真になる`() {
        val html = fixture("tif_search_single_hit_detail.html")

        assertTrue(TifSingleHitParser.isSingleHitDetail(html))
        val single = TifSingleHitParser.parse(html)

        val hit = single.hit
        assertEquals("1000001942401", hit.tilcod)
        assertEquals("閲覧厳禁", hit.title)
        assertEquals("一般図書", hit.materialType)
        assertEquals("2025/09", hit.publishedYearMonth)
        assertEquals(false, hit.lendable)
        assertTrue(hit.writerLine.contains("知念"))
        assertTrue(hit.publisher.isNotEmpty())
        assertTrue(hit.classification.isNotEmpty())
        assertEquals(listOf("帯出可", "帯出可", "帯出可", "帯出可"), single.lendClasses)
    }

    @Test
    fun `通常の結果の表と0件の画面は書誌詳細とみなさない`() {
        assertFalse(TifSingleHitParser.isSingleHitDetail(fixture("tif_search_result.html")))
        assertFalse(TifSingleHitParser.isSingleHitDetail(fixture("tif_search_zero.html")))
    }

    @Test
    fun `tilcodのhiddenが空なら書誌詳細とみなさない`() {
        val html = fixture("tif_search_single_hit_detail.html")
            .replace("""name="tilcod" value="1000001942401"""", """name="tilcod" value=""""")
        assertFalse(TifSingleHitParser.isSingleHitDetail(html))
    }

    @Test
    fun `出版年月は年月を2桁月にそろえ年だけなら月00にする`() {
        assertEquals("2025/09", TifSingleHitParser.normalizeYearMonth("2025.9"))
        assertEquals("2025/12", TifSingleHitParser.normalizeYearMonth("2025.12"))
        assertEquals("1998/00", TifSingleHitParser.normalizeYearMonth("1998"))
        assertEquals("", TifSingleHitParser.normalizeYearMonth(""))
        assertEquals("不明", TifSingleHitParser.normalizeYearMonth("不明"))
    }

    @Test
    fun `貸出列に丸が1つでもあれば貸出可で丸と罰が混ざらず列が無ければ不明`() {
        val html = fixture("tif_search_single_hit_detail.html")
        val oneAvailable = html.replaceFirst(
            """<td class="a-center">×</td>""",
            """<td class="a-center">○</td>""",
        )
        assertEquals(true, TifSingleHitParser.parse(oneAvailable).hit.lendable)

        val noColumn = html.replace(Regex("貸出\\s*</th>"), "備考</th>")
        assertNull(TifSingleHitParser.parse(noColumn).hit.lendable)
    }

    private fun fixture(name: String): String =
        requireNotNull(javaClass.classLoader).getResource("fixtures/$name")!!.readText()
}
