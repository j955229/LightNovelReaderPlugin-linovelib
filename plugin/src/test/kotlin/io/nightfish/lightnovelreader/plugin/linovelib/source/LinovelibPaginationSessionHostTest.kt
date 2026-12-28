package io.nightfish.lightnovelreader.plugin.linovelib.source

import io.nightfish.lightnovelreader.api.web.explore.filter.SingleChoiceFilter
import io.nightfish.lightnovelreader.api.web.search.SearchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LinovelibPaginationSessionHostTest {
    @Test
    fun repeatedLoadMoreWhileSecondPageIsInFlightCannotRequestTheThirdPage() = runBlocking {
        withTimeout(5_000) {
            val secondStarted = CompletableDeferred<Unit>()
            val releaseSecond = CompletableDeferred<Unit>()
            val displayed = Channel<String>(Channel.UNLIMITED)
            var requests = 0
            val page = LinovelibLinkedExpandedPageDataSource(
                displayTag = "排行", targetUrl = "$HOST/top/weekvisit/1.html",
                loadPage = testListPageLoader {
                    if (++requests == 2) {
                        secondStarted.complete(Unit)
                        releaseSecond.await()
                    }
                    listPage(requests.toString(), lastPage = 3)
                },
                metadata = LinovelibMetadataStore()
            )
            val collection = launch {
                page.getResultFlow().collect {
                    if (it is SearchResult.MultipleBook) displayed.send(it.bookInformation.id)
                }
            }

            assertEquals("1", displayed.receive())
            page.loadMore()
            secondStarted.await()
            repeat(3) { page.loadMore() }
            releaseSecond.complete(Unit)
            assertEquals("2", displayed.receive())
            yield()
            assertEquals(2, requests)
            page.loadMore()
            assertEquals("3", displayed.receive())
            collection.join()
        }
    }

    @Test
    fun twoPagesWithTheSameIdPaginateIndependentlyAndReturningToTheFirstKeepsItsSession() = runBlocking {
        withTimeout(5_000) {
            val requested = mutableListOf<String>()
            val provider = LinovelibExplorePageProvider(
                htmlLoader = { url ->
                    requested += url
                    val id = when {
                        url.endsWith("_3_0.html") -> "300"
                        url.endsWith("_2_0.html") -> "200"
                        else -> "100"
                    }
                    listPage(id, lastPage = 3)
                },
                parser = LinovelibHtmlParser(),
                searchRelated = { flowOf(SearchResult.End()) },
                metadata = LinovelibMetadataStore(),
                loadHomepageRows = { error("Unexpected homepage load") }
            )
            val first = provider.exploreExpandedPageDataSourceMap.getValue(LinovelibExplorePageProvider.WENKU_PAGE_ID)
            val firstRegion = first.filters.first() as SingleChoiceFilter
            firstRegion.value = "日本轻小说"
            val firstResults = Channel<SearchResult>(Channel.UNLIMITED)
            val secondResults = Channel<SearchResult>(Channel.UNLIMITED)
            first.loadMore() // No session yet: this must not queue a request for the next collection.
            val firstCollection = launch { first.getResultFlow().collect { firstResults.send(it) } }
            var secondCollection: Job? = null
            try {
                assertEquals("100", (firstResults.receive() as SearchResult.MultipleBook).bookInformation.id)
                val second = provider.exploreExpandedPageDataSourceMap.getValue(LinovelibExplorePageProvider.WENKU_PAGE_ID)
                assertEquals("不限", (second.filters.first() as SingleChoiceFilter).value)
                secondCollection = launch { second.getResultFlow().collect { secondResults.send(it) } }
                assertEquals("100", (secondResults.receive() as SearchResult.MultipleBook).bookInformation.id)

                first.loadMore()
                assertEquals("200", (firstResults.receive() as SearchResult.MultipleBook).bookInformation.id)
                assertTrue(secondResults.tryReceive().isFailure)
                secondCollection.cancelAndJoin()

                assertEquals("日本轻小说", firstRegion.value)
                first.loadMore()
                assertEquals("300", (firstResults.receive() as SearchResult.MultipleBook).bookInformation.id)
                assertTrue(firstResults.receive() is SearchResult.End)
                firstCollection.join()
                assertEquals(listOf(
                    "$HOST/wenku/lastupdate_0_0_0_1_0_0_0_1_0.html",
                    "$HOST/wenku/lastupdate_0_0_0_0_0_0_0_1_0.html",
                    "$HOST/wenku/lastupdate_0_0_0_1_0_0_0_2_0.html",
                    "$HOST/wenku/lastupdate_0_0_0_1_0_0_0_3_0.html"
                ), requested)
            } finally {
                firstCollection.cancelAndJoin()
                secondCollection?.cancelAndJoin()
            }
        }
    }

    @Test
    fun eachCollectionSnapshotsFiltersAndResetsPagingDeduplicationAndPendingRequests() = runBlocking {
        withTimeout(5_000) {
            val filters = LinovelibWenkuFilters(HOST)
            val region = filters.filters.first() as SingleChoiceFilter
            val requested = mutableListOf<String>()
            val page = LinovelibLinkedExpandedPageDataSource(
                displayTag = "文库", targetUrl = "$HOST/wenku/",
                loadPage = testListPageLoader { url ->
                    requested += url
                    listPage(if (url.endsWith("_2_0.html")) "200" else "100")
                },
                filters = filters.filters, filteredUrl = { filters.url() },
                metadata = LinovelibMetadataStore()
            )
            val flow = page.getResultFlow()
            val results = Channel<SearchResult>(Channel.UNLIMITED)
            region.value = "日本轻小说"
            val first = launch { flow.collect { results.send(it) } }
            var second: Job? = null
            try {
                assertEquals("100", (results.receive() as SearchResult.MultipleBook).bookInformation.id)
                region.value = "华文轻小说"
                page.loadMore()
                assertEquals("200", (results.receive() as SearchResult.MultipleBook).bookInformation.id)
                assertTrue(results.receive() is SearchResult.End)
                first.join()
                page.loadMore() // A completed session must not leave a request for the next one.

                second = launch { flow.collect { results.send(it) } }
                assertEquals("100", (results.receive() as SearchResult.MultipleBook).bookInformation.id)
                assertTrue(results.tryReceive().isFailure)
                assertEquals(3, requested.size)
                page.loadMore()
                assertEquals("200", (results.receive() as SearchResult.MultipleBook).bookInformation.id)
                assertTrue(results.receive() is SearchResult.End)
                second.join()
                assertEquals(listOf(
                    "$HOST/wenku/lastupdate_0_0_0_1_0_0_0_1_0.html",
                    "$HOST/wenku/lastupdate_0_0_0_1_0_0_0_2_0.html",
                    "$HOST/wenku/lastupdate_0_0_0_2_0_0_0_1_0.html",
                    "$HOST/wenku/lastupdate_0_0_0_2_0_0_0_2_0.html"
                ), requested)
            } finally {
                first.cancelAndJoin()
                second?.cancelAndJoin()
            }
        }
    }

    @Test
    fun cancelledFilterSnapshotCannotRequestOrReplaceANewerCollection() = runBlocking {
        withTimeout(5_000) {
            val oldSnapshotStarted = CompletableDeferred<Unit>()
            val releaseOldSnapshot = CountDownLatch(1)
            val snapshots = AtomicInteger()
            val requested = CopyOnWriteArrayList<String>()
            val oldResults = mutableListOf<SearchResult>()
            val newResults = Channel<SearchResult>(Channel.UNLIMITED)
            val page = LinovelibLinkedExpandedPageDataSource(
                displayTag = "排行",
                targetUrl = "$HOST/top/weekvisit/1.html",
                loadPage = testListPageLoader { url ->
                    requested += url
                    listPage(if (url.endsWith("/2.html")) "200" else "100")
                },
                filteredUrl = {
                    if (snapshots.incrementAndGet() == 1) {
                        oldSnapshotStarted.complete(Unit)
                        check(releaseOldSnapshot.await(5, TimeUnit.SECONDS))
                        "$HOST/top/weekvisit/1.html"
                    } else {
                        "$HOST/top/monthvisit/1.html"
                    }
                },
                metadata = LinovelibMetadataStore()
            )
            val oldCollection = launch(Dispatchers.Default) { page.getResultFlow().collect { oldResults += it } }
            var newCollection: Job? = null
            try {
                oldSnapshotStarted.await()
                oldCollection.cancel()
                newCollection = launch { page.getResultFlow().collect { newResults.send(it) } }
                assertEquals("100", (newResults.receive() as SearchResult.MultipleBook).bookInformation.id)

                releaseOldSnapshot.countDown()
                oldCollection.join()

                assertTrue(oldResults.isEmpty())
                assertEquals(listOf("$HOST/top/monthvisit/1.html"), requested.toList())
                page.loadMore()
                assertEquals("200", (newResults.receive() as SearchResult.MultipleBook).bookInformation.id)
                assertTrue(newResults.receive() is SearchResult.End)
                newCollection.join()
            } finally {
                releaseOldSnapshot.countDown()
                oldCollection.cancelAndJoin()
                newCollection?.cancelAndJoin()
            }
        }
    }

    @Test
    fun lateCompletionOfACancelledRequestCannotEmitResultsOrClearTheNewerSession() = runBlocking {
        withTimeout(5_000) {
            val oldRequestStarted = CompletableDeferred<Unit>()
            val releaseOldRequest = CompletableDeferred<Unit>()
            val requested = mutableListOf<String>()
            val oldResults = mutableListOf<SearchResult>()
            val newResults = Channel<SearchResult>(Channel.UNLIMITED)
            val page = LinovelibLinkedExpandedPageDataSource(
                displayTag = "排行", targetUrl = "$HOST/top/weekvisit/1.html",
                loadPage = testListPageLoader { url ->
                    requested += url
                    if (requested.size == 1) {
                        oldRequestStarted.complete(Unit)
                        // Model a transport that returns after its caller has already cancelled.
                        withContext(NonCancellable) { releaseOldRequest.await() }
                        listPage("999")
                    } else {
                        listPage(if (url.endsWith("/2.html")) "200" else "100")
                    }
                },
                metadata = LinovelibMetadataStore()
            )
            val old = launch { page.getResultFlow().collect { oldResults += it } }
            var current: Job? = null
            try {
                oldRequestStarted.await()
                old.cancel()
                current = launch { page.getResultFlow().collect { newResults.send(it) } }
                assertEquals("100", (newResults.receive() as SearchResult.MultipleBook).bookInformation.id)
                releaseOldRequest.complete(Unit)
                old.join()
                assertTrue(oldResults.isEmpty())

                page.loadMore()
                assertEquals("200", (newResults.receive() as SearchResult.MultipleBook).bookInformation.id)
                assertTrue(newResults.receive() is SearchResult.End)
                current.join()
                assertEquals(listOf(
                    "$HOST/top/weekvisit/1.html", "$HOST/top/weekvisit/1.html", "$HOST/top/weekvisit/2.html"
                ), requested)
            } finally {
                releaseOldRequest.complete(Unit)
                old.cancelAndJoin()
                current?.cancelAndJoin()
            }
        }
    }

    @Test
    fun cancellationFromURLSnapshotOrLoaderEmitsNoTerminalResultAndAllowsRecollection() = runBlocking {
        withTimeout(5_000) {
            for (cancelInSnapshot in listOf(true, false)) {
                var firstAttempt = true
                val page = LinovelibLinkedExpandedPageDataSource(
                    displayTag = "排行", targetUrl = "$HOST/top/weekvisit/1.html",
                    filteredUrl = {
                        if (firstAttempt && cancelInSnapshot) throw CancellationException("Snapshot cancelled")
                        "$HOST/top/weekvisit/1.html"
                    },
                    loadPage = testListPageLoader {
                        if (firstAttempt) throw CancellationException("Request cancelled")
                        listPage("100", lastPage = 1)
                    },
                    metadata = LinovelibMetadataStore()
                )
                val cancelledResults = mutableListOf<SearchResult>()
                val cancelled = launch { page.getResultFlow().collect { cancelledResults += it } }
                cancelled.join()
                assertTrue(cancelled.isCancelled)
                assertTrue(cancelledResults.isEmpty())

                firstAttempt = false
                page.loadMore()
                val refreshed = page.getResultFlow().toList()
                assertEquals(2, refreshed.size)
                assertEquals("100", (refreshed.first() as SearchResult.MultipleBook).bookInformation.id)
                assertTrue(refreshed.last() is SearchResult.End)
            }
        }
    }

    private fun listPage(bookId: String, lastPage: Int = 2) = """
        <div id="pagelink">第1/${lastPage}页</div>
        <a class="book-layout" href="/novel/$bookId.html"><span class="book-title">Book $bookId</span></a>
    """.trimIndent()

    private companion object {
        const val HOST = "https://www.bilinovel.net"
    }
}
