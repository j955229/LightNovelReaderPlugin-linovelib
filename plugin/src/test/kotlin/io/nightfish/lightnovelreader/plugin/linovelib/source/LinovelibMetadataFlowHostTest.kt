package io.nightfish.lightnovelreader.plugin.linovelib.source

import io.nightfish.lightnovelreader.api.explore.ExploreBooksRow
import io.nightfish.lightnovelreader.api.web.search.SearchResult
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LinovelibMetadataFlowHostTest {
    @Test
    fun wenkuKeepsTheExpandedEntryForAValidEmptyListButNotForInvalidPages() = runBlocking {
        val emptyListRow = ExploreBooksRow(
            title = "全部轻小说",
            bookList = emptyList(),
            expandable = true,
            expandedPageDataSourceId = LinovelibExplorePageProvider.WENKU_PAGE_ID
        )
        val retryHint = ExploreBooksRow("加载失败，请下拉刷新", emptyList())
        listOf(
            """<ol class="book-ol"></ol>""" to emptyListRow,
            "<html>Access denied</html>" to retryHint,
            """<ol class="book-ol"><li class="book-li">Invalid book</li></ol>""" to retryHint
        ).forEach { (html, expectedRow) ->
            val provider = exploreProvider(html, LinovelibMetadataStore())
            val emissions = provider.exploreTapPageDataSourceMap.values.single { it.title == "文库" }
                .getRowsFlow().toList()
            assertTrue(emissions.first().isEmpty())
            assertEquals(expectedRow, emissions.last().single())
        }
    }

    @Test
    fun wenkuPreviewDisplaysOnlyFirstTwelveBooksWithMetadata() = runBlocking {
        val links = (1..300).joinToString("") { row(it) }
        val metadata = LinovelibMetadataStore()
        val provider = exploreProvider(exploreHtml("文库", links), metadata)
        val emissions = provider.exploreTapPageDataSourceMap.values.single { it.title == "文库" }
            .getRowsFlow().toList()
        assertTrue(emissions.first().isEmpty())
        val books = emissions.last().single().bookList
        assertEquals((1..12).map(Int::toString), books.map { it.id })
        assertEquals((1..12).map { "Book $it" }, books.map { it.title })
        assertEquals(List(12) { "Writer" }, books.map { it.author })
        assertEquals(
            (1..12).map { LinovelibUrls.cover(LinovelibUrls.HOST, "$it") },
            books.map { it.coverUri.toString() }
        )
        (1..300).forEach { id ->
            assertNull(metadata.bookInformation("$id"))
        }
    }

    @Test
    fun recommendationWithoutModulesDoesNotDisplayOrRecordPageLinks() = runBlocking {
        val metadata = LinovelibMetadataStore()
        val provider = exploreProvider((1..13).joinToString("") { row(it) }, metadata)
        val emissions = provider.exploreTapPageDataSourceMap.values.single { it.title == "推荐" }
            .getRowsFlow().toList()

        assertTrue(emissions.first().isEmpty())
        val hint = emissions.last().single()
        assertEquals("加载失败，请下拉刷新", hint.title)
        assertTrue(hint.bookList.isEmpty())
        assertTrue(!hint.expandable)
        assertEquals(setOf(LinovelibExplorePageProvider.WENKU_PAGE_ID), provider.exploreExpandedPageDataSourceMap.keys)
    }

    @Test
    fun rankingKeepsAllSourceRowsAndBooksAndRegistersExpandedPages() = runBlocking {
        val title = "排行"
        val metadata = LinovelibMetadataStore()
        // Invalid source rows still have no displayable books or expanded entries.
        val invalidRows = exploreHtml(title, row(999), " ") + exploreHtml(title, "", "Empty")
        val html = invalidRows + (1..9).joinToString("") { index ->
            exploreHtml(
                title,
                (1..13).joinToString("") { offset -> row(index * 100 + offset) },
                "Row $index",
                "/top/row$index/1.html"
            )
        }
        val provider = exploreProvider(html, metadata)
        val rows = provider.exploreTapPageDataSourceMap.values.single { it.title == title }
            .getRowsFlow().toList().last()

        assertEquals((1..9).map { "Row $it" }, rows.map { it.title })
        rows.forEachIndexed { index, displayed ->
            val ids = (1..13).map { "${(index + 1) * 100 + it}" }
            val pageId = "linovelib-list-/top/row${index + 1}/1.html"
            assertEquals(ids, displayed.bookList.map { it.id })
            assertEquals(ids.map { "Book $it" }, displayed.bookList.map { it.title })
            assertEquals(List(ids.size) { "Writer" }, displayed.bookList.map { it.author })
            assertTrue(displayed.expandable)
            assertEquals(pageId, displayed.expandedPageDataSourceId)
        }
        assertTrue(rows.flatMap { it.bookList }.none { it.id == "999" })
        val visiblePageIds = (1..9).map { "linovelib-list-/top/row$it/1.html" }.toSet()
        assertEquals(
            visiblePageIds + LinovelibExplorePageProvider.WENKU_PAGE_ID,
            provider.exploreExpandedPageDataSourceMap.keys
        )
    }

    @Test
    fun searchesEmitListCardsWithoutRequestingDetails() = runBlocking {
        val metadata = LinovelibMetadataStore()
        val provider = testWebDataSource(metadata) { LinovelibHtmlResponse(it, row(1) + row(2)) }.searchProvider
        val results = provider.search(provider.searchTypes.single(), "query").toList()
        val cards = results.filterIsInstance<SearchResult.MultipleBook>().map { it.bookInformation }

        assertEquals(listOf("1", "2"), cards.map { it.id })
        assertEquals(listOf("Book 1", "Book 2"), cards.map { it.title })
        assertEquals(listOf("Writer", "Writer"), cards.map { it.author })
        assertEquals(listOf(listOf("作者：Writer"), listOf("作者：Writer")), cards.map { it.tags })
        assertTrue(results.last() is SearchResult.End)
        assertNull(metadata.bookInformation("1"))
        assertNull(metadata.bookInformation("2"))
    }

    @Test
    fun relatedSearchAcceptsRedirectHtmlAndRejectsInvalidRedirectWithoutEagerDetails() = runBlocking {
        val metadata = LinovelibMetadataStore()
        var html = detail("Known")
        val provider = testWebDataSource(metadata) {
            LinovelibHtmlResponse("${LinovelibUrls.HOST}/novel/1.html", html)
        }.searchProvider
        val result = provider.searchRelated("query").toList().first() as SearchResult.MultipleBook
        assertEquals("Known", result.bookInformation.title)
        html = detail("").replace("/author/a.html", "/author/invalid.html")
        val invalid = provider.searchRelated("query").toList()
        assertTrue(invalid.first() is SearchResult.Error)
        assertTrue(invalid.last() is SearchResult.End)
        assertEquals("Known", metadata.bookInformation("1")?.title)
        assertEquals("${LinovelibUrls.HOST}/author/a.html", metadata.relatedTarget("作者：Author"))
    }

    private fun exploreProvider(html: String, metadata: LinovelibMetadataStore): LinovelibExplorePageProvider {
        val parser = LinovelibHtmlParser()
        return LinovelibExplorePageProvider(
            { html }, parser, { flowOf(SearchResult.End()) }, metadata = metadata,
            loadHomepageRows = { parser.parseExploreRows(html) }
        )
    }

    private fun exploreHtml(tab: String, books: String, title: String = "Books", expandedUrl: String? = null): String {
        val moreLink = expandedUrl?.let { "<a class=\"module-header-btn\" href=\"$it\">More</a>" }.orEmpty()
        return when (tab) {
            "推荐" -> """
                <section class="module"><header class="module-header">
                <h2 class="module-title">$title</h2>$moreLink</header>$books</section>
            """
            "排行" -> """
                <div class="category-list"><a class="fl-header" href="${expandedUrl.orEmpty()}">
                <span class="fl-header-l">$title</span></a><div class="fl-content">$books</div></div>
            """
            else -> """<ol class="book-ol">$books</ol>"""
        }
    }

    private fun row(id: Int) = """<a class="book-layout" href="/novel/$id.html"><span class="book-title">Book $id</span><span class="book-author"><svg class="icon icon-human"><title>作者</title><use xlink:href="#icon-human"></use></svg>Writer</span></a>"""
    private fun detail(title: String) = """<h1 class="book-title">$title</h1><span class="authorname"><a href="/author/a.html">Author</a></span>"""
}
