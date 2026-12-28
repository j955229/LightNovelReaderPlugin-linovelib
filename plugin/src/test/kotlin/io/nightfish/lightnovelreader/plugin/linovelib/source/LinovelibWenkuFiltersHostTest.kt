package io.nightfish.lightnovelreader.plugin.linovelib.source

import io.nightfish.lightnovelreader.api.web.explore.filter.SingleChoiceFilter
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

class LinovelibWenkuFiltersHostTest {
    @Test
    fun publisherDefaultsToUnrestrictedAndUsesTheSiteSortIds() {
        val filters = LinovelibWenkuFilters(HOST)
        val publisher = filters.filters[1] as SingleChoiceFilter
        val publishers = listOf(
            "不限", "电击文库", "富士见文库", "角川文库", "MF文库J", "Fami通文库", "GA文库",
            "HJ文库", "一迅社", "集英社", "小学馆", "讲谈社", "少女文库", "其他文库"
        )

        assertEquals("不限", publisher.value)
        assertEquals(publishers, publisher.getAllChoices())
        assertEquals("$HOST/wenku/lastupdate_0_0_0_0_0_0_0_1_0.html", filters.url())
        assertEquals(LinovelibUrls.wenku(HOST, "lastupdate", 1), filters.url())
        publishers.forEachIndexed { sortId, title ->
            publisher.value = title
            assertEquals("$HOST/wenku/lastupdate_0_0_0_0_${sortId}_0_0_1_0.html", filters.url())
        }
    }

    @Test
    fun publisherCombinesWithTheExistingConditionsWithoutChangingTheRegion() {
        val filters = LinovelibWenkuFilters(HOST)
        filters.filters.map { it as SingleChoiceFilter }
            .zip(listOf("韩国轻小说", "GA文库", "恋爱", "不限", "不限", "收藏数", "未动画化", "50-100万", "接近尾声"))
            .forEach { (filter, value) -> filter.value = value }

        assertEquals("$HOST/wenku/goodnum_64_4_2_5_6_0_3_1_0.html", filters.url())
        (filters.filters[1] as SingleChoiceFilter).value = "不限"
        assertEquals("$HOST/wenku/goodnum_64_4_2_5_0_0_3_1_0.html", filters.url())
    }

    @Test
    fun publisherChangesRestartTheListAndRemainAppliedToLaterPages() = runBlocking {
        val filters = LinovelibWenkuFilters(HOST)
        val choices = filters.filters.map { it as SingleChoiceFilter }
        choices.zip(listOf("华文轻小说", "电击文库", "奇幻", "不限", "不限", "月推荐", "已动画化", "100-200万", "已经完本"))
            .forEach { (filter, value) -> filter.value = value }
        val requested = mutableListOf<String>()
        val page = LinovelibLinkedExpandedPageDataSource(
            displayTag = "文库",
            targetUrl = LinovelibUrls.wenku(HOST, "lastupdate", 1),
            loadPage = testListPageLoader { url ->
                requested += url
                val id = if (url.endsWith("_2_0.html")) "200" else "100"
                """<div id="pagelink">第1/2页</div>
                    <a class="book-layout" href="/novel/$id.html"><span class="book-title">Book $id</span></a>"""
            },
            filters = filters.filters,
            filteredUrl = { filters.url() },
            metadata = LinovelibMetadataStore()
        )

        withTimeout(5_000) {
            val first = async { page.getResultFlow().toList() }
            while (requested.size < 1) yield()
            page.loadMore()
            first.await()

            choices[1].value = "讲谈社"
            val refreshed = async { page.getResultFlow().toList() }
            while (requested.size < 3) yield()
            page.loadMore()
            refreshed.await()
        }

        assertEquals(listOf(
            "$HOST/wenku/monthvote_15_5_1_2_1_0_4_1_0.html",
            "$HOST/wenku/monthvote_15_5_1_2_1_0_4_2_0.html",
            "$HOST/wenku/monthvote_15_5_1_2_11_0_4_1_0.html",
            "$HOST/wenku/monthvote_15_5_1_2_11_0_4_2_0.html"
        ), requested)
    }

    @Test
    fun threeThemeMenusOfferTheSixtySiteThemesOnceInOrder() {
        val filters = LinovelibWenkuFilters(HOST).filters
        assertEquals(9, filters.size)
        val menus = filters.subList(2, 5).map { it as SingleChoiceFilter }
        assertEquals(3, menus.size)
        for (menu in menus) {
            assertEquals("不限", menu.value)
            assertEquals("不限", menu.getDefaultChoice())
            assertEquals("不限", menu.getAllChoices().first())
            assertEquals(21, menu.getAllChoices().size)
        }
        val themes = menus.flatMap { it.getAllChoices().drop(1) }
        assertEquals(60, themes.toSet().size)
        assertEquals(
            listOf("恋爱", "人外", "大小姐", "旅行", "惊悚", "同人"),
            listOf(themes.first(), themes[19], themes[20], themes[39], themes[40], themes.last())
        )
        assertEquals(LinovelibWenkuFilters.ALL_THEME_CODES.keys.toList(), themes)
    }

    @Test
    fun choosingAThemeReplacesTheOtherSelectionsBeforeTheHostRefreshes() {
        val filters = LinovelibWenkuFilters(HOST)
        val choices = filters.filters.map { it as SingleChoiceFilter }
        val first = choices[2]
        val second = choices[3]
        val third = choices[4]
        choices[1].value = "讲谈社"
        choices[5].value = "月推荐"
        val refreshedUrls = mutableListOf<String>()
        for (menu in listOf(first, second, third)) {
            menu.addOnChangeListener(Int.MIN_VALUE) { refreshedUrls += filters.url() }
        }

        fun apply(
            menu: SingleChoiceFilter,
            value: String,
            firstValue: String,
            secondValue: String,
            thirdValue: String,
            code: String
        ) {
            refreshedUrls.clear()
            menu.value = value
            assertEquals(firstValue, first.value)
            assertEquals(secondValue, second.value)
            assertEquals(thirdValue, third.value)
            val expected = "$HOST/wenku/monthvote_${code}_0_0_0_11_0_0_1_0.html"
            assertEquals(expected, filters.url())
            assertEquals(setOf(expected), refreshedUrls.toSet())
        }

        apply(first, "恋爱", "恋爱", "不限", "不限", "64")
        apply(second, "不限", "恋爱", "不限", "不限", "64")
        apply(third, "不限", "恋爱", "不限", "不限", "64")
        apply(second, "异能", "不限", "异能", "不限", "131")
        apply(first, "不限", "不限", "异能", "不限", "131")
        apply(third, "推理", "不限", "不限", "推理", "97")
        apply(second, "不限", "不限", "不限", "推理", "97")
        apply(first, "人外", "人外", "不限", "不限", "223")
        apply(first, "不限", "不限", "不限", "不限", "0")
        apply(second, "大小姐", "不限", "大小姐", "不限", "227")
        apply(second, "不限", "不限", "不限", "不限", "0")
        apply(third, "同人", "不限", "不限", "同人", "333")
        apply(third, "不限", "不限", "不限", "不限", "0")
    }

    @Test
    fun staticThemeLinksStillWorkForAllThreeMenus() {
        assertEquals("$HOST/wenku/lastupdate_63_0_0_0_0_0_0_1_0.html", LinovelibWenkuFilters.staticThemeUrl(HOST, "校园"))
        assertEquals("$HOST/wenku/lastupdate_131_0_0_0_0_0_0_1_0.html", LinovelibWenkuFilters.staticThemeUrl(HOST, "异能"))
        assertEquals("$HOST/wenku/lastupdate_97_0_0_0_0_0_0_1_0.html", LinovelibWenkuFilters.staticThemeUrl(HOST, "推理"))
        assertEquals("$HOST/wenku/lastupdate_98_0_0_0_0_0_0_1_0.html", LinovelibWenkuFilters.staticThemeUrl(HOST, "治愈"))
        assertEquals(null, LinovelibWenkuFilters.staticThemeUrl(HOST, "不限"))
        assertEquals(null, LinovelibWenkuFilters.staticThemeUrl(HOST, "不存在的主题"))
    }

    companion object {
        private const val HOST = LinovelibUrls.HOST
    }
}
