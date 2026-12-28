package io.nightfish.lightnovelreader.plugin.linovelib.source

import io.nightfish.lightnovelreader.api.web.search.SearchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LinovelibSearchResponseHostTest {
    @Test
    fun completedSearchReplaysAllPagesInOrderWithFreshBookObjects() = runBlocking {
        val requested = mutableListOf<String>()
        val first = LinovelibUrls.search(LinovelibUrls.HOST, "Book")
        val second = "${LinovelibUrls.HOST}/search/Book_2.html"
        val third = "${LinovelibUrls.HOST}/search/Book_3.html"
        val pages = mapOf(
            first to searchPage(listOf("1"), second),
            second to searchPage(listOf("1"), third),
            third to searchPage(listOf("2"))
        )
        val provider = testWebDataSource { url ->
            requested += url
            LinovelibHtmlResponse(url, pages.getValue(url))
        }.searchProvider
        val initial = provider.search(provider.searchTypes.single(), "Book").readAllSearchPages()
        val repeated = provider.search(provider.searchTypes.single(), "\u3000 Book \u2003").toList()
        for (results in listOf(initial, repeated)) {
            assertEquals(listOf("1", "1", "2"), results.filterIsInstance<SearchResult.MultipleBook>().map { it.bookInformation.id })
            assertEquals(4, results.size)
            assertTrue(results.last() is SearchResult.End)
        }
        initial.filterIsInstance<SearchResult.MultipleBook>()
            .zip(repeated.filterIsInstance<SearchResult.MultipleBook>())
            .forEach { (before, after) -> assertNotSame(before.bookInformation, after.bookInformation) }
        assertEquals(listOf(first, second, third), requested)
    }

    @Test
    fun dismissingVerificationEndsQuietlyWithoutCachingPartialPages() = runBlocking {
        for (partial in listOf(false, true)) {
            var attempts = 0
            val provider = testWebDataSource { url ->
                attempts++
                if (!partial || url.endsWith("_2.html")) throw SearchVerificationCancelled()
                LinovelibHtmlResponse(url, searchPage(listOf("1"), "/search/Book_2.html"))
            }.searchProvider
            repeat(2) {
                val results = provider.search(provider.searchTypes.single(), "Book").readAllSearchPages()
                assertTrue(results.last() is SearchResult.End)
                assertEquals(if (partial) 2 else 1, results.size)
                if (partial) assertTrue(results.first() is SearchResult.MultipleBook)
            }
            assertEquals(if (partial) 4 else 2, attempts)
        }
    }

    @Test
    fun searchLogsKeepProgressWithoutQueriesOrPageUrls() = runBlocking {
        val events = mutableListOf<String>()
        val diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }
        val provider = testWebDataSource(diagnostics = diagnostics) { url ->
            val next = if (url.endsWith("PrivateLoop")) url else null
            LinovelibHtmlResponse(url, searchPage(listOf("1"), next))
        }.searchProvider
        val type = provider.searchTypes.single()
        repeat(2) { provider.search(type, "PrivateTitle").toList() }
        provider.searchRelated("PrivateLoop").toList()
        provider.search(type, "842163").toList()
        provider.search(type, "${LinovelibUrls.HOST}/novel/842163.html").toList()

        assertTrue(events.none { "Private" in it || "842163" in it || LinovelibUrls.HOST in it })
        assertTrue(events.any { "page=1" in it && "books=1" in it })
        assertTrue(events.any { "mode=cache" in it && "results=1" in it })
        assertTrue(events.any { "SEARCH_PAGINATION_LOOP" in it })
    }

    @Test
    fun failedVerificationDoesNotWritePrivateFormDataToTheLog() = runBlocking {
        val messages = mutableListOf<String>()
        val diagnostics = LinovelibDiagnostics { _, _, text, error ->
            messages += text + error?.message.orEmpty()
        }
        val provider = testWebDataSource(diagnostics = diagnostics) {
            throw IllegalArgumentException("Bad captcha URL ?challenge=private-form-data")
        }.searchProvider
        val results = provider.search(provider.searchTypes.single(), "Book").toList()
        assertTrue(results.first() is SearchResult.Error)
        assertTrue(results.last() is SearchResult.End)
        assertTrue(messages.any { "SEARCH_REQUEST_ERROR" in it && "IllegalArgumentException" in it })
        assertTrue(messages.none { "private-form-data" in it })
    }

    @Test
    fun laterRequestOrPageFailuresRetainEmittedBooksWithoutCachingThem() = runBlocking {
        val first = LinovelibUrls.search(LinovelibUrls.HOST, "Book")
        for (failedHtml in listOf(null, "", "<h1>请完成验证</h1>")) {
            var requests = 0
            val provider = testWebDataSource { url ->
                requests++
                LinovelibHtmlResponse(url, if (url == first) {
                    searchPage(listOf("1"), "/search/Book_2.html")
                } else failedHtml ?: error("Request failed"))
            }.searchProvider
            repeat(2) { attempt ->
                val results = provider.search(provider.searchTypes.single(), "Book").readAllSearchPages()
                assertEquals((attempt + 1) * 2, requests)
                assertEquals(2, results.size)
                assertEquals("1", (results[0] as SearchResult.MultipleBook).bookInformation.id)
                assertTrue(results[1] is SearchResult.End)
            }
        }
    }

    @Test
    fun cancelledSearchesDoNotCachePartialResults() = runBlocking {
        val first = LinovelibUrls.search(LinovelibUrls.HOST, "Book")
        val second = "${LinovelibUrls.HOST}/search/Book_2.html"
        val cancelled = CancellationException("Search cancelled")
        val results = mutableListOf<SearchResult>()
        val events = mutableListOf<String>()
        val requested = mutableListOf<String>()
        var cancelSecondPage = true
        val diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }
        val provider = testWebDataSource(diagnostics = diagnostics) { url ->
            requested += url
            if (url == second && cancelSecondPage) throw cancelled
            LinovelibHtmlResponse(url, if (url == first) searchPage(listOf("1"), second) else searchPage(listOf("2")))
        }.searchProvider
        assertSame(cancelled, runCatching {
            provider.search(provider.searchTypes.single(), "Book").readAllSearchPages(results)
        }.exceptionOrNull())
        assertEquals(listOf(first, second), requested)
        assertEquals(1, results.size)
        assertTrue(results.single() is SearchResult.MultipleBook)
        assertTrue(events.none { it.startsWith("SEARCH_REQUEST_ERROR") || it.startsWith("SEARCH_DONE") })

        cancelSecondPage = false
        requested.clear()
        provider.search(provider.searchTypes.single(), "Book").take(1).toList()
        assertEquals(listOf(first), requested)

        val completed = provider.search(provider.searchTypes.single(), "Book").readAllSearchPages()
        assertEquals(listOf(first, first, second), requested)
        assertEquals(listOf("1", "2"), completed.filterIsInstance<SearchResult.MultipleBook>().map { it.bookInformation.id })
        assertTrue(completed.last() is SearchResult.End)
    }

    @Test
    fun completeEmptyListIsCachedButInvalidResponsesAreNot() = runBlocking {
        for ((html, cacheable) in listOf(searchPage(emptyList()) to true, "" to false, "<h1>请完成验证</h1>" to false)) {
            var requests = 0
            val provider = testWebDataSource { url -> requests++; LinovelibHtmlResponse(url, html) }.searchProvider
            repeat(2) {
                val results = provider.search(provider.searchTypes.single(), "Book").toList()
                assertEquals(2, results.size)
                assertTrue(if (cacheable) results[0] is SearchResult.Empty else results[0] is SearchResult.Error)
                assertTrue(results[1] is SearchResult.End)
            }
            assertEquals(if (cacheable) 1 else 2, requests)
        }
    }

    @Test
    fun missingNextLinkDoesNotCacheAListThatAdvertisesMorePages() = runBlocking {
        var requests = 0
        val provider = testWebDataSource { url ->
            requests++
            LinovelibHtmlResponse(url, searchPage(listOf("1")) + "<div id=pagelink>第1/2页</div>")
        }.searchProvider
        repeat(2) {
            val results = provider.search(provider.searchTypes.single(), "Book").toList()
            assertEquals("1", (results[0] as SearchResult.MultipleBook).bookInformation.id)
            assertTrue(results.last() is SearchResult.End)
        }
        assertEquals(2, requests)
    }

    @Test
    fun relatedKeywordSharesTheCompleteListCacheWithNormalSearch() = runBlocking {
        var requests = 0
        val metadata = LinovelibMetadataStore()
        val provider = testWebDataSource(metadata) { url ->
            requests++; LinovelibHtmlResponse(url, searchPage(listOf("1")))
        }.searchProvider

        val initial = provider.searchRelated("Book").toList()
        val initialCard = (initial.first() as SearchResult.MultipleBook).bookInformation
        assertEquals("1", initialCard.id)
        assertEquals("Book 1", initialCard.title)
        assertTrue(initial.last() is SearchResult.End)

        val repeated = provider.search(provider.searchTypes.single(), "Book").toList()
        val repeatedCard = (repeated.first() as SearchResult.MultipleBook).bookInformation
        assertEquals("1", repeatedCard.id)
        assertEquals("Book 1", repeatedCard.title)
        assertNotSame(initialCard, repeatedCard)
        assertTrue(repeated.last() is SearchResult.End)
        assertEquals(1, requests)
        assertNull(metadata.bookInformation("1"))
    }

    @Test
    fun searchPreservesCrossPageEntriesAndKeepsTheExistingSinglePageParsing() = runBlocking {
        val requested = mutableListOf<String>()
        val nextUrl = "${LinovelibUrls.HOST}/search/Book_2.html"
        val provider = testWebDataSource { url ->
            requested += url
            LinovelibHtmlResponse(url, if (requested.size == 1) {
                searchPage(listOf("1", "2", "1"), "/search/Book_2.html")
            } else {
                searchPage(listOf("2", "3", "2"), "#")
            })
        }.searchProvider

        val results = provider.search(provider.searchTypes.single(), "Book").readAllSearchPages()

        assertEquals(listOf("1", "2", "2", "3"), results.filterIsInstance<SearchResult.MultipleBook>().map { it.bookInformation.id })
        assertEquals(listOf("${LinovelibUrls.HOST}/search.html?searchkey=Book", nextUrl), requested)
        assertTrue(results.last() is SearchResult.End)
        assertEquals(1, results.count { it is SearchResult.End })
    }

    @Test
    fun searchPageMetadataDoesNotReplaceTheReturnedSearchResults() = runBlocking {
        val provider = testWebDataSource {
            LinovelibHtmlResponse(
                finalUrl = "https://www.bilinovel.com/search.html?searchkey=example",
                html = """
                    <html><head>
                      <meta property="og:url" content="https://www.bilinovel.com/novel/3768.html">
                    </head><body><ol class="book-ol"><li class="book-li">
                      <a class="book-layout" href="/novel/1667.html"><h4 class="book-title">SAO</h4></a>
                    </li></ol></body></html>
                """.trimIndent()
            )
        }.searchProvider

        val results = provider.search(provider.searchTypes.single(), "example").toList()

        assertEquals(2, results.size)
        assertEquals("1667", (results[0] as SearchResult.MultipleBook).bookInformation.id)
        assertTrue(results[1] is SearchResult.End)
    }

    @Test
    fun redirectedSearchEmitsDirectBookAndEndWithoutASecondRequest() = runBlocking {
        val detailRequests = mutableListOf<String>()
        var searchRequests = 0
        val provider = testWebDataSource(htmlLoader = { url -> detailRequests += url; "" }) {
            searchRequests++
            LinovelibHtmlResponse(
                finalUrl = "https://www.bilinovel.com/novel/3768.html",
                html = "<html><body></body></html>"
            )
        }.searchProvider

        repeat(2) {
            val results = provider.search(provider.searchTypes.single(), "男性禁入").toList()
            assertEquals(2, results.size)
            assertTrue(results[0] is SearchResult.SingleBook)
            assertEquals("3768", (results[0] as SearchResult.SingleBook).bookId)
            assertTrue(results[1] is SearchResult.End)
        }
        assertEquals(2, searchRequests)
        assertTrue(detailRequests.isEmpty())
    }

    @Test
    fun providerNormalizesUnicodeWhitespaceInUserQueries() = runBlocking {
        val requested = mutableListOf<String>()
        val provider = testWebDataSource { query ->
            requested += query
            LinovelibHtmlResponse("${LinovelibUrls.HOST}/novel/3768.html", "")
        }.searchProvider

        val type = provider.searchTypes.single()
        val empty = provider.search(type, " \u3000\u2003 ").toList()
        assertEquals(2, empty.size)
        assertTrue(empty.first() is SearchResult.Empty)
        assertTrue(empty.last() is SearchResult.End)
        assertTrue(requested.isEmpty())

        val queries = listOf("86", "SAO", "${LinovelibUrls.HOST}/novel/3247.html")
        for (query in queries) {
            val results = provider.search(type, "\u3000 $query \u2003").toList()
            assertEquals(2, results.size)
            assertEquals("3768", (results.first() as SearchResult.SingleBook).bookId)
            assertTrue(results.last() is SearchResult.End)
        }
        assertEquals(queries.map { LinovelibUrls.search(LinovelibUrls.HOST, it) }, requested)
    }

    @Test
    fun numbersAndBookLinksAreSubmittedAsKeywords() = runBlocking {
        val requested = mutableListOf<String>()
        val provider = testWebDataSource { url ->
            requested += url
            LinovelibHtmlResponse(url, searchPage(listOf("2345")))
        }.searchProvider

        val queries = listOf("86", "${LinovelibUrls.HOST}/novel/3247.html?from=list#top", "/novel/3247/catalog")
        for (query in queries) {
            val results = provider.search(provider.searchTypes.single(), query).toList()
            assertEquals(2, results.size)
            assertEquals("2345", (results.first() as SearchResult.MultipleBook).bookInformation.id)
            assertTrue(results.last() is SearchResult.End)
        }
        assertEquals(queries.map { LinovelibUrls.search(LinovelibUrls.HOST, it) }, requested)
    }

    @Test
    fun failedSearchRequestsEmitErrorAndEnd() = runBlocking {
        val provider = testWebDataSource { error("Search request failed") }.searchProvider
        val results = provider.search(provider.searchTypes.single(), "query").toList()
        assertTrue(results.first() is SearchResult.Error)
        assertTrue(results.last() is SearchResult.End)
    }

    @Test
    fun laterPageFailureKeepsFirstPageAndNotifiesUserWithoutEmittingHostError() = runBlocking {
        val notifications = mutableListOf<String>()
        val parser = LinovelibHtmlParser()
        val metadata = LinovelibMetadataStore()
        val secondUrl = "${LinovelibUrls.HOST}/search/Book_2.html"
        var failFirstPage = false
        var cancelSecondPage = false
        val provider = LinovelibSearchProvider(
            searchHtmlLoader = { url ->
                when {
                    failFirstPage -> error("First page down")
                    url == secondUrl && cancelSecondPage -> throw SearchVerificationCancelled()
                    url == secondUrl -> error("Second page down")
                    else -> LinovelibHtmlResponse(url, searchPage(listOf("1"), secondUrl))
                }
            },
            parser = parser,
            diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
            metadata = metadata,
            details = LinovelibBookDetails({ error("Unused") }, parser, metadata = metadata),
            onPartialPageError = { notifications += it }
        )

        val partial = provider.search(provider.searchTypes.single(), "Book").readAllSearchPages()
        assertEquals(listOf("1"), partial.filterIsInstance<SearchResult.MultipleBook>().map { it.bookInformation.id })
        assertTrue(partial.none { it is SearchResult.Error })
        assertTrue(partial.last() is SearchResult.End)
        assertEquals(listOf("后续结果加载失败，已保留当前列表，可重新搜索重试"), notifications)

        // 关联书单回退入口在后续页失败时展示书单文案。
        val related = LinovelibRelatedExpandedPageDataSource(provider::searchRelated, "作者：Someone")
        val relatedResults = mutableListOf<SearchResult>()
        related.getResultFlow().collect { result ->
            relatedResults += result
            if (result is SearchResult.MultipleBook) related.loadMore()
        }
        assertEquals(listOf("1"), relatedResults.filterIsInstance<SearchResult.MultipleBook>().map { it.bookInformation.id })
        assertEquals(
            listOf(
                "后续结果加载失败，已保留当前列表，可重新搜索重试",
                "书单后续页加载失败，已保留当前列表"
            ),
            notifications
        )

        // 取消后续页验证不弹失败提示。
        cancelSecondPage = true
        provider.search(provider.searchTypes.single(), "Book").readAllSearchPages()
        assertEquals(2, notifications.size)

        // 首屏失败改走 SearchResult.Error，不重复弹 Toast 提示。
        failFirstPage = true
        val firstFailure = provider.search(provider.searchTypes.single(), "FirstFail").toList()
        assertTrue(firstFailure.first() is SearchResult.Error)
        assertEquals(2, notifications.size)
    }
}
