package io.nightfish.lightnovelreader.plugin.linovelib.source

import android.content.Context
import io.nightfish.lightnovelreader.api.book.BookInformation
import io.nightfish.lightnovelreader.api.util.Cache
import io.nightfish.lightnovelreader.api.web.WebBookDataSource
import io.nightfish.lightnovelreader.api.web.search.SearchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class LinovelibBookDetailsHostTest {
    @Test
    fun failedRefreshDoesNotReturnOldDetailsForTheHostToCacheAgain() = runBlocking {
        var local: BookInformation? = null
        val reads = mutableListOf<String>()
        val metadata = LinovelibMetadataStore { id -> local.also { reads += id } }
        var requests = 0
        val source = testWebDataSource(metadata, htmlLoader = {
            when (++requests) {
                1 -> detail("First")
                2 -> throw IOException("Offline")
                3 -> "<html>Invalid detail</html>"
                else -> detail("Updated")
            }
        })

        local = source.getBookInformation("1").copy()
        assertEquals("First", local.title)
        assertTrue(reads.isEmpty())
        // 宿主缓存到期后重新取详情。空结果让宿主继续用本地资料，并允许下次联网。
        repeat(2) {
            val failed = source.getBookInformation("1")
            assertEquals("1", failed.id)
            assertTrue(failed.isEmpty())
        }
        assertTrue(reads.isEmpty())
        assertEquals("Updated", source.getBookInformation("1").title)
        assertEquals(4, requests)
    }

    @Test
    fun failedDetailsReturnEmptyWithoutFallbackOrLocalStorageReads() = runBlocking {
        val reads = mutableListOf<String>()
        var failLocalRead = false
        val metadata = LinovelibMetadataStore { id ->
            reads += id
            if (failLocalRead) error("Detail failure must not query local storage")
            null
        }
        metadata.createListCard(ParsedExploreBook("1", "Summary", "Writer", ""))
        metadata.rememberBook(LinovelibHtmlParser().parseBookInformation("2", detail("Previous")))
        assertEquals(listOf("1"), reads)
        failLocalRead = true

        var failure: Throwable? = IOException("Offline")
        val source = testWebDataSource(metadata, htmlLoader = {
            failure?.let { throw it }
            "<html>Invalid detail</html>"
        })

        for (nextFailure in listOf<Throwable?>(IOException("Offline"), null)) {
            failure = nextFailure
            for (bookId in listOf("1", "2")) {
                val failed = source.getBookInformation(bookId)
                assertEquals(bookId, failed.id)
                assertTrue(failed.isEmpty())
            }
        }
        assertEquals(listOf("1"), reads)
        assertNull(metadata.bookInformation("1"))
        assertEquals("Previous", metadata.bookInformation("2")?.title)
    }

    @Test
    fun localBookSavedAfterListLookupIsProtectedOnDetailFailure() = runBlocking {
        var local: BookInformation? = null
        var reads = 0
        val metadata = LinovelibMetadataStore { local.also { reads++ } }
        val summary = ParsedExploreBook("1", "Summary", "Writer", "")
        metadata.createListCard(summary)
        local = LinovelibHtmlParser().parseBookInformation("1", detail("Saved")).toMutableBookInformation()
        val source = testWebDataSource(metadata, htmlLoader = { throw IOException("Offline") })

        val failed = source.getBookInformation("1")
        assertEquals("1", failed.id)
        assertTrue(failed.isEmpty())
        assertEquals(1, reads)
    }

    @Test
    fun detailsAlwaysFetchLiveAndFailDirectlyWithoutFallback() = runBlocking {
        val metadata = LinovelibMetadataStore()
        metadata.createListCard(ParsedExploreBook("1", "Summary", "Writer", ""))
        var html = "<html>Verification required</html>"
        var failure: Throwable? = null
        val requests = mutableListOf<String>()
        val events = mutableListOf<String>()
        val source = source(metadata, events) { url ->
            requests += url
            failure?.let { throw it }
            html
        }

        val initialInvalid = source.getBookInformation("1")
        assertEquals("1", initialInvalid.id)
        assertTrue(initialInvalid.isEmpty())
        assertTrue(events.isEmpty())

        html = detail("Fresh")
        assertEquals("Fresh", source.getBookInformation("1").title)
        assertEquals("${LinovelibUrls.HOST}/author/a.html", metadata.relatedTarget("作者：Author"))

        html = "<html>Verification required</html>"
        val subsequentInvalid = source.getBookInformation("1")
        assertEquals("1", subsequentInvalid.id)
        assertTrue(subsequentInvalid.isEmpty())
        assertEquals("Fresh", metadata.bookInformation("1")?.title)
        assertTrue(events.isEmpty())

        failure = IllegalStateException("Unavailable")
        val failedLoaded = source.getBookInformation("1")
        assertEquals("1", failedLoaded.id)
        assertTrue(failedLoaded.isEmpty())
        val failedUnknown = source.getBookInformation("2")
        assertEquals("2", failedUnknown.id)
        assertTrue(failedUnknown.isEmpty())
        assertEquals(5, requests.size)
        assertEquals(2, events.count { it.startsWith("BOOK_ERROR ") })
    }

    @Test
    fun hostCacheWrapperDoesNotCacheFailedDetailAndCachesSubsequentSuccess() = runBlocking {
        val reads = mutableListOf<String>()
        val metadata = LinovelibMetadataStore { id ->
            reads += id
            null
        }
        var detailRequests = 0
        val source = testWebDataSource(
            metadata = metadata,
            htmlLoader = {
                when (++detailRequests) {
                    1 -> throw IOException("Offline")
                    2 -> """
                        ${detail("Recovered")}
                        <div id="bookSummary"><content>Full synopsis</content></div>
                        <div class="book-detail-info"><span class="book-meta book-layout-inline">72.1万字</span></div>
                        <div class="book-status">最后更新 2026-10-20</div>
                    """.trimIndent()
                    else -> error("Cached detail should not fetch again (request #$detailRequests)")
                }
            },
            searchHtmlLoader = { url -> LinovelibHtmlResponse(url, searchPage(listOf("1"))) }
        )
        val cached = Class.forName("indi.dmzz_yyhyy.lightnovelreader.data.web.CacheWebBookDataSource")
            .getConstructor(Cache::class.java, WebBookDataSource::class.java)
            .newInstance(source.cache, source) as WebBookDataSource

        val listed = cached.searchProvider
            .search(cached.searchProvider.searchTypes.single(), "Book")
            .toList()
            .filterIsInstance<SearchResult.MultipleBook>()
            .single()
            .bookInformation
        assertEquals("1", listed.id)
        assertEquals(listOf("1"), reads)

        val failed = cached.getBookInformation("1")
        assertEquals("1", failed.id)
        assertTrue(failed.isEmpty())
        assertEquals(1, detailRequests)
        assertEquals(listOf("1"), reads)

        val loaded = cached.getBookInformation("1")
        assertFalse(loaded.isEmpty())
        assertEquals("1", loaded.id)
        assertEquals("Recovered", loaded.title)
        assertEquals("Author", loaded.author)
        assertEquals("Full synopsis", loaded.description)
        assertEquals(721_000, loaded.wordCount.count)
        assertEquals("2026-10-20T00:00", loaded.lastUpdated.toString())
        assertEquals(2, detailRequests)

        val fromCache = cached.getBookInformation("1")
        assertFalse(fromCache.isEmpty())
        assertEquals("1", fromCache.id)
        assertEquals("Recovered", fromCache.title)
        assertEquals("Full synopsis", fromCache.description)
        assertEquals(721_000, fromCache.wordCount.count)
        assertEquals(2, detailRequests)
    }

    @Test
    fun detailCancellationPropagatesWithoutFallbackOrFailureLog() = runBlocking {
        val metadata = LinovelibMetadataStore()
        val cancelled = CancellationException("Cancelled")
        val events = mutableListOf<String>()
        val source = source(metadata, events) { throw cancelled }
        assertSame(cancelled, runCatching { source.getBookInformation("1") }.exceptionOrNull())
        assertFalse(events.any { it.contains("ERROR") })
        assertNull(metadata.bookInformation("1"))
    }

    @Test
    fun canonicalSearchRedirectSuppliesFullDetailsForTheMatchingBookOnlyOnce() = runBlocking {
        val host = LinovelibUrls.HOST
        val detailUrl = LinovelibUrls.book(host, "1")
        val unrelatedUrl = LinovelibUrls.book(host, "2")
        val requests = mutableListOf<String>()
        val redirectedHtml = """
            ${detail("Redirected")}
            <div id="bookSummary"><content>Full synopsis from the redirect</content></div>
            <div class="book-detail-info"><span class="book-meta book-layout-inline">72.1万字</span></div>
            <div class="book-status">最后更新 2026-10-20</div>
        """.trimIndent()
        val source = testWebDataSource(htmlLoader = { url ->
            requests += url
            detail(if (url == unrelatedUrl) "Other book" else "Fresh detail")
        }) { url ->
            requests += url
            LinovelibHtmlResponse(detailUrl, redirectedHtml)
        }
        val provider = source.searchProvider
        val searchUrl = LinovelibUrls.search(host, "query")

        val results = provider.search(provider.searchTypes.single(), "query").toList()
        val card = (results.first() as SearchResult.MultipleBook).bookInformation
        assertTrue(results.last() is SearchResult.End)
        assertEquals(listOf(searchUrl), requests)

        assertEquals("Other book", source.getBookInformation("2").title)
        val opened = source.getBookInformation(card.id)
        assertEquals(listOf(searchUrl, unrelatedUrl), requests)
        assertNotSame(card, opened)
        assertEquals("1", opened.id)
        assertEquals("Redirected", opened.title)
        assertEquals("Author", opened.author)
        assertEquals("Full synopsis from the redirect", opened.description)
        assertEquals(721_000, opened.wordCount.count)
        assertEquals("2026-10-20T00:00", opened.lastUpdated.toString())

        assertEquals("Fresh detail", source.getBookInformation(card.id).title)
        assertEquals(listOf(searchUrl, unrelatedUrl, detailUrl), requests)
    }

    @Test
    fun invalidCanonicalRedirectClearsPriorHandoffAndKeepsSingleBookFallback() = runBlocking {
        val metadata = LinovelibMetadataStore()
        val detailUrl = LinovelibUrls.book(LinovelibUrls.HOST, "1")
        var html = detail("Redirected")
        val requests = mutableListOf<String>()
        val source = testWebDataSource(metadata, htmlLoader = { url ->
            requests += url
            detail("Fresh detail")
        }) { LinovelibHtmlResponse(detailUrl, html) }
        val provider = source.searchProvider

        val invalidPages = listOf(
            "<html>Verification required</html>",
            detail("Redirected") + "<div class=\"book-status\">最后更新 2026-02-30</div>"
        )
        for ((index, invalidPage) in invalidPages.withIndex()) {
            html = detail("Redirected")
            assertTrue(provider.search(provider.searchTypes.single(), "query").toList().first() is SearchResult.MultipleBook)
            html = invalidPage
            val fallback = provider.search(provider.searchTypes.single(), "query").toList().first() as SearchResult.SingleBook
            assertEquals("Redirected", metadata.bookInformation("1")?.title)
            assertEquals(index, requests.size)
            assertEquals("Fresh detail", source.getBookInformation(fallback.bookId).title)
        }
        assertEquals(List(invalidPages.size) { detailUrl }, requests)
    }

    @Test
    fun noncanonicalRedirectCanRenderACardButOpeningItStillFetchesDetails() = runBlocking {
        val requests = mutableListOf<String>()
        val source = testWebDataSource(htmlLoader = { url ->
            requests += url
            detail("Fresh detail")
        }) { LinovelibHtmlResponse("https://example.test/novel/1.html", detail("Redirected")) }
        val provider = source.searchProvider

        val results = provider.search(provider.searchTypes.single(), "query").toList()
        val card = (results.first() as SearchResult.MultipleBook).bookInformation
        assertEquals("Redirected", card.title)
        assertEquals("Fresh detail", source.getBookInformation(card.id).title)
        assertEquals(listOf(LinovelibUrls.book(LinovelibUrls.HOST, "1")), requests)
    }

    @Test
    fun repeatedLoadKeepsTheActiveOfflineProbeJob() {
        val source = source(LinovelibMetadataStore(), mutableListOf()) { error("No detail request expected") }
        val probe = Job()
        val field = LinovelibWebDataSource::class.java.getDeclaredField("offlineProbeJob").apply {
            isAccessible = true
            set(source, probe)
        }
        try {
            source.onLoad()
            source.onLoad()
            assertSame(probe, field.get(source))
            assertTrue(probe.isActive)
        } finally {
            (field.get(source) as Job).cancel()
            probe.cancel()
        }
    }

    @Test
    fun publicHostConstructorRemainsAvailable() {
        assertNotNull(LinovelibWebDataSource::class.java.getConstructor(Context::class.java))
    }

    private fun source(
        metadata: LinovelibMetadataStore,
        events: MutableList<String>,
        load: suspend (String) -> String
    ) = testWebDataSource(metadata, LinovelibDiagnostics { _, _, message, _ -> events += message }, load)

    private fun detail(title: String) =
        "<h1 class=\"book-title\">$title</h1><span class=\"authorname\"><a href=\"/author/a.html\">Author</a></span>"
}
