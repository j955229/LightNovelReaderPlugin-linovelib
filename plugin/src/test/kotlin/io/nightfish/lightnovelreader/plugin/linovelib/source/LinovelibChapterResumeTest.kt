package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class LinovelibChapterResumeTest {
    @Test
    fun cancellingDuringImagesReusesTheParsedChapterAndCompletedFiles() = runBlocking {
        val directory = Files.createTempDirectory("linovelib-resume-images").toFile()
        try {
            val events = CopyOnWriteArrayList<String>()
            val diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }
            val downloads = CopyOnWriteArrayList<String>()
            val allStarted = CompletableDeferred<Unit>()
            val images = LinovelibImageStore(directory, downloader = { url ->
                val name = url.substringAfterLast('/')
                downloads += name
                // 第 1 张图也可能最后启动。
                if (downloads.size == 3) allStarted.complete(Unit)
                if (name != "1.gif" && downloads.count { it == name } == 1) {
                    awaitCancellation()
                }
                DownloadedLinovelibImage("GIF89a$name".toByteArray(), "image/gif")
            }, diagnostics = diagnostics)
            LinovelibHttpTestSite { exchange ->
                val first = exchange.requestURI.path.endsWith("/101.html")
                val pictures = if (first) 1..1 else 2..3
                val html = pictures.joinToString("") { """<img src="https://img.readpai.com/$it.gif">""" }
                exchange.respond(200, page(html, if (first) "101_2.html" else "102.html"))
            }.use { site ->
                val loader = LinovelibChapterLoader(
                    LinovelibHtmlParser(site.host), diagnostics, site.client()::loadChapterPage, site.host
                )
                suspend fun read() = loader.load("101", "100") { images.localize(it.blocks) }
                val prefetch = async { read() }
                withTimeout(5_000) {
                    allStarted.await()
                    // 并发提到 4 后三张图会同时启动，等第 1 张原子落盘后再模拟中途取消。
                    while (directory.listFiles().orEmpty().none { !it.name.endsWith(".tmp") }) kotlinx.coroutines.delay(1)
                }
                prefetch.cancelAndJoin()
                val recovered = read().map { File(URI((it as ParsedContentBlock.Image).url)).readText() }
                assertEquals(listOf("GIF89a1.gif", "GIF89a2.gif", "GIF89a3.gif"), recovered)
                assertEquals(listOf("1.gif", "2.gif", "2.gif", "3.gif", "3.gif"), downloads.sorted())
                assertEquals(listOf("101.html", "101_2.html"), site.names())
                assertTrue(events.single { it.startsWith("CHAPTER_RESUME ") }.contains("stage=images"))
                val cancel = events.single { it.startsWith("CHAPTER_CANCEL ") }
                assertTrue(cancel.contains("stage=images"))
                assertTrue(cancel.contains("pages=2"))
                assertTrue(cancel.contains("resumable=true"))
                assertTrue(cancel.contains("elapsedMs="))
                assertTrue(events.any { it.startsWith("IMAGE_LOCALIZE_CANCEL ") })
                assertTrue(events.any { it.startsWith("IMAGE_LOCALIZE_DONE ") })
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun interruptedPrefetchSurvivesAnotherChapterAndIsConsumedOnlyOnce() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            val name = exchange.requestURI.path.substringAfterLast('/')
            when (name) {
                "101.html" -> exchange.respond(200, page("First", "101_2.html"))
                "101_2.html" -> exchange.respond(200, page("Last", "102.html"))
                "102.html" -> exchange.respond(200, page("Another chapter", "103.html"))
                else -> exchange.respond(404)
            }
        }.use { site ->
            val events = CopyOnWriteArrayList<String>()
            val diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }
            val client = site.client(diagnostics)
            val paused = CompletableDeferred<Unit>()
            val loader = LinovelibChapterLoader(
                LinovelibHtmlParser(site.host), diagnostics,
                loadPage = { url, attempts, _, _ ->
                    if (url.endsWith("101_2.html") && paused.complete(Unit)) awaitCancellation()
                    client.loadChapterPage(url, attempts)
                }, host = site.host
            )
            val prefetch = async { loader.load("101", "100") }
            withTimeout(5_000) { paused.await() }
            prefetch.cancelAndJoin()
            loader.load("102", "100")
            val result = loader.load("linovelib-v3:101", "100")
            assertEquals(listOf(ParsedContentBlock.Text("First"), ParsedContentBlock.Text("Last")), result.blocks)
            assertEquals("linovelib-v3:102", result.nextChapterId)
            assertEquals(listOf("101.html", "102.html", "101_2.html"), site.names())
            assertTrue(events.single { it.startsWith("CHAPTER_RESUME ") }.contains("pages=1"))
            val cancel = events.single { it.startsWith("CHAPTER_CANCEL ") }
            assertTrue(cancel.contains("stage=pages"))
            assertTrue(cancel.contains("pages=1"))
            assertTrue(cancel.contains("resumable=true"))
            assertTrue(cancel.contains("elapsedMs="))
            assertTrue(events.filter { it.startsWith("CHAPTER_DONE ") }.all { it.contains("elapsedMs=") })

            loader.load("101", "100")
            assertEquals(listOf("101.html", "101_2.html"), site.names().drop(3))
        }
    }

    @Test
    fun exhaustedTemporaryHttpFailureKeepsOnlyTheValidatedPrefix() = runBlocking {
        for ((status, attempts) in listOf(429 to 1, 503 to 3)) {
            val secondPage = AtomicInteger()
            LinovelibHttpTestSite { exchange ->
                when {
                    exchange.requestURI.path.endsWith("/101.html") -> exchange.respond(200, page("First", "101_2.html"))
                    secondPage.incrementAndGet() <= attempts -> exchange.respond(status)
                    else -> exchange.respond(200, page("Last", "102.html"))
                }
            }.use { site ->
                val loader = site.loader()
                val failure = runCatching { loader.load("101", "100") }.exceptionOrNull()
                assertEquals(status, (failure as? LinovelibHttpStatusException)?.statusCode)
                assertEquals(attempts, secondPage.get())
                val chapter = loader.load("101", "100")
                assertEquals(listOf(ParsedContentBlock.Text("First"), ParsedContentBlock.Text("Last")), chapter.blocks)
                assertEquals(attempts + 1, secondPage.get())
                assertEquals(1, site.names().count { it == "101.html" })
            }
        }
    }

    @Test
    fun timeoutProgressIsIsolatedByBookAndDataSource() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            val book = exchange.requestURI.path.split('/')[2]
            val first = exchange.requestURI.path.endsWith("/101.html")
            exchange.respond(200, if (first) page("Book $book", "101_2.html") else page("Last", "102.html"))
        }.use { site ->
            val client = site.client()
            val timeouts = mutableSetOf("100", "200")
            val loader = site.loader { url, previous, _, _ ->
                if (url.endsWith("101_2.html") && timeouts.remove(url.substringAfter("/novel/").substringBefore('/'))) {
                    throw SocketTimeoutException()
                }
                client.loadChapterPage(url, previous)
            }
            for (id in listOf("100", "200")) {
                assertTrue(runCatching { loader.load("101", id) }.exceptionOrNull() is SocketTimeoutException)
            }
            site.loader().load("101", "100")
            for (id in listOf("100", "200")) {
                val chapter = loader.load("101", id)
                assertEquals(ParsedContentBlock.Text("Book $id"), chapter.blocks.first())
            }
            assertEquals(listOf(
                "/novel/100/101.html", "/novel/200/101.html",
                "/novel/100/101.html", "/novel/100/101_2.html",
                "/novel/100/101_2.html", "/novel/200/101_2.html"
            ), site.requests.map { it.path })
        }
    }

    @Test
    fun resumingAfter429StillWaitsForTheServerAndRetainsAllNinePages() = runBlocking {
        val clock = AtomicLong()
        val arrivals = CopyOnWriteArrayList<Long>()
        val waiting = CompletableDeferred<Long>()
        LinovelibHttpTestSite { exchange ->
            arrivals += clock.get()
            val part = exchange.requestURI.path.substringAfterLast('/').substringBefore('.').substringAfter('_', "1").toInt()
            if (arrivals.size == 5) {
                exchange.responseHeaders.set("Retry-After", "10")
                exchange.respond(429)
            } else {
                val next = if (part == 9) "102.html" else "101_${part + 1}.html"
                exchange.respond(200, page("Page $part", next))
            }
        }.use { site ->
            val client = LinovelibHttpClient(
                host = site.host,
                diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                requestCoordinator = LinovelibRequestCoordinator(
                    waitForWindow = { ms ->
                        if (arrivals.size == 5 && waiting.complete(ms)) awaitCancellation()
                        clock.addAndGet(ms)
                    }, clock = clock::get
                )
            )
            val loader = site.loader(client::loadChapterPage)
            val prefetch = async { loader.load("101", "100") }
            assertEquals(10_000L, withTimeout(5_000) { waiting.await() })
            prefetch.cancelAndJoin()
            clock.addAndGet(30)
            val result = loader.load("101", "100")
            assertEquals((1..9).map { ParsedContentBlock.Text("Page $it") }, result.blocks)
            assertEquals(10_000L, arrivals[5] - arrivals[4])
            assertEquals(listOf(
                "101.html", "101_2.html", "101_3.html", "101_4.html", "101_5.html",
                "101_5.html", "101_6.html", "101_7.html", "101_8.html", "101_9.html"
            ), site.names())
        }
    }

    @Test
    fun permanentOrInvalidResponsesNeverPreserveEarlierPages() = runBlocking {
        for (kind in listOf("missing", "wrong chapter", "wrong chapter 503", "unrecognized")) {
            val firstPages = AtomicInteger()
            LinovelibHttpTestSite { exchange ->
                when {
                    exchange.requestURI.path.endsWith("/101.html") ->
                        exchange.respond(200, page("First ${firstPages.incrementAndGet()}", "101_2.html"))
                    kind == "wrong chapter 503" && exchange.requestURI.path.endsWith("/102.html") ->
                        exchange.respond(503)
                    exchange.requestURI.path.endsWith("/102.html") || firstPages.get() > 1 ->
                        exchange.respond(200, page("Last", ""))
                    kind == "missing" -> exchange.respond(404)
                    kind == "unrecognized" -> exchange.respond(200, "<body>Not a chapter</body>")
                    else -> {
                        exchange.responseHeaders.add("Location", "/novel/100/102.html")
                        exchange.respond(302)
                    }
                }
            }.use { site ->
                val loader = site.loader()
                assertTrue(kind, runCatching { loader.load("101", "100") }.isFailure)
                val chapter = loader.load("101", "100")
                assertEquals(kind, ParsedContentBlock.Text("First 2"), chapter.blocks.first())
            }
        }
    }

    @Test
    fun redirectBackToTheSavedPrefixCannotPublishThePrefixAsAWholeChapter() = runBlocking {
        val firstPages = AtomicInteger()
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path.endsWith("/101.html") ->
                    exchange.respond(200, page("First ${firstPages.incrementAndGet()}", "101_2.html"))
                firstPages.get() == 1 -> {
                    exchange.responseHeaders.add("Location", "/novel/100/101.html")
                    exchange.respond(302)
                }
                else -> exchange.respond(200, page("Last", "102.html"))
            }
        }.use { site ->
            val loader = site.interruptAtSecondPage()
            assertTrue(runCatching { loader.load("101", "100") }.exceptionOrNull() is IllegalArgumentException)
            val fresh = loader.load("101", "100")
            assertEquals(listOf(ParsedContentBlock.Text("First 3"), ParsedContentBlock.Text("Last")), fresh.blocks)
        }
    }

    @Test
    fun aSuccessfulPageRepairStaysSpentAfterAnotherPageTimesOut() = runBlocking {
        val firstVisits = AtomicInteger()
        val failure = page("（内容加载失败！请刷新或更换浏览器）", "")
        LinovelibHttpTestSite { exchange ->
            val first = exchange.requestURI.path.endsWith("101.html")
            val html = if (first && firstVisits.incrementAndGet() == 2) page("First", "101_2.html") else failure
            exchange.respond(200, html)
        }.use { site ->
            val loader = site.interruptAtSecondPage()
            assertTrue(runCatching { loader.load("101", "100") }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(listOf("101.html", "101.html", "101_2.html"), site.names())
        }
    }

    @Test
    fun resumingAnIncompletePageCannotFollowARedirectToAnAlreadyReadPageOrRetryTwice() = runBlocking {
        for (redirect in listOf(true, false)) {
            val visits = AtomicInteger()
            LinovelibHttpTestSite { exchange ->
                when {
                    exchange.requestURI.path.endsWith("/101.html") -> exchange.respond(200, page("First", "101_2.html"))
                    visits.incrementAndGet() == 1 || !redirect ->
                        exchange.respond(200, page("（内容加载失败！请刷新或更换浏览器）", ""))
                    else -> {
                        exchange.responseHeaders.add("Location", "/novel/100/101.html")
                        exchange.respond(302)
                    }
                }
            }.use { site ->
                val client = site.client()
                val loader = site.loader { url, attempts, _, _ ->
                    if (attempts > 0 && visits.get() == 1) throw SocketTimeoutException()
                    client.loadChapterPage(url, attempts)
                }
                assertTrue(runCatching { loader.load("101", "100") }.exceptionOrNull() is SocketTimeoutException)
                assertTrue(runCatching { loader.load("101", "100") }.exceptionOrNull() is IllegalArgumentException)
                assertEquals(2, visits.get())
            }
        }
    }

    @Test
    fun earlierPageImagesStartDownloadingBeforeLaterPagesFinish() = runBlocking {
        val directory = Files.createTempDirectory("linovelib-pipeline").toFile()
        try {
            withTimeout(5_000) {
                val page1ImageStarted = CompletableDeferred<Unit>()
                val allowPage2 = CompletableDeferred<Unit>()
                val diagnostics = LinovelibDiagnostics { _, _, _, _ -> }
                val images = LinovelibImageStore(
                    directory = directory,
                    downloader = { url ->
                        val name = url.substringAfterLast('/')
                        if (name == "1.gif") {
                            page1ImageStarted.complete(Unit)
                            allowPage2.complete(Unit)
                        }
                        DownloadedLinovelibImage("GIF89a$name".toByteArray(), "image/gif")
                    },
                    diagnostics = diagnostics
                )
                LinovelibHttpTestSite { exchange ->
                    val first = exchange.requestURI.path.endsWith("/101.html")
                    val html = if (first) {
                        """<img src="https://img3.readpai.com/1.gif">"""
                    } else {
                        """<img src="https://img3.readpai.com/2.gif">"""
                    }
                    exchange.respond(200, page(html, if (first) "101_2.html" else "102.html"))
                }.use { site ->
                    val client = site.client(diagnostics)
                    val loader = LinovelibChapterLoader(
                        LinovelibHtmlParser(site.host),
                        diagnostics,
                        loadPage = { url, attempts, _, _ ->
                            if (url.endsWith("101_2.html")) allowPage2.await()
                            client.loadChapterPage(url, attempts)
                        },
                        host = site.host
                    )
                    val result = images.withBatch { batch ->
                        loader.load("101", "100", onPageBlocks = batch::prefetch) { chapter ->
                            batch.localize(chapter.blocks)
                        }
                    }
                    assertTrue(page1ImageStarted.isCompleted)
                    assertEquals(
                        listOf("GIF89a1.gif", "GIF89a2.gif"),
                        result.map { File(URI((it as ParsedContentBlock.Image).url)).readText() }
                    )
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun transientScriptFetchFailureOrCancelOnLaterPagePreservesEarlierPages() = runBlocking {
        for (cancel in listOf(false, true)) {
            val scriptAttempts = AtomicInteger()
            val paused = CompletableDeferred<Unit>()
            val events = CopyOnWriteArrayList<String>()
            val diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }
            val page2Html = """
                <div id="acontent"><p>Second A</p><p>Second B</p></div>
                <script>var ReadParams={chapterid:'101',url_next:'102.html'};</script>
                <script src="/themes/zhmb/js/later-rule.js"></script>
            """.trimIndent()
            LinovelibHttpTestSite { exchange ->
                when (exchange.requestURI.path) {
                    "/novel/100/101.html" -> exchange.respond(200, page("First", "101_2.html"))
                    "/novel/100/101_2.html" -> exchange.respond(200, page2Html)
                    else -> exchange.respond(404)
                }
            }.use { site ->
                val client = site.client(diagnostics)
                val rules = LinovelibParagraphOrderRuleStore(
                    host = site.host,
                    diagnostics = diagnostics,
                    fetchScript = { url, _ ->
                        if (scriptAttempts.incrementAndGet() == 1) {
                            if (cancel) {
                                paused.complete(Unit)
                                awaitCancellation()
                            } else {
                                throw LinovelibHttpStatusException(503, url)
                            }
                        }
                        requireNotNull(javaClass.getResource("/js/0k7t7iag-rules.js")).readText()
                    }
                )
                val loader = LinovelibChapterLoader(
                    LinovelibHtmlParser(site.host), diagnostics, client::loadChapterPage, site.host, rules
                )

                if (cancel) {
                    val job = async { loader.load("101", "100") }
                    withTimeout(5_000) { paused.await() }
                    job.cancelAndJoin()
                    assertTrue(events.any { it.startsWith("CHAPTER_CANCEL ") && it.contains("resumable=true") })
                } else {
                    val failure = runCatching { loader.load("101", "100") }.exceptionOrNull()
                    assertEquals(503, (failure as? LinovelibHttpStatusException)?.statusCode)
                }

                val recovered = loader.load("101", "100")
                assertEquals(
                    listOf(
                        ParsedContentBlock.Text("First"),
                        ParsedContentBlock.Text("Second A"),
                        ParsedContentBlock.Text("Second B")
                    ),
                    recovered.blocks
                )
                assertEquals(listOf("101.html", "101_2.html", "101_2.html"), site.names())
                assertTrue(events.any { it.startsWith("CHAPTER_RESUME ") && it.contains("pages=1") })
            }
        }
    }

    @Test
    fun temporaryImageFailurePreservesParsedChapterAndResumesOnlyFailedImage() = runBlocking {
        val directory = Files.createTempDirectory("linovelib-chapter-image-resume").toFile()
        val events = CopyOnWriteArrayList<String>()
        val diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }
        val img1 = "https://img.readpai.com/page1.gif"
        val img2 = "https://img.readpai.com/page2.gif"
        val img1Downloads = AtomicInteger()
        val img2Downloads = AtomicInteger()
        try {
            LinovelibHttpTestSite { exchange ->
                when (exchange.requestURI.path) {
                    "/novel/100/101.html" -> exchange.respond(
                        200,
                        """<div id="acontent"><p>Page 1</p><p><img src="$img1"></p></div>
                           <script>var ReadParams={url_next:"101_2.html"};</script>"""
                    )
                    "/novel/100/101_2.html" -> exchange.respond(
                        200,
                        """<div id="acontent"><p>Page 2</p><p><img src="$img2"></p></div>
                           <script>var ReadParams={url_next:"102.html"};</script>"""
                    )
                    else -> exchange.respond(404)
                }
            }.use { site ->
                val client = site.client(diagnostics)
                val loader = LinovelibChapterLoader(
                    LinovelibHtmlParser(site.host), diagnostics, client::loadChapterPage, site.host
                )
                val images = LinovelibImageStore(
                    directory = directory,
                    downloader = { url ->
                        when (url) {
                            img1 -> {
                                img1Downloads.incrementAndGet()
                                DownloadedLinovelibImage("GIF89a1".toByteArray(), "image/gif")
                            }
                            img2 -> {
                                if (img2Downloads.incrementAndGet() == 1) {
                                    throw SocketTimeoutException("image 2 timed out")
                                }
                                DownloadedLinovelibImage("GIF89a2".toByteArray(), "image/gif")
                            }
                            else -> error("Unexpected image: $url")
                        }
                    },
                    diagnostics = diagnostics
                )

                suspend fun readChapter() = images.withBatch { batch ->
                    loader.load("101", "100", onPageBlocks = batch::prefetch) { chapter ->
                        batch.localize(chapter.blocks, failOnTemporaryFailure = true)
                    }
                }

                // 首次加载：第 1 张图成功落盘，第 2 张图临时超时 -> 抛异常并保留 PendingImages 进度。
                assertTrue(runCatching { readChapter() }.exceptionOrNull() is TemporaryImageDownloadException)
                assertEquals(listOf("101.html", "101_2.html"), site.names())
                assertEquals(1, img1Downloads.get())
                assertEquals(1, img2Downloads.get())
                assertTrue(events.any { it.startsWith("CHAPTER_IMAGE_FAILURE ") && it.contains("resumable=true") })

                // 再次加载：0 次网页请求，第 1 张图直接命中磁盘缓存，只补下第 2 张图并完整交付。
                val recovered = readChapter()
                assertEquals(listOf("101.html", "101_2.html"), site.names())
                assertEquals(1, img1Downloads.get())
                assertEquals(2, img2Downloads.get())
                assertEquals(4, recovered.size)
                assertEquals(ParsedContentBlock.Text("Page 1"), recovered[0])
                assertTrue((recovered[1] as ParsedContentBlock.Image).url.startsWith("file:"))
                assertEquals(ParsedContentBlock.Text("Page 2"), recovered[2])
                assertTrue((recovered[3] as ParsedContentBlock.Image).url.startsWith("file:"))
                assertTrue(events.any { it.startsWith("CHAPTER_RESUME ") && it.contains("stage=images") })
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun cooldownActiveOnSecondPagePreservesFirstPageProgressAndResumesAfterCooldown() = runBlocking {
        val clock = AtomicLong(1_000_000L)
        val waits = CopyOnWriteArrayList<Long>()
        val events = CopyOnWriteArrayList<String>()
        val diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }
        val page2Attempts = AtomicInteger()
        LinovelibHttpTestSite { exchange ->
            when (exchange.requestURI.path) {
                "/novel/100/101.html" -> exchange.respond(200, page("First", "101_2.html"))
                "/novel/100/101_2.html" -> {
                    if (page2Attempts.incrementAndGet() == 1) {
                        exchange.responseHeaders.set("Retry-After", "45")
                        exchange.respond(429)
                    } else {
                        exchange.respond(200, page("Second", "102.html"))
                    }
                }
                else -> exchange.respond(404)
            }
        }.use { site ->
            val client = LinovelibHttpClient(
                host = site.host,
                diagnostics = diagnostics,
                requestCoordinator = LinovelibRequestCoordinator(
                    refillIntervalMillis = 0,
                    waitForWindow = {
                        waits += it
                        clock.addAndGet(it)
                    },
                    clock = clock::get
                )
            )
            val loader = LinovelibChapterLoader(
                parser = LinovelibHtmlParser(site.host),
                diagnostics = diagnostics,
                loadPage = client::loadChapterPage,
                host = site.host,
                interruptedNowMillis = clock::get
            )

            // 1st attempt: page 1 succeeds, page 2 gets 429 Retry-After: 45 (> 30s) -> fast-fails and saves page 1.
            val firstFailure = runCatching { loader.load("101", "100") }.exceptionOrNull()
            assertEquals(429, (firstFailure as? LinovelibHttpStatusException)?.statusCode)
            assertEquals(listOf("101.html", "101_2.html"), site.names())
            assertTrue(waits.isEmpty())

            // 2nd attempt at t=10s (35s cooldown remaining > 30s): resumes at page 2, fast-fails with
            // LinovelibCooldownActiveException (0 network requests), and keeps page 1 progress intact.
            clock.addAndGet(10_000L)
            val cooldownFailure = runCatching { loader.load("101", "100") }.exceptionOrNull()
            assertTrue(cooldownFailure is LinovelibCooldownActiveException)
            assertEquals(35_000L, (cooldownFailure as LinovelibCooldownActiveException).remainingMillis)
            assertEquals(listOf("101.html", "101_2.html"), site.names())
            assertTrue(waits.isEmpty())

            // 3rd attempt at t=20s (25s remaining <= 30s): resumes at page 2 without re-fetching page 1,
            // waits the remaining 25s, and finishes the chapter cleanly.
            clock.addAndGet(10_000L)
            val chapter = loader.load("101", "100")
            assertEquals(
                listOf(ParsedContentBlock.Text("First"), ParsedContentBlock.Text("Second")),
                chapter.blocks
            )
            assertEquals(listOf("101.html", "101_2.html", "101_2.html"), site.names())
            assertEquals(listOf(25_000L), waits.toList())
            assertEquals(1_045_000L, clock.get())
            assertEquals(2, events.count { it.startsWith("CHAPTER_RESUME ") && it.contains("pages=1") })
        }
    }

    private suspend fun LinovelibChapterLoader.load(chapterId: String, bookId: String) =
        load(chapterId, bookId) { it }

    private suspend fun LinovelibHttpTestSite.interruptAtSecondPage(): LinovelibChapterLoader {
        val client = client()
        var interrupt = true
        val loader = loader { url, previous, _, _ ->
            if (url.endsWith("101_2.html") && interrupt) {
                interrupt = false
                throw SocketTimeoutException()
            }
            client.loadChapterPage(url, previous)
        }
        assertTrue(runCatching { loader.load("101", "100") }.exceptionOrNull() is SocketTimeoutException)
        return loader
    }

    private fun LinovelibHttpTestSite.loader(
        loadPage: suspend (String, Int, Job?, ReaderChapterKey?) -> LinovelibHttpResponse = client()::loadChapterPage
    ) = LinovelibChapterLoader(LinovelibHtmlParser(host), LinovelibDiagnostics { _, _, _, _ -> }, loadPage, host)

    private fun LinovelibHttpTestSite.names() = requests.map { it.path.substringAfterLast('/') }

    private fun page(text: String, next: String) = """
        <div id="acontent"><p>$text</p></div><script>var ReadParams={url_next:"$next"};</script>
    """
}
