package io.nightfish.lightnovelreader.plugin.linovelib.source

import android.content.ContextWrapper
import io.nightfish.lightnovelreader.api.web.WebBookDataSource
import io.nightfish.lightnovelreader.api.web.search.SearchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Run against the installed host: the Maven API cannot reproduce the renamed callback type. */
class LinovelibHostDataSourceHostTest {
    @Test
    fun retainedRelatedPageDeliversLoadMoreToTheReenabledSearchProvider() = runBlocking {
        withTimeout(3_000) {
            val original = source()
            val oldHome = original.explorePageProvider as LinovelibExplorePageProvider
            val id = oldHome.registerRelatedPage("作者：86")
            val page = oldHome.exploreExpandedPageDataSourceMap.getValue(id)
            val requests = mutableListOf<String>()
            val replacement = testWebDataSource { url ->
                requests += url
                val html = if (url.endsWith("_2.html")) {
                    searchPage(listOf("2"))
                } else {
                    searchPage(listOf("1"), "/search/Author_2.html")
                }
                LinovelibHtmlResponse(url, html)
            }
            original.reenabledSource = { replacement }
            val displayed = mutableListOf<String>()
            page.getResultFlow().collect {
                if (it is SearchResult.MultipleBook) {
                    displayed += it.bookInformation.id
                    if (displayed.size == 1) page.loadMore()
                }
            }
            assertEquals(listOf("1", "2"), displayed)
            assertEquals(2, requests.size)
        }
    }

    @Test
    fun cachedSearchEntryUsesTheReenabledInstanceOnlyForTheSameSource() = runBlocking {
        val original = source()
        val cached = LinovelibHostDataSource.wrap(original) { _, _ -> }
        val local = cached.searchProvider
        val retained = cached.explorePageProvider as LinovelibExplorePageProvider
        val pageId = retained.registerRelatedPage("作者：86")
        val replacement = testWebDataSource(htmlLoader = { "<h1 class=book-title>New title</h1>" }) { url ->
            LinovelibHtmlResponse(url, searchPage(listOf("123")))
        }
        original.reenabledSource = { replacement }
        assertSame(replacement.searchProvider, cached.searchProvider)
        assertSame(retained, cached.explorePageProvider)
        val page = retained.exploreExpandedPageDataSourceMap.getValue(pageId)
        val book = page.getResultFlow().toList().first() as SearchResult.MultipleBook
        assertEquals("123", book.bookInformation.id)
        assertSame(original.cache, cached.cache)
        assertEquals("New title", cached.getBookInformation("1667").title)
        val other = object : WebBookDataSource by replacement {
            override val id = replacement.id + 1
        }
        original.reenabledSource = { other }
        assertSame(local, cached.searchProvider)
        assertEquals("Live title", cached.getBookInformation("1667").title)
    }

    @Test
    fun retainedHomeCanOpenLinksLoadedByTheNewDetailScreen() = runBlocking {
        val original = source()
        val home = original.explorePageProvider as LinovelibExplorePageProvider
        val oldId = home.registerRelatedPage("旧书单")
        val replacement = source {
            """<h1 class="book-title">Book</h1><span class="authorname"><a href="/authorarticle/name.html">Name</a></span>"""
        }
        val current = replacement.explorePageProvider as LinovelibExplorePageProvider
        var route: String? = null
        val active = LinovelibHostDataSource.wrap(replacement) { tag, _ -> route = current.registerRelatedPage(tag) }
        original.reenabledSource = { active }
        val detailEntry = source()
        detailEntry.reenabledSource = { active }
        detailEntry.getBookInformation("3095")

        original.openRelatedPage("作者：Name", null)
        val pages = home.exploreExpandedPageDataSourceMap
        assertEquals("旧书单", pages.getValue(oldId).title)
        assertTrue(pages.getValue(requireNotNull(route)) is LinovelibLinkedExpandedPageDataSource)
    }

    @Test
    fun reenabledDynamicThemeOverridesOldStaticFallback() = runBlocking {
        val oldRequests = mutableListOf<String>()
        val newRequests = mutableListOf<String>()
        val original = source { url ->
            oldRequests += url
            "<ol class=\"book-ol\"></ol>"
        }
        val home = original.explorePageProvider as LinovelibExplorePageProvider
        // 旧实例无元数据时点击主题，登记了静态主题兜底。
        val oldId = home.registerRelatedPage("推理")

        val replacement = source { url ->
            newRequests += url
            if (url.endsWith("/novel/3095.html")) {
                """<h1 class="book-title">Book</h1>
                   <span class="tag-small-group"><em class="tag-small red"><a href="/wenku/goodnum_97_0_0_0_0_0_0_1_0.html">推理</a></em></span>"""
            } else {
                "<ol class=\"book-ol\"></ol>"
            }
        }
        val current = replacement.explorePageProvider as LinovelibExplorePageProvider
        var route: String? = null
        val active = LinovelibHostDataSource.wrap(replacement) { tag, _ -> route = current.registerRelatedPage(tag) }
        original.reenabledSource = { active }
        replacement.getBookInformation("3095")

        original.openRelatedPage("推理", null)
        val pageId = requireNotNull(route)
        assertEquals(oldId, pageId)
        home.exploreExpandedPageDataSourceMap.getValue(pageId).getResultFlow().toList()

        assertTrue(oldRequests.isEmpty())
        assertTrue(newRequests.contains("${LinovelibUrls.HOST}/wenku/goodnum_97_0_0_0_0_0_0_1_0.html"))
    }

    @Test
    fun forwardedTagClickPreservesTheOriginalFailure() {
        val original = source()
        val failure = IllegalArgumentException("Invalid route")
        val active = LinovelibHostDataSource.wrap(source()) { _, _ -> throw failure }
        original.reenabledSource = { active }
        val retained = LinovelibHostDataSource.wrap(original, original::openRelatedPage)
        val thrown = runCatching { LinovelibHostDataSource.tagClickMethod.invoke(retained, "科幻", null) }
        assertSame(failure, thrown.exceptionOrNull()?.cause)
    }

    @Test
    fun actualHostCallbackDispatchesAuthorAndTagToPlugin() {
        val received = mutableListOf<String>()
        val wrapped = LinovelibHostDataSource.wrap(source()) { tag, controller ->
            received += tag
            assertNull(controller)
        }
        val callback = WebBookDataSource::class.java.methods.single { it.name == "progressBookTagClick" }
        // A concrete method with the real host descriptor must exist, rather than inheriting its no-op.
        assertNotNull(wrapped.javaClass.getDeclaredMethod(callback.name, *callback.parameterTypes))
        // Navigation itself is exercised by UI tests; null isolates the actual interface dispatch here.
        callback.invoke(wrapped, "作者：川原砾", null)
        callback.invoke(wrapped, "科幻", null)
        assertEquals(listOf("作者：川原砾", "科幻"), received)
    }

    @Test
    fun proxyPreservesSourceObjectsAndSuspendingBookResults() = runBlocking {
        val original = source()
        val wrapped = LinovelibHostDataSource.wrap(original) { _, _ -> fail("Unexpected tag callback") }
        assertEquals(original.id, wrapped.id)
        assertSame(original.cache, wrapped.cache)
        assertSame(original.explorePageProvider, wrapped.explorePageProvider)
        assertSame(original.searchProvider, wrapped.searchProvider)
        assertEquals("Live title", wrapped.getBookInformation("1667").title)
        assertTrue(wrapped == wrapped)
        assertFalse(wrapped == original)
        assertEquals(System.identityHashCode(wrapped), wrapped.hashCode())
    }

    @Test
    fun delegatedCancellationIsNotWrappedInReflectionException() = runBlocking {
        val cancelled = CancellationException("Cancelled by caller")
        val wrapped = LinovelibHostDataSource.wrap(source { throw cancelled }) { _, _ -> }
        assertSame(cancelled, runCatching { wrapped.getBookInformation("1667") }.exceptionOrNull())
    }

    @Test
    fun blankTagDoesNotRegisterPageOrNavigate() {
        val original = source()
        val wrapped = LinovelibHostDataSource.wrap(original, onTagClick = original::openRelatedPage)
        val pages = (original.explorePageProvider as LinovelibExplorePageProvider).exploreExpandedPageDataSourceMap
        val before = pages.keys.toSet()
        LinovelibHostDataSource.tagClickMethod.invoke(wrapped, "  ", null)
        assertEquals(before, pages.keys)
    }

    @Test
    fun blankBookOrChapterIdReturnsEmptyChapterWithoutNetworkOrErrorLog() = runBlocking {
        withTimeout(5_000) {
            val requests = AtomicInteger()
            val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            val worker = Thread({
                while (!server.isClosed) {
                    val socket = try {
                        server.accept()
                    } catch (_: IOException) {
                        break
                    }
                    requests.incrementAndGet()
                    runCatching {
                        socket.use { client ->
                            client.getOutputStream().write(
                                "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                    .toByteArray(Charsets.ISO_8859_1)
                            )
                        }
                    }
                }
            }, "linovelib-blank-chapter-guard-test").apply {
                isDaemon = true
                start()
            }
            try {
                val events = CopyOnWriteArrayList<String>()
                val dataSource = LinovelibWebDataSource(
                    context = object : ContextWrapper(null) {
                        override fun getFilesDir() = File("/data/local/tmp/linovelib-host-test-unused")
                    },
                    metadata = LinovelibMetadataStore(),
                    diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message },
                    host = "http://127.0.0.1:${server.localPort}"
                )
                val wrapped = LinovelibHostDataSource.wrap(dataSource, dataSource::openRelatedPage)

                val blankCases = listOf(
                    "" to "2013",
                    "   " to "2013",
                    "linovelib-v3:" to "2013",
                    "linovelib-v3:  " to "2013",
                    "101" to "",
                    "101" to "   ",
                    "linovelib-v3:101" to "",
                    "linovelib-v3:101" to "   "
                )
                for ((chapterId, bookId) in blankCases) {
                    val content = wrapped.getChapterContent(chapterId, bookId)
                    assertTrue("Expected empty chapter for ($chapterId, $bookId)", content.isEmpty())
                    assertEquals(LinovelibChapterIds.forApp(chapterId), content.id)
                }

                for ((chapterId, bookId) in listOf("" to "2013", "linovelib-v3:" to "2013", "linovelib-v3:101" to "   ")) {
                    var failure: Throwable? = null
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        coroutineContext[Job]?.cancel(CancellationException("Already cancelled"))
                        failure = runCatching {
                            wrapped.getChapterContent(chapterId, bookId)
                        }.exceptionOrNull()
                    }.join()
                    assertTrue(
                        "Expected CancellationException for ($chapterId, $bookId), got $failure",
                        failure is CancellationException
                    )
                }

                assertEquals(0, requests.get())
                assertTrue(events.none { it.startsWith("CHAPTER_ERROR") })
            } finally {
                runCatching { server.close() }
                worker.join(2_000)
            }
        }
    }

    private fun source(load: suspend (String) -> String = { "<h1 class=\"book-title\">Live title</h1>" }) =
        testWebDataSource(htmlLoader = load)
}
