package io.nightfish.lightnovelreader.plugin.linovelib.source

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.net.Uri
import io.nightfish.lightnovelreader.api.book.BookInformation
import io.nightfish.lightnovelreader.api.book.BookVolumes
import io.nightfish.lightnovelreader.api.book.ChapterContent
import io.nightfish.lightnovelreader.api.book.ChapterInformation
import io.nightfish.lightnovelreader.api.book.MutableChapterContent
import io.nightfish.lightnovelreader.api.book.Volume
import io.nightfish.lightnovelreader.api.content.builder.ContentBuilder
import io.nightfish.lightnovelreader.api.content.builder.simpleText
import io.nightfish.lightnovelreader.api.web.WebBookDataSource
import io.nightfish.lightnovelreader.api.web.search.SearchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.lang.reflect.UndeclaredThrowableException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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

    @Test
    fun chainedReenableDelegationForwardsFromFirstToLatestActiveSource() = runBlocking {
        val context = unusedContext()
        val volume = sampleVolume("linovelib-v3:353798")
        val cOfflineFlow = MutableStateFlow(true)
        val cCoverUri = Uri.parse("file:///tmp/c-cover.jpg")
        val cVolumes = BookVolumes("5650", listOf(volume))
        val cChapter = chapterContent("linovelib-v3:353798", "From C", "Body C")
        val aRequests = mutableListOf<String>()
        val bRequests = mutableListOf<String>()
        var cOfflineChecks = 0

        val a = source { url -> aRequests += url; "<h1 class=\"book-title\">From A</h1>" }
        val b = source { url -> bRequests += url; "<h1 class=\"book-title\">From B</h1>" }
        val cBase = source { "<h1 class=\"book-title\">From C</h1>" }
        val c = object : WebBookDataSource by cBase {
            override val offLine: Boolean get() = cOfflineFlow.value
            override val isOffLineFlow: StateFlow<Boolean> get() = cOfflineFlow
            override suspend fun isOffLine(): Boolean {
                cOfflineChecks++
                return cOfflineFlow.value
            }
            override suspend fun getBookVolumes(id: String): BookVolumes = cVolumes
            override suspend fun getChapterContent(chapterId: String, bookId: String): ChapterContent = cChapter
            override suspend fun getCoverUriInVolume(
                bookId: String,
                volume: Volume,
                volumeChapterContentMap: MutableMap<String, ChapterContent>,
                context: Context
            ): Uri = cCoverUri
        }
        val wrappedA = LinovelibHostDataSource.wrap(a, a::openRelatedPage)
        val wrappedB = LinovelibHostDataSource.wrap(b, b::openRelatedPage)
        val wrappedC = LinovelibHostDataSource.wrap(c) { _, _ -> }

        // A -> B -> C 链式委托，且每次入口调用只读取一次 currentSource。
        var aLookups = 0
        var bLookups = 0
        a.reenabledSource = { aLookups++; wrappedB }
        b.reenabledSource = { bLookups++; wrappedC }

        assertEquals("From C", wrappedA.getBookInformation("5650").title)
        assertEquals(1, aLookups)
        assertEquals(1, bLookups)

        assertSame(cVolumes, wrappedA.getBookVolumes("5650"))
        assertEquals(2, aLookups)
        assertEquals(2, bLookups)

        assertSame(cChapter, wrappedA.getChapterContent("linovelib-v3:353798", "5650"))
        assertEquals(3, aLookups)
        assertEquals(3, bLookups)

        assertEquals(cCoverUri, wrappedA.getCoverUriInVolume("5650", volume, mutableMapOf(), context))
        assertEquals(4, aLookups)
        assertEquals(4, bLookups)

        assertTrue(wrappedA.isOffLine())
        assertEquals(1, cOfflineChecks)
        assertEquals(5, aLookups)
        assertEquals(5, bLookups)

        assertTrue(wrappedA.offLine)
        assertEquals(6, aLookups)
        assertEquals(6, bLookups)

        assertSame(cOfflineFlow, wrappedA.isOffLineFlow)
        assertEquals(7, aLookups)
        assertEquals(7, bLookups)

        assertSame(c.searchProvider, wrappedA.searchProvider)
        assertEquals(8, aLookups)
        assertEquals(8, bLookups)

        // 不应委托的宿主标识与实例资源仍保留在原实例上。
        assertEquals(a.id, wrappedA.id)
        assertEquals(a.permits, wrappedA.permits)
        assertSame(a.cache, wrappedA.cache)
        assertSame(a.imageHeader, wrappedA.imageHeader)
        assertSame(a.explorePageProvider, wrappedA.explorePageProvider)
        assertTrue(aRequests.isEmpty())
        assertTrue(bRequests.isEmpty())

        // 模拟 LinovelibPlugin.onUnload() 通过 sourceManager 动态查表：A -> B -> C 后 A 直接命中 C。
        var active: WebBookDataSource = wrappedA
        a.reenabledSource = { active.takeUnless { it === wrappedA } }
        active = wrappedB
        b.reenabledSource = { bLookups++; active.takeUnless { it === wrappedB } }
        active = wrappedC

        val bLookupsBeforeDirect = bLookups
        assertEquals("From C", wrappedA.getBookInformation("5650").title)
        assertSame(cChapter, wrappedA.getChapterContent("linovelib-v3:353798", "5650"))
        assertEquals(bLookupsBeforeDirect, bLookups)
        assertSame(cVolumes, wrappedB.getBookVolumes("5650"))
        assertEquals(bLookupsBeforeDirect + 1, bLookups)

        // 自指向守卫（it !== this）避免自我递归。
        cBase.reenabledSource = { cBase }
        assertEquals("From C", cBase.getBookInformation("5650").title)
        assertFalse(cBase.offLine)
    }

    @Test
    fun differentIdReenabledSourceDoesNotDelegateAnyEntry() = runBlocking {
        val directory = temporaryDirectory()
        try {
            LocalHostHttpServer { request ->
                when (request.path) {
                    "/" -> LocalHttpResponse(200, body = "<html><body>ok</body></html>".toByteArray())
                    "/novel/5650/353798.html" -> LocalHttpResponse(
                        200,
                        body = chapterHtml("Original Chapter", "Original body", "100.html", "102.html").toByteArray()
                    )
                    else -> LocalHttpResponse(404)
                }
            }.use { server ->
                val context = context(directory)
                val catalogHtml = """
                    <div id="volumes">
                      <div class="catalog-volume">
                        <div class="chapter-bar"><h3>第一卷</h3></div>
                        <ul class="chapter-list">
                          <li class="jsChapter"><a href="/novel/5650/353798.html"><span class="chapter-index">第一章</span></a></li>
                        </ul>
                      </div>
                    </div>
                """.trimIndent()
                val original = LinovelibWebDataSource(
                    context = context,
                    metadata = LinovelibMetadataStore(),
                    diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                    htmlLoader = { url ->
                        if (url.endsWith("/catalog")) catalogHtml
                        else "<h1 class=\"book-title\">Original title</h1>"
                    },
                    host = server.host,
                    autoRecognizeReaderCaptcha = false
                )
                val wrapped = LinovelibHostDataSource.wrap(original, original::openRelatedPage)
                val localSearch = wrapped.searchProvider
                val localOfflineFlow = wrapped.isOffLineFlow
                val otherOfflineFlow = MutableStateFlow(true)
                val other = object : WebBookDataSource by source() {
                    override val id: Int = original.id + 1
                    override val offLine: Boolean = true
                    override val isOffLineFlow: StateFlow<Boolean> = otherOfflineFlow
                    override suspend fun isOffLine(): Boolean = throw AssertionError("Unexpected isOffLine delegation")
                    override suspend fun getBookInformation(id: String): BookInformation =
                        throw AssertionError("Unexpected getBookInformation delegation")
                    override suspend fun getBookVolumes(id: String): BookVolumes =
                        throw AssertionError("Unexpected getBookVolumes delegation")
                    override suspend fun getChapterContent(chapterId: String, bookId: String): ChapterContent =
                        throw AssertionError("Unexpected getChapterContent delegation")
                    override suspend fun getCoverUriInVolume(
                        bookId: String,
                        volume: Volume,
                        volumeChapterContentMap: MutableMap<String, ChapterContent>,
                        context: Context
                    ): Uri? = throw AssertionError("Unexpected getCoverUriInVolume delegation")
                }
                original.reenabledSource = { other }

                assertSame(localSearch, wrapped.searchProvider)
                assertFalse(wrapped.offLine)
                assertSame(localOfflineFlow, wrapped.isOffLineFlow)
                assertFalse(wrapped.isOffLine())
                assertEquals("Original title", wrapped.getBookInformation("5650").title)
                val volumes = wrapped.getBookVolumes("5650").volumes
                assertEquals(1, volumes.size)
                assertNull(wrapped.getCoverUriInVolume("5650", volumes.first(), mutableMapOf(), context))
                val chapter = wrapped.getChapterContent("linovelib-v3:353798", "5650")
                assertFalse(chapter.isEmpty())
                assertEquals("Original Chapter", chapter.title)
                assertTrue(chapter.content.toString().contains("Original body"))
            }
        } finally {
            directory.deleteRecursively()
        }
        Unit
    }

    @Test
    fun unloadedSourceForwardsChapterContentAndManualReaderVerificationToReenabledSource() = runBlocking {
        withTimeout(10_000) {
            val directory = temporaryDirectory()
            val verifiedTokens = ConcurrentHashMap.newKeySet<String>()
            val submissions = CopyOnWriteArrayList<Map<String, String>>()
            val captchaImage = validPngBytes()
            try {
                LocalHostHttpServer { request ->
                    val cookies = request.cookies
                    when {
                        request.path == "/checkcode.php" -> LocalHttpResponse(
                            status = 200,
                            contentType = "image/png",
                            body = captchaImage,
                            headers = listOf("Set-Cookie" to "imageSession=img1; Path=/; HttpOnly")
                        )
                        request.method == "POST" && request.path == "/novel/5650/353798.html" -> {
                            val fields = request.postFields()
                            submissions += fields
                            if (fields["search_code"] == "Ab12") {
                                cookies[READER_VERIFICATION_COOKIE]?.let(verifiedTokens::add)
                                LocalHttpResponse(
                                    status = 302,
                                    headers = listOf("Location" to request.path)
                                )
                            } else {
                                LocalHttpResponse(
                                    status = 200,
                                    body = readerChallengeHtml().toByteArray()
                                )
                            }
                        }
                        request.path == "/novel/5650/353798.html" &&
                            cookies[READER_VERIFICATION_COOKIE]?.let(verifiedTokens::contains) == true -> LocalHttpResponse(
                            status = 200,
                            body = chapterHtml(
                                title = "Verified Chapter",
                                text = "Verified body after re-enable",
                                prevHref = "100.html",
                                nextHref = "102.html"
                            ).toByteArray()
                        )
                        request.path == "/novel/5650/353798.html" -> LocalHttpResponse(
                            status = 200,
                            body = readerChallengeHtml().toByteArray(),
                            headers = listOf(
                                "Set-Cookie" to "$READER_VERIFICATION_COOKIE=pending-token; Max-Age=1800; Path=/"
                            )
                        )
                        else -> LocalHttpResponse(404)
                    }
                }.use { server ->
                    val context = context(directory)
                    val oldEvents = CopyOnWriteArrayList<String>()
                    val newEvents = CopyOnWriteArrayList<String>()
                    var oldPrompts = 0
                    var newPrompts = 0

                    val oldSource = LinovelibWebDataSource(
                        context = context,
                        metadata = LinovelibMetadataStore(),
                        diagnostics = LinovelibDiagnostics { _, _, message, _ -> oldEvents += message },
                        host = server.host,
                        readerPrompt = LinovelibSearchPrompt { _, _ ->
                            oldPrompts++
                            throw SearchVerificationCancelled()
                        },
                        autoRecognizeReaderCaptcha = false
                    )
                    val oldWrapped = LinovelibHostDataSource.wrap(oldSource, oldSource::openRelatedPage)

                    // 卸载旧实例后，未重新启用前无法完成人工阅读验证。
                    oldSource.searchDialog.onUnload()
                    val beforeReenable = oldWrapped.getChapterContent("linovelib-v3:353798", "5650")
                    assertTrue(beforeReenable.isEmpty())
                    assertEquals("linovelib-v3:353798", beforeReenable.id)
                    assertEquals(1, oldPrompts)
                    assertTrue(oldEvents.any { it.contains("READER_VERIFICATION outcome=cancelled") })
                    assertTrue(oldEvents.any { it.startsWith("CHAPTER_ERROR ") })
                    val oldEventsAfterUnload = oldEvents.size

                    // 重新启用后，旧入口转发给新实例并由新实例完成人工阅读验证。
                    val newSource = LinovelibWebDataSource(
                        context = context,
                        metadata = LinovelibMetadataStore(),
                        diagnostics = LinovelibDiagnostics { _, _, message, _ -> newEvents += message },
                        host = server.host,
                        readerPrompt = LinovelibSearchPrompt { image, reason ->
                            newPrompts++
                            assertArrayEquals(captchaImage, image)
                            assertEquals(SearchPromptReason.INITIAL, reason)
                            SearchAnswer.Submit("Ab12")
                        },
                        autoRecognizeReaderCaptcha = false
                    )
                    val newWrapped = LinovelibHostDataSource.wrap(newSource, newSource::openRelatedPage)
                    oldSource.reenabledSource = { newWrapped }

                    val afterReenable = oldWrapped.getChapterContent("linovelib-v3:353798", "5650")
                    assertFalse(afterReenable.isEmpty())
                    assertEquals("linovelib-v3:353798", afterReenable.id)
                    assertEquals("Verified Chapter", afterReenable.title)
                    assertEquals("linovelib-v3:100", afterReenable.lastChapter)
                    assertEquals("linovelib-v3:102", afterReenable.nextChapter)
                    assertTrue(afterReenable.content.toString().contains("Verified body after re-enable"))
                    assertEquals(1, oldPrompts)
                    assertEquals(1, newPrompts)
                    assertEquals(oldEventsAfterUnload, oldEvents.size)
                    assertTrue(newEvents.any { it.contains("READER_VERIFICATION outcome=verified") })
                    assertEquals(
                        listOf(mapOf("search_challenge" to "first", "search_code" to "Ab12")),
                        submissions
                    )
                }
            } finally {
                directory.deleteRecursively()
            }
        }
        Unit
    }

    @Test
    fun reenabledEmptyBookInformationDoesNotFallBackToOldMetadata() = runBlocking {
        val oldMetadata = LinovelibMetadataStore()
        oldMetadata.rememberSearchRedirect(
            LinovelibHtmlParser().parseBookInformation("1", "<h1 class=\"book-title\">Old Redirect</h1>")
        )
        oldMetadata.rememberBook(
            LinovelibHtmlParser().parseBookInformation("2", "<h1 class=\"book-title\">Old Detail</h1>")
        )
        val oldRequests = mutableListOf<String>()
        val oldEvents = mutableListOf<String>()
        val oldSource = testWebDataSource(
            metadata = oldMetadata,
            diagnostics = LinovelibDiagnostics { _, _, message, _ -> oldEvents += message },
            htmlLoader = { url ->
                oldRequests += url
                "<h1 class=\"book-title\">Old Live</h1>"
            }
        )
        val oldWrapped = LinovelibHostDataSource.wrap(oldSource, oldSource::openRelatedPage)
        val newSource = testWebDataSource(htmlLoader = { "<html>Unavailable</html>" })
        val newWrapped = LinovelibHostDataSource.wrap(newSource, newSource::openRelatedPage)
        oldSource.reenabledSource = { newWrapped }

        val book1 = oldWrapped.getBookInformation("1")
        val book2 = oldWrapped.getBookInformation("2")
        assertTrue(book1.isEmpty())
        assertEquals("1", book1.id)
        assertTrue(book2.isEmpty())
        assertEquals("2", book2.id)
        assertTrue(oldRequests.isEmpty())
        assertTrue(oldEvents.isEmpty())
    }

    @Test
    fun offlineStateAndCheckDelegateToReenabledSource() = runBlocking {
        val directory = temporaryDirectory()
        try {
            val newStatus = AtomicInteger(200)
            LocalHostHttpServer { LocalHttpResponse(404, body = "<html></html>".toByteArray()) }.use { oldServer ->
                LocalHostHttpServer { LocalHttpResponse(newStatus.get(), body = "<html></html>".toByteArray()) }.use { newServer ->
                    val context = context(directory)
                    val oldSource = LinovelibWebDataSource(
                        context = context,
                        metadata = LinovelibMetadataStore(),
                        diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                        host = oldServer.host,
                        autoRecognizeReaderCaptcha = false
                    )
                    val oldWrapped = LinovelibHostDataSource.wrap(oldSource, oldSource::openRelatedPage)
                    assertTrue(oldWrapped.isOffLine())
                    assertTrue(oldWrapped.offLine)
                    assertTrue(oldWrapped.isOffLineFlow.value)

                    val newSource = LinovelibWebDataSource(
                        context = context,
                        metadata = LinovelibMetadataStore(),
                        diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                        host = newServer.host,
                        autoRecognizeReaderCaptcha = false
                    )
                    val newWrapped = LinovelibHostDataSource.wrap(newSource, newSource::openRelatedPage)
                    oldSource.reenabledSource = { newWrapped }

                    assertFalse(oldWrapped.offLine)
                    assertSame(newSource.isOffLineFlow, oldWrapped.isOffLineFlow)
                    assertFalse(oldWrapped.isOffLine())
                    assertFalse(oldWrapped.offLine)

                    // 新实例离线状态变化也会实时反映到旧入口。
                    newStatus.set(404)
                    assertTrue(oldWrapped.isOffLine())
                    assertTrue(oldWrapped.offLine)
                    assertTrue(oldWrapped.isOffLineFlow.value)

                    // 也覆盖仅通过公共 WebBookDataSource 接口委托给外部实现时的状态流切换。
                    val dynamicFlow = MutableStateFlow(false)
                    var checkResult = false
                    var checks = 0
                    val custom = object : WebBookDataSource by newSource {
                        override val offLine: Boolean get() = dynamicFlow.value
                        override val isOffLineFlow: StateFlow<Boolean> get() = dynamicFlow
                        override suspend fun isOffLine(): Boolean {
                            checks++
                            return checkResult
                        }
                    }
                    oldSource.reenabledSource = { custom }
                    assertSame(dynamicFlow, oldWrapped.isOffLineFlow)
                    assertFalse(oldWrapped.offLine)
                    dynamicFlow.value = true
                    assertTrue(oldWrapped.offLine)
                    checkResult = true
                    assertTrue(oldWrapped.isOffLine())
                    assertEquals(1, checks)
                }
            }
        } finally {
            directory.deleteRecursively()
        }
        Unit
    }

    @Test
    fun delegatedExceptionsAndCancellationsPropagateWithoutOldFallback() = runBlocking {
        val context = unusedContext()
        val volume = sampleVolume("linovelib-v3:1")
        val oldMetadata = LinovelibMetadataStore()
        oldMetadata.rememberBook(
            LinovelibHtmlParser().parseBookInformation("1", "<h1 class=\"book-title\">Old Detail</h1>")
        )
        oldMetadata.rememberCatalog(
            ParsedCatalog(
                bookId = "1",
                volumes = listOf(
                    ParsedVolume("第一卷", listOf(ParsedChapter("1", "第一章")), "https://img3.readpai.com/cover/1/1.jpg")
                )
            )
        )
        val oldEvents = mutableListOf<String>()
        val oldSource = testWebDataSource(
            metadata = oldMetadata,
            diagnostics = LinovelibDiagnostics { _, _, message, _ -> oldEvents += message },
            htmlLoader = { "<h1 class=\"book-title\">Old Live</h1>" }
        )
        val oldWrapped = LinovelibHostDataSource.wrap(oldSource, oldSource::openRelatedPage)

        val base = source()
        val uncheckedFailures = listOf(
            IllegalStateException("Reenabled failure"),
            CancellationException("Reenabled cancelled")
        )
        for (failure in uncheckedFailures) {
            val failing = object : WebBookDataSource by base {
                override suspend fun isOffLine(): Boolean = throw failure
                override suspend fun getBookInformation(id: String): BookInformation = throw failure
                override suspend fun getBookVolumes(id: String): BookVolumes = throw failure
                override suspend fun getChapterContent(chapterId: String, bookId: String): ChapterContent =
                    throw failure
                override suspend fun getCoverUriInVolume(
                    bookId: String,
                    volume: Volume,
                    volumeChapterContentMap: MutableMap<String, ChapterContent>,
                    context: Context
                ): Uri? = throw failure
            }
            oldSource.reenabledSource = { failing }

            assertSame(failure, runCatching { oldWrapped.isOffLine() }.exceptionOrNull())
            assertSame(failure, runCatching { oldWrapped.getBookInformation("1") }.exceptionOrNull())
            assertSame(failure, runCatching { oldWrapped.getBookVolumes("1") }.exceptionOrNull())
            assertSame(failure, runCatching { oldWrapped.getChapterContent("linovelib-v3:1", "1") }.exceptionOrNull())
            assertSame(
                failure,
                runCatching { oldWrapped.getCoverUriInVolume("1", volume, mutableMapOf(), context) }.exceptionOrNull()
            )
        }

        // 受检 IOException：直接调用 LinovelibWebDataSource 时原样透传；经 Java Proxy 包装时会包一层 UndeclaredThrowableException，
        // 两者都不会被旧实例吞掉或回退到旧 metadata。
        val ioFailure = IOException("Reenabled I/O failure")
        val ioFailing = object : WebBookDataSource by base {
            override suspend fun isOffLine(): Boolean = throw ioFailure
            override suspend fun getBookInformation(id: String): BookInformation = throw ioFailure
            override suspend fun getBookVolumes(id: String): BookVolumes = throw ioFailure
            override suspend fun getChapterContent(chapterId: String, bookId: String): ChapterContent =
                throw ioFailure
            override suspend fun getCoverUriInVolume(
                bookId: String,
                volume: Volume,
                volumeChapterContentMap: MutableMap<String, ChapterContent>,
                context: Context
            ): Uri? = throw ioFailure
        }
        oldSource.reenabledSource = { ioFailing }

        assertSame(ioFailure, runCatching { oldSource.isOffLine() }.exceptionOrNull())
        assertSame(ioFailure, runCatching { oldSource.getBookInformation("1") }.exceptionOrNull())
        assertSame(ioFailure, runCatching { oldSource.getBookVolumes("1") }.exceptionOrNull())
        assertSame(ioFailure, runCatching { oldSource.getChapterContent("linovelib-v3:1", "1") }.exceptionOrNull())
        assertSame(
            ioFailure,
            runCatching { oldSource.getCoverUriInVolume("1", volume, mutableMapOf(), context) }.exceptionOrNull()
        )

        for (call in listOf<suspend () -> Any?>(
            { oldWrapped.isOffLine() },
            { oldWrapped.getBookInformation("1") },
            { oldWrapped.getBookVolumes("1") },
            { oldWrapped.getChapterContent("linovelib-v3:1", "1") },
            { oldWrapped.getCoverUriInVolume("1", volume, mutableMapOf(), context) }
        )) {
            val thrown = runCatching { call() }.exceptionOrNull()
            assertTrue("Expected UndeclaredThrowableException, got $thrown", thrown is UndeclaredThrowableException)
            assertSame(ioFailure, thrown?.cause)
        }
        assertTrue(oldEvents.isEmpty())
    }

    private fun source(load: suspend (String) -> String = { "<h1 class=\"book-title\">Live title</h1>" }) =
        testWebDataSource(htmlLoader = load)

    private fun unusedContext() = context(File("/data/local/tmp/linovelib-host-test-unused"))

    private fun context(directory: File) = object : ContextWrapper(null) {
        override fun getFilesDir() = directory
    }

    private fun temporaryDirectory(): File =
        File.createTempFile("linovelib-reenable-host-", ".tmp", File("/data/local/tmp")).apply {
            check(delete())
            check(mkdir())
        }

    private fun sampleVolume(firstChapterId: String) = Volume(
        volumeId = "vol-1",
        volumeTitle = "第一卷",
        chapters = listOf(ChapterInformation(firstChapterId, "第一章"))
    )

    private fun chapterContent(id: String, title: String, text: String): ChapterContent =
        MutableChapterContent(
            id = id,
            title = title,
            content = ContentBuilder().apply { simpleText(text) }.build()
        )

    private fun chapterHtml(title: String, text: String, prevHref: String, nextHref: String): String = """
        <h1 id="atitle">$title</h1>
        <div id="acontent"><p>$text</p></div>
        <script>var ReadParams={url_previous:"$prevHref",url_next:"$nextHref"};</script>
    """.trimIndent()

    private fun readerChallengeHtml(id: String = "first"): String = """
        <!DOCTYPE html><html><head><title>人机阅读验证</title></head><body><main>
          <h1>人机阅读验证</h1>
          <form method="post" action="">
            <input type="hidden" name="search_challenge" value="$id">
            <input id="search_code" name="search_code" maxlength="4">
            <img id="search-captcha" src="/checkcode.php?scope=search&module=reader&id=$id">
          </form>
        </main></body></html>
    """.trimIndent()

    private fun validPngBytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().also { out ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
            }.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private class LocalHttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, List<String>>,
        val body: ByteArray
    ) {
        val cookies: Map<String, String>
            get() = headers["cookie"].orEmpty()
                .flatMap { it.split(';') }
                .mapNotNull { part ->
                    val pair = part.trim().split('=', limit = 2)
                    if (pair.size == 2 && pair[0].isNotEmpty()) pair[0] to pair[1] else null
                }
                .toMap()

        fun postFields(): Map<String, String> = body.decodeToString()
            .split('&')
            .filter(String::isNotBlank)
            .associate { entry ->
                val pair = entry.split('=', limit = 2)
                if (pair.size == 2) {
                    URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair[1], "UTF-8")
                } else {
                    URLDecoder.decode(pair[0], "UTF-8") to ""
                }
            }
    }

    private class LocalHttpResponse(
        val status: Int,
        val contentType: String = "text/html; charset=UTF-8",
        val body: ByteArray = ByteArray(0),
        val headers: List<Pair<String, String>> = emptyList()
    )

    private class LocalHostHttpServer(
        private val handle: (LocalHttpRequest) -> LocalHttpResponse
    ) : Closeable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val serverFailure = AtomicReference<Throwable?>(null)
        val host: String = "http://127.0.0.1:${server.localPort}"
        private val worker = Thread(::serve, "linovelib-host-test-http").apply {
            isDaemon = true
            start()
        }

        private fun serve() {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                try {
                    socket.use(::handleSocket)
                } catch (_: IOException) {
                    // Ignore disconnects during shutdown.
                } catch (failure: Throwable) {
                    serverFailure.compareAndSet(null, failure)
                }
            }
        }

        private fun handleSocket(socket: Socket) {
            socket.soTimeout = 5_000
            val input = BufferedInputStream(socket.getInputStream())
            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1].substringBefore('?')
            val headers = linkedMapOf<String, MutableList<String>>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                    val value = line.substring(colon + 1).trim()
                    headers.getOrPut(name) { mutableListOf() }.add(value)
                }
            }
            val contentLength = headers["content-length"]?.firstOrNull()?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val body = ByteArray(contentLength)
            var offset = 0
            while (offset < contentLength) {
                val read = input.read(body, offset, contentLength - offset)
                if (read < 0) break
                offset += read
            }
            val response = handle(LocalHttpRequest(method, path, headers, body))
            val reason = when (response.status) {
                200 -> "OK"
                302 -> "Found"
                404 -> "Not Found"
                else -> "Status"
            }
            val head = buildString {
                append("HTTP/1.1 ").append(response.status).append(' ').append(reason).append("\r\n")
                append("Content-Type: ").append(response.contentType).append("\r\n")
                append("Content-Length: ").append(response.body.size).append("\r\n")
                for ((name, value) in response.headers) {
                    append(name).append(": ").append(value).append("\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            socket.getOutputStream().apply {
                write(head.toByteArray(Charsets.ISO_8859_1))
                write(response.body)
                flush()
            }
        }

        private fun readAsciiLine(input: InputStream): String? {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val next = input.read()
                if (next < 0) {
                    return if (bytes.size() == 0) null else bytes.toString("ISO-8859-1")
                }
                if (next == '\n'.code) break
                if (next != '\r'.code) bytes.write(next)
            }
            return bytes.toString("ISO-8859-1")
        }

        override fun close() {
            runCatching { server.close() }
            worker.join(2_000)
            serverFailure.get()?.let { throw AssertionError("LocalHostHttpServer handler failed", it) }
        }
    }
}
