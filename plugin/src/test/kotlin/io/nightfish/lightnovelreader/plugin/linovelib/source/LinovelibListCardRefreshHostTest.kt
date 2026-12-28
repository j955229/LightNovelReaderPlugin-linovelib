package io.nightfish.lightnovelreader.plugin.linovelib.source

import io.nightfish.lightnovelreader.api.book.BookInformation
import io.nightfish.lightnovelreader.api.web.search.SearchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class LinovelibListCardRefreshHostTest {
    @Test
    fun failedDetailAfterRestartDoesNotReplaceSavedBookWithListSummary() = runBlocking {
        val saved = LinovelibHtmlParser().parseBookInformation("1", detail("2026-10-20", "72.1万"))
        var local: BookInformation = saved.toMutableBookInformation()
        var reads = 0
        fun newSource() = testWebDataSource(LinovelibMetadataStore { local.also { reads++ } }, htmlLoader = {
            throw java.io.IOException("No connection")
        }) { url -> LinovelibHtmlResponse(url, row("1", "List title")) }
        suspend fun search(source: LinovelibWebDataSource) = with(source.searchProvider) {
            search(searchTypes.single(), "Book").toList().cards().single()
        }

        val source = newSource()
        val card = search(source)
        assertEquals(721_000, card.wordCount.count)
        // API 3 的详情页会将非空结果整条写回本地。
        val remote = source.getBookInformation(card.id)
        if (!remote.isEmpty()) local = remote.copy()

        val reopened = search(newSource())
        assertEquals(721_000, reopened.wordCount.count)
        assertEquals("2026-10-20T00:00", reopened.lastUpdated.toString())
        assertEquals("Full synopsis", local.description)
        assertEquals("Full author", local.author)
        // 非空结果还会进入宿主的详情缓存，阻止网络恢复后再次获取。
        assertTrue(remote.isEmpty())
        assertEquals(2, reads)
    }

    @Test
    fun freshSearchFillsOnlyMissingFieldsFromSavedDetails() = runBlocking {
        val saved = ParsedExploreBook("1", "Old title", "Old author", "", wordCount = 721_000)
            .toParsedBookInformation().copy(lastUpdated = LocalDate.of(2026, 10, 20))
        val reads = mutableListOf<String>()
        val metadata = LinovelibMetadataStore { id ->
            reads += id
            if (id == "2") null else saved.copy(id = id).toMutableBookInformation()
        }
        var detailRequests = 0
        val source = testWebDataSource(metadata, htmlLoader = {
            detailRequests++
            detail("2026-11-02", "80.8万")
        }) { url ->
            LinovelibHtmlResponse(url, row("1", "New title") + row("2", "Other") + row("3", "With count", "85万"))
        }
        val provider = source.searchProvider
        suspend fun search() = provider.search(provider.searchTypes.single(), "Book").toList().cards()

        val first = search()
        for (cards in listOf(first, search())) {
            assertEquals(listOf("New title", "Other", "With count"), cards.map { it.title })
            assertEquals(
                listOf("2026-10-20T00:00", "0001-01-01T00:00", "2026-10-20T00:00"),
                cards.map { it.lastUpdated.toString() }
            )
            assertEquals(listOf(721_000, 0, 850_000), cards.map { it.wordCount.count })
        }
        assertEquals(0, detailRequests)
        source.getBookInformation(first.first().id)
        for (card in listOf(first.first(), search().first())) {
            assertEquals("2026-11-02T00:00", card.lastUpdated.toString())
            assertEquals(808_000, card.wordCount.count)
        }
        assertEquals(1, detailRequests)
        assertEquals(listOf("1", "2", "3"), reads)
    }

    @Test
    fun localReadFailureKeepsTheListAndAllowsRetryWithoutSwallowingCancellation() = runBlocking {
        val cancelled = CancellationException("stop")
        var attempts = 0
        val metadata = LinovelibMetadataStore { id ->
            when (++attempts) {
                1 -> error("Local read failed")
                2 -> throw cancelled
                else -> BookInformation.empty(id)
            }
        }
        val provider = testWebDataSource(metadata) { url -> LinovelibHtmlResponse(url, row("1", "Book")) }.searchProvider
        suspend fun search() = provider.search(provider.searchTypes.single(), "Book").toList().cards().single()

        assertEquals("Book", search().title)
        assertSame(cancelled, runCatching { search() }.exceptionOrNull())
        assertEquals("0001-01-01T00:00", search().lastUpdated.toString())
    }

    @Test
    fun openingABookFillsMissingFieldsInExistingAndNewListCards() = runBlocking {
        val reads = mutableListOf<String>()
        val metadata = LinovelibMetadataStore { id ->
            reads += id
            null
        }
        val requests = mutableListOf<String>()
        val host = LinovelibUrls.HOST
        val detailUrl = LinovelibUrls.book(host, "1")
        val expandedUrl = LinovelibUrls.wenku(host, "lastupdate", 1)
        val firstSearchUrl = LinovelibUrls.search(host, "Book")
        val secondSearchPath = "/search/Book_2.html"
        val secondSearchUrl = "$host$secondSearchPath"
        val loadHtml: suspend (String) -> String = { url ->
            requests += url
            when (url) {
                expandedUrl -> row("1", "Library title", "16.1万") + row("2", "Library other", "8万")
                detailUrl -> detail("2026-10-20", "72.1万")
                else -> error("Unexpected page: $url")
            }
        }
        val source = testWebDataSource(metadata, htmlLoader = loadHtml) { url ->
            requests += url
            val html = when (url) {
                firstSearchUrl -> row("1", "Search title", "14.6万") +
                    """<div id="pagelink"><a class="next" href="$secondSearchPath">下一页</a></div>"""
                secondSearchUrl -> row("1", "Repeated title") + row("2", "Search other", "7.2万")
                else -> error("Unexpected search page: $url")
            }
            LinovelibHtmlResponse(url, html)
        }
        val provider = source.searchProvider
        val expanded = (source.explorePageProvider as LinovelibExplorePageProvider)
            .exploreExpandedPageDataSourceMap.getValue(LinovelibExplorePageProvider.WENKU_PAGE_ID)

        val searchCards = provider.search(provider.searchTypes.single(), "Book").readAllSearchPages().cards()
        val expandedCards = expanded.getResultFlow().toList().cards()
        val cards = searchCards + expandedCards
        val coldRequests = listOf(firstSearchUrl, secondSearchUrl, expandedUrl)
        assertEquals(coldRequests, requests)
        assertEquals(listOf("1", "1", "2", "1", "2"), cards.map { it.id })
        assertNotSame(searchCards[0], searchCards[1])
        assertEquals(
            listOf("Search title", "Repeated title", "Search other", "Library title", "Library other"),
            cards.map { it.title }
        )
        assertEquals(listOf(146_000, 0, 72_000, 161_000, 80_000), cards.map { it.wordCount.count })
        val unknown = "0001-01-01T00:00"
        assertEquals(List(cards.size) { unknown }, cards.map { it.lastUpdated.toString() })
        val originalCardText = cards.map { Triple(it.title, it.author, it.description) }
        assertEquals(
            Triple("Search title", "List author", "List synopsis for Search title"),
            originalCardText.first()
        )

        val detail = source.getBookInformation(searchCards.first().id)
        val updated = "2026-10-20T00:00"
        assertEquals(coldRequests + detailUrl, requests)
        assertEquals(
            Triple("Full title", "Full author", "Full synopsis"),
            Triple(detail.title, detail.author, detail.description)
        )
        assertEquals(721_000, detail.wordCount.count)
        assertEquals(originalCardText, cards.map { Triple(it.title, it.author, it.description) })
        assertEquals(listOf(146_000, 721_000, 72_000, 161_000, 80_000), cards.map { it.wordCount.count })
        assertEquals(listOf(updated, updated, unknown, updated, unknown), cards.map { it.lastUpdated.toString() })

        val newSearchCards = provider.search(provider.searchTypes.single(), "Book").toList().cards()
        val newExpandedCards = expanded.getResultFlow().toList().cards()
        val newCards = newSearchCards + newExpandedCards
        assertEquals(coldRequests + detailUrl, requests)
        assertEquals(originalCardText, newCards.map { Triple(it.title, it.author, it.description) })
        assertEquals(cards.map { it.wordCount.count }, newCards.map { it.wordCount.count })
        assertEquals(cards.map { it.lastUpdated }, newCards.map { it.lastUpdated })
        assertEquals(listOf("1", "2"), reads)
    }

    private fun List<SearchResult>.cards(): List<BookInformation> =
        filterIsInstance<SearchResult.MultipleBook>().map { it.bookInformation }

    private fun detail(date: String, words: String) = """
        <h1 class="book-title">Full title</h1>
        <span class="authorname"><a href="/author/full.html">Full author</a></span>
        <div id="bookSummary"><content>Full synopsis</content></div>
        <div class="book-detail-info"><span class="book-meta book-layout-inline">${words}字</span></div>
        <div class="book-status">最后更新 $date</div>
    """.trimIndent()

    private fun row(id: String, title: String, words: String = "") = """
        <a class="book-layout" href="/novel/$id.html">
            <h4 class="book-title">$title</h4>
            <span class="book-author">List author</span>
            <p class="book-desc">List synopsis for $title</p>
            <div class="book-meta-r"><span class="tag-small-group"><em class="tag-small blue">$words</em></span></div>
        </a>
    """.trimIndent()
}
