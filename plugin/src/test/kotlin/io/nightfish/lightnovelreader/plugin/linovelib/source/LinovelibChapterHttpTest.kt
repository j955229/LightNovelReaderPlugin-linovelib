package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class LinovelibChapterHttpTest {
    @Test
    fun prefetchRespectsTenSecondRetryAfterAndKeepsEveryPageExactlyOnce() = runBlocking {
        // 模拟器一次阅读取了本章 9 页、上一章 2 页、下一章 4 页。只在本地重放限流。
        val pages = mapOf(101 to 9, 100 to 2, 102 to 4)
        val responseMillis = 500L
        val time = AtomicLong()
        val arrivals = CopyOnWriteArrayList<Long>()
        LinovelibHttpTestSite { exchange ->
            val part = exchange.requestURI.path.substringAfterLast('/').removeSuffix(".html")
            val chapter = part.substringBefore('_').toInt()
            val index = part.substringAfter('_', "1").toInt()
            arrivals += time.getAndAdd(responseMillis)
            if (part == "102_3" && arrivals.size == 14) {
                exchange.responseHeaders.add("Retry-After", "10")
                exchange.respond(429)
            } else {
                val next = if (index < pages.getValue(chapter)) "${chapter}_${index + 1}" else "${chapter + 1}"
                exchange.respond(200, page("Page $index", "$next.html"))
            }
        }.use { site ->
            val client = clientWithVirtualClock(site.host, time)
            for ((chapter, count) in pages) {
                val result = loadChapter(site, client, chapter.toString())
                assertEquals((1..count).map { ParsedContentBlock.Text("Page $it") }, result.blocks)
            }
            assertEquals(16, arrivals.size)
            val (limitedAt, retriedAt, nextPageAt) = arrivals.takeLast(3)
            assertEquals(11_000L, limitedAt)
            assertEquals(10_000L, retriedAt - (limitedAt + responseMillis))
            assertEquals(retriedAt + responseMillis, nextPageAt)
            assertEquals(2, site.requests.count { it.path == "/novel/100/102_3.html" })
        }
    }

    @Test
    fun `chapter pages resolve against final URLs and stop before the next chapter`() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            when (exchange.requestURI.path) {
                "/novel/100/101.html" -> {
                    exchange.responseHeaders.add("Location", "/mirror/novel/100/101.html")
                    exchange.respond(302)
                }
                "/mirror/novel/100/101.html" -> exchange.respond(200, """
                    <h1 id="atitle">Chapter</h1><div id="acontent"><p>First page</p><img src="/files/one.jpg"></div>
                    <script>var ReadParams={url_previous:"/novel/100/100.html",url_next:"101_2.html"};</script>
                """)
                "/mirror/novel/100/101_2.html" -> exchange.respond(200, """
                    <div id="acontent"><p>Second page</p><img src="images/two.jpg"></div>
                    <script>var ReadParams={url_next:"/novel/100/102.html"};</script>
                """)
                else -> exchange.respond(404)
            }
        }.use { site ->
            val chapter = loadChapter(site)
            assertEquals(LinovelibChapterIds.forApp("101"), chapter.id)
            assertEquals("Chapter", chapter.title)
            assertEquals(LinovelibChapterIds.forApp("100"), chapter.previousChapterId)
            assertEquals(LinovelibChapterIds.forApp("102"), chapter.nextChapterId)
            assertEquals(listOf(
                ParsedContentBlock.Text("First page"), ParsedContentBlock.Image("${site.host}/files/one.jpg"),
                ParsedContentBlock.Text("Second page"), ParsedContentBlock.Image("${site.host}/mirror/novel/100/images/two.jpg")
            ), chapter.blocks)
            assertEquals(listOf("/novel/100/101.html", "/mirror/novel/100/101.html", "/mirror/novel/100/101_2.html"), site.requests.map { it.path })
        }
    }

    @Test
    fun relativeChapterLinksUseTheFinalDirectoryAndKeepBothNeighbors() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            when (exchange.requestURI.path) {
                "/novel/100/101.html" -> {
                    exchange.responseHeaders.add("Location", "/mirror/novel/100/101.html")
                    exchange.respond(302)
                }
                "/mirror/novel/100/101.html" -> exchange.respond(200, """
                    <div id="acontent"><p>First</p></div>
                    <script>var ReadParams={url_previous:"100.html#end",url_next:"101_2.html"};</script>
                """)
                "/mirror/novel/100/101_2.html" -> exchange.respond(200, page("Last", "102.html?from=reader"))
                else -> exchange.respond(404)
            }
        }.use { site ->
            val chapter = loadChapter(site)
            assertEquals(LinovelibChapterIds.forApp("100"), chapter.previousChapterId)
            assertEquals(LinovelibChapterIds.forApp("102"), chapter.nextChapterId)
            assertEquals(listOf(ParsedContentBlock.Text("First"), ParsedContentBlock.Text("Last")), chapter.blocks)
            assertEquals(3, site.requests.size)
        }
    }

    @Test
    fun chapterKeepsAllPagesAndNeighborsWhenDefaultHttpsPortIsWrittenOrOmitted() = runBlocking {
        val host = LinovelibUrls.HOST
        LinovelibHttpTestSite { exchange ->
            when (exchange.requestURI.toString()) {
                "/novel/100/101.html" -> exchange.respond(200, """
                    <div id="acontent"><p>First</p></div>
                    <script>var ReadParams={url_previous:"$host:443/novel/100/100.html",
                        url_next:"$host:443/novel/100/101_2.html?part=a%2Fb#start"};</script>
                """)
                "/novel/100/101_2.html?part=a%2Fb" ->
                    exchange.respond(200, page("Second", "$host/novel/100/101_3.html"))
                "/novel/100/101_3.html" -> exchange.respond(200, page("Last", "$host:443/novel/100/102.html"))
                else -> exchange.respond(404)
            }
        }.use { site ->
            val chapter = site.loadHttpsChapter { path ->
                val origin = if (path.startsWith("/novel/100/101_2.html")) "$host:443" else host
                origin + path
            }
            assertEquals(listOf("First", "Second", "Last").map { ParsedContentBlock.Text(it) }, chapter.blocks)
            assertEquals(LinovelibChapterIds.forApp("100"), chapter.previousChapterId)
            assertEquals(LinovelibChapterIds.forApp("102"), chapter.nextChapterId)
        }
    }

    @Test
    fun redirectToReadPageWithExplicitDefaultPortDoesNotDuplicateText() = runBlocking {
        val host = LinovelibUrls.HOST
        LinovelibHttpTestSite { it.respond(200, page("First", "101_2.html")) }.use { site ->
            val chapter = site.loadHttpsChapter { path ->
                if (path.endsWith("_2.html")) "$host:443/novel/100/101.html" else host + path
            }
            assertEquals(listOf(ParsedContentBlock.Text("First")), chapter.blocks)
        }
    }

    @Test
    fun defaultPortHandlingStillRejectsUnrelatedChapterLinks() {
        val base = URI("https://books.example/novel/100/101.html")
        for (origin in listOf(
            "https://books.example:80", "https://books.example:8443", "http://books.example:443",
            "https://other.example:443", "https://reader@books.example:443"
        )) {
            assertNull(origin, LinovelibUrls.resolveChapterLink(base, "$origin/novel/100/101_2.html"))
        }
    }

    @Test
    fun aBrokenPreviousLinkDoesNotInvalidateTheCurrentPage() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            exchange.respond(200, """
                <div id="acontent"><p>Complete</p></div>
                <script>var ReadParams={url_previous:"bad link",url_next:"102.html"};</script>
            """)
        }.use { site ->
            val chapter = loadChapter(site)
            assertEquals(listOf(ParsedContentBlock.Text("Complete")), chapter.blocks)
            assertEquals("", chapter.previousChapterId)
            assertEquals(LinovelibChapterIds.forApp("102"), chapter.nextChapterId)
            assertEquals(1, site.requests.size)
        }
    }

    @Test
    fun aBrokenNextLinkOnAFailedPageDoesNotPreventRecovery() = runBlocking {
        val attempts = AtomicInteger()
        LinovelibHttpTestSite { exchange ->
            val body = if (attempts.incrementAndGet() == 1) {
                page("（内容加载失败！请刷新或更换浏览器）", "bad link")
            } else {
                page("Complete", "102.html")
            }
            exchange.respond(200, body)
        }.use { site ->
            val chapter = loadChapter(site)
            assertEquals(listOf(ParsedContentBlock.Text("Complete")), chapter.blocks)
            assertEquals(2, site.requests.size)
        }
    }

    @Test
    fun aBrokenNextLinkCannotSilentlyEndTheChapter() = runBlocking {
        LinovelibHttpTestSite { it.respond(200, page("First", "101 bad.html")) }.use { site ->
            val result = runCatching { loadChapter(site) }
            assertTrue(result.exceptionOrNull() is IllegalArgumentException)
            assertEquals(1, site.requests.size)
        }
    }

    @Test
    fun chapterLinksKeepDistinctQueriesButIgnoreFragmentsAndSelfReferences() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            val second = exchange.requestURI.rawQuery == "part=2"
            val next = if (second) "/novel/100/101.html?part=2#end" else "101.html?part=2#start"
            exchange.respond(200, """
                <div id="acontent"><p>${if (second) "Last" else "First"}</p></div>
                <script>var ReadParams={url_previous:"/novel/100/101.html",url_next:"$next"};</script>
            """)
        }.use { site ->
            val chapter = loadChapter(site)
            assertEquals(listOf(null, "part=2"), site.requests.map { it.query })
            assertEquals(listOf(ParsedContentBlock.Text("First"), ParsedContentBlock.Text("Last")), chapter.blocks)
            assertEquals("", chapter.previousChapterId)
            assertEquals("", chapter.nextChapterId)
        }
    }

    @Test
    fun queryOnlyLinksStayOnTheChapterPathAndFragmentsDoNotTriggerAnotherGet() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            if (exchange.requestURI.rawQuery == null) {
                exchange.respond(200, page("First", "?part=2#start"))
            } else {
                exchange.respond(200, page("Last", "#end"))
            }
        }.use { site ->
            val chapter = loadChapter(site)
            assertEquals(listOf(ParsedContentBlock.Text("First"), ParsedContentBlock.Text("Last")), chapter.blocks)
            assertEquals(listOf(null, "part=2"), site.requests.map { it.query })
        }
    }

    @Test
    fun aChapterNumberFromAnotherBookIsNeitherAPageNorANeighbor() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            if (exchange.requestURI.path == "/novel/100/101.html") {
                exchange.respond(200, """
                    <div id="acontent"><p>Here</p></div>
                    <script>var ReadParams={url_previous:"/novel/999/100.html",url_next:"/novel/999/101_2.html"};</script>
                """)
            } else {
                exchange.respond(200, page("Wrong book", "102.html"))
            }
        }.use { site ->
            val chapter = loadChapter(site)
            assertEquals(listOf("/novel/100/101.html"), site.requests.map { it.path })
            assertEquals(listOf(ParsedContentBlock.Text("Here")), chapter.blocks)
            assertEquals("", chapter.previousChapterId)
            assertEquals("", chapter.nextChapterId)
        }
    }

    @Test
    fun aMatchingPathOnAnotherSiteIsNotAChapterPage() = runBlocking {
        LinovelibHttpTestSite { it.respond(200, page("Other site", "")) }.use { other ->
            LinovelibHttpTestSite { exchange ->
                exchange.respond(200, page("Only page", "${other.host}/novel/100/101_2.html"))
            }.use { site ->
                val chapter = loadChapter(site)
                assertEquals(listOf(ParsedContentBlock.Text("Only page")), chapter.blocks)
                assertTrue(other.requests.isEmpty())
                assertEquals("", chapter.nextChapterId)
            }
        }
    }

    @Test
    fun redirectToAnotherBookOrChapterCannotReplaceACompleteCopy() = runBlocking {
        for (wrongTarget in listOf("/novel/999/101_2.html", "/novel/100/102.html")) {
            LinovelibHttpTestSite { exchange ->
                when (exchange.requestURI.path) {
                    "/novel/100/101.html" -> exchange.respond(200, page("First", "101_2.html"))
                    "/novel/100/101_2.html" -> {
                        exchange.responseHeaders.add("Location", wrongTarget)
                        exchange.respond(302)
                    }
                    else -> exchange.respond(200, page("Unrelated", ""))
                }
            }.use { site ->
                val client = site.client()
                val result = runCatching { loadChapter(site, client) }
                assertTrue(wrongTarget, result.exceptionOrNull() is IllegalArgumentException)
                assertEquals(3, site.requests.size)
                assertFalse(client.isOffLineFlow.value)
            }
        }
    }

    @Test
    fun `a repeated chapter URL is loaded only once`() = runBlocking {
        LinovelibHttpTestSite { exchange -> exchange.respond(200, page("Only page", "101.html")) }.use { site ->
            val chapter = loadChapter(site)
            assertEquals(listOf(ParsedContentBlock.Text("Only page")), chapter.blocks)
            assertEquals(1, site.requests.size)
        }
    }

    @Test
    fun `a chapter page linking to its final redirect URL is loaded only once`() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            when (exchange.requestURI.path) {
                "/novel/100/101.html" -> {
                    exchange.responseHeaders.add("Location", "/mirror/novel/100/101.html")
                    exchange.respond(302)
                }
                "/mirror/novel/100/101.html" -> exchange.respond(200, page("Only page", "101.html"))
                else -> exchange.respond(404)
            }
        }.use { site ->
            val chapter = loadChapter(site)
            assertEquals(listOf(ParsedContentBlock.Text("Only page")), chapter.blocks)
            assertEquals(listOf("/novel/100/101.html", "/mirror/novel/100/101.html"), site.requests.map { it.path })
        }
    }

    @Test
    fun `a later page redirecting to an earlier page does not duplicate content`() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            when (exchange.requestURI.path) {
                "/novel/100/101.html" -> exchange.respond(200, page("Only page", "101_2.html"))
                "/novel/100/101_2.html" -> {
                    exchange.responseHeaders.add("Location", "/novel/100/101.html")
                    exchange.respond(302)
                }
                else -> exchange.respond(404)
            }
        }.use { site ->
            val chapter = loadChapter(site)
            assertEquals(listOf(ParsedContentBlock.Text("Only page")), chapter.blocks)
            assertEquals(listOf("/novel/100/101.html", "/novel/100/101_2.html", "/novel/100/101.html"), site.requests.map { it.path })
        }
    }

    @Test
    fun `chapter pagination keeps its existing page limit`() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            val index = Regex("101_(\\d+)\\.html").find(exchange.requestURI.path)?.groupValues?.get(1)?.toInt() ?: 1
            exchange.respond(200, page("Page $index", "101_${index + 1}.html"))
        }.use { site ->
            val chapter = loadChapter(site)
            assertEquals(100, site.requests.size)
            assertEquals(100, chapter.blocks.size)
            assertEquals(ParsedContentBlock.Text("Page 100"), chapter.blocks.last())
            assertTrue(site.requests.none { it.path.endsWith("101_101.html") })
        }
    }

    @Test
    fun `a failed later chapter page propagates the resource error without marking offline`() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            if (exchange.requestURI.path.endsWith("101.html")) exchange.respond(200, page("First page", "101_2.html"))
            else exchange.respond(404)
        }.use { site ->
            val client = site.client()
            val failure = runCatching { loadChapter(site, client) }.exceptionOrNull()
            assertTrue(failure is LinovelibHttpStatusException)
            assertEquals("HTTP 404 for ${site.host}/novel/100/101_2.html", failure?.message)
            assertEquals(2, site.requests.size)
            assertFalse(client.isOffLineFlow.value)
        }
    }

    @Test
    fun `an unrecognized first chapter page fails without marking offline`() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            exchange.respond(200, "<html><body>Please verify your browser</body></html>")
        }.use { site ->
            val client = site.client()
            val failure = runCatching { loadChapter(site, client) }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertEquals(1, site.requests.size)
            assertFalse(client.isOffLineFlow.value)
        }
    }

    @Test
    fun `an unrecognized later chapter page fails instead of returning partial content`() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            if (exchange.requestURI.path.endsWith("101.html")) exchange.respond(200, page("First page", "101_2.html"))
            else exchange.respond(200, "<html><body>Please verify your browser</body></html>")
        }.use { site ->
            val client = site.client()
            val failure = runCatching { loadChapter(site, client) }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertEquals(2, site.requests.size)
            assertFalse(client.isOffLineFlow.value)
        }
    }

    @Test
    fun retriesOnlyTheIncompletePageWithoutAppendingItsPartialText() = runBlocking {
        val truncated = javaClass.getResource("/html/chapter-342690_6-load-failure.html")!!.readText()
        val attempts = AtomicInteger()
        LinovelibHttpTestSite { exchange ->
            when (exchange.requestURI.path) {
                "/novel/100/101.html" -> exchange.respond(200, page("First", "101_2.html"))
                "/novel/100/101_2.html" -> exchange.respond(200,
                    if (attempts.incrementAndGet() == 1) truncated else page("Recovered", "101_3.html")
                )
                "/novel/100/101_3.html" -> exchange.respond(200, page("Last", "102.html"))
                else -> exchange.respond(404)
            }
        }.use { site ->
            val chapter = loadChapter(site)
            assertEquals(listOf("First", "Recovered", "Last").map { ParsedContentBlock.Text(it) }, chapter.blocks)
            assertEquals(LinovelibChapterIds.forApp("102"), chapter.nextChapterId)
            assertEquals(listOf("101.html", "101_2.html", "101_2.html", "101_3.html"),
                site.requests.map { it.path.substringAfterLast('/') })
        }
    }

    @Test
    fun emptyParagraphsAfterTheFailureNoticeDoNotHideAnIncompletePage() = runBlocking {
        for (tail in listOf("<p></p>", "<p>&nbsp;</p>", "<p>　</p><p><br></p>", "<p> <span>&#160;</span> </p>")) {
            val attempts = AtomicInteger()
            LinovelibHttpTestSite { exchange ->
                when (exchange.requestURI.path) {
                    "/novel/100/101.html" -> exchange.respond(200, page("First", "101_2.html"))
                    "/novel/100/101_2.html" -> {
                        val html = if (attempts.incrementAndGet() == 1) {
                            """<div id="acontent"><p>Cut off（内容加载失败！请刷新或更换浏览器）</p>$tail</div>"""
                        } else page("Complete", "102.html")
                        exchange.respond(200, html)
                    }
                    else -> exchange.respond(404)
                }
            }.use { site ->
                val chapter = loadChapter(site)
                assertEquals(tail, listOf("First", "Complete").map { ParsedContentBlock.Text(it) }, chapter.blocks)
                assertEquals(tail, listOf("101.html", "101_2.html", "101_2.html"),
                    site.requests.map { it.path.substringAfterLast('/') })
            }
        }
    }

    @Test
    fun redirectBackToAReadPageCannotCompleteAnExplicitlyIncompleteChapter() = runBlocking {
        val attempts = AtomicInteger()
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path.endsWith("/101.html") -> exchange.respond(200, page("First", "101_2.html"))
                attempts.incrementAndGet() == 1 -> exchange.respond(200, page("（内容加载失败！请刷新或更换浏览器）", ""))
                else -> {
                    exchange.responseHeaders.add("Location", "/novel/100/101.html")
                    exchange.respond(302)
                }
            }
        }.use { site ->
            val result = runCatching { loadChapter(site) }
            assertTrue(result.exceptionOrNull() is IllegalArgumentException)
            assertEquals(4, site.requests.size)
        }
    }

    @Test
    fun incompletePagesShareTheHttpBudgetAndHonorCooldownBeforeAndAfterRecovery() = runBlocking {
        val truncated = javaClass.getResource("/html/chapter-342690-load-failure.html")!!.readText()
        for (incompleteAttempt in 1..3) {
            val time = AtomicLong()
            val arrivals = CopyOnWriteArrayList<Long>()
            LinovelibHttpTestSite { exchange ->
                arrivals += time.get()
                when (arrivals.size) {
                    incompleteAttempt -> exchange.respond(200, truncated)
                    1, 2 -> {
                        exchange.responseHeaders.add("Retry-After", "10")
                        exchange.respond(429)
                    }
                    else -> exchange.respond(200, page("Recovered", "102.html"))
                }
            }.use { site ->
                val client = clientWithVirtualClock(site.host, time)
                val result = runCatching { loadChapter(site, client) }
                if (incompleteAttempt < 3) {
                    assertEquals(listOf(ParsedContentBlock.Text("Recovered")), result.getOrThrow().blocks)
                    val secondRequest = if (incompleteAttempt == 1) 0L else 10_000L
                    assertEquals(listOf(0L, secondRequest, 10_000L), arrivals.toList())
                } else {
                    assertTrue(result.exceptionOrNull() is IllegalArgumentException)
                    assertEquals(listOf(0L, 10_000L, 20_000L), arrivals.toList())
                }
            }
        }
    }

    @Test
    fun aLateIncompleteResponseDoesNotRestartTheTransportRetryBudget() = runBlocking {
        val attempt = AtomicInteger()
        LinovelibHttpTestSite { exchange ->
            when (attempt.incrementAndGet()) {
                1, 3 -> exchange.respond(503)
                2 -> exchange.respond(200, page("（内容加载失败！请刷新或更换浏览器）", ""))
                else -> exchange.respond(200, page("Too many requests", ""))
            }
        }.use { site ->
            val result = runCatching { loadChapter(site) }
            assertTrue(result.exceptionOrNull() is LinovelibHttpStatusException)
            assertEquals(3, site.requests.size)
        }
    }

    @Test
    fun aSecondIncompletePageStopsTheChapterAndANewLoadCanTryAgain() = runBlocking {
        val truncated = page("中断（内容加载失败！请刷新或更换浏览器）", "")
        val visits = AtomicInteger()
        LinovelibHttpTestSite { exchange ->
            when (visits.incrementAndGet()) {
                1, 3, 4 -> exchange.respond(200, truncated)
                2 -> exchange.respond(200, page("First", "101_2.html"))
                else -> exchange.respond(200, page("New", "102.html"))
            }
        }.use { site ->
            val client = site.client()
            assertTrue(runCatching { loadChapter(site, client) }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(listOf("101.html", "101.html", "101_2.html"), site.requests.map { it.path.substringAfterLast('/') })
            assertEquals(listOf(ParsedContentBlock.Text("New")), loadChapter(site, client).blocks)
            assertEquals(5, visits.get())
        }
    }

    @Test
    fun `a site load failure inside the chapter must not replace a complete saved copy`() = runBlocking {
        val truncated = javaClass.getResource("/html/chapter-342690_3-load-failure.html")!!.readText()
        LinovelibHttpTestSite { exchange ->
            if (exchange.requestURI.path.endsWith("101.html")) {
                exchange.respond(200, page("First page", "101_2.html") + "<footer>（內容加載失敗！請刷新或更換瀏覽器）</footer>")
            } else {
                exchange.respond(200, truncated)
            }
        }.use { site ->
            val client = site.client()
            val result = runCatching { loadChapter(site, client) }
            assertTrue("Returned ${result.getOrNull()?.blocks?.size} blocks", result.exceptionOrNull() is IllegalArgumentException)
            assertEquals(listOf("101.html", "101_2.html", "101_2.html"),
                site.requests.map { it.path.substringAfterLast('/') })
            assertFalse(client.isOffLineFlow.value)
        }
    }

    @Test
    fun `recognized empty and image only pages remain valid chapter content`() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            if (exchange.requestURI.path.endsWith("101.html")) {
                exchange.respond(200, """
                    <div id="acontent"></div><script>var ReadParams={url_next:"101_2.html"};</script>
                """)
            } else {
                exchange.respond(200, """
                    <div id="acontent"><img src="/files/illustration.jpg"></div>
                    <script>var ReadParams={url_next:"/novel/100/102.html"};</script>
                """)
            }
        }.use { site ->
            val chapter = loadChapter(site)
            assertEquals(listOf(ParsedContentBlock.Image("${site.host}/files/illustration.jpg")), chapter.blocks)
            assertEquals(LinovelibChapterIds.forApp("102"), chapter.nextChapterId)
            assertEquals(2, site.requests.size)
        }
    }

    // 只访问本地服务，用模拟的 HTTPS 响应地址验证默认端口和跳转。
    private suspend fun LinovelibHttpTestSite.loadHttpsChapter(finalUrl: (String) -> String): ParsedChapterContent {
        val client = client()
        return LinovelibChapterLoader(
            parser = LinovelibHtmlParser(LinovelibUrls.HOST),
            diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
            loadPage = { url, attempts, _, _ ->
                val path = URI(url).toURL().file
                client.loadChapterPage(host + path, attempts).withFinalUrl(URI(finalUrl(path)).toURL())
            }
        ).load("101", "100") { it }
    }

    private suspend fun loadChapter(
        site: LinovelibHttpTestSite, client: LinovelibHttpClient = site.client(), id: String = "101"
    ) = LinovelibChapterLoader(
        parser = LinovelibHtmlParser(site.host), diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
        loadPage = client::loadChapterPage, host = site.host
    ).load(id, "100") { it }

    private fun page(text: String, next: String) = """
        <div id="acontent"><p>$text</p></div><script>var ReadParams={url_next:"$next"};</script>
    """
}
