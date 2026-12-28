package io.nightfish.lightnovelreader.plugin.linovelib.source

import io.nightfish.lightnovelreader.api.book.BookInformation
import io.nightfish.lightnovelreader.api.web.explore.filter.SingleChoiceFilter
import io.nightfish.lightnovelreader.api.web.search.SearchResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class LinovelibBookListCacheHostTest {
    @Test
    fun returningToAFilteredWenkuUrlReusesItsBooksAcrossPageInstances() = runBlocking {
        val japan = "$HOST/wenku/lastupdate_0_0_0_1_0_0_0_1_0.html"
        val chinese = "$HOST/wenku/lastupdate_0_0_0_2_0_0_0_1_0.html"
        val requested = mutableListOf<String>()
        val provider = provider { url ->
            requested += url
            when (url) {
                japan -> book(1)
                chinese -> book(2)
                else -> error("Unexpected filtered URL: $url")
            }
        }

        suspend fun loadRegion(region: String): BookInformation {
            val page = provider.exploreExpandedPageDataSourceMap.getValue(LinovelibExplorePageProvider.WENKU_PAGE_ID)
            (page.filters.first() as SingleChoiceFilter).value = region
            return page.getResultFlow().toList().filterIsInstance<SearchResult.MultipleBook>().single().bookInformation
        }

        val first = loadRegion("日本轻小说")
        val second = loadRegion("华文轻小说")
        val reopened = loadRegion("日本轻小说")
        assertEquals(listOf("1", "2", "1"), listOf(first.id, second.id, reopened.id))
        assertNotSame(first, reopened)
        assertEquals(listOf(japan, chinese), requested)
    }

    @Test
    fun defaultWenkuPreviewAndExpandedPageShareOneFetchAndParse() = runBlocking {
        val requested = mutableListOf<String>()
        var parses = 0
        val provider = provider(onListParse = { parses++ }) { url ->
            requested += url
            (1..13).joinToString("") { book(it) }
        }
        val preview = provider.previewWenku()
        val expanded = provider.expandWenku().filterIsInstance<SearchResult.MultipleBook>()

        assertEquals((1..12).map(Int::toString), preview.bookList.map { it.id })
        assertEquals((1..13).map(Int::toString), expanded.map { it.bookInformation.id })
        assertEquals(listOf(LinovelibUrls.wenku(HOST, "lastupdate", 1)), requested)
        assertEquals(1, parses)
    }

    @Test
    fun concurrentDefaultWenkuLoadsShareAndCacheAValidEmptyPage() = runBlocking {
        withTimeout(2_000) {
            val release = CompletableDeferred<Unit>()
            var fetches = 0
            var parses = 0
            val provider = provider(onListParse = { parses++ }) {
                fetches++
                release.await()
                """<ol class="book-ol"></ol>"""
            }
            val preview = async(start = CoroutineStart.UNDISPATCHED) { provider.previewWenku() }
            val expanded = async(start = CoroutineStart.UNDISPATCHED) { provider.expandWenku() }

            assertEquals(1, fetches)
            release.complete(Unit)
            assertTrue(preview.await().bookList.isEmpty())
            assertTrue(expanded.await().first() is SearchResult.Empty)
            assertTrue(provider.expandWenku().first() is SearchResult.Empty)
            assertEquals(1, fetches)
            assertEquals(1, parses)
        }
    }

    @Test
    fun cancellingDefaultWenkuPreviewLetsWaitingExpansionTakeOver() = runBlocking {
        withTimeout(2_000) {
            var fetches = 0
            var parses = 0
            val provider = provider(onListParse = { parses++ }) {
                if (++fetches == 1) awaitCancellation()
                book(1)
            }
            val preview = async(start = CoroutineStart.UNDISPATCHED) { provider.previewWenku() }
            val expanded = async(start = CoroutineStart.UNDISPATCHED) { provider.expandWenku() }

            assertEquals(1, fetches)
            preview.cancelAndJoin()
            assertEquals("1", expanded.await().filterIsInstance<SearchResult.MultipleBook>().single().bookInformation.id)
            assertEquals("1", provider.previewWenku().bookList.single().id)
            assertEquals(2, fetches)
            assertEquals(1, parses)
        }
    }

    @Test
    fun anAuthorListRetriesUnrecognizedHtmlAndRequestFailuresBeforeCachingValidBooks() = runBlocking {
        val metadata = LinovelibMetadataStore()
        val authorPath = "/author/author.html"
        val details = """
            <h1 class="book-title">Source book</h1>
            <span class="authorname"><a href="$authorPath">Author</a></span>
        """.trimIndent()
        metadata.rememberBook(LinovelibHtmlParser().parseBookInformation("1", details))
        val requested = mutableListOf<String>()
        val provider = provider(metadata) { url ->
            requested += url
            when (requested.size) {
                1 -> "<html><h1>Verification required</h1></html>"
                2 -> throw IOException("Unavailable")
                else -> book(2)
            }
        }
        val id = provider.registerRelatedPage(LinovelibRelatedSearch.authorDisplayTag("Author"))
        suspend fun openAuthor() = provider.exploreExpandedPageDataSourceMap.getValue(id).getResultFlow().toList()

        repeat(2) {
            val failed = openAuthor()
            assertEquals(2, failed.size)
            assertTrue(failed.first() is SearchResult.Error)
            assertTrue(failed.last() is SearchResult.End)
        }
        repeat(2) {
            val results = openAuthor()
            assertEquals("2", results.filterIsInstance<SearchResult.MultipleBook>().single().bookInformation.id)
            assertTrue(results.last() is SearchResult.End)
        }
        assertEquals(List(3) { "$HOST$authorPath" }, requested)
    }

    @Test
    fun repeatedRankingLoadsCacheOnlyRecognizedRows() = runBlocking {
        val topUrl = LinovelibUrls.top(HOST)
        val wenkuUrl = LinovelibUrls.wenku(HOST, "lastupdate", 1)
        val topRequests = mutableListOf<String>()
        val provider = provider { url ->
            when (url) {
                topUrl -> {
                    topRequests += url
                    when (topRequests.size) {
                        1 -> "<html><h1>Verification required</h1></html>"
                        2 -> """
                            <div class="category-list">
                                <h3 class="fl-header-l">Monthly ranking</h3>
                                <div class="fl-content">${book(1)}</div>
                            </div>
                        """.trimIndent()
                        else -> """
                            <div class="category-list">
                                <h3 class="fl-header-l">Monthly ranking</h3>
                                <div class="fl-content">${book(2)}</div>
                            </div>
                        """.trimIndent()
                    }
                }
                wenkuUrl -> book(10)
                else -> error("Unexpected URL: $url")
            }
        }
        val ranking = provider.exploreTapPageDataSourceMap.values.single { it.title == "排行" }
        val unrecognizedHint = ranking.getRowsFlow().toList().last().single()
        assertEquals("加载失败，请下拉刷新", unrecognizedHint.title)
        assertTrue(unrecognizedHint.bookList.isEmpty())

        val firstRecognized = ranking.getRowsFlow().toList().last().single()
        assertEquals("Monthly ranking", firstRecognized.title)
        assertEquals("1", firstRecognized.bookList.single().id)
        assertEquals(2, topRequests.size)

        // Switching away to another tab and returning to 排行 reuses the 5-minute cache.
        assertEquals("10", provider.previewWenku().bookList.single().id)
        val cachedOnReturn = ranking.getRowsFlow().toList().last().single()
        assertEquals("Monthly ranking", cachedOnReturn.title)
        assertEquals("1", cachedOnReturn.bookList.single().id)
        assertEquals(2, topRequests.size)

        // Re-collecting 排行 consecutively acts as pull-to-refresh: bypasses cache and updates it.
        val refreshed = ranking.getRowsFlow().toList().last().single()
        assertEquals("Monthly ranking", refreshed.title)
        assertEquals("2", refreshed.bookList.single().id)
        assertEquals(3, topRequests.size)

        // Switching away and back now reuses the freshly updated cache.
        assertEquals("10", provider.previewWenku().bookList.single().id)
        val cachedAfterRefresh = ranking.getRowsFlow().toList().last().single()
        assertEquals("2", cachedAfterRefresh.bookList.single().id)
        assertEquals(3, topRequests.size)
    }

    private fun provider(
        metadata: LinovelibMetadataStore = LinovelibMetadataStore(),
        onListParse: () -> Unit = {},
        htmlLoader: suspend (String) -> String
    ): LinovelibExplorePageProvider {
        val parser = LinovelibHtmlParser()
        return LinovelibExplorePageProvider(
            htmlLoader, parser,
            searchRelated = { error("Linked lists must not fall back to search") },
            metadata = metadata,
            loadHomepageRows = { error("Unexpected homepage load") },
            listPageParser = { html, baseUrl ->
                onListParse()
                parser.parseListPage(html, baseUrl)
            }
        )
    }

    private suspend fun LinovelibExplorePageProvider.previewWenku() =
        exploreTapPageDataSourceMap.values.single { it.title == "文库" }.getRowsFlow().toList().last().single()

    private suspend fun LinovelibExplorePageProvider.expandWenku() =
        exploreExpandedPageDataSourceMap.getValue(LinovelibExplorePageProvider.WENKU_PAGE_ID).getResultFlow().toList()

    private fun book(id: Int) =
        """<a href="/novel/$id.html" class="book-layout"><span class="book-title">Book $id</span></a>"""

    private companion object {
        const val HOST = LinovelibUrls.HOST
    }
}

internal fun testListPageLoader(
    parser: LinovelibHtmlParser = LinovelibHtmlParser(),
    htmlLoader: suspend (String) -> String
): suspend (String) -> ParsedListPage? = { url -> parser.parseListPage(htmlLoader(url), url) }
