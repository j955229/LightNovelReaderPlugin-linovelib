package io.nightfish.lightnovelreader.plugin.linovelib.source

import io.nightfish.lightnovelreader.api.book.BookInformation
import io.nightfish.lightnovelreader.api.web.search.SearchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class LinovelibSearchPaginationHostTest {
    @Test
    fun cancelledLastCardCannotAdvanceAReplacementSearchOrCacheAnUnfinishedPage() = runBlocking {
        withTimeout(5_000) {
            val requested = mutableListOf<String>()
            val provider = testWebDataSource { url ->
                requested += url
                val html = if (url.endsWith("_2.html")) {
                    searchPage(listOf("2"))
                } else {
                    searchPage(listOf("1"), "/search/Book_2.html")
                }
                LinovelibHtmlResponse(url, html)
            }.searchProvider
            val flow = provider.search(provider.searchTypes.single(), "Book")
            val old = mutableListOf<SearchResult>()
            val first = launch(start = CoroutineStart.UNDISPATCHED) { flow.collect { old += it } }
            first.cancelAndJoin()
            val staleCard = (old.single() as SearchResult.MultipleBook).bookInformation
            val current = mutableListOf<SearchResult>()
            val second = launch(start = CoroutineStart.UNDISPATCHED) { flow.collect { current += it } }
            assertEquals("1", staleCard.id)
            yield()
            assertEquals(List(2) { LinovelibUrls.search(LinovelibUrls.HOST, "Book") }, requested)
            assertEquals("1", (current.single() as SearchResult.MultipleBook).bookInformation.id)
            second.join()
            assertEquals(3, current.size)
            assertTrue(current.last() is SearchResult.End)
            assertEquals(3, requested.size)
        }
    }

    @Test
    fun searchWaitsForEachLastCardAndReplaysOnlyTheCompletedListWithoutWaiting() = runBlocking {
        withTimeout(5_000) {
            val pages = listOf(1..30, 31..60, 61..89)
            var requests = 0
            val provider = testWebDataSource { url ->
                val ids = pages[requests++].map { it.toString() }
                val next = if (requests < pages.size) "/search/Book_${requests + 1}.html" else null
                LinovelibHtmlResponse(url, searchPage(ids, next))
            }.searchProvider
            val search = provider.search(provider.searchTypes.single(), "Book")
            val cards = mutableListOf<BookInformation>()
            var ends = 0
            val collection = launch(start = CoroutineStart.UNDISPATCHED) {
                search.collect {
                    when (it) {
                        is SearchResult.MultipleBook -> cards += it.bookInformation
                        is SearchResult.End -> ends++
                        else -> fail("Unexpected result: $it")
                    }
                }
            }
            assertEquals(30, cards.size)
            assertEquals("29", cards[28].id)
            assertEquals("Book 30", cards.last().title)
            yield()
            assertEquals(1, requests)
            repeat(3) { assertEquals("30", cards[29].id) }
            yield()
            assertEquals(60, cards.size)
            assertEquals("30", cards[29].id)
            yield()
            assertEquals(2, requests)
            assertEquals(0, ends)
            assertEquals("60", cards[59].id)
            collection.join()
            assertEquals((1..89).map { it.toString() }, cards.map { it.id })
            assertEquals(1, ends)
            assertEquals(90, search.toList().size)
            assertEquals(3, requests)
        }
    }

    @Test
    fun pagesAppendEveryEntryWithoutFetchingDetails() = runBlocking {
        val events = mutableListOf<String>()
        val displayed = mutableListOf<BookInformation>()
        var pages = 0
        val provider = testWebDataSource { url ->
            pages++
            events += "page $pages"
            LinovelibHtmlResponse(url, if (pages == 1) {
                searchPage(listOf("1"), "/search/Book_2.html")
            } else searchPage(listOf("1", "2"), "#").replace("Book 1", "Page 2 Book 1"))
        }.searchProvider

        provider.search(provider.searchTypes.single(), "Book").collect { result ->
            when (result) {
                is SearchResult.MultipleBook -> {
                    val book = result.bookInformation
                    assertEquals(if (pages == 2 && book.id == "1") "Page 2 Book 1" else "Book ${book.id}", book.title)
                    displayed += book
                    events += "show ${book.id}"
                }
                is SearchResult.End -> events += "end"
                else -> fail("Unexpected result: $result")
            }
        }

        assertEquals(listOf("page 1", "show 1", "page 2", "show 1", "show 2", "end"), events)
        assertEquals(listOf("1", "1", "2"), displayed.map { it.id })
        assertNotSame(displayed[0], displayed[1])
        assertEquals(listOf("Book 1", "Page 2 Book 1", "Book 2"), displayed.map { it.title })
    }

    @Test
    fun currentPageFieldsTakePrecedenceOverCachedDetails() = runBlocking {
        val metadata = LinovelibMetadataStore()
        val parser = LinovelibHtmlParser()
        metadata.rememberBook(parser.parseBookInformation("1", "<h1 class=book-title>Known detail</h1>"))
        val displayed = mutableListOf<BookInformation>()
        val provider = testWebDataSource(metadata) { url ->
            LinovelibHtmlResponse(url, searchPage(listOf("1", "2")))
        }.searchProvider

        provider.search(provider.searchTypes.single(), "Book").collect { result ->
            if (result is SearchResult.MultipleBook) {
                displayed += result.bookInformation
            }
        }

        assertEquals(listOf("1", "2"), displayed.map { it.id })
        assertEquals(listOf("Book 1", "Book 2"), displayed.map { it.title })
        assertEquals("Known detail", metadata.bookInformation("1")?.title)
        assertNull(metadata.bookInformation("2"))
    }

    @Test
    fun retryAfterAPartialSearchFetchesTheMissingPageAndCachesOnlyTheCompleteResult() = runBlocking {
        var requests = 0
        val provider = testWebDataSource { url ->
            requests++
            LinovelibHtmlResponse(url, when {
                !url.endsWith("_2.html") -> searchPage(listOf("1"), "/search/Book_2.html")
                requests == 2 -> ""
                else -> searchPage(listOf("2"))
            })
        }.searchProvider
        suspend fun titles(): List<String> {
            val results = provider.search(provider.searchTypes.single(), "Book").readAllSearchPages()
            assertTrue(results.last() is SearchResult.End)
            return results.dropLast(1).map { (it as SearchResult.MultipleBook).bookInformation.title }
        }
        assertEquals(listOf("Book 1"), titles())
        assertEquals(2, requests)
        repeat(2) {
            assertEquals(listOf("Book 1", "Book 2"), titles())
            assertEquals(4, requests)
        }
    }

    @Test
    fun cancellationDuringNextPageStopsFurtherRequestsAndDoesNotEmitEnd() = runBlocking {
        val cancelled = CancellationException("Search cancelled")
        val results = mutableListOf<SearchResult>()
        var pageRequests = 0
        val provider = testWebDataSource { url ->
            if (++pageRequests == 2) throw cancelled
            LinovelibHtmlResponse(url, searchPage(listOf("1", "2"), "/search/Book_2.html"))
        }.searchProvider
        val failure = runCatching {
            provider.search(provider.searchTypes.single(), "Book").readAllSearchPages(results)
        }.exceptionOrNull()

        assertSame(cancelled, failure)
        assertEquals(2, pageRequests)
        assertEquals(2, results.size)
        assertTrue(results.all { it is SearchResult.MultipleBook })
    }

    @Test
    fun collectorFailureStopsBeforeTheNextPageOrDetails() = runBlocking {
        val failure = IllegalStateException("Collector failed")
        var requests = 0
        val provider = testWebDataSource { url ->
            requests++
            LinovelibHtmlResponse(url, searchPage(listOf("1"), "/search/Book_2.html"))
        }.searchProvider
        assertSame(failure, runCatching {
            provider.search(provider.searchTypes.single(), "Book").collect { throw failure }
        }.exceptionOrNull())
        assertEquals(1, requests)
    }
}
